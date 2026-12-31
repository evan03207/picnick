package com.picnick.app.indexing

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import com.picnick.app.PicnickApp
import com.picnick.app.data.media.MediaAccessLevel
import com.picnick.app.data.media.MediaStoreScanner
import com.picnick.app.data.settings.AppPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 自動索引目前可以處理多少照片。 */
internal enum class IndexAllowance {
    /** 不限張數。 */
    FULL,

    /** 螢幕亮著但已離開 App，或手機已發熱：一次執行只處理一小段。 */
    PORTION,

    /** 鎖屏且未接電源。 */
    LOCKED,

    /** 一張也不處理。 */
    NONE
}

/** 決定自動索引負載所需的裝置狀態。 */
internal data class IndexDeviceConditions(
    /** 螢幕亮著且已解鎖。 */
    val inUse: Boolean,
    /** 接著電源；充滿或系統暫停充電時也算。 */
    val powered: Boolean,
    val powerSaving: Boolean,
    /** App 有畫面正在顯示。 */
    val appVisible: Boolean = true,
    /** 系統回報的熱狀態達中度以上。 */
    val overheated: Boolean = false
) {
    val limitsAutomaticWork: Boolean get() = !inUse && !powered

    val allowance: IndexAllowance
        get() = when {
            powered -> IndexAllowance.FULL
            limitsAutomaticWork || !appVisible -> when {
                powerSaving || overheated -> IndexAllowance.NONE
                limitsAutomaticWork -> IndexAllowance.LOCKED
                else -> IndexAllowance.PORTION
            }
            overheated -> IndexAllowance.PORTION
            else -> IndexAllowance.FULL
        }

    companion object {
        fun read(context: Context): IndexDeviceConditions {
            val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            return IndexDeviceConditions(
                inUse = power.isInteractive && !keyguard.isKeyguardLocked,
                powered = (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0,
                powerSaving = power.isPowerSaveMode,
                appVisible = (context.applicationContext as PicnickApp).visibility.isVisible,
                overheated = isOverheated(power.currentThermalStatus)
            )
        }

        fun isOverheated(thermalStatus: Int): Boolean = thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE
    }
}

/**
 * 每處理一張照片前決定能否繼續。
 *
 * 使用者明確要求的索引不受限。自動索引未接電源時，一次執行在鎖屏期間最多處理到 [lockedPhotoBudget] 張，
 * 離開 App 或手機發熱時最多處理到 [portionBudget] 張，兩者合併計算；鎖屏或離開 App 時若又省電或發熱，
 * 則一張也不處理。讓出後不再放行，由之後的執行接續，等待期間不佔用喚醒鎖。
 */
internal class IndexLoadGate(
    private val userRequested: Boolean,
    private val lockedPhotoBudget: Int,
    private val portionBudget: Int = PORTION_PHOTO_BUDGET,
    private val conditions: () -> IndexDeviceConditions
) {
    private var handledWhileLimited = 0

    var hasYielded = false
        private set

    /** 最後一次不放行時裝置是否鎖屏；是的話解鎖就能接續，否則須等回到 App、降溫或接電。 */
    var stoppedByLock = false
        private set

    /** 尚未讀取照片或載入模型前，就能確定這次無法處理任何照片。 */
    fun isBlocked(): Boolean = !userRequested && isOverBudget(conditions())

    fun tryNext(): Boolean {
        if (hasYielded) return false
        if (userRequested) return true
        val now = conditions()
        if (isOverBudget(now)) {
            hasYielded = true
            return false
        }
        if (now.allowance != IndexAllowance.FULL) handledWhileLimited++
        return true
    }

    private fun isOverBudget(now: IndexDeviceConditions): Boolean {
        val over = when (now.allowance) {
            IndexAllowance.FULL -> false
            IndexAllowance.PORTION -> handledWhileLimited >= portionBudget
            IndexAllowance.LOCKED -> handledWhileLimited >= lockedPhotoBudget
            IndexAllowance.NONE -> true
        }
        if (over) stoppedByLock = now.limitsAutomaticWork
        return over
    }

    companion object {
        /** 離開 App 或手機發熱時，自動索引每次執行處理的張數。 */
        const val PORTION_PHOTO_BUDGET = 20
    }
}

/**
 * 索引讓出後，在程序仍存在期間等待解鎖、回到 App、降溫或接上電源；等待時不佔用執行緒或喚醒鎖。
 * 程序已結束時，改由開啟 App 或既有的背景工作接續。
 */
internal object IndexResumeSignal {
    /** 等鍵盤鎖與電源狀態更新，也讓回到前景的畫面先完成自己的同步並接手。 */
    @Volatile
    internal var settleMillis = 5_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private var armed: Receiver? = null
    private var yieldedApp: Context? = null

    /**
     * [stoppedByLock] 為 false 時代表已用完離開 App 或發熱時的一段，必須等狀況解除，
     * 不可因為螢幕仍亮著就立刻再做一段。
     */
    fun arm(context: Context, preferences: AppPreferences, stoppedByLock: Boolean) {
        val appContext = context.applicationContext
        if (MediaStoreScanner.resolveMediaAccessLevel(appContext) == MediaAccessLevel.NONE) {
            disarm(appContext)
            return
        }
        val receiver = synchronized(lock) {
            yieldedApp = appContext
            val existing = armed?.takeIf { it.appContext === appContext }
            if (existing != null) {
                existing.allowUnlockPortion = stoppedByLock
                existing
            } else {
                Receiver(appContext, preferences, allowUnlockPortion = stoppedByLock).also {
                    appContext.registerReceiver(
                        it,
                        IntentFilter().apply {
                            addAction(Intent.ACTION_SCREEN_ON)
                            addAction(Intent.ACTION_USER_PRESENT)
                            addAction(Intent.ACTION_POWER_CONNECTED)
                        }
                    )
                    it.power.addThermalStatusListener(it)
                    armed = it
                }
            }
        }
        // 註冊之前可能就已解鎖或回到 App
        receiver.checkAfterSettling(acceptPortion = stoppedByLock)
    }

    /** 取消或撤銷授權時立即停止等待接續，避免舊監聽在背景或無權限下重新排程。 */
    fun disarm(context: Context) {
        val appContext = context.applicationContext
        val removed = synchronized(lock) {
            val current = armed?.takeIf { it.appContext === appContext } ?: return@synchronized null
            armed = null
            current
        }
        if (removed != null) {
            runCatching { removed.appContext.unregisterReceiver(removed) }
            runCatching { removed.power.removeThermalStatusListener(removed) }
        }
    }

    /** 無相片存取權時非同步清除先前留存的延後索引，避免後續誤接續；只於仍為 NONE 時清除。 */
    fun clearDeferredIfRevoked(context: Context) {
        val app = context.applicationContext as? PicnickApp ?: return
        scope.launch {
            if (MediaStoreScanner.resolveMediaAccessLevel(app) == MediaAccessLevel.NONE) {
                app.container.preferences.takeDeferredIndexing()
            }
        }
    }

    /** 同一程序先前已有索引讓出，接下來的執行是它的延續。 */
    fun hasYielded(context: Context): Boolean =
        synchronized(lock) { yieldedApp === context.applicationContext }

    /** 畫面不一定每次回到前景都會重新同步，因此另外確認有沒有待接續的索引。 */
    fun onAppVisible(context: Context) {
        synchronized(lock) { armed?.takeIf { it.appContext === context.applicationContext } }
            ?.checkAfterSettling(acceptPortion = true)
    }

    private class Receiver(
        val appContext: Context,
        private val preferences: AppPreferences,
        @Volatile var allowUnlockPortion: Boolean
    ) : BroadcastReceiver(), PowerManager.OnThermalStatusChangedListener {
        val power = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager

        override fun onReceive(context: Context, intent: Intent) {
            val acceptPortion = intent.action != Intent.ACTION_POWER_CONNECTED && allowUnlockPortion
            checkAfterSettling(acceptPortion = acceptPortion)
        }

        override fun onThermalStatusChanged(status: Int) {
            if (!IndexDeviceConditions.isOverheated(status)) checkAfterSettling(acceptPortion = false)
        }

        /** [acceptPortion]：即使只能再處理一小段也接續；解鎖（限先前因鎖屏被擋）或回到 App 才給一次。 */
        fun checkAfterSettling(acceptPortion: Boolean) {
            scope.launch {
                delay(settleMillis)
                if (MediaStoreScanner.resolveMediaAccessLevel(appContext) == MediaAccessLevel.NONE) {
                    if (disarm(this@Receiver)) {
                        preferences.takeDeferredIndexing()
                    }
                    return@launch
                }
                val allowance = IndexDeviceConditions.read(appContext).allowance
                val canResume = allowance == IndexAllowance.FULL ||
                    (acceptPortion && allowance == IndexAllowance.PORTION)
                if (canResume && disarm(this@Receiver)) {
                    IndexCoordinator.resumeDeferred(appContext, preferences)
                }
            }
        }
    }

    /** 連續收到多個事件時只有第一個能接續。 */
    private fun disarm(receiver: Receiver): Boolean = synchronized(lock) {
        if (armed !== receiver) return@synchronized false
        armed = null
        runCatching { receiver.appContext.unregisterReceiver(receiver) }
        runCatching { receiver.power.removeThermalStatusListener(receiver) }
        true
    }
}
