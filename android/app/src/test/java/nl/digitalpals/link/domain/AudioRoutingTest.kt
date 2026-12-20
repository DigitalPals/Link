package nl.digitalpals.link.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AudioRoutingTest {
    private val earpiece = AudioRoute("e", RouteType.EARPIECE, "Earpiece")
    private val speaker = AudioRoute("s", RouteType.SPEAKER, "Speaker")
    private val buds = AudioRoute("b", RouteType.BLUETOOTH, "Galaxy Buds")
    private val car = AudioRoute("c", RouteType.BLUETOOTH, "Car")
    private val wired = AudioRoute("w", RouteType.WIRED, "Wired headset")

    // ---- the audio button -----------------------------------------------------------------------

    @Test
    fun earpieceAndSpeakerOnlyToggle() {
        assertEquals(AudioButton.Speaker(on = false, target = speaker), RouteRules.button(listOf(earpiece, speaker), earpiece))
        assertEquals(AudioButton.Speaker(on = true, target = earpiece), RouteRules.button(listOf(earpiece, speaker), speaker))
        // Route not known yet: the earpiece is the default.
        assertEquals(AudioButton.Speaker(on = false, target = speaker), RouteRules.button(listOf(earpiece, speaker), null))
    }

    @Test
    fun aHeadsetOpensThePicker() {
        assertEquals(AudioButton.Picker, RouteRules.button(listOf(earpiece, speaker, buds), earpiece))
        assertEquals(AudioButton.Picker, RouteRules.button(listOf(earpiece, speaker, wired), speaker))
        assertEquals(AudioButton.Picker, RouteRules.button(listOf(earpiece, speaker), buds))
        // Without a speaker there is nothing to toggle.
        assertEquals(AudioButton.Picker, RouteRules.button(listOf(earpiece), earpiece))
    }

    @Test
    fun noOutputsNoButton() {
        assertEquals(AudioButton.None, RouteRules.button(emptyList(), null))
    }

    @Test
    fun findMatchesTypeAndBluetoothName() {
        val routes = listOf(earpiece, speaker, buds, car)
        assertEquals(speaker, RouteRules.find(routes, RouteType.SPEAKER))
        assertEquals(car, RouteRules.find(routes, RouteType.BLUETOOTH, "car"))
        assertEquals(buds, RouteRules.find(routes, RouteType.BLUETOOTH, "Unknown device"))
        assertNull(RouteRules.find(routes, RouteType.WIRED))
    }

    // ---- speaker when unfolded and when half-folded ---------------------------------------------

    private fun desired(
        posture: Posture,
        current: RouteType?,
        headset: Boolean = false,
        userChose: Boolean = false,
        unfolded: Boolean = true,
        halfFolded: Boolean = true,
    ) = AutoSpeakerPolicy.desired(posture, unfolded, halfFolded, headset, userChose, current)

    @Test
    fun unfoldingMovesToTheSpeakerAndFoldingBack() {
        assertEquals(RouteType.SPEAKER, desired(Posture.FLAT, current = RouteType.EARPIECE))
        assertEquals(RouteType.SPEAKER, desired(Posture.FLAT, current = null))
        assertNull(desired(Posture.FLAT, current = RouteType.SPEAKER))
        assertEquals(RouteType.EARPIECE, desired(Posture.FOLDED, current = RouteType.SPEAKER))
        assertNull(desired(Posture.FOLDED, current = RouteType.EARPIECE))
        // Folded with the route not known: the earpiece is already the default.
        assertNull(desired(Posture.FOLDED, current = null))
    }

    @Test
    fun halfFoldingMovesToTheSpeaker() {
        assertEquals(RouteType.SPEAKER, desired(Posture.TABLETOP, current = RouteType.EARPIECE))
        assertEquals(RouteType.SPEAKER, desired(Posture.TABLETOP, current = null))
        assertNull(desired(Posture.TABLETOP, current = RouteType.SPEAKER))
    }

    /** Every posture against both settings, on the earpiece and on the speaker. */
    @Test
    fun eachPostureFollowsItsOwnSetting() {
        for (unfolded in listOf(false, true)) {
            for (halfFolded in listOf(false, true)) {
                val label = "unfolded=$unfolded halfFolded=$halfFolded"
                fun d(p: Posture, current: RouteType) = desired(p, current, unfolded = unfolded, halfFolded = halfFolded)
                assertEquals(label, if (unfolded) RouteType.SPEAKER else null, d(Posture.FLAT, RouteType.EARPIECE))
                assertEquals(label, if (halfFolded) RouteType.SPEAKER else null, d(Posture.TABLETOP, RouteType.EARPIECE))
                // Opened or half-folded with the speaker on: it stays, whatever the settings.
                assertNull(label, d(Posture.FLAT, RouteType.SPEAKER))
                assertNull(label, d(Posture.TABLETOP, RouteType.SPEAKER))
                // Closed: back to the earpiece while either setting is on (the speaker may be theirs).
                assertEquals(label, if (unfolded || halfFolded) RouteType.EARPIECE else null, d(Posture.FOLDED, RouteType.SPEAKER))
                assertNull(label, d(Posture.FOLDED, RouteType.EARPIECE))
            }
        }
    }

    /** Half-folded off: the tabletop takes back the speaker a posture turned on, never one the person or the system did. */
    @Test
    fun halfFoldedOffTakesBackTheFoldsSpeaker() {
        fun d(current: RouteType, byFold: Boolean, unfolded: Boolean = true, userChose: Boolean = false, headset: Boolean = false) =
            AutoSpeakerPolicy.desired(Posture.TABLETOP, unfolded, false, headset, userChose, current, speakerByFold = byFold)
        assertEquals(RouteType.EARPIECE, d(RouteType.SPEAKER, byFold = true))
        assertEquals(RouteType.EARPIECE, d(RouteType.SPEAKER, byFold = true, unfolded = false))
        assertNull(d(RouteType.SPEAKER, byFold = false))
        assertNull(d(RouteType.EARPIECE, byFold = true))
        assertNull(d(RouteType.SPEAKER, byFold = true, userChose = true))
        assertNull(d(RouteType.SPEAKER, byFold = true, headset = true))
        assertNull(d(RouteType.BLUETOOTH, byFold = true))
        // Half-folded on: the speaker stays, whoever turned it on.
        assertNull(AutoSpeakerPolicy.desired(Posture.TABLETOP, true, true, false, false, RouteType.SPEAKER, speakerByFold = true))
        // Flat never takes a speaker back (the display can't tell flat from half-folded).
        for (unfolded in listOf(false, true)) {
            assertNull(AutoSpeakerPolicy.desired(Posture.FLAT, unfolded, true, false, false, RouteType.SPEAKER, speakerByFold = true))
        }
    }

    @Test
    fun theUsersOwnChoiceStaysForTheCall() {
        for (posture in Posture.entries) {
            assertNull(desired(posture, current = RouteType.EARPIECE, userChose = true))
            assertNull(desired(posture, current = RouteType.SPEAKER, userChose = true))
        }
    }

    @Test
    fun aHeadsetAlwaysWins() {
        for (posture in Posture.entries) {
            assertNull(desired(posture, current = RouteType.BLUETOOTH))
            assertNull(desired(posture, current = RouteType.WIRED))
            assertNull(desired(posture, current = RouteType.EARPIECE, headset = true))
            assertNull(desired(posture, current = RouteType.SPEAKER, headset = true))
        }
    }

    @Test
    fun offInSettings() {
        for (posture in Posture.entries) {
            assertNull(desired(posture, current = RouteType.EARPIECE, unfolded = false, halfFolded = false))
            assertNull(desired(posture, current = RouteType.SPEAKER, unfolded = false, halfFolded = false))
        }
    }
}
