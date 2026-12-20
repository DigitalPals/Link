package nl.digitalpals.link.sip

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.Locale
import kotlin.math.roundToInt
import nl.digitalpals.link.api.CallQualityReport

/** A connected leg's quality report, for the call service's call [callId] ([SipEngine.reports]). */
data class LegReport(val callId: String, val report: CallQualityReport)

/**
 * One connected leg, from its connect to its end: what its quality report needs. It counts how
 * often the call's sound moved to another output and how often the phone's default network
 * changed. To compare, it keeps only the output's id and an in-memory network key, which never
 * reach a log or the report.
 */
internal class LegStats(val callId: String) {
    private var routeId: String? = null
    private var networkKey: Long? = null

    /** The phone has a default network now; null until the first report of one (or none). */
    var networkUp: Boolean? = null
        private set
    var routeChanges = 0
        private set
    var networkChanges = 0
        private set

    /** The audio's numbers from Linphone at the end; null when its audio never ran. */
    var quality: CallQuality? = null

    /** The output the call plays through now. The first one is where it starts; each other one is a change. */
    fun route(id: String?) {
        if (id == null || id == routeId) return
        if (routeId != null) routeChanges++
        routeId = id
    }

    /**
     * The default network now ([key]), or none (null). The first network is where the leg starts;
     * each other one is a change (Wi-Fi to mobile data, back to Wi-Fi, another Wi-Fi). A network
     * lost and a new one later is one change.
     */
    fun network(key: Long?) {
        networkUp = key != null
        if (key == null || key == networkKey) return
        if (networkKey != null) networkChanges++
        networkKey = key
    }

    fun report(end: String): CallQualityReport = QualityReports.report(quality, routeChanges, networkChanges, end)
}

/** Linphone's numbers as the call service takes them: whole numbers within its limits, fixed words. */
internal object QualityReports {
    /** Reasons Linphone gives when the connection to Link broke. */
    private val LOST_LINK = setOf("IOError", "NoResponse", "ServerTimeout")

    fun codec(mime: String?): String = when (val m = mime?.lowercase(Locale.ROOT)) {
        CallQualityReport.OPUS, CallQualityReport.G722, CallQualityReport.PCMA -> m
        else -> CallQualityReport.UNKNOWN
    }

    /**
     * How a connected leg ended. [failed]: Linphone's Error state, [reason] its reason's name
     * ("IOError"). [hadAudio]: its audio ran ([LegStats.quality]). [networkUp]: the phone had a
     * network at the end (null: not known).
     *
     * - `network`: the phone had no network, or an error said the connection to Link broke;
     * - `audio`: the network stayed, but Linphone ended the call because its audio stopped (an
     *   IOError at End: no RTP came for its timeout), or the audio never ran;
     * - `unknown`: any other error;
     * - `normal`: hung up by either side.
     */
    fun end(failed: Boolean, reason: String?, hadAudio: Boolean, networkUp: Boolean?): String = when {
        networkUp == false -> CallQualityReport.NETWORK
        failed && reason in LOST_LINK -> CallQualityReport.NETWORK
        !failed && reason == "IOError" -> CallQualityReport.AUDIO
        !hadAudio -> CallQualityReport.AUDIO
        failed -> CallQualityReport.UNKNOWN
        else -> CallQualityReport.NORMAL
    }

    fun report(q: CallQuality?, routeChanges: Int, networkChanges: Int, end: String): CallQualityReport = CallQualityReport(
        codec = codec(q?.codec),
        end = end,
        rxLossPct = whole(q?.peakRxLossRate, CallQualityReport.MAX_PCT),
        txLossPct = whole(q?.peakTxLossRate, CallQualityReport.MAX_PCT),
        rxJitterMs = ms(q?.peakRxJitterS),
        txJitterMs = ms(q?.peakTxJitterS),
        jitterBufferMs = whole(q?.jitterBufferMs, CallQualityReport.MAX_MS),
        rttMs = ms(q?.roundTripDelayS),
        lostPackets = count(q?.lostPackets, CallQualityReport.MAX_PACKETS),
        latePackets = count(q?.latePackets, CallQualityReport.MAX_PACKETS),
        routeChanges = routeChanges.coerceIn(0, CallQualityReport.MAX_CHANGES),
        networkChanges = networkChanges.coerceIn(0, CallQualityReport.MAX_CHANGES),
    )

    private fun ms(seconds: Float?): Int = whole(seconds?.let { it * 1000f }, CallQualityReport.MAX_MS)

    /** Rounded and kept within 0..[max]; not measured (NaN, Linphone's -1) is 0. */
    private fun whole(v: Float?, max: Int): Int = if (v == null || !v.isFinite() || v <= 0f) 0 else v.roundToInt().coerceAtMost(max)

    private fun count(v: Long?, max: Int): Int = (v ?: 0L).coerceIn(0L, max.toLong()).toInt()
}

// ---- the phone's network ------------------------------------------------------------------

/** The phone's default network while a leg is connected; Android's in the app, a fake in tests. */
internal interface NetworkPort {
    /**
     * Reports the default network now and on every change until [stop]: an in-memory key
     * (never logged or sent), or null when there is none.
     */
    fun watch(onChange: (Long?) -> Unit)

    fun stop()
}

/** Reports nothing: every network count stays 0. */
internal object NoNetwork : NetworkPort {
    override fun watch(onChange: (Long?) -> Unit) = Unit
    override fun stop() = Unit
}

/**
 * Android's default network, from a callback registered for one leg ([watch] to [stop]) on the
 * main thread, where the engine runs. Only the network's handle is passed on, never its name,
 * address or kind. A failure to register only means the counts stay 0.
 */
internal class AndroidNetworkWatch(context: Context) : NetworkPort {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var callback: ConnectivityManager.NetworkCallback? = null

    override fun watch(onChange: (Long?) -> Unit) {
        stop()
        val cm = connectivity ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            private var current: Network? = null

            override fun onAvailable(network: Network) {
                current = network
                onChange(network.networkHandle)
            }

            override fun onLost(network: Network) {
                if (network != current) return
                current = null
                onChange(null)
            }
        }
        runCatching { cm.registerDefaultNetworkCallback(cb, main) }
            .onSuccess { callback = cb }
            .onFailure { Log.w(LinphoneSipEngine.TAG, "network watch not started: ${it.javaClass.simpleName}") }
    }

    override fun stop() {
        val cb = callback ?: return
        callback = null
        runCatching { connectivity?.unregisterNetworkCallback(cb) }
    }
}
