package com.picnick.app.domain

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 前景搜尋優先協調器：
 * - 追蹤正在進行中的正式前景搜尋序號（確保取消或失敗在 `finally` 中必釋放）。
 * - 讓背景 `PhotoIndexWorker` 於安全批次／單張邊界暫讓，避免競爭 ONNX / CPU / IO。
 * - 絕不阻塞主執行緒或持有 ONNX 推論鎖等待背景工作。
 */
class ForegroundSearchCoordinator {
    private val lock = Any()
    private val activeSeqs = HashSet<Long>()
    private val activeIndexWorkers = HashSet<String>()

    private val _isForegroundSearchActive = MutableStateFlow(false)
    val isForegroundSearchActive: StateFlow<Boolean> = _isForegroundSearchActive.asStateFlow()

    private val _isIndexingActive = MutableStateFlow(false)
    val isIndexingActive: StateFlow<Boolean> = _isIndexingActive.asStateFlow()

    fun beginForegroundSearch(seq: Long) {
        synchronized(lock) {
            activeSeqs.add(seq)
            _isForegroundSearchActive.value = true
        }
    }

    fun endForegroundSearch(seq: Long) {
        synchronized(lock) {
            activeSeqs.remove(seq)
            _isForegroundSearchActive.value = activeSeqs.isNotEmpty()
        }
    }

    fun beginIndexing(workerId: String) {
        synchronized(lock) {
            activeIndexWorkers.add(workerId)
            _isIndexingActive.value = true
        }
    }

    fun endIndexing(workerId: String) {
        synchronized(lock) {
            activeIndexWorkers.remove(workerId)
            _isIndexingActive.value = activeIndexWorkers.isNotEmpty()
        }
    }

    /**
     * 若目前有前景搜尋正在進行，掛起暫讓直到前景搜尋結束或逾時（預設 8 秒）。
     * 回傳 true 表示有暫讓並於時限內等到前景搜尋結束；false 表示當下無前景搜尋或等待逾時。
     */
    suspend fun yieldIfForegroundSearching(timeoutMs: Long = 8_000L): Boolean {
        if (!_isForegroundSearchActive.value) return false
        if (timeoutMs <= 0L) return false
        return withTimeoutOrNull(timeoutMs) {
            _isForegroundSearchActive.first { !it }
            true
        } ?: false
    }
}
