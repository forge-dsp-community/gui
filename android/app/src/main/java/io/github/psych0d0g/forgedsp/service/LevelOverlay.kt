package io.github.psych0d0g.forgedsp.service

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast

/**
 * The short hint "Sub +2 dB" (#50), never focused and never touchable, so the running app keeps its
 * input. With the right "display over other apps" (SYSTEM_ALERT_WINDOW, the user or the ROM grants it)
 * a small overlay that follows every step; without it a text toast, which needs no right but which
 * Android limits in rate for apps in the background: then at most one every [TOAST_MS].
 */
class LevelOverlay(private val ctx: Context) {
    private val main = Handler(Looper.getMainLooper())
    private var view: TextView? = null
    private var toast: Toast? = null
    private var lastToast = 0L
    private var pendingToast: String? = null
    private val hideRun = Runnable { hideNow() }
    private val toastRun = Runnable { pendingToast?.let { pendingToast = null; toastNow(it) } }

    fun show(text: String) = main.post {
        if (canOverlay() && runCatching { overlay(text) }.isSuccess) return@post
        val wait = lastToast + TOAST_MS - SystemClock.elapsedRealtime()
        if (wait <= 0) toastNow(text)
        else { pendingToast = text; main.removeCallbacks(toastRun); main.postDelayed(toastRun, wait) }
    }

    fun hide() = main.post { hideNow(); toast?.cancel() }

    private fun canOverlay() = Build.VERSION.SDK_INT < 23 || android.provider.Settings.canDrawOverlays(ctx)

    private fun overlay(text: String) {
        val v = view ?: TextView(ctx).also { tv ->
            val d = ctx.resources.displayMetrics.density
            tv.textSize = 26f
            tv.setTextColor(0xFFFFFFFF.toInt())
            tv.setPadding((24 * d).toInt(), (12 * d).toInt(), (24 * d).toInt(), (12 * d).toInt())
            tv.background = GradientDrawable().apply { setColor(0xCC202428.toInt()); cornerRadius = 14 * d }
            @Suppress("DEPRECATION")
            val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY else WindowManager.LayoutParams.TYPE_PHONE
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply { gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; y = (64 * d).toInt() }
            (ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager).addView(tv, lp)
            view = tv
        }
        v.text = text
        main.removeCallbacks(hideRun)
        main.postDelayed(hideRun, SHOW_MS)
    }

    private fun hideNow() {
        val v = view ?: return
        view = null
        runCatching { (ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(v) }
    }

    private fun toastNow(text: String) {
        lastToast = SystemClock.elapsedRealtime()
        toast?.cancel()
        toast = Toast.makeText(ctx, text, Toast.LENGTH_SHORT).also { it.show() }
    }

    companion object {
        private const val SHOW_MS = 1500L
        private const val TOAST_MS = 700L
    }
}
