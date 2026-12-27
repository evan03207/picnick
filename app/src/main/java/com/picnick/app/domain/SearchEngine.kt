package com.picnick.app.domain

import com.picnick.app.ai.DefaultCategories
import com.picnick.app.ai.MultimodalEmbedder
import com.picnick.app.data.geo.PlaceNameLocalizer
import com.picnick.app.data.knowledge.KnowledgePackManager
import com.picnick.app.data.local.EmbeddingCodec
import com.picnick.app.data.local.EventLabelDao
import com.picnick.app.data.local.PhotoDao
import com.picnick.app.data.local.PhotoEntity
import com.picnick.app.data.local.PhotoSearchRow
import com.picnick.app.data.local.PhotoSourceType
import com.picnick.app.data.local.SmartAlbumEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt

enum class SearchScope(val label: String) {
    ALL("全部"),
    TEXT("僅文字"),
    CONTENT("僅內容"),
    EVENT_PLACE("活動／地點")
}

enum class TimeRangeFilter(val label: String) {
    ALL("全部時間"),
    LAST_7_DAYS("近 7 天"),
    LAST_30_DAYS("近 30 天"),
    THIS_YEAR("今年"),
    LAST_YEAR("去年"),
    CUSTOM("自訂區間");

    fun toMillisRange(
        nowMillis: Long = System.currentTimeMillis(),
        customStart: Long? = null,
        customEnd: Long? = null
    ): Pair<Long?, Long?> {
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
            CUSTOM -> customStart to customEnd
        }
    }
}

data class SearchFilter(
    val query: String = "",
    val scope: SearchScope = SearchScope.ALL,
    val onlyScreenshots: Boolean = false,
    val sourceType: PhotoSourceType? = null,
    val onlyWithText: Boolean = false,
    val cityName: String? = null,
    val bucketName: String? = null,
    val categoryKey: String? = null,
    val timeRange: TimeRangeFilter = TimeRangeFilter.ALL,
    val customStartMillis: Long? = null,
    val customEndMillis: Long? = null,
    val minSimilarity: Float = 0.055f,
    val dismissedInferenceKeys: Set<String> = emptySet()
) {
    val hasActiveConstraints: Boolean
        get() = query.isNotBlank() ||
            scope != SearchScope.ALL ||
            onlyScreenshots ||
            sourceType != null ||
            onlyWithText ||
            cityName != null ||
            bucketName != null ||
            categoryKey != null ||
            timeRange != TimeRangeFilter.ALL
}

data class SearchResponse(
    val items: List<SearchResultItem>,
    val parsedQuery: ParsedQuery,
    val highlightTerms: List<String> = emptyList()
)

data class SearchResultItem(
    val photo: PhotoEntity,
    val score: Float,
    val matchReason: String,
    val matchedSnippet: String = ""
)

/**
 * 混合檢索引擎：
 * - 支援 Discord 風格前綴語法：`範圍:`、`類型:`、`地點:`、`資料夾:`、`時間:YYYY-MM~YYYY-MM`
 * - 支援 SearchScope（全部 / 僅文字 / 僅內容 / 活動／地點）
 * - OCR 改採完整詞組 AND 精準匹配，徹底消除單字 OR 造成的無關雜訊
 */
class HybridSearchEngine(
    private val photoDao: PhotoDao,
    private val embedder: MultimodalEmbedder,
    private val knowledgePackManager: KnowledgePackManager,
    private val eventLabelDao: EventLabelDao
) {
    private class EmbeddingMatrix(
        val version: Int,
        val dim: Int,
        val count: Int,
        val idSum: Long,
        val maxIndexedAt: Long,
        val invalidationGen: Long,
        val idToIndex: HashMap<Long, Int>,
        val packedVectors: ShortArray
    ) {
        fun dot(query: FloatArray, mediaId: Long): Float? {
            if (query.size != dim) return null
            val idx = idToIndex[mediaId] ?: return null
            val base = idx * dim
            var sum = 0f
            for (i in 0 until dim) {
                sum += query[i] * (packedVectors[base + i] * INV_INT16_SCALE)
            }
            return sum
        }
    }

    private val matrixMutex = Mutex()
    private val cacheInvalidationCounter = AtomicLong(0L)

    @Volatile
    private var cachedMatrix: EmbeddingMatrix? = null

    fun invalidateEmbeddingCache() {
        cacheInvalidationCounter.incrementAndGet()
        cachedMatrix = null
    }

    suspend fun prewarmEmbeddingCache() = withContext(Dispatchers.IO) {
        val version = embedder.config.version
        if (version <= 0) return@withContext
        ensureEmbeddingMatrix(version)
    }

    private suspend fun ensureEmbeddingMatrix(version: Int): EmbeddingMatrix? {
        val gen = cacheInvalidationCounter.get()
        val fp = photoDao.getEmbeddingFingerprint(version)
        if (fp.count <= 0) {
            cachedMatrix = null
            return null
        }
        val current = cachedMatrix
        if (current != null &&
            current.version == version &&
            current.invalidationGen == gen &&
            current.count == fp.count &&
            current.idSum == fp.idSum &&
            current.maxIndexedAt == fp.maxIndexedAt
        ) {
            return current
        }
        return matrixMutex.withLock {
            val freshGen = cacheInvalidationCounter.get()
            val freshFp = photoDao.getEmbeddingFingerprint(version)
            if (freshFp.count <= 0) {
                cachedMatrix = null
                return@withLock null
            }
            val latest = cachedMatrix
            if (latest != null &&
                latest.version == version &&
                latest.invalidationGen == freshGen &&
                latest.count == freshFp.count &&
                latest.idSum == freshFp.idSum &&
                latest.maxIndexedAt == freshFp.maxIndexedAt
            ) {
                return@withLock latest
            }
            val rows = photoDao.getEmbeddingsByVersion(version)
            if (rows.isEmpty()) {
                cachedMatrix = null
                return@withLock null
            }
            val dim = rows.first().embedding.size / 2
            if (dim <= 0) {
                cachedMatrix = null
                return@withLock null
            }
            val validRows = rows.filter { it.embedding.size == dim * 2 }
            val count = validRows.size
            val idToIndex = HashMap<Long, Int>((count / 0.75f).toInt() + 16)
            val packed = ShortArray(count * dim)
            var outPos = 0
            validRows.forEachIndexed { rowIdx, row ->
                idToIndex[row.mediaId] = rowIdx
                val bytes = row.embedding
                var byteIdx = 0
                for (d in 0 until dim) {
                    val lo = bytes[byteIdx].toInt() and 0xFF
                    val hi = bytes[byteIdx + 1].toInt() shl 8
                    packed[outPos++] = (hi or lo).toShort()
                    byteIdx += 2
                }
            }
            EmbeddingMatrix(
                version = version,
                dim = dim,
                count = count,
                idSum = freshFp.idSum,
                maxIndexedAt = freshFp.maxIndexedAt,
                invalidationGen = freshGen,
                idToIndex = idToIndex,
                packedVectors = packed
            ).also { cachedMatrix = it }
        }
    }

    suspend fun search(filter: SearchFilter): SearchResponse = withContext(Dispatchers.Default) {
        val syntax = parseDiscordPrefixes(filter.query)

        val effectiveScope = syntax.scope ?: filter.scope
        val effectiveSourceType = syntax.sourceType ?: filter.sourceType ?: if (syntax.onlyScreenshots ?: filter.onlyScreenshots) {
            PhotoSourceType.SCREENSHOT
        } else {
            null
        }
        val effectiveScreenshots = effectiveSourceType == PhotoSourceType.SCREENSHOT
        val effectiveWithText = syntax.onlyWithText ?: filter.onlyWithText
        val rawCityOrVenue = syntax.cityName ?: filter.cityName
        val effectiveBucket = syntax.bucketName ?: filter.bucketName
        val effectiveTimeRange = syntax.timeRange ?: filter.timeRange
        val effectiveStart = syntax.customStartMillis ?: filter.customStartMillis
        val effectiveEnd = syntax.customEndMillis ?: filter.customEndMillis

        // 僅在 地點: 精準命中場館名稱或別名時，才改以 GPS 座標半徑過濾，
        // 避免「地點:台北 / 台中 / 高雄」被 venue.name.contains 劫持成單一場館
        val matchedVenue = rawCityOrVenue?.trim()?.takeIf { it.isNotEmpty() }?.let { target ->
            knowledgePackManager.snapshot.value.venues.firstOrNull { venue ->
                venue.name.equals(target, ignoreCase = true) ||
                    venue.aliases.any { it.equals(target, ignoreCase = true) }
            }
        }
        val sqlCityFilter = if (matchedVenue != null) null else rawCityOrVenue
        val cityTrimmed = sqlCityFilter?.trim()?.takeIf { it.isNotEmpty() }
        val cityAliases = cityTrimmed?.let { PlaceNameLocalizer.aliasesForQuery(it) }.orEmpty()
        val requiresKotlinCityFilter = cityTrimmed != null && (
            cityAliases.size > 1 ||
                cityTrimmed.contains('·') ||
                PlaceNameLocalizer.toChineseLabel(cityTrimmed) != cityTrimmed
            )
        val daoCityFilter = if (requiresKotlinCityFilter) null else sqlCityFilter

        val (fromMillis, toMillis) = effectiveTimeRange.toMillisRange(
            customStart = effectiveStart,
            customEnd = effectiveEnd
        )

        val rawCandidates: List<PhotoSearchRow> = photoDao.filterPhotosLite(
            onlyScreenshots = effectiveScreenshots,
            onlyWithText = effectiveWithText,
            cityName = daoCityFilter,
            bucketName = effectiveBucket,
            categoryKey = filter.categoryKey,
            fromMillis = fromMillis,
            toMillis = toMillis,
            sourceType = effectiveSourceType?.key
        )
        val candidates = when {
            matchedVenue != null -> rawCandidates.filter { photo ->
                val lat = photo.latitude
                val lon = photo.longitude
                lat != null && lon != null && OfflineQueryParser.distanceMeters(
                    lat, lon, matchedVenue.lat, matchedVenue.lon
                ) <= matchedVenue.radiusMeters
            }
            requiresKotlinCityFilter && cityTrimmed != null -> rawCandidates.filter { photo ->
                PlaceNameLocalizer.matchesLocation(photo.cityName, cityTrimmed) ||
                    PlaceNameLocalizer.matchesLocation(photo.countryName, cityTrimmed)
            }
            else -> rawCandidates
        }

        val residualText = syntax.residualQuery.trim()
        val parsedBase = if (effectiveScope == SearchScope.ALL || effectiveScope == SearchScope.EVENT_PLACE) {
            OfflineQueryParser.parse(
                rawQuery = residualText,
                snapshot = knowledgePackManager.snapshot.value,
                dismissedKeys = filter.dismissedInferenceKeys
            )
        } else {
            ParsedQuery(rawQuery = residualText, residualQuery = residualText)
        }

        if (residualText.isBlank()) {
            return@withContext SearchResponse(
                items = candidates.map { SearchResultItem(photo = it.toLightPhotoEntity(), score = 1f, matchReason = "") },
                parsedQuery = parsedBase,
                highlightTerms = emptyList()
            )
        }

        val extraChips = mutableListOf<InferredChip>()

        // Fast-path A：整句精準為來源詞（例如「截圖」「螢幕截圖」），< 5 ms 直接回傳，不走語意模型
        if (effectiveScope == SearchScope.ALL && effectiveSourceType == null) {
            val fastSource = QueryIntentDetector.resolveExactSourceType(residualText)
            if (fastSource != null) {
                val chipKey = "auto_source_${fastSource.key}"
                if (chipKey !in filter.dismissedInferenceKeys) {
                    val matched = candidates.filter { row ->
                        row.sourceType == fastSource.key ||
                            (fastSource == PhotoSourceType.SCREENSHOT && row.isScreenshot)
                    }
                    extraChips += InferredChip(chipKey, "已直接篩選：${fastSource.label}")
                    return@withContext SearchResponse(
                        items = matched.map {
                            SearchResultItem(
                                photo = it.toLightPhotoEntity(),
                                score = 1.0f,
                                matchReason = fastSource.label
                            )
                        },
                        parsedQuery = parsedBase.copy(chips = parsedBase.chips + extraChips),
                        highlightTerms = emptyList()
                    )
                }
            }
        }

        val queryTerms = splitExactTerms(
            if (parsedBase.hasInferences && parsedBase.residualQuery.isNotBlank()) parsedBase.residualQuery else residualText
        )

        // Fast-path B：偵測純地點查詢或複合「地點 + 內容」查詢（如「雲林」「雲林 美食」）
        var skipSemanticForPurePlace = false
        var placeStrippedSemanticTarget: String? = null
        val scored = HashMap<Long, MutableScore>()

        if (effectiveScope == SearchScope.ALL && rawCityOrVenue == null) {
            val knownPlaces = rememberKnownPlaces(candidates)
            val fullPlace = QueryIntentDetector.resolveExactPlace(residualText, knownPlaces)
            val fullPlaceKey = fullPlace?.let { "auto_loc_$it" }
            if (fullPlace != null && fullPlaceKey !in filter.dismissedInferenceKeys) {
                val displayPlace = PlaceNameLocalizer.toChineseLabel(fullPlace).ifBlank { fullPlace }
                extraChips += InferredChip(fullPlaceKey!!, "📍 地點：$displayPlace")
                skipSemanticForPurePlace = true
                for (photo in candidates) {
                    if (PlaceNameLocalizer.matchesLocation(photo.cityName, fullPlace) ||
                        PlaceNameLocalizer.matchesLocation(photo.countryName, fullPlace)
                    ) {
                        val entry = scored.getOrPut(photo.mediaId) { MutableScore() }
                        entry.locationScore = maxOf(entry.locationScore, 0.95f)
                    }
                }
            } else if (queryTerms.size >= 2) {
                val placeTerms = queryTerms.filter { QueryIntentDetector.resolveExactPlace(it, knownPlaces) != null }
                val contentTerms = queryTerms.filterNot { it in placeTerms }
                if (placeTerms.isNotEmpty() && contentTerms.isNotEmpty()) {
                    val activePlaceTerms = placeTerms.filter { "auto_loc_$it" !in filter.dismissedInferenceKeys }
                    if (activePlaceTerms.isNotEmpty()) {
                        for (pt in activePlaceTerms) {
                            val displayPlace = PlaceNameLocalizer.toChineseLabel(pt).ifBlank { pt }
                            extraChips += InferredChip("auto_loc_$pt", "📍 地點：$displayPlace")
                        }
                        for (photo in candidates) {
                            val hitAllPlaces = activePlaceTerms.all { pt ->
                                PlaceNameLocalizer.matchesLocation(photo.cityName, pt) ||
                                    PlaceNameLocalizer.matchesLocation(photo.countryName, pt)
                            }
                            if (hitAllPlaces) {
                                val entry = scored.getOrPut(photo.mediaId) { MutableScore() }
                                entry.locationScore = maxOf(entry.locationScore, 0.65f)
                            }
                        }
                        placeStrippedSemanticTarget = contentTerms.joinToString(" ")
                    }
                }
            }
        }

        val parsed = if (extraChips.isNotEmpty()) {
            parsedBase.copy(chips = parsedBase.chips + extraChips)
        } else {
            parsedBase
        }

        val highlightTerms = if (effectiveScope == SearchScope.ALL || effectiveScope == SearchScope.TEXT) {
            queryTerms
        } else {
            emptyList()
        }

        val candidateMap = candidates.associateBy { it.mediaId }

        // 0. 使用者自訂命名的「事件膠囊」直接比對（例：搜「FF48外拍」「燒肉局」直接整場叫出）
        if (effectiveScope == SearchScope.ALL || effectiveScope == SearchScope.EVENT_PLACE) {
            val labels = eventLabelDao.getAll()
            val matchedEvents = labels.filter { lbl ->
                lbl.customTitle.contains(residualText, ignoreCase = true) ||
                    queryTerms.all { term -> lbl.customTitle.contains(term, ignoreCase = true) }
            }
            if (matchedEvents.isNotEmpty()) {
                for (photo in candidates) {
                    if (matchedEvents.any { photo.dateTakenMillis in it.startMillis..it.endMillis }) {
                        val entry = scored.getOrPut(photo.mediaId) { MutableScore() }
                        entry.timeScore = maxOf(entry.timeScore, 0.90f)
                    }
                }
            }
        }

        // 1. 活動／節日／場館知識包推斷加權（Soft Boost）
        if (parsed.hasInferences && (effectiveScope == SearchScope.ALL || effectiveScope == SearchScope.EVENT_PLACE)) {
            val cal = Calendar.getInstance()
            for (photo in candidates) {
                var timeBoost = 0f
                var locBoost = 0f

                if (parsed.dateRanges.any { photo.dateTakenMillis in it.startMillis..it.endMillis }) {
                    timeBoost = 0.60f
                } else if (parsed.monthRules.isNotEmpty()) {
                    cal.timeInMillis = photo.dateTakenMillis
                    val month = cal.get(Calendar.MONTH) + 1
                    if (parsed.monthRules.any { month in it.months }) {
                        timeBoost = 0.35f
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
                    if (nearAny) locBoost = 0.60f
                }

                if (timeBoost > 0f || locBoost > 0f) {
                    val entry = scored.getOrPut(photo.mediaId) { MutableScore() }
                    entry.timeScore = maxOf(entry.timeScore, timeBoost)
                    entry.locationScore = maxOf(entry.locationScore, locBoost)
                }
            }
        }

        // 2. 精準詞組 OCR 與基本欄位檢索（AND 邏輯，絕不使用單字 OR）
        if (queryTerms.isNotEmpty() && (effectiveScope == SearchScope.ALL || effectiveScope == SearchScope.TEXT)) {
            for (photo in candidates) {
                val ocr = photo.ocrText
                val allInOcr = ocr.isNotBlank() && queryTerms.all { term ->
                    ocr.contains(term, ignoreCase = true)
                }
                if (allInOcr) {
                    val entry = scored.getOrPut(photo.mediaId) { MutableScore() }
                    entry.ocrScore = 0.85f
                    entry.snippet = extractSnippet(ocr, queryTerms.first())
                } else if (effectiveScope == SearchScope.ALL) {
                    val allInMeta = queryTerms.all { term ->
                        photo.displayName.contains(term, ignoreCase = true) ||
                            PlaceNameLocalizer.matchesLocation(photo.cityName, term) ||
                            PlaceNameLocalizer.matchesLocation(photo.countryName, term) ||
                            photo.bucketName.contains(term, ignoreCase = true)
                    }
                    if (allInMeta) {
                        val entry = scored.getOrPut(photo.mediaId) { MutableScore() }
                        entry.ocrScore = 0.45f
                    }
                }
            }
        }

        // 3. 地點純文字比對（當使用者選「活動／地點」模式且知識包尚未收錄該城市/地點時）
        if (queryTerms.isNotEmpty() && effectiveScope == SearchScope.EVENT_PLACE) {
            for (photo in candidates) {
                val hitCity = queryTerms.all { term ->
                    PlaceNameLocalizer.matchesLocation(photo.cityName, term) ||
                        PlaceNameLocalizer.matchesLocation(photo.countryName, term)
                }
                if (hitCity) {
                    val entry = scored.getOrPut(photo.mediaId) { MutableScore() }
                    entry.locationScore = maxOf(entry.locationScore, 0.55f)
                }
            }
        }

        // 4. 端側多模態語意向量＋預設分類檢索（扁平 ShortArray 記憶體索引 + 多提示詞集成 + 自適應 Z-score 截斷）
        if (!skipSemanticForPurePlace && (effectiveScope == SearchScope.ALL || effectiveScope == SearchScope.CONTENT)) {
            val semanticTarget = placeStrippedSemanticTarget
                ?: if (parsed.hasInferences) parsed.residualQuery else residualText
            if (semanticTarget.isNotBlank()) {
                val semanticTerms = splitExactTerms(semanticTarget)
                // 先比對已歸類主題顯示名稱（獨立欄位 categoryScore）
                for (photo in candidates) {
                    val catKey = photo.categoryKey ?: continue
                    val catLabel = DefaultCategories.displayNameFor(catKey)
                    if (semanticTerms.any { catLabel.contains(it, ignoreCase = true) || catKey.equals(it, ignoreCase = true) }) {
                        val entry = scored.getOrPut(photo.mediaId) { MutableScore() }
                        entry.categoryScore = maxOf(entry.categoryScore, 0.38f)
                    }
                }

                val queryVector = encodeSemanticQuery(semanticTarget)
                if (queryVector != null) {
                    val cfg = embedder.config
                    val matrix = ensureEmbeddingMatrix(cfg.version)
                    if (matrix != null) {
                        val threshold = maxOf(filter.minSimilarity, cfg.minSimilarity)
                        val simIds = LongArray(candidates.size)
                        val simVals = FloatArray(candidates.size)
                        var simCount = 0
                        var maxSemantic = Float.NEGATIVE_INFINITY
                        var sumSim = 0.0
                        var sumSq = 0.0

                        for (photo in candidates) {
                            if (photo.embeddingVersion != cfg.version) continue
                            val sim = matrix.dot(queryVector, photo.mediaId) ?: continue
                            simIds[simCount] = photo.mediaId
                            simVals[simCount] = sim
                            simCount++
                            sumSim += sim
                            sumSq += (sim * sim).toDouble()
                            if (sim > maxSemantic) maxSemantic = sim
                        }

                        if (simCount > 0 && maxSemantic >= 0.060f) {
                            val mean = (sumSim / simCount).toFloat()
                            val variance = (sumSq / simCount - (mean * mean)).coerceAtLeast(0.0)
                            val std = sqrt(variance).toFloat()
                            val relativeCutoff = maxSemantic * cfg.relativeScoreRatio
                            val statisticalCutoff = if (simCount >= 25) {
                                mean + 1.30f * std
                            } else {
                                0f
                            }
                            val cutoff = maxOf(threshold, relativeCutoff, statisticalCutoff)
                            val highCutoff = maxOf(cutoff, maxSemantic * 0.85f)

                            for (i in 0 until simCount) {
                                val sim = simVals[i]
                                if (sim >= cutoff) {
                                    val entry = scored.getOrPut(simIds[i]) { MutableScore() }
                                    entry.semanticScore = maxOf(entry.semanticScore, sim)
                                    if (sim >= highCutoff) {
                                        entry.isHighSemantic = true
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        val resultsRaw = scored.entries
            .mapNotNull { (id, s) ->
                val photo = candidateMap[id] ?: return@mapNotNull null
                val total = s.ocrScore + s.semanticScore + s.categoryScore + s.timeScore + s.locationScore
                SearchResultItem(
                    photo = photo.toLightPhotoEntity(),
                    score = total,
                    matchReason = buildMatchReason(s),
                    matchedSnippet = s.snippet
                )
            }
            .sortedWith(
                compareByDescending<SearchResultItem> { it.score }
                    .thenByDescending { it.photo.dateTakenMillis }
            )

        // QA-29：回傳前再次核對最新可見性，避免在途搜尋將剛撤權的照片回填至 UI
        val results = if (resultsRaw.isEmpty()) {
            resultsRaw
        } else {
            val stillVisibleIds = HashSet<Long>(resultsRaw.size)
            resultsRaw.map { it.photo.mediaId }.chunked(500).forEach { chunk ->
                stillVisibleIds.addAll(photoDao.getVisibleIds(chunk))
            }
            resultsRaw.filter { it.photo.mediaId in stillVisibleIds }
        }

        SearchResponse(
            items = results,
            parsedQuery = parsed,
            highlightTerms = highlightTerms
        )
    }

    private fun rememberKnownPlaces(candidates: List<PhotoSearchRow>): Set<String> {
        val set = HashSet<String>()
        for (c in candidates) {
            c.cityName?.takeIf { it.isNotBlank() }?.let { set.add(it) }
            c.countryName?.takeIf { it.isNotBlank() }?.let { set.add(it) }
        }
        return set
    }

    private suspend fun encodeSemanticQuery(target: String): FloatArray? {
        val trimmed = target.trim()
        if (trimmed.isEmpty()) return null
        val lower = trimmed.lowercase()
        val hasCjk = trimmed.any { it.code in 0x3400..0x9FFF }
        // 合併為單一高效率雙語提示詞，將 CPU Transformer 推論延遲降低 2～3 倍
        val prompt = when {
            lower in setOf("人", "人物", "合照", "人像", "自拍", "朋友", "people", "person", "portrait") ->
                "一張${trimmed}的照片, people, person, portrait"
            lower in setOf("美食", "食物", "聚餐", "吃飯", "餐點", "料理", "飲料", "food", "meal") ->
                "一張${trimmed}的照片, delicious food, meal, dining"
            lower in setOf("cosplay", "cos", "coser", "動漫", "角色") ->
                "一張${trimmed}的照片, cosplay costume anime character portrait"
            lower in setOf("風景", "山", "海", "海邊", "日落", "天空", "landscape", "nature") ->
                "一張${trimmed}的照片, scenic landscape nature view"
            lower in setOf("貓", "貓咪", "cat") ->
                "一張${trimmed}的照片, cute cat"
            lower in setOf("狗", "狗狗", "dog") ->
                "一張${trimmed}的照片, cute dog"
            lower in setOf("夜景", "夜晚", "night") ->
                "一張${trimmed}的照片, night city lights view"
            lower in setOf("旅遊", "街景", "建築", "travel") ->
                "一張${trimmed}的照片, travel landmark street"
            hasCjk -> "一張${trimmed}的照片"
            else -> "a photo of $trimmed"
        }
        return embedder.encodeText(prompt)
    }

    suspend fun evaluateSmartAlbum(album: SmartAlbumEntity): SearchResponse {
        val scope = runCatching { SearchScope.valueOf(album.scopeName) }.getOrDefault(SearchScope.ALL)
        val sourceType = PhotoSourceType.fromKey(album.sourceFilter)
            ?: if (album.onlyScreenshots) PhotoSourceType.SCREENSHOT else null
        val effectiveMinSimilarity = if (embedder.config.version >= 2 && album.minSimilarity >= 0.095f) {
            embedder.config.minSimilarity
        } else {
            album.minSimilarity
        }
        return search(
            SearchFilter(
                query = album.queryText,
                scope = scope,
                onlyScreenshots = sourceType == PhotoSourceType.SCREENSHOT,
                sourceType = sourceType,
                onlyWithText = album.onlyWithText,
                cityName = album.cityFilter,
                bucketName = album.bucketFilter,
                minSimilarity = effectiveMinSimilarity
            )
        )
    }

    /** 順藤摸瓜：撈出與某張線索照片前後 ±windowHours 小時內拍攝的同場照片 */
    suspend fun findSameSessionPhotos(
        anchor: PhotoEntity,
        windowHours: Long = 4L
    ): List<SearchResultItem> = withContext(Dispatchers.Default) {
        val delta = windowHours * 60L * 60L * 1000L
        val photos = photoDao.getPhotosInTimeWindow(
            startMillis = anchor.dateTakenMillis - delta,
            endMillis = anchor.dateTakenMillis + delta
        )
        photos.map { photo ->
            SearchResultItem(
                photo = photo,
                score = if (photo.mediaId == anchor.mediaId) 2f else 1f,
                matchReason = if (photo.mediaId == anchor.mediaId) "目前照片" else "同場拍攝"
            )
        }
    }

    /** 順藤摸瓜：複用本機 embedding 找出視覺最相似的照片（排除自己） */
    suspend fun findSimilarByEmbedding(
        anchor: PhotoEntity,
        topK: Int = 40,
        minCosine: Float = 0.65f
    ): List<SearchResultItem> = withContext(Dispatchers.Default) {
        val targetVersion = embedder.config.version
        if (anchor.embeddingVersion != targetVersion) return@withContext emptyList()
        val anchorBytes = anchor.embedding ?: photoDao.getPhoto(anchor.mediaId)?.embedding ?: return@withContext emptyList()
        val anchorVec = EmbeddingCodec.decode(anchorBytes)
        val matrix = ensureEmbeddingMatrix(targetVersion) ?: return@withContext emptyList()
        val matches = matrix.idToIndex.keys.mapNotNull { mediaId ->
            if (mediaId == anchor.mediaId) return@mapNotNull null
            val sim = matrix.dot(anchorVec, mediaId) ?: return@mapNotNull null
            if (sim >= minCosine) mediaId to sim else null
        }.sortedByDescending { it.second }.take(topK)

        if (matches.isEmpty()) return@withContext emptyList()
        val photoMap = photoDao.getPhotosByIds(matches.map { it.first }).associateBy { it.mediaId }
        matches.mapNotNull { (id, sim) ->
            val photo = photoMap[id] ?: return@mapNotNull null
            val label = when {
                sim >= 0.85f -> "極為相似"
                sim >= 0.75f -> "高度相似"
                else -> "畫面相似"
            }
            SearchResultItem(photo = photo, score = sim, matchReason = label)
        }
    }

    private fun splitExactTerms(raw: String): List<String> =
        raw.trim()
            .split(Regex("\\s+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

    private fun extractSnippet(ocrText: String, target: String, contextChars: Int = 12): String {
        val singleLine = ocrText.replace('\n', ' ').replace(Regex("\\s+"), " ").trim()
        val idx = singleLine.indexOf(target, ignoreCase = true)
        if (idx < 0) return ""
        val start = (idx - contextChars).coerceAtLeast(0)
        val end = (idx + target.length + contextChars).coerceAtMost(singleLine.length)
        val prefix = if (start > 0) "…" else ""
        val suffix = if (end < singleLine.length) "…" else ""
        return prefix + singleLine.substring(start, end) + suffix
    }

    private fun buildMatchReason(s: MutableScore): String {
        val parts = buildList {
            if (s.timeScore > 0f && s.locationScore > 0f) {
                add("時間＋地點")
            } else {
                if (s.timeScore > 0f) add("活動時間")
                if (s.locationScore > 0f) add("地點相符")
            }
            if (s.ocrScore > 0f) add("文字命中")
            if (s.categoryScore > 0f) add("主題相符")
            if (s.semanticScore > 0f) {
                val label = when {
                    s.isHighSemantic || s.semanticScore >= 0.14f -> "高度相符"
                    s.semanticScore >= 0.095f -> "內容相符"
                    else -> "內容相關"
                }
                add(label)
            }
        }
        return parts.take(2).joinToString("·")
    }

    private data class PrefixSyntax(
        val residualQuery: String,
        val scope: SearchScope? = null,
        val onlyScreenshots: Boolean? = null,
        val sourceType: PhotoSourceType? = null,
        val onlyWithText: Boolean? = null,
        val cityName: String? = null,
        val bucketName: String? = null,
        val timeRange: TimeRangeFilter? = null,
        val customStartMillis: Long? = null,
        val customEndMillis: Long? = null
    )

    private fun parseDiscordPrefixes(raw: String): PrefixSyntax {
        if (!raw.contains(':') && !raw.contains('：')) {
            return PrefixSyntax(residualQuery = raw)
        }

        var scope: SearchScope? = null
        var onlyScreenshots: Boolean? = null
        var sourceType: PhotoSourceType? = null
        var onlyWithText: Boolean? = null
        var cityName: String? = null
        var bucketName: String? = null
        var timeRange: TimeRangeFilter? = null
        var customStart: Long? = null
        var customEnd: Long? = null

        val residualTokens = mutableListOf<String>()
        val tokens = tokenizeRespectingQuotes(raw.trim())
        for (tok in tokens) {
            val sepIdx = tok.indexOfAny(charArrayOf(':', '：'))
            if (sepIdx <= 0 || sepIdx == tok.lastIndex) {
                residualTokens += tok
                continue
            }
            val key = tok.substring(0, sepIdx).lowercase()
            val value = unquoteValue(tok.substring(sepIdx + 1))
            if (value.isEmpty()) continue
            when (key) {
                "範圍", "scope" -> when {
                    value.contains("文") || value.equals("text", true) -> scope = SearchScope.TEXT
                    value.contains("內") || value.equals("content", true) -> scope = SearchScope.CONTENT
                    value.contains("活") || value.contains("地") || value.equals("event", true) -> scope = SearchScope.EVENT_PLACE
                    else -> scope = SearchScope.ALL
                }
                "類型", "type" -> when {
                    value.contains("相機") || value.contains("實拍") || value.equals("camera", true) -> {
                        sourceType = PhotoSourceType.CAMERA
                    }
                    value.contains("下載") || value.contains("存圖") ||
                        value.equals("download", true) || value.equals("downloaded", true) -> {
                        sourceType = PhotoSourceType.DOWNLOADED
                    }
                    value.contains("截圖") || value.equals("screenshot", true) -> {
                        sourceType = PhotoSourceType.SCREENSHOT
                        onlyScreenshots = true
                    }
                    value.contains("文字") || value.equals("text", true) -> onlyWithText = true
                    else -> residualTokens += tok
                }
                "地點", "loc", "city" -> cityName = value
                "資料夾", "folder", "bucket" -> bucketName = value
                "時間", "time", "date" -> when {
                    value.contains("7天") || value.contains("7日") -> timeRange = TimeRangeFilter.LAST_7_DAYS
                    value.contains("30天") || value.contains("30日") -> timeRange = TimeRangeFilter.LAST_30_DAYS
                    value.contains("今年") -> timeRange = TimeRangeFilter.THIS_YEAR
                    value.contains("去年") -> timeRange = TimeRangeFilter.LAST_YEAR
                    value.contains('~') -> {
                        val parts = value.split('~')
                        if (parts.size == 2) {
                            val s = parseFlexibleDateStart(parts[0].trim())
                            val e = parseFlexibleDateEnd(parts[1].trim())
                            if (s != null || e != null) {
                                timeRange = TimeRangeFilter.CUSTOM
                                customStart = s
                                customEnd = e
                            }
                        }
                    }
                    else -> residualTokens += tok
                }
                else -> residualTokens += tok
            }
        }

        return PrefixSyntax(
            residualQuery = residualTokens.joinToString(" "),
            scope = scope,
            onlyScreenshots = onlyScreenshots,
            sourceType = sourceType,
            onlyWithText = onlyWithText,
            cityName = cityName,
            bucketName = bucketName,
            timeRange = timeRange,
            customStartMillis = customStart,
            customEndMillis = customEnd
        )
    }

    private fun tokenizeRespectingQuotes(raw: String): List<String> {
        val tokens = mutableListOf<String>()
        val sb = StringBuilder()
        var inQuote: Char? = null
        for (ch in raw) {
            when {
                inQuote != null -> {
                    sb.append(ch)
                    if (ch == inQuote) inQuote = null
                }
                ch == '"' || ch == '\'' -> {
                    inQuote = ch
                    sb.append(ch)
                }
                ch.isWhitespace() -> {
                    if (sb.isNotEmpty()) {
                        tokens.add(sb.toString())
                        sb.setLength(0)
                    }
                }
                else -> sb.append(ch)
            }
        }
        if (sb.isNotEmpty()) {
            tokens.add(sb.toString())
        }
        return tokens
    }

    private fun unquoteValue(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.length >= 2 &&
            ((trimmed.startsWith('"') && trimmed.endsWith('"')) ||
                (trimmed.startsWith('\'') && trimmed.endsWith('\'')))
        ) {
            return trimmed.substring(1, trimmed.length - 1).trim()
        }
        if (trimmed.startsWith('"') || trimmed.startsWith('\'')) {
            return trimmed.substring(1).trim()
        }
        return trimmed
    }

    private fun parseFlexibleDateStart(input: String): Long? = runCatching {
        val pattern = if (input.length == 7) "yyyy-MM" else "yyyy-MM-dd"
        val fmt = SimpleDateFormat(pattern, Locale.US).apply { timeZone = TimeZone.getDefault() }
        fmt.parse(input)?.time
    }.getOrNull()

    private fun parseFlexibleDateEnd(input: String): Long? = runCatching {
        val start = parseFlexibleDateStart(input) ?: return null
        val cal = Calendar.getInstance().apply { timeInMillis = start }
        if (input.length == 7) {
            cal.set(Calendar.DAY_OF_MONTH, cal.getActualMaximum(Calendar.DAY_OF_MONTH))
        }
        cal.set(Calendar.HOUR_OF_DAY, 23)
        cal.set(Calendar.MINUTE, 59)
        cal.set(Calendar.SECOND, 59)
        cal.set(Calendar.MILLISECOND, 999)
        cal.timeInMillis
    }.getOrNull()

    private data class MutableScore(
        var ocrScore: Float = 0f,
        var semanticScore: Float = 0f,
        var isHighSemantic: Boolean = false,
        var categoryScore: Float = 0f,
        var timeScore: Float = 0f,
        var locationScore: Float = 0f,
        var snippet: String = ""
    )

    companion object {
        private const val INV_INT16_SCALE = 1f / 32767f
    }
}
