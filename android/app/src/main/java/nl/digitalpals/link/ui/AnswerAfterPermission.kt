package nl.digitalpals.link.ui

import android.os.Bundle
import nl.digitalpals.link.call.CallKeyExtras
import nl.digitalpals.link.domain.CallKey

/**
 * Answer pressed while the phone asks for the microphone: once the person replied, the answer is
 * for the ring Answer was pressed on (contract 4.2, Rings), also when the call screen was made
 * again meanwhile. Should the put-through or another call show by then, [answer] does nothing
 * for it (CallManager.answer).
 */
class AnswerAfterPermission(private val answer: (CallKey) -> Unit) {
    var waiting: CallKey? = null
        private set

    /** Answer was pressed on [key]'s ring; the microphone question is on its way. */
    fun asked(key: CallKey) {
        waiting = key
    }

    /** The person replied (either way: without the microphone the call is still taken). */
    fun replied() {
        val key = waiting ?: return
        waiting = null
        answer(key)
    }

    fun save(out: Bundle) {
        waiting?.let { out.putBundle(STATE, CallKeyExtras.bundle(it)) }
    }

    fun restore(saved: Bundle?) {
        waiting = CallKeyExtras.read(saved?.getBundle(STATE))
    }

    private companion object {
        const val STATE = "nl.digitalpals.link.answerAfterPermission"
    }
}
