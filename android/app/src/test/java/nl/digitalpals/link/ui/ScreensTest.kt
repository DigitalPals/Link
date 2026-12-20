package nl.digitalpals.link.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.AppEnrollmentCodeRequest
import nl.digitalpals.link.api.BatteryCarePatch
import nl.digitalpals.link.api.DevicesResponse
import nl.digitalpals.link.api.EnrollmentCodeResponse
import nl.digitalpals.link.api.PhoneView
import nl.digitalpals.link.api.UpdateDeviceRequest
import nl.digitalpals.link.domain.BatteryCareRules
import nl.digitalpals.link.domain.PhonesRules
import nl.digitalpals.link.store.PhoneAsk
import nl.digitalpals.link.store.PhonesBackend
import nl.digitalpals.link.store.PhonesController
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.performTextInput
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.remember
import nl.digitalpals.link.store.StatusState
import nl.digitalpals.link.domain.LinkTiles
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.onLast
import androidx.compose.material3.Text
import android.app.Activity
import android.app.Application
import android.view.WindowManager
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import nl.digitalpals.link.api.Dated
import nl.digitalpals.link.api.GatewayInvitation
import nl.digitalpals.link.api.GatewayManagementRequest
import nl.digitalpals.link.api.GatewayStatus
import nl.digitalpals.link.api.GatewaySwitches
import nl.digitalpals.link.api.GatewaySwitchesRequest
import nl.digitalpals.link.api.LinkJson
import nl.digitalpals.link.api.EndReason
import nl.digitalpals.link.api.QuietHours
import nl.digitalpals.link.api.QuietHoursPatch
import nl.digitalpals.link.domain.AddressText
import nl.digitalpals.link.domain.AvatarSpec
import nl.digitalpals.link.domain.CallRules
import nl.digitalpals.link.domain.LineStatus
import nl.digitalpals.link.domain.LiveStage
import nl.digitalpals.link.domain.ServerAddress
import nl.digitalpals.link.qr.InvitationQr
import nl.digitalpals.link.store.AddressChangeState
import nl.digitalpals.link.store.GatewayBackend
import nl.digitalpals.link.store.GatewayController
import nl.digitalpals.link.store.GatewayState
import nl.digitalpals.link.store.SettingsState
import nl.digitalpals.link.ui.theme.LinkTheme
import androidx.compose.ui.semantics.LiveRegionMode
import nl.digitalpals.link.api.Direction
import nl.digitalpals.link.domain.CallPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Rule
import nl.digitalpals.link.api.ReceptionistPatch
import nl.digitalpals.link.api.TranscriptsPatch
import nl.digitalpals.link.api.TranscriptState
import nl.digitalpals.link.domain.CallbackRules
import nl.digitalpals.link.domain.ReceptionistRules
import nl.digitalpals.link.domain.RecentsRules
import nl.digitalpals.link.domain.TranscriptRules
import nl.digitalpals.link.store.TranscriptView
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** What the screens say and do, from plain state (design README sections 2, 2.1 and 5). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "w412dp-h915dp-xhdpi")
class ScreensTest {
    @get:Rule
    val compose = createComposeRule()

    private fun show(content: @Composable () -> Unit) {
        compose.setContent { LinkTheme(darkTheme = false, dynamicColor = false) { content() } }
    }

    // ---- incoming (board 4) ---------------------------------------------------------------------

    @Test
    fun declineReadsSilenceWhenTheServerIsOutOfReach() {
        show { IncomingCallScreen(UiFixtures.ringing(number = null, reachable = false), {}, {}) }
        compose.onNodeWithText("Silence").assertIsEnabled()
        compose.onNodeWithText("Decline").assertDoesNotExist()
        compose.onNodeWithText("Answer").assertIsNotEnabled()
        compose.onNodeWithText("Can't reach the Link server.", substring = true).assertExists()
        compose.onNodeWithText("Number not loaded yet").assertExists()
    }

    @Test
    fun declineReadsDeclineWhileTheServerIsReachable() {
        var declined = 0
        var answered = 0
        show { IncomingCallScreen(UiFixtures.ringing(), onAnswer = { answered++ }, onDecline = { declined++ }) }
        compose.onNodeWithText("Silence").assertDoesNotExist()
        compose.onNodeWithText("Decline").performClick()
        compose.onNodeWithText("Answer").assertIsEnabled().performClick()
        assertEquals(1, declined)
        assertEquals(1, answered)
    }

    @Test
    fun incomingShowsLinkUntilTheNumberLoads() {
        show { IncomingCallScreen(UiFixtures.ringing(number = null, loaded = false), {}, {}) }
        compose.onNodeWithText("Link").assertExists()
        compose.onNodeWithText("Incoming call · Link").assertExists()
    }

    @Test
    fun incomingShowsTheNumberAndItsKind() {
        show { IncomingCallScreen(UiFixtures.ringing(number = "+31201234567"), {}, {}) }
        compose.onNodeWithText("020 123 4567").assertExists()
        compose.onNodeWithText("Landline").assertExists()
    }

    @Test
    fun incomingShowsWithheldNumber() {
        show { IncomingCallScreen(UiFixtures.ringing(number = null, loaded = true, withheld = true), {}, {}) }
        compose.onNodeWithText("Withheld number").assertExists()
        compose.onNodeWithText("Landline").assertDoesNotExist()
        compose.onNodeWithText("Mobile").assertDoesNotExist()
    }

    @Test
    fun incomingNamesAContactAndKeepsTheNumber() {
        show { IncomingCallScreen(UiFixtures.ringing(number = "+31612345678", contacts = UiFixtures.CONTACTS), {}, {}) }
        compose.onNodeWithText("Anna de Vries").assertExists()
        compose.onNodeWithText("06 1234 5678 · Mobile").assertExists()
    }

    @Test
    fun messageOnTheRingAsksForTheConversation() {
        var messaged = 0
        show { IncomingCallScreen(UiFixtures.ringing(number = "+31612345678"), {}, {}, onMessage = { messaged++ }) }
        compose.onNodeWithText("Message").assertIsDisplayed()
        compose.onNodeWithContentDescription(MESSAGE_INSTEAD).assertIsEnabled().performClick()
        assertEquals(1, messaged)
    }

    @Test
    fun noMessageWithoutANumberToWrite() {
        var call by mutableStateOf(UiFixtures.ringing(number = null, loaded = true, withheld = true))
        show { IncomingCallScreen(call, {}, {}, onMessage = {}) }
        compose.onNodeWithContentDescription(MESSAGE_INSTEAD).assertDoesNotExist()
        call = UiFixtures.incomingEnded(CallRules.missed(EndReason.CALLER_CANCELLED))
        compose.onNodeWithContentDescription(MESSAGE_INSTEAD).assertDoesNotExist()
    }

    @Test
    fun messageWaitsForTheServerAndTheAssistant() {
        var call by mutableStateOf(UiFixtures.ringing(reachable = false))
        show { IncomingCallScreen(call, {}, {}, onMessage = {}) }
        compose.onNodeWithContentDescription(MESSAGE_INSTEAD).assertIsNotEnabled()
        call = UiFixtures.ringing().copy(assistantOffered = true, sendingToAssistant = true)
        compose.onNodeWithContentDescription(MESSAGE_INSTEAD).assertIsNotEnabled()
    }

    @Test
    fun noMessageForANumberTheComposerWouldRefuse() {
        // The conversation's rule (SmsRules.replyBlock): a foreign number can't be texted in the pilot.
        assertEquals("Only Dutch numbers are supported.", nl.digitalpals.link.domain.SmsRules.replyBlock("+4915112345678"))
        var call by mutableStateOf(UiFixtures.ringing(number = "+4915112345678"))
        show { IncomingCallScreen(call, {}, {}, onMessage = {}) }
        compose.onNodeWithContentDescription(MESSAGE_INSTEAD).assertDoesNotExist()
        compose.onNodeWithText("Answer").assertIsEnabled()
        call = UiFixtures.ringing(number = "+31612345678")
        compose.onNodeWithContentDescription(MESSAGE_INSTEAD).assertIsEnabled()
    }

    @Test
    fun noMessageWhileTextsCantBeSent() {
        var canText by mutableStateOf(false)
        show { IncomingCallScreen(UiFixtures.ringing(number = "+31612345678"), {}, {}, onMessage = {}, canText = canText) }
        compose.onNodeWithContentDescription(MESSAGE_INSTEAD).assertDoesNotExist()
        compose.onNodeWithText("Message").assertDoesNotExist()
        canText = true
        compose.onNodeWithContentDescription(MESSAGE_INSTEAD).assertIsEnabled()
    }

    @Test
    fun endedCallNamesTheContactWithTheNumber() {
        show { IncomingCallScreen(UiFixtures.incomingEnded(CallRules.missed(EndReason.CALLER_CANCELLED), contacts = UiFixtures.CONTACTS), {}, {}, endedAt = "21:04") }
        compose.onNodeWithText("Huisarts Jansen · 020 123 4567 · 21:04").assertExists()
    }

    @Test
    fun answeredElsewhereNeverNamesTheOtherPhone() {
        show { IncomingCallScreen(UiFixtures.ANSWERED_ELSEWHERE, {}, {}, endedAt = "21:04") }
        compose.onNodeWithText("Answered on another phone").assertExists()
        compose.onNodeWithText("020 123 4567 · 21:04").assertExists()
        compose.onNodeWithText("This closes by itself.").assertExists()
        compose.onAllNodes(hasText("iPhone", substring = true)).assertCountEquals(0)
        compose.onAllNodes(hasText("Galaxy", substring = true)).assertCountEquals(0)
    }

    @Test
    fun endedCallWithoutANumberSaysUnknownOrWithheld() {
        val missed = CallRules.missed(EndReason.CALLER_CANCELLED)
        var call by mutableStateOf(UiFixtures.incomingEnded(missed, number = null).copy(numberLoaded = true))
        show { IncomingCallScreen(call, {}, {}, endedAt = "21:04") }
        compose.onNodeWithText("Unknown number · 21:04").assertExists()
        call = call.copy(withheld = true)
        compose.onNodeWithText("Withheld number · 21:04").assertExists()
        // Not loaded yet: only the time.
        call = call.copy(withheld = false, numberLoaded = false)
        compose.onNodeWithText("21:04").assertExists()
        compose.onAllNodes(hasText("number", substring = true)).assertCountEquals(0)
    }

    @Test
    fun callerHungUpReadsMissedCall() {
        show { IncomingCallScreen(UiFixtures.CALLER_HUNG_UP, {}, {}, endedAt = "21:04") }
        compose.onNodeWithText("Missed call").assertExists()
        compose.onNodeWithText("The caller hung up").assertExists()
    }

    // ---- keypad (board 2) -----------------------------------------------------------------------

    @Composable
    private fun Keypad(state: KeypadState, onUsePhoneApp: () -> Unit = {}) {
        KeypadScreen(state, onKey = {}, onBackspace = {}, onClear = {}, onCall = {}, onUsePhoneApp = onUsePhoneApp)
    }

    @Test
    fun aContactsPhotoReplacesTheInitials() {
        val photos = object : PhotoSource {
            val bitmap = android.graphics.Bitmap.createBitmap(8, 8, android.graphics.Bitmap.Config.ARGB_8888).asImageBitmap()
            override fun cached(contactId: Long) = if (contactId == 1L) bitmap else null
            override suspend fun load(contactId: Long) = cached(contactId)
            override suspend fun contactFor(number: String): Long? = null
        }
        show {
            CompositionLocalProvider(LocalPhotos provides photos) {
                Column {
                    PersonAvatar(AvatarSpec.of("Anna de Vries"), contactId = 1)
                    PersonAvatar(AvatarSpec.of("Bram Jansen"), contactId = 3)
                    PersonAvatar(AvatarSpec.of("Daan Visser"))
                }
            }
        }
        compose.onNodeWithText("AV").assertDoesNotExist()
        compose.onNodeWithText("BJ").assertExists()
        compose.onNodeWithText("DV").assertExists()
    }

    @Test
    fun aLongPressAboveTheKeysOffersPaste() {
        var pasted = 0
        show { KeypadScreen(UiFixtures.keypad(""), onKey = {}, onBackspace = {}, onClear = {}, onCall = {}, onUsePhoneApp = {}, onPaste = { pasted++ }) }
        // The empty number field (and the space around it) answers a long press, as the stock dialer does.
        compose.onNodeWithContentDescription("No number typed").performTouchInput { longClick() }
        compose.onNodeWithText("Paste").assertIsDisplayed().performClick()
        assertEquals(1, pasted)
        compose.onNodeWithText("Paste").assertDoesNotExist()
        compose.onNodeWithText("Mobile · ready").performTouchInput { longClick(center + androidx.compose.ui.geometry.Offset(0f, 200f)) }
        compose.onNodeWithText("Paste").performClick()
        assertEquals(2, pasted)
    }

    @Test
    fun keypadShowsThePremiumRefusalWhileTyping() {
        show { Keypad(UiFixtures.keypad("0900123456")) }
        compose.onNodeWithText("Premium-rate numbers can't be called from Link.").assertExists()
        compose.onNodeWithContentDescription("Call 0900 123 456").assertIsNotEnabled()
        compose.onNodeWithText("Use phone app").assertDoesNotExist()
    }

    @Test
    fun keypadHandsEmergencyNumbersToThePhoneApp() {
        var handed = 0
        show { Keypad(UiFixtures.keypad("112"), onUsePhoneApp = { handed++ }) }
        compose.onNodeWithText("Emergency numbers can't be called from Link.").assertExists()
        compose.onNodeWithText("Use phone app").performClick()
        assertEquals(1, handed)
        compose.onNodeWithContentDescription("Call 112").assertIsNotEnabled()
    }

    @Test
    fun keypadFormatsTheNumberAndSaysWhatItIs() {
        show { Keypad(UiFixtures.keypad("0612345678")) }
        compose.onNodeWithText("06 1234 5678").assertExists()
        compose.onNodeWithText("Mobile · calls out on your mobile number").assertExists()
        compose.onNodeWithText("Mobile · ready").assertExists()
        compose.onNodeWithContentDescription("Call 06 1234 5678").assertIsEnabled()
    }

    @Test
    fun keypadShowsTheRefusalFromTheCallButtonAndThePausedBanner() {
        show { Keypad(UiFixtures.keypad("0201", status = LineStatus.PAUSED, refusal = "That isn't a phone number.")) }
        compose.onNodeWithText("That isn't a phone number.").assertExists()
        compose.onNodeWithText("Paused").assertExists()
        compose.onNodeWithText("This phone is paused on the server and won't ring.").assertExists()
    }

    @Test
    fun keypadContactsButtonAndVoicemailLongPress() {
        val keys = mutableListOf<Char>()
        var picks = 0
        var voicemail = 0
        show {
            KeypadScreen(
                UiFixtures.keypad(""), onKey = { keys += it }, onBackspace = {}, onClear = {}, onCall = {}, onUsePhoneApp = {},
                onContacts = { picks++ }, onVoicemail = { voicemail++ },
            )
        }
        compose.onNodeWithContentDescription("Pick a contact").performClick()
        assertEquals(1, picks)
        compose.onNodeWithContentDescription("1").performTouchInput { longClick() }
        assertEquals(1, voicemail)
        compose.onNodeWithContentDescription("1").performClick()
        assertEquals(listOf('1'), keys)
    }

    @Test
    fun keypadZeroTypesPlusButTheTonePadDoesNot() {
        val keys = mutableListOf<Char>()
        var flat by mutableStateOf(false)
        show { DialPad(onKey = { keys += it }, flat = flat) }
        compose.onNodeWithContentDescription("0")
            .assert(SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick))
            .performTouchInput { longClick() }
        assertEquals(listOf('+'), keys)
        // The in-call tone pad (flat) sends digits only: no long press on 0.
        flat = true
        compose.onNodeWithContentDescription("0").assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnLongClick))
    }

    @Test
    fun keypadWithoutContactsHasNoButton() {
        show { Keypad(UiFixtures.keypad("")) }
        compose.onNodeWithContentDescription("Pick a contact").assertDoesNotExist()
    }

    @Test
    fun keypadNamesTheTypedContact() {
        // Contacts design board 4: a contact's number shows its name and label instead of the kind line.
        show { Keypad(UiFixtures.keypad("0612345678", contactName = "Anna de Vries", contactLabel = "Mobile")) }
        compose.onNodeWithText("Anna de Vries · Mobile").assertExists()
    }

    @Test
    fun kindLineFollowsTheNumber() {
        assertEquals("Anna de Vries · Mobile", keypadKindLine("0612345678", "Anna de Vries", "Mobile"))
        assertEquals("Anna de Vries", keypadKindLine("0612345678", "Anna de Vries"))
        assertEquals("Voicemail · calls out on your mobile number", keypadKindLine("1233"))
        assertEquals("Calls out on your mobile number", keypadKindLine("0800 1234"))
        assertEquals("Landline · calls out on your mobile number", keypadKindLine("0201234567"))
        assertEquals("Mobile · calls out on your mobile number", keypadKindLine("+31612345678"))
        assertEquals("Calls out on your mobile number", keypadKindLine("0851234567"))
        assertEquals(null, keypadKindLine(""))
        assertEquals("0201234567", keypadInput("+31 20 123 4567"))
    }

    @Test
    fun aContactsNumberTheRulesRefuseDoesntCallOut() {
        // A saved 084/087 number or a short code: the normal line, no “calls out” with the name.
        assertEquals(null, keypadKindLine("0841234567", "Faxdienst"))
        assertEquals(null, keypadKindLine("0871234567", "Faxdienst"))
        assertEquals(null, keypadKindLine("14020", "Gemeente"))
        // An incomplete number keeps its kind, without the name.
        assertEquals("Landline · calls out on your mobile number", keypadKindLine("020123", "Huisarts Jansen", "Work"))
        assertEquals("Anna de Vries · Mobile", keypadKindLine("0612345678", "Anna de Vries", "Mobile"))
    }

    // ---- recents (board 3) ----------------------------------------------------------------------

    @Composable
    private fun Recents(
        state: RecentsUiState,
        onCallBack: (String) -> Unit = {},
        onMessage: (String) -> Unit = {},
        onOpen: (String) -> Unit = {},
        onLongPress: (String) -> Unit = {},
    ) {
        RecentsScreen(
            state,
            onFilter = {},
            onRowClick = {},
            onCallBack = { onCallBack(it.callBack!!) },
            onRefresh = {},
            onMessage = { onMessage(it.callBack!!) },
            onOpen = { onOpen(it.callBack!!) },
            onLongPress = { onLongPress(it.callBack!!) },
        )
    }

    @Test
    fun recentsNameThisPhoneAndNeverSayAnsweredOnAnotherPhone() {
        show { Recents(UiFixtures.recents()) }
        compose.onAllNodes(hasText("Answered on another phone", substring = true)).assertCountEquals(0)
        // Design B: the time sits at the row's end, the rest of the line under the name.
        compose.onNodeWithText("This phone · 12 min").assertExists()
        compose.onNodeWithText("20:51").assertExists()
        compose.onNodeWithText("Answered on iPhone Duo · 3 min").assertExists()
        compose.onNodeWithText("19:30").assertExists()
        compose.onNodeWithText("Declined on this phone").assertExists()
        compose.onNodeWithText("17:45").assertExists()
        compose.onNodeWithText("Missed 2").assertExists()
    }

    @Test
    fun recentsCallBackButtonsAreDescribedAndWithheldHasNone() {
        var called: String? = null
        show { Recents(UiFixtures.recents(), onCallBack = { called = it }) }
        compose.onAllNodesWithContentDescription("Call back 020 123 4567").onFirst().performClick()
        assertEquals("+31201234567", called)
        compose.onAllNodesWithContentDescription("Call back Withheld number").assertCountEquals(0)
        compose.onAllNodesWithContentDescription("Not seen yet").assertCountEquals(2)
    }

    @Test
    fun recentsExpandedRowShowsDetailsAndActions() {
        val messaged = mutableListOf<String>()
        val opened = mutableListOf<String>()
        show { Recents(UiFixtures.recents(expandedId = "c-2104"), onMessage = { messaged += it }, onOpen = { opened += it }) }
        compose.onNodeWithText("Rang 24 s · the caller hung up").assertExists()
        compose.onNodeWithText("Call back").assertExists()
        // Contacts design board 5: Message and Open (the person page); Copy number moved to the long press.
        compose.onNodeWithText("Message").performClick()
        compose.onNodeWithText("Open").performClick()
        assertEquals(listOf("+31201234567"), messaged)
        assertEquals(listOf("+31201234567"), opened)
    }

    @Test
    fun recentsLongPressOffersTheNumberSheetButNotForWithheld() {
        val pressed = mutableListOf<String>()
        show { Recents(UiFixtures.recents(), onLongPress = { pressed += it }) }
        compose.onAllNodesWithText("020 123 4567").onFirst().performTouchInput { longClick() }
        compose.onNodeWithText("Withheld number").performTouchInput { longClick() }
        assertEquals(listOf("+31201234567"), pressed)
    }

    @Test
    fun recentsNameContactsAndShowTheNumberWhenExpanded() {
        var called: String? = null
        show { Recents(UiFixtures.recents(expandedId = "c-2104", contacts = UiFixtures.CONTACTS), onCallBack = { called = it }) }
        compose.onAllNodesWithText("Huisarts Jansen").onFirst().assertExists()
        compose.onNodeWithText("020 123 4567 · Work").assertExists()
        compose.onAllNodesWithText("Anna de Vries").onFirst().assertExists()
        compose.onAllNodesWithContentDescription("Call back Huisarts Jansen").onFirst().performClick()
        assertEquals("+31201234567", called)
    }

    @Test
    fun recentsEmptyAndOffline() {
        show { Recents(RecentsUiState(offline = true)) }
        compose.onNodeWithText("No calls yet").assertExists()
        compose.onNodeWithText("Can't reach the Link server. Showing recents saved on this phone.").assertExists()
        compose.onNodeWithContentDescription("Refresh").assertExists()
    }

    // ---- home -----------------------------------------------------------------------------------

    @Test
    fun homeBadgesUnseenMissedCallsAndUnreadTexts() {
        var tab: HomeTab? = null
        show {
            HomeScreen(
                tab = HomeTab.CONTACTS,
                twoPane = false,
                unseenMissed = 2,
                unreadMessages = 3,
                onTab = { tab = it },
                keypad = {},
                calls = {},
            )
        }
        compose.onNodeWithContentDescription("2 missed calls", useUnmergedTree = true).assertExists()
        compose.onNodeWithContentDescription("3 unread messages", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Calls").performClick()
        assertEquals(HomeTab.CALLS, tab)
    }

    @Test
    fun theKeypadOrbSitsBesideTheTabsOnEveryTab() {
        // Design B: the round glass keypad button lives in the tab bar, so it shows on every tab
        // (build 783's Dial button showed on Calls and Contacts only).
        var dials = 0
        var tab by mutableStateOf(HomeTab.CALLS)
        show { HomeScreen(tab = tab, twoPane = false, unseenMissed = 0, onTab = { tab = it }, keypad = {}, calls = {}, onDial = { dials++ }) }
        compose.onNodeWithContentDescription("Dial").performClick()
        assertEquals(1, dials)
        compose.onNodeWithText("Contacts").performClick()
        compose.onNodeWithContentDescription("Dial").assertExists()
        compose.onNodeWithText("Messages").performClick()
        compose.onNodeWithContentDescription("Dial").assertExists()
        compose.onNodeWithText("Link").performClick()
        compose.onNodeWithContentDescription("Dial").assertExists()
        compose.onNodeWithContentDescription("Dial").performClick()
        assertEquals(2, dials)
    }

    @Test
    fun settingsOpenReadsAsSelected() {
        var open by mutableStateOf(true)
        show {
            Column {
                SettingsButton({}, selected = open)
                GlassIconButton(Icons.Rounded.Check, "Done", {}, filled = true)
            }
        }
        compose.onNodeWithContentDescription(SETTINGS).assertIsSelected()
        open = false
        compose.onNodeWithContentDescription(SETTINGS).assertIsNotSelected()
        // A Done is filled, not a selection.
        compose.onNodeWithContentDescription("Done").assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Selected))
    }

    @Test
    fun aTapOnASheetsNavigationBarStripKeepsItOpen() {
        var closed = 0
        var view: android.view.View? = null
        show {
            view = LocalView.current
            OverlayHost(
                overlay = {
                    Box(Modifier.fillMaxSize()) {
                        LinkSheet("Audio output") { Text("Phone", Modifier.padding(16.dp)) }
                    }
                },
                onDismiss = { closed++ },
            ) { Text("Page") }
        }
        // A gesture bar under the sheet, as on the phone (Robolectric draws none).
        compose.runOnIdle {
            val bar = WindowInsetsCompat.Builder().setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, 96)).build()
            ViewCompat.dispatchApplyWindowInsets(view!!, bar)
        }
        compose.waitForIdle()
        compose.onRoot().performTouchInput { click(Offset(centerX, bottom - 10f)) }
        compose.waitForIdle()
        assertEquals("a tap in the navigation bar's strip closed the sheet", 0, closed)
        compose.onNodeWithText("Phone").performTouchInput { click(Offset(right - 2f, centerY)) }
        assertEquals(0, closed)
        // The backdrop above it still closes it.
        compose.onRoot().performTouchInput { click(Offset(centerX, 10f)) }
        assertEquals(1, closed)
    }

    @Test
    fun smallControlsAreTouchedAFingerWide() {
        // Design B keeps iOS's smaller visuals; what is touched (and TalkBack's box) is at least 48 dp.
        show {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                LiveAssistantCard(AssistantLiveUi("Jan de Vries", 0L), 42_000L, onListen = {}, onPickUp = {})
                SegmentedControl(listOf(Segment("All"), Segment("Missed", badge = "2")), selected = 0, onSelect = {}, fill = false)
                PillButton("Allow", {}, filled = true)
                PillButton("Add contact", {}, small = true)
                IosSwitch(true, onCheckedChange = {})
                PlayButton("aoede", "Aoede", nl.digitalpals.link.store.VoicesState(), {})
            }
        }
        listOf(
            compose.onNodeWithText(LISTEN),
            compose.onNodeWithText(PICK_UP),
            compose.onNode(hasText("All") and isSelectable()),
            compose.onNode(hasText("Missed 2") and isSelectable()),
            compose.onNodeWithText("Allow"),
            compose.onNodeWithText("Add contact"),
            compose.onNode(isToggleable()),
            compose.onNodeWithContentDescription("Play Aoede"),
        ).forEach { it.assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp) }
    }

    @Test
    fun theKeypadsChipsAndTranscribeAreTouchedAFingerWide() {
        show {
            KeypadScreen(
                UiFixtures.keypad("0612345678").copy(transcribe = false), {}, {}, {}, {}, {},
                onMessage = {}, onAddContact = {}, onFavourite = {},
            )
        }
        compose.onNodeWithContentDescription("Transcribe this call").assertHeightIsAtLeast(48.dp)
        compose.onNodeWithText("Message").assertHeightIsAtLeast(48.dp)
        compose.onNodeWithContentDescription("Add to favourites").assertHeightIsAtLeast(48.dp)
    }

    // ---- in call (board 5) ----------------------------------------------------------------------

    @Composable
    private fun InCall(call: nl.digitalpals.link.domain.CallUi, nowMs: Long, onMute: (Boolean) -> Unit = {}) {
        InCallScreen(call, nowMs, false, false, onMute, {}, {}, {}, {}, {}, {})
    }

    @Test
    fun inCallControlsDescribeThemselves() {
        var muted: Boolean? = null
        show { InCall(UiFixtures.CONNECTED, UiFixtures.T0 + 192_000, onMute = { muted = it }) }
        compose.onNodeWithText("03:12").assertExists()
        compose.onNodeWithText("HD voice · G.722").assertExists()
        compose.onNodeWithContentDescription("Mute").assertIsOn().performClick()
        assertEquals(false, muted)
        compose.onNodeWithContentDescription("Audio output: Galaxy Buds").assertIsEnabled()
        compose.onNodeWithContentDescription("Hang up").assertIsEnabled()
    }

    @Test
    fun aHeldZeroOnTheTonePadSendsZero() {
        // '+' is no tone: the call's pad types none, as build 783's flat pad didn't.
        val tones = mutableListOf<Char>()
        show { InCallScreen(UiFixtures.CONNECTED, UiFixtures.T0 + 192_000, true, false, {}, {}, { tones += it }, {}, {}, {}, {}) }
        compose.onNodeWithContentDescription("0")
            .assert(SemanticsMatcher("has no long press") { SemanticsActions.OnLongClick !in it.config })
            .performTouchInput { longClick() }
        compose.onNodeWithContentDescription("5").performClick()
        assertEquals(listOf('0', '5'), tones)
    }

    @Test
    fun callingDisablesTheKeypadUntilConnectedButTheSpeakerWorks() {
        var toggled = 0
        show {
            InCallScreen(UiFixtures.CALLING, UiFixtures.T0, false, false, {}, {}, {}, {}, {}, {}, {}, onToggleSpeaker = { toggled++ })
        }
        compose.onNodeWithText("Calling…").assertExists()
        compose.onNodeWithContentDescription("Keypad").assertIsNotEnabled()
        // Earpiece and speaker only: the audio button is a one-tap Speaker switch, already while calling.
        compose.onNodeWithContentDescription("Speaker").assertIsEnabled().assertIsOff().performClick()
        assertEquals(1, toggled)
        compose.onNodeWithContentDescription("Mute").assertIsEnabled()
    }

    @Test
    fun whileLinkWaitsForThePixelsAudioTheConnectedCallSaysConnectingAndItsControlsWork() {
        // Answered here: “Connecting…”, as while answering; placed here: “Calling…”. Then the timer.
        val answered = UiFixtures.CONNECTED.copy(direction = Direction.INBOUND, audioPending = true)
        val now = UiFixtures.T0 + 2_000
        assertEquals("Connecting…", callStatusLine(answered, now))
        assertEquals("Calling…", callStatusLine(UiFixtures.CONNECTED.copy(audioPending = true), now))
        assertEquals("00:02", callStatusLine(answered.copy(audioPending = false), now))
        // Before the leg connects and after the end, the wait changes nothing.
        for (call in listOf(UiFixtures.CALLING, UiFixtures.ENDED, answered.copy(phase = CallPhase.ANSWERING))) {
            assertEquals(callStatusLine(call.copy(audioPending = false), now), callStatusLine(call.copy(audioPending = true), now))
        }

        var keypad = 0
        var hungUp = 0
        show { InCallScreen(answered, now, false, false, {}, { keypad++ }, {}, {}, {}, {}, { hungUp++ }) }
        // Said once, as any status that isn't the ticking timer.
        compose.onNodeWithText("Connecting…").assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        compose.onNodeWithText("00:02").assertDoesNotExist()
        compose.onNodeWithContentDescription("Keypad").assertIsEnabled().performClick()
        compose.onNodeWithContentDescription("Mute").assertIsEnabled()
        compose.onNodeWithContentDescription("Audio output: Galaxy Buds").assertIsEnabled()
        compose.onNodeWithContentDescription("Hang up").assertIsEnabled().performClick()
        assertEquals(1, keypad)
        assertEquals(1, hungUp)
    }

    @Test
    fun audioWaitsUntilTheOutputsAreKnown() {
        show { InCall(UiFixtures.CALLING.copy(routes = emptyList(), route = null), UiFixtures.T0) }
        compose.onNodeWithContentDescription("Audio output: Phone").assertIsNotEnabled()
    }

    @Test
    fun speakerSwitchShowsItIsOn() {
        var picker = 0
        show {
            InCallScreen(
                UiFixtures.CONNECTED.copy(routes = listOf(UiFixtures.EARPIECE, UiFixtures.SPEAKER), route = UiFixtures.SPEAKER),
                UiFixtures.T0, false, false, {}, {}, {}, { picker++ }, {}, {}, {},
            )
        }
        compose.onNodeWithContentDescription("Speaker").assertIsOn()
        compose.onAllNodesWithContentDescription("Audio output", substring = true).assertCountEquals(0)
        assertEquals(0, picker)
    }

    @Test
    fun aHeadsetMakesTheAudioButtonOpenThePicker() {
        var picker = 0
        show { InCallScreen(UiFixtures.CONNECTED, UiFixtures.T0, false, false, {}, {}, {}, { picker++ }, {}, {}, {}) }
        compose.onNodeWithContentDescription("Audio output: Galaxy Buds").performClick()
        compose.onAllNodesWithContentDescription("Speaker").assertCountEquals(0)
        assertEquals(1, picker)
    }

    @Test
    fun endedCallShowsItsLength() {
        show { InCall(UiFixtures.ENDED, UiFixtures.T0) }
        compose.onNodeWithText("Call ended · 12:31").assertExists()
        compose.onNodeWithContentDescription("Hang up").assertIsNotEnabled()
    }

    @Test
    fun plainG711HasNoHdBadge() {
        show { InCall(UiFixtures.CONNECTED.copy(codec = "G.711"), UiFixtures.T0 + 5_000) }
        compose.onNodeWithText("G.711").assertExists()
        compose.onAllNodes(hasText("HD voice", substring = true)).assertCountEquals(0)
    }

    // ---- settings and sign-in (boards 1 and 6) --------------------------------------------------

    @Test
    fun thisPhoneShowsTheLiveChecks() {
        show { ThisPhoneScreen(UiFixtures.thisPhone(), {}, {}, {}, {}, {}) }
        compose.onNodeWithText("Enrolled 10 Dec 2026").assertExists()
        compose.onNodeWithText("10.42.0.40 · reachable").assertExists()
        compose.onNodeWithText("Server reachable").assertExists()
        compose.onNodeWithText("Push ready").assertExists()
        compose.onNodeWithText("SIP account checked at 21:02").assertExists()
    }

    @Test
    fun thisPhoneAsksForContactsOnlyWhenNotAllowed() {
        var asked = 0
        var allowed by mutableStateOf(true)
        show { ThisPhoneScreen(UiFixtures.thisPhone(contacts = allowed), {}, {}, {}, {}, {}, page = Opened.Local.APP, onContacts = { asked++ }) }
        compose.onNodeWithText("Allowed · names stay on this phone").performScrollTo().performClick()
        assertEquals(0, asked)
        allowed = false
        compose.onNodeWithText("Not allowed: numbers only").performScrollTo().performClick()
        assertEquals(1, asked)
    }

    @Test
    fun settingsOpensTheServerAddressChange() {
        var opened = 0
        show { ThisPhoneScreen(UiFixtures.thisPhone(), {}, {}, {}, {}, {}, onChangeAddress = { opened++ }) }
        compose.onNodeWithText("Server address").assertExists()
        compose.onNodeWithText("Home network").performClick()
        assertEquals(1, opened)
    }

    @Test
    fun appPreferencesPickColoursAndGoBack() {
        val picked = mutableListOf<Boolean>()
        var closed = 0
        show {
            ThisPhoneScreen(UiFixtures.thisPhone(), {}, {}, {}, {}, {}, onBack = { closed++ }, page = Opened.Local.APP, onColours = { picked += it })
        }
        compose.onNode(hasText("Link blue") and hasClickAction()).performScrollTo().assertIsSelected()
        compose.onNode(hasText("Wallpaper") and hasClickAction()).performScrollTo().performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        assertEquals(listOf(true), picked)
        assertEquals(1, closed)
    }

    @Test
    fun theFoldHasTheSpeakerSwitchAndRoomForMore() {
        val speaker = mutableListOf<Boolean>()
        show {
            ThisPhoneScreen(
                UiFixtures.thisPhone(), {}, {}, {}, {}, {},
                page = Opened.Local.RINGING,
                onSpeakerWhenUnfolded = { speaker += it },
                foldRows = { shape -> SegItem("Tabletop", shape) },
            )
        }
        compose.onNode(isToggleable() and hasText("Speaker when unfolded")).performScrollTo().assertIsOn().performClick()
        compose.onNodeWithText("Tabletop").performScrollTo().assertIsDisplayed()
        assertEquals(listOf(false), speaker)
    }

    @Composable
    private fun LinkTab(state: LinkTabUiState, events: MutableList<String>) {
        LinkTabScreen(
            state,
            onHealth = { events += "status" },
            onSettings = { events += "settings" },
        )
    }

    /** The Link tab as HomeRoute builds it, read at GATEWAY_NOW. */
    private fun linkTab(
        status: StatusState = UiFixtures.status(UiFixtures.STATUS_GOOD),
        shared: SettingsState = UiFixtures.quietHours(UiFixtures.SETTINGS_SCHEDULED),
        gateway: GatewayState = UiFixtures.gateway(UiFixtures.GATEWAY_PAIRED),
        layout: LinkTiles.Layout = LinkTiles.DEFAULT,
        phones: Boolean = true,
    ) = linkTabState(status, shared, gateway, layout, home = true, paused = false, phonesOffered = phones, nowMs = UiFixtures.GATEWAY_NOW, zone = UiFixtures.ZONE)

    @Test
    fun theLinkTabOpensStatusAndTheGearOpensSettings() {
        val events = mutableListOf<String>()
        show { LinkTab(linkTab(), events) }
        compose.onNodeWithText("All good").performClick()
        compose.onNodeWithContentDescription("Settings").performClick()
        assertEquals(listOf("status", "settings"), events)
        compose.onNodeWithText("At home · checked 2 s ago").assertExists()
    }

    @Test
    fun linkStatusIsReadOnlyAndRespectsServerSupportAndHiddenTiles() {
        val events = mutableListOf<String>()
        var state by mutableStateOf(linkTab(shared = UiFixtures.quietHours(null), gateway = UiFixtures.gateway(UiFixtures.GATEWAY_EMPTY)))
        show { LinkTab(state, events) }
        // Nothing loaded (or an older Link): no tiles, and no Edit.
        compose.onNodeWithText("On your line").assertDoesNotExist()
        compose.onNodeWithText("Quiet hours").assertDoesNotExist()
        state = linkTab()
        compose.waitForIdle()
        val quiet = linkTiles(UiFixtures.quietHours(UiFixtures.SETTINGS_SCHEDULED), GatewayState()).first { it.id == LinkTiles.Id.QUIET_HOURS }
        compose.onNodeWithText(quiet.state).performScrollTo().assertIsDisplayed()
        compose.onAllNodes(hasText("Quiet hours") and hasClickAction()).assertCountEquals(0)
        compose.onNodeWithText("Pixel texts").performScrollTo().assertIsDisplayed()
        compose.onAllNodes(isToggleable() and hasText("Pixel texts")).assertCountEquals(0)
        compose.onNodeWithText("Edit").assertDoesNotExist()
        assertTrue(events.isEmpty())
        // Hidden on this phone: the tile goes, the editor still lists it.
        state = linkTab(layout = LinkTiles.toggle(LinkTiles.DEFAULT, LinkTiles.Id.PIXEL_TEXTS))
        compose.waitForIdle()
        compose.onNodeWithText("Pixel texts").assertDoesNotExist()
    }

    @Test
    fun theTileEditorMovesAndHides() {
        val moved = mutableListOf<String>()
        val toggled = mutableListOf<LinkTiles.Id>()
        val offered = setOf(LinkTiles.Id.QUIET_HOURS, LinkTiles.Id.ASSISTANT, LinkTiles.Id.TRANSCRIPTS)
        show {
            TileEditorSheet(LinkTiles.DEFAULT, offered, onMove = { id, by -> moved += "${id.key} $by" }, onToggle = { toggled += it })
        }
        // Only what the server offers; the ends can't move further.
        compose.onNodeWithText("Pixel calls").assertDoesNotExist()
        compose.onNodeWithContentDescription("Move Quiet hours up").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Move Transcripts down").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Move Assistant up").performClick()
        compose.onNodeWithContentDescription("Hide Transcripts").performClick()
        assertEquals(listOf("assistant -1"), moved)
        assertEquals(listOf(LinkTiles.Id.TRANSCRIPTS), toggled)
    }

    @Test
    fun theSignalBarsOpenLink() {
        var opened = 0
        val bars = nl.digitalpals.link.domain.StatusRules.Bars(2, "4G", noService = false, dim = false)
        show { SignalChip(bars) { opened++ } }
        compose.onNodeWithContentDescription("Pixel signal: 2 of 4 bars, 4G").assertHasClickAction().performClick()
        assertEquals(1, opened)
        // The label is read once, in the description.
        compose.onNodeWithText("4G").assertDoesNotExist()
    }

    @Test
    fun theAddressDialogChecksThenConfirms() {
        val events = mutableListOf<String>()
        var state by mutableStateOf(AddressChangeState(input = "100.101.102.103", previous = "10.42.0.66"))
        show {
            ChangeAddressDialog(
                state = state,
                onInput = { events += "input $it" },
                onUseAgain = { events += "again" },
                onCheck = { events += "check" },
                onSwitch = { events += "switch" },
                onCancel = { events += "cancel" },
            )
        }
        compose.onNodeWithText(AddressText.INTRO).assertExists()
        compose.onNodeWithText("Use 10.42.0.66 again").performClick()
        compose.onNodeWithText("Check").performClick()
        state = state.copy(step = AddressChangeState.Step.CHECKING)
        compose.onNodeWithText("Checking…").assertExists()
        state = state.copy(
            step = AddressChangeState.Step.CONFIRM,
            candidate = "https://100.101.102.103:8443/",
            display = "100.101.102.103",
            kind = ServerAddress.Kind.TAILSCALE,
            pinPrefix = "q3Vx Tz8L Ka2M",
        )
        compose.onNodeWithText(AddressText.confirm("q3Vx Tz8L Ka2M", "100.101.102.103", ServerAddress.Kind.TAILSCALE)).assertExists()
        compose.onNodeWithText("Switch").performClick()
        compose.onNodeWithText("Cancel").performClick()
        state = AddressChangeState(input = "203.0.113.7", error = AddressText.NOT_PRIVATE)
        compose.onNodeWithText(AddressText.NOT_PRIVATE).assertExists()
        assertEquals(listOf("again", "check", "switch", "cancel"), events)
    }

    @Test
    fun sipLineAndEnrolledDate() {
        val at = Instant.parse("2026-12-09T20:02:00Z")
        assertEquals("SIP account checked on 9 Dec at 21:02", sipLine(at, true, UiFixtures.ZONE, UiFixtures.TODAY))
        assertEquals("SIP account check failed", sipLine(at, false, UiFixtures.ZONE, UiFixtures.TODAY))
        assertEquals("SIP account not checked yet", sipLine(null, null, UiFixtures.ZONE, UiFixtures.TODAY))
        assertEquals("10 Dec 2026", enrolledOn("2026-12-10T19:00:00Z", UiFixtures.ZONE))
    }

    @Test
    fun thisPhoneOmitsBlankEnrolledSubtitleAndShowsPinMismatch() {
        show { ThisPhoneScreen(UiFixtures.thisPhone(reachable = false, enrolledOn = "", pinMismatch = true), {}, {}, {}, {}, {}) }
        compose.onAllNodes(hasText("Enrolled", substring = true)).assertCountEquals(0)
        compose.onNodeWithText("Server key changed.").assertExists()
        compose.onNodeWithText("10.42.0.40 · key changed").assertExists()
    }

    @Test
    fun confirmEnrollLinkDialogAndShellEscaping() {
        var confirmed = 0
        show { ConfirmEnrollLinkDialog("10.42.0.40", "q3Vx Tz8L Ka2M", onCancel = {}, onEnroll = { confirmed++ }) }
        compose.onNodeWithText("Enroll with this server?").assertExists()
        compose.onNodeWithText("10.42.0.40", substring = true).assertExists()
        compose.onNodeWithText("q3Vx Tz8L Ka2M", substring = true).assertExists()
        compose.onNodeWithText("Enroll").performClick()
        assertEquals(1, confirmed)
        assertEquals("""Alex's \"Fold\" \$1 \`x\`""", shellDoubleQuote("""Alex's "Fold" $1 `x`"""))
    }

    @Test
    fun offlineSignOutShowsTheRevokeCommand() {
        var here = 0
        show { OfflineSignOutDialog(UiFixtures.SELF, onCancel = {}, onSignOutHere = { here++ }) }
        compose.onNodeWithText("Sign out on this phone only?").assertExists()
        compose.onNodeWithText("link-callsvc device revoke ${UiFixtures.SELF}").assertExists()
        compose.onNodeWithText("Sign out here").performClick()
        assertEquals(1, here)
    }

    @Test
    fun permissionsAskForWhatIsMissing() {
        var asked: PermissionItem? = null
        show {
            PermissionsScreen(
                PermissionsState(granted = setOf(PermissionItem.NOTIFICATIONS)),
                onAllow = { asked = it },
                onLater = {},
                onDone = {},
            )
        }
        compose.onAllNodesWithContentDescription("Allowed").assertCountEquals(1)
        compose.onNodeWithContentDescription("Allow full-screen calls").performClick()
        assertEquals(PermissionItem.FULL_SCREEN, asked)
        // Contacts is optional, and says so (as on the iPhone): Done works without it.
        assertEquals(false, PermissionItem.CONTACTS.required)
        compose.onNodeWithText("Optional: names instead of numbers").performScrollTo().assertExists()
        compose.onNodeWithContentDescription("Allow contacts").performScrollTo().performClick()
        assertEquals(PermissionItem.CONTACTS, asked)
    }

    @Test
    fun enterCodeShowsThePinBeforeSendingTheCode() {
        var matched = 0
        show {
            EnterCodeScreen(
                EnterCodeState(address = "10.42.0.40", code = "7KQ4-MZ2X-9TPH", pinPrefix = "q3Vx Tz8L Ka2M"),
                onAddressChange = {}, onCodeChange = {}, onConnect = {}, onPinMatches = { matched++ }, onPinDifferent = {}, onBack = {},
            )
        }
        compose.onNodeWithText("q3Vx Tz8L Ka2M").assertExists()
        compose.onNodeWithText("Key is different").assertExists()
        compose.onNodeWithText("Key matches, enroll").performClick()
        assertEquals(1, matched)
    }

    @Test
    fun connectAtHomeAsksToCompareAnUnfamiliarKey() {
        var connected = 0
        var different = 0
        val server = nl.digitalpals.link.store.FoundServer("https://10.42.0.70:8443/", "q3VxTz8LKa2MbP0uYc7Wd1Ne5Rf9Gh3Jk6Lm2Np4Qs8")
        show {
            LanSetupScreen(
                nl.digitalpals.link.store.LanSetupState(step = nl.digitalpals.link.store.LanStep.FOUND, server = server),
                LanSetupActions(connect = { connected++ }, keyDifferent = { different++ }),
            )
        }
        compose.onNodeWithContentDescription("Server key q 3 V x, T z 8 L, K a 2 M").assertExists()
        compose.onAllNodesWithText("Connect").assertCountEquals(0)
        compose.onNodeWithText("Key is different").performScrollTo().performClick()
        compose.onNodeWithText("Key matches, connect").performScrollTo().performClick()
        assertEquals(1, connected)
        assertEquals(1, different)
    }

    @Test
    fun thePinPadReportsKeysNotDigitsOnScreen() {
        val keys = StringBuilder()
        var deletes = 0
        var entered by mutableStateOf(0)
        show {
            LanSetupScreen(
                nl.digitalpals.link.store.LanSetupState(step = nl.digitalpals.link.store.LanStep.PIN, stage = nl.digitalpals.link.store.PinStage.ENTER, entered = entered),
                LanSetupActions(digit = { keys.append(it); entered++ }, delete = { deletes++ }),
            )
        }
        // Nothing to delete yet.
        compose.onNodeWithContentDescription("Delete").performClick()
        assertEquals(0, deletes)
        "0193".forEach { compose.onNodeWithContentDescription(it.toString()).performClick() }
        assertEquals("0193", keys.toString())
        compose.onNodeWithContentDescription("4 of 6 digits entered").assertExists()
        // The digits are never drawn as text.
        compose.onAllNodes(hasText("0193", substring = true)).assertCountEquals(0)
        compose.onNodeWithContentDescription("Delete").performClick()
        assertEquals(1, deletes)
    }

    // ---- Messages (docs/sms.md section 5) --------------------------------------------------------

    @Test
    fun sendIsOffUntilTheBodyFitsTheSmsLimits() {
        var sent = 0
        var state by mutableStateOf(UiFixtures.conversation(draft = ""))
        show { ConversationScreen(state, onBack = {}, onCall = {}, onText = {}, onSend = { sent++ }, onAction = { _, _ -> }) }
        compose.onNodeWithContentDescription("Send").assertIsNotEnabled()
        compose.onNodeWithText("0/70").assertExists()

        state = UiFixtures.conversation(draft = "x".repeat(71))
        compose.onNodeWithText("Too long for one SMS: 71 of 70 characters.").assertExists()
        compose.onNodeWithContentDescription("Send").assertIsNotEnabled()

        state = UiFixtures.conversation(draft = "Sunny ☀ today")
        compose.onNodeWithText("Emoji and some symbols can't be sent by SMS.").assertExists()
        compose.onNodeWithContentDescription("Send").assertIsNotEnabled()

        state = UiFixtures.conversation(draft = "Hoi! Café om 17:00?")
        compose.onNodeWithContentDescription("Send").assertIsEnabled().performClick()
        assertEquals(1, sent)
    }

    @Test
    fun theWholeComposerPillFocusesTheFieldAndSendIsAFingerWide() {
        show { ConversationScreen(UiFixtures.conversation(draft = ""), onBack = {}, onCall = {}, onText = {}, onSend = {}, onAction = { _, _ -> }) }
        // The field is the whole pill but Send: its padding is inside it, so a tap at its top edge focuses it.
        val field = compose.onNode(hasSetTextAction())
        field.assertHeightIsAtLeast(48.dp)
        field.performTouchInput { click(Offset(centerX, 2f)) }
        field.assertIsFocused()
        compose.onNodeWithContentDescription("Send").assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
    }

    @Test
    fun theComposerTellsTalkBackWhyTheTextCantGo() {
        var state by mutableStateOf(UiFixtures.conversation(draft = "x".repeat(71)))
        show { ConversationScreen(state, onBack = {}, onCall = {}, onText = {}, onSend = {}, onAction = { _, _ -> }) }
        compose.onNode(hasSetTextAction()).assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, "Too long for one SMS: 71 of 70 characters."))
        state = UiFixtures.conversation(draft = "Hoi!")
        compose.onNode(hasSetTextAction()).assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Error))
    }

    @Test
    fun bubbleActionsReachTheirMessage() {
        val actions = mutableListOf<String>()
        show {
            ConversationScreen(UiFixtures.conversation(), onBack = {}, onCall = {}, onText = {}, onSend = {}, onAction = { b, a -> actions += "${a.name} ${b.body}" })
        }
        compose.onNodeWithText("Check now").performClick()
        compose.onNodeWithText("Try again").performClick()
        assertEquals(listOf("CHECK_SERVER On my way!", "RETRY_SERVER Can you order me a tea?"), actions)
        compose.onNodeWithText("16:55 · iPhone Duo").assertExists()
        compose.onNodeWithText("Yesterday").assertExists()
    }

    @Test
    fun noComposerWhenSmsIsOffOrTheSenderCantBeAnswered() {
        show { ConversationScreen(UiFixtures.conversation(canCompose = false), onBack = {}, onCall = {}, onText = {}, onSend = {}, onAction = { _, _ -> }) }
        compose.onNodeWithText("The Pixel can't send or receive SMS.").assertExists()
        compose.onNodeWithContentDescription("Send").assertDoesNotExist()
        compose.onNodeWithContentDescription("Call 06 1234 5678").assertExists()
    }

    @Test
    fun conversationAndInboxNameContacts() {
        show {
            ConversationScreen(UiFixtures.conversation(contacts = UiFixtures.CONTACTS), onBack = {}, onCall = {}, onText = {}, onSend = {}, onAction = { _, _ -> })
        }
        compose.onNodeWithText("Anna de Vries").assertExists()
        compose.onNodeWithText("06 1234 5678 · Mobile").assertExists()
        assertEquals(
            "Anna de Vries",
            UiFixtures.inbox(contacts = UiFixtures.CONTACTS).rows.single { it.peer == UiFixtures.FRIEND }.title,
        )
    }

    @Test
    fun newMessagePicksAContact() {
        var picks = 0
        show {
            NewMessageScreen(
                UiFixtures.newMessage(to = "06 1234 5678", toName = "Anna de Vries"),
                onBack = {}, onTo = {}, onText = {}, onSend = {}, onPickContact = { picks++ },
            )
        }
        compose.onNodeWithText("Anna de Vries · Mobile").assertExists()
        compose.onNodeWithContentDescription("Pick a contact").performClick()
        assertEquals(1, picks)
    }

    @Test
    fun inboxRowsOpenTheirConversation() {
        val opened = mutableListOf<String>()
        var newTaps = 0
        // Design B: New message is the round glass button in the nav row, not a floating button.
        show {
            Column {
                LinkSearchBar(UiFixtures.search(active = false), {}, {}, {}, onNewMessage = { newTaps++ })
                MessagesScreen(UiFixtures.inbox(), onOpen = { opened += it.peer }, onRefresh = {})
            }
        }
        compose.onNodeWithText("Odido").performClick()
        compose.onNodeWithContentDescription(NEW_MESSAGE).performClick()
        assertEquals(listOf("Odido"), opened)
        assertEquals(1, newTaps)
        compose.onNodeWithContentDescription("1 unread message").assertExists()
    }

    // ---- contacts design (docs/design/contacts) ---------------------------------------------------

    @Composable
    private fun Contacts(
        state: ContactsUiState,
        opened: MutableList<Long> = mutableListOf(),
        events: MutableList<String> = mutableListOf(),
    ) {
        ContactsScreen(
            state,
            onOpenContact = { opened += it.id },
            onAllowContacts = { events += "allow" },
            onNotNow = { events += "not now" },
            onLineBanner = { events += "banner" },
        )
    }

    @Composable
    private fun Favourites(
        state: FavouritesUiState,
        menus: MutableList<String> = mutableListOf(),
        events: MutableList<String> = mutableListOf(),
        favourites: MutableList<String> = mutableListOf(),
    ) {
        FavouritesRow(
            state,
            onOpen = { favourites += it.number },
            onMenu = { menus += it.number },
            onEdit = { events += "edit" },
            onAdd = { events += "add" },
        )
    }

    @Test
    fun aFavouriteOpensItsPageOnTapAndItsSheetOnLongPress() {
        val menus = mutableListOf<String>()
        val opened = mutableListOf<Long>()
        val events = mutableListOf<String>()
        val favourites = mutableListOf<String>()
        show {
            Column {
                Favourites(UiFixtures.favourites(), menus, events, favourites)
                Contacts(UiFixtures.contacts(), opened, events)
            }
        }
        compose.onNodeWithText("Bram").performClick()
        compose.onNodeWithText("Bram").performTouchInput { longClick() }
        compose.onNodeWithText("Bram Jansen").performClick()
        compose.onNodeWithText("Edit").performClick()
        // A tap opens the page; calling is never a single tap on a tile.
        assertEquals(listOf("+31612884410"), favourites)
        assertEquals(listOf("+31612884410"), menus)
        assertEquals(listOf(3L), opened)
        assertEquals(listOf("edit"), events)
    }

    @Test
    fun theSearchBarOpensSearchSettingsAndLink() {
        val events = mutableListOf<String>()
        val bars = nl.digitalpals.link.domain.StatusRules.Bars(2, "4G", noService = false, dim = false)
        show {
            LinkSearchBar(
                UiFixtures.search(active = false),
                onActivate = { events += "search" },
                onQuery = {},
                onClose = {},
                signal = { SignalChip(bars) { events += "link" } },
                onSettings = { events += "settings" },
            )
        }
        compose.onNodeWithContentDescription(SEARCH_ALL).performClick()
        compose.onNodeWithContentDescription("Pixel signal: 2 of 4 bars, 4G").assertHasClickAction().performClick()
        compose.onNodeWithContentDescription("Settings").performClick()
        assertEquals(listOf("search", "link", "settings"), events)
    }

    @Test
    fun searchResultsOpenAndCall() {
        val called = mutableListOf<String>()
        val events = mutableListOf<String>()
        show {
            Column {
                LinkSearchBar(UiFixtures.search("huis"), onActivate = {}, onQuery = {}, onClose = { events += "close" })
                SearchResults(UiFixtures.search("huis"), onOpen = { events += "open:${it.number}" }, onCall = { called += it.number })
            }
        }
        // The doctor is a favourite, so the result sits under Favourites.
        compose.onNodeWithText("Favourites").assertExists()
        compose.onNodeWithContentDescription("Call Huisarts Jansen").performClick()
        compose.onAllNodesWithText("Huisarts Jansen").onFirst().performClick()
        compose.onNodeWithContentDescription("Close search").performClick()
        assertEquals(listOf("+31201234567"), called)
        assertEquals(listOf("open:+31201234567", "close"), events)
    }

    @Test
    fun theSearchAlsoFindsCallsAndTexts() {
        val calls = mutableListOf<String>()
        val texts = mutableListOf<String>()
        show {
            SearchResults(
                UiFixtures.search("vries"), onOpen = {}, onCall = {},
                onOpenCall = { calls += it.callId }, onOpenText = { texts += it.peer },
            )
        }
        compose.onNodeWithText("Calls").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Texts").performScrollTo().assertIsDisplayed()
        compose.onAllNodes(hasClickAction() and hasText("Anna de Vries", substring = true)).assertCountEquals(
            UiFixtures.search("vries").let { it.people.size + it.calls.size + it.texts.size },
        )
        compose.onNodeWithText("Texts").performScrollTo()
        compose.onAllNodes(hasClickAction() and hasText("Anna de Vries", substring = true)).onLast().performClick()
        assertEquals(listOf(UiFixtures.FRIEND), texts)
    }

    @Test
    fun withoutContactsTheCardAsksOnceThenAHint() {
        val events = mutableListOf<String>()
        show {
            Column {
                LinkSearchBar(UiFixtures.search(active = false, allowed = false), onActivate = {}, onQuery = {}, onClose = {})
                Favourites(UiFixtures.favourites(allowed = false))
                Contacts(UiFixtures.contacts(allowed = false), events = events)
            }
        }
        compose.onNodeWithContentDescription(SEARCH_NUMBERS).assertExists()
        compose.onNodeWithText("06 1234 5678").assertExists()
        compose.onNodeWithText("Not now").performClick()
        compose.onNodeWithText("Allow").performClick()
        assertEquals(listOf("not now", "allow"), events)
    }

    @Test
    fun theHintAfterNotNowStillAllows() {
        val events = mutableListOf<String>()
        show { Contacts(UiFixtures.contacts(allowed = false, dismissed = true), events = events) }
        compose.onNodeWithText("Show your contacts here").assertDoesNotExist()
        compose.onNodeWithText("Allow").performClick()
        assertEquals(listOf("allow"), events)
    }

    @Test
    fun offlineFavouritesStillOpenButEditIsOff() {
        val favourites = mutableListOf<String>()
        val events = mutableListOf<String>()
        show {
            Column {
                Favourites(UiFixtures.favourites(canEdit = false), events = events, favourites = favourites)
                Contacts(UiFixtures.contacts(line = LineStatus.OFFLINE), events = events)
            }
        }
        compose.onNodeWithText("Edit").assertIsNotEnabled()
        compose.onNodeWithText("Can't reach the Link server").assertExists()
        // Offline there is no Add tile.
        compose.onNodeWithText("Add").assertDoesNotExist()
        // The page opens offline too (favourites are cached, and calling from it works).
        compose.onNodeWithText("Bram").performClick()
        assertEquals(listOf("+31612884410"), favourites)
        compose.onNodeWithText("Can't reach the Link server. At home on Wi-Fi, or Tailscale on?").performClick()
        assertEquals(listOf("banner"), events)
    }

    @Test
    fun noFavouritesAndNoContacts() {
        show {
            Column {
                Favourites(UiFixtures.favourites(favourites = emptyList()))
                Contacts(UiFixtures.contacts(book = nl.digitalpals.link.domain.ContactIndex.EMPTY))
            }
        }
        compose.onNodeWithText("Star a number to keep it here").assertExists()
        compose.onNodeWithText("No contacts with a phone number").assertExists()
    }

    @Test
    fun theUnfoldedGridHasAnAddTile() {
        val events = mutableListOf<String>()
        show { Favourites(UiFixtures.favourites(twoPane = true), events = events) }
        compose.onNodeWithText("Add").performClick()
        assertEquals(listOf("add"), events)
    }

    @Test
    fun thePersonPageActsOnTheDefaultNumberAndEachNumber() {
        val calls = mutableListOf<String>()
        val texts = mutableListOf<String>()
        val stars = mutableListOf<String>()
        var copied = 0
        var edited = 0
        show {
            PersonScreen(
                UiFixtures.person(), onCall = { calls += it }, onMessage = { texts += it }, onFavourite = { stars += it },
                onBack = {}, onCopyNumber = { copied++ }, onEditContact = { edited++ },
            )
        }
        compose.onNodeWithText("Call").performClick()
        compose.onNodeWithText("Message").performClick()
        // Design B: the star sits in the nav row (the tiles are Call, Message and More).
        compose.onNode(hasContentDescription("Add to favourites") or hasContentDescription("Remove from favourites")).performClick()
        compose.onNodeWithContentDescription("Call 010 765 4321").performClick()
        compose.onNodeWithContentDescription("Remove 010 765 4321 from favourites").performClick()
        assertEquals(listOf("+31612345678", "+31107654321"), calls)
        assertEquals(listOf("+31612345678"), texts)
        assertEquals(listOf("+31612345678", "+31107654321"), stars)
        compose.onNodeWithContentDescription("More options").performClick()
        compose.onNodeWithText("Edit in Contacts").performClick()
        compose.onNodeWithContentDescription("More options").performClick()
        compose.onNodeWithText("Copy number").performClick()
        assertEquals(1, edited)
        assertEquals(1, copied)
        compose.onNodeWithText("Not in your contacts").assertDoesNotExist()
    }

    @Test
    fun aStrangersPageOffersToSaveTheNumberButNeverEditsContacts() {
        var created = 0
        var added = 0
        show {
            PersonScreen(
                UiFixtures.person(contactId = null, number = "+31687654321"), {}, {}, {},
                onBack = {}, onCreateContact = { created++ }, onAddToExisting = { added++ },
            )
        }
        compose.onNodeWithText("Create contact").performClick()
        compose.onNodeWithText("Add to existing").performClick()
        assertEquals(1, created)
        assertEquals(1, added)
        compose.onNodeWithContentDescription("More options").performClick()
        compose.onNodeWithText("Edit in Contacts").assertDoesNotExist()
    }

    @Test
    fun aNumberLinkCantCallGoesToThePhoneApp() {
        var handed = 0
        val calls = mutableListOf<String>()
        show { PersonScreen(UiFixtures.person(contactId = 8), onCall = { calls += it }, {}, {}, onBack = {}, onUsePhoneApp = { handed++ }) }
        compose.onNodeWithText("Only Dutch numbers are supported.").assertExists()
        compose.onNodeWithText("Call").performClick()
        compose.onNodeWithText("Use phone app").performScrollTo().performClick()
        assertEquals(emptyList<String>(), calls)
        assertEquals(1, handed)
    }

    @Test
    fun keypadSuggestionsFillInOrCall() {
        val picked = mutableListOf<String>()
        val called = mutableListOf<String>()
        show {
            KeypadScreen(
                UiFixtures.keypad("0612", suggestions = true), onKey = {}, onBackspace = {}, onClear = {}, onCall = {}, onUsePhoneApp = {},
                onSuggestion = { picked += it.number }, onCallSuggestion = { called += it.number },
            )
        }
        compose.onNodeWithText("Anna de Vries").performClick()
        compose.onNodeWithContentDescription("Call Bram Jansen").performClick()
        assertEquals(listOf("+31612345678"), picked)
        assertEquals(listOf("+31612884410"), called)
    }

    @Test
    fun aCompleteNumberGetsMessageAddContactAndFavourite() {
        val taps = mutableListOf<String>()
        show {
            KeypadScreen(
                UiFixtures.keypad("0687654321"), onKey = {}, onBackspace = {}, onClear = {}, onCall = {}, onUsePhoneApp = {},
                onMessage = { taps += "message" }, onAddContact = { taps += "contact" }, onFavourite = { taps += "favourite" },
            )
        }
        compose.onNodeWithText("Message").performClick()
        compose.onNodeWithText("Add contact").performClick()
        compose.onNodeWithContentDescription("Add to favourites").performClick()
        assertEquals(listOf("message", "contact", "favourite"), taps)
        assertEquals("+31687654321", keypadChipsNumber("06 8765 4321"))
        assertNull(keypadChipsNumber("0687"))
        assertNull(keypadChipsNumber("1233"))
        assertNull(keypadChipsNumber("112"))
    }

    @Test
    fun anEmptyKeypadSaysHoldOneForVoicemail() {
        show {
            KeypadScreen(UiFixtures.keypad(""), onKey = {}, onBackspace = {}, onClear = {}, onCall = {}, onUsePhoneApp = {}, onVoicemail = {})
        }
        compose.onNodeWithText("Hold 1 for voicemail").assertExists()
    }

    @Test
    fun aFoldedRecentsRowCountsAndListsItsCalls() {
        show { Recents(UiFixtures.recents(expandedId = "c-2104a", contacts = UiFixtures.BOOK, history = UiFixtures.FOLDED_HISTORY)) }
        compose.onNodeWithText("Anna de Vries (2)").assertExists()
        compose.onNodeWithText("21:04 · rang 24 s · the caller hung up").assertExists()
        compose.onNodeWithText("21:02 · rang 30 s · nobody answered").assertExists()
    }

    @Test
    fun theCallsHeaderSitsAboveTheChips() {
        val events = mutableListOf<String>()
        show {
            RecentsScreen(
                UiFixtures.recents(), {}, {}, {}, {},
                header = { Favourites(UiFixtures.favourites(), events = events) },
            )
        }
        compose.onNodeWithText("Favourites").assertIsDisplayed()
        compose.onNodeWithText("All").assertIsDisplayed()
        compose.onNodeWithText("Missed 2").assertIsDisplayed()
        compose.onNodeWithText("Edit").performClick()
        assertEquals(listOf("edit"), events)
    }

    @Test
    fun recentsSearchFindsByNameOrNumber() {
        val found = UiFixtures.search("0698", allowed = true)
        assertEquals(listOf("+31698765432"), found.calls.mapNotNull { it.callBack }.distinct())
        show { SearchResults(found, onOpen = {}, onCall = {}) }
        compose.onNodeWithText("Calls").assertExists()
        compose.onAllNodesWithText("06 9876 5432").onFirst().assertExists()
        compose.onAllNodesWithText("Huisarts Jansen").assertCountEquals(0)
    }

    @Test
    fun messagesLongPressIsForNumbersOnly() {
        val pressed = mutableListOf<String>()
        show { MessagesScreen(UiFixtures.inbox(contacts = UiFixtures.BOOK), onOpen = {}, onRefresh = {}, onLongPress = { pressed += it.peer }) }
        compose.onNodeWithText("Anna de Vries").performTouchInput { longClick() }
        compose.onNodeWithText("Odido").performTouchInput { longClick() }
        assertEquals(listOf(UiFixtures.FRIEND), pressed)
    }

    @Test
    fun messagesSearchFiltersByNameOrNumber() {
        assertEquals(listOf(UiFixtures.FRIEND), UiFixtures.search("vries").texts.map { it.peer })
        assertEquals(listOf("+31687654321"), UiFixtures.search("0687", allowed = false).texts.map { it.peer })
        assertEquals(listOf("Odido"), UiFixtures.search("odi").texts.map { it.peer })
        // A blank search leaves the list as it is.
        val rows = UiFixtures.inbox(contacts = UiFixtures.BOOK).rows
        assertEquals(rows, nl.digitalpals.link.domain.SmsRules.search(rows, " "))
    }

    @Test
    fun newMessageSuggestsContactsByNameAndFillsTheNumber() {
        val picked = mutableListOf<String>()
        show {
            NewMessageScreen(
                UiFixtures.newMessage(to = "br", body = "", suggestions = true),
                onBack = {}, onTo = {}, onText = {}, onSend = {}, onPick = { picked += it.number },
            )
        }
        compose.onNodeWithText("06 1288 4410 · Mobile").performClick()
        assertEquals(listOf("+31612884410"), picked)
    }

    @Test
    fun editFavouritesRemovesAndAdds() {
        val removed = mutableListOf<String>()
        var adds = 0
        var closes = 0
        show {
            EditFavouritesScreen(UiFixtures.favourites().favourites, onClose = { closes++ }, onMove = { _, _ -> }, onRemove = { removed += it }, onAdd = { adds++ })
        }
        compose.onNodeWithContentDescription("Remove Bram from favourites").performClick()
        compose.onNodeWithText("Add favourite").performClick()
        compose.onNodeWithText("Done").performClick()
        assertEquals(listOf("+31612884410"), removed)
        assertEquals(1, adds)
        assertEquals(1, closes)
    }

    @Test
    fun addFavouriteStarsANumber() {
        val starred = mutableListOf<String>()
        show { AddFavouriteScreen(UiFixtures.addFavourite("brenda"), onBack = {}, onQuery = {}, onStar = { starred += it.number }) }
        compose.onNodeWithContentDescription("Add Brenda Kok to favourites").performClick()
        assertEquals(listOf("+31655443322"), starred)
    }

    @Test
    fun theFavouriteSheetOffersItsActions() {
        val taps = mutableListOf<String>()
        val tile = UiFixtures.favourites().favourites.first()
        show {
            FavouriteSheet(
                tile, "Anna", canEdit = false,
                onCall = { taps += "call" }, onMessage = { taps += "message" }, onOpen = { taps += "open" },
                onEdit = { taps += "edit" }, onRemove = { taps += "remove" },
            )
        }
        compose.onNodeWithText("Call").performClick()
        compose.onNodeWithText("Send message").performClick()
        compose.onNodeWithText("Open Anna's page").performClick()
        // Offline: editing needs the Link server.
        compose.onNodeWithText("Edit favourites").performClick()
        compose.onNodeWithText("Remove from favourites").performClick()
        assertEquals(listOf("call", "message", "open"), taps)
        compose.onNodeWithText("Can't reach the Link server: favourites can't change now.").assertExists()
    }

    @Test
    fun aSendersNameCantBeStarredButCanBeCopied() {
        val taps = mutableListOf<String>()
        show { NumberSheet("Odido", null, AvatarSpec("O", -1), starrable = false, starred = false, canEdit = true, { taps += "star" }, { taps += "copy" }) }
        compose.onNodeWithText("Add to favourites").assertDoesNotExist()
        compose.onNodeWithText("Copy number").performClick()
        assertEquals(listOf("copy"), taps)
    }

    @Test
    fun unfoldedTheTabBarHasDialTheTabsAndSettings() {
        // Design B replaces the rail: the tab bar and the keypad orb under the left pane, This phone
        // as the round button at the top of the tab, as on the cover screen.
        var dials = 0
        var thisPhone = 0
        var tab: HomeTab? = null
        show {
            HomeScreen(
                tab = HomeTab.CONTACTS,
                twoPane = true,
                unseenMissed = 0,
                onTab = { tab = it },
                keypad = { Keypad(UiFixtures.keypad("")) },
                calls = {},
                onDial = { dials++ },
                searchBar = { LinkSearchBar(UiFixtures.search(active = false), {}, {}, {}, onSettings = { thisPhone++ }) },
            )
        }
        compose.onNodeWithText("Keypad").assertDoesNotExist()
        compose.onNodeWithContentDescription("Dial").performClick()
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithText("Messages").performClick()
        assertEquals(1, dials)
        assertEquals(1, thisPhone)
        assertEquals(HomeTab.MESSAGES, tab)
        // Nothing open: the keypad is the right pane.
        compose.onNodeWithContentDescription("Pick a contact").assertDoesNotExist()
        compose.onNodeWithContentDescription("1").assertExists()
    }

    @Test
    fun unfoldedTheLinkTabShowsStatusOnTheRight() {
        show {
            HomeScreen(
                tab = HomeTab.LINK,
                twoPane = true,
                unseenMissed = 0,
                onTab = {},
                keypad = { Keypad(UiFixtures.keypad("")) },
                calls = {},
                link = { Text("Link tab") },
                linkPane = { Text("Status details") },
            )
        }
        compose.onNodeWithText("Link tab").assertIsDisplayed()
        compose.onNodeWithText("Status details").assertIsDisplayed()
        compose.onNodeWithContentDescription("1").assertDoesNotExist()
    }

    @Test
    fun whatIsOpenCoversTheTabsOnTheCoverScreen() {
        show {
            HomeScreen(
                tab = HomeTab.CALLS,
                twoPane = false,
                unseenMissed = 0,
                onTab = {},
                keypad = {},
                calls = {},
                detail = { ThisPhoneScreen(UiFixtures.thisPhone(), {}, {}, {}, {}, {}, onBack = {}) },
                notice = "Favourites hold up to 24 numbers.",
            )
        }
        compose.onNodeWithText("Check connection").assertExists()
        compose.onNodeWithText("Messages").assertDoesNotExist()
        compose.onNodeWithContentDescription("Dial").assertDoesNotExist()
        compose.onNodeWithContentDescription("Back").assertExists()
        compose.onNodeWithText("Favourites hold up to 24 numbers.").assertExists()
    }

    @Test
    fun settingsOnTheCoverHideTheTabAndSearchOnlyTheDirectory() {
        var query by mutableStateOf("")
        var opened: Opened? = null
        var dismissed = false
        show {
            HomeScreen(
                tab = HomeTab.MESSAGES, twoPane = false, unseenMissed = 0, onTab = {}, keypad = {}, calls = {},
                messages = { Text("The conversations") },
                detail = {
                    SettingsDirectory(UiFixtures.thisPhone(), UiFixtures.ai(), { opened = it }, { dismissed = true },
                        query = query, onQuery = { query = it }, whatsapp = true)
                },
            )
        }
        compose.onNodeWithText("The conversations").assertDoesNotExist()
        compose.onNodeWithText("Search settings").performClick()
        compose.onNode(hasSetTextAction()).performTextInput("server")
        compose.onNodeWithText("Connection").assertExists()
        compose.onNodeWithText("Link server").assertExists()
        compose.onNodeWithText("Pixel Gateway").assertDoesNotExist()
        compose.onNode(hasSetTextAction()).performTextInput(" address")
        compose.onNodeWithText("Link server").assertDoesNotExist()
        compose.onNodeWithText("Connection").performClick()
        assertEquals(Opened.Local.CONNECTION, opened)
        query = "whatsapp"
        compose.onNodeWithText("WhatsApp account").assertExists()
        compose.onNodeWithText("App preferences").assertExists()
        query = "SPEÁKER permissions"
        compose.onNodeWithText("Ringing & audio").performClick()
        assertEquals(Opened.Local.RINGING, opened)
        query = "app release"
        compose.onNodeWithText("Link server").assertExists()
        compose.onNodeWithText("App preferences").assertDoesNotExist()
        query = "no such setting"
        compose.onNodeWithText("No settings found").assertExists()
        compose.onNodeWithContentDescription("Back").performClick()
        assertTrue(dismissed)
    }

    // ---- Settings › Gateway (docs/design/gateway-settings) ---------------------------------------

    /** Link's Gateway endpoints for the screens: answers at once unless [hold]. */
    private class ScreenLink(var status: GatewayStatus = UiFixtures.GATEWAY_EMPTY) : GatewayBackend {
        val sent = mutableListOf<String>()
        var hold = false
        val held = mutableListOf<CompletableDeferred<Unit>>()

        private suspend fun <T> answer(what: String, value: () -> T): Dated<T> {
            sent += what
            val v = value()
            if (hold) CompletableDeferred<Unit>().also { held += it }.await()
            return Dated(v, null)
        }

        override suspend fun status() = answer("GET") { status }

        override suspend fun invite() = answer("POST invitation") {
            val expires = Instant.ofEpochMilli(System.currentTimeMillis() / 1000 * 1000 + 300_000).toString()
            status = UiFixtures.GATEWAY_EMPTY.copy(state = GatewayStatus.INVITED, invitationExpiresAt = expires)
            GatewayInvitation(UiFixtures.GATEWAY_INVITATION.invitation, expires)
        }

        override suspend fun confirm(code: String) = answer("POST confirmation $code") { status }

        override suspend fun switches(request: GatewaySwitchesRequest) = answer("PATCH ${LinkJson.encodeToString(GatewaySwitchesRequest.serializer(), request)}") {
            status = status.copy(switches = GatewaySwitches(request.calls ?: status.switches.calls, request.sms ?: status.switches.sms))
            status
        }

        override suspend fun remove() = answer("DELETE") {
            status = UiFixtures.GATEWAY_EMPTY
            status
        }

        override suspend fun management(request: GatewayManagementRequest) =
            answer("PATCH ${LinkJson.encodeToString(GatewayManagementRequest.serializer(), request)}") {
                val m = status.management!!
                val c = request.management
                status = status.copy(management = m.copy(revision = "r${sent.size}", silent = c.silent ?: m.silent, screen = c.screen ?: m.screen, media = c.media ?: m.media))
                status
            }
    }

    private val gatewayScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @After
    fun stopGateway() = gatewayScope.cancel()

    /** The Gateway page as HomeRoute shows it, with Remove's dialog over it; returns the window's activity. */
    private fun showGateway(link: ScreenLink): Pair<GatewayController, () -> Activity> {
        val controller = GatewayController(gatewayScope, { link })
        controller.refresh()
        var activity: Activity? = null
        show {
            activity = LocalContext.current.findActivity()
            val state by controller.state.collectAsState()
            OverlayHost(
                overlay = if (state.removeAsked) {
                    { RemoveGatewayDialog(bothOff = false, onCancel = controller::dismissRemove, onRemove = controller::remove) }
                } else {
                    null
                },
                onDismiss = controller::dismissRemove,
            ) {
                GatewayRoute(controller, UiFixtures.ZONE, ServerAddress.Kind.HOME, paused = false, onLeave = {}, onVpnSettings = {}, onServerAddress = {})
            }
        }
        compose.waitForIdle()
        return controller to { activity!! }
    }

    private fun Activity.flags() = window.attributes.flags

    @Test
    fun theInvitationAndTheCodeKeepTheScreenSecureOnlyWhileTheyShow() {
        val link = ScreenLink()
        val (controller, activity) = showGateway(link)
        val secure = WindowManager.LayoutParams.FLAG_SECURE
        val awake = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        assertEquals(0, activity().flags() and secure)

        compose.onNodeWithText("Add gateway").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Waiting for the Pixel").assertExists()
        assertEquals(secure, activity().flags() and secure)
        assertEquals(awake, activity().flags() and awake)

        // The Pixel claims it: the code shows, still secure.
        link.status = UiFixtures.GATEWAY_CLAIMED.copy(invitationExpiresAt = link.status.invitationExpiresAt)
        controller.refresh()
        compose.waitForIdle()
        compose.onNodeWithText("Is this your Pixel?").assertExists()
        assertEquals(secure, activity().flags() and secure)

        // Not my Pixel cancels it: the code goes, and so do the flags.
        compose.onNodeWithText("Not my Pixel").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("The Pixel wasn't paired").assertExists()
        assertEquals(listOf("GET", "POST invitation", "GET", "DELETE"), link.sent)
        assertEquals(0, activity().flags() and secure)
        assertEquals(0, activity().flags() and awake)
    }

    @Test
    fun theInvitationShowsAsTheCodeItHoldsAndAsTextOnlyOnRequest() {
        val link = ScreenLink()
        val (_, activity) = showGateway(link)
        compose.onNodeWithText("Add gateway").performClick()
        compose.waitForIdle()
        val invitation = UiFixtures.GATEWAY_INVITATION.invitation
        val code = checkNotNull(InvitationQr.encode(invitation))
        val node = compose.onNodeWithTag(INVITATION_QR_TAG)
        node.assertIsDisplayed()
        node.assertContentDescriptionEquals("QR code of the invitation, for Scan the code in Link Gateway on the Pixel")
        // The pixels on screen are the encoder's modules exactly, and read back as the invitation.
        val drawn = DrawnCode.pixels(activity().window.decorView, node.fetchSemanticsNode().boundsInWindow)
        assertEquals(invitation, DrawnCode.check(drawn, code))
        // At least 240 dp wide (xhdpi: 2 px a dp).
        assertTrue(drawn.width >= 480)
        assertEquals(WindowManager.LayoutParams.FLAG_SECURE, activity().flags() and WindowManager.LayoutParams.FLAG_SECURE)

        // The text waits behind Show as text, and goes again with Hide the text.
        val row1 = compose.onNode(
            SemanticsMatcher("invitation row 1") {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()?.startsWith("row 1: open brace") == true
            },
        )
        row1.assertDoesNotExist()
        compose.onNodeWithText("Show as text").performClick()
        compose.waitForIdle()
        row1.assertExists()
        compose.onNodeWithTag(INVITATION_QR_TAG).assertExists()
        compose.onNodeWithText("Hide the text").performClick()
        compose.waitForIdle()
        row1.assertDoesNotExist()
        assertEquals(listOf("GET", "POST invitation"), link.sent)
    }

    @Test
    fun theInvitationCantBeSelectedCopiedOrLongPressed() {
        val link = ScreenLink()
        val (_, activity) = showGateway(link)
        compose.onNodeWithText("Add gateway").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Show as text").performClick()
        compose.waitForIdle()
        // Each row reads character by character, and is the only way the text reaches TalkBack.
        val row1 = compose.onNode(
            SemanticsMatcher("invitation row 1") {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()?.startsWith("row 1: open brace, quote, v, e") == true
            },
        )
        row1.assertExists()
        // No selection, copy, cut or long-press menu anywhere on the page.
        for (action in listOf(SemanticsActions.CopyText, SemanticsActions.CutText, SemanticsActions.SetSelection, SemanticsActions.OnLongClick)) {
            compose.onAllNodes(SemanticsMatcher.keyIsDefined(action), useUnmergedTree = true).assertCountEquals(0)
        }
        row1.performTouchInput { longClick() }
        compose.waitForIdle()
        val clipboard = activity().getSystemService(android.content.ClipboardManager::class.java)
        assertFalse(clipboard.hasPrimaryClip())
        compose.onNodeWithText("Waiting for the Pixel").assertExists()
        assertEquals(listOf("GET", "POST invitation"), link.sent)
    }

    @Test
    fun confirmIsNeverFocusedFirstAndSendsTheCodeShown() {
        val link = ScreenLink(UiFixtures.GATEWAY_CLAIMED.copy(invitationExpiresAt = Instant.ofEpochMilli(System.currentTimeMillis() + 200_000).toString()))
        showGateway(link)
        compose.onNodeWithContentDescription("3 f 9 a, 0 c 4 7, b 2 e 8, 1 d 6 5").assertExists()
        compose.onAllNodes(isFocused()).assertCountEquals(0)
        compose.onNode(hasText("Confirm") and hasClickAction()).assertIsNotFocused().performClick()
        compose.waitForIdle()
        assertEquals(listOf("GET", "POST confirmation 3f9a0c47b2e81d65"), link.sent)
    }

    @Test
    fun aSwitchTapSendsOnePatchWithItsOwnField() {
        val link = ScreenLink(UiFixtures.GATEWAY_PAIRED.copy(switches = GatewaySwitches(calls = false, sms = true)))
        val (controller, _) = showGateway(link)
        link.hold = true
        val calls = compose.onNode(isToggleable() and hasText("Calls"))
        calls.assertIsOff().performClick()
        compose.waitForIdle()
        // While its PATCH runs the switch shows the new place and can't be tapped.
        calls.assertIsOn().assertIsNotEnabled()
        calls.performClick()
        compose.waitForIdle()
        assertEquals(listOf("GET", "PATCH {\"calls\":true}"), link.sent)
        link.held.removeAt(0).complete(Unit)
        compose.waitForIdle()
        calls.assertIsOn().assertIsEnabled()
        assertTrue(controller.state.value.status!!.switches.calls)
        compose.onNodeWithText("Calls are on. They work after the Pixel's next report, in about 10 seconds.").assertExists()
    }

    @Test
    fun thisPixelSendsOneSettingWithItsRevisionAndHidesOnAnOlderLink() {
        val link = ScreenLink(UiFixtures.gatewayManaged())
        val (controller, _) = showGateway(link)
        val silence = compose.onNode(isToggleable() and hasText("Silence this Pixel"))
        silence.performScrollTo().assertIsOn()
        compose.onNodeWithText("On the Pixel now").assertExists()
        // Reduce screen wakes was changed on the Pixel by hand: Apply again offers to put it back.
        compose.onNodeWithText("Changed on the Pixel by hand").assertExists()
        compose.onNodeWithText("Puts back what was changed on the Pixel by hand").assertExists()

        link.hold = true
        val media = compose.onNode(isToggleable() and hasText("Mute media"))
        media.performScrollTo().assertIsOff().performClick()
        compose.waitForIdle()
        // While it is on its way: the new place, spinning; nothing else in the group can change.
        media.assertIsOn().assertIsNotEnabled()
        silence.assertIsNotEnabled()
        silence.performClick()
        compose.onNodeWithText("Apply again").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(listOf("GET", "PATCH {\"management\":{\"revision\":\"0123456789abcdef\",\"media\":true}}"), link.sent)
        link.held.removeAt(0).complete(Unit)
        compose.waitForIdle()
        media.assertIsOn().assertIsEnabled()
        assertTrue(controller.state.value.management!!.media)
        // Link's revision moved on, and the Pixel hasn't reported it yet.
        compose.onAllNodesWithText("Waiting for the Pixel…").assertCountEquals(3)

        link.hold = false
        compose.onNodeWithText("Apply again").assertDoesNotExist()
        compose.onNodeWithText("Restore previous settings").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(
            "PATCH {\"management\":{\"revision\":\"r2\",\"silent\":false,\"screen\":false,\"media\":false}}",
            link.sent.last(),
        )
        compose.onNodeWithText("Restoring the Pixel's own settings.").assertExists()
        silence.assertIsOff()

        // An older Link sends no `management`: the group and its health go.
        link.status = UiFixtures.GATEWAY_PAIRED
        controller.refresh()
        compose.waitForIdle()
        compose.onNodeWithText("This Pixel").assertDoesNotExist()
        compose.onNodeWithText("Pixel health").assertDoesNotExist()
        compose.onNodeWithText("Silence this Pixel").assertDoesNotExist()
    }

    @Test
    fun removeGatewayAsksFirst() {
        val link = ScreenLink(UiFixtures.GATEWAY_PAIRED)
        showGateway(link)
        compose.onNodeWithText(REMOVE_PIXEL).performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Remove the Gateway?").assertExists()
        assertEquals(listOf("GET"), link.sent)
        compose.onNodeWithText("Cancel").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Remove the Gateway?").assertDoesNotExist()
        assertEquals(listOf("GET"), link.sent)

        compose.onNodeWithText(REMOVE_PIXEL).performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Remove").performClick()
        compose.waitForIdle()
        assertEquals(listOf("GET", "DELETE"), link.sent)
        compose.onNodeWithText("No gateway yet").assertExists()
        compose.onNodeWithText("Gateway removed.").assertExists()
    }

    @Test
    fun thePairedGatewayPageIsHeadedLinkGatewayForTalkBack() {
        showGateway(ScreenLink(UiFixtures.GATEWAY_PAIRED))
        // The scope chip and the paired device title both say Pixel.
        compose.onAllNodesWithText("Pixel").assertCountEquals(2)
        compose.onNode(hasContentDescription("Link Gateway") and isHeading()).assertExists()
    }

    @Test
    fun theGatewayRowHidesOnAnOlderLink() {
        val events = mutableListOf<String>()
        var state by mutableStateOf(linkTab(gateway = GatewayState(notFound = true)))
        show {
            SettingsDirectory(UiFixtures.thisPhone(), UiFixtures.ai(), { events += it.toString() }, {}, gateway = state.gateway != null)
        }
        compose.onNodeWithText("Pixel Gateway").assertDoesNotExist()
        state = linkTab(gateway = UiFixtures.gateway(UiFixtures.GATEWAY_EMPTY))
        compose.waitForIdle()
        compose.onNodeWithText("Pixel Gateway").performScrollTo().assertExists().performClick()
        assertEquals(listOf(Opened.Gateway.toString()), events)
    }

    // ---- quiet hours (docs/server-settings.md, section A) -----------------------------------------

    @Test
    fun theDirectoryOpensSharedSettingsWithoutGoingThroughServer() {
        val events = mutableListOf<Opened>()
        var shared by mutableStateOf(UiFixtures.quietHours(null))
        show { SettingsDirectory(UiFixtures.thisPhone(), shared, { events += it }, {}) }
        // Not loaded yet, or an older Link (404): no row.
        compose.onNodeWithText("Quiet hours").assertDoesNotExist()
        shared = UiFixtures.quietHours(UiFixtures.SETTINGS_SCHEDULED)
        compose.waitForIdle()
        compose.onNodeWithText(nl.digitalpals.link.domain.QuietHoursRules.summary(shared.shown!!)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Quiet hours").performClick()
        compose.onNodeWithText("Assistant").performScrollTo().performClick()
        compose.onNodeWithText("Transcripts").performScrollTo().performClick()
        assertEquals(listOf(Opened.QuietHours, Opened.Assistant, Opened.Transcripts), events)
        compose.onNodeWithText(SHARED_CHIP).assertDoesNotExist()
    }

    @Test
    fun quietHoursSendTheChoiceAndShowTimesOnlyWhenScheduled() {
        val modes = mutableListOf<String>()
        val picked = mutableListOf<QuietTime>()
        var state by mutableStateOf(UiFixtures.quietHours(UiFixtures.SETTINGS_DEFAULT))
        show { QuietHoursScreen(state, onBack = {}, onMode = { modes += it }, onPickTime = { picked += it }) }
        compose.onNodeWithText("Off").assertIsSelected()
        compose.onNodeWithText("From").assertDoesNotExist()
        compose.onNodeWithText(
            "Only Favourites can ring through if you allow it. Other calls go to the assistant or voicemail. " +
                "The assistant's messages wait in Recents without a notification. Texts still arrive.",
        ).assertExists()
        compose.onNodeWithText("On").performClick()
        compose.onNodeWithText("Scheduled").performClick()
        // The choice already made sends nothing.
        compose.onNodeWithText("Off").performClick()
        assertEquals(listOf(QuietHours.ON, QuietHours.SCHEDULED), modes)

        state = UiFixtures.quietHours(UiFixtures.SETTINGS_SCHEDULED)
        compose.waitForIdle()
        compose.onNodeWithText("On until 07:00").assertExists()
        compose.onNodeWithText("22:30").assertExists()
        compose.onNodeWithText("From").performClick()
        compose.onNodeWithText("Until").performClick()
        assertEquals(listOf(QuietTime.FROM, QuietTime.UNTIL), picked)
    }

    @Test
    fun quietHoursRestWhileAChangeIsSentAndShowErrors() {
        val modes = mutableListOf<String>()
        var state by mutableStateOf(UiFixtures.quietHours(UiFixtures.SETTINGS_DEFAULT, sending = QuietHoursPatch(mode = QuietHours.ON)))
        show { QuietHoursScreen(state, onBack = {}, onMode = { modes += it }, onPickTime = {}) }
        // The choice shows as made, the controls rest, and the status is Link's until it answers.
        compose.onNodeWithText("On").assertIsSelected().assertIsNotEnabled()
        compose.onNodeWithText("Scheduled").assertIsNotEnabled().performClick()
        compose.onNodeWithContentDescription("Saving").assertExists()
        compose.onNodeWithText("On now").assertDoesNotExist()
        assertTrue(modes.isEmpty())

        // Link's status stays in place while a change is on its way, so the rows don't move.
        state = UiFixtures.quietHours(UiFixtures.SETTINGS_SCHEDULED, sending = QuietHoursPatch(mode = QuietHours.OFF))
        compose.waitForIdle()
        compose.onNodeWithText("Off").assertIsSelected().assertIsNotEnabled()
        compose.onNodeWithContentDescription("Saving").assertExists()
        val sendingAt = compose.onNodeWithText("Off").fetchSemanticsNode().boundsInRoot.top
        compose.onNodeWithText("On until 07:00").assertExists()
        state = UiFixtures.quietHours(UiFixtures.SETTINGS_SCHEDULED)
        compose.waitForIdle()
        compose.onNodeWithText("On until 07:00").assertExists()
        assertEquals(sendingAt, compose.onNodeWithText("Off").fetchSemanticsNode().boundsInRoot.top)

        state = UiFixtures.quietHours(UiFixtures.SETTINGS_DEFAULT, error = "Changed on another phone. Try again.")
        compose.waitForIdle()
        compose.onNodeWithText("Changed on another phone. Try again.").assertExists()
        compose.onNodeWithText("Off").assertIsSelected().assertIsEnabled()
        compose.onNodeWithContentDescription("Saving").assertDoesNotExist()

        // No answer yet and none before: no controls, a word why.
        state = SettingsState(unreachable = true)
        compose.waitForIdle()
        compose.onNodeWithText("Can't reach Link").assertExists()
        compose.onNodeWithText("Off").assertDoesNotExist()
    }

    @Test
    fun theKeypadsQuietHoursMarkOpensTheScreen() {
        var opened = 0
        var quiet by mutableStateOf(false)
        show {
            KeypadScreen(
                UiFixtures.keypad("", quietHours = quiet), onKey = {}, onBackspace = {}, onClear = {}, onCall = {}, onUsePhoneApp = {},
                onQuietHours = { opened++ },
            )
        }
        compose.onNodeWithText("Mobile · ready").assertExists()
        compose.onNodeWithText("Quiet hours").assertDoesNotExist()
        quiet = true
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Quiet hours on: your phones won't ring").assertHasClickAction().performClick()
        assertEquals(1, opened)
        compose.onNodeWithText("Mobile · ready").assertExists()
    }

    @Test
    fun theTimePickerSetsA24HourTime() {
        val set = mutableListOf<String>()
        var cancelled = 0
        show { QuietTimeDialog(QuietTime.UNTIL, "07:00", onCancel = { cancelled++ }, onSet = { set += it }) }
        compose.onNodeWithText("Until").assertExists()
        compose.onNodeWithText("Set").performClick()
        compose.onNodeWithText("Cancel").performClick()
        assertEquals(listOf("07:00"), set)
        assertEquals(1, cancelled)
    }

    // ---- phones (docs/server-settings.md, section B) ----------------------------------------------

    private class FakeGate(var lock: Boolean = true, var answer: GateResult = GateResult.OK) : PhonesGate {
        var asks = 0
        override fun canAsk() = lock
        override fun ask(onResult: (GateResult) -> Unit) {
            asks++
            onResult(answer)
        }
    }

    private class PhonesLink : PhonesBackend {
        var phones = UiFixtures.PHONES
        val sent = mutableListOf<String>()
        override suspend fun list(): Dated<DevicesResponse> {
            sent += "GET"
            return Dated(DevicesResponse(phones), Instant.ofEpochMilli(UiFixtures.PHONES_NOW))
        }
        override suspend fun update(deviceId: String, request: UpdateDeviceRequest): PhoneView {
            sent += "PATCH $deviceId ${LinkJson.encodeToString(UpdateDeviceRequest.serializer(), request)}"
            val p = phones.single { it.deviceId == deviceId }.let { it.copy(enabled = request.enabled ?: it.enabled, name = request.name ?: it.name) }
            phones = phones.map { if (it.deviceId == deviceId) p else it }
            return p
        }
        override suspend fun revoke(deviceId: String) {
            sent += "REVOKE $deviceId"
            phones = phones.filterNot { it.deviceId == deviceId }
        }
        override suspend fun code(request: AppEnrollmentCodeRequest): Dated<EnrollmentCodeResponse> {
            sent += "CODE ${request.deviceName}"
            val expires = Instant.ofEpochMilli(System.currentTimeMillis() / 1000 * 1000 + 600_000).toString()
            return Dated(UiFixtures.ENROLL_CODE.copy(expiresAt = expires), null)
        }
    }

    private val phonesScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @After
    fun stopPhones() = phonesScope.cancel()

    @Test
    fun phonesAsksOnceThenShowsTheList() {
        val gate = FakeGate(answer = GateResult.CANCELLED)
        val link = PhonesLink()
        val controller = PhonesController(phonesScope, { link })
        show { PhonesRoute(controller, gate, UiFixtures.ZONE, onBack = {}) }
        compose.waitForIdle()
        // Asked once on opening; cancelled, nothing is read and the page waits.
        assertEquals(1, gate.asks)
        assertTrue(link.sent.isEmpty())
        compose.onNodeWithText("Confirm it's you").assertIsDisplayed()
        compose.onNodeWithText("iPhone Duo").assertDoesNotExist()
        // Unlock asks again; this time it passes and the list shows.
        gate.answer = GateResult.OK
        compose.onNodeWithText("Unlock").performClick()
        compose.waitForIdle()
        assertEquals(2, gate.asks)
        assertEquals(listOf("GET"), link.sent)
        compose.onNodeWithText("iPhone Duo").assertIsDisplayed()
        compose.onNodeWithText("Galaxy Z Fold8 (this phone)").assertIsDisplayed()
        // The app goes to the background: the list goes.
        controller.lock()
        compose.waitForIdle()
        compose.onNodeWithText("iPhone Duo").assertDoesNotExist()
        compose.onNodeWithText("Confirm it's you").assertIsDisplayed()
    }

    @Test
    fun leavingManagePhonesIgnoresALateUnlock() {
        var visible by mutableStateOf(true)
        lateinit var answer: (GateResult) -> Unit
        val gate = object : PhonesGate {
            override fun canAsk() = true
            override fun ask(onResult: (GateResult) -> Unit) { answer = onResult }
        }
        val link = PhonesLink()
        val controller = PhonesController(phonesScope, { link })
        show { if (visible) PhonesRoute(controller, gate, UiFixtures.ZONE, onBack = {}) }
        compose.waitForIdle()
        visible = false
        compose.runOnIdle { answer(GateResult.OK) }
        compose.waitForIdle()
        assertTrue(link.sent.isEmpty())
        assertEquals(false, controller.state.value.unlocked)
    }

    @Test
    fun phonesFailClosedWithoutAScreenLock() {
        val gate = FakeGate(lock = false)
        val link = PhonesLink()
        val controller = PhonesController(phonesScope, { link })
        show { PhonesRoute(controller, gate, UiFixtures.ZONE, onBack = {}) }
        compose.waitForIdle()
        assertEquals(0, gate.asks)
        assertTrue(link.sent.isEmpty())
        compose.onNodeWithText("Set a screen lock to manage phones").assertIsDisplayed()
        compose.onNodeWithText("Unlock").assertDoesNotExist()
        // A prompt that says the same also fails closed.
        assertEquals(GateResult.NO_SCREEN_LOCK, BiometricPhonesGate.gateError(android.hardware.biometrics.BiometricPrompt.BIOMETRIC_ERROR_NO_DEVICE_CREDENTIAL))
        assertEquals(GateResult.FAILED, BiometricPhonesGate.gateError(12345))
    }

    @Test
    fun phonesOffersNoSwitchOrRemoveForThisPhone() {
        val enabled = mutableListOf<Pair<String, Boolean>>()
        val removed = mutableListOf<String>()
        var added = 0
        val actions = PhonesActions(enable = { p, on -> enabled += p.name to on }, remove = { removed += it.name }, add = { added++ })
        show { PhonesScreen(UiFixtures.phones(), GateStep.IDLE, UiFixtures.PHONES_NOW, UiFixtures.ZONE, actions) }
        compose.onNodeWithText("iPhone · 0.1.0 (1) · Seen 04:58").assertIsDisplayed()
        compose.onNodeWithText("Disabled · Android · 0.9.0 (9) · Not seen yet").assertIsDisplayed()
        compose.onNodeWithContentDescription("Disable iPhone Duo").assertIsOn().performClick()
        compose.onNodeWithContentDescription("Enable Old Pixel").assertIsOff().performClick()
        compose.onNodeWithContentDescription("Disable Galaxy Z Fold8").assertDoesNotExist()
        assertEquals(listOf("iPhone Duo" to false, "Old Pixel" to true), enabled)
        // This phone's menu has Rename only.
        compose.onNodeWithContentDescription("More for Galaxy Z Fold8").performClick()
        compose.onNodeWithText("Rename").assertIsDisplayed()
        compose.onNodeWithText("Remove").assertDoesNotExist()
        compose.onNodeWithText("Rename").performClick()
        compose.onNodeWithContentDescription("More for Old Pixel").performClick()
        compose.onNodeWithText("Remove").performClick()
        assertEquals(listOf("Old Pixel"), removed)
        compose.onNodeWithText(PhonesRules.THIS_PHONE_NOTE).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Add a phone").performScrollTo().performClick()
        assertEquals(1, added)
    }

    @Test
    fun phonesShowWhyAChangeWasRefused() {
        var state by mutableStateOf(UiFixtures.phones(problem = PhonesRules.problem(PhonesRules.Act.ADD, ApiException(403, "home_lan_only"))))
        show { PhonesScreen(state, GateStep.IDLE, UiFixtures.PHONES_NOW, UiFixtures.ZONE, PhonesActions()) }
        compose.onNodeWithText("Only on home Wi-Fi").assertIsDisplayed()
        state = UiFixtures.phones(problem = PhonesRules.problem(PhonesRules.Act.DISABLE, ApiException(409, "device_self")))
        compose.waitForIdle()
        compose.onNodeWithText("That's this phone").assertIsDisplayed()
        // While a change is on its way, nothing else can be changed.
        state = UiFixtures.phones(busy = UiFixtures.PHONES[0].deviceId)
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Saving").assertIsDisplayed()
        compose.onNodeWithContentDescription("Enable Old Pixel").assertIsNotEnabled()
    }

    @Test
    fun theCodeShowsOnceOnASecureScreenAndReadsBackAsItsLink() {
        val gate = FakeGate()
        val link = PhonesLink()
        val controller = PhonesController(phonesScope, { link })
        var activity: Activity? = null
        show {
            activity = LocalContext.current.findActivity()
            val state by controller.state.collectAsState()
            OverlayHost(
                overlay = if (state.ask == PhoneAsk.Add) {
                    { PhoneNameDialog("Add a phone", PhonesRules.ADD_BODY, "", "Make code", controller::dismissAsk) { controller.makeCode(it) } }
                } else {
                    null
                },
                onDismiss = controller::dismissAsk,
            ) {
                PhonesRoute(controller, gate, UiFixtures.ZONE, onBack = {})
            }
        }
        compose.waitForIdle()
        val secure = WindowManager.LayoutParams.FLAG_SECURE
        assertEquals(0, activity!!.window.attributes.flags and secure)
        compose.onNodeWithText("Add a phone").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Make code").assertIsNotEnabled()
        compose.onNodeWithText("Name").performTextInput("Work iPhone")
        compose.onNodeWithText("Make code").performClick()
        compose.waitForIdle()
        assertEquals(listOf("GET", "CODE Work iPhone"), link.sent)
        compose.onNodeWithText("H3RW-8KXQ-PM4T").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Server address 10.42.0.66").assertExists()
        assertEquals(secure, activity!!.window.attributes.flags and secure)
        // The QR code is the code's own link, exactly.
        val node = compose.onNodeWithTag(ENROLL_QR_TAG)
        val qr = checkNotNull(InvitationQr.encode(UiFixtures.ENROLL_CODE.enrollUri))
        val drawn = DrawnCode.pixels(activity!!.window.decorView, node.fetchSemanticsNode().boundsInWindow)
        assertEquals(UiFixtures.ENROLL_CODE.enrollUri, DrawnCode.check(drawn, qr))
        // Done: the code is gone, and so is the secure flag.
        compose.onNodeWithText("Done").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("H3RW-8KXQ-PM4T").assertDoesNotExist()
        assertNull(controller.state.value.code)
        assertEquals(0, activity!!.window.attributes.flags and secure)
    }

    @Test
    fun theCodeRunsOut() {
        val state = UiFixtures.phones(code = UiFixtures.SHOWN_CODE)
        var now by mutableStateOf(UiFixtures.CODE_NOW)
        show { PhonesScreen(state, GateStep.IDLE, now, UiFixtures.ZONE, PhonesActions()) }
        compose.onNodeWithText("Works until 05:43 · 9 min left").assertIsDisplayed()
        now = UiFixtures.SHOWN_CODE.expiresAtMs
        compose.waitForIdle()
        compose.onNodeWithText("This code has run out").assertIsDisplayed()
        compose.onNodeWithText("H3RW-8KXQ-PM4T").assertDoesNotExist()
    }

    @Test
    fun thePhonesRowOpensPhones() {
        val events = mutableListOf<String>()
        var phones by mutableStateOf(true)
        show { SettingsDirectory(UiFixtures.thisPhone(), UiFixtures.ai(), { if (it == Opened.Phones) events += "phones" }, {}, phones = phones) }
        compose.onNodeWithText("Manage phones").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Asks for your screen lock", useUnmergedTree = true).assertExists()
        assertEquals(listOf("phones"), events)
        // An older Link without Phones: no row.
        phones = false
        compose.waitForIdle()
        compose.onNodeWithText("Manage phones").assertDoesNotExist()
    }

    // ---- battery care (docs/server-settings.md, section B) ----------------------------------------

    @Test
    fun batteryCareSwitchAndLevelSendOnlyWhatChanged() {
        val sent = mutableListOf<BatteryCarePatch>()
        var state by mutableStateOf(UiFixtures.quietHours(UiFixtures.SETTINGS_DEFAULT))
        show { Column { BatteryCareSection(state) { sent += it } } }
        compose.onNodeWithText("Limit charging").assertIsDisplayed()
        compose.onNodeWithText("Charges to 80%, then starts again at 75%").assertIsDisplayed()
        compose.onNodeWithText(BatteryCareRules.WHY).assertIsDisplayed()
        compose.onNodeWithText("Stop charging at").performClick()
        compose.onNodeWithText("90%").performClick()
        compose.onNodeWithText("Limit charging").performClick()
        assertEquals(listOf(BatteryCarePatch(limitPercent = 90), BatteryCarePatch(enabled = false)), sent)
        // On its way: shown as made, the controls rest.
        state = UiFixtures.quietHours(UiFixtures.SETTINGS_DEFAULT).copy(sendingCare = BatteryCarePatch(enabled = false))
        compose.waitForIdle()
        compose.onNodeWithText("Charges to 100%").assertIsDisplayed()
        compose.onNodeWithText("Limit charging").performClick()
        assertEquals(2, sent.size)
        // A refusal shows in the section.
        state = UiFixtures.quietHours(UiFixtures.SETTINGS_DEFAULT).copy(careError = "Link can't use that level.")
        compose.waitForIdle()
        compose.onNodeWithText("Link can't use that level.").assertIsDisplayed()
        // An older Link without the group: nothing shows.
        state = UiFixtures.quietHours(UiFixtures.SETTINGS_DEFAULT.copy(batteryCare = null))
        compose.waitForIdle()
        compose.onNodeWithText("Limit charging").assertDoesNotExist()
    }

    @Test
    fun statusShowsTheBatteryHealthAndLimit() {
        show { StatusScreen(UiFixtures.status(UiFixtures.STATUS_GOOD), UiFixtures.GATEWAY_NOW, UiFixtures.ZONE, onBack = {}) }
        compose.onNodeWithText("Good · 312 cycles · Limited to 80%").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Battery health").assertIsDisplayed()
    }

    // ---- call transcripts (contract 4.14, docs/transcripts.md) ----------------------------------

    @Test
    fun theTranscriptsSwitchSendsOnlyTheSwitch() {
        val sent = mutableListOf<TranscriptsPatch>()
        var state by mutableStateOf(UiFixtures.quietHours(UiFixtures.SETTINGS_DEFAULT))
        show { Column { TranscriptsSection(state) { sent += it } } }
        compose.onNodeWithText("Transcripts").assertIsDisplayed()
        compose.onNodeWithText("Off: calls aren't recorded").assertIsDisplayed()
        compose.onNodeWithText(TranscriptRules.HOW).assertIsDisplayed()
        compose.onNodeWithText("Transcripts").performClick()
        assertEquals(listOf(TranscriptsPatch(enabled = true)), sent)
        // On its way: shown as made, the switch rests.
        state = UiFixtures.quietHours(UiFixtures.SETTINGS_DEFAULT).copy(sendingTranscripts = TranscriptsPatch(enabled = true))
        compose.waitForIdle()
        compose.onNodeWithText("Calls are recorded, transcribed and summarised at home").assertIsDisplayed()
        compose.onNodeWithText("Transcripts").performClick()
        assertEquals(1, sent.size)
        // A refusal shows under it.
        state = UiFixtures.quietHours(UiFixtures.SETTINGS_DEFAULT).copy(transcriptsError = "Changed on another phone. Try again.")
        compose.waitForIdle()
        compose.onNodeWithText("Changed on another phone. Try again.").assertIsDisplayed()
        // An older Link without the group: nothing shows.
        state = UiFixtures.quietHours(UiFixtures.SETTINGS_DEFAULT.copy(transcripts = null))
        compose.waitForIdle()
        compose.onNodeWithText("Transcripts").assertDoesNotExist()
    }

    @Test
    fun recentsMarkTranscriptsAndOpenThem() {
        val opened = mutableListOf<String>()
        show {
            RecentsScreen(
                UiFixtures.recents(expandedId = "c-2051", history = UiFixtures.TRANSCRIPT_HISTORY),
                {}, {}, {}, {},
                onTranscript = { opened += it },
            )
        }
        // Quiet marks: ready on the 20:51 call, transcribing on the 19:30 one; none elsewhere.
        compose.onAllNodesWithContentDescription("Transcript").assertCountEquals(1)
        compose.onAllNodesWithContentDescription("Transcribing…").assertCountEquals(1)
        compose.onNodeWithText("Transcript").performClick()
        assertEquals(listOf("c-2051"), opened)
    }

    @Test
    fun aFailedTranscriptShowsOnlyInTheOpenedRow() {
        val history = UiFixtures.HISTORY.map { if (it.callId == "c-2051") it.copy(transcript = TranscriptState.FAILED) else it }
        val opened = mutableListOf<String>()
        show { RecentsScreen(UiFixtures.recents(expandedId = "c-2051", history = history), {}, {}, {}, {}, onTranscript = { opened += it }) }
        compose.onAllNodesWithContentDescription("Transcript").assertCountEquals(0)
        compose.onNodeWithText("Transcript").performClick()
        assertEquals(listOf("c-2051"), opened)
    }

    @Test
    fun thePersonPageOpensACallsTranscript() {
        val opened = mutableListOf<String>()
        show { PersonScreen(UiFixtures.person(history = UiFixtures.TRANSCRIPT_HISTORY), {}, {}, {}, onBack = {}, onTranscript = { opened += it }) }
        compose.onNodeWithContentDescription("Transcript").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("Transcript").performClick()
        assertEquals(listOf("c-2051"), opened)
    }

    @Test
    fun theDetailShowsTheSummaryThenTheConversation() {
        val copied = mutableListOf<String>()
        val shared = mutableListOf<String>()
        show { TranscriptScreen(UiFixtures.transcript(), onBack = {}, onCopy = { copied += it }, onShare = { shared += it }) }
        compose.onNodeWithText("Anna de Vries").assertIsDisplayed()
        compose.onNodeWithText("Summary").assertIsDisplayed()
        compose.onNodeWithText(UiFixtures.TRANSCRIPT.summary!!).assertIsDisplayed()
        // Each side named where the speaker changes, with the time from the start of the call.
        compose.onNodeWithText("Anna de Vries · 0:00").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("You · 0:02").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Ja, dat past prima. Dank u wel.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Copy").performScrollTo().performClick()
        compose.onNodeWithText("Share").performScrollTo().performClick()
        assertEquals(listOf(UiFixtures.TRANSCRIPT.summary!!), copied)
        assertEquals(listOf(UiFixtures.TRANSCRIPT.summary!!), shared)
    }

    @Test
    fun theDetailSaysWhyThereIsNoTranscript() {
        var phase by mutableStateOf(TranscriptView.Phase.PENDING)
        var retried = 0
        show { TranscriptScreen(UiFixtures.transcript(phase), onBack = {}, onRetry = { retried++ }) }
        compose.onNodeWithText("Transcribing at home…").assertIsDisplayed()
        phase = TranscriptView.Phase.FAILED
        compose.waitForIdle()
        compose.onNodeWithText("Link couldn't make a transcript of this call.").assertIsDisplayed()
        phase = TranscriptView.Phase.NOT_FOUND
        compose.waitForIdle()
        compose.onNodeWithText("This call has no transcript, or it was deleted.").assertIsDisplayed()
        phase = TranscriptView.Phase.UNREACHABLE
        compose.waitForIdle()
        compose.onNodeWithText("Can't reach the Link server.").assertIsDisplayed()
        compose.onNodeWithText("Try again").performClick()
        assertEquals(1, retried)
        phase = TranscriptView.Phase.LOADING
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Loading the transcript").assertExists()
        compose.onNodeWithText("Summary").assertDoesNotExist()
    }

    @Test
    fun aCallWithoutSpeechSaysSo() {
        show { TranscriptScreen(UiFixtures.transcript().copy(summary = null, turns = emptyList()), onBack = {}) }
        compose.onNodeWithText("No one spoke in this call.").assertIsDisplayed()
        compose.onNodeWithText("Summary").assertDoesNotExist()
    }
    // ---- the assistant (contract 4.16, docs/receptionist.md) -------------------------------------

    @Test
    fun theAssistantSectionSendsOneChangeAtATime() {
        val sent = mutableListOf<ReceptionistPatch>()
        var state by mutableStateOf(UiFixtures.quietHours(UiFixtures.SETTINGS_DEFAULT))
        show { Column(Modifier.verticalScroll(rememberScrollState())) { ReceptionistSection(state) { sent += it } } }
        compose.onNodeWithText("Off: calls you don't pick up go to voicemail").assertIsDisplayed()
        compose.onNodeWithText(ReceptionistRules.WHEN_FOOTER).assertIsDisplayed()
        // Off: the delay and the quiet-hours choice rest.
        compose.onNodeWithText("Also during quiet hours").assertIsNotEnabled()
        compose.onNodeWithContentDescription(ANSWER_AFTER_SLIDER).assertIsNotEnabled()
        compose.onNode(isToggleable() and hasText("Assistant")).performClick()
        assertEquals(listOf(ReceptionistPatch(enabled = true)), sent)
        // On its way: shown as made, nothing else can change.
        state = state.copy(sendingReceptionist = ReceptionistPatch(enabled = true))
        compose.waitForIdle()
        compose.onNodeWithText("Answers calls you don't pick up after 15\u00A0s").assertIsDisplayed()
        compose.onNode(isToggleable() and hasText("Assistant")).performClick()
        compose.onNodeWithContentDescription(ANSWER_AFTER_SLIDER).assertIsNotEnabled()
        assertEquals(1, sent.size)
        // On (12 s, not during quiet hours): the delay slides from 10 to 20 s.
        state = UiFixtures.quietHours(UiFixtures.SETTINGS_SCHEDULED)
        compose.waitForIdle()
        compose.onNodeWithText("12\u00A0s").assertIsDisplayed()
        compose.onNodeWithText("10\u00A0s").assertIsDisplayed()
        compose.onNodeWithText("20\u00A0s").assertIsDisplayed()
        compose.onNodeWithContentDescription(ANSWER_AFTER_SLIDER).assertIsEnabled()
            .performSemanticsAction(SemanticsActions.SetProgress) { it(20f) }
        compose.onNodeWithText("Also during quiet hours").performScrollTo().performClick()
        assertEquals(listOf(ReceptionistPatch(answerAfterS = 20), ReceptionistPatch(duringQuietHours = true)), sent.drop(1))
        // A refusal shows under it.
        state = state.copy(receptionistError = "Link can't use that delay.")
        compose.waitForIdle()
        compose.onNodeWithText("Link can't use that delay.").performScrollTo().assertIsDisplayed()
        // An older Link without the group: nothing shows.
        state = UiFixtures.quietHours(UiFixtures.SETTINGS_DEFAULT.copy(receptionist = null))
        compose.waitForIdle()
        compose.onAllNodesWithText("Assistant").assertCountEquals(0)
    }

    @Test
    fun theAssistantPageListsItsMessagesAndExplainsOnRequest() {
        val opened = mutableListOf<String>()
        val rows = UiFixtures.sections(entries = UiFixtures.ASSISTANT_HISTORY, contacts = UiFixtures.BOOK).flatMap { it.rows }
            .filter { r -> r.assistant.any { it == nl.digitalpals.link.api.AssistantOutcome.MESSAGE } }
        show {
            AssistantPage(
                UiFixtures.quietHours(UiFixtures.SETTINGS_SCHEDULED), onChange = {}, onBack = {},
                messages = rows, onMessage = { opened += it.callId },
            )
        }
        compose.onNodeWithText(SHARED_CHIP).assertIsDisplayed()
        compose.onNodeWithText(ReceptionistRules.HOW).assertDoesNotExist()
        compose.onNodeWithText("How it works").performScrollTo().performClick()
        compose.onNodeWithText(ReceptionistRules.HOW).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Messages it took").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(rows.first().assistantReason!!).performScrollTo().performClick()
        assertEquals(listOf(rows.first().callId), opened)
    }

    @Test
    fun aScreenedCallRingsWithWhoAndWhy() {
        var call by mutableStateOf(UiFixtures.screened(loaded = false))
        var answered = 0
        show { IncomingCallScreen(call, { answered++ }, {}, locked = true) }
        compose.onNodeWithText("Screened by the assistant · Link").assertIsDisplayed()
        compose.onNodeWithText("Screened by the assistant").assertIsDisplayed()
        compose.onNodeWithText("Jan de Vries").assertDoesNotExist()
        call = UiFixtures.screened()
        compose.waitForIdle()
        compose.onNodeWithText("Jan de Vries").assertIsDisplayed()
        compose.onNodeWithText("Wil de offerte voor de verbouwing bespreken.").assertIsDisplayed()
        // Answering connects like any call.
        compose.onNodeWithText("Answer").performClick()
        assertEquals(1, answered)
    }

    @Test
    fun aRingTheAssistantTookIsNotAMissedCall() {
        show { IncomingCallScreen(UiFixtures.incomingEnded(CallRules.ASSISTANT_ANSWERED), {}, {}, endedAt = "21:04") }
        compose.onNodeWithText("The assistant answered").assertIsDisplayed()
        compose.onNodeWithText("It takes a message or puts the caller through").assertIsDisplayed()
        compose.onNodeWithText("Missed call", substring = true).assertDoesNotExist()
    }

    @Test
    fun homeSaysWhileTheAssistantAnswers() {
        var opened = 0
        var tab by mutableStateOf(HomeTab.MESSAGES)
        show {
            HomeScreen(
                tab = tab, twoPane = false, unseenMissed = 0, unreadMessages = 0,
                messages = {}, detail = null, onTab = {}, liveCall = null,
                assistantCall = UiFixtures.ASSISTANT_BAR, onAssistantCall = { opened++ }, keypad = {}, calls = {}, contacts = {},
            )
        }
        // A tap follows the call live.
        compose.onNodeWithText("The assistant is answering · 020 123 4567").assertIsDisplayed().performClick()
        assertEquals(1, opened)
        // Calls has the live card instead.
        tab = HomeTab.CALLS
        compose.waitForIdle()
        compose.onNodeWithText("The assistant is answering · 020 123 4567").assertDoesNotExist()
    }

    @Test
    fun theLiveCardListensToTheCallOrPicksUp() {
        val taps = mutableListOf<String>()
        show {
            LiveAssistantCard(
                AssistantLiveUi("Huisarts Jansen", sinceMs = UiFixtures.T0),
                nowMs = UiFixtures.T0 + 42_000,
                onListen = { taps += "listen" },
                onPickUp = { taps += "pick up" },
            )
        }
        compose.onNodeWithText(ASSISTANT_ANSWERING, substring = true).assertIsDisplayed()
        compose.onNodeWithText("0:42", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Huisarts Jansen").assertIsDisplayed()
        // Design B: the live view's button is Listen (it was Open).
        compose.onNodeWithText(LISTEN).performClick()
        compose.onNodeWithText(PICK_UP).performClick()
        assertEquals(listOf("listen", "pick up"), taps)
    }

    @Test
    fun aCallTheAssistantTookShowsWhatTheCallerSaid() {
        show { Recents(UiFixtures.recents(history = UiFixtures.ASSISTANT_HISTORY, contacts = UiFixtures.BOOK)) }
        val reason = UiFixtures.ASSISTANT_ENTRIES.firstNotNullOf { nl.digitalpals.link.domain.ReceptionistRules.reason(it) }
        compose.onNodeWithText(reason).assertIsDisplayed()
    }

    // ---- send to the assistant, the live view, transcribe one call (contracts 4.14, 4.16) ----

    @Test
    fun theFirstRingOffersTheAssistantBetweenDeclineAndAnswer() {
        var sent = 0
        show { IncomingCallScreen(UiFixtures.ringing().copy(assistantOffered = true), {}, {}, onSendToAssistant = { sent++ }) }
        compose.onNodeWithContentDescription("Send to the assistant").assertIsEnabled().performClick()
        assertEquals(1, sent)
        compose.onNodeWithText("Decline").assertIsEnabled()
        compose.onNodeWithText("Answer").assertIsEnabled()
    }

    @Test
    fun noAssistantWithoutOneOrOnTheScreenedRing() {
        show { IncomingCallScreen(UiFixtures.ringing(), {}, {}) }
        compose.onNodeWithContentDescription("Send to the assistant").assertDoesNotExist()
    }

    @Test
    fun noAssistantOnTheScreenedRing() {
        show { IncomingCallScreen(UiFixtures.screened().copy(assistantOffered = true), {}, {}) }
        compose.onNodeWithContentDescription("Send to the assistant").assertDoesNotExist()
        compose.onNodeWithText(UiFixtures.SCREENING.assistant!!.screening!!.reason!!).assertIsDisplayed()
    }

    @Test
    fun whileSendingNothingElseCanBePressed() {
        show { IncomingCallScreen(UiFixtures.ringing().copy(assistantOffered = true, sendingToAssistant = true, transcribe = false), {}, {}) }
        compose.onNodeWithContentDescription("Send to the assistant").assertIsNotEnabled()
        compose.onNodeWithText("Decline").assertIsNotEnabled()
        compose.onNodeWithText("Answer").assertIsNotEnabled()
        compose.onNode(isToggleable() and hasText("Transcribe")).assertIsNotEnabled()
    }

    @Test
    fun theTranscribeSwitchOnTheRingChangesThisCall() {
        val changes = mutableListOf<Boolean>()
        show { IncomingCallScreen(UiFixtures.ringing().copy(transcribe = false), {}, {}, onTranscribe = { changes += it }) }
        compose.onNode(isToggleable() and hasText("Transcribe")).assertIsOff().assertIsEnabled().performClick()
        assertEquals(listOf(true), changes)
    }

    @Test
    fun noTranscribeSwitchWithoutLinksWord() {
        show { IncomingCallScreen(UiFixtures.ringing(), {}, {}) }
        compose.onNodeWithText("Transcribe").assertDoesNotExist()
    }

    @Test
    fun aConnectedCallBeingTranscribedShowsItLocked() {
        val changes = mutableListOf<Boolean>()
        show {
            InCallScreen(UiFixtures.CONNECTED.copy(transcribe = true, transcribeLocked = true), UiFixtures.T0, false, false, {}, {}, {}, {}, {}, {}, {}, onTranscribe = { changes += it })
        }
        // Design B: the white pill reads "Transcribing" with a lock; TalkBack says it stays on.
        compose.onNodeWithText(TRANSCRIBING).assertIsDisplayed()
        compose.onNode(isToggleable() and hasContentDescription(TranscriptRules.CALL_SWITCH)).assertIsOn().assertIsNotEnabled()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, TranscriptRules.CALL_LOCKED))
    }

    @Test
    fun aCallCanStartBeingTranscribedAnyTime() {
        val changes = mutableListOf<Boolean>()
        show {
            InCallScreen(UiFixtures.CONNECTED.copy(transcribe = false), UiFixtures.T0, false, false, {}, {}, {}, {}, {}, {}, {}, onTranscribe = { changes += it })
        }
        compose.onNode(isToggleable() and hasText("Transcribe")).assertIsOff().performClick()
        assertEquals(listOf(true), changes)
    }

    @Test
    fun theKeypadsTranscribeChipIsForTheNextCall() {
        val changes = mutableListOf<Boolean>()
        show {
            KeypadScreen(UiFixtures.keypad("0612345678").copy(transcribe = true), onKey = {}, onBackspace = {}, onClear = {}, onCall = {}, onUsePhoneApp = {}, onTranscribe = { changes += it })
        }
        compose.onNodeWithContentDescription("Transcribe this call").assertIsDisplayed().performClick()
        assertEquals(listOf(false), changes)
    }

    @Test
    fun noTranscribeChipWithoutTranscripts() {
        show { Keypad(UiFixtures.keypad("0612345678")) }
        compose.onNodeWithContentDescription("Transcribe this call").assertDoesNotExist()
    }

    @Test
    fun theLiveViewShowsWhoSaysWhatAndPicksUp() {
        var picked = 0
        show { AssistantCallScreen(UiFixtures.live(), onPickUp = { picked++ }, onBack = {}) }
        compose.onNodeWithText("06 1234 5678").assertIsDisplayed()
        compose.onNodeWithText("The assistant is answering").assertIsDisplayed()
        compose.onNodeWithText("Assistant · 0:00", substring = true).assertExists()
        compose.onNodeWithText("06 1234 5678 · 0:05").assertExists()
        // The last line is still being said.
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Still speaking")).assertExists()
        compose.onNodeWithText("Pick up").assertIsEnabled().performClick()
        assertEquals(1, picked)
    }

    @Test
    fun pickingUpWaitsAndARefusalSaysWhy() {
        show {
            AssistantCallScreen(UiFixtures.live().copy(pickingUp = true, notice = "Another phone took the call."), onPickUp = {}, onBack = {})
        }
        compose.onNodeWithText("Picking up…").assertIsNotEnabled()
        compose.onNodeWithText("Another phone took the call.").assertIsDisplayed()
    }

    @Test
    fun theLiveViewFollowsTheCall() {
        var state by mutableStateOf(UiFixtures.live(stage = LiveStage.SCREENING))
        show { AssistantCallScreen(state, onPickUp = {}, onBack = {}) }
        compose.onNodeWithText("Putting the call through").assertIsDisplayed()
        compose.onNodeWithText("Pick up").assertDoesNotExist()
        state = state.copy(stage = LiveStage.ELSEWHERE)
        compose.onNodeWithText("Answered on another phone").assertIsDisplayed()
        state = state.copy(stage = LiveStage.ENDED, endReason = EndReason.CALLER_CANCELLED)
        compose.onNodeWithText("Call ended").assertIsDisplayed()
    }

    @Test
    fun anOlderLinkHasNoLiveTranscript() {
        show { AssistantCallScreen(UiFixtures.live(segments = emptyList()).copy(noLiveTranscript = true), onPickUp = {}, onBack = {}) }
        compose.onNodeWithText("This Link server shows no live transcript.").assertIsDisplayed()
        compose.onNodeWithText("Pick up").assertIsEnabled()
    }

    @Test
    fun aRefusedTranscribeChangeSaysWhatLinkDoes() {
        val changes = mutableListOf<Boolean>()
        show { IncomingCallScreen(UiFixtures.ringing().copy(transcribe = true, transcribeFailed = true), {}, {}, onTranscribe = { changes += it }) }
        compose.onNodeWithText("Couldn't turn it off: Link records this call").assertIsDisplayed()
        // It shows Link's value, and can be tried again.
        compose.onNode(isToggleable() and hasText("Transcribe")).assertIsOn().assertIsEnabled().performClick()
        assertEquals(listOf(false), changes)
    }

    @Test
    fun anOlderLinkOffersNoPickUp() {
        show {
            AssistantCallScreen(UiFixtures.live(segments = emptyList()).copy(noLiveTranscript = true, pickUpOffered = false), onPickUp = {}, onBack = {})
        }
        compose.onNodeWithText("This Link server shows no live transcript.").assertIsDisplayed()
        compose.onNodeWithText("Pick up").assertDoesNotExist()
    }

    @Test
    fun overTheLockScreenWhatIsSaidStaysHidden() {
        var unlocks = 0
        var locked by mutableStateOf(true)
        show { AssistantCallScreen(UiFixtures.live(), onPickUp = {}, onBack = {}, locked = locked, onUnlock = { unlocks++ }) }
        // Who and where show; no word of what is said.
        compose.onNodeWithText("06 1234 5678").assertIsDisplayed()
        compose.onNodeWithText("The assistant is answering").assertIsDisplayed()
        for (segment in UiFixtures.LIVE_SEGMENTS) compose.onNodeWithText(segment.text, substring = true).assertDoesNotExist()
        compose.onNodeWithText("Unlock to see what's said").assertIsDisplayed()
        compose.onNodeWithText("Unlock").performClick()
        assertEquals(1, unlocks)
        compose.onNodeWithText("Pick up").assertIsEnabled()
        // Unlocked: the conversation.
        locked = false
        compose.onNodeWithText("06 1234 5678 · 0:05").assertExists()
        compose.onNodeWithText("Unlock to see what's said").assertDoesNotExist()
    }

    @Test
    fun recentsShowTheAssistantsCallsAndOpenTheMessage() {
        val opened = mutableListOf<String>()
        val id = UiFixtures.ASSISTANT_ENTRIES[0].callId
        show {
            RecentsScreen(UiFixtures.recents(expandedId = id, history = UiFixtures.ASSISTANT_HISTORY), {}, {}, {}, {}, onTranscript = { opened += it })
        }
        // Design B: each row's time sits at its end.
        compose.onNodeWithText("Message from Jan de Vries").assertIsDisplayed()
        compose.onNodeWithText("21:58").assertIsDisplayed()
        compose.onNodeWithText("Urgent").assertIsDisplayed()
        compose.onNodeWithText("Put through · This phone · 2 min").assertIsDisplayed()
        compose.onNodeWithText("21:55").assertIsDisplayed()
        // Neither is a missed call.
        assertEquals(UiFixtures.UNSEEN, RecentsRules.unseenCount(UiFixtures.ASSISTANT_HISTORY, UiFixtures.SEEN_UP_TO))
        compose.onNodeWithText("Read message").performClick()
        assertEquals(listOf(id), opened)
    }

    @Test
    fun theDetailShowsTheMessageFirstAndCallsBack() {
        var asked = 0
        var phase by mutableStateOf(TranscriptView.Phase.READY)
        show { TranscriptScreen(UiFixtures.assistantMessage(phase), onBack = {}, actions = SummaryActionCallbacks(onCallBack = { asked++ })) }
        compose.onNodeWithText("The assistant took a message").assertIsDisplayed()
        compose.onNodeWithText("Urgent").assertIsDisplayed()
        compose.onNodeWithText("Jan de Vries").assertIsDisplayed()
        compose.onNodeWithText("Wil de offerte voor de verbouwing bespreken.").assertIsDisplayed()
        compose.onNodeWithText("Call back on").assertIsDisplayed()
        compose.onNodeWithText("Assistant · 0:00").performScrollTo().assertIsDisplayed()
        // Call back only asks: the confirmation names the number and where it came from.
        compose.onNodeWithText("Call back").performScrollTo().performClick()
        assertEquals(1, asked)
        // Still transcribing: the message shows all the same.
        phase = TranscriptView.Phase.PENDING
        compose.waitForIdle()
        compose.onNodeWithText("Jan de Vries").assertIsDisplayed()
        compose.onNodeWithText("Transcribing at home…").assertIsDisplayed()
    }

    @Test
    fun aMessageNumberLinkWontCallNamesTheCallersNumberAndStillAsks() {
        var asked = 0
        val e = UiFixtures.ASSISTANT_ENTRIES[0].let { it.copy(assistant = it.assistant!!.copy(message = it.assistant!!.message!!.copy(callbackNumber = "112"))) }
        val state = UiFixtures.assistantMessage().copy(assistant = assistantDetail(e.assistant!!), callBack = CallbackRules.forEntry(e))
        show { TranscriptScreen(state, onBack = {}, actions = SummaryActionCallbacks(onCallBack = { asked++ })) }
        compose.onNodeWithText("112").assertIsDisplayed()
        compose.onNodeWithText("Emergency numbers can't be called from Link.").assertIsDisplayed()
        compose.onNodeWithText(CallbackRules.FALLBACK_NOTE).assertIsDisplayed()
        compose.onNodeWithText("Call back").assertDoesNotExist()
        // The button names the caller's number; a tap still only opens the confirmation.
        compose.onNodeWithText("Call 06 1234 5678 instead").performClick()
        assertEquals(1, asked)
    }

    @Test
    fun aPutThroughCallSaysSoWithoutAMessage() {
        val d = assistantDetail(UiFixtures.ASSISTANT_ENTRIES[1].assistant!!)
        show { TranscriptScreen(UiFixtures.assistantMessage(TranscriptView.Phase.NOT_FOUND).copy(assistant = d), onBack = {}) }
        compose.onNodeWithText(d.title).assertIsDisplayed()
        compose.onNodeWithText("Call back").assertDoesNotExist()
        compose.onNodeWithText("Name").assertDoesNotExist()
    }
}
