package nl.digitalpals.link.domain

/** What the in-call audio button does with the outputs there are now. */
sealed interface AudioButton {
    /** Only the earpiece and the speaker: one tap switches between them. */
    data class Speaker(val on: Boolean, val target: AudioRoute) : AudioButton

    /** A Bluetooth or wired headset as well: the button opens the output picker. */
    data object Picker : AudioButton

    /** No outputs known yet. */
    data object None : AudioButton
}

/** Pure rules for the call's audio output: the speaker button, and matching routes between Linphone and Telecom. */
object RouteRules {
    fun isHeadset(type: RouteType?): Boolean = type == RouteType.BLUETOOTH || type == RouteType.WIRED

    fun hasHeadset(routes: List<AudioRoute>): Boolean = routes.any { isHeadset(it.type) }

    fun button(routes: List<AudioRoute>, current: AudioRoute?): AudioButton {
        if (routes.isEmpty()) return AudioButton.None
        if (hasHeadset(routes) || isHeadset(current?.type)) return AudioButton.Picker
        val speaker = routes.firstOrNull { it.type == RouteType.SPEAKER }
        val earpiece = routes.firstOrNull { it.type == RouteType.EARPIECE }
        if (speaker == null || earpiece == null) return AudioButton.Picker
        val on = current?.type == RouteType.SPEAKER
        return AudioButton.Speaker(on, if (on) earpiece else speaker)
    }

    /**
     * The route of [type] among [routes]; for Bluetooth the one named [name] when
     * there are several (Telecom and Linphone name a device the same way).
     */
    fun find(routes: List<AudioRoute>, type: RouteType, name: String? = null): AudioRoute? {
        val ofType = routes.filter { it.type == type }
        return ofType.firstOrNull { name != null && it.name.equals(name, ignoreCase = true) } ?: ofType.firstOrNull()
    }
}

/**
 * Speaker when unfolded and Speaker when half-folded (Android only): during a call, opening the
 * Fold flat moves the audio to the speaker, so does standing it half-folded on a table (the
 * tabletop), and closing it moves the audio back to the earpiece; a call that connects open or
 * half-folded starts on the speaker. Each posture follows its own setting; closing follows
 * either, so the speaker one of them turned on goes off again. With Speaker when half-folded
 * off, the tabletop also takes back a speaker that opening flat turned on ([speakerByFold]).
 * Never once the person picked an output themselves during this call, never away from a
 * Bluetooth or wired headset, and not at all with both settings off. Pure: the call manager
 * feeds it the facts and applies what it returns.
 */
object AutoSpeakerPolicy {
    /**
     * The output to switch to, or null to leave the audio where it is. [speakerByFold]: the
     * speaker is on because a posture turned it on (not the person, not the system).
     */
    fun desired(
        posture: Posture,
        speakerWhenUnfolded: Boolean,
        speakerWhenHalfFolded: Boolean,
        headsetPresent: Boolean,
        userChose: Boolean,
        current: RouteType?,
        speakerByFold: Boolean = false,
    ): RouteType? {
        if (userChose || headsetPresent || RouteRules.isHeadset(current)) return null
        val speaker = current == RouteType.SPEAKER
        return when (posture) {
            Posture.FLAT -> RouteType.SPEAKER.takeIf { speakerWhenUnfolded && !speaker }
            Posture.TABLETOP -> when {
                speakerWhenHalfFolded -> RouteType.SPEAKER.takeIf { !speaker }
                else -> RouteType.EARPIECE.takeIf { speaker && speakerByFold }
            }
            Posture.FOLDED -> RouteType.EARPIECE.takeIf { (speakerWhenUnfolded || speakerWhenHalfFolded) && speaker }
        }
    }
}
