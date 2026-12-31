package com.picnick.app.ui

import android.os.Looper
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.robolectric.Shadows

/**
 * Cancels everything the ViewModel started and returns only once all of it has finished. Call this
 * before closing databases or resetting Main: cancelling alone does not stop a blocking read that is
 * already running on an IO thread, and calling `onCleared()` directly does not cancel viewModelScope.
 *
 * [runTestMain] runs queued work of a test Main dispatcher; the main looper is always drained.
 */
internal fun PicnickViewModel.cancelAndJoinAll(runTestMain: () -> Unit = {}) {
    val job = viewModelScope.coroutineContext.job
    job.cancel()
    val deadline = System.nanoTime() + 10_000_000_000L
    while (!job.isCompleted) {
        check(System.nanoTime() < deadline) {
            "ViewModel work is still running after cancellation: ${job.children.toList()}"
        }
        runTestMain()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        // Main has to be drained between waits, because cancelled Main coroutines finish there
        runBlocking { withTimeoutOrNull(10L) { job.join() } }
    }
}
