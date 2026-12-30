package com.andrerinas.openheadunit.neta

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.app.Activity
import android.content.ComponentName
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.core.content.ContextCompat
import com.andrerinas.openheadunit.utils.AppLog

/**
 * Reads Neta V battery SOC % without root using BeeLauncher's silent Accessibility scrape method:
 *
 * 1. Displays a full-screen `TYPE_ACCESSIBILITY_OVERLAY` freeze-frame curtain (`PixelCopy` snapshot
 *    of the current screen) so the user sees no flicker while Android Auto continues running.
 * 2. Launches `com.ts.MainUI` -> `com.ts.can.CanBaseCarInfoActivity` (`curPage = 0`) with no
 *    animation, scrapes `com.ts.MainUI:id/tv_hz_carinfo_cur_battery` (tapping the Recharge tab
 *    `btn_hz_carinfo_recharge` if MainUI opened on another tab).
 * 3. Immediately brings the caller Activity (e.g. `AapProjectionActivity`) back to the front and
 *    fades out the curtain once a video/UI frame is ready (or on a short safety timeout), aborting
 *    instantly if reverse gear (`NetaBackCarMonitor`) is engaged.
 */
class NetaSocAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private var curtainView: View? = null
    private var curtainBitmapRef: Bitmap? = null

    private var readStartMs: Long = 0L
    private var activeReturnActivity: Class<out Activity>? = null
    private var activeCallback: ((NetaSocPrefs.SocSnapshot?, Long) -> Unit)? = null
    private var retriedOpen = false
    private var wrongTabDetectedAtMs = 0L
    private var rechargeTabTappedAtMs = 0L

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!isSilentReadInProgress) return
            if (tryScrapeMainUi(passive = false)) return

            val elapsed = SystemClock.elapsedRealtime() - readStartMs
            if (wrongTabDetectedAtMs > 0L &&
                SystemClock.elapsedRealtime() - wrongTabDetectedAtMs >= 250L
            ) {
                wrongTabDetectedAtMs = 0L
                tapRechargeTab()
            }
            if (!retriedOpen && elapsed >= 1700L) {
                retriedOpen = true
                launchMainUiRecharge()
            }
            if (elapsed < 2600L) {
                handler.postDelayed(this, 35L)
            } else {
                AppLog.w("$TAG: Silent SOC read timed out after ${elapsed}ms")
                finishSilentRead(null)
            }
        }
    }

    private val reverseWatch = object : Runnable {
        override fun run() {
            if (!isSilentReadInProgress) return
            if (dropReadIfReversing()) return
            handler.postDelayed(this, REVERSE_CHECK_MS)
        }
    }

    private val returnAfterReverse = object : Runnable {
        override fun run() {
            val target = pendingReturnAfterReverse ?: return
            if (NetaBackCarMonitor.isReversing() == true) {
                handler.postDelayed(this, REVERSE_RETURN_CHECK_MS)
                return
            }
            val since = NetaBackCarMonitor.msSinceReverse()
            if (since != null && since < REVERSE_RETURN_AFTER_MS) {
                handler.postDelayed(this, REVERSE_RETURN_CHECK_MS)
                return
            }
            pendingReturnAfterReverse = null
            bringActivityToFront(target)
        }
    }

    private val safetyTimeoutRunnable = Runnable {
        if (isSilentReadInProgress) {
            AppLog.w("$TAG: Hard safety timeout hit — removing curtain")
            finishSilentRead(null)
        }
    }

    private val curtainReleaseFallbackRunnable = Runnable {
        releaseCurtainSmoothly()
    }

    private var pendingReturnAfterReverse: Class<out Activity>? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        NetaBackCarMonitor.start(this)
        wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        AppLog.i("$TAG: NetaSocAccessibilityService connected")
        handler.post { connectedListener?.invoke() }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString()
        if (pkg == NetaBackCarMonitor.PKG_MAIN_UI) {
            if (isSilentReadInProgress) {
                tryScrapeMainUi(passive = false)
            } else {
                tryScrapeMainUi(passive = true)
            }
        }
    }

    override fun onInterrupt() {
        // Required override; active poll/safety timers handle cleanup safely.
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        removeCurtainNow()
        isSilentReadInProgress = false
        isWaitingForHostResume = false
        NetaBackCarMonitor.setFastPoll(false)
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    private fun startSilentReadInternal(
        curtainBitmap: Bitmap?,
        returnActivity: Class<out Activity>?,
        onDone: ((NetaSocPrefs.SocSnapshot?, Long) -> Unit)?
    ): Boolean {
        if (isSilentReadInProgress) return false
        if (NetaBackCarMonitor.isReversing() == true) return false

        isSilentReadInProgress = true
        NetaBackCarMonitor.setFastPoll(true)
        readStartMs = SystemClock.elapsedRealtime()
        activeReturnActivity = returnActivity
        activeCallback = onDone
        retriedOpen = false
        wrongTabDetectedAtMs = 0L

        handler.post {
            showCurtainThen(curtainBitmap) {
                if (!isSilentReadInProgress) return@showCurtainThen
                if (dropReadIfReversing()) return@showCurtainThen
                handler.postDelayed(reverseWatch, REVERSE_CHECK_MS)
                launchMainUiRecharge()
                handler.removeCallbacks(pollRunnable)
                handler.postDelayed(pollRunnable, 60L)
            }
            handler.removeCallbacks(safetyTimeoutRunnable)
            handler.postDelayed(safetyTimeoutRunnable, 2900L)
        }
        return true
    }

    private fun launchMainUiRecharge() {
        val intent = Intent().apply {
            component = ComponentName(NetaBackCarMonitor.PKG_MAIN_UI, ACT_CAR_INFO)
            putExtra("curPage", 0)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        }
        runCatching { startActivity(intent) }.onFailure { err ->
            AppLog.w("$TAG: Failed to open MainUI Recharge: ${err.message}")
        }
    }

    private fun tapRechargeTab() {
        val now = SystemClock.elapsedRealtime()
        if (now - rechargeTabTappedAtMs < 450L) return
        val tabNode = findFirstNode(collectMainUiRoots(), ID_TAB_RECHARGE) ?: return
        rechargeTabTappedAtMs = now
        runCatching {
            var target: AccessibilityNodeInfo? = tabNode
            var depth = 0
            while (target != null && depth < 4) {
                if (target.isClickable && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return@runCatching
                }
                target = target.parent
                depth++
            }
            tabNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
    }

    private fun collectMainUiRoots(): List<AccessibilityNodeInfo> {
        val roots = ArrayList<AccessibilityNodeInfo>(4)
        runCatching {
            rootInActiveWindow?.let { root ->
                if (root.packageName?.toString() == NetaBackCarMonitor.PKG_MAIN_UI) {
                    roots.add(root)
                }
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            runCatching {
                val winList = windows
                if (winList != null) {
                    for (window in winList) {
                        val root = window.root ?: continue
                        if (root.packageName?.toString() == NetaBackCarMonitor.PKG_MAIN_UI) {
                            roots.add(root)
                        }
                    }
                }
            }
        }
        return roots
    }

    private fun findFirstNode(
        roots: List<AccessibilityNodeInfo>,
        viewId: String
    ): AccessibilityNodeInfo? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.JELLY_BEAN_MR2) return null
        for (root in roots) {
            val list = runCatching { root.findAccessibilityNodeInfosByViewId(viewId) }.getOrNull()
            if (!list.isNullOrEmpty()) {
                return list[0]
            }
        }
        return null
    }

    private fun tryScrapeMainUi(passive: Boolean): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.JELLY_BEAN_MR2) return false
        val roots = collectMainUiRoots()
        if (roots.isEmpty()) return false

        var socValue: Int? = null
        var tipText = ""
        var missingRechargeLayout = false

        for (root in roots) {
            val batteryNodes = runCatching {
                root.findAccessibilityNodeInfosByViewId(ID_CUR_BATTERY)
            }.getOrNull()
            if (!batteryNodes.isNullOrEmpty()) {
                for (node in batteryNodes) {
                    val parsed = NetaEvRangeCalculator.parseSocText(node.text?.toString())
                    if (parsed != null) {
                        socValue = parsed
                        break
                    }
                }
            }

            val tipNodes = runCatching {
                root.findAccessibilityNodeInfosByViewId(ID_RECHARGE_TIP)
            }.getOrNull()
            if (!tipNodes.isNullOrEmpty()) {
                tipText = tipNodes[0]?.text?.toString()?.trim().orEmpty()
            }

            if (socValue == null) {
                val layoutNodes = runCatching {
                    root.findAccessibilityNodeInfosByViewId(ID_RECHARGE_LAYOUT)
                }.getOrNull()
                if (layoutNodes.isNullOrEmpty()) {
                    missingRechargeLayout = true
                }
            }

            if (socValue != null) break
        }

        val validSoc = socValue
        if (validSoc == null || validSoc !in 0..100) {
            if (!passive && missingRechargeLayout && wrongTabDetectedAtMs == 0L) {
                wrongTabDetectedAtMs = SystemClock.elapsedRealtime()
            }
            return false
        }

        val nowMs = System.currentTimeMillis()
        NetaSocPrefs.saveSnapshot(this, validSoc, tipText, nowMs)
        val snapshot = NetaSocPrefs.SocSnapshot(validSoc, tipText, nowMs)

        if (passive) {
            handler.post { socListener?.invoke(snapshot, null) }
            return true
        }

        val elapsed = SystemClock.elapsedRealtime() - readStartMs
        AppLog.i("$TAG: Silent SOC read SUCCESS: $validSoc% tip='$tipText' in ${elapsed}ms")
        finishSilentRead(snapshot)
        return true
    }

    private fun dropReadIfReversing(): Boolean {
        if (NetaBackCarMonitor.isReversing() != true) return false
        AppLog.i("$TAG: Reversing detected — dropping silent SOC read")
        handler.removeCallbacks(pollRunnable)
        handler.removeCallbacks(safetyTimeoutRunnable)
        val cb = activeCallback
        val returnTarget = activeReturnActivity
        activeCallback = null
        activeReturnActivity = null
        isWaitingForHostResume = false
        removeCurtainNow()
        isSilentReadInProgress = false
        NetaBackCarMonitor.setFastPoll(false)
        cb?.invoke(null, 0L)
        if (returnTarget != null) {
            pendingReturnAfterReverse = returnTarget
            handler.postDelayed(returnAfterReverse, REVERSE_RETURN_CHECK_MS)
        }
        return true
    }

    private fun finishSilentRead(result: NetaSocPrefs.SocSnapshot?) {
        handler.removeCallbacks(reverseWatch)
        if (dropReadIfReversing()) return
        handler.removeCallbacks(pollRunnable)
        handler.removeCallbacks(safetyTimeoutRunnable)
        NetaBackCarMonitor.setFastPoll(false)

        val elapsed = SystemClock.elapsedRealtime() - readStartMs
        val cb = activeCallback
        val returnTarget = activeReturnActivity
        activeCallback = null
        activeReturnActivity = null

        if (returnTarget != null) {
            bringActivityToFront(returnTarget)
        } else {
            runCatching { performGlobalAction(GLOBAL_ACTION_BACK) }
        }

        if (result != null) {
            handler.post { socListener?.invoke(result, elapsed) }
        }
        handler.post { cb?.invoke(result, elapsed) }

        handler.removeCallbacks(curtainReleaseFallbackRunnable)
        if (returnTarget != null) {
            isWaitingForHostResume = true
            handler.postDelayed(curtainReleaseFallbackRunnable, 1050L)
        } else {
            handler.postDelayed(curtainReleaseFallbackRunnable, 360L)
        }
    }

    private fun bringActivityToFront(target: Class<out Activity>) {
        val intent = Intent(this, target).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION
            )
        }
        runCatching { startActivity(intent) }
    }

    private fun onHostFrameReadyInternal() {
        if (isWaitingForHostResume) {
            isWaitingForHostResume = false
            handler.removeCallbacks(curtainReleaseFallbackRunnable)
            releaseCurtainSmoothly()
        }
    }

    private fun releaseCurtainSmoothly() {
        isWaitingForHostResume = false
        val view = curtainView
        if (view == null) {
            isSilentReadInProgress = false
        } else {
            view.animate()
                .alpha(0f)
                .setDuration(55L)
                .withEndAction {
                    removeCurtainNow()
                    isSilentReadInProgress = false
                }
                .start()
        }
    }

    private fun showCurtainThen(bitmap: Bitmap?, onCurtainCommitted: () -> Unit) {
        showCurtain(bitmap)
        val view = curtainView
        if (view != null) {
            view.postOnAnimation {
                handler.postDelayed({ onCurtainCommitted() }, 45L)
            }
        } else {
            handler.post { onCurtainCommitted() }
        }
    }

    private fun showCurtain(bitmap: Bitmap?) {
        removeCurtainNow()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP_MR1) return
        val windowManager = wm ?: return
        val hasValidBitmap = bitmap != null && !bitmap.isRecycled

        val container = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor(if (hasValidBitmap) "#0B0E16" else "#E60B0E16"))
        }
        if (hasValidBitmap && bitmap != null) {
            val imageView = ImageView(container.context).apply {
                scaleType = ImageView.ScaleType.FIT_XY
                setImageBitmap(bitmap)
            }
            container.addView(
                imageView,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    Gravity.TOP or Gravity.START
                )
            )
        }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
        }

        runCatching {
            windowManager.addView(container, lp)
            curtainView = container
            curtainBitmapRef = bitmap
        }.onFailure { err ->
            AppLog.w("$TAG: Curtain overlay failed: ${err.message}")
        }
    }

    private fun removeCurtainNow() {
        val view = curtainView
        curtainView = null
        if (view != null) {
            runCatching { wm?.removeViewImmediate(view) }
        }
        val bmp = curtainBitmapRef
        curtainBitmapRef = null
        if (bmp != null && !bmp.isRecycled) {
            runCatching { bmp.recycle() }
        }
    }

    companion object {
        private const val TAG = "NetaSocA11y"
        private const val ACT_CAR_INFO = "com.ts.can.CanBaseCarInfoActivity"
        private const val ID_CUR_BATTERY = "com.ts.MainUI:id/tv_hz_carinfo_cur_battery"
        private const val ID_RECHARGE_LAYOUT = "com.ts.MainUI:id/can_hz_carinfo_recharge_layout"
        private const val ID_RECHARGE_TIP = "com.ts.MainUI:id/tv_hz_carinfo_recharge_tip"
        private const val ID_TAB_RECHARGE = "com.ts.MainUI:id/btn_hz_carinfo_recharge"

        private const val REVERSE_CHECK_MS = 200L
        private const val REVERSE_RETURN_AFTER_MS = 2000L
        private const val REVERSE_RETURN_CHECK_MS = 500L

        @Volatile
        private var instance: NetaSocAccessibilityService? = null

        @Volatile
        var isSilentReadInProgress: Boolean = false
            private set

        @Volatile
        var isWaitingForHostResume: Boolean = false
            private set

        @Volatile
        private var lastZombieBounceElapsedMs: Long = 0L

        @Volatile
        var socListener: ((NetaSocPrefs.SocSnapshot, Long?) -> Unit)? = null

        @Volatile
        var connectedListener: (() -> Unit)? = null

        private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }

        fun isServiceConnected(): Boolean = instance != null

        fun isEnabledInSettings(context: Context): Boolean {
            val expected = ComponentName(context, NetaSocAccessibilityService::class.java)
            val flat = expected.flattenToString()
            val shortFlat = expected.flattenToShortString()
            val raw = runCatching {
                Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                )
            }.getOrNull() ?: return false
            return raw.split(':').any { entry ->
                val trimmed = entry.trim()
                trimmed.equals(flat, ignoreCase = true) ||
                    trimmed.equals(shortFlat, ignoreCase = true)
            }
        }

        fun requestSilentRead(
            curtainBitmap: Bitmap?,
            returnActivity: Class<out Activity>?,
            onDone: ((NetaSocPrefs.SocSnapshot?, Long) -> Unit)? = null
        ): Boolean {
            val svc = instance ?: return false
            return svc.startSilentReadInternal(curtainBitmap, returnActivity, onDone)
        }

        fun notifyHostFrameReady() {
            instance?.onHostFrameReadyInternal()
        }

        fun openAccessibilitySettings(context: Context) {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(intent) }
        }

        /**
         * Self-enables the AccessibilityService automatically if `WRITE_SECURE_SETTINGS` was
         * granted via ADB, including BeeLauncher's zombie-binding bounce recovery.
         */
        fun ensureEnabled(context: Context): Boolean {
            if (isServiceConnected()) return true
            val appCtx = context.applicationContext
            if (ContextCompat.checkSelfPermission(
                    appCtx,
                    Manifest.permission.WRITE_SECURE_SETTINGS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                return false
            }

            return runCatching {
                val resolver = appCtx.contentResolver
                val cn = ComponentName(appCtx.packageName, NetaSocAccessibilityService::class.java.name)
                val flat = cn.flattenToString()
                val current = Settings.Secure.getString(
                    resolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                )
                val merged = mergeEnabledServices(current, flat)
                val enabledFlag = Settings.Secure.getInt(
                    resolver,
                    Settings.Secure.ACCESSIBILITY_ENABLED,
                    0
                )
                if (merged != current || enabledFlag != 1) {
                    Settings.Secure.putString(
                        resolver,
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                        merged
                    )
                    Settings.Secure.putInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
                    AppLog.i("$TAG: Self-healed Accessibility service via WRITE_SECURE_SETTINGS ($flat)")
                    mainHandler.postDelayed({
                        if (!isServiceConnected()) {
                            bounceZombieComponentBinding(appCtx, cn)
                        }
                    }, 1800L)
                } else {
                    bounceZombieComponentBinding(appCtx, cn)
                }
                true
            }.getOrDefault(false)
        }

        internal fun shortFormOf(serviceComponent: String): String? {
            val slashIdx = serviceComponent.indexOf('/')
            if (slashIdx <= 0) return null
            val pkg = serviceComponent.substring(0, slashIdx)
            val cls = serviceComponent.substring(slashIdx + 1)
            return if (cls.startsWith("$pkg.")) "$pkg/${cls.removePrefix(pkg)}" else null
        }

        internal fun mergeEnabledServices(existing: String?, serviceComponent: String): String {
            val shortForm = shortFormOf(serviceComponent)
            val entries = existing.orEmpty()
                .split(':')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toMutableList()
            if (entries.none {
                    it.equals(serviceComponent, ignoreCase = true) ||
                        (shortForm != null && it.equals(shortForm, ignoreCase = true))
                }
            ) {
                entries.add(serviceComponent)
            }
            return entries.joinToString(":")
        }

        internal fun removeService(existing: String?, serviceComponent: String): String {
            val shortForm = shortFormOf(serviceComponent)
            return existing.orEmpty()
                .split(':')
                .map { it.trim() }
                .filter {
                    it.isNotEmpty() &&
                        !it.equals(serviceComponent, ignoreCase = true) &&
                        (shortForm == null || !it.equals(shortForm, ignoreCase = true))
                }
                .joinToString(":")
        }

        private fun bounceZombieComponentBinding(appCtx: Context, cn: ComponentName) {
            if (isServiceConnected()) return
            val now = SystemClock.elapsedRealtime()
            if (now - lastZombieBounceElapsedMs < 12_000L) return
            lastZombieBounceElapsedMs = now

            runCatching {
                val resolver: ContentResolver = appCtx.contentResolver
                val pm: PackageManager = appCtx.packageManager
                val flat = cn.flattenToString()
                val without = removeService(
                    Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
                    flat
                )
                Settings.Secure.putString(
                    resolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                    without
                )
                pm.setComponentEnabledSetting(
                    cn,
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP
                )
                mainHandler.postDelayed({
                    runCatching {
                        pm.setComponentEnabledSetting(
                            cn,
                            PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                            PackageManager.DONT_KILL_APP
                        )
                    }
                    mainHandler.postDelayed({
                        if (!isServiceConnected()) {
                            runCatching {
                                val restored = mergeEnabledServices(
                                    Settings.Secure.getString(
                                        resolver,
                                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                                    ),
                                    flat
                                )
                                Settings.Secure.putString(
                                    resolver,
                                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                                    restored
                                )
                                Settings.Secure.putInt(
                                    resolver,
                                    Settings.Secure.ACCESSIBILITY_ENABLED,
                                    1
                                )
                            }
                        }
                    }, 350L)
                }, 550L)
            }
        }
    }
}
