package com.kyufie.phonefs.service

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.View
import android.view.WindowManager

/**
 * A 1x1 invisible overlay that makes the app visible for a moment, so that the
 * service can try to add the camera type after a boot start.
 * All methods must be called on the main thread.
 */
internal class BootOverlay(private val context: Context) {
    private val handler = Handler(Looper.getMainLooper())
    private var view: View? = null

    /**
     * Calls [onVisible] shortly after the overlay window becomes visible, then
     * removes the overlay. Does nothing if it can't be shown.
     */
    fun show(onVisible: () -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        if (view != null || !Settings.canDrawOverlays(context)) return

        val overlay = object : View(context) {
            private var scheduled = false

            override fun onWindowVisibilityChanged(visibility: Int) {
                super.onWindowVisibilityChanged(visibility)
                if (visibility != VISIBLE || scheduled) return
                scheduled = true
                handler.postDelayed({
                    onVisible()
                    remove()
                }, SETTLE_DELAY_MS)
            }
        }
        val params = WindowManager.LayoutParams(
            1,
            1,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply { alpha = 0f }
        try {
            context.getSystemService(WindowManager::class.java).addView(overlay, params)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not add the boot overlay", e)
            return
        }
        view = overlay
        handler.postDelayed(::remove, TIMEOUT_MS)
    }

    fun remove() {
        handler.removeCallbacksAndMessages(null)
        view?.let { context.getSystemService(WindowManager::class.java).removeView(it) }
        view = null
    }

    private companion object {
        const val TAG = "BootOverlay"
        const val SETTLE_DELAY_MS = 500L
        const val TIMEOUT_MS = 5_000L
    }
}
