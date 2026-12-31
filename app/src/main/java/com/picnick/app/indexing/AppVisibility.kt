package com.picnick.app.indexing

import android.app.Activity
import android.app.Application
import android.os.Bundle
import java.util.concurrent.CopyOnWriteArraySet

/**
 * 只記錄 App 目前有沒有畫面正在顯示，不保留其他資訊。
 * 回到桌面或切到其他 App 後為 false；由系統在背景啟動、從未開過畫面的程序也是 false。
 */
internal class AppVisibility(private val onShown: () -> Unit) : Application.ActivityLifecycleCallbacks {
    /** 記錄畫面本身而非計數，重複收到同一事件也不會算錯。 */
    private val started = CopyOnWriteArraySet<Activity>()

    val isVisible: Boolean get() = started.isNotEmpty()

    override fun onActivityStarted(activity: Activity) {
        val wasVisible = isVisible
        started.add(activity)
        if (!wasVisible) onShown()
    }

    override fun onActivityStopped(activity: Activity) {
        started.remove(activity)
    }

    override fun onActivityDestroyed(activity: Activity) {
        started.remove(activity)
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
}
