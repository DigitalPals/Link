package nl.digitalpals.link.call

import android.util.Log
import com.google.firebase.messaging.RemoteMessage
import nl.digitalpals.link.api.RingReport

/** One handset clock. No caller, device or call identifiers. */
internal class RingTiming(
    private val receivedNs: Long = System.nanoTime(),
    private val priority: Int? = null,
    private val originalPriority: Int? = null,
    private val receivedAtMs: Long = System.currentTimeMillis(),
) {
    val fromPush = priority != null
    var presented = false
        private set

    fun record(ring: Int?, stage: String, accepted: Boolean): String {
        if (stage == "notification") presented = true
        Log.i("LinkRing", sample(ring, stage, accepted, System.nanoTime()))
        return stage + if (accepted) "_accepted" else "_failed"
    }

    fun report(ring: Int, event: String): RingReport {
        val elapsed = if (event == "received") 0L else ((System.nanoTime() - receivedNs) / 1_000_000).coerceIn(0L, 300_000L)
        val delivered = if (event != "received") null else when (priority) {
            RemoteMessage.PRIORITY_HIGH -> "high"
            RemoteMessage.PRIORITY_NORMAL -> "normal"
            else -> null
        }
        return RingReport(ring, if (fromPush) "push" else "view", event, receivedAtMs, elapsed, pushPriority = delivered)
    }

    internal fun sample(ring: Int?, stage: String, accepted: Boolean, nowNs: Long): String {
        val source = if (priority == null) "view" else "push priority=$priority/$originalPriority"
        val outcome = if (accepted) "accepted" else "failed"
        val elapsed = (nowNs - receivedNs).coerceAtLeast(0) / 1_000_000
        return "ring_timing source=$source ring=${ring ?: 0} $stage=$outcome elapsed_ms=$elapsed"
    }
}
