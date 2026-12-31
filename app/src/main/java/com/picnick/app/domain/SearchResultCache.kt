package com.picnick.app.domain

import com.picnick.app.data.local.VisibleIndexFingerprint
import com.picnick.app.data.media.MediaAccessLevel
import java.util.concurrent.atomic.AtomicLong

/**
 * L2 完整搜尋結果快取單筆命中紀錄：
 * 僅保存重建與驗權所需的最少非私密資訊（絕不持有 Bitmap、完整 PhotoEntity、OCR 原文或文字片段）。
 */
data class CachedSearchHit(
    val mediaId: Long,
    val mediaInstanceId: Long,
    val contentVersion: Long,
    val score: Float,
    val matchReason: String
)

data class CachedSearchEntry(
    val hits: List<CachedSearchHit>,
    val parsedQuery: ParsedQuery,
    val highlightTerms: List<String>,
    val isAiInferencePath: Boolean,
    val estimatedBytes: Long
)

/**
 * L2 完整搜尋結果快取鍵：
 * 包含未損語意之原查詢、搜尋範圍、全部有效篩選、已解析之絕對時間區間與時區、門檻、
 * 模型／詞庫／知識包／演算法／排序版本、授權層級與索引／資料庫指紋世代。
 */
data class SearchResultCacheKey(
    val rawQuery: String,
    val scope: SearchScope,
    val onlyScreenshots: Boolean,
    val sourceTypeKey: String?,
    val sourceApp: String? = null,
    val onlyWithText: Boolean,
    val cityName: String?,
    val bucketName: String?,
    val categoryKey: String?,
    val resolvedFromMillis: Long?,
    val resolvedToMillis: Long?,
    val timeZoneId: String,
    val minSimilarity: Float,
    val dismissedInferenceKeys: Set<String>,
    val sortRuleVersion: Int,
    val algorithmVersion: Int,
    val modelReady: Boolean,
    val modelVersion: Int,
    val lexiconEnabled: Boolean,
    val knowledgeVersionStamp: String,
    val indexGeneration: Long,
    val dbFingerprint: VisibleIndexFingerprint,
    val eventLabelsFingerprint: Long,
    val accessLevel: MediaAccessLevel
)

data class SearchResultCacheStats(
    val hits: Long = 0L,
    val misses: Long = 0L,
    val evictions: Long = 0L,
    val oversizedSkips: Long = 0L,
    val rebuildFallbacks: Long = 0L,
    val currentEntries: Int = 0,
    val currentItems: Int = 0,
    val currentBytes: Long = 0L
)

/**
 * 程序內有界 L2 搜尋結果 LRU 快取：
 * - 不寫入資料庫、磁碟、偏好設定、日誌或備份。
 * - 具筆數、總命中數與位元組上限；超過單筆上限的超大型結果直接跳過快取，絕不截斷。
 */
class SearchResultCache(
    val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    val maxTotalItems: Int = DEFAULT_MAX_TOTAL_ITEMS,
    val maxBytes: Long = DEFAULT_MAX_BYTES,
    val maxItemsPerEntry: Int = DEFAULT_MAX_ITEMS_PER_ENTRY
) {
    private val lock = Any()
    private val map = LinkedHashMap<SearchResultCacheKey, CachedSearchEntry>(32, 0.75f, true)
    private var currentItems: Int = 0
    private var currentBytes: Long = 0L

    private val hitCount = AtomicLong(0L)
    private val missCount = AtomicLong(0L)
    private val evictionCount = AtomicLong(0L)
    private val oversizedSkipCount = AtomicLong(0L)
    private val rebuildFallbackCount = AtomicLong(0L)

    fun get(key: SearchResultCacheKey): CachedSearchEntry? {
        val entry = synchronized(lock) { map[key] }
        if (entry != null) {
            hitCount.incrementAndGet()
        } else {
            missCount.incrementAndGet()
        }
        return entry
    }

    fun put(key: SearchResultCacheKey, entry: CachedSearchEntry): Boolean {
        if (entry.hits.size > maxItemsPerEntry || entry.estimatedBytes > maxBytes) {
            oversizedSkipCount.incrementAndGet()
            return false
        }
        synchronized(lock) {
            map.remove(key)?.let { prev ->
                currentItems -= prev.hits.size
                currentBytes -= prev.estimatedBytes
            }
            map[key] = entry
            currentItems += entry.hits.size
            currentBytes += entry.estimatedBytes
            trimLocked()
        }
        return true
    }

    fun remove(key: SearchResultCacheKey) {
        synchronized(lock) {
            map.remove(key)?.let { prev ->
                currentItems -= prev.hits.size
                currentBytes -= prev.estimatedBytes
            }
        }
    }

    fun recordOversizedSkip() {
        oversizedSkipCount.incrementAndGet()
    }

    fun recordRebuildFallback(key: SearchResultCacheKey) {
        rebuildFallbackCount.incrementAndGet()
        remove(key)
    }

    fun clear() {
        synchronized(lock) {
            map.clear()
            currentItems = 0
            currentBytes = 0L
        }
    }

    fun stats(): SearchResultCacheStats = synchronized(lock) {
        SearchResultCacheStats(
            hits = hitCount.get(),
            misses = missCount.get(),
            evictions = evictionCount.get(),
            oversizedSkips = oversizedSkipCount.get(),
            rebuildFallbacks = rebuildFallbackCount.get(),
            currentEntries = map.size,
            currentItems = currentItems,
            currentBytes = currentBytes
        )
    }

    private fun trimLocked() {
        val it = map.entries.iterator()
        while (it.hasNext() &&
            (map.size > maxEntries || currentItems > maxTotalItems || currentBytes > maxBytes)
        ) {
            val eldest = it.next()
            currentItems -= eldest.value.hits.size
            currentBytes -= eldest.value.estimatedBytes
            it.remove()
            evictionCount.incrementAndGet()
        }
        if (currentItems < 0) currentItems = 0
        if (currentBytes < 0L) currentBytes = 0L
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 32
        const val DEFAULT_MAX_TOTAL_ITEMS = 12_000
        const val DEFAULT_MAX_BYTES = 4L * 1024L * 1024L
        const val DEFAULT_MAX_ITEMS_PER_ENTRY = 4_000
        const val SORT_RULE_VERSION = 1
        const val ALGORITHM_VERSION = 1

        fun estimateBytes(hits: List<CachedSearchHit>, highlightTerms: List<String>, parsedQuery: ParsedQuery): Long {
            var bytes = 256L
            for (h in hits) {
                bytes += 48L + h.matchReason.length * 2L
            }
            for (t in highlightTerms) {
                bytes += 24L + t.length * 2L
            }
            bytes += parsedQuery.chips.size * 64L
            return bytes
        }
    }
}
