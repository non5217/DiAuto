package com.andrerinas.openheadunit.neta

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup

/**
 * Captures a freeze-frame snapshot of the current Activity window (compositing any visible
 * `SurfaceView` such as Android Auto's video surface) for `NetaSocAccessibilityService`'s curtain,
 * matching BeeLauncher's `captureScreenSnapshotAsync`.
 */
object NetaScreenSnapshot {

    fun captureAsync(
        activity: Activity,
        handler: Handler = Handler(Looper.getMainLooper()),
        onReady: (Bitmap?) -> Unit
    ) {
        val window = activity.window
        val rootView = window?.decorView?.rootView
        val width = rootView?.width ?: 0
        val height = rootView?.height ?: 0
        if (window == null || rootView == null || width <= 0 || height <= 0) {
            onReady(null)
            return
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            onReady(captureSoftwareFallback(rootView, width, height))
            return
        }

        val windowBitmap = runCatching {
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        }.getOrNull()
        if (windowBitmap == null) {
            onReady(null)
            return
        }

        try {
            PixelCopy.request(window, windowBitmap, { copyResult ->
                if (copyResult != PixelCopy.SUCCESS) {
                    windowBitmap.recycle()
                    onReady(captureSoftwareFallback(rootView, width, height))
                    return@request
                }

                val surfaceView = findVisibleSurfaceView(rootView)
                if (surfaceView == null) {
                    onReady(windowBitmap)
                    return@request
                }

                val sw = surfaceView.width
                val sh = surfaceView.height
                val surfaceBitmap = runCatching {
                    Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888)
                }.getOrNull()
                if (surfaceBitmap == null) {
                    onReady(windowBitmap)
                    return@request
                }

                val loc = IntArray(2)
                surfaceView.getLocationInWindow(loc)
                try {
                    PixelCopy.request(surfaceView, surfaceBitmap, { surfaceResult ->
                        if (surfaceResult == PixelCopy.SUCCESS) {
                            // Draw the AA video surface frame into the window snapshot, then
                            // re-draw non-SurfaceView overlays (like the battery card) on top.
                            val canvas = Canvas(windowBitmap)
                            val dx = loc[0].toFloat() + surfaceView.translationX
                            val dy = loc[1].toFloat() + surfaceView.translationY
                            canvas.drawBitmap(surfaceBitmap, dx, dy, null)
                            runCatching { rootView.draw(canvas) }
                        }
                        surfaceBitmap.recycle()
                        onReady(windowBitmap)
                    }, handler)
                } catch (_: Throwable) {
                    surfaceBitmap.recycle()
                    onReady(windowBitmap)
                }
            }, handler)
        } catch (_: Throwable) {
            windowBitmap.recycle()
            onReady(captureSoftwareFallback(rootView, width, height))
        }
    }

    private fun findVisibleSurfaceView(root: View?): SurfaceView? {
        if (root == null || root.visibility != View.VISIBLE) return null
        if (root is SurfaceView) {
            val surface = root.holder?.surface
            if (root.width > 0 && root.height > 0 && surface != null && surface.isValid) {
                return root
            }
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val found = findVisibleSurfaceView(root.getChildAt(i))
                if (found != null) return found
            }
        }
        return null
    }

    private fun captureSoftwareFallback(root: View, width: Int, height: Int): Bitmap? =
        runCatching {
            val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            root.draw(Canvas(bmp))
            bmp
        }.getOrNull()
}
