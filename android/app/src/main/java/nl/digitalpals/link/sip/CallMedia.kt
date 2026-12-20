package nl.digitalpals.link.sip

import android.content.Context
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.util.Log
import java.util.Locale

/**
 * Link's audio settings for Linphone, kept apart from the SDK so the JVM tests
 * can check them. They aim at clean audio on a bursty Wi-Fi uplink: Opus with
 * in-band FEC first, packets marked for low latency, and a jitter buffer that
 * starts deep enough for the 50-230 ms gaps seen on home Wi-Fi.
 */
internal object LinkMedia {
    /** Opus (with in-band FEC), then G.722, then G.711 A-law; everything else off. */
    val CODECS: List<String> = listOf("opus", "g722", "pcma")

    /** Expedited Forwarding (46) for RTP audio. */
    const val AUDIO_DSCP = 0x2e

    /** Class Selector 3 (24) for SIP signalling. */
    const val SIP_DSCP = 0x18

    /** The adaptive jitter buffer starts at this depth (ms) and adapts from there. */
    const val AUDIO_JITTCOMP_MS = 100

    fun apply(target: MediaSettingsTarget) {
        target.setAudioDscp(AUDIO_DSCP)
        target.setSipDscp(SIP_DSCP)
        target.setAudioJittcompMs(AUDIO_JITTCOMP_MS)
        target.setAdaptiveJittcomp(true)
        // Linphone's software echo canceller off: in MODE_IN_COMMUNICATION the phone's own
        // (hardware) AEC already runs on the voice-communication input, and two cancellers
        // in series smear and clip speech, which is heard as crackle.
        target.setEchoCancellation(false)
    }

    /** The payload types to enable, in [CODECS] order; [mime] reads a type's MIME name. */
    fun <T> orderCodecs(all: List<T>, mime: (T) -> String?): List<T> =
        CODECS.mapNotNull { m -> all.firstOrNull { mime(it).equals(m, ignoreCase = true) } }

    /**
     * Opus's receive fmtp with `useinbandfec=1`, keeping every other parameter
     * (Linphone's default is already `useinbandfec=1`; this keeps it so).
     */
    fun withInbandFec(fmtp: String?): String {
        val parts = fmtp.orEmpty().split(';').map { it.trim() }.filter { it.isNotEmpty() }
        val isFec = { p: String -> p.substringBefore('=').trim().equals("useinbandfec", ignoreCase = true) }
        val fixed = if (parts.any(isFec)) parts.map { if (isFec(it)) "useinbandfec=1" else it } else parts + "useinbandfec=1"
        return fixed.joinToString("; ")
    }
}

/** The Core settings [LinkMedia.apply] sets; Linphone's Core in the app, a fake in tests. */
internal interface MediaSettingsTarget {
    fun setAudioDscp(dscp: Int)
    fun setSipDscp(dscp: Int)
    fun setAudioJittcompMs(ms: Int)
    fun setAdaptiveJittcomp(enabled: Boolean)
    fun setEchoCancellation(enabled: Boolean)
}

// ---- audio mode -------------------------------------------------------------------------

/** The phone's [AudioManager] mode; Android's in the app, a fake in tests. */
internal interface AudioModePort {
    var mode: Int
}

/** Leaves the mode alone (reads as already in communication). */
internal object NoAudioMode : AudioModePort {
    override var mode: Int
        get() = AudioManager.MODE_IN_COMMUNICATION
        set(@Suppress("UNUSED_PARAMETER") value) = Unit
}

internal class AndroidAudioMode(context: Context) : AudioModePort {
    private val audio = context.getSystemService(AudioManager::class.java)

    override var mode: Int
        get() = runCatching { audio?.mode }.getOrNull() ?: AudioManager.MODE_INVALID
        set(value) {
            runCatching { audio?.mode = value }
                .onFailure { Log.w(LinphoneSipEngine.TAG, "setMode failed: ${it.javaClass.simpleName}") }
        }
}

/**
 * Keeps the phone in [AudioManager.MODE_IN_COMMUNICATION] for a call, so the
 * platform's echo canceller and voice path run even when Core-Telecom could not
 * add the call (Linphone is told not to touch audio focus or the mode). It only
 * undoes what it did: the old mode comes back at the end only when this set it
 * and nobody changed it since.
 */
internal class CallAudioMode(private val port: AudioModePort) {
    private var previous: Int? = null

    /** True when this changed the mode. */
    fun ensureCommunication(): Boolean {
        val current = port.mode
        if (current == AudioManager.MODE_IN_COMMUNICATION) return false
        if (previous == null) previous = current
        port.mode = AudioManager.MODE_IN_COMMUNICATION
        return true
    }

    /** True when this put the old mode back. */
    fun restore(): Boolean {
        val before = previous ?: return false
        previous = null
        if (port.mode != AudioManager.MODE_IN_COMMUNICATION) return false
        // The ringing a ringtone mode belonged to is over: back to normal instead.
        port.mode = if (before == AudioManager.MODE_RINGTONE || before == AudioManager.MODE_INVALID) AudioManager.MODE_NORMAL else before
        return true
    }
}

// ---- Wi-Fi lock -------------------------------------------------------------------------

/** A Wi-Fi lock held for a call; Android's in the app, a fake in tests. Both calls are idempotent. */
internal interface WifiLockPort {
    val isHeld: Boolean
    fun acquire()
    fun release()
}

internal object NoWifiLock : WifiLockPort {
    override val isHeld = false
    override fun acquire() = Unit
    override fun release() = Unit
}

/**
 * A low-latency Wi-Fi lock (API 29+; Link's minSdk is 34): it stops the Wi-Fi
 * chip's power save, which otherwise batches the phone's RTP into bursts. Not
 * reference-counted, so one release always frees it.
 */
internal class AndroidWifiLock(context: Context) : WifiLockPort {
    private val lock: WifiManager.WifiLock? = runCatching {
        context.applicationContext.getSystemService(WifiManager::class.java)
            ?.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "Link:call")
            ?.apply { setReferenceCounted(false) }
    }.getOrNull()

    override val isHeld: Boolean get() = runCatching { lock?.isHeld == true }.getOrDefault(false)

    override fun acquire() {
        runCatching { lock?.takeIf { !it.isHeld }?.acquire() }
            .onFailure { Log.w(LinphoneSipEngine.TAG, "wifi lock acquire failed: ${it.javaClass.simpleName}") }
    }

    override fun release() {
        runCatching { lock?.takeIf { it.isHeld }?.release() }
            .onFailure { Log.w(LinphoneSipEngine.TAG, "wifi lock release failed: ${it.javaClass.simpleName}") }
    }
}

// ---- call quality -----------------------------------------------------------------------

/**
 * The audio stream's numbers at the end of a call, for the app log. Only
 * numbers and the codec: no phone number, SIP address or join extension.
 * Rates are percentages, jitter and round-trip delay seconds (as Linphone's
 * CallStats gives them), the jitter buffer milliseconds.
 *
 * Every number has this phone's direction: rx is what it receives (the other
 * person's voice), tx what it sends. Linphone names its RTCP-based numbers after
 * the report they come from, which reads the other way round:
 * `senderInterarrivalJitter` is the jitter in the reports this phone sends, so
 * its own measurement of what it receives (as on the iPhone), while
 * `receiverInterarrivalJitter` and `receiverLossRate` come from the server's
 * reports about what this phone sends. The engine's `callQualityOf` maps them.
 *
 * The peaks are the largest values of Linphone's periodic samples in this call.
 */
internal data class CallQuality(
    val codec: String?,
    val clockRateHz: Int?,
    val durationS: Int?,
    /** Received packets lost, percent of Linphone's last interval (`localLossRate`). */
    val rxLossRate: Float,
    /** Received packets too late to play, percent of the last interval (`localLateRate`). */
    val rxLateRate: Float,
    /** Received packets too late to play since the call started (`latePacketsCumulativeNumber`). */
    val latePackets: Long,
    /** Received packets lost since the call started (`rtpCumPacketLoss`). */
    val lostPackets: Long,
    /** Sent packets the server reported lost, percent of its last report (`receiverLossRate`). */
    val txLossRate: Float,
    /** This phone's interarrival jitter on what it receives (`senderInterarrivalJitter`). */
    val rxJitterS: Float,
    /** The server's interarrival jitter on what this phone sends (`receiverInterarrivalJitter`). */
    val txJitterS: Float,
    val jitterBufferMs: Float,
    val roundTripDelayS: Float,
    /**
     * Packets a separate RTP FEC stream repaired (`fecRepairedPacketsNumber`, Linphone's
     * flexible FEC). Opus's in-band FEC is not counted here or anywhere in Linphone's
     * stats, and Link negotiates no FEC stream, so this stays 0 on Link's calls.
     */
    val rtpFecRepaired: Long,
    val peakRxLossRate: Float = rxLossRate,
    val peakRxLateRate: Float = rxLateRate,
    val peakTxLossRate: Float = txLossRate,
    val peakRxJitterS: Float = rxJitterS,
    val peakTxJitterS: Float = txJitterS,
) {
    /** Keep short bursts visible even when the final stats sample is clean or unavailable. */
    fun withPeaksFrom(previous: CallQuality?): CallQuality {
        if (previous == null) return this
        fun peak(now: Float, prior: Float) = when {
            !now.isFinite() -> prior
            !prior.isFinite() -> now
            else -> maxOf(now, prior)
        }
        return copy(
            peakRxLossRate = peak(rxLossRate, previous.peakRxLossRate),
            peakRxLateRate = peak(rxLateRate, previous.peakRxLateRate),
            peakTxLossRate = peak(txLossRate, previous.peakTxLossRate),
            peakRxJitterS = peak(rxJitterS, previous.peakRxJitterS),
            peakTxJitterS = peak(txJitterS, previous.peakTxJitterS),
        )
    }

    fun logLine(callId: String): String = buildString {
        append("quality call=").append(callId)
        append(" codec=").append(codec?.lowercase(Locale.ROOT) ?: "none")
        clockRateHz?.let { append('/').append(it) }
        durationS?.let { append(" duration=").append(it).append('s') }
        append(" loss=").append(f(rxLossRate)).append('%')
        append(" late=").append(f(rxLateRate)).append('%')
        append(" late_packets=").append(latePackets)
        append(" lost_packets=").append(lostPackets)
        append(" loss_tx=").append(f(txLossRate)).append('%')
        append(" rtp_fec_repaired=").append(rtpFecRepaired)
        append(" jitter_rx=").append(f(rxJitterS * 1000)).append("ms")
        append(" jitter_tx=").append(f(txJitterS * 1000)).append("ms")
        append(" jbuf=").append(f(jitterBufferMs)).append("ms")
        append(" rtt=").append(f(roundTripDelayS * 1000)).append("ms")
        append(" peak_loss=").append(f(peakRxLossRate)).append('%')
        append(" peak_late=").append(f(peakRxLateRate)).append('%')
        append(" peak_loss_tx=").append(f(peakTxLossRate)).append('%')
        append(" peak_jitter_rx=").append(f(peakRxJitterS * 1000)).append("ms")
        append(" peak_jitter_tx=").append(f(peakTxJitterS * 1000)).append("ms")
    }

    private fun f(v: Float): String = if (v.isNaN() || v.isInfinite()) "na" else String.format(Locale.ROOT, "%.1f", v)
}
