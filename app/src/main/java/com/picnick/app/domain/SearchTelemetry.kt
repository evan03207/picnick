package com.picnick.app.domain

import android.os.SystemClock
import com.picnick.app.ui.SearchPhase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.math.ceil

enum class CacheHitLevel {
    NONE,
    MEMORY_LRU,
    DISK_CACHE,
    L2_RESULT,
    MIXED
}

/**
 * Zero-PII 單次搜尋計時紀錄：
 * 僅記錄數值耗時（ms）、列舉狀態與計數/旗標，嚴禁存放查詢文字、檔名、OCR、GPS 或向量。
 */
data class SearchTimingRecord(
    val querySeq: Long = 0L,
    val debounceWaitMs: Long = 0L,
    val firstFeedbackMs: Long = 0L,
    val dbAndNonSemanticMs: Long = 0L,
    val modelLockWaitMs: Long = 0L,
    val modelLoadMs: Long = 0L,
    val tokenizeMs: Long = 0L,
    val textCacheLookupMs: Long = 0L,
    val textInferenceMs: Long = 0L,
    val vectorScanAndRankMs: Long = 0L,
    val finalVerificationMs: Long = 0L,
    val statePublishMs: Long = 0L,
    val firstThumbVisibleMs: Long? = null,
    val firstScreenCompleteMs: Long? = null,
    val totalFormalMs: Long = 0L,
    val scope: SearchScope = SearchScope.ALL,
    val finalPhase: SearchPhase = SearchPhase.COMPLETED,
    val cacheHitLevel: CacheHitLevel = CacheHitLevel.NONE,
    val resultCount: Int = 0,
    val textInferenceCount: Int = 0,
    val modelReloadCount: Int = 0,
    val isColdModel: Boolean = false,
    val isIndexingActive: Boolean = false,
    val debounceMsConfig: Long = 380L
)

data class SearchPercentileSummary(
    val sampleCount: Int = 0,
    val p50Ms: Long = 0L,
    val p95Ms: Long = 0L,
    val maxMs: Long = 0L,
    val failureCount: Int = 0
)

data class SearchTelemetrySnapshot(
    val records: List<SearchTimingRecord> = emptyList(),
    val cancelledCount: Int = 0,
    val staleBlockedCount: Int = 0,
    val overall: SearchPercentileSummary = SearchPercentileSummary(),
    val coldModelSummary: SearchPercentileSummary = SearchPercentileSummary(),
    val warmModelSummary: SearchPercentileSummary = SearchPercentileSummary(),
    val byCacheHitLevel: Map<CacheHitLevel, SearchPercentileSummary> = emptyMap(),
    val indexingActiveSummary: SearchPercentileSummary = SearchPercentileSummary(),
    val indexingIdleSummary: SearchPercentileSummary = SearchPercentileSummary()
)

class SearchSpanCollector {
    private val modelLockWaitNs = AtomicLong(0L)
    private val modelLoadNs = AtomicLong(0L)
    private val tokenizeNs = AtomicLong(0L)
    private val textCacheLookupNs = AtomicLong(0L)
    private val textInferenceNs = AtomicLong(0L)
    private val dbAndNonSemanticNs = AtomicLong(0L)
    private val vectorScanAndRankNs = AtomicLong(0L)
    private val finalVerificationNs = AtomicLong(0L)

    private val _textInferenceCount = AtomicInteger(0)
    private val _modelReloadCount = AtomicInteger(0)
    private val _isColdModel = AtomicBoolean(false)
    private val memoryCacheHits = AtomicInteger(0)
    private val diskCacheHits = AtomicInteger(0)
    private val l2ResultHits = AtomicInteger(0)

    val textInferenceCount: Int get() = _textInferenceCount.get()
    val modelReloadCount: Int get() = _modelReloadCount.get()
    val isColdModel: Boolean get() = _isColdModel.get()

    fun addModelLockWaitNs(ns: Long) {
        if (ns > 0L) modelLockWaitNs.addAndGet(ns)
    }

    fun addModelLoadNs(ns: Long) {
        if (ns > 0L) modelLoadNs.addAndGet(ns)
    }

    fun addTokenizeNs(ns: Long) {
        if (ns > 0L) tokenizeNs.addAndGet(ns)
    }

    fun addTextCacheLookupNs(ns: Long) {
        if (ns > 0L) textCacheLookupNs.addAndGet(ns)
    }

    fun addTextInferenceNs(ns: Long) {
        if (ns > 0L) textInferenceNs.addAndGet(ns)
    }

    fun addDbAndNonSemanticNs(ns: Long) {
        if (ns > 0L) dbAndNonSemanticNs.addAndGet(ns)
    }

    fun addVectorScanAndRankNs(ns: Long) {
        if (ns > 0L) vectorScanAndRankNs.addAndGet(ns)
    }

    fun addFinalVerificationNs(ns: Long) {
        if (ns > 0L) finalVerificationNs.addAndGet(ns)
    }

    fun incrementTextInferenceCount() {
        _textInferenceCount.incrementAndGet()
    }

    fun incrementModelReloadCount() {
        _modelReloadCount.incrementAndGet()
    }

    fun markColdModel() {
        _isColdModel.set(true)
    }

    fun recordMemoryCacheHit() {
        memoryCacheHits.incrementAndGet()
    }

    fun recordDiskCacheHit() {
        diskCacheHits.incrementAndGet()
    }

    fun recordL2ResultHit() {
        l2ResultHits.incrementAndGet()
    }

    fun resolveCacheHitLevel(): CacheHitLevel {
        if (l2ResultHits.get() > 0) return CacheHitLevel.L2_RESULT
        val mem = memoryCacheHits.get() > 0
        val disk = diskCacheHits.get() > 0
        return when {
            mem && disk -> CacheHitLevel.MIXED
            mem -> CacheHitLevel.MEMORY_LRU
            disk -> CacheHitLevel.DISK_CACHE
            else -> CacheHitLevel.NONE
        }
    }

    fun modelLockWaitMs(): Long = (modelLockWaitNs.get() / 1_000_000L).coerceAtLeast(0L)
    fun modelLoadMs(): Long = (modelLoadNs.get() / 1_000_000L).coerceAtLeast(0L)
    fun tokenizeMs(): Long = (tokenizeNs.get() / 1_000_000L).coerceAtLeast(0L)
    fun textCacheLookupMs(): Long = (textCacheLookupNs.get() / 1_000_000L).coerceAtLeast(0L)
    fun textInferenceMs(): Long = (textInferenceNs.get() / 1_000_000L).coerceAtLeast(0L)
    fun dbAndNonSemanticMs(): Long = (dbAndNonSemanticNs.get() / 1_000_000L).coerceAtLeast(0L)
    fun vectorScanAndRankMs(): Long = (vectorScanAndRankNs.get() / 1_000_000L).coerceAtLeast(0L)
    fun finalVerificationMs(): Long = (finalVerificationNs.get() / 1_000_000L).coerceAtLeast(0L)
}

class SearchTelemetryContext(
    val collector: SearchSpanCollector
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<SearchTelemetryContext>
}

class SearchTelemetryTracker(
    private val maxRecords: Int = DEFAULT_MAX_RECORDS,
    val nanoTimeProvider: () -> Long = { SystemClock.elapsedRealtimeNanos() }
) {
    private val lock = Any()
    private val records = ArrayDeque<SearchTimingRecord>(maxRecords.coerceAtLeast(1))
    private var cancelledCount = 0
    private var staleBlockedCount = 0

    private val _snapshot = MutableStateFlow(SearchTelemetrySnapshot())
    val snapshotFlow: StateFlow<SearchTelemetrySnapshot> = _snapshot.asStateFlow()

    fun recordCompleted(record: SearchTimingRecord) {
        synchronized(lock) {
            if (records.size >= maxRecords) {
                records.removeFirst()
            }
            records.addLast(record)
            _snapshot.value = buildSnapshotLocked()
        }
    }

    fun recordCancelled() {
        synchronized(lock) {
            cancelledCount++
            _snapshot.value = buildSnapshotLocked()
        }
    }

    fun recordStaleBlocked() {
        synchronized(lock) {
            staleBlockedCount++
            _snapshot.value = buildSnapshotLocked()
        }
    }

    fun recordFirstThumbVisible(querySeq: Long, elapsedMs: Long) {
        val safeElapsed = elapsedMs.coerceAtLeast(0L)
        synchronized(lock) {
            val idx = records.indexOfLast { it.querySeq == querySeq }
            if (idx >= 0) {
                val existing = records.elementAt(idx)
                if (existing.firstThumbVisibleMs == null) {
                    replaceAtLocked(idx, existing.copy(firstThumbVisibleMs = safeElapsed))
                    _snapshot.value = buildSnapshotLocked()
                }
            }
        }
    }

    fun recordFirstScreenComplete(querySeq: Long, elapsedMs: Long) {
        val safeElapsed = elapsedMs.coerceAtLeast(0L)
        synchronized(lock) {
            val idx = records.indexOfLast { it.querySeq == querySeq }
            if (idx >= 0) {
                val existing = records.elementAt(idx)
                if (existing.firstScreenCompleteMs == null) {
                    replaceAtLocked(idx, existing.copy(firstScreenCompleteMs = safeElapsed))
                    _snapshot.value = buildSnapshotLocked()
                }
            }
        }
    }

    fun snapshot(): SearchTelemetrySnapshot = synchronized(lock) { buildSnapshotLocked() }

    private fun replaceAtLocked(index: Int, updated: SearchTimingRecord) {
        val copy = ArrayList<SearchTimingRecord>(records)
        copy[index] = updated
        records.clear()
        records.addAll(copy)
    }

    private fun buildSnapshotLocked(): SearchTelemetrySnapshot {
        val list = records.toList()
        val byCache = CacheHitLevel.entries.associateWith { level ->
            computePercentileSummary(list.filter { it.cacheHitLevel == level })
        }
        return SearchTelemetrySnapshot(
            records = list,
            cancelledCount = cancelledCount,
            staleBlockedCount = staleBlockedCount,
            overall = computePercentileSummary(list),
            coldModelSummary = computePercentileSummary(list.filter { it.isColdModel }),
            warmModelSummary = computePercentileSummary(list.filter { !it.isColdModel }),
            byCacheHitLevel = byCache,
            indexingActiveSummary = computePercentileSummary(list.filter { it.isIndexingActive }),
            indexingIdleSummary = computePercentileSummary(list.filter { !it.isIndexingActive })
        )
    }

    companion object {
        const val DEFAULT_MAX_RECORDS = 200

        fun computePercentileSummary(records: List<SearchTimingRecord>): SearchPercentileSummary {
            if (records.isEmpty()) return SearchPercentileSummary()
            val sorted = records.map { it.totalFormalMs.coerceAtLeast(0L) }.sorted()
            val n = sorted.size
            val p50Idx = (ceil(0.50 * n).toInt() - 1).coerceIn(0, n - 1)
            val p95Idx = (ceil(0.95 * n).toInt() - 1).coerceIn(0, n - 1)
            return SearchPercentileSummary(
                sampleCount = n,
                p50Ms = sorted[p50Idx],
                p95Ms = sorted[p95Idx],
                maxMs = sorted.last(),
                failureCount = records.count { it.finalPhase == SearchPhase.FAILED }
            )
        }
    }
}
