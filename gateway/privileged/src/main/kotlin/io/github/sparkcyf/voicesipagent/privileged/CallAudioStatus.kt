// Modified by DigitalPals for Link Gateway, 2026-12-14. See gateway/licenses/THIRD_PARTY_NOTICES.md.
package io.github.sparkcyf.voicesipagent.privileged

import android.os.Bundle
import io.github.sparkcyf.voicesipagent.voice.GapSnapshot
import io.github.sparkcyf.voicesipagent.voice.PortDiagnostics

/** Numeric-only frame timing snapshot for one call audio tap (never audio or identities). */
data class TapTiming(
    val down: GapSnapshot = GapSnapshot(),
    val up: GapSnapshot = GapSnapshot(),
    val write: GapSnapshot = GapSnapshot(),
    val downFrames: Long = 0,
    val upFrames: Long = 0,
) {
    fun toPortDiagnostics() = PortDiagnostics(tapDown = down, tapUp = up, tapWrite = write)
}

/** Android-reported state; neither mute flags nor an open tap prove physical audio routing. */
data class CallAudioStatus(
    val active: Boolean = false,
    val backend: String = "",
    val muteRequested: Boolean = false,
    val outputMute: String = NOT_REQUESTED,
    val muteDetail: String = "",
    val ownsOutputChange: Boolean = false,
    val restorationPending: Boolean = false,
    val restoreDetail: String = "",
    val voiceCallStreamMuted: Boolean? = null,
    /** Direct capture failed right after voice-call stream mute; the app may remember this per device. */
    val directMuteIncompatible: Boolean = false,
    /** In-call recoveries (record re-creates, backend fallbacks); empty when none happened. */
    val recoveryDetail: String = "",
    /** Frame gap (> 40 ms) and jitter counters for the current or last tap, when present. */
    val timing: TapTiming? = null,
    /** App-local query availability, deliberately excluded from the Binder payload. */
    val available: Boolean = true,
) {
    val backendLabel: String get() = when (backend) {
        "direct" -> "Direct telephony"
        "redirection-helper", "redirection-manual" -> "Cellular call redirection"
        else -> "Unavailable"
    }

    fun toPortDiagnostics(): PortDiagnostics? = timing?.toPortDiagnostics()

    fun toBundle() = Bundle().apply {
        putBoolean("active", active)
        putString("backend", backend)
        putBoolean("mute_requested", muteRequested)
        putString("output_mute", outputMute)
        putString("mute_detail", muteDetail)
        putBoolean("owns_output_change", ownsOutputChange)
        putBoolean("restoration_pending", restorationPending)
        putString("restore_detail", restoreDetail)
        voiceCallStreamMuted?.let { putBoolean("voice_call_stream_muted", it) }
        putBoolean("direct_mute_incompatible", directMuteIncompatible)
        putString("recovery_detail", recoveryDetail)
        timing?.let { t ->
            putBoolean("has_timing", true)
            putLong("down_frames", t.downFrames)
            putLong("up_frames", t.upFrames)
            putGap("down", t.down)
            putGap("up", t.up)
            putGap("write", t.write)
        }
    }

    private fun Bundle.putGap(prefix: String, g: GapSnapshot) {
        putLong("${prefix}_samples", g.samples)
        putLong("${prefix}_max_ms", g.maxMs)
        putLong("${prefix}_over_40", g.over40)
        putLong("${prefix}_over_100", g.over100)
        putLong("${prefix}_jitter_ms", g.jitterMs)
        putLong("${prefix}_max_jitter_ms", g.maxJitterMs)
    }

    companion object {
        const val NOT_REQUESTED = "not_requested"
        const val APPLIED = "applied"
        const val PRESERVED = "preserved"
        const val NOT_APPLIED = "not_applied"
        /** Refused for this call: the method broke call audio capture on this device. */
        const val UNSUPPORTED = "unsupported"
        const val UNKNOWN = "unknown"

        private fun Bundle.getGap(prefix: String) = GapSnapshot(
            samples = getLong("${prefix}_samples"),
            maxMs = getLong("${prefix}_max_ms"),
            over40 = getLong("${prefix}_over_40"),
            over100 = getLong("${prefix}_over_100"),
            jitterMs = getLong("${prefix}_jitter_ms"),
            maxJitterMs = getLong("${prefix}_max_jitter_ms"),
        )

        fun fromBundle(bundle: Bundle) = CallAudioStatus(
            active = bundle.getBoolean("active"),
            backend = bundle.getString("backend").orEmpty(),
            muteRequested = bundle.getBoolean("mute_requested"),
            outputMute = bundle.getString("output_mute") ?: NOT_REQUESTED,
            muteDetail = bundle.getString("mute_detail").orEmpty(),
            ownsOutputChange = bundle.getBoolean("owns_output_change"),
            restorationPending = bundle.getBoolean("restoration_pending"),
            restoreDetail = bundle.getString("restore_detail").orEmpty(),
            voiceCallStreamMuted = if (bundle.containsKey("voice_call_stream_muted"))
                bundle.getBoolean("voice_call_stream_muted") else null,
            directMuteIncompatible = bundle.getBoolean("direct_mute_incompatible"),
            recoveryDetail = bundle.getString("recovery_detail").orEmpty(),
            timing = if (bundle.getBoolean("has_timing")) TapTiming(
                down = bundle.getGap("down"),
                up = bundle.getGap("up"),
                write = bundle.getGap("write"),
                downFrames = bundle.getLong("down_frames"),
                upFrames = bundle.getLong("up_frames"),
            ) else null,
        )
    }
}
