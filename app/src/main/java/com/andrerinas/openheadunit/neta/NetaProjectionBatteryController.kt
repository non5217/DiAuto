package com.andrerinas.openheadunit.neta

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.Toast
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.aap.AapProjectionActivity
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.HeadUnitScreenConfig
import com.andrerinas.openheadunit.utils.NightMode
import com.andrerinas.openheadunit.utils.Settings
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Hosts and coordinates `NavBatteryCardView` inside `AapProjectionActivity`, wiring:
 * - AAP navigation updates (`NetaNavStateBus`) -> `NavBatteryCardPolicy` (20s touch hide, 8s route-change hide)
 * - Periodic & on-demand silent SOC reads (`NetaSocAccessibilityService` + `NetaScreenSnapshot` `PixelCopy` curtain)
 * - Seamless curtain release once Android Auto renders a frame after returning from `com.ts.MainUI`
 * - BeeLauncher-calibrated bottom-right viewport scaling and positioning.
 */
class NetaProjectionBatteryController(
    private val activity: AapProjectionActivity,
    private val settings: Settings,
    private val isStreamingVideo: () -> Boolean,
    private val isOverlayBlocking: () -> Boolean,
    private val projectionViewProvider: () -> View?,
    private val lastFrameRenderedMsProvider: () -> Long
) {
    private val handler = Handler(Looper.getMainLooper())
    private val policy = NavBatteryCardPolicy()

    private var container: FrameLayout? = null
    private var cardView: NavBatteryCardView? = null

    private var currentSocPercent: Int? = null
    private var currentChargingTip: String = ""
    private var lastSocUpdatedMs: Long = 0L
    private var remainingKm: Double? = null
    private var isNightMode: Boolean = false
    private var isResumed: Boolean = false
    private var isUserTouching: Boolean = false
    private var lastTouchUpElapsedMs: Long = 0L
    private var pendingRefreshOnA11yConnect: Boolean = false
    private var pendingRefreshWasManual: Boolean = false
    private var forcePreviewShown: Boolean = false

    private val returnVisibleRunnable = Runnable { render() }

    private val autoRefreshRunnable = object : Runnable {
        override fun run() {
            if (!isResumed) return
            if (!NetaSocPrefs.isCardEnabled(activity)) return
            val intervalSec = NetaSocPrefs.getIntervalSeconds(activity)
            if (intervalSec <= 0) return

            if (shouldSkipAutoSocRefreshNow()) {
                // Retry shortly after touch/overlay/reverse clears rather than waiting full interval.
                handler.postDelayed(this, 15_000L)
                return
            }
            triggerSilentSocRefresh(manual = false)
            scheduleSocAutoRefresh()
        }
    }

    private val initialRouteRefreshRunnable = Runnable {
        if (!isResumed || !NetaSocPrefs.isCardEnabled(activity)) return@Runnable
        val ageMs = System.currentTimeMillis() - lastSocUpdatedMs
        if (currentSocPercent == null || ageMs >= 60_000L) {
            if (!shouldSkipAutoSocRefreshNow()) {
                triggerSilentSocRefresh(manual = false)
            }
        }
    }

    private var resumePreFrameMs: Long = 0L
    private var resumeWaitStartElapsedMs: Long = 0L
    private val hostFrameReadyWatchRunnable = object : Runnable {
        override fun run() {
            if (!NetaSocAccessibilityService.isWaitingForHostResume) return
            val now = SystemClock.elapsedRealtime()
            val waited = now - resumeWaitStartElapsedMs
            val latestFrame = lastFrameRenderedMsProvider()
            if (latestFrame > resumePreFrameMs || waited >= 420L) {
                NetaSocAccessibilityService.notifyHostFrameReady()
            } else {
                handler.postDelayed(this, 30L)
            }
        }
    }

    private val navListener: (NetaNavStateBus.NavUpdate) -> Unit = { upd ->
        val wasVisible = policy.isVisible(System.currentTimeMillis())
        policy.onNavigation(
            active = upd.isActive,
            destination = upd.destinationAddress,
            destinationCount = upd.destinationCount,
            nowMs = System.currentTimeMillis()
        )
        if (upd.isActive == false) {
            remainingKm = null
        }
        val dist = upd.remainingDistanceKm
        if (dist != null && dist > 0.0) {
            remainingKm = dist
        }
        render()
        if (upd.isActive == true && !wasVisible && isResumed &&
            NetaBackCarMonitor.isNetaHeadUnit(activity) &&
            NetaSocPrefs.isCardEnabled(activity)
        ) {
            handler.removeCallbacks(initialRouteRefreshRunnable)
            handler.postDelayed(initialRouteRefreshRunnable, 1500L)
        }
    }

    private val socListener: (NetaSocPrefs.SocSnapshot, Long?) -> Unit = { snapshot, _ ->
        applySnapshot(snapshot)
        render()
    }

    private val a11yConnectedListener: () -> Unit = {
        if (pendingRefreshOnA11yConnect && isResumed) {
            val manual = pendingRefreshWasManual
            pendingRefreshOnA11yConnect = false
            triggerSilentSocRefresh(manual)
        }
    }

    fun attach(parent: FrameLayout) {
        container = parent
        isNightMode = NightMode(settings, false).current

        val snapshot = NetaSocPrefs.loadSnapshot(activity)
        applySnapshot(snapshot)

        val view = NavBatteryCardView(activity).apply {
            visibility = View.GONE
            setNight(isNightMode)
        }
        cardView = view
        parent.addView(view, FrameLayout.LayoutParams(1, 1))
        parent.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or2, ob ->
            if ((r - l) != (or2 - ol) || (b - t) != (ob - ot)) {
                handler.post { render() }
            }
        }

        NetaBackCarMonitor.start(activity)
        NetaNavStateBus.addListener(navListener)
        NetaSocAccessibilityService.socListener = socListener
        NetaSocAccessibilityService.connectedListener = a11yConnectedListener

        // Apply any already-active navigation snapshot
        navListener(NetaNavStateBus.latest)
    }

    fun onResume() {
        isResumed = true
        applySnapshot(NetaSocPrefs.loadSnapshot(activity))
        isNightMode = NightMode(settings, false).current

        if (NetaSocAccessibilityService.isWaitingForHostResume) {
            resumePreFrameMs = lastFrameRenderedMsProvider()
            resumeWaitStartElapsedMs = SystemClock.elapsedRealtime()
            handler.removeCallbacks(hostFrameReadyWatchRunnable)
            handler.postDelayed(hostFrameReadyWatchRunnable, 30L)
        }

        if (NetaBackCarMonitor.isNetaHeadUnit(activity) && NetaSocPrefs.isCardEnabled(activity)) {
            NetaSocAccessibilityService.ensureEnabled(activity)
            scheduleSocAutoRefresh()
            val intervalMs = NetaSocPrefs.getIntervalSeconds(activity) * 1000L
            val staleThresholdMs = if (intervalMs > 0L) intervalMs else 300_000L
            val ageMs = System.currentTimeMillis() - lastSocUpdatedMs
            if (currentSocPercent == null || ageMs >= staleThresholdMs) {
                handler.removeCallbacks(initialRouteRefreshRunnable)
                handler.postDelayed(initialRouteRefreshRunnable, 2200L)
            }
        }

        render()
    }

    fun onPause() {
        isResumed = false
        isUserTouching = false
        handler.removeCallbacks(autoRefreshRunnable)
        handler.removeCallbacks(initialRouteRefreshRunnable)
        handler.removeCallbacks(returnVisibleRunnable)
        handler.removeCallbacks(hostFrameReadyWatchRunnable)
    }

    fun onDestroy() {
        onPause()
        NetaNavStateBus.removeListener(navListener)
        if (NetaSocAccessibilityService.socListener === socListener) {
            NetaSocAccessibilityService.socListener = null
        }
        if (NetaSocAccessibilityService.connectedListener === a11yConnectedListener) {
            NetaSocAccessibilityService.connectedListener = null
        }
        cardView = null
        container = null
    }

    fun onDisconnected() {
        policy.onNavigation(active = false)
        remainingKm = null
        render()
    }

    fun onProjectionTouch(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                isUserTouching = true
                policy.onTouch(System.currentTimeMillis())
                render()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isUserTouching = false
                lastTouchUpElapsedMs = SystemClock.elapsedRealtime()
            }
        }
    }

    fun onNightModeChanged(isNight: Boolean) {
        isNightMode = isNight
        cardView?.setNight(isNight)
        render()
    }

    fun onSettingsOrViewportChanged(manualRefreshRequested: Boolean = false) {
        applySnapshot(NetaSocPrefs.loadSnapshot(activity))
        scheduleSocAutoRefresh()
        render()
        if (manualRefreshRequested && isResumed) {
            handler.postDelayed({ triggerSilentSocRefresh(manual = true) }, 180L)
        }
    }

    fun setTestPreview(shown: Boolean) {
        forcePreviewShown = shown
        if (shown) {
            policy.onNavigation(active = true, nowMs = System.currentTimeMillis())
        }
        render()
    }

    fun triggerSilentSocRefresh(manual: Boolean) {
        if (!manual && !NetaBackCarMonitor.isNetaHeadUnit(activity)) return
        if (!manual && shouldSkipAutoSocRefreshNow()) return

        if (!NetaSocAccessibilityService.isServiceConnected()) {
            if (!NetaSocAccessibilityService.ensureEnabled(activity)) {
                if (manual) {
                    Toast.makeText(
                        activity,
                        R.string.neta_soc_enable_accessibility_prompt,
                        Toast.LENGTH_LONG
                    ).show()
                    NetaSocAccessibilityService.openAccessibilitySettings(activity)
                }
                return
            }
            pendingRefreshOnA11yConnect = true
            pendingRefreshWasManual = manual
            handler.postDelayed({
                if (pendingRefreshOnA11yConnect) {
                    pendingRefreshOnA11yConnect = false
                    if (manual && !NetaSocAccessibilityService.isServiceConnected()) {
                        Toast.makeText(
                            activity,
                            R.string.neta_soc_enable_accessibility_prompt,
                            Toast.LENGTH_LONG
                        ).show()
                        NetaSocAccessibilityService.openAccessibilitySettings(activity)
                    }
                }
            }, NetaSocPrefs.USER_TOUCH_GRACE_MS)
            return
        }

        if (NetaSocAccessibilityService.isSilentReadInProgress ||
            NetaBackCarMonitor.isReversing() == true
        ) {
            return
        }

        val invokeRead: (android.graphics.Bitmap?) -> Unit = { bitmap ->
            val started = NetaSocAccessibilityService.requestSilentRead(
                curtainBitmap = bitmap,
                returnActivity = AapProjectionActivity::class.java
            ) { snapshot, _ ->
                if (snapshot != null) {
                    applySnapshot(snapshot)
                    render()
                    if (manual) {
                        Toast.makeText(
                            activity,
                            activity.getString(
                                R.string.neta_soc_refresh_success_toast,
                                snapshot.socPercent ?: 0
                            ),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                } else if (manual) {
                    Toast.makeText(
                        activity,
                        R.string.neta_soc_refresh_failed_toast,
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            if (!started && bitmap != null && !bitmap.isRecycled) {
                bitmap.recycle()
            }
        }

        if (isResumed) {
            NetaScreenSnapshot.captureAsync(activity, handler, invokeRead)
        } else {
            invokeRead(null)
        }
    }

    fun render() {
        val card = cardView ?: return
        val parent = container ?: return
        handler.removeCallbacks(returnVisibleRunnable)

        val nowMs = System.currentTimeMillis()
        val msUntilReturn = policy.msUntilReturn(nowMs)
        if (msUntilReturn != null) {
            handler.postDelayed(returnVisibleRunnable, msUntilReturn + 50L)
        }

        val enabled = NetaSocPrefs.isCardEnabled(activity) || forcePreviewShown
        if (!enabled || (!isStreamingVideo() && !forcePreviewShown)) {
            card.visibility = View.GONE
            return
        }

        val containerW = parent.width
        val containerH = parent.height
        if (containerW <= 0 || containerH <= 0) {
            card.visibility = View.GONE
            return
        }

        val socForBuild = currentSocPercent ?: if (forcePreviewShown) 75 else null
        val reservePct = NetaSocPrefs.getReservePercent(activity)
        val model = NavBatteryCardText.build(
            socPercent = socForBuild,
            reservePercent = reservePct,
            arrivalSocPercent = null,
            remainingKm = remainingKm
        )

        val shouldShow = model != null && (policy.isVisible(nowMs) || forcePreviewShown)
        if (!shouldShow || model == null) {
            card.visibility = View.GONE
            return
        }

        val viewport = computeActiveVideoBounds(containerW, containerH)
        val negotiatedH = HeadUnitScreenConfig.getNegotiatedHeight().coerceAtLeast(480)
        val activeVideoH = (negotiatedH - HeadUnitScreenConfig.getHeightMargin()).coerceAtLeast(480)
        val aaDpi = HeadUnitScreenConfig.getDensityDpi().coerceIn(100, 420)
        val pxPerVideoPx = viewport.height / activeVideoH.toFloat()
        val dpiScale = (((aaDpi / 160f) * pxPerVideoPx) / NAV_CARD_REF_SCREEN_PX_PER_AA_DP)
            .coerceIn(0.55f, 1.85f)

        val inset = NavBatteryCardView.SHADOW_INSET_PX * dpiScale
        val cardContentW = NavBatteryCardView.WIDTH_PX * dpiScale
        val cardContentH = NavBatteryCardView.HEIGHT_PX * dpiScale
        val totalW = (cardContentW + (2f * inset)).roundToInt()
        val totalH = (cardContentH + (2f * inset)).roundToInt()

        val rawLeft = (viewport.right - (NAV_CARD_RIGHT_GAP_PX * dpiScale) - cardContentW - inset)
            .roundToInt()
        val rawTop = (viewport.bottom - (NAV_CARD_BOTTOM_GAP_PX * dpiScale) - cardContentH - inset)
            .roundToInt()

        val clampedLeft = rawLeft.coerceIn(0, (containerW - totalW).coerceAtLeast(0))
        val clampedTop = rawTop.coerceIn(0, (containerH - totalH).coerceAtLeast(0))

        val lp = (card.layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(totalW, totalH)
        if (lp.width != totalW ||
            lp.height != totalH ||
            lp.leftMargin != clampedLeft ||
            lp.topMargin != clampedTop ||
            lp.gravity != (Gravity.TOP or Gravity.START)
        ) {
            lp.width = totalW
            lp.height = totalH
            lp.leftMargin = clampedLeft
            lp.topMargin = clampedTop
            lp.gravity = Gravity.TOP or Gravity.START
            card.layoutParams = lp
        }

        card.scaleX = if (settings.hudMirroring) -1f else 1f
        card.scale = dpiScale
        card.setNight(isNightMode)
        card.setModel(model)
        card.visibility = View.VISIBLE
    }

    private data class ViewportBounds(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float
    ) {
        val width: Float get() = (right - left).coerceAtLeast(1f)
        val height: Float get() = (bottom - top).coerceAtLeast(1f)
    }

    private fun computeActiveVideoBounds(containerW: Int, containerH: Int): ViewportBounds {
        val projView = projectionViewProvider()
        if (projView == null || projView.width <= 0 || projView.height <= 0) {
            return ViewportBounds(0f, 0f, containerW.toFloat(), containerH.toFloat())
        }

        val viewW = projView.width.toFloat()
        val viewH = projView.height.toFloat()
        val cx = projView.left + (viewW / 2f) + projView.translationX
        val cy = projView.top + (viewH / 2f) + projView.translationY

        // Account for any aspect-ratio margin inside the negotiated AA stream
        val negW = HeadUnitScreenConfig.getNegotiatedWidth().coerceAtLeast(800).toFloat()
        val negH = HeadUnitScreenConfig.getNegotiatedHeight().coerceAtLeast(480).toFloat()
        val activeRatioW = ((negW - HeadUnitScreenConfig.getWidthMargin()) / negW).coerceIn(0.5f, 1f)
        val activeRatioH = ((negH - HeadUnitScreenConfig.getHeightMargin()) / negH).coerceIn(0.5f, 1f)

        val effW = min(containerW.toFloat(), viewW * kotlin.math.abs(projView.scaleX)) * activeRatioW
        val effH = min(containerH.toFloat(), viewH * kotlin.math.abs(projView.scaleY)) * activeRatioH

        val left = (cx - (effW / 2f)).coerceIn(0f, containerW.toFloat())
        val right = (cx + (effW / 2f)).coerceIn(left + 1f, containerW.toFloat())
        val top = (cy - (effH / 2f)).coerceIn(0f, containerH.toFloat())
        val bottom = (cy + (effH / 2f)).coerceIn(top + 1f, containerH.toFloat())
        return ViewportBounds(left, top, right, bottom)
    }

    private fun applySnapshot(snapshot: NetaSocPrefs.SocSnapshot) {
        if (snapshot.socPercent != null) {
            currentSocPercent = snapshot.socPercent
            currentChargingTip = snapshot.chargingTipRaw
            lastSocUpdatedMs = snapshot.updatedAtMs
        }
    }

    private fun scheduleSocAutoRefresh() {
        handler.removeCallbacks(autoRefreshRunnable)
        if (!NetaBackCarMonitor.isNetaHeadUnit(activity)) return
        if (!NetaSocPrefs.isCardEnabled(activity)) return
        val intervalSec = NetaSocPrefs.getIntervalSeconds(activity)
        if (intervalSec > 0) {
            handler.postDelayed(autoRefreshRunnable, intervalSec * 1000L)
        }
    }

    private fun shouldSkipAutoSocRefreshNow(): Boolean =
        NetaSocPrefs.shouldSkipAutoRefresh(
            isManual = false,
            hasWindowFocus = isResumed && activity.hasWindowFocus(),
            overlayBlocking = isOverlayBlocking() ||
                activity.supportFragmentManager.findFragmentByTag("QuickSettings") != null,
            isUserTouchingScreen = isUserTouching,
            nowElapsedMs = SystemClock.elapsedRealtime(),
            lastTouchUpElapsedMs = lastTouchUpElapsedMs,
            reversing = NetaBackCarMonitor.isReversing(),
            msSinceReverse = NetaBackCarMonitor.msSinceReverse()
        )

    companion object {
        private const val NAV_CARD_BOTTOM_GAP_PX = 171f
        private const val NAV_CARD_RIGHT_GAP_PX = 162f
        private const val NAV_CARD_REF_SCREEN_PX_PER_AA_DP = 0.9541956f
        const val EXTRA_NETA_MANUAL_SOC_REFRESH = "neta_manual_soc_refresh"
        const val EXTRA_TEST_BATTERY_CARD = "aa_test_battery_card"
    }
}
