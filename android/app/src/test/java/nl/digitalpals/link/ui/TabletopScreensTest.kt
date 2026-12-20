package nl.digitalpals.link.ui

import android.app.Application
import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import nl.digitalpals.link.domain.CallRules
import nl.digitalpals.link.domain.CallUi
import nl.digitalpals.link.ui.theme.LinkTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The call screens half-folded on a table (the Fold's inner screen turned sideways, the hinge
 * across the middle): what you read above the hinge, what you press below it, nothing across it.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "w1104dp-h884dp-land-xhdpi")
class TabletopScreensTest {
    @get:Rule
    val compose = createComposeRule()

    private val hinge = Hinge(442.dp, 442.dp)

    private fun show(content: @Composable () -> Unit) {
        compose.setContent { LinkTheme(darkTheme = false, dynamicColor = false) { content() } }
    }

    private fun SemanticsNodeInteraction.above(): SemanticsNodeInteraction = apply {
        val b = getUnclippedBoundsInRoot()
        assertTrue("ends at ${b.bottom}, the hinge starts at ${hinge.top}", b.bottom <= hinge.top)
    }

    private fun SemanticsNodeInteraction.below(): SemanticsNodeInteraction = apply {
        val b = getUnclippedBoundsInRoot()
        assertTrue("starts at ${b.top}, the hinge ends at ${hinge.bottom}", b.top >= hinge.bottom)
    }

    private val connected = UiFixtures.CONNECTED.copy(
        muted = false,
        routes = listOf(UiFixtures.EARPIECE, UiFixtures.SPEAKER),
        route = UiFixtures.SPEAKER,
        speakerByFold = true,
        transcribe = true,
        transcribeLocked = true,
    )

    @Composable
    private fun InCall(
        call: CallUi,
        keypad: Boolean = false,
        onTranscribe: (Boolean) -> Unit = {},
        onDtmf: (Char) -> Unit = {},
        onHangup: () -> Unit = {},
    ) {
        InCallScreen(
            call, UiFixtures.T0 + 761_000, keypad, false, {}, {}, onDtmf, {}, {}, {}, onHangup,
            onTranscribe = onTranscribe,
            tabletop = hinge,
        )
    }

    @Test
    fun inCallWhoAboveTheHingeTheControlsBelow() {
        var hungUp = 0
        show { InCall(connected, onHangup = { hungUp++ }) }
        compose.onNodeWithText("06 1234 5678").above()
        compose.onNodeWithText("12:41").above()
        compose.onNodeWithText("HD voice · G.722").above()
        compose.onNodeWithText("Speaker on · half-folded").above()
        // Design B: no Transcribing chip above; the Transcribe control below reads it.
        compose.onNodeWithText(TRANSCRIBING).below()
        compose.onNodeWithContentDescription("Mute").below().assertIsOff()
        compose.onNodeWithContentDescription("Keypad").below().assertIsEnabled()
        compose.onNodeWithContentDescription("Speaker").below().assertIsOn()
        compose.onNodeWithText("End").assertExists()
        compose.onNodeWithContentDescription("Hang up").below().performClick()
        assertEquals(1, hungUp)
    }

    @Test
    fun transcribeIsAControlHalfFoldedLockedOnceRecorded() {
        show { InCall(connected) }
        compose.onNode(isToggleable() and hasContentDescription("Transcribe")).below().assertIsOn().assertIsNotEnabled()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "On until the call ends"))
    }

    @Test
    fun transcribeCanBeTurnedOnHalfFolded() {
        val changes = mutableListOf<Boolean>()
        show { InCall(connected.copy(transcribe = false, transcribeLocked = false), onTranscribe = { changes += it }) }
        compose.onNodeWithText("Transcribing").assertDoesNotExist()
        compose.onNode(isToggleable() and hasText("Transcribe")).assertIsOff().performClick()
        assertEquals(listOf(true), changes)
    }

    @Test
    fun theSpeakerChipOnlyWhenTheFoldTurnedItOn() {
        show { InCall(connected.copy(speakerByFold = false)) }
        compose.onNodeWithText("Speaker on · half-folded").assertDoesNotExist()
    }

    @Test
    fun theSpeakerChipGoesWithTheSpeaker() {
        show { InCall(connected.copy(route = UiFixtures.EARPIECE)) }
        compose.onNodeWithText("Speaker on · half-folded").assertDoesNotExist()
    }

    @Test
    fun aTranscribeChangeLinkRefusedSaysSoAboveTheHinge() {
        show { InCall(connected.copy(transcribe = false, transcribeLocked = false, transcribeFailed = true)) }
        compose.onNodeWithText("Couldn't turn it on: Link doesn't record this call").above()
    }

    @Test
    fun theTonePadHalfFolded() {
        val tones = mutableListOf<Char>()
        show { InCall(connected.copy(dtmf = "12#"), keypad = true, onDtmf = { tones += it }) }
        compose.onNodeWithContentDescription("Tones sent: 1 2 #").above()
        compose.onNodeWithContentDescription("5").below().performClick()
        compose.onNodeWithText("Hide").below()
        compose.onNodeWithContentDescription("Hang up").below()
        assertEquals(listOf('5'), tones)
    }

    @Test
    fun incomingCallerAboveTheHingeTheButtonsBelow() {
        var answered = 0
        var sent = 0
        show {
            IncomingCallScreen(
                UiFixtures.ringing(number = "+31612345678", contacts = UiFixtures.CONTACTS).copy(assistantOffered = true, transcribe = false),
                onAnswer = { answered++ },
                onDecline = {},
                onSendToAssistant = { sent++ },
                tabletop = hinge,
            )
        }
        compose.onNodeWithText("Anna de Vries").above()
        compose.onNodeWithText("06 1234 5678 · Mobile").above()
        compose.onNode(isToggleable() and hasText("Transcribe")).below()
        compose.onNodeWithText("Decline").below()
        compose.onNodeWithContentDescription("Send to the assistant").below().performClick()
        compose.onNodeWithText("Answer").below().performClick()
        assertEquals(1, answered)
        assertEquals(1, sent)
    }

    @Test
    fun anEndedRingHalfFolded() {
        show { IncomingCallScreen(UiFixtures.incomingEnded(CallRules.ANSWERED_ELSEWHERE), {}, {}, endedAt = "21:04", tabletop = hinge) }
        compose.onNodeWithText("Answered on another phone").above()
        compose.onNodeWithText("This closes by itself.").below()
    }

    @Test
    fun theLiveViewHalfFolded() {
        var picked = 0
        show { AssistantCallScreen(UiFixtures.live(name = "Jan de Vries"), onPickUp = { picked++ }, onBack = {}, tabletop = hinge) }
        compose.onNodeWithText("Jan de Vries").above()
        compose.onNodeWithContentDescription("Back").above()
        compose.onNodeWithText("Pick up").below().performClick()
        assertEquals(1, picked)
    }

    @Test
    fun speakerWhenHalfFoldedRowIsASwitch() {
        val changes = mutableListOf<Boolean>()
        show { SpeakerWhenHalfFoldedRow(checked = true, onCheckedChange = { changes += it }) }
        compose.onNode(isToggleable() and hasText("Speaker when half-folded")).assertIsOn().performClick()
        assertEquals(listOf(false), changes)
    }
}
