package nl.digitalpals.link.ui

import android.media.AudioManager
import android.view.KeyEvent
import nl.digitalpals.link.domain.VoiceBoost

/** Handle only keys delivered to the foreground call screen during an active conversation. */
internal fun AudioManager.handleCallVolume(
    event: KeyEvent,
    boost: VoiceBoost,
    setBoost: (VoiceBoost) -> Unit,
): Boolean {
    val up = when (event.keyCode) {
        KeyEvent.KEYCODE_VOLUME_UP -> true
        KeyEvent.KEYCODE_VOLUME_DOWN -> false
        else -> return false
    }
    if (event.action == KeyEvent.ACTION_UP) return true
    if (event.action != KeyEvent.ACTION_DOWN) return false

    val stream = AudioManager.STREAM_VOICE_CALL
    when {
        !up && boost != VoiceBoost.OFF -> {
            setBoost(if (boost == VoiceBoost.HIGH) VoiceBoost.LOW else VoiceBoost.OFF)
        }
        up && getStreamVolume(stream) >= getStreamMaxVolume(stream) -> {
            // Holding Up to reach Android's maximum must never turn amplification on.
            if (event.repeatCount == 0 && boost != VoiceBoost.HIGH) {
                setBoost(if (boost == VoiceBoost.OFF) VoiceBoost.LOW else VoiceBoost.HIGH)
            }
        }
        else -> adjustStreamVolume(
            stream,
            if (up) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,
            AudioManager.FLAG_SHOW_UI,
        )
    }
    return true
}
