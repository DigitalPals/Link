package nl.digitalpals.link.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.unit.dp
import java.io.File
import java.io.FileOutputStream
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import nl.digitalpals.link.domain.ThreadItem
import nl.digitalpals.link.domain.Tone
import nl.digitalpals.link.domain.WhatsAppItem
import nl.digitalpals.link.domain.WhatsAppChatRow
import nl.digitalpals.link.domain.WhatsAppPending
import nl.digitalpals.link.domain.WhatsAppView
import nl.digitalpals.link.qr.InvitationQr
import nl.digitalpals.link.store.WhatsAppController
import nl.digitalpals.link.store.WhatsAppManage
import nl.digitalpals.link.store.WhatsAppOutbox
import nl.digitalpals.link.store.WhatsAppSearch
import nl.digitalpals.link.store.WhatsAppUiState
import nl.digitalpals.link.api.WhatsAppLinkCode
import nl.digitalpals.link.api.WhatsAppSearchHit
import nl.digitalpals.link.ui.WhatsAppFixtures.ANNA
import nl.digitalpals.link.ui.WhatsAppFixtures.CHATS
import nl.digitalpals.link.ui.WhatsAppFixtures.NOW
import nl.digitalpals.link.ui.WhatsAppFixtures.TEXEL
import nl.digitalpals.link.ui.theme.LinkTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDialog
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private const val COVER = "w412dp-h915dp-xhdpi"
private const val UNFOLDED = "w884dp-h1104dp-xhdpi"

/** The cover screen's width, tall enough for the whole WhatsApp page in one picture. */
private const val COVER_TALL = "w412dp-h1400dp-xhdpi"

/**
 * WhatsApp on Link in design B (docs/design/whatsapp/android): Messages' two lanes, a chat, the
 * same person's texts, a group, offline and uncertain sends, the WhatsApp page and its QR code,
 * New message and search, on the cover screen and unfolded, light and dark. Made-up people and
 * texts only ([WhatsAppFixtures]); the QR code is a dummy. `-Dlink.screenshots.dir=/abs/path`
 * saves one PNG per screen and theme.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class)
class WhatsAppScreenshotTest(private val theme: String) {
    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun themes(): List<Array<Any>> = listOf(arrayOf("light"), arrayOf("dark"))
    }

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val dark get() = theme == "dark"
    private val zone = UiFixtures.ZONE
    private val today = UiFixtures.TODAY

    private fun render(name: String, content: @Composable () -> Unit) {
        compose.setContent {
            LinkTheme(darkTheme = dark, dynamicColor = false) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) { content() }
            }
        }
        compose.waitForIdle()
        save("$name-$theme")
    }

    private fun save(name: String) {
        val dirPath = System.getProperty("link.screenshots.dir")?.takeIf { it.isNotBlank() } ?: return
        val dir = File(dirPath).apply { mkdirs() }
        var shot: Bitmap? = null
        compose.runOnUiThread {
            val dialog = ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }
            val view = (dialog?.window ?: compose.activity.window).decorView
            val bmp = Bitmap.createBitmap(view.width.coerceAtLeast(1), view.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bmp))
            shot = bmp
        }
        FileOutputStream(File(dir, "$name.png")).use { out -> shot?.compress(Bitmap.CompressFormat.PNG, 100, out) }
    }

    // ---- helpers ----------------------------------------------------------------------------------

    private fun inbox(s: WhatsAppUiState = WhatsAppFixtures.state(), selected: String? = null) =
        whatsAppInboxUi(s, UiFixtures.BOOK, NOW, zone, today, selected, whatsAppAccount(null, s))

    @Composable
    private fun Lanes(lane: MessageLane, s: WhatsAppUiState = WhatsAppFixtures.state(), selected: String? = null, onOpen: (WhatsAppChatRow) -> Unit = {}) {
        MessageLanes(
            lane = lane,
            whatsAppUnread = s.unread,
            textsUnread = UiFixtures.SMS_UNREAD,
            onLane = {},
            whatsApp = { WhatsAppInbox(inbox(s, selected), onOpen, {}, {}, {}, {}) },
            texts = { MessagesScreen(UiFixtures.inbox(contacts = UiFixtures.BOOK), {}, {}, footer = TEXTS_LANE_FOOTER, header = TEXTS_LANE_HEADER) },
            whatsAppWarn = WhatsAppView.laneWarn(s.status, s.offline, s.disabled),
        )
    }

    @Composable
    private fun Home(
        twoPane: Boolean = false,
        messages: @Composable () -> Unit = { Lanes(MessageLane.WHATSAPP) },
        detail: (@Composable () -> Unit)? = null,
        search: SearchUiState = UiFixtures.search(active = false),
        unread: Int = UiFixtures.SMS_UNREAD + 3,
    ) {
        HomeScreen(
            tab = HomeTab.MESSAGES,
            twoPane = twoPane,
            unseenMissed = UiFixtures.UNSEEN,
            unreadMessages = unread,
            onTab = {},
            keypad = {},
            calls = {},
            messages = messages,
            detail = detail,
            searchBar = { LinkSearchBar(search, {}, {}, {}, onSettings = {}, onNewMessage = {}) },
            searchResults = if (search.active) ({ SearchResults(search, {}, {}) }) else null,
        )
    }

    private fun chatUi(s: WhatsAppUiState, chatId: String, text: String = "", textsDot: Boolean = false) =
        whatsAppChatUi(s, s.chats.getValue(chatId), UiFixtures.BOOK, UiFixtures.SELF, text, smsReady = true, textsDot = textsDot, now = NOW, zone = zone, today = today)

    @Composable
    private fun Chat(ui: WhatsAppChatUi, onBack: (() -> Unit)? = {}) {
        WhatsAppChatScreen(ui, onBack = onBack, onKeypad = if (onBack == null) ({}) else null, onCall = {}, onLane = {}, onText = {}, onSend = {}, onAction = { _, _ -> }, onOlder = {}, onPrimary = {}, onTextInstead = {}, onRoute = {})
    }

    private val actions = WhatsAppPageActions(back = {}, keypad = null, link = {}, cancelLink = {}, unlink = {}, paused = {}, readReceipts = {}, dismissError = {})

    // ---- Messages ---------------------------------------------------------------------------------

    @Test
    @Config(qualifiers = COVER)
    fun messagesWhatsAppLane() {
        render("whatsapp-messages") { Home() }
        // The Texts lane is composed beside it (the pager keeps one page each side): WhatsApp's row is first.
        compose.onAllNodesWithText("Anna de Vries").onFirst().assertIsDisplayed()
        compose.onNodeWithText("Linked to your primary phone · up to date").assertIsDisplayed()
        compose.onNodeWithText("Noor: Ferry is booked for the 27th").assertIsDisplayed()
        compose.onNodeWithText("Voice message · 0:14").assertIsDisplayed()
        compose.onNodeWithText(WHATSAPP_LANE_FOOTER).assertIsDisplayed()
        compose.onNodeWithContentDescription("WhatsApp, 3 unread").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun messagesTextsLane() {
        render("whatsapp-messages-texts") { Home(messages = { Lanes(MessageLane.TEXTS) }) }
        compose.onNodeWithText(TEXTS_LANE_FOOTER).assertIsDisplayed()
        compose.onNodeWithText("Is the bike still for sale?").assertIsDisplayed()
        // Its own line over the list, in blue, as WhatsApp's is in teal: no signal or carrier data made up.
        compose.onNodeWithText(TEXTS_LANE_HEADER).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun messagesPaused() {
        val s = WhatsAppFixtures.state(status = WhatsAppFixtures.status(state = "paused"))
        render("whatsapp-messages-paused") { Home(messages = { Lanes(MessageLane.WHATSAPP, s) }) }
        compose.onNodeWithText("Paused on Link · nothing sent or received").assertIsDisplayed()
        compose.onNodeWithText("Resume").assertIsDisplayed()
        // The orange dot on the lane's switch, said aloud too.
        compose.onNodeWithContentDescription("WhatsApp, not connected, 3 unread").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun messagesNotLinked() {
        val s = WhatsAppFixtures.state(status = WhatsAppFixtures.status(state = "unlinked", unread = 0, account = null), chats = emptyMap(), threads = emptyMap())
        render("whatsapp-messages-unlinked") { Home(messages = { Lanes(MessageLane.WHATSAPP, s) }) }
        // One “isn't linked”: the empty card, without the lane line repeating it above.
        compose.onNodeWithText("WhatsApp isn't linked").assertIsDisplayed()
        compose.onNodeWithText("Link WhatsApp").assertIsDisplayed()
        compose.onNodeWithText("Manage").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = COVER)
    fun messagesOnADisabledPhone() {
        // 403 device_disabled: no stale chats, counts or link line, only why.
        val s = WhatsAppFixtures.state(status = null, chats = emptyMap(), threads = emptyMap()).copy(disabled = true)
        render("whatsapp-messages-disabled") { Home(messages = { Lanes(MessageLane.WHATSAPP, s) }, unread = UiFixtures.SMS_UNREAD) }
        compose.onAllNodesWithText(nl.digitalpals.link.domain.WhatsAppView.DISABLED_TITLE).onFirst().assertIsDisplayed()
        compose.onNodeWithText("Linked to your primary phone · up to date").assertDoesNotExist()
        compose.onNodeWithText("Manage").assertDoesNotExist()
    }

    // ---- a first message without its chat yet (Brenda, a made-up contact) ---------------------------

    private val brenda = "+31655443322"
    private val linkedAt = WhatsAppFixtures.ACCOUNT.linkedAt
    private val firstSend = WhatsAppPending(
        "2d1e6f74-83b2-4e5e-9f50-4b3d8c9eafb2", null, brenda, "Are you free for coffee on Saturday?", NOW.minusSeconds(600),
        WhatsAppPending.State.UNSURE, epoch = linkedAt,
    )

    @Test
    @Config(qualifiers = COVER)
    fun messagesWithAnUnsureFirstMessage() {
        // Sent by number, unsure after a relaunch, no chat from WhatsApp yet: it has its own row.
        val s = WhatsAppFixtures.state(pending = listOf(firstSend))
        var opened: WhatsAppChatRow? = null
        render("whatsapp-messages-first") { Home(messages = { Lanes(MessageLane.WHATSAPP, s, onOpen = { opened = it }) }) }
        compose.onNodeWithText("Brenda Kok").assertIsDisplayed()
        compose.onNodeWithText("Not sure it was delivered").assertIsDisplayed()
        compose.onAllNodesWithText("Anna de Vries").onFirst().assertIsDisplayed()
        // It opens as it is: its number, no chat id made up.
        compose.onNodeWithText("Brenda Kok").performClick()
        assertEquals(brenda, opened?.to)
        assertNull(opened?.chatId)
    }

    @Test
    @Config(qualifiers = COVER)
    fun aFirstMessageOnAPausedPhone() {
        // The page stays open when this phone is paused in Link: neither the send nor a composer shows.
        val outbox = WhatsAppOutbox.memory().apply { save(listOf(firstSend)) }
        val c = WhatsAppController(CoroutineScope(Dispatchers.Unconfined), backend = { null }, outbox = outbox)
        c.onDeviceDisabled()
        render("whatsapp-first-disabled") {
            Home(detail = {
                WhatsAppNewChatPane(
                    c, brenda, account = linkedAt, current = linkedAt, contacts = UiFixtures.BOOK, zone = zone, today = today,
                    onBack = {}, onKeypad = null, onOpened = {}, onPage = {}, onNotice = {},
                )
            })
        }
        compose.onNodeWithText(WhatsAppView.DISABLED_TITLE).assertIsDisplayed()
        compose.onNodeWithText("Are you free for coffee on Saturday?").assertDoesNotExist()
        compose.onNodeWithText("Brenda Kok").assertDoesNotExist()
        compose.onNodeWithContentDescription("Send on WhatsApp").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = COVER)
    fun aFirstMessageOnAnotherLink() {
        // WhatsApp on Link was linked again while the page was open: nothing of Brenda's first message.
        render("whatsapp-first-gone") {
            Home(detail = {
                WhatsAppNewChatPane(
                    WhatsAppController(CoroutineScope(Dispatchers.Unconfined), backend = { null }, outbox = WhatsAppOutbox.memory().apply { save(listOf(firstSend)) }),
                    brenda, account = linkedAt, current = "2026-12-12T09:00:00Z", contacts = UiFixtures.BOOK, zone = zone, today = today,
                    onBack = {}, onKeypad = null, onOpened = {}, onPage = {}, onNotice = {},
                )
            })
        }
        compose.onNodeWithText(FIRST_GONE_TITLE).assertIsDisplayed()
        compose.onNodeWithText("Are you free for coffee on Saturday?").assertDoesNotExist()
        compose.onNodeWithContentDescription("Send on WhatsApp").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = UNFOLDED)
    fun unfoldedFirstMessageBesideTheLane() {
        val s = WhatsAppFixtures.state(pending = listOf(firstSend))
        val first = whatsAppFirstView(s, brenda, linkedAt, linkedAt, UiFixtures.BOOK, "", NOW, zone, today) as WhatsAppFirstView.Open
        render("whatsapp-unfolded-first") {
            Home(twoPane = true, messages = { Lanes(MessageLane.WHATSAPP, s, selected = WhatsAppView.firstKey(brenda)) }, detail = { Chat(first.ui, onBack = null) })
        }
        compose.onAllNodesWithText("Brenda Kok").onFirst().assertIsDisplayed()
        compose.onNodeWithText("New WhatsApp chat").assertIsDisplayed()
        compose.onNodeWithText("Are you free for coffee on Saturday?").assertIsDisplayed()
        compose.onNodeWithText("Check now").assertIsDisplayed()
        compose.onNodeWithText("Link won't send it again by itself.").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun aPausedFirstMessageOffersTexts() {
        // WhatsApp paused on Link while Brenda's first message waits: the draft stays, Resume, or move it to Texts.
        val s = WhatsAppFixtures.state(status = WhatsAppFixtures.status(state = "paused"))
        val first = whatsAppFirstView(s, brenda, linkedAt, linkedAt, UiFixtures.BOOK, "Coffee on Saturday?", NOW, zone, today, smsReady = true) as WhatsAppFirstView.Open
        render("whatsapp-first-paused") { Home(detail = { Chat(first.ui) }) }
        compose.onNodeWithText("WhatsApp is paused on Link. Nothing will be sent.").assertIsDisplayed()
        compose.onNodeWithText("Resume").assertIsDisplayed()
        compose.onNodeWithText("Text Brenda instead").assertIsDisplayed()
    }

    // ---- one chat ---------------------------------------------------------------------------------

    @Test
    @Config(qualifiers = COVER)
    fun chatWithAnna() {
        val ui = chatUi(WhatsAppFixtures.state(), ANNA)
        render("whatsapp-chat") { Home(detail = { Chat(ui) }) }
        compose.onNodeWithText("Anna de Vries").assertIsDisplayed()
        compose.onNodeWithText("I'm by the canal entrance").assertIsDisplayed()
        // Sent from your primary phone itself, read by Anna; Link's own sends don't name a device.
        compose.onNodeWithText("21:06 · From your primary phone · Read").assertIsDisplayed()
        compose.onNodeWithText("09:33 · Read").assertIsDisplayed()
        compose.onNodeWithText("WhatsApp · linked to your primary phone").assertIsDisplayed()
        // No fixed quick replies any more; suggestions only with Reply suggestions on.
        compose.onNodeWithText("On my way").assertDoesNotExist()
        compose.onNodeWithText(nl.digitalpals.link.domain.WhatsAppReplyRules.LABEL).assertDoesNotExist()
        compose.onNodeWithContentDescription("Send on WhatsApp").assertExists()
        compose.onNodeWithContentDescription("Add a photo").assertExists()
    }

    @Test
    @Config(qualifiers = COVER)
    fun historyInAGroup() {
        val s = WhatsAppFixtures.state(typing = mapOf(TEXEL to WhatsAppFixtures.NOOR_TYPING))
        val thread = s.threads.getValue(TEXEL).copy(historyBefore = "earlier", retryOlder = true)
        val ui = chatUi(s.copy(threads = s.threads + (TEXEL to thread)), TEXEL)
        render("whatsapp-history") { Home(detail = { Chat(ui) }) }
        compose.onNodeWithText("Check for older messages").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun chatInAGroup() {
        val ui = chatUi(WhatsAppFixtures.state(typing = mapOf(TEXEL to WhatsAppFixtures.NOOR_TYPING)), TEXEL)
        render("whatsapp-chat-group") { Home(detail = { Chat(ui) }) }
        compose.onNodeWithText("WhatsApp group · 5").assertIsDisplayed()
        compose.onNodeWithText("Milo").assertIsDisplayed()
        compose.onNodeWithText("Photo").assertIsDisplayed()
        compose.onNodeWithText("Open it on your primary phone").assertIsDisplayed()
        compose.onAllNodesWithText("Noor is typing…").onFirst().assertExists()
        // A group isn't a number: no call, no texts lane.
        compose.onNodeWithContentDescription("Call Texel weekend").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = COVER)
    fun chatOfflineWithTheTextsAlternative() {
        val s = WhatsAppFixtures.state(status = WhatsAppFixtures.status(state = "paused"))
        val ui = chatUi(s, ANNA, text = "Running 5 min late")
        render("whatsapp-chat-offline") { Home(detail = { Chat(ui) }) }
        compose.onNodeWithText("WhatsApp is paused on Link. Nothing will be sent.").assertIsDisplayed()
        compose.onNodeWithText("Resume").assertIsDisplayed()
        compose.onNodeWithText("Text Anna instead").assertIsDisplayed()
        compose.onNodeWithText("WhatsApp · paused on Link").assertIsDisplayed()
        compose.onNode(hasContentDescription("Send on WhatsApp")).assertExists()
    }

    @Test
    @Config(qualifiers = COVER)
    fun chatWithUncertainAndRefusedSends() {
        val unsure = WhatsAppPending("0b9e4b52-61f0-4c3c-9d3e-2f1b6a7c8d90", ANNA, null, "Can you order me a tea?", NOW.minusSeconds(60), WhatsAppPending.State.UNSURE, epoch = WhatsAppFixtures.ACCOUNT.linkedAt)
        val refused = WhatsAppPending("1c0f5c63-72a1-4d4d-8e4f-3a2c7b8d9ea1", ANNA, null, "On my way!", NOW.minusSeconds(30), WhatsAppPending.State.NOT_SENT, reason = "WhatsApp is paused on Link", epoch = WhatsAppFixtures.ACCOUNT.linkedAt)
        val ui = chatUi(WhatsAppFixtures.state(pending = listOf(unsure, refused)), ANNA)
        render("whatsapp-chat-uncertain") { Home(detail = { Chat(ui) }) }
        compose.onNodeWithText("Not sure it was delivered").assertIsDisplayed()
        compose.onNodeWithText("Check now").assertIsDisplayed()
        compose.onNodeWithText("Link won't send it again by itself.").assertIsDisplayed()
        compose.onNodeWithText("Not sent · WhatsApp is paused on Link").assertIsDisplayed()
        compose.onNodeWithText("Edit").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun textsWithTheSamePerson() {
        render("whatsapp-conversation-texts") {
            Home(detail = {
                ConversationScreen(
                    UiFixtures.conversation(contacts = UiFixtures.CONTACTS).let { it.copy(composer = it.composer.copy(route = TEXT_ROUTE)) },
                    onBack = {}, onCall = {}, onText = {}, onSend = {}, onAction = { _, _ -> },
                    lanes = { ChatLaneSwitch(MessageLane.TEXTS, whatsAppDot = true, textsDot = false, onLane = {}) },
                )
            })
        }
        compose.onNodeWithText("Anna de Vries").assertIsDisplayed()
        compose.onNodeWithText(TEXT_ROUTE).assertIsDisplayed()
        compose.onNodeWithContentDescription("WhatsApp, new").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun textsWithSomeoneNotOnWhatsApp() {
        // WhatsApp shows in Messages, this person has no WhatsApp chat: no switch, the text's route all the same.
        render("whatsapp-conversation-texts-only") {
            Home(detail = {
                ConversationScreen(
                    UiFixtures.conversation(contacts = UiFixtures.CONTACTS).let { it.copy(composer = it.composer.copy(route = TEXT_ROUTE)) },
                    onBack = {}, onCall = {}, onText = {}, onSend = {}, onAction = { _, _ -> },
                )
            })
        }
        compose.onNodeWithText(TEXT_ROUTE).assertIsDisplayed()
        compose.onNodeWithContentDescription("WhatsApp, new").assertDoesNotExist()
    }

    // ---- the WhatsApp page ------------------------------------------------------------------------

    @Test
    @Config(qualifiers = COVER_TALL)
    fun whatsAppPage() {
        val ui = whatsAppPageUi(WhatsAppFixtures.state(), home = true, zone = zone, qr = null)
        render("whatsapp-settings") { Home(detail = { WhatsAppPage(ui, actions) }) }
        compose.onNodeWithText("All phones").assertIsDisplayed()
        compose.onNodeWithText("Linked through the Link server").assertIsDisplayed()
        compose.onNodeWithText("+31•••••••78").assertIsDisplayed()
        compose.onNodeWithText("Link server").assertIsDisplayed()
        compose.onNodeWithText("Read receipts").assertIsDisplayed()
        compose.onNodeWithText("Unlink this device").assertIsDisplayed()
        compose.onNodeWithText(nl.digitalpals.link.domain.WhatsAppView.FOOTER).assertIsDisplayed()
        compose.onNodeWithText("Notifications").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = COVER_TALL)
    fun whatsAppLocalSettingsWorkOffline() {
        val state = WhatsAppFixtures.state(offline = true)
        render("whatsapp-local-settings") {
            Home(detail = {
                ThisPhoneScreen(UiFixtures.thisPhone(), {}, {}, {}, {}, {}, page = Opened.Local.APP, whatsapp = {
                    WhatsAppPreferences(state.notify, state.suggestOn, {}, {})
                })
            })
        }
        compose.onNode(hasText("Notifications")).assertIsEnabled()
        // Reply suggestions: off by default, saying what goes to OpenAI.
        compose.onNodeWithText(nl.digitalpals.link.domain.WhatsAppReplyRules.SETTING_TITLE).assertIsDisplayed()
        compose.onNodeWithText(nl.digitalpals.link.domain.WhatsAppReplyRules.SETTING_BODY).assertIsDisplayed()
        assertEquals(false, state.suggestOn)
    }

    @Test
    @Config(qualifiers = COVER_TALL)
    fun whatsAppPageReliability() {
        val ui = whatsAppPageUi(WhatsAppFixtures.state().copy(outboxDamaged = true), home = true, zone = zone, qr = null)
        render("whatsapp-recovery") { Home(detail = { WhatsAppPage(ui, actions) }) }
        compose.onNodeWithText("Recover sending").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER_TALL)
    fun whatsAppPageReliabilityConfirm() {
        val ui = whatsAppPageUi(WhatsAppFixtures.state().copy(outboxDamaged = true), home = true, zone = zone, qr = null)
        render("whatsapp-recovery-confirm") {
            Home(detail = { OverlayHost(overlay = { RecoverOutboxDialog({}, {}) }, onDismiss = {}) { WhatsAppPage(ui, actions) } })
        }
        compose.onNodeWithText("Set aside").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER_TALL)
    fun whatsAppPageAway() {
        val ui = whatsAppPageUi(WhatsAppFixtures.state(), home = false, zone = zone, qr = null)
        render("whatsapp-settings-away") { Home(detail = { WhatsAppPage(ui, actions) }) }
        compose.onNodeWithText(nl.digitalpals.link.domain.WhatsAppView.AWAY).assertIsDisplayed()
        compose.onNode(hasText("Pause on Link")).assertExists()
    }

    @Test
    @Config(qualifiers = COVER_TALL)
    fun whatsAppPageAfterWhatsAppRemovedLink() {
        // `logged_out`: what's left can be unlinked, or linked again; there is no session to pause.
        val s = WhatsAppFixtures.state(status = WhatsAppFixtures.status(state = "logged_out", unread = 0, account = null), chats = emptyMap(), threads = emptyMap())
        val ui = whatsAppPageUi(s, home = true, zone = zone, qr = null)
        render("whatsapp-settings-removed") { Home(detail = { WhatsAppPage(ui, actions) }) }
        compose.onNodeWithText("Removed").assertIsDisplayed()
        compose.onNodeWithText("Link WhatsApp").assertIsDisplayed()
        compose.onNodeWithText("Unlink this device").assertIsDisplayed()
        compose.onNodeWithText("Pause on Link").assertDoesNotExist()
        compose.onNodeWithText("Read receipts").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = COVER_TALL)
    fun whatsAppPageWithoutTheLinkServer() {
        // The last read found no Link server: it says so, and nothing can be changed until it answers.
        val ui = whatsAppPageUi(WhatsAppFixtures.state(offline = true), home = true, zone = zone, qr = null)
        render("whatsapp-settings-offline") { Home(detail = { WhatsAppPage(ui, actions) }) }
        compose.onNodeWithText("Link not reachable").assertIsDisplayed()
        compose.onNode(hasText("Pause on Link")).assertIsNotEnabled()
        compose.onNode(hasText("Read receipts")).assertIsNotEnabled()
        compose.onNodeWithText("Unlink this device").assertHasNoClickAction()
        compose.onNodeWithText("Notifications").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = COVER_TALL)
    fun linkingWithADummyCode() {
        val s = WhatsAppFixtures.state(status = WhatsAppFixtures.status(state = "linking", unread = 0, account = null), chats = emptyMap(), threads = emptyMap())
            .copy(manage = WhatsAppManage(code = WhatsAppLinkCode(WhatsAppFixtures.DUMMY_QR, "2026-12-10T08:46:00Z"), linking = true))
        val ui = whatsAppPageUi(s, home = true, zone = zone, qr = InvitationQr.encode(WhatsAppFixtures.DUMMY_QR))
        render("whatsapp-link-qr") { Home(detail = { WhatsAppPage(ui, actions) }) }
        compose.onNodeWithText("Waiting for you to scan the code with your primary phone.").assertIsDisplayed()
        compose.onNodeWithText("Scan with your primary phone").assertIsDisplayed()
        compose.onNodeWithContentDescription("QR code for WhatsApp on your primary phone").assertIsDisplayed()
        compose.onNodeWithText("Cancel").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun unlinkAsksFirst() {
        val ui = whatsAppPageUi(WhatsAppFixtures.state(), home = true, zone = zone, qr = null)
        render("whatsapp-unlink-confirm") {
            Home(detail = { OverlayHost(overlay = { UnlinkWhatsAppDialog({}, {}) }, onDismiss = {}) { WhatsAppPage(ui, actions) } })
        }
        compose.onNodeWithText(nl.digitalpals.link.domain.WhatsAppView.UNLINK_TITLE).assertIsDisplayed()
        compose.onNodeWithText("Unlink").assertIsDisplayed()
    }

    // ---- New message and search -------------------------------------------------------------------

    @Test
    @Config(qualifiers = COVER)
    fun newMessageOnWhatsApp() {
        render("whatsapp-new-message") {
            Home(detail = {
                NewMessageScreen(
                    UiFixtures.newMessage(to = "06 1234 5678", toName = "Anna de Vries"),
                    onBack = {}, onTo = {}, onText = {}, onSend = {}, onPickContact = {},
                    header = { NewMessageLaneHeader(MessageLane.WHATSAPP, WhatsAppView.LINKED_ROUTE, warn = false, onLane = {}) },
                    bottom = { WhatsAppLookupBar(WhatsAppLookupUi(canLook = true), {}, {}) },
                )
            })
        }
        compose.onNodeWithText("WhatsApp · linked to your primary phone").assertIsDisplayed()
        compose.onNodeWithText("Next").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun newMessageAsText() {
        render("whatsapp-new-message-text") {
            Home(detail = {
                NewMessageScreen(
                    UiFixtures.newMessage(),
                    onBack = {}, onTo = {}, onText = {}, onSend = {}, onPickContact = {},
                    header = { NewMessageLaneHeader(MessageLane.TEXTS, "Goes as a text from the Gateway's mobile number.", warn = false, onLane = {}) },
                )
            })
        }
        compose.onNodeWithText("31/70").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun searchFindsWhatsApp() {
        val hits = listOf(
            WhatsAppSearchHit(CHATS.getValue(ANNA)),
            WhatsAppSearchHit(CHATS.getValue(TEXEL), WhatsAppFixtures.TEXEL_MESSAGES[1]),
        )
        val search = UiFixtures.search(active = true, query = "an").copy(
            whatsApp = whatsAppSearchRows(hits, UiFixtures.BOOK, zone, today),
            whatsAppShown = true,
        )
        render("whatsapp-search") { Home(search = search) }
        compose.onNodeWithText("WhatsApp").assertExists()
        compose.onNodeWithText("I can take two on the car").assertIsDisplayed()
    }

    // ---- unfolded ---------------------------------------------------------------------------------

    @Test
    @Config(qualifiers = UNFOLDED)
    fun unfoldedChatBesideTheLane() {
        val s = WhatsAppFixtures.state()
        val ui = chatUi(s, ANNA)
        render("whatsapp-unfolded") {
            Home(twoPane = true, messages = { Lanes(MessageLane.WHATSAPP, s, selected = ANNA) }, detail = { Chat(ui, onBack = null) })
        }
        compose.onAllNodesWithText("Anna de Vries").onFirst().assertIsDisplayed()
        compose.onNodeWithText("Parking the bike, almost there").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = UNFOLDED)
    fun unfoldedOffline() {
        val s = WhatsAppFixtures.state(status = WhatsAppFixtures.status(state = "disconnected"))
        val ui = chatUi(s, ANNA, text = "Running 5 min late")
        render("whatsapp-unfolded-offline") {
            Home(twoPane = true, messages = { Lanes(MessageLane.WHATSAPP, s, selected = ANNA) }, detail = { Chat(ui, onBack = null) })
        }
        compose.onNodeWithText("WhatsApp isn't connected right now. Nothing will be sent.").assertIsDisplayed()
        compose.onNodeWithText("Text Anna instead").assertIsDisplayed()
        compose.onAllNodesWithText("Not connected · Link reconnects by itself").onFirst().assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = UNFOLDED)
    fun unfoldedPage() {
        val ui = whatsAppPageUi(WhatsAppFixtures.state(), home = true, zone = zone, qr = null)
        render("whatsapp-settings-unfolded") {
            Home(twoPane = true, detail = { WhatsAppPage(ui, actions.let { WhatsAppPageActions(null, {}, it.link, it.cancelLink, it.unlink, it.paused, it.readReceipts, it.dismissError) }) })
        }
        compose.onNodeWithText("This link").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun sendIsOffWhileNotConnected() {
        val s = WhatsAppFixtures.state(status = WhatsAppFixtures.status(state = "connecting"))
        val ui = chatUi(s, ANNA, text = "Hello")
        render("whatsapp-chat-connecting") { Home(detail = { Chat(ui) }) }
        compose.onNodeWithText("WhatsApp is connecting. Your draft stays here.").assertIsDisplayed()
        compose.onNodeWithContentDescription("Send on WhatsApp").assertExists()
        // No quick replies while it can't send.
        compose.onNodeWithText("On my way").assertDoesNotExist()
        assert(!ui.sendEnabled)
        assert(Duration.between(NOW, Instant.parse("2026-12-10T08:45:00Z")).isZero)
    }

    // ---- photos and reply suggestions -------------------------------------------------------------

    /** A made-up picture: a canal at dusk, drawn here and kept in memory. */
    private fun picture(w: Int, h: Int, warm: Boolean = true): nl.digitalpals.link.domain.WhatsAppPhotoLoad.Ready {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        p.shader = android.graphics.LinearGradient(0f, 0f, 0f, h * 0.6f, if (warm) 0xFFFFB26B.toInt() else 0xFF7FB8E6.toInt(), if (warm) 0xFFE0607E.toInt() else 0xFFCFE8F7.toInt(), android.graphics.Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w.toFloat(), h * 0.6f, p)
        p.shader = android.graphics.LinearGradient(0f, h * 0.6f, 0f, h.toFloat(), 0xFF2E6F8E.toInt(), 0xFF173A52.toInt(), android.graphics.Shader.TileMode.CLAMP)
        c.drawRect(0f, h * 0.6f, w.toFloat(), h.toFloat(), p)
        p.shader = null
        p.color = if (warm) 0xFFFFE7A8.toInt() else 0xFFFFFFFF.toInt()
        c.drawCircle(w * 0.72f, h * 0.38f, h * 0.09f, p)
        p.color = 0xFF3B2A22.toInt()
        c.drawRect(w * 0.18f, h * 0.56f, w * 0.46f, h * 0.63f, p)
        c.drawRect(w * 0.30f, h * 0.40f, w * 0.315f, h * 0.56f, p)
        val out = java.io.ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
        return nl.digitalpals.link.domain.WhatsAppPhotoLoad.Ready(out.toByteArray(), w, h)
    }

    private fun photoMessage(n: Int, chat: String, caption: String?, at: String, out: Boolean = false, available: Boolean? = true, sender: nl.digitalpals.link.api.WhatsAppSender? = null) =
        nl.digitalpals.link.api.WhatsAppMessage(
            messageId = WhatsAppFixtures.messageId(n), chatId = chat, version = n.toLong(),
            direction = if (out) "outbound" else "inbound", kind = "photo", text = caption, sender = sender,
            status = if (out) "delivered" else "received", origin = if (out) "link" else null,
            sentBy = if (out) nl.digitalpals.link.api.HandledBy(deviceId = UiFixtures.SELF, name = "Fold") else null,
            createdAt = at, sentAt = if (out) at else null, photoAvailable = available,
        )

    /** Anna's chat with photos: one she sent with a caption, one sent from here, one still sending. */
    private fun annaWithPhotos(): WhatsAppUiState {
        val hers = photoMessage(16, ANNA, "The boat is here!", "2026-12-10T08:42:00Z")
        val mine = photoMessage(17, ANNA, null, "2026-12-10T08:43:00Z", out = true)
        val sending = WhatsAppPending("2d1f6d74-83b2-4e5e-9f50-4b3d8c9e0fb2", ANNA, null, "Almost there", NOW.minusSeconds(20), WhatsAppPending.State.SENDING, epoch = WhatsAppFixtures.ACCOUNT.linkedAt, photo = true)
        val base = WhatsAppFixtures.state(pending = listOf(sending))
        val thread = base.threads.getValue(ANNA)
        return base.copy(
            chats = base.chats + (ANNA to base.chats.getValue(ANNA).copy(lastMessage = mine, lastActivityAt = mine.createdAt)),
            threads = base.threads + (ANNA to thread.copy(messages = thread.messages + listOf(hers, mine).associateBy { it.messageId })),
            photos = mapOf(
                hers.messageId to picture(1200, 900),
                mine.messageId to picture(900, 1200, warm = false),
                "pending:${sending.key}" to picture(1200, 800),
            ),
        )
    }

    @Test
    @Config(qualifiers = COVER)
    fun chatWithPhotos() {
        val ui = chatUi(annaWithPhotos(), ANNA)
        render("whatsapp-chat-photos") { Home(detail = { Chat(ui) }) }
        compose.onNodeWithText("The boat is here!").assertIsDisplayed()
        compose.onAllNodes(hasContentDescription("Photo")).assertCountEquals(3)
        compose.onNodeWithText("Sending…").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun photosLinkCantShowSaySo() {
        val loading = photoMessage(16, ANNA, null, "2026-12-10T08:42:00Z")
        val gone = photoMessage(17, ANNA, "From last week", "2026-12-10T08:43:00Z")
        val failed = photoMessage(18, ANNA, null, "2026-12-10T08:43:30Z")
        val older = photoMessage(19, ANNA, null, "2026-12-10T08:44:00Z", available = null)
        val base = WhatsAppFixtures.state()
        val thread = base.threads.getValue(ANNA)
        val s = base.copy(
            threads = base.threads + (ANNA to thread.copy(messages = thread.messages + listOf(loading, gone, failed, older).associateBy { it.messageId })),
            photos = mapOf(
                loading.messageId to nl.digitalpals.link.domain.WhatsAppPhotoLoad.Loading,
                gone.messageId to nl.digitalpals.link.domain.WhatsAppPhotoLoad.Gone,
                failed.messageId to nl.digitalpals.link.domain.WhatsAppPhotoLoad.Failed,
            ),
        )
        render("whatsapp-chat-photo-states") { Home(detail = { Chat(chatUi(s, ANNA)) }) }
        compose.onNodeWithContentDescription("Loading the photo").assertIsDisplayed()
        compose.onNodeWithText("No longer on Link · Open it on your primary phone").assertIsDisplayed()
        compose.onNodeWithText("Couldn't load it · Tap to try again").assertIsDisplayed()
        // An older server's photo keeps its placeholder.
        compose.onNodeWithText("Open it on your primary phone").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun groupPhotoInline() {
        val base = WhatsAppFixtures.state(typing = mapOf(TEXEL to WhatsAppFixtures.NOOR_TYPING))
        val thread = base.threads.getValue(TEXEL)
        val photo = thread.messages.values.single { it.kind == "photo" }.copy(photoAvailable = true, text = "Our cottage")
        val s = base.copy(
            threads = base.threads + (TEXEL to thread.copy(messages = thread.messages + (photo.messageId to photo))),
            photos = mapOf(photo.messageId to picture(1200, 900, warm = false)),
        )
        render("whatsapp-chat-group-photos") { Home(detail = { Chat(chatUi(s, TEXEL)) }) }
        compose.onNodeWithText("Our cottage").assertIsDisplayed()
        compose.onNodeWithContentDescription("Photo").assertIsDisplayed()
        compose.onNodeWithText("Open it on your primary phone").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = COVER)
    fun photosPickedWithTheirCaptions() {
        val pics = listOf(picture(1200, 900), picture(900, 1200, warm = false), picture(1200, 1200))
        val picked = pics.mapIndexed { i, p ->
            nl.digitalpals.link.domain.WhatsAppAttachment("a$i", p.jpeg, p.width, p.height, if (i == 1) "The view from the bridge" else "")
        }
        val s = WhatsAppFixtures.state().copy(attachments = mapOf(ANNA to picked))
        val ui = whatsAppChatUi(s, s.chats.getValue(ANNA), UiFixtures.BOOK, UiFixtures.SELF, "", smsReady = true, textsDot = false, now = NOW, zone = zone, today = today, selected = "a1")
        render("whatsapp-chat-attach") { Home(detail = { Chat(ui) }) }
        assertEquals("The view from the bridge", ui.text)
        assert(ui.sendEnabled)
        compose.onNodeWithText("3 photos, each its own message · caption for photo 2").assertIsDisplayed()
        compose.onNodeWithContentDescription("Send 3 photos on WhatsApp").assertExists()
        compose.onNodeWithText("The view from the bridge").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = UNFOLDED)
    fun messageLinksWhatsApp() {
        val chat = chatUi(WhatsAppFixtures.state(), ANNA)
        val bubbles = chat.items.filterIsInstance<WhatsAppItem.Bubble>()
        val destination = "https://www.example.com/payreq/m/abcDEF01-23456z?ref=a%20b&n=2#details"
        val body = "🛶 Here’s the link for our tickets. $destination"
        val items = listOf(
            bubbles.first { it.outgoing }.copy(text = "Meet at https://example.com/boat"),
            bubbles.first { !it.outgoing }.copy(text = body),
        )
        render("links-whatsapp") { Home(twoPane = true, detail = { Chat(chat.copy(items = items), onBack = null) }) }
        compose.onNodeWithText(body, useUnmergedTree = true).assertIsDisplayed().performFirstLinkClick()
        assertEquals(destination, shadowOf(compose.activity.application).nextStartedActivity.dataString)
    }

    @Test
    @Config(qualifiers = COVER)
    fun messageLinksTexts() {
        val destination = "https://example.com/trains"
        val body = "Timetable: $destination"
        val bubble = ThreadItem.Bubble("trip", "trip", null, true, body, "09:15", Tone.NORMAL)
        val state = UiFixtures.conversation(contacts = UiFixtures.CONTACTS).copy(items = listOf(bubble))
        render("links-texts") {
            Home(detail = {
                ConversationScreen(state, {}, {}, {}, {}, { _, _ -> }, onDeleteBubble = {})
            })
        }
        compose.onNodeWithText(body, useUnmergedTree = true).assertIsDisplayed().performFirstLinkClick()
        assertEquals(destination, shadowOf(compose.activity.application).nextStartedActivity.dataString)
    }

    private fun SemanticsNodeInteraction.tapPhoto() {
        performTouchInput { click() }
        // A single tap takes effect once the double-tap zoom window has closed.
        compose.mainClock.advanceTimeBy(android.view.ViewConfiguration.getDoubleTapTimeout().toLong() + 50)
        compose.waitForIdle()
    }

    @Test
    @Config(qualifiers = UNFOLDED)
    fun aPhotoFullScreenUnfolded() {
        val photo = picture(900, 1200)
        render("photo-unfolded") {
            Home(twoPane = true, detail = {
                Chat(chatUi(annaWithPhotos(), ANNA), onBack = null)
                WhatsAppPhotoViewer(photo, "Anna de Vries", "Tickets: https://example.com/boat", {}, {}, {})
            })
        }
        val image = compose.onNodeWithContentDescription("Photo: Tickets: https://example.com/boat")
        image.assertWidthIsEqualTo(884.dp)
        compose.onNodeWithText("Save").assertDoesNotExist()
        image.tapPhoto()
        compose.onNodeWithText("Save").assertIsDisplayed()
        save("photo-controls-$theme")
        compose.onNodeWithText("Tickets: https://example.com/boat").performFirstLinkClick()
        assertEquals("https://example.com/boat", shadowOf(compose.activity.application).nextStartedActivity.dataString)
        image.tapPhoto()
        compose.onNodeWithText("Save").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = COVER)
    fun aPhotoFullScreen() {
        val photo = picture(1200, 900)
        var saved = false
        var shared = false
        var closed = false
        render("whatsapp-photo-viewer") {
            Home(detail = {
                Chat(chatUi(annaWithPhotos(), ANNA))
                WhatsAppPhotoViewer(photo, "Anna de Vries", "The boat is here!", { closed = true }, { saved = true }, { shared = true })
            })
        }
        compose.onNodeWithContentDescription("Photo: The boat is here!").assertWidthIsEqualTo(412.dp).tapPhoto()
        compose.onNodeWithText("Save").assertIsDisplayed().performClick()
        compose.onNodeWithText("Share").assertIsDisplayed().performClick()
        compose.onNodeWithContentDescription("Close the photo").assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(true, saved)
            assertEquals(true, shared)
            assertEquals(true, closed)
        }
    }

    @Test
    @Config(qualifiers = COVER)
    fun suggestedReplies() {
        val last = WhatsAppFixtures.ANNA_MESSAGES.last()
        val s = WhatsAppFixtures.state().copy(
            suggestOn = true,
            suggestion = nl.digitalpals.link.domain.WhatsAppSuggestion(ANNA, last.messageId, last.version, listOf("Almost there!", "Can you wave?")),
        )
        val ui = chatUi(s, ANNA)
        render("whatsapp-chat-suggestions") { Home(detail = { Chat(ui) }) }
        compose.onNodeWithText(nl.digitalpals.link.domain.WhatsAppReplyRules.LABEL).assertIsDisplayed()
        compose.onNodeWithText("Can you wave?").assertIsDisplayed()
        // With a draft, or for an older version of the message, they don't show.
        assertEquals(emptyList<String>(), chatUi(s, ANNA, text = "On").suggestions)
        assertEquals(emptyList<String>(), chatUi(s.copy(suggestion = s.suggestion!!.copy(version = 1)), ANNA).suggestions)
        assertEquals(emptyList<String>(), chatUi(s.copy(suggestOn = false), ANNA).suggestions)
    }

    @Test
    @Config(qualifiers = COVER_TALL)
    fun aGeminiEraOptInAsksAgainForOpenAi() {
        render("whatsapp-suggest-renew") {
            Home(detail = {
                ThisPhoneScreen(UiFixtures.thisPhone(), {}, {}, {}, {}, {}, page = Opened.Local.APP, whatsapp = {
                    WhatsAppPreferences(notify = true, suggest = false, onNotify = {}, onSuggest = {}, renew = true)
                })
            })
        }
        compose.onNodeWithText(nl.digitalpals.link.domain.WhatsAppReplyRules.RENEW_BODY).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun suggestionsAskFirst() {
        val ui = whatsAppPageUi(WhatsAppFixtures.state(), home = true, zone = zone, qr = null)
        render("whatsapp-suggest-confirm") {
            Home(detail = { OverlayHost(overlay = { SuggestRepliesDialog({}, {}) }, onDismiss = {}) { WhatsAppPage(ui, actions) } })
        }
        compose.onNodeWithText(nl.digitalpals.link.domain.WhatsAppReplyRules.CONFIRM_TITLE).assertIsDisplayed()
        compose.onNodeWithText("Turn on").assertIsDisplayed()
    }
}
