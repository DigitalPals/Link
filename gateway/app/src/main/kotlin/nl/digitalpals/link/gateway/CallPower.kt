package nl.digitalpals.link.gateway

import android.content.Context
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.os.SystemClock

/** Tied to one open audio handle, independently of idle standby. The CPU
 * lease expires even if the bridge worker stalls. Android decides whether
 * the Wi-Fi hint applies (foreground, screen on, connected to an AP). */
internal class CallPower(context: Context) {
    private val cpu = runCatching {
        context.getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LinkGateway:call")
            ?.apply { setReferenceCounted(false) }
    }.getOrNull()
    private val wifi = runCatching {
        context.applicationContext.getSystemService(WifiManager::class.java)
            ?.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "LinkGateway:call")
            ?.apply { setReferenceCounted(false) }
    }.getOrNull()
    private var closed = false
    private var renewAt = 0L

    init {
        renew()
        runCatching { wifi?.acquire() }
    }

    /** Called on the verification worker, never on a frame callback. */
    @Synchronized fun renew() {
        val now = SystemClock.elapsedRealtime()
        if (closed || now < renewAt) return
        renewAt = now + 5 * 60_000L
        runCatching { cpu?.acquire(10 * 60_000L) }
    }

    @Synchronized fun close() {
        if (closed) return
        closed = true
        runCatching { wifi?.takeIf { it.isHeld }?.release() }
        runCatching { cpu?.takeIf { it.isHeld }?.release() }
    }
}
