package nl.digitalpals.link.call

import android.content.Intent
import android.os.Bundle
import nl.digitalpals.link.domain.CallKey

/**
 * A ring's [CallKey] in an Intent or a saved Bundle: the ringing notification's Answer, Decline
 * and Assistant carry the key of the ring they were posted for, and the call screen keeps the key
 * of an Answer waiting for the microphone question. Never the caller's number.
 */
object CallKeyExtras {
    private const val CALL_ID = "nl.digitalpals.link.extra.CALL_KEY_ID"
    private const val RING = "nl.digitalpals.link.extra.CALL_KEY_RING"
    private const val TURN = "nl.digitalpals.link.extra.CALL_KEY_TURN"

    /** All three always, the ring 0 for none: a PendingIntent updated in place never keeps an older ring. */
    fun bundle(key: CallKey): Bundle = Bundle().apply {
        putString(CALL_ID, key.callId)
        putInt(RING, key.ring ?: 0)
        putLong(TURN, key.turn)
    }

    /**
     * [key] in [intent], whose identifier becomes the ring's too: each ring's PendingIntent is then
     * its own (the identifier counts, the extras don't), so posting a later ring's notification
     * never rewrites the extras of an earlier ring's Answer or Decline still held somewhere.
     */
    fun put(intent: Intent, key: CallKey): Intent =
        intent.putExtras(bundle(key)).setIdentifier("ring:${key.callId}:${key.ring ?: 0}:${key.turn}")

    /** The key in [bundle], or null when it carries none. */
    fun read(bundle: Bundle?): CallKey? {
        val callId = bundle?.getString(CALL_ID) ?: return null
        if (!bundle.containsKey(TURN)) return null
        val ring = bundle.getInt(RING, 0).takeIf { it >= 1 }
        return CallKey(callId, ring, bundle.getLong(TURN))
    }

    fun read(intent: Intent?): CallKey? = read(intent?.extras)
}
