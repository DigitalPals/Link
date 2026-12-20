package nl.digitalpals.link.call

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display

/**
 * Folded or unfolded, for Speaker when unfolded, from the call layer rather than an
 * activity: the call screen is often not in front (the home screen, another app, the
 * screen off at the ear), so androidx.window's WindowInfoTracker, which needs a
 * visible activity, can't be the source.
 *
 * Instead: a DisplayManager listener on the default display. On the Galaxy Z Fold the
 * default display switches between the cover panel and the inner panel when the phone
 * folds or unfolds, and DisplayManager reports that change to every process. The
 * phone counts as unfolded while the default display's smallest width is at least
 * 600 dp (the same width at which the home turns into two panes); the Fold8's cover is
 * about 416–475 dp wide, its inner screen about 880 dp.
 *
 * Limits: half-open (Flex mode) counts as unfolded, since the inner panel is on; with
 * the inner screen mirrored to an external display nothing changes; a phone that never
 * reaches 600 dp never counts as unfolded. Only the size is read, never what's shown.
 * So this is the fallback: while a call screen is in front it reports the posture its
 * window's folding feature shows (half-folded on a table included), and that wins
 * (`PostureReports`).
 */
class DisplayFoldMonitor(context: Context) : FoldPort {
    private val displays: DisplayManager? = context.applicationContext.getSystemService(DisplayManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var listener: DisplayManager.DisplayListener? = null

    fun isUnfolded(): Boolean {
        val display = runCatching { displays?.getDisplay(Display.DEFAULT_DISPLAY) }.getOrNull() ?: return false
        val metrics = DisplayMetrics()
        // getRealMetrics: the whole display, without an activity's window (the non-deprecated
        // WindowManager.getMaximumWindowMetrics needs a visual context).
        @Suppress("DEPRECATION")
        display.getRealMetrics(metrics)
        if (metrics.density <= 0f || metrics.widthPixels <= 0 || metrics.heightPixels <= 0) return false
        return minOf(metrics.widthPixels, metrics.heightPixels) / metrics.density >= UNFOLDED_MIN_DP
    }

    override fun watch(onChange: (unfolded: Boolean) -> Unit): Boolean {
        stop()
        val l = object : DisplayManager.DisplayListener {
            override fun onDisplayChanged(displayId: Int) {
                if (displayId == Display.DEFAULT_DISPLAY) onChange(isUnfolded())
            }

            override fun onDisplayAdded(displayId: Int) = Unit

            override fun onDisplayRemoved(displayId: Int) = Unit
        }
        try {
            displays?.registerDisplayListener(l, main)
            listener = l
        } catch (e: RuntimeException) {
            Log.w(TAG, "can't watch the display: ${e.javaClass.simpleName}")
        }
        return isUnfolded().also { Log.i(TAG, "watching fold: ${if (it) "unfolded" else "folded"}") }
    }

    override fun stop() {
        listener?.let { runCatching { displays?.unregisterDisplayListener(it) } }
        listener = null
    }

    private companion object {
        const val TAG = "LinkFold"
        const val UNFOLDED_MIN_DP = 600f
    }
}
