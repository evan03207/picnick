package com.picnick.app.domain

import com.picnick.app.ai.MultimodalEmbedder
import com.picnick.app.data.knowledge.KnowledgePackManager
import com.picnick.app.data.local.CjkTextTokenizer
import com.picnick.app.data.local.EmbeddingCodec
import com.picnick.app.data.local.PhotoDao
import com.picnick.app.data.local.PhotoEntity
import com.picnick.app.data.local.SmartAlbumEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Calendar

enum class TimeRangeFilter(val label: String) {
    ALL("全部時間"),
    LAST_7_DAYS("近 7 天"),
    LAST_30_DAYS("近 30 天"),
    THIS_YEAR("今年"),
    LAST_YEAR("去年");

    fun toMillisRange(nowMillis: Long = System.currentTimeMillis()): Pair<Long?, Long?> {
        val cal = Calendar.getInstance().apply { timeInMillis = nowMillis }
        return when (this) {
            ALL -> null to null
            LAST_7_DAYS -> (nowMillis - 7L * 24 * 60 * 60 * 1000) to nowMillis
            LAST_30_DAYS -> (nowMillis - 30L * 24 * 60 * 60 * 1000) to nowMillis
            THIS_YEAR -> {
                val start = Calendar.getInstance().apply {
                    set(cal.get(Calendar.YEAR), Calendar.JANUARY, 1, 0, 0, 0)
                    set(Calendar.MILLISECOND, 0)
                }.timeInMillis
                start to nowMillis
            }
            LAST_YEAR -> {
                val lastYear = cal.get(Calendar.YEAR) - 1
                val start = Calendar.getInstance().apply {
                    set(lastYear, Calendar.JANUARY, 1, 0, 0, 0)
                    set(Calendar.MILLISECOND, 0)
                }.timeInMillis
                val end = Calendar.getInstance().apply {
                    set(lastYear, Calendar.DECEMBER, 31, 23, 59, 59)
                    set(Calendar.MILLISECOND, 999)
                }.timeInMillis
                start to end
            }
        }
    }
}

data class SearchFilter(
    val query: String = "",
    val onlyScreenshots: Boolean = false,
    val onlyWithText: Boolean = false,
    val cityName: String? = null,
    val bucketName: String? = null,
    val categoryKey: String? = null,
    val timeRange: TimeRangeFilter = TimeRangeFilter.ALL,
    val minSimilarity: Float = 0.20f,
    val dismissedInferenceKeys: Set<String> = emptySet()
) {
    val hasActiveConstraints: Boolean
        get() = query.isNotBlank() ||
            onlyScreenshots ||
            onlyWithText ||
            cityName != null ||
            bucketName != null ||
            categoryKey != null ||
            timeRange != TimeRangeFilter.ALL
}

data class SearchResponse(
    val items: List<SearchResultItem>,
    val parsedQuery: ParsedQuery
)

data class SearchResultItem(
    val photo: PhotoEntity,
    val score: Float,
    val matchReason: String
)

/**
 * 混合檢索引擎：結合「單向離線知識包意圖推斷」＋「端側多模態語意向量」＋「中英 OCR 全文檢索」＋「EXIF 複合篩選」。
 */
class HybridSearchEngine(
    private val photoDao: PhotoDao,
    private val embedder: MultimodalEmbedder,
    private val knowledgePackManager: KnowledgePackManager
) {
    suspend fun search(filter: SearchFilter): SearchResponse = withContext(Dispatchers.Default) {
        val (fromMillis, toMillis) = filter.timeRange.toMillisRange()
        val candidates = photoDao.filterPhotos(
            onlyScreenshots = filter.onlyScreenshots,
            onlyWithText = filter.onlyWithText,
            cityName = filter.cityName,
            bucketName = filter.bucketName,
            categoryKey = filter.categoryKey,
            fromMillis = fromMillis,
            toMillis = toMillis
        )

        val query = filter.query.trim()
        val parsed = OfflineQueryParser.parse(
            rawQuery = query,
            snapshot = knowledgePackManager.snapshot.value,
            dismissedKeys = filter.dismissedInferenceKeys
        )

        if (query.isBlank()) {
            return@withContext SearchResponse(
                items = candidates.map { SearchResultItem(photo = it, score = 1f, matchReason = "") },
                parsedQuery = parsed
            )
        }

        val candidateMap = candidates.associateBy { it.mediaId }
        val scored = HashMap<Long, MutableScore>()

        // 1. 知識包推斷加權（時間區間 / 常駐月份 / 場館座標半徑，採 Soft Boost 避免漏掉無 GPS 的圖片）
        if (parsed.hasInferences) {
            val cal = Calendar.getInstance()
            for (photo in candidates) {
                var timeBoost = 0f
                var locBoost = 0f

                if (parsed.dateRanges.any { photo.dateTakenMillis in it.startMillis..it.endMillis }) {
                    timeBoost = 0.55f
                } else if (parsed.monthRules.isNotEmpty()) {
                    cal.timeInMillis = photo.dateTakenMillis
                    val month = cal.get(Calendar.MONTH) + 1
                    if (parsed.monthRules.any { month in it.months }) {
                        timeBoost = 0.30f
                    }
                }

                if (photo.latitude != null && photo.longitude != null && parsed.locations.isNotEmpty()) {
                    val nearAny = parsed.locations.any { loc ->
                        OfflineQueryParser.distanceMeters(
                            photo.latitude,
                            photo.longitude,
                            loc.lat,
                            loc.lon
                        ) <= loc.radiusMeters
                    }
                    if (nearAny) locBoost = 0.55f
                }

                if (timeBoost > 0f || locBoost > 0f) {
                    val entry = scored.getOrPut(photo.mediaId) { MutableScore() }
                    entry.timeScore = timeBoost
                    entry.locationScore = locBoost
                }
            }
        }

        // 2. OCR 與基本欄位（子字串＋FTS）檢索
        val textQuery = parsed.residualQuery.ifBlank { query }
        val normalizedQuery = textQuery.lowercase()
        val substringHits = photoDao.searchBySubstring(textQuery, limit = 300)
        for (hit in substringHits) {
            if (hit.mediaId !in candidateMap) continue
            val inOcr = hit.ocrText.contains(normalizedQuery, ignoreCase = true)
            val bonus = if (inOcr) 0.70f else 0.45f
            val entry = scored.getOrPut(hit.mediaId) { MutableScore() }
            entry.ocrScore = maxOf(entry.ocrScore, bonus)
        }

        val ftsQuery = buildSafeFtsQuery(textQuery)
        if (ftsQuery.isNotBlank()) {
            val ftsHits = runCatching { photoDao.searchByFts(ftsQuery, limit = 300) }.getOrDefault(emptyList())
            for (hit in ftsHits) {
                if (hit.mediaId !in candidateMap) continue
                val entry = scored.getOrPut(hit.mediaId) { MutableScore() }
                entry.ocrScore = maxOf(entry.ocrScore, 0.55f)
            }
        }

        // 3. 端側多模態語意向量檢索（搭配模型設定門檻＋相對最高分截斷以減少長尾雜訊）
        val semanticTarget = if (parsed.hasInferences) parsed.residualQuery else query
        if (semanticTarget.isNotBlank()) {
            val queryVector = embedder.encodeText(semanticTarget)
            if (queryVector != null) {
                val cfg = embedder.config
                val threshold = maxOf(filter.minSimilarity, cfg.minSimilarity)
                val semanticHits = ArrayList<Pair<Long, Float>>()
                var maxSemantic = 0f

                for (photo in candidates) {
                    val bytes = photo.embedding ?: continue
                    val sim = EmbeddingCodec.cosineSimilarity(queryVector, bytes)
                    if (sim >= threshold) {
                        semanticHits.add(photo.mediaId to sim)
                        if (sim > maxSemantic) maxSemantic = sim
                    }
                }

                val relativeCutoff = maxOf(threshold, maxSemantic * cfg.relativeScoreRatio)
                for ((mediaId, sim) in semanticHits) {
                    if (sim >= relativeCutoff) {
                        val entry = scored.getOrPut(mediaId) { MutableScore() }
                        entry.semanticScore = sim
                    }
                }
            }
        }

        val results = scored.entries
            .mapNotNull { (id, s) ->
                val photo = candidateMap[id] ?: return@mapNotNull null
                val total = s.ocrScore + s.semanticScore + s.timeScore + s.locationScore
                val reason = buildMatchReason(s)
                SearchResultItem(photo = photo, score = total, matchReason = reason)
            }
            .sortedWith(
                compareByDescending<SearchResultItem> { it.score }
                    .thenByDescending { it.photo.dateTakenMillis }
            )

        SearchResponse(items = results, parsedQuery = parsed)
    }

    suspend fun evaluateSmartAlbum(album: SmartAlbumEntity): SearchResponse {
        return search(
            SearchFilter(
                query = album.queryText,
                onlyScreenshots = album.onlyScreenshots,
                onlyWithText = album.onlyWithText,
                cityName = album.cityFilter,
                minSimilarity = album.minSimilarity
            )
        )
    }

    private fun buildMatchReason(s: MutableScore): String {
        val parts = buildList {
            if (s.timeScore > 0f && s.locationScore > 0f) {
                add("時間＋地點")
            } else {
                if (s.timeScore > 0f) add("活動時間")
                if (s.locationScore > 0f) add("地點相符")
            }
            if (s.ocrScore > 0f) add("圖內文字")
            if (s.semanticScore > 0f) add("語意 ${(s.semanticScore * 100).toInt()}%")
        }
        return parts.take(2).joinToString("·")
    }

    private fun buildSafeFtsQuery(raw: String): String {
        val tokens = CjkTextTokenizer.buildSearchTokens(raw)
            .split(Regex("\\s+"))
            .map { it.replace(Regex("[^\\p{L}\\p{N}]"), "") }
            .filter { it.isNotBlank() }
            .distinct()
            .take(8)
        return tokens.joinToString(" OR ") { "$it*" }
    }

    private data class MutableScore(
        var ocrScore: Float = 0f,
        var semanticScore: Float = 0f,
        var timeScore: Float = 0f,
        var locationScore: Float = 0f
    )
}
