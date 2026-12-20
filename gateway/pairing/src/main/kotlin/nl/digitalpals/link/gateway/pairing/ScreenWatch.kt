package nl.digitalpals.link.gateway.pairing

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import nl.digitalpals.link.gateway.contract.Panel

/** Count the built-in panel, independent of CPU wake locks. Ignore external displays. */
internal class ScreenWatch(private val clock: () -> Long = SystemClock::elapsedRealtime) : DisplayManager.DisplayListener {
    data class Snapshot(val panel: Panel, val seconds: Int, val wakes: Int)

    private var manager: DisplayManager? = null
    private var panel = Panel.unknown
    private var since = 0L
    private var total = 0L
    private var wakes = 0

    fun start(context: Context) {
        manager = context.getSystemService(DisplayManager::class.java)
        manager?.registerDisplayListener(this, Handler(Looper.getMainLooper()))
        onDisplayChanged(Display.DEFAULT_DISPLAY)
    }

    fun stop() {
        manager?.unregisterDisplayListener(this)
        manager = null
        observe(Panel.unknown)
    }

    override fun onDisplayAdded(id: Int) = onDisplayChanged(id)
    override fun onDisplayRemoved(id: Int) = onDisplayChanged(id)
    override fun onDisplayChanged(id: Int) {
        if (id != Display.DEFAULT_DISPLAY) return
        observe(when (manager?.getDisplay(id)?.state) {
            Display.STATE_ON, Display.STATE_ON_SUSPEND -> Panel.on
            Display.STATE_DOZE, Display.STATE_DOZE_SUSPEND -> Panel.doze
            Display.STATE_OFF -> Panel.off
            else -> Panel.unknown
        })
    }

    @Synchronized fun observe(next: Panel) {
        if (panel == next) return
        val now = clock()
        if (panel == Panel.on) total += now - since
        if (next == Panel.on && panel != Panel.unknown && wakes < Int.MAX_VALUE) wakes++
        panel = next
        since = now
    }

    @Synchronized fun snapshot(): Snapshot {
        val duration = total + if (panel == Panel.on) clock() - since else 0
        return Snapshot(panel, (duration / 1_000).coerceIn(0, Int.MAX_VALUE.toLong()).toInt(), wakes)
    }
}
