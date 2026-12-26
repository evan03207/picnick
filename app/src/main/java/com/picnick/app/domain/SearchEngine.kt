package com.picnick.app.domain

import com.picnick.app.ai.MultimodalEmbedder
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
    val minSimilarity: Float = 0.20f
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

data class SearchResultItem(
    val photo: PhotoEntity,
    val score: Float,
    val matchReason: String
)

/**
 * 混合檢索引擎：結合「端側多模態語意向量」＋「中英 OCR 全文檢索」＋「EXIF 複合篩選」。
 */
class HybridSearchEngine(
    private val photoDao: PhotoDao,
    private val embedder: MultimodalEmbedder
) {
    suspend fun search(filter: SearchFilter): List<SearchResultItem> = withContext(Dispatchers.Default) {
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
        if (query.isBlank()) {
            return@withContext candidates.map {
                SearchResultItem(photo = it, score = 1f, matchReason = "")
            }
        }

        val candidateMap = candidates.associateBy { it.mediaId }
        val scored = HashMap<Long, MutableScore>()

        // 1. OCR 與基本欄位（子字串＋FTS）檢索
        val normalizedQuery = query.lowercase()
        val substringHits = photoDao.searchBySubstring(query, limit = 300)
        for (hit in substringHits) {
            if (hit.mediaId !in candidateMap) continue
            val inOcr = hit.ocrText.contains(normalizedQuery, ignoreCase = true)
            val bonus = if (inOcr) 0.70f else 0.45f
            val entry = scored.getOrPut(hit.mediaId) { MutableScore() }
            entry.ocrScore = maxOf(entry.ocrScore, bonus)
        }

        val ftsQuery = buildSafeFtsQuery(query)
        if (ftsQuery.isNotBlank()) {
            val ftsHits = runCatching { photoDao.searchByFts(ftsQuery, limit = 300) }.getOrDefault(emptyList())
            for (hit in ftsHits) {
                if (hit.mediaId !in candidateMap) continue
                val entry = scored.getOrPut(hit.mediaId) { MutableScore() }
                entry.ocrScore = maxOf(entry.ocrScore, 0.55f)
            }
        }

        // 2. 端側多模態語意向量檢索
        val queryVector = embedder.encodeText(query)
        if (queryVector != null) {
            for (photo in candidates) {
                val bytes = photo.embedding ?: continue
                val sim = EmbeddingCodec.cosineSimilarity(queryVector, bytes)
                if (sim >= filter.minSimilarity) {
                    val entry = scored.getOrPut(photo.mediaId) { MutableScore() }
                    entry.semanticScore = sim
                }
            }
        }

        scored.entries
            .mapNotNull { (id, s) ->
                val photo = candidateMap[id] ?: return@mapNotNull null
                val total = s.ocrScore + s.semanticScore
                val reason = when {
                    s.ocrScore > 0f && s.semanticScore > 0f -> "文字＋語意"
                    s.ocrScore > 0f -> "圖內文字"
                    else -> "語意相符 ${(s.semanticScore * 100).toInt()}%"
                }
                SearchResultItem(photo = photo, score = total, matchReason = reason)
            }
            .sortedWith(
                compareByDescending<SearchResultItem> { it.score }
                    .thenByDescending { it.photo.dateTakenMillis }
            )
    }

    suspend fun evaluateSmartAlbum(album: SmartAlbumEntity): List<SearchResultItem> {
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
        var semanticScore: Float = 0f
    )
}
