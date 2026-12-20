package nl.digitalpals.link.ui

import android.app.Application
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import java.time.ZoneId
import nl.digitalpals.link.api.AiSettingsPatch
import nl.digitalpals.link.api.QuietHours
import nl.digitalpals.link.api.ReceptionistPatch
import nl.digitalpals.link.domain.QuietHoursRules
import nl.digitalpals.link.store.SettingsState
import nl.digitalpals.link.ui.theme.LinkTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The unified-settings Quiet hours page: its card, the mode segments and the exceptions. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "w412dp-h915dp-xhdpi")
class QuietHoursPageTest {
    @get:Rule
    val compose = createComposeRule()

    private fun show(content: @Composable () -> Unit) {
        compose.setContent { LinkTheme(darkTheme = false, dynamicColor = false) { content() } }
    }

    @Test
    fun wordsForTheCardAndTheExceptions() {
        assertEquals("Amsterdam time", QuietHoursWords.zoneNote(ZoneId.of("Europe/Amsterdam")))
        assertEquals("Buenos Aires time", QuietHoursWords.zoneNote(ZoneId.of("America/Argentina/Buenos_Aires")))
        assertEquals("Every day", QuietHoursWords.label(QuietHours(QuietHours.SCHEDULED, "22:30", "07:00")))
        assertEquals(QuietHoursRules.TITLE, QuietHoursWords.label(QuietHours(QuietHours.ON, "22:30", "07:00")))
        assertEquals("All calls go straight to voicemail. Texts still arrive.", QuietHoursWords.during(favourites = false, assistant = false))
        assertEquals(
            "Other calls go straight to the assistant. Its messages wait in Recents without a notification. Texts still arrive.",
            QuietHoursWords.during(favourites = true, assistant = true),
        )
    }

    @Test
    fun modesAreFingerSizedRadioButtonsAndOffIsSpokenOnce() {
        show { QuietHoursScreen(UiFixtures.quietHours(UiFixtures.SETTINGS_DEFAULT), onBack = {}, onMode = {}, onPickTime = {}) }
        compose.onNodeWithText("Off").assertIsSelected().assertHeightIsAtLeast(48.dp)
        compose.onNodeWithContentDescription(QuietHoursWords.OFF_SPOKEN).assertExists()
        // Off: no exceptions, the usual footnote.
        compose.onNodeWithText(QuietHoursWords.DURING).assertDoesNotExist()
        compose.onNodeWithText(QuietHoursRules.FOOTNOTE).assertExists()
    }

    @Test
    fun exceptionsShowWithTheirCallbacksAndSendTheirOwnChange() {
        val favourites = mutableListOf<Boolean>()
        val assistant = mutableListOf<Boolean>()
        show {
            QuietHoursScreen(
                UiFixtures.quietHours(UiFixtures.SETTINGS_SCHEDULED),
                onBack = {},
                onMode = {},
                onPickTime = {},
                onFavouritesRing = { favourites += it },
                onAssistantAnswers = { assistant += it },
            )
        }
        compose.onNodeWithText("Amsterdam time").assertExists()
        compose.onNodeWithText(QuietHoursWords.LET_FAVOURITES).performScrollTo().assertIsOff().performClick()
        compose.onNodeWithText(QuietHoursWords.LET_ASSISTANT).performScrollTo().assertIsOff().performClick()
        compose.onNodeWithText(QuietHoursWords.during(favourites = false, assistant = false)).assertExists()
        assertEquals(listOf(true), favourites)
        assertEquals(listOf(true), assistant)
    }

    @Test
    fun exceptionsShowTheChangeOnItsWayAndItsError() {
        val base = UiFixtures.SETTINGS_SCHEDULED
        var state by mutableStateOf(
            SettingsState(settings = base, sendingAi = AiSettingsPatch(favouritesBreakQuiet = true)),
        )
        show {
            QuietHoursScreen(state, onBack = {}, onMode = {}, onPickTime = {}, onFavouritesRing = {}, onAssistantAnswers = {})
        }
        compose.onNodeWithText(QuietHoursWords.LET_FAVOURITES).performScrollTo().assertIsOn().assertIsNotEnabled()
        compose.onNodeWithText(QuietHoursWords.during(favourites = true, assistant = false)).assertExists()

        state = SettingsState(settings = base, receptionistError = "Link didn't take the change. Try again.")
        compose.waitForIdle()
        compose.onNodeWithText("Link didn't take the change. Try again.").performScrollTo().assertExists()

        // The assistant's switch hides while the assistant is off.
        state = SettingsState(settings = base.copy(receptionist = base.receptionist!!.copy(enabled = false)))
        compose.waitForIdle()
        compose.onNodeWithText(QuietHoursWords.LET_ASSISTANT).assertDoesNotExist()
        compose.onNodeWithText(QuietHoursWords.LET_FAVOURITES).assertExists()

        state = SettingsState(settings = base, sendingReceptionist = ReceptionistPatch(duringQuietHours = true))
        compose.waitForIdle()
        compose.onNodeWithText(QuietHoursWords.LET_ASSISTANT).performScrollTo().assertIsOn().assertIsNotEnabled()
    }
}
