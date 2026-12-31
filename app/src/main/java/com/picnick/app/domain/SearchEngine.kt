package com.picnick.app.domain

import android.os.SystemClock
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
import com.picnick.app.data.local.PhotoVisibilityStamp
import com.picnick.app.data.local.SmartAlbumEntity
import com.picnick.app.data.local.VisibleIndexFingerprint
import com.picnick.app.data.media.MediaAccessLevel
import com.picnick.app.data.media.SourceAppClassifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext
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
    val sourceApp: String? = null,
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
            sourceApp != null ||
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

/** 一次搜尋實際執行到的階段；不含查詢內容，沒有執行的階段不會回報。 */
enum class SearchStage {
    PREPARING,
    MATCHING_TEXT_AND_PLACE,
    UNDERSTANDING_QUERY,
    COMPARING_PHOTOS,
    VERIFYING
}

/**
 * 混合檢索引擎：
 * - 支援 Discord 風格前綴語法：`範圍:`、`類型:`、`地點:`、`資料夾:`、`時間:YYYY-MM~YYYY-MM`
 * - 支援 SearchScope（全部 / 僅文字 / 僅內容 / 活動／地點）
 * - OCR 改採完整詞組 AND 精準匹配，徹底消除單字 OR 造成的無關雜訊
 */
class HybridSearchEngine @JvmOverloads constructor(
    private val photoDao: PhotoDao,
    private val embedder: MultimodalEmbedder,
    private val knowledgePackManager: KnowledgePackManager,
    private val eventLabelDao: EventLabelDao,
    private val isVisualConceptLexiconEnabled: () -> Boolean = { true },
    private val nanoTimeProvider: () -> Long = { SystemClock.elapsedRealtimeNanos() },
    val searchResultCache: SearchResultCache = SearchResultCache(),
    private val isSearchResultCacheEnabled: () -> Boolean = { true },
    private val currentAccessLevel: () -> MediaAccessLevel = { MediaAccessLevel.FULL }
) {
    internal var nowMillisProvider: () -> Long = { System.currentTimeMillis() }
    internal var timeZoneIdProvider: () -> String = { TimeZone.getDefault().id }
    internal val vectorScanCount = AtomicLong(0L)
    internal val fingerprintQueryCount = AtomicLong(0L)
    internal val l2CachedHitAllocations = AtomicLong(0L)
    private class EmbeddingMatrix(
        val version: Int,
        val dim: Int,
        val count: Int,
        val idSum: Long,
        val maxIndexedAt: Long,
        val instanceIdSum: Long,
        val versionSum: Long,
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

    @Volatile
    private var lastKnownPlaces: Set<String> = emptySet()

    fun invalidateEmbeddingCache() {
        cacheInvalidationCounter.incrementAndGet()
        cachedMatrix = null
        searchResultCache.clear()
    }

    fun clearResultCache() {
        cacheInvalidationCounter.incrementAndGet()
        searchResultCache.clear()
    }

    fun bumpIndexGeneration() {
        cacheInvalidationCounter.incrementAndGet()
    }

    fun resultCacheStats(): SearchResultCacheStats = searchResultCache.stats()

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
            current.maxIndexedAt == fp.maxIndexedAt &&
            current.instanceIdSum == fp.instanceIdSum &&
            current.versionSum == fp.versionSum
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
                latest.maxIndexedAt == freshFp.maxIndexedAt &&
                latest.instanceIdSum == freshFp.instanceIdSum &&
                latest.versionSum == freshFp.versionSum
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
                instanceIdSum = freshFp.instanceIdSum,
                versionSum = freshFp.versionSum,
                invalidationGen = freshGen,
                idToIndex = idToIndex,
                packedVectors = packed
            ).also { cachedMatrix = it }
        }
    }

    fun willAttemptSemanticInference(filter: SearchFilter): Boolean {
        if (!embedder.isReady) return false
        val syntax = parseDiscordPrefixes(filter.query)
        val effectiveScope = syntax.scope ?: filter.scope
        if (effectiveScope != SearchScope.ALL && effectiveScope != SearchScope.CONTENT) return false
        val residualText = syntax.residualQuery.trim()
        if (residualText.isBlank()) return false

        val effectiveSourceType = syntax.sourceType ?: filter.sourceType ?: if (syntax.onlyScreenshots ?: filter.onlyScreenshots) {
            PhotoSourceType.SCREENSHOT
        } else {
            null
        }
        if (effectiveScope == SearchScope.ALL && effectiveSourceType == null) {
            val fastSource = QueryIntentDetector.resolveExactSourceType(residualText)
            if (fastSource != null && "auto_source_${fastSource.key}" !in filter.dismissedInferenceKeys) {
                return false
            }
        }

        val parsed = if (effectiveScope == SearchScope.ALL) {
            OfflineQueryParser.parse(
                rawQuery = residualText,
                snapshot = knowledgePackManager.snapshot.value,
                dismissedKeys = filter.dismissedInferenceKeys
            )
        } else {
            ParsedQuery(rawQuery = residualText, residualQuery = residualText)
        }

        val rawCityOrVenue = syntax.cityName ?: filter.cityName
        var skipSemantic = false
        var placeStrippedTarget: String? = null
        if (effectiveScope == SearchScope.ALL && rawCityOrVenue == null) {
            val knownPlaces = lastKnownPlaces
            val fullPlace = QueryIntentDetector.resolveExactPlace(residualText, knownPlaces)
            val fullPlaceKey = fullPlace?.let { "auto_loc_$it" }
            if (fullPlace != null && fullPlaceKey !in filter.dismissedInferenceKeys) {
                skipSemantic = true
            } else {
                val queryTerms = splitExactTerms(
                    if (parsed.hasInferences && parsed.residualQuery.isNotBlank()) parsed.residualQuery else residualText
                )
                if (queryTerms.size >= 2) {
                    val placeTerms = queryTerms.filter { QueryIntentDetector.resolveExactPlace(it, knownPlaces) != null }
                    val contentTerms = queryTerms.filterNot { it in placeTerms }
                    if (placeTerms.isNotEmpty() && contentTerms.isNotEmpty()) {
                        val activePlaceTerms = placeTerms.filter { "auto_loc_$it" !in filter.dismissedInferenceKeys }
                        if (activePlaceTerms.isNotEmpty()) {
                            placeStrippedTarget = contentTerms.joinToString(" ")
                        }
                    }
                }
            }
        }
        if (skipSemantic) return false
        val semanticTarget = placeStrippedTarget
            ?: if (parsed.hasInferences) parsed.residualQuery else residualText
        return semanticTarget.isNotBlank()
    }

    suspend fun search(
        filter: SearchFilter,
        onPreliminaryCount: (suspend (Int) -> Unit)? = null,
        onSearchPathResolved: (suspend (Boolean) -> Unit)? = null,
        onStage: (suspend (SearchStage) -> Unit)? = null
    ): SearchResponse = withContext(Dispatchers.Default) {
        val collector = coroutineContext[SearchTelemetryContext]?.collector
        val nonSemanticStartNs = nanoTimeProvider()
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
            nowMillis = nowMillisProvider(),
            customStart = effectiveStart,
            customEnd = effectiveEnd
        )

        val l2Enabled = isSearchResultCacheEnabled()
        val preAccessLevel = currentAccessLevel()
        val preIndexGen = cacheInvalidationCounter.get()
        val needsEventLabels = effectiveScope == SearchScope.ALL || effectiveScope == SearchScope.EVENT_PLACE
        val preEventLabels = if (l2Enabled && needsEventLabels) eventLabelDao.getAll() else null
        val preDbFingerprint = if (l2Enabled && preAccessLevel != MediaAccessLevel.NONE) {
            fingerprintQueryCount.incrementAndGet()
            photoDao.getVisibleIndexFingerprint()
        } else {
            null
        }
        val preEventLabelsFp = if (preEventLabels != null) computeEventLabelsFingerprint(preEventLabels) else 0L
        val l2Key = if (l2Enabled && preAccessLevel != MediaAccessLevel.NONE && preDbFingerprint != null) {
            buildL2CacheKey(
                filter = filter,
                effectiveScope = effectiveScope,
                effectiveScreenshots = effectiveScreenshots,
                effectiveSourceType = effectiveSourceType,
                effectiveWithText = effectiveWithText,
                rawCityOrVenue = rawCityOrVenue,
                effectiveBucket = effectiveBucket,
                effectiveTimeRange = effectiveTimeRange,
                effectiveStart = effectiveStart,
                effectiveEnd = effectiveEnd,
                indexGeneration = preIndexGen,
                dbFingerprint = preDbFingerprint,
                eventLabelsFingerprint = preEventLabelsFp,
                accessLevel = preAccessLevel
            )
        } else {
            null
        }

        if (l2Key != null) {
            val cached = searchResultCache.get(l2Key)
            if (cached != null) {
                val verifyStartNs = nanoTimeProvider()
                val rebuilt = rebuildFromL2Cache(cached)
                collector?.addFinalVerificationNs(nanoTimeProvider() - verifyStartNs)
                if (rebuilt != null &&
                    currentAccessLevel() == preAccessLevel &&
                    cacheInvalidationCounter.get() == preIndexGen &&
                    run {
                        fingerprintQueryCount.incrementAndGet()
                        photoDao.getVisibleIndexFingerprint() == preDbFingerprint
                    }
                ) {
                    onSearchPathResolved?.invoke(cached.isAiInferencePath)
                    collector?.recordL2ResultHit()
                    return@withContext SearchResponse(
                        items = rebuilt,
                        parsedQuery = cached.parsedQuery,
                        highlightTerms = cached.highlightTerms
                    )
                } else {
                    searchResultCache.recordRebuildFallback(l2Key)
                }
            }
        }

        onStage?.invoke(SearchStage.PREPARING)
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
        val baseCandidates = when {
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
        val sourceAppFilter = filter.sourceApp
        val candidates = if (sourceAppFilter == null) {
            baseCandidates
        } else {
            baseCandidates.filter { photo ->
                val rowSourceType = PhotoSourceType.fromKey(photo.sourceType)
                    ?: effectiveSourceType
                    ?: PhotoSourceType.CAMERA
                val resolvedApp = SourceAppClassifier.resolveStoredOrFallback(
                    sourceType = rowSourceType,
                    storedSourceApp = photo.sourceApp,
                    bucketName = photo.bucketName,
                    displayName = photo.displayName
                )
                if (sourceAppFilter == SourceAppClassifier.UNKNOWN_APP_FILTER) {
                    resolvedApp == null
                } else {
                    resolvedApp == sourceAppFilter
                }
            }
        }

        val residualText = syntax.residualQuery.trim()
        val parsedBase = if (effectiveScope == SearchScope.ALL || effectiveScope == SearchScope.EVENT_PLACE) {
            OfflineQueryParser.parse(
                rawQuery = residualText,
                snapshot = knowledgePackManager.snapshot.value,
                dismissedKeys = filter.dismissedInferenceKeys,
                foodAliasesAsHolidays = effectiveScope == SearchScope.EVENT_PLACE
            )
        } else {
            ParsedQuery(rawQuery = residualText, residualQuery = residualText)
        }

        if (residualText.isBlank()) {
            onSearchPathResolved?.invoke(false)
            val rawItems = candidates.map {
                SearchResultItem(photo = it.toLightPhotoEntity(), score = 1f, matchReason = "")
            }
            collector?.addDbAndNonSemanticNs(nanoTimeProvider() - nonSemanticStartNs)
            onStage?.invoke(SearchStage.VERIFYING)
            val verifyStartNs = nanoTimeProvider()
            val verified = verifyVisibleStamps(rawItems)
            collector?.addFinalVerificationNs(nanoTimeProvider() - verifyStartNs)
            return@withContext SearchResponse(
                items = verified,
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
                    onSearchPathResolved?.invoke(false)
                    val matched = candidates.filter { row ->
                        row.sourceType == fastSource.key ||
                            (fastSource == PhotoSourceType.SCREENSHOT && row.isScreenshot)
                    }
                    extraChips += InferredChip(chipKey, "已直接篩選：${fastSource.label}")
                    val rawItems = matched.map {
                        SearchResultItem(
                            photo = it.toLightPhotoEntity(),
                            score = 1.0f,
                            matchReason = fastSource.label
                        )
                    }
                    collector?.addDbAndNonSemanticNs(nanoTimeProvider() - nonSemanticStartNs)
                    onStage?.invoke(SearchStage.VERIFYING)
                    val verifyStartNs = nanoTimeProvider()
                    val verified = verifyVisibleStamps(rawItems)
                    collector?.addFinalVerificationNs(nanoTimeProvider() - verifyStartNs)
                    return@withContext SearchResponse(
                        items = verified,
                        parsedQuery = parsedBase.copy(chips = parsedBase.chips + extraChips),
                        highlightTerms = emptyList()
                    )
                }
            }
        }

        // 「僅內容」範圍不比對文字、活動與地點，故不回報此階段
        if (effectiveScope != SearchScope.CONTENT) {
            onStage?.invoke(SearchStage.MATCHING_TEXT_AND_PLACE)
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
        if (needsEventLabels) {
            val labels = preEventLabels ?: eventLabelDao.getAll()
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
        val semanticTarget = if (!skipSemanticForPurePlace && (effectiveScope == SearchScope.ALL || effectiveScope == SearchScope.CONTENT)) {
            placeStrippedSemanticTarget
                ?: if (parsed.hasInferences) parsed.residualQuery else residualText
        } else {
            ""
        }
        val willRunSemantic = semanticTarget.isNotBlank() && embedder.isReady
        onSearchPathResolved?.invoke(willRunSemantic)

        var reportedCount = 0
        var nonSemanticRecorded = false
        var vectorStartNs = 0L
        if (!skipSemanticForPurePlace && (effectiveScope == SearchScope.ALL || effectiveScope == SearchScope.CONTENT)) {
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

                // S1：僅在確定即將進入語意編碼與向量點積前，將已去重且驗權的初步命中數發布一次
                if (willRunSemantic && scored.isNotEmpty() && onPreliminaryCount != null) {
                    val verifiedCount = countVerifiedScored(scored.keys, candidateMap)
                    if (verifiedCount > 0) {
                        reportedCount = verifiedCount
                        onPreliminaryCount.invoke(verifiedCount)
                    }
                }

                collector?.addDbAndNonSemanticNs(nanoTimeProvider() - nonSemanticStartNs)
                nonSemanticRecorded = true
                if (willRunSemantic) onStage?.invoke(SearchStage.UNDERSTANDING_QUERY)
                val queryVector = encodeSemanticQuery(semanticTarget)
                vectorStartNs = nanoTimeProvider()
                if (queryVector != null) {
                    onStage?.invoke(SearchStage.COMPARING_PHOTOS)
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
                        vectorScanCount.incrementAndGet()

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
                            val peakLift = maxSemantic - mean
                            // QA-42：低信心平坦雜訊（無意義亂碼）防護：
                            // 當全庫最高分低於 0.115 且與背景平均拉不開差距（< 0.020），代表向量呈現平坦雜訊而非真實命中
                            val isFlatLowConfidenceNoise = simCount >= 4 &&
                                maxSemantic < LOW_CONFIDENCE_NOISE_CEILING &&
                                peakLift < FLAT_NOISE_MIN_LIFT
                            if (!isFlatLowConfidenceNoise) {
                                val relativeCutoff = maxSemantic * cfg.relativeScoreRatio
                                val statisticalCutoff = when {
                                    simCount >= 25 -> mean + 1.30f * std
                                    simCount >= 4 && maxSemantic < LOW_CONFIDENCE_NOISE_CEILING -> mean + 0.85f * std
                                    else -> 0f
                                }
                                val cutoff = maxOf(threshold, relativeCutoff, statisticalCutoff)
                                val highStatFloor = if (simCount >= 4 && maxSemantic < 0.18f) {
                                    mean + 1.20f * std
                                } else {
                                    0f
                                }
                                val highCutoff = maxOf(
                                    cutoff,
                                    HIGH_SEMANTIC_ABS_FLOOR,
                                    maxSemantic * 0.88f,
                                    highStatFloor
                                )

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
        }
        if (!nonSemanticRecorded) {
            collector?.addDbAndNonSemanticNs(nanoTimeProvider() - nonSemanticStartNs)
            vectorStartNs = nanoTimeProvider()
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
        collector?.addVectorScanAndRankNs(nanoTimeProvider() - vectorStartNs)

        // QA-35：回傳前核對最新可見性、媒體實例身分與內容版本，擋掉撤權、同秒編輯或同 ID 換圖的舊結果
        onStage?.invoke(SearchStage.VERIFYING)
        val verifyStartNs = nanoTimeProvider()
        // 語意路徑沿用同一輪批次驗證回報真實命中數；驗證期間授權或索引有變動時不回報，避免顯示已失效的數字
        val verifyGen = cacheInvalidationCounter.get()
        val onVerifiedCount: (suspend (Int) -> Unit)? = if (willRunSemantic && onPreliminaryCount != null) {
            { count ->
                if (count > reportedCount &&
                    preAccessLevel != MediaAccessLevel.NONE &&
                    currentAccessLevel() == preAccessLevel &&
                    cacheInvalidationCounter.get() == verifyGen
                ) {
                    reportedCount = count
                    onPreliminaryCount.invoke(count)
                }
            }
        } else {
            null
        }
        val results = verifyVisibleStamps(resultsRaw, onVerifiedCount)
        collector?.addFinalVerificationNs(nanoTimeProvider() - verifyStartNs)

        val response = SearchResponse(
            items = results,
            parsedQuery = parsed,
            highlightTerms = highlightTerms
        )
        if (l2Key != null && isSearchResultCacheEnabled()) {
            // L2 超限短路：超過單筆上限時直接略過，不執行第二次全庫指紋掃描，也不配置任何 CachedSearchHit（絕不截斷結果）
            if (results.size > searchResultCache.maxItemsPerEntry) {
                searchResultCache.recordOversizedSkip()
            } else if (
                currentAccessLevel() == preAccessLevel &&
                preAccessLevel != MediaAccessLevel.NONE &&
                cacheInvalidationCounter.get() == preIndexGen &&
                run {
                    fingerprintQueryCount.incrementAndGet()
                    photoDao.getVisibleIndexFingerprint() == preDbFingerprint
                }
            ) {
                val hits = ArrayList<CachedSearchHit>(results.size)
                var estimatedBytes = 256L + parsed.chips.size * 64L
                for (t in highlightTerms) {
                    estimatedBytes += 24L + t.length * 2L
                }
                var exceededBytes = false
                for (item in results) {
                    estimatedBytes += 48L + item.matchReason.length * 2L
                    if (estimatedBytes > searchResultCache.maxBytes) {
                        exceededBytes = true
                        break
                    }
                    hits.add(
                        CachedSearchHit(
                            mediaId = item.photo.mediaId,
                            mediaInstanceId = item.photo.mediaInstanceId,
                            contentVersion = item.photo.contentVersion,
                            score = item.score,
                            matchReason = item.matchReason
                        )
                    )
                }
                if (exceededBytes) {
                    searchResultCache.recordOversizedSkip()
                } else {
                    l2CachedHitAllocations.addAndGet(hits.size.toLong())
                    val entry = CachedSearchEntry(
                        hits = hits,
                        parsedQuery = parsed,
                        highlightTerms = highlightTerms,
                        isAiInferencePath = !skipSemanticForPurePlace &&
                            (effectiveScope == SearchScope.ALL || effectiveScope == SearchScope.CONTENT) &&
                            embedder.isReady,
                        estimatedBytes = estimatedBytes
                    )
                    searchResultCache.put(l2Key, entry)
                }
            }
        }

        response
    }

    private fun computeEventLabelsFingerprint(labels: List<com.picnick.app.data.local.EventLabelEntity>): Long {
        var h = 17L
        for (l in labels) {
            h = h * 31L + l.eventKey.hashCode()
            h = h * 31L + l.customTitle.hashCode()
            h = h * 31L + l.startMillis
            h = h * 31L + l.endMillis
        }
        return h
    }

    private fun buildL2CacheKey(
        filter: SearchFilter,
        effectiveScope: SearchScope,
        effectiveScreenshots: Boolean,
        effectiveSourceType: PhotoSourceType?,
        effectiveWithText: Boolean,
        rawCityOrVenue: String?,
        effectiveBucket: String?,
        effectiveTimeRange: TimeRangeFilter,
        effectiveStart: Long?,
        effectiveEnd: Long?,
        indexGeneration: Long,
        dbFingerprint: VisibleIndexFingerprint,
        eventLabelsFingerprint: Long,
        accessLevel: MediaAccessLevel
    ): SearchResultCacheKey {
        val tzId = timeZoneIdProvider()
        val (resolvedFrom, resolvedTo) = when (effectiveTimeRange) {
            TimeRangeFilter.ALL -> null to null
            TimeRangeFilter.CUSTOM -> effectiveStart to effectiveEnd
            else -> {
                val cal = Calendar.getInstance(TimeZone.getTimeZone(tzId)).apply {
                    timeInMillis = nowMillisProvider()
                }
                val dayStamp = cal.get(Calendar.YEAR).toLong() * 1000L + cal.get(Calendar.DAY_OF_YEAR).toLong()
                val rangeId = effectiveTimeRange.ordinal.toLong()
                (rangeId * 1_000_000L + dayStamp) to dayStamp
            }
        }
        val snap = knowledgePackManager.snapshot.value
        val knowledgeStamp = buildString {
            append("vc=").append(snap.visualConceptsVersion)
            append("|v=").append(snap.venues.size)
            append("|e=").append(snap.events.size)
            append("|h=").append(snap.holidays.size)
            if (snap.installedPackVersions.isNotEmpty()) {
                snap.installedPackVersions.entries.sortedBy { it.key }.forEach { (k, v) ->
                    append('|').append(k).append('=').append(v)
                }
            }
        }
        return SearchResultCacheKey(
            rawQuery = filter.query.trim(),
            scope = effectiveScope,
            onlyScreenshots = effectiveScreenshots,
            sourceTypeKey = effectiveSourceType?.key,
            sourceApp = filter.sourceApp,
            onlyWithText = effectiveWithText,
            cityName = rawCityOrVenue?.trim(),
            bucketName = effectiveBucket,
            categoryKey = filter.categoryKey,
            resolvedFromMillis = resolvedFrom,
            resolvedToMillis = resolvedTo,
            timeZoneId = tzId,
            minSimilarity = maxOf(filter.minSimilarity, embedder.config.minSimilarity),
            dismissedInferenceKeys = filter.dismissedInferenceKeys,
            sortRuleVersion = SearchResultCache.SORT_RULE_VERSION,
            algorithmVersion = SearchResultCache.ALGORITHM_VERSION,
            modelReady = embedder.isReady,
            modelVersion = embedder.config.version,
            lexiconEnabled = isVisualConceptLexiconEnabled(),
            knowledgeVersionStamp = knowledgeStamp,
            indexGeneration = indexGeneration,
            dbFingerprint = dbFingerprint,
            eventLabelsFingerprint = eventLabelsFingerprint,
            accessLevel = accessLevel
        )
    }

    private suspend fun rebuildFromL2Cache(entry: CachedSearchEntry): List<SearchResultItem>? {
        if (entry.hits.isEmpty()) return emptyList()
        val rowMap = HashMap<Long, PhotoSearchRow>(entry.hits.size)
        entry.hits.map { it.mediaId }.distinct().chunked(500).forEach { chunk ->
            for (row in photoDao.getPhotoSearchRowsByIds(chunk)) {
                rowMap[row.mediaId] = row
            }
        }
        val rebuilt = ArrayList<SearchResultItem>(entry.hits.size)
        val firstHighlight = entry.highlightTerms.firstOrNull()
        for (hit in entry.hits) {
            val row = rowMap[hit.mediaId] ?: return null
            if (!row.isVisible ||
                row.mediaInstanceId != hit.mediaInstanceId ||
                row.contentVersion != hit.contentVersion
            ) {
                return null
            }
            val snippet = if (firstHighlight != null && row.ocrText.isNotBlank() &&
                entry.highlightTerms.all { term -> row.ocrText.contains(term, ignoreCase = true) }
            ) {
                extractSnippet(row.ocrText, firstHighlight)
            } else {
                ""
            }
            rebuilt.add(
                SearchResultItem(
                    photo = row.toLightPhotoEntity(),
                    score = hit.score,
                    matchReason = hit.matchReason,
                    matchedSnippet = snippet
                )
            )
        }
        return rebuilt
    }

    private suspend fun countVerifiedScored(
        scoredIds: Set<Long>,
        candidateMap: Map<Long, PhotoSearchRow>
    ): Int {
        if (scoredIds.isEmpty()) return 0
        val uniqueIds = scoredIds.distinct()
        val stampMap = HashMap<Long, PhotoVisibilityStamp>(uniqueIds.size)
        uniqueIds.chunked(500).forEach { chunk ->
            for (stamp in photoDao.getVisibleStamps(chunk)) {
                stampMap[stamp.mediaId] = stamp
            }
        }
        var verified = 0
        for (id in uniqueIds) {
            val candidate = candidateMap[id] ?: continue
            val stamp = stampMap[id] ?: continue
            if (stamp.isVisible &&
                stamp.mediaInstanceId == candidate.mediaInstanceId &&
                stamp.contentVersion == candidate.contentVersion
            ) {
                verified++
            }
        }
        return verified
    }

    /** [onVerifiedCount] 於每批查詢後收到累計通過驗證的張數；不會增加任何查詢。 */
    private suspend fun verifyVisibleStamps(
        items: List<SearchResultItem>,
        onVerifiedCount: (suspend (Int) -> Unit)? = null
    ): List<SearchResultItem> {
        if (items.isEmpty()) return items
        val stampMap = HashMap<Long, PhotoVisibilityStamp>(items.size)
        fun isVerified(photo: PhotoEntity): Boolean {
            val stamp = stampMap[photo.mediaId] ?: return false
            return stamp.isVisible &&
                stamp.mediaInstanceId == photo.mediaInstanceId &&
                stamp.contentVersion == photo.contentVersion
        }
        val photosById = if (onVerifiedCount != null) items.associate { it.photo.mediaId to it.photo } else emptyMap()
        var verifiedCount = 0
        items.map { it.photo.mediaId }.distinct().chunked(500).forEach { chunk ->
            for (stamp in photoDao.getVisibleStamps(chunk)) {
                stampMap[stamp.mediaId] = stamp
            }
            if (onVerifiedCount != null) {
                verifiedCount += chunk.count { id -> photosById[id]?.let(::isVerified) == true }
                if (verifiedCount > 0) onVerifiedCount(verifiedCount)
            }
        }
        return items.filter { isVerified(it.photo) }
    }

    private fun rememberKnownPlaces(candidates: List<PhotoSearchRow>): Set<String> {
        val set = HashSet<String>()
        for (c in candidates) {
            c.cityName?.takeIf { it.isNotBlank() }?.let { set.add(it) }
            c.countryName?.takeIf { it.isNotBlank() }?.let { set.add(it) }
        }
        lastKnownPlaces = set
        return set
    }

    private suspend fun encodeSemanticQuery(target: String): FloatArray? {
        val resolved = VisualConceptResolver.resolve(
            target = target,
            snapshot = knowledgePackManager.snapshot.value,
            lexiconEnabled = isVisualConceptLexiconEnabled()
        )
        if (resolved.prompt.isEmpty()) return null
        return embedder.encodeText(resolved.prompt, resolved.cacheNamespace)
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
        val collector = coroutineContext[SearchTelemetryContext]?.collector
        val dbStartNs = nanoTimeProvider()
        val delta = windowHours * 60L * 60L * 1000L
        val photos = photoDao.getPhotosInTimeWindow(
            startMillis = anchor.dateTakenMillis - delta,
            endMillis = anchor.dateTakenMillis + delta
        )
        val raw = photos.map { photo ->
            SearchResultItem(
                photo = photo,
                score = if (photo.mediaId == anchor.mediaId) 2f else 1f,
                matchReason = if (photo.mediaId == anchor.mediaId) "目前照片" else "同場拍攝"
            )
        }
        collector?.addDbAndNonSemanticNs(nanoTimeProvider() - dbStartNs)
        val verifyStartNs = nanoTimeProvider()
        val verified = verifyVisibleStamps(raw)
        collector?.addFinalVerificationNs(nanoTimeProvider() - verifyStartNs)
        verified
    }

    /** 順藤摸瓜：複用本機 embedding 找出視覺最相似的照片（排除自己） */
    suspend fun findSimilarByEmbedding(
        anchor: PhotoEntity,
        topK: Int = 40,
        minCosine: Float = 0.65f
    ): List<SearchResultItem> = withContext(Dispatchers.Default) {
        val collector = coroutineContext[SearchTelemetryContext]?.collector
        val dbStartNs = nanoTimeProvider()
        val targetVersion = embedder.config.version
        if (anchor.embeddingVersion != targetVersion) {
            collector?.addDbAndNonSemanticNs(nanoTimeProvider() - dbStartNs)
            return@withContext emptyList()
        }
        val anchorBytes = anchor.embedding ?: photoDao.getPhoto(anchor.mediaId)?.embedding ?: run {
            collector?.addDbAndNonSemanticNs(nanoTimeProvider() - dbStartNs)
            return@withContext emptyList()
        }
        val anchorVec = EmbeddingCodec.decode(anchorBytes)
        collector?.addDbAndNonSemanticNs(nanoTimeProvider() - dbStartNs)

        val vectorStartNs = nanoTimeProvider()
        val matrix = ensureEmbeddingMatrix(targetVersion) ?: run {
            collector?.addVectorScanAndRankNs(nanoTimeProvider() - vectorStartNs)
            return@withContext emptyList()
        }
        val matches = matrix.idToIndex.keys.mapNotNull { mediaId ->
            if (mediaId == anchor.mediaId) return@mapNotNull null
            val sim = matrix.dot(anchorVec, mediaId) ?: return@mapNotNull null
            if (sim >= minCosine) mediaId to sim else null
        }.sortedByDescending { it.second }.take(topK)

        if (matches.isEmpty()) {
            collector?.addVectorScanAndRankNs(nanoTimeProvider() - vectorStartNs)
            return@withContext emptyList()
        }
        val photoMap = photoDao.getPhotosByIds(matches.map { it.first }).associateBy { it.mediaId }
        val raw = matches.mapNotNull { (id, sim) ->
            val photo = photoMap[id] ?: return@mapNotNull null
            val label = when {
                sim >= 0.85f -> "極為相似"
                sim >= 0.75f -> "高度相似"
                else -> "畫面相似"
            }
            SearchResultItem(photo = photo, score = sim, matchReason = label)
        }
        collector?.addVectorScanAndRankNs(nanoTimeProvider() - vectorStartNs)
        val verifyStartNs = nanoTimeProvider()
        val verified = verifyVisibleStamps(raw)
        collector?.addFinalVerificationNs(nanoTimeProvider() - verifyStartNs)
        verified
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
        private const val LOW_CONFIDENCE_NOISE_CEILING = 0.115f
        private const val FLAT_NOISE_MIN_LIFT = 0.020f
        private const val HIGH_SEMANTIC_ABS_FLOOR = 0.115f
    }
}
