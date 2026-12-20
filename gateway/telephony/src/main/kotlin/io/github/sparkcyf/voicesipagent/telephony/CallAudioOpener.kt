// Modified by DigitalPals for Link Gateway, 2026-12-12. See gateway/licenses/THIRD_PARTY_NOTICES.md.
package io.github.sparkcyf.voicesipagent.telephony

import io.github.sparkcyf.voicesipagent.voice.MediaPort

/** An open cellular audio tap. */
interface CallAudioHandle {
    val port: MediaPort
    /** Called on main: release local media promptly and defer remote cleanup without waiting for IPC. */
    fun close()
}

/**
 * Supplies cellular call audio once a call is ACTIVE. Implemented by the privileged (Shizuku)
 * layer; kept as an interface so telephony has no dependency on how audio is obtained.
 */
fun interface CallAudioOpener {
    /** Throws if audio is unavailable; [onLost] fires if the tap dies mid-call. */
    fun open(onLost: (String) -> Unit): CallAudioHandle
}

/** Only this transient condition may delay an open after Telecom reports ACTIVE. */
class AudioModePending : Exception()
