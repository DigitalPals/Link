package nl.digitalpals.link.ui

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import nl.digitalpals.link.api.EndReason
import nl.digitalpals.link.api.Vocabulary
import nl.digitalpals.link.domain.LiveStage
import nl.digitalpals.link.domain.ReceptionistRules
import nl.digitalpals.link.domain.AiRules
import nl.digitalpals.link.domain.AppointmentRules
import nl.digitalpals.link.domain.AssistantLiveRules
import nl.digitalpals.link.domain.CallbackRules
import nl.digitalpals.link.domain.QuietHoursRules
import nl.digitalpals.link.domain.ConversationSearchRules
import nl.digitalpals.link.domain.SummaryActionRules
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.io.File
import java.time.Instant
import nl.digitalpals.link.domain.PendingSend
import nl.digitalpals.link.domain.SmsRules
import java.io.FileOutputStream
import nl.digitalpals.link.api.AndroidAppRelease
import nl.digitalpals.link.api.GatewayStatus
import nl.digitalpals.link.api.GatewaySwitches
import nl.digitalpals.link.api.QuietHours
import nl.digitalpals.link.api.QuietHoursPatch
import nl.digitalpals.link.domain.AddressText
import nl.digitalpals.link.domain.GatewayRules
import nl.digitalpals.link.domain.AvatarSpec
import nl.digitalpals.link.domain.CallRules
import nl.digitalpals.link.domain.CallUi
import nl.digitalpals.link.domain.ContactIndex
import nl.digitalpals.link.domain.LineStatus
import nl.digitalpals.link.domain.LinkTiles
import nl.digitalpals.link.domain.DialingProfile
import nl.digitalpals.link.domain.PhoneFormat
import nl.digitalpals.link.domain.RecentRow
import nl.digitalpals.link.domain.ServerAddress
import nl.digitalpals.link.domain.StatusRules
import nl.digitalpals.link.domain.VocabularyRules
import nl.digitalpals.link.qr.InvitationQr
import nl.digitalpals.link.store.AddressChangeState
import nl.digitalpals.link.store.GatewayNotice
import nl.digitalpals.link.store.GatewayOutcome
import nl.digitalpals.link.store.GatewayState
import nl.digitalpals.link.store.SettingsState
import nl.digitalpals.link.store.PhonesState
import nl.digitalpals.link.domain.PhonesRules
import nl.digitalpals.link.domain.PixelManagementRules
import nl.digitalpals.link.domain.TranscriptRules
import nl.digitalpals.link.store.StatusState
import nl.digitalpals.link.store.TranscriptView
import nl.digitalpals.link.api.Direction
import nl.digitalpals.link.store.VocabularyView
import nl.digitalpals.link.ui.UiFixtures.ANSWERED_ELSEWHERE
import nl.digitalpals.link.ui.UiFixtures.CALLER_HUNG_UP
import nl.digitalpals.link.ui.UiFixtures.CALLING
import nl.digitalpals.link.ui.UiFixtures.CONNECTED
import nl.digitalpals.link.ui.UiFixtures.ENDED
import nl.digitalpals.link.ui.UiFixtures.T0
import nl.digitalpals.link.ui.theme.LinkTheme
import nl.digitalpals.link.update.UpdateBanner
import nl.digitalpals.link.update.UpdateDialog
import nl.digitalpals.link.update.UpdatePhase
import nl.digitalpals.link.update.UpdateRules
import nl.digitalpals.link.update.UpdateSettingsRow
import nl.digitalpals.link.update.UpdateState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Made-up contact photos (drawn, not real people) for Anna (1) and Bram (3); the others keep their initials. */
private object FakePhotos : PhotoSource {
    private val made = HashMap<Long, ImageBitmap>()

    private fun photo(id: Long): ImageBitmap? {
        val (top, bottom) = when (id) {
            1L -> 0xFF6A8CAF.toInt() to 0xFF2E4A62.toInt()
            3L -> 0xFF9DBF7A.toInt() to 0xFF4F6B35.toInt()
            else -> return null
        }
        return made.getOrPut(id) {
            val bmp = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            paint.shader = LinearGradient(0f, 0f, 0f, 96f, top, bottom, Shader.TileMode.CLAMP)
            canvas.drawRect(0f, 0f, 96f, 96f, paint)
            paint.shader = null
            paint.color = 0xFFF2DCC8.toInt()
            canvas.drawCircle(48f, 40f, 19f, paint)
            canvas.drawOval(RectF(14f, 66f, 82f, 130f), paint)
            bmp.asImageBitmap()
        }
    }

    override fun cached(contactId: Long): ImageBitmap? = photo(contactId)

    override suspend fun load(contactId: Long): ImageBitmap? = photo(contactId)

    override suspend fun contactFor(number: String): Long? = UiFixtures.BOOK.contactFor(number)?.id
}

private const val COVER = "w412dp-h915dp-xhdpi"
private const val UNFOLDED = "w884dp-h1104dp-xhdpi"

/**
 * The Galaxy Z Fold8's cover screen, folded: 1248×1972 px. At the default 420 dpi
 * that is 475×751 dp; with a larger display size (xxhdpi) 416×657 dp. Robolectric
 * draws no system bars, so the heights here are the window left between the status
 * bar (about 32 dp) and the gesture bar (about 24 dp), as HomeScreen's
 * systemBarsPadding leaves it on the phone.
 */
private const val FOLD8_COVER = "w475dp-h695dp-420dpi"
private const val FOLD8_COVER_TIGHT = "w416dp-h601dp-xxhdpi"

/** The cover screen's width, tall enough for the whole paired Gateway page in one picture (before and after). */
private const val COVER_WHOLE_PAGE = "w412dp-h2400dp-xhdpi"

/**
 * Renders every screen of the six boards with fixed state, in light and dark,
 * at the Fold's cover-screen size and unfolded. Pass
 * `-Dlink.screenshots.dir=/abs/path` to Gradle to save one PNG per screen and
 * theme (`keypad-light.png`). Uses a plain Application, so LinkApp, Firebase
 * and Linphone never start.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class)
class ScreenshotTest(private val theme: String) {
    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun themes(): List<Array<Any>> = listOf(arrayOf("light"), arrayOf("dark"))
    }

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val dark get() = theme == "dark"

    private fun render(name: String, fontScale: Float = 1f, photos: PhotoSource = PhotoSource.NONE, content: @Composable () -> Unit) {
        compose.setContent {
            LinkTheme(darkTheme = dark, dynamicColor = false) {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale), LocalPhotos provides photos) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) { content() }
                }
            }
        }
        compose.waitForIdle()
        save("$name-$theme")
    }

    /** Saves the window; with [popups], menus in their own windows are drawn over it where they show. */
    private fun save(name: String, popups: Boolean = false) {
        val dirPath = System.getProperty("link.screenshots.dir")?.takeIf { it.isNotBlank() } ?: return
        val dir = File(dirPath).apply { mkdirs() }
        var shot: Bitmap? = null
        compose.runOnUiThread {
            val view = compose.activity.window.decorView
            val bmp = Bitmap.createBitmap(view.width.coerceAtLeast(1), view.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            view.draw(canvas)
            if (popups) {
                val origin = IntArray(2).also(view::getLocationOnScreen)
                for (popup in windowRoots().filter { it !== view && it.isShown }) {
                    val at = IntArray(2).also(popup::getLocationOnScreen)
                    canvas.save()
                    canvas.translate((at[0] - origin[0]).toFloat(), (at[1] - origin[1]).toFloat())
                    popup.draw(canvas)
                    canvas.restore()
                }
            }
            shot = bmp
        }
        FileOutputStream(File(dir, "$name.png")).use { out -> shot?.compress(Bitmap.CompressFormat.PNG, 100, out) }
    }

    /** Every window's root view (the framework's own list; Robolectric runs the real one). */
    private fun windowRoots(): List<View> {
        val global = Class.forName("android.view.WindowManagerGlobal")
        val instance = global.getMethod("getInstance").invoke(null)
        val views = global.getDeclaredField("mViews").apply { isAccessible = true }.get(instance)
        return (views as List<*>).filterIsInstance<View>()
    }

    // ---- home helpers ---------------------------------------------------------------------------

    /** The Link tab as HomeRoute builds it, read at GATEWAY_NOW. */
    private fun linkTab(
        status: StatusState = UiFixtures.status(UiFixtures.STATUS_GOOD),
        shared: SettingsState = UiFixtures.quietHours(UiFixtures.SETTINGS_SCHEDULED),
        gateway: GatewayState = UiFixtures.gateway(UiFixtures.GATEWAY_PAIRED),
        layout: LinkTiles.Layout = LinkTiles.DEFAULT,
        phones: Boolean = true,
        now: Long = UiFixtures.GATEWAY_NOW,
    ) = linkTabState(status, shared, gateway, layout, home = true, paused = false, phonesOffered = phones, nowMs = now, zone = UiFixtures.ZONE)

    @Composable
    private fun Home(
        tab: HomeTab,
        twoPane: Boolean = false,
        keypad: KeypadState = UiFixtures.keypad("0201234567"),
        /** On the cover screen: the keypad opened from Dial (unfolded it is the right pane anyway). */
        keypadOpen: Boolean = false,
        recents: RecentsUiState = UiFixtures.recents(),
        contacts: ContactsUiState = UiFixtures.contacts(),
        favourites: FavouritesUiState = UiFixtures.favourites(twoPane = twoPane),
        /** The assistant's live card on top of Calls (contract 4.16), 42 s in. */
        live: AssistantLiveUi? = null,
        unseen: Int = UiFixtures.UNSEEN,
        liveCall: String? = null,
        /** Home's bar while the assistant talks to a caller (contract 4.16). */
        assistantCall: String? = null,
        overlay: (@Composable () -> Unit)? = null,
        messages: (@Composable () -> Unit)? = null,
        detail: (@Composable () -> Unit)? = null,
        settingsList: (@Composable () -> Unit)? = null,
        notice: String? = null,
        banner: (@Composable () -> Unit)? = null,
        undo: UndoBar? = null,
        onDeleteRecent: ((RecentRow) -> Unit)? = null,
        /** The Pixel's signal in the search bar; null: no Gateway paired. */
        bars: StatusRules.Bars? = null,
        search: SearchUiState = UiFixtures.search(active = false),
        link: LinkTabUiState? = null,
        /** Unfolded, the Link tab's right pane while nothing is open. */
        linkPane: (@Composable () -> Unit)? = null,
    ) {
        val keypadScreen: @Composable () -> Unit = {
            KeypadScreen(
                keypad, {}, {}, {}, {}, {}, topGap = if (twoPane) 70.dp else 92.dp, onContacts = {}, onVoicemail = {},
                onMessage = {}, onAddContact = {}, onFavourite = {},
            )
        }
        HomeScreen(
            tab = tab,
            twoPane = twoPane,
            unseenMissed = unseen,
            unreadMessages = UiFixtures.SMS_UNREAD,
            messages = messages ?: { MessagesScreen(UiFixtures.inbox(), {}, {}) },
            detail = detail ?: if (keypadOpen && !twoPane) ({ KeypadPage(onBack = {}, keypad = keypadScreen) }) else null,
            onTab = {},
            liveCall = liveCall,
            assistantCall = assistantCall,
            keypad = keypadScreen,
            calls = {
                RecentsScreen(
                    recents, {}, {}, {}, {}, onDelete = onDeleteRecent,
                    showFilter = !twoPane,
                    header = {
                        live?.let { LiveAssistantCard(it, it.sinceMs + 42_000, {}, {}) }
                        FavouritesRow(favourites, {}, {}, {}, {})
                    },
                )
            },
            contacts = { ContactsScreen(contacts, {}) },
            link = { LinkTabScreen(link ?: linkTab(), {}, onSettings = {}, setupFirst = twoPane) },
            linkPane = linkPane ?: { StatusScreen(UiFixtures.status(UiFixtures.STATUS_GOOD), UiFixtures.GATEWAY_NOW, UiFixtures.ZONE, onBack = null) },
            searchBar = {
                LinkSearchBar(
                    search, {}, {}, {},
                    signal = bars?.let { b -> { SignalChip(b) {} } },
                    onSettings = {},
                    onNewMessage = if (tab == HomeTab.MESSAGES) ({}) else null,
                )
            },
            searchResults = if (search.active) ({ SearchResults(search, {}, {}) }) else null,
            // As HomeRoute: unfolded, All and Missed sit beside the Calls title.
            titleTrailing = if (twoPane && tab == HomeTab.CALLS) ({ CallsFilter(recents, {}, {}) }) else null,
            settingsList = settingsList,
            overlay = overlay,
            notice = notice,
            banner = banner,
            undo = undo,
        )
    }

    /** A finger on the row showing [text], part of the way to the start, not yet let go: the red shows under it. */
    private fun swipePartly(text: String) {
        compose.onAllNodesWithText(text, substring = true).onFirst().performTouchInput {
            down(Offset(width - 8f, centerY))
            repeat(10) { moveBy(Offset(-width * 0.035f, 0f)) }
        }
        compose.waitForIdle()
    }

    @Composable
    private fun Directory(current: Opened? = null, query: String = "") {
        SettingsDirectory(
            UiFixtures.thisPhone(), UiFixtures.ai(), {}, {}, current = current, query = query,
            whatsapp = true, pixelState = "Online", serverState = "Running",
        )
    }

    @Test
    @Config(qualifiers = COVER)
    fun settingsDirectory() {
        render("settings") { Home(HomeTab.CALLS, detail = { Directory() }) }
        compose.onNodeWithText("Connection").assertIsDisplayed()
        compose.onNodeWithText("All phones").assertIsDisplayed()
        compose.onNodeWithText("Link server").performScrollTo().assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w320dp-h740dp-xhdpi")
    fun settingsLargeText() {
        render("settings-large-text", fontScale = 1.4f) { Home(HomeTab.CALLS, detail = { Directory() }) }
        compose.onNodeWithText("Connection").assertIsDisplayed()
        compose.onNodeWithText("Link server").performScrollTo().assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun settingsSearch() {
        render("settings-search") { Home(HomeTab.CALLS, detail = { Directory(query = "server") }) }
        compose.onNodeWithText("Connection").assertIsDisplayed()
        compose.onNodeWithText("Link server").assertIsDisplayed()
        compose.onNodeWithText("Assistant").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = UNFOLDED)
    fun settingsUnfolded() {
        render("settings-unfolded") {
            Home(HomeTab.CALLS, twoPane = true, settingsList = { Directory(Opened.QuietHours) }, detail = {
                QuietHoursScreen(UiFixtures.ai(), onBack = null, onMode = {}, onPickTime = {}, onFavouritesRing = {}, onAssistantAnswers = {})
            })
        }
        compose.onNodeWithText("Search settings").assertIsDisplayed()
        compose.onNodeWithText("Let favourites ring").assertIsDisplayed()
        compose.onNodeWithText("Let the assistant answer").assertIsDisplayed()
        compose.onNodeWithContentDescription("Dial").assertDoesNotExist()
    }

    @Composable
    private fun ThisPhone(
        state: ThisPhoneUiState = UiFixtures.thisPhone(),
        twoPane: Boolean = false,
        updates: (@Composable () -> Unit)? = null,
        overlay: (@Composable () -> Unit)? = null,
        section: Opened.Local = if (updates != null) Opened.Local.APP else Opened.Local.CONNECTION,
    ) {
        Home(
            HomeTab.CALLS, twoPane = twoPane, unseen = 0, overlay = overlay,
            settingsList = if (twoPane) ({ Directory(section) }) else null,
            detail = {
                ThisPhoneScreen(
                    state, {}, {}, {}, {}, {}, onBack = if (twoPane) null else ({}), page = section, updates = updates,
                    onEditDashboard = {}, whatsapp = { WhatsAppPreferences(true, false, {}, {}) },
                )
            },
        )
    }

    /** Settings over the tab on the cover, beside the directory unfolded. */
    @Composable
    private fun LinkPage(twoPane: Boolean = false, overlay: (@Composable () -> Unit)? = null, selected: Opened? = null, page: @Composable () -> Unit) {
        Home(HomeTab.LINK, twoPane = twoPane, unseen = 0, overlay = overlay, detail = page, settingsList = if (twoPane) ({ Directory(selected) }) else null)
    }

    /** Settings › Pixel Gateway on the cover screen, as HomeRoute shows it. */
    @Composable
    private fun Gateway(
        state: GatewayState,
        now: Long = UiFixtures.GATEWAY_NOW,
        checks: List<GatewayRules.Check> = GatewayRules.checks(wifi = true, vpn = false, address = ServerAddress.Kind.HOME),
        twoPane: Boolean = false,
        overlay: (@Composable () -> Unit)? = null,
        /** The shared settings for Battery care on the paired page; null: none (an older Link). */
        care: SettingsState? = null,
        /** The Pixel's health from GET /v1/status on the paired page; null: none. */
        health: StatusState? = null,
    ) {
        LinkPage(twoPane = twoPane, overlay = overlay, selected = Opened.Gateway) {
            GatewayPage(
                state, now, UiFixtures.ZONE, checks, GatewayActions(),
                batteryCare = care?.let { c -> { BatteryCareSection(c) {} } },
                pixelHealth = health?.let { h -> { PixelHealthCards(h, now, part = PixelPart.WIDGETS, zone = UiFixtures.ZONE) } },
                pixelChart = health?.let { h -> { PixelHealthCards(h, now, part = PixelPart.CHART, zone = UiFixtures.ZONE) } },
            )
        }
    }

    /** Settings › Link server. */
    @Composable
    private fun Server(
        status: StatusState = UiFixtures.status(UiFixtures.STATUS_GOOD),
        twoPane: Boolean = false,
    ) {
        LinkPage(twoPane = twoPane, selected = Opened.Server) {
            ServerPage(status, UiFixtures.GATEWAY_NOW, UiFixtures.ZONE, onBack = if (twoPane) null else ({}), eventLog = { shape -> EventLogRow(shape) {} })
        }
    }

    // ---- board 1: sign in -----------------------------------------------------------------------

    @Test
    @Config(qualifiers = COVER)
    fun welcome() {
        render("welcome") { WelcomeScreen(deviceName = "Galaxy Z Fold8", onScan = {}, onEnterCode = {}) }
        compose.onNodeWithText("Connect at home").assertIsDisplayed()
        compose.onNodeWithText("Scan enrollment code").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun welcomeError() {
        render("welcome-error") {
            WelcomeScreen(
                deviceName = "Galaxy Z Fold8",
                onScan = {},
                onEnterCode = {},
                error = "That code didn't work. Codes work once and expire after 10 minutes. Make a new one on the server.",
            )
        }
        compose.onNodeWithText("That code didn't work", substring = true).assertExists()
    }

    @Test
    @Config(qualifiers = COVER)
    fun enterCode() {
        render("enter-code") {
            EnterCodeScreen(
                state = EnterCodeState(address = "192.168.30.5", code = "7KQ4-MZ2X-9TPH", pinPrefix = "q3Vx Tz8L Ka2M"),
                onAddressChange = {}, onCodeChange = {}, onConnect = {}, onPinMatches = {}, onPinDifferent = {}, onBack = {},
            )
        }
        compose.onNodeWithText("Key matches, enroll").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun enterCodeLargeText() {
        render("enter-code-large-text", fontScale = 1.3f) {
            EnterCodeScreen(
                state = EnterCodeState(address = "192.168.30.5", code = "7KQ4-MZ2X-9TPH", pinPrefix = "q3Vx Tz8L Ka2M"),
                onAddressChange = {}, onCodeChange = {}, onConnect = {}, onPinMatches = {}, onPinDifferent = {}, onBack = {},
            )
        }
        compose.onNodeWithText("Key is different").assertExists()
    }

    @Test
    @Config(qualifiers = COVER)
    fun enterCodeError() {
        render("enter-code-error") {
            EnterCodeScreen(
                state = EnterCodeState(address = "192.168.30.5", code = "7KQ4-MZ2X-9TPH", error = "This isn't your Link server."),
                onAddressChange = {}, onCodeChange = {}, onConnect = {}, onPinMatches = {}, onPinDifferent = {}, onBack = {},
            )
        }
        compose.onNodeWithText("This isn't your Link server.").assertExists()
    }

    // ---- connect at home (section 6) ---------------------------------------------------------------

    private val homeServer = nl.digitalpals.link.store.FoundServer("https://192.168.30.5:8443/", "q3VxTz8LKa2MbP0uYc7Wd1Ne5Rf9Gh3Jk6Lm2Np4Qs8")
    private val otherServer = nl.digitalpals.link.store.FoundServer("https://10.42.0.70:8443/", "q3VxTz8LKa2MbP0uYc7Wd1Ne5Rf9Gh3Jk6Lm2Np4Qs8")

    private fun atHome(name: String, state: nl.digitalpals.link.store.LanSetupState, fontScale: Float = 1f) =
        render(name, fontScale) { LanSetupScreen(state, LanSetupActions()) }

    @Test
    @Config(qualifiers = COVER)
    fun atHomeSearching() {
        atHome("at-home-searching", nl.digitalpals.link.store.LanSetupState())
        compose.onNodeWithText("Looking for Link on this Wi-Fi…").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun atHomeFound() {
        atHome("at-home-found", nl.digitalpals.link.store.LanSetupState(step = nl.digitalpals.link.store.LanStep.FOUND, server = homeServer))
        compose.onNodeWithText("Compare this key first").assertIsDisplayed()
        compose.onNodeWithText("q3Vx Tz8L Ka2M").assertIsDisplayed()
        compose.onNodeWithText("Key matches, connect").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun atHomeFoundUnfamiliarKey() {
        atHome("at-home-compare", nl.digitalpals.link.store.LanSetupState(step = nl.digitalpals.link.store.LanStep.FOUND, server = otherServer))
        compose.onNodeWithText("Compare this key first").assertIsDisplayed()
        compose.onNodeWithText("q3Vx Tz8L Ka2M").assertIsDisplayed()
        compose.onNodeWithText("Key is different").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun atHomeFoundLargeText() {
        atHome("at-home-compare-large-text", nl.digitalpals.link.store.LanSetupState(step = nl.digitalpals.link.store.LanStep.FOUND, server = otherServer), fontScale = 1.3f)
        compose.onNodeWithText("Key matches, connect").performScrollTo().assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun atHomeNotFound() {
        atHome("at-home-not-found", nl.digitalpals.link.store.LanSetupState(step = nl.digitalpals.link.store.LanStep.NOT_FOUND))
        compose.onNodeWithText("No Link server found").assertIsDisplayed()
        compose.onNodeWithText("Server IP address").assertIsDisplayed()
        compose.onNodeWithText("Check address").assertIsDisplayed()
        compose.onNodeWithText("Use an enrollment code").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun atHomeLocked() {
        atHome("at-home-locked", nl.digitalpals.link.store.LanSetupState(step = nl.digitalpals.link.store.LanStep.LOCKED, server = homeServer))
        compose.onNodeWithText("Link needs a PIN first").assertIsDisplayed()
        compose.onNodeWithText("Check again").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun atHomeCreatePin() {
        atHome(
            "at-home-create-pin",
            nl.digitalpals.link.store.LanSetupState(step = nl.digitalpals.link.store.LanStep.PIN, server = homeServer, stage = nl.digitalpals.link.store.PinStage.CREATE, entered = 3),
        )
        compose.onNodeWithText("Create a PIN").assertIsDisplayed()
        compose.onNodeWithContentDescription("3 of 6 digits entered").assertIsDisplayed()
        compose.onNodeWithContentDescription("Delete").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun atHomeEnterPinWrong() {
        atHome(
            "at-home-enter-pin-wrong",
            nl.digitalpals.link.store.LanSetupState(
                step = nl.digitalpals.link.store.LanStep.PIN,
                server = homeServer,
                stage = nl.digitalpals.link.store.PinStage.ENTER,
                error = nl.digitalpals.link.domain.LanPairing.WRONG_PIN,
            ),
        )
        compose.onNodeWithText("Enter the PIN").assertIsDisplayed()
        compose.onNodeWithText("That PIN isn't right. Try again.").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = FOLD8_COVER_TIGHT)
    fun atHomePinTight() {
        atHome(
            "at-home-pin-tight",
            nl.digitalpals.link.store.LanSetupState(step = nl.digitalpals.link.store.LanStep.PIN, server = homeServer, stage = nl.digitalpals.link.store.PinStage.CONFIRM, entered = 6, busy = true),
        )
        compose.onNodeWithContentDescription("Checking").assertIsDisplayed()
        compose.onNodeWithContentDescription("0").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun permissions() {
        render("permissions") {
            PermissionsScreen(
                state = PermissionsState(
                    granted = setOf(PermissionItem.NOTIFICATIONS, PermissionItem.MICROPHONE),
                    enrolledAs = "Galaxy Z Fold8",
                    pushReady = true,
                    sipChecked = true,
                ),
                onAllow = {}, onLater = {}, onDone = {},
            )
        }
        compose.onNodeWithText("Enrolled as Galaxy Z Fold8").assertExists()
        compose.onNodeWithText("Contacts").assertExists()
    }

    // ---- board 2: keypad ------------------------------------------------------------------------

    @Test
    @Config(qualifiers = COVER)
    fun keypad() {
        render("keypad") { Home(HomeTab.CALLS, keypadOpen = true) }
        compose.onNodeWithText("020 123 4567").assertIsDisplayed()
        compose.onNodeWithText("Landline · calls out on your mobile number").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun keypadProfile() {
        val profile = DialingProfile.current
        val mobile = if (profile.isDutch) "0612345678" else "+32470123456"
        render("keypad-profile") { Home(HomeTab.CALLS, keypadOpen = true, keypad = UiFixtures.keypad(mobile)) }
        compose.onNodeWithText("Mobile · calls out on your mobile number").assertIsDisplayed()
        val key = compose.onNodeWithContentDescription("1").fetchSemanticsNode()
        assertEquals(profile.hasVoicemailShortcut, androidx.compose.ui.semantics.SemanticsActions.OnLongClick in key.config)
    }

    @Test
    @Config(qualifiers = COVER)
    fun keypadContact() {
        render("keypad-contact") {
            Home(HomeTab.CALLS, keypadOpen = true, keypad = UiFixtures.keypad("0612345678", contactName = "Anna de Vries", contactLabel = "Mobile", favourite = true))
        }
        compose.onNodeWithText("Anna de Vries · Mobile").assertIsDisplayed()
        // A contact's number: Message and Favourite (filled), no Add contact.
        compose.onNodeWithContentDescription("Remove from favourites").assertIsDisplayed()
        compose.onNodeWithText("Add contact").assertDoesNotExist()
        compose.onNodeWithContentDescription("Pick a contact").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun keypadEmergency() {
        render("keypad-emergency") { Home(HomeTab.CALLS, keypadOpen = true, keypad = UiFixtures.keypad("112")) }
        compose.onNodeWithText("Use phone app").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun keypadPaused() {
        render("keypad-paused") { Home(HomeTab.CALLS, keypadOpen = true, keypad = UiFixtures.keypad("06123", status = LineStatus.PAUSED)) }
        compose.onNodeWithText("This phone is paused on the server and won't ring.").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun keypadPinMismatch() {
        render("keypad-pin-mismatch") { Home(HomeTab.CALLS, keypadOpen = true, keypad = UiFixtures.keypad("", status = LineStatus.PIN_MISMATCH)) }
        compose.onNodeWithText("Server key changed.").assertIsDisplayed()
        compose.onNodeWithText("Hold 1 for voicemail").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun keypadReminderAndReturnToCall() {
        render("keypad-reminder") {
            Home(
                HomeTab.CALLS, keypadOpen = true,
                keypad = UiFixtures.keypad("", status = LineStatus.OFFLINE, permissionsMissing = true),
                liveCall = "Return to call · 06 1234 5678",
            )
        }
        compose.onNodeWithText("Return to call · 06 1234 5678").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun keypadLargeText() {
        render("keypad-large-text", fontScale = 1.3f) { Home(HomeTab.CALLS, keypadOpen = true, keypad = UiFixtures.keypad("112")) }
        compose.onNodeWithText("Use phone app").assertExists()
    }

    @Test
    @Config(qualifiers = UNFOLDED)
    fun homeUnfolded() {
        render("home-unfolded") {
            Home(HomeTab.CALLS, twoPane = true, keypad = UiFixtures.keypad("0612345678"), recents = UiFixtures.recents(selectedId = "c-2051"), unseen = 0)
        }
        compose.onNodeWithText("Mobile · calls out on your mobile number").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = UNFOLDED)
    fun homeUnfoldedSettings() {
        render("home-unfolded-this-phone") { ThisPhone(twoPane = true) }
        compose.onNodeWithText("Check connection").assertIsDisplayed()
        compose.onNodeWithText("Ringing & audio").assertIsDisplayed()
    }

    // ---- board 3: recents -----------------------------------------------------------------------

    // ---- the redesign: Calls, the Link tab and its pages (docs/design/android-redesign) ---------

    private val liveCard get() = AssistantLiveUi("Huisarts Jansen", sinceMs = T0)

    @Test
    @Config(qualifiers = COVER)
    fun calls() {
        render("calls", photos = FakePhotos) {
            Home(HomeTab.CALLS, bars = goodBars, recents = UiFixtures.recents(contacts = UiFixtures.BOOK, history = UiFixtures.ASSISTANT_HISTORY))
        }
        compose.onNodeWithContentDescription(SEARCH_ALL).assertIsDisplayed()
        compose.onNodeWithText("Favourites").assertIsDisplayed()
        compose.onNodeWithText("Anna · Mobile").assertIsDisplayed()
        compose.onNodeWithContentDescription("Dial").assertIsDisplayed()
        compose.onNodeWithContentDescription("Settings").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun callsAssistantLive() {
        render("calls-assistant-live", photos = FakePhotos) {
            Home(
                HomeTab.CALLS,
                bars = goodBars,
                live = liveCard,
                assistantCall = UiFixtures.ASSISTANT_BAR,
                recents = UiFixtures.recents(contacts = UiFixtures.BOOK, history = UiFixtures.ASSISTANT_HISTORY),
            )
        }
        compose.onNodeWithText(PICK_UP).assertIsDisplayed()
        // The card replaces the slim bar on Calls.
        compose.onNodeWithText(UiFixtures.ASSISTANT_BAR).assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = COVER)
    fun callsLargeText() {
        render("calls-large-text", fontScale = 1.3f, photos = FakePhotos) { Home(HomeTab.CALLS, bars = goodBars) }
        compose.onNodeWithText("Favourites").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = UNFOLDED)
    fun callsUnfolded() {
        render("calls-unfolded", photos = FakePhotos) {
            Home(
                HomeTab.CALLS,
                twoPane = true,
                bars = goodBars,
                live = liveCard,
                recents = UiFixtures.recents(contacts = UiFixtures.BOOK, history = UiFixtures.ASSISTANT_HISTORY),
            )
        }
        compose.onNodeWithText(PICK_UP).assertIsDisplayed()
        compose.onNodeWithContentDescription("1").assertIsDisplayed()
    }

    /** Design B's unfolded Calls (the board's “Unfolded”): the recents on the left, the call's person on the right with its summary card. */
    @Test
    @Config(qualifiers = UNFOLDED)
    fun callsUnfoldedPerson() {
        val summarised = UiFixtures.TRANSCRIPT_HISTORY.map { if (it.callId == "c-2051") it.copy(summary = "Dinner moves to Saturday at 19:00.") else it }
        val sections = UiFixtures.sections(entries = summarised, contacts = UiFixtures.CONTACTS)
        val recents = UiFixtures.recents(selectedId = "c-2051", contacts = UiFixtures.CONTACTS, history = summarised)
            .copy(summaries = nl.digitalpals.link.domain.RecentsRules.summaries(sections.flatMap { it.rows }, summarised))
        render("calls-unfolded-person", photos = FakePhotos) {
            Home(
                HomeTab.CALLS,
                twoPane = true,
                unseen = 0,
                recents = recents,
                detail = { PersonScreen(UiFixtures.person(compact = true, history = summarised), {}, {}, {}, onKeypad = {}) },
            )
        }
        compose.onAllNodesWithText("Dinner moves to Saturday at 19:00.").assertCountEquals(2)
        compose.onNodeWithText("More").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun link() {
        render("link") { Home(HomeTab.LINK) }
        compose.onNodeWithText("All good").assertIsDisplayed()
        compose.onNodeWithText("On your line").assertIsDisplayed()
        compose.onNodeWithText("Your setup").performScrollTo()
        compose.waitForIdle()
        save("link-scrolled-$theme")
        compose.onNodeWithText("Link Gateway").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun linkProblem() {
        val state = linkTab(status = UiFixtures.status(UiFixtures.STATUS_NO_SERVICE))
        render("link-problem") { Home(HomeTab.LINK, link = state) }
        compose.onAllNodesWithText(state.card.title).onFirst().assertIsDisplayed()
        compose.onNodeWithText(state.card.line).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun linkNoPixel() {
        // Calls and texts go only through the Pixel: without one paired, the chain shows it.
        val state = linkTab(status = UiFixtures.status(UiFixtures.STATUS_NO_GATEWAY), gateway = UiFixtures.gateway(UiFixtures.GATEWAY_EMPTY))
        render("link-no-pixel") { Home(HomeTab.LINK, link = state) }
        compose.onAllNodesWithText(state.card.title).onFirst().assertIsDisplayed()
        compose.onNodeWithText(state.card.line).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun linkCallsOff() {
        val good = UiFixtures.STATUS_GOOD
        val status = good.copy(line = good.line.copy(registration = "unknown"), gateway = good.gateway.copy(calls = GatewayStatus.ROUTE_OFF))
        val gateway = UiFixtures.GATEWAY_READY.copy(switches = GatewaySwitches(false, true), calls = GatewayStatus.ROUTE_OFF)
        val state = linkTab(status = UiFixtures.status(status), gateway = UiFixtures.gateway(gateway))
        render("link-calls-off") { Home(HomeTab.LINK, link = state) }
        compose.onNodeWithText(state.card.line).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun linkUnreachable() {
        render("link-unreachable") {
            Home(HomeTab.LINK, link = linkTab(status = UiFixtures.status(null, unreachable = true), shared = UiFixtures.quietHours(null)))
        }
        // The health card and the Link server's row both say so.
        compose.onAllNodesWithText("Can't reach the Link server").assertCountEquals(2).onFirst().assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun linkLargeText() {
        render("link-large-text", fontScale = 1.3f) { Home(HomeTab.LINK) }
        compose.onNodeWithText("All good").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = UNFOLDED)
    fun linkUnfolded() {
        render("link-unfolded") { Home(HomeTab.LINK, twoPane = true) }
        compose.onNodeWithText("All good").assertIsDisplayed()
        // Nothing open: Status is the right pane.
        compose.onNodeWithText("Good signal · 4G").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun linkTileEditor() {
        render("link-tile-editor") {
            ThisPhone(section = Opened.Local.APP, overlay = { TileEditorSheet(LinkTiles.toggle(LinkTiles.DEFAULT, LinkTiles.Id.TRANSCRIPTS), LinkTiles.Id.entries.toSet(), { _, _ -> }, {}) })
        }
        compose.onNodeWithContentDescription("Show Transcripts").assertIsDisplayed()
        compose.onNodeWithContentDescription("Hide Pixel texts").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun server() {
        render("server") { Server() }
        compose.onNodeWithText("Manage").performScrollTo()
        compose.waitForIdle()
        save("server-scrolled-$theme")
        compose.onNodeWithText("Event log").performScrollTo().assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = UNFOLDED)
    fun homeUnfoldedServer() {
        render("home-unfolded-server") { Server(twoPane = true) }
        compose.onNodeWithText("Manage").assertIsDisplayed()
        compose.onNodeWithText("Shared settings").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = COVER)
    fun callsSearchEverything() {
        render("calls-search", photos = FakePhotos) { Home(HomeTab.CALLS, search = UiFixtures.search("anna")) }
        compose.onNodeWithText("Favourites").assertIsDisplayed()
        compose.onNodeWithText("Texts").performScrollTo()
        compose.waitForIdle()
        save("calls-search-scrolled-$theme")
        compose.onNodeWithText("Texts").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun recents() {
        render("recents") { Home(HomeTab.CALLS, recents = UiFixtures.recents(expandedId = "c-2104")) }
        compose.onNodeWithText("Rang 24 s · the caller hung up").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun recentsContacts() {
        render("recents-contacts") {
            Home(HomeTab.CALLS, recents = UiFixtures.recents(expandedId = "c-2104", contacts = UiFixtures.CONTACTS))
        }
        compose.onNodeWithText("020 123 4567 · Work").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun recentsMissedOffline() {
        render("recents-missed-offline") { Home(HomeTab.CALLS, recents = UiFixtures.recents(missedOnly = true, offline = true)) }
        compose.onNodeWithText("Can't reach the Link server. Showing recents saved at 21:10.").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun recentsEmpty() {
        render("recents-empty") { Home(HomeTab.CALLS, recents = RecentsUiState(), unseen = 0) }
        compose.onNodeWithText("No calls yet").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun recentsLoading() {
        render("recents-loading") { Home(HomeTab.CALLS, recents = RecentsUiState(loading = true), unseen = 0) }
        compose.onAllNodesWithText("No calls yet").assertCountEquals(0)
    }

    // ---- board 4: incoming ----------------------------------------------------------------------

    @Test
    @Config(qualifiers = COVER)
    fun incoming() {
        render("incoming") { IncomingCallScreen(UiFixtures.ringing(), {}, {}, locked = true, onMessage = {}) }
        compose.onNodeWithText("Landline").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun incomingContact() {
        render("incoming-contact", photos = FakePhotos) {
            IncomingCallScreen(UiFixtures.ringing(number = "+31612345678", contacts = UiFixtures.CONTACTS), {}, {}, locked = true, onMessage = {})
        }
        compose.onNodeWithText("Anna de Vries").assertIsDisplayed()
        compose.onNodeWithText("06 1234 5678 · Mobile").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun incomingUnreachable() {
        render("incoming-unreachable") { IncomingCallScreen(UiFixtures.ringing(number = null, reachable = false), {}, {}, locked = true) }
        compose.onNodeWithText("Silence").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun incomingAnsweredElsewhere() {
        render("incoming-answered-elsewhere") { IncomingCallScreen(ANSWERED_ELSEWHERE, {}, {}, locked = true, endedAt = "21:04") }
        compose.onNodeWithText("Answered on another phone").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun incomingCallerHungUp() {
        render("incoming-missed") { IncomingCallScreen(CALLER_HUNG_UP, {}, {}, endedAt = "21:04") }
        compose.onNodeWithText("Missed call").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = UNFOLDED)
    fun incomingUnfolded() {
        render("incoming-unfolded") { IncomingCallScreen(UiFixtures.ringing(number = "+31612345678"), {}, {}, onMessage = {}, crease = crease) }
        compose.onNodeWithText("Mobile").assertIsDisplayed()
        assertBesideCrease(compose.onNodeWithText("06 1234 5678"), left = true)
        assertBesideCrease(compose.onNodeWithText("Decline"), left = false)
        assertBesideCrease(compose.onNodeWithText("Answer"), left = false)
    }

    // ---- board 5: in call -----------------------------------------------------------------------

    @Composable
    private fun InCall(call: CallUi, nowMs: Long, keypad: Boolean = false, sheet: Boolean = false, crease: Dp? = null) {
        InCallScreen(call, nowMs, keypad, sheet, {}, {}, {}, {}, {}, {}, {}, crease = crease)
    }

    /** Unfolded, the fold's crease: half of the 884 dp wide window. */
    private val crease = 442.dp

    /** [node] keeps to one side of the crease: the left with [left], else the right. */
    private fun assertBesideCrease(node: SemanticsNodeInteraction, left: Boolean) {
        val b = node.getUnclippedBoundsInRoot()
        if (left) assertTrue("right ${b.right} crosses the crease", b.right <= crease) else assertTrue("left ${b.left} crosses the crease", b.left >= crease)
    }

    @Test
    @Config(qualifiers = COVER)
    fun inCallCalling() {
        render("in-call-calling") { InCall(CALLING, T0) }
        compose.onNodeWithText("Calling…").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun inCallConnected() {
        render("in-call-connected") { InCall(CONNECTED, T0 + 192_000) }
        compose.onNodeWithText("03:12").assertIsDisplayed()
        compose.onNodeWithText("HD voice · G.722").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun inCallAudioPending() {
        // Answered and connected over SIP, while Link still waits for the Pixel's audio.
        render("in-call-audio-pending") { InCall(CONNECTED.copy(direction = Direction.INBOUND, number = "+31201234567", audioPending = true), T0 + 2_000) }
        compose.onNodeWithText("Connecting…").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun inCallContact() {
        render("in-call-contact", photos = FakePhotos) { InCall(CONNECTED.copy(name = "Anna de Vries", contactLabel = "Mobile"), T0 + 192_000) }
        compose.onNodeWithText("Anna de Vries").assertIsDisplayed()
        compose.onNodeWithText("06 1234 5678 · Mobile").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun inCallKeypad() {
        render("in-call-keypad") { InCall(CONNECTED.copy(muted = false, dtmf = "12#"), T0 + 245_000, keypad = true) }
        compose.onNodeWithText("04:05 · HD voice").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun inCallAudioOutput() {
        render("in-call-audio-output") { InCall(CONNECTED.copy(muted = false), T0 + 220_000, sheet = true) }
        compose.onNodeWithText("Audio output").assertIsDisplayed()
        compose.onNodeWithText("Not plugged in").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun inCallEnded() {
        render("in-call-ended") { InCall(ENDED, T0 + 751_000) }
        compose.onNodeWithText("Call ended · 12:31").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun inCallLargeText() {
        render("in-call-large-text", fontScale = 1.3f) { InCall(CONNECTED, T0 + 192_000) }
        compose.onNodeWithContentDescription("Hang up").assertExists()
    }

    @Test
    @Config(qualifiers = UNFOLDED)
    fun inCallUnfolded() {
        render("in-call-unfolded") { InCall(CONNECTED.copy(muted = false, route = UiFixtures.EARPIECE), T0 + 192_000, crease = crease) }
        compose.onNodeWithContentDescription("Audio output: Phone").assertExists()
        // Who on the left of the crease, the buttons on the right: nothing across it.
        assertBesideCrease(compose.onNodeWithText("06 1234 5678"), left = true)
        assertBesideCrease(compose.onNodeWithContentDescription("Mute"), left = false)
        assertBesideCrease(compose.onNodeWithContentDescription("Hang up"), left = false)
    }

    // ---- Status and the Pixel's signal bars (contract 4.11) ------------------------------------

    private val goodBars get() = StatusRules.bars(UiFixtures.STATUS_GOOD.gateway, stale = false)
    private val noServiceBars get() = StatusRules.bars(UiFixtures.STATUS_NO_SERVICE.gateway, stale = false)

    /** Status as HomeRoute shows it: over the Link tab on the cover screen (from its health card), its right pane unfolded. */
    @Composable
    private fun Status(state: StatusState, twoPane: Boolean = false) {
        Home(
            HomeTab.LINK,
            twoPane = twoPane,
            unseen = 0,
            link = linkTab(status = state),
            detail = if (twoPane) null else ({ StatusScreen(state, UiFixtures.GATEWAY_NOW, UiFixtures.ZONE, onBack = {}) }),
            linkPane = { StatusScreen(state, UiFixtures.GATEWAY_NOW, UiFixtures.ZONE, onBack = null) },
        )
    }

    @Test
    @Config(qualifiers = COVER)
    fun contactsSignal() {
        render("contacts-signal") { Home(HomeTab.CONTACTS, unseen = 0, bars = goodBars) }
        compose.onNodeWithContentDescription("Pixel signal: 3 of 4 bars, 4G").assertIsDisplayed()
        compose.onNodeWithContentDescription("Settings").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun recentsNoService() {
        render("recents-no-service") { Home(HomeTab.CALLS, bars = noServiceBars) }
        compose.onNodeWithContentDescription("Pixel: no mobile service").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun messagesSignalStale() {
        render("messages-signal-stale") { Home(HomeTab.MESSAGES, bars = goodBars!!.copy(dim = true)) }
        compose.onNodeWithContentDescription("Pixel signal: 3 of 4 bars, 4G, not current").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = UNFOLDED)
    fun homeUnfoldedSignal() {
        render("home-unfolded-signal") { Home(HomeTab.CONTACTS, twoPane = true, contacts = UiFixtures.contacts(), bars = goodBars) }
        compose.onNodeWithContentDescription("Pixel signal: 3 of 4 bars, 4G").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun status() {
        render("status") { Status(UiFixtures.status(UiFixtures.STATUS_GOOD)) }
        compose.onNodeWithText("Good signal · 4G").assertIsDisplayed()
        compose.onNodeWithText("RSRP\u00a0\u221298\u00a0dBm · RSRQ\u00a0\u221211\u00a0dB · SINR\u00a09\u00a0dB").assertIsDisplayed()
        // The 24-hour strip moved to the Gateway page.
        compose.onNodeWithContentDescription("No service for 5 minutes since 05:10").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = COVER)
    fun statusScrolled() {
        render("status-scrolled") { Status(UiFixtures.status(UiFixtures.STATUS_GOOD)) }
        compose.onNodeWithText("iPhone Duo").performScrollTo()
        compose.waitForIdle()
        save("status-scrolled-$theme")
        compose.onNodeWithText("Link 0.1.0 · since yesterday 21:00").assertExists()
        compose.onNodeWithText("Android · 0.13.0 (13) · Can ring").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun statusNoService() {
        render("status-no-service") { Status(UiFixtures.status(UiFixtures.STATUS_NO_SERVICE)) }
        compose.onNodeWithText("No service").assertIsDisplayed()
        compose.onNodeWithText("The Pixel has no mobile signal. Calls to your number go to voicemail.").performScrollTo()
        compose.waitForIdle()
        save("status-no-service-scrolled-$theme")
    }

    @Test
    @Config(qualifiers = COVER)
    fun statusNoGateway() {
        render("status-no-gateway") { Status(UiFixtures.status(UiFixtures.STATUS_NO_GATEWAY)) }
        compose.onNodeWithText("No Gateway paired").assertIsDisplayed()
        compose.onNodeWithText("Not connected").assertExists()
        compose.onNodeWithContentDescription("Pixel signal", substring = true).assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = COVER)
    fun statusNotCurrent() {
        render("status-not-current") { Status(UiFixtures.status(UiFixtures.STATUS_GOOD, ageS = 140, unreachable = true)) }
        compose.onNodeWithText("Link hasn't answered since 05:31. This is what it said then.").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun statusOlderLink() {
        render("status-older-link") { Status(StatusState(notFound = true)) }
        compose.onNodeWithText("Status needs a newer Link server").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun statusLargeText() {
        render("status-large-text", fontScale = 1.3f) { Status(UiFixtures.status(UiFixtures.STATUS_NO_SERVICE)) }
        compose.onNodeWithText("No service").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = UNFOLDED)
    fun homeUnfoldedStatus() {
        render("home-unfolded-status") { Status(UiFixtures.status(UiFixtures.STATUS_GOOD), twoPane = true) }
        compose.onNodeWithText("Good signal · 4G").assertIsDisplayed()
    }

    // ---- quiet hours (docs/server-settings.md, section A) -----------------------------------------

    /** Quiet hours as HomeRoute shows them: over the Link tab on the cover screen, its right pane unfolded. */
    @Composable
    private fun Quiet(state: SettingsState, twoPane: Boolean = false, overlay: (@Composable () -> Unit)? = null) {
        LinkPage(twoPane = twoPane, overlay = overlay, selected = Opened.QuietHours) {
            QuietHoursScreen(state, onBack = if (twoPane) null else ({}), onMode = {}, onPickTime = {}, onFavouritesRing = {}, onAssistantAnswers = {})
        }
    }

    @Test
    @Config(qualifiers = COVER)
    fun quietHoursOff() {
        render("quiet-hours-off") { Quiet(UiFixtures.quietHours(UiFixtures.SETTINGS_DEFAULT)) }
        compose.onNodeWithText("Off").assertIsDisplayed()
        compose.onNodeWithText("From").assertDoesNotExist()
        compose.onNodeWithText(QuietHoursRules.FOOTNOTE).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun quietHoursOn() {
        render("quiet-hours-on") { Quiet(UiFixtures.quietHours(UiFixtures.SETTINGS_ON)) }
        compose.onNodeWithText("On now").assertIsDisplayed()
        compose.onNodeWithText("From").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = COVER)
    fun quietHoursScheduled() {
        render("quiet-hours-scheduled") { Quiet(UiFixtures.quietHours(UiFixtures.SETTINGS_SCHEDULED)) }
        compose.onNodeWithText("On until 07:00").assertIsDisplayed()
        compose.onNodeWithText("22:30").assertIsDisplayed()
        compose.onNodeWithText("07:00").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun quietHoursScheduledLater() {
        render("quiet-hours-scheduled-later") { Quiet(UiFixtures.quietHours(UiFixtures.SETTINGS_LATER)) }
        compose.onNodeWithText("Starts at 22:30").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun quietHoursSending() {
        render("quiet-hours-sending") {
            Quiet(UiFixtures.quietHours(UiFixtures.SETTINGS_DEFAULT, sending = QuietHoursPatch(mode = QuietHours.SCHEDULED)))
        }
        compose.onNodeWithContentDescription("Saving").assertIsDisplayed()
        compose.onNodeWithText("From").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun quietHoursSendingKeepsTheStatus() {
        render("quiet-hours-sending-off") {
            Quiet(UiFixtures.quietHours(UiFixtures.SETTINGS_SCHEDULED, sending = QuietHoursPatch(mode = QuietHours.OFF)))
        }
        compose.onNodeWithContentDescription("Saving").assertIsDisplayed()
        compose.onNodeWithText("On until 07:00").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun quietHoursError() {
        render("quiet-hours-error") {
            Quiet(UiFixtures.quietHours(UiFixtures.SETTINGS_SCHEDULED, error = "Start and end can't be the same."))
        }
        compose.onNodeWithText("Start and end can't be the same.").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun quietHoursNotCurrent() {
        render("quiet-hours-not-current") { Quiet(UiFixtures.quietHours(UiFixtures.SETTINGS_SCHEDULED, unreachable = true)) }
        compose.onNodeWithText("Can't reach Link. This is what it said last.").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun quietHoursTimePicker() {
        render("quiet-hours-time-picker") {
            Quiet(UiFixtures.quietHours(UiFixtures.SETTINGS_SCHEDULED), overlay = { QuietTimeDialog(QuietTime.FROM, "22:30", {}, {}) })
        }
        compose.onNodeWithText("Set").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun quietHoursLargeText() {
        render("quiet-hours-large-text", fontScale = 1.3f) { Quiet(UiFixtures.quietHours(UiFixtures.SETTINGS_SCHEDULED)) }
        compose.onNodeWithText("On until 07:00").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = UNFOLDED)
    fun homeUnfoldedQuietHours() {
        render("home-unfolded-quiet-hours") { Quiet(UiFixtures.quietHours(UiFixtures.SETTINGS_SCHEDULED), twoPane = true) }
        compose.onNodeWithText("On until 07:00").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun keypadQuietHours() {
        render("keypad-quiet-hours") { Home(HomeTab.CALLS, keypadOpen = true, keypad = UiFixtures.keypad("", quietHours = true)) }
        compose.onNodeWithContentDescription("Quiet hours on: your phones won't ring").assertIsDisplayed()
        compose.onNodeWithText("Mobile · ready").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = FOLD8_COVER_TIGHT)
    fun fold8TightKeypadQuietHours() {
        render("fold8-tight-keypad-quiet-hours") { Home(HomeTab.CALLS, keypadOpen = true, keypad = UiFixtures.keypad("0612345678", quietHours = true)) }
        assertCallRowFits("Call 06 1234 5678")
        compose.onNodeWithContentDescription("Quiet hours on: your phones won't ring").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = UNFOLDED)
    fun homeUnfoldedKeypadQuietHours() {
        render("home-unfolded-keypad-quiet-hours") {
            Home(HomeTab.CALLS, twoPane = true, keypad = UiFixtures.keypad("", quietHours = true), recents = UiFixtures.recents(history = UiFixtures.QUIET_HISTORY))
        }
        compose.onNodeWithContentDescription("Quiet hours on: your phones won't ring").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun recentsQuietHours() {
        render("recents-quiet-hours") { Home(HomeTab.CALLS, recents = UiFixtures.recents(history = UiFixtures.QUIET_HISTORY, expandedId = "c-2310")) }
        compose.onNodeWithText("Missed · quiet hours").assertIsDisplayed()
        compose.onNodeWithText("23:10").assertIsDisplayed()
        compose.onNodeWithText("Didn't ring · quiet hours").assertIsDisplayed()
    }

    // ---- This phone (the redesign's “This phone”, was Settings) and sign out ------------------------

    @Test
    @Config(qualifiers = COVER)
    fun thisPhone() {
        render("this-phone") { ThisPhone() }
        compose.onNodeWithText("SIP account checked at 21:02").assertIsDisplayed()
        compose.onNodeWithText("Server reachable").assertIsDisplayed()
        // The address in use and its kind, and that Link picks it by itself (contract 3.1).
        compose.onNodeWithText("Home network").assertIsDisplayed()
        compose.onNodeWithText("10.42.0.40 · reachable").assertIsDisplayed()
        compose.onNodeWithText("Link picks the home network or Tailscale address by itself.").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun thisPhoneScrolled() {
        render("app-preferences") { ThisPhone(section = Opened.Local.APP) }
        compose.onNodeWithText("Sign out").performScrollTo()
        compose.waitForIdle()
        save("this-phone-scrolled-$theme")
        compose.onNodeWithText("Colours").assertIsDisplayed()
    }



    @Test
    @Config(qualifiers = COVER)
    fun thisPhoneWarnings() {
        render("this-phone-warnings") { ThisPhone(UiFixtures.thisPhone(reachable = false, paused = true, battery = false)) }
        compose.onNodeWithText("Can't reach server").assertExists()
    }

    @Test
    @Config(qualifiers = COVER)
    fun settingsRinging() {
        render("ringing") { ThisPhone(UiFixtures.thisPhone(battery = false), section = Opened.Local.RINGING) }
        compose.onNodeWithText("Battery optimised: Link may ring late or not at all").assertExists()
        compose.onNodeWithText("Speaker when unfolded").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun thisPhoneContactsOff() {
        render("this-phone-contacts-off") { ThisPhone(UiFixtures.thisPhone(contacts = false), section = Opened.Local.APP) }
        compose.onNodeWithText("Not allowed: numbers only").assertExists()
    }

    @Test
    @Config(qualifiers = COVER)
    fun thisPhoneSignOut() {
        render("this-phone-sign-out") {
            ThisPhone(section = Opened.Local.APP, overlay = { SignOutDialog(busy = false, onCancel = {}, onSignOut = {}) })
        }
        compose.onNodeWithText("Sign out of Link?").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun thisPhoneChangeAddress() {
        render("this-phone-change-address") {
            ThisPhone(
                overlay = {
                    ChangeAddressDialog(
                        AddressChangeState(previous = "100.101.102.103"),
                        onInput = {}, onUseAgain = {}, onCheck = {}, onSwitch = {}, onCancel = {},
                    )
                },
            )
        }
        compose.onNodeWithText("Change server address").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun thisPhoneChangeAddressConfirm() {
        render("this-phone-change-address-confirm") {
            ThisPhone(
                overlay = {
                    ChangeAddressDialog(
                        AddressChangeState(
                            step = AddressChangeState.Step.CONFIRM,
                            input = "100.101.102.103",
                            candidate = "https://100.101.102.103:8443/",
                            display = "100.101.102.103",
                            kind = ServerAddress.Kind.TAILSCALE,
                            pinPrefix = "q3Vx Tz8L Ka2M",
                        ),
                        onInput = {}, onUseAgain = {}, onCheck = {}, onSwitch = {}, onCancel = {},
                    )
                },
            )
        }
        compose.onNodeWithText("Switch").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun thisPhoneChangeAddressRefused() {
        render("this-phone-change-address-refused") {
            ThisPhone(
                overlay = {
                    ChangeAddressDialog(
                        AddressChangeState(input = "100.101.102.104", error = AddressText.PIN_MISMATCH),
                        onInput = {}, onUseAgain = {}, onCheck = {}, onSwitch = {}, onCancel = {},
                    )
                },
            )
        }
        compose.onNodeWithText(AddressText.PIN_MISMATCH).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun thisPhoneOfflineSignOut() {
        render("this-phone-offline-sign-out") {
            ThisPhone(
                UiFixtures.thisPhone(reachable = false),
                overlay = { OfflineSignOutDialog(UiFixtures.SELF, onCancel = {}, onSignOutHere = {}) },
            )
        }
        compose.onNodeWithText("link-callsvc device revoke ${UiFixtures.SELF}").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun thisPhoneLargeText() {
        render("this-phone-large-text", fontScale = 1.3f) { ThisPhone() }
        compose.onNodeWithText("Galaxy Z Fold8").assertExists()
    }

    // ---- Settings › Gateway (docs/design/gateway-settings) ---------------------------------------

    @Test
    @Config(qualifiers = COVER)
    fun gatewayEmpty() {
        render("gateway-empty") { Gateway(UiFixtures.gateway(UiFixtures.GATEWAY_EMPTY)) }
        compose.onNodeWithText("No gateway yet").assertIsDisplayed()
        compose.onNodeWithText("Add gateway").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun gatewayUnavailable() {
        render("gateway-unavailable") { Gateway(GatewayState(notFound = true)) }
        compose.onNodeWithText("Link isn't set up for a Gateway").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun gatewayLoading() {
        render("gateway-loading") { Gateway(GatewayState()) }
        compose.onNodeWithContentDescription("Checking…").assertExists()
    }

    @Test
    @Config(qualifiers = COVER)
    fun gatewayNotAtHome() {
        render("gateway-not-at-home") {
            Gateway(
                UiFixtures.gateway(UiFixtures.GATEWAY_EMPTY).copy(pairAtHome = true),
                checks = GatewayRules.checks(wifi = true, vpn = true, address = ServerAddress.Kind.HOME),
            )
        }
        compose.onNodeWithText("Pair at home").assertIsDisplayed()
        compose.onNodeWithText("Turn off").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun gatewayInvitation() {
        render("gateway-invitation") {
            Gateway(UiFixtures.gateway(UiFixtures.GATEWAY_INVITED).copy(invitation = UiFixtures.GATEWAY_INVITATION), now = UiFixtures.gatewayLeft(272))
        }
        compose.onNodeWithContentDescription("5 minutes left").assertIsDisplayed()
        compose.onNodeWithText("No screenshots").assertIsDisplayed()
        // Black on white in both themes: the drawn code reads back as the invitation.
        val invitation = UiFixtures.GATEWAY_INVITATION.invitation
        val node = compose.onNodeWithTag(INVITATION_QR_TAG).assertIsDisplayed()
        val drawn = DrawnCode.pixels(compose.activity.window.decorView, node.fetchSemanticsNode().boundsInWindow)
        assertEquals(invitation, DrawnCode.check(drawn, checkNotNull(InvitationQr.encode(invitation))))
    }

    @Test
    @Config(qualifiers = COVER)
    fun gatewayInvitationAsText() {
        render("gateway-invitation-text") {
            Gateway(UiFixtures.gateway(UiFixtures.GATEWAY_INVITED).copy(invitation = UiFixtures.GATEWAY_INVITATION), now = UiFixtures.gatewayLeft(250))
        }
        compose.onNodeWithText("Show as text").performClick()
        compose.waitForIdle()
        save("gateway-invitation-text-$theme")
        compose.onNodeWithText("Hide the text").assertIsDisplayed()
        compose.onNodeWithText("Type it instead", substring = true).assertExists()
    }

    @Test
    @Config(qualifiers = COVER)
    fun gatewayInvitationEnding() {
        render("gateway-invitation-ending") {
            Gateway(UiFixtures.gateway(UiFixtures.GATEWAY_INVITED).copy(invitation = UiFixtures.GATEWAY_INVITATION), now = UiFixtures.gatewayLeft(42))
        }
        compose.onNodeWithContentDescription("1 minute left").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun gatewayInvitationLargeText() {
        render("gateway-invitation-large-text", fontScale = 1.3f) {
            Gateway(UiFixtures.gateway(UiFixtures.GATEWAY_INVITED).copy(invitation = UiFixtures.GATEWAY_INVITATION), now = UiFixtures.gatewayLeft(254))
        }
        compose.onNodeWithText("Scan it on the Pixel").assertDoesNotExist()
        compose.onNodeWithTag(INVITATION_QR_TAG).assertExists()
    }

    @Test
    @Config(qualifiers = COVER)
    fun gatewayInvitationOpen() {
        render("gateway-invitation-open") { Gateway(UiFixtures.gateway(UiFixtures.GATEWAY_INVITED), now = UiFixtures.gatewayLeft(185)) }
        compose.onNodeWithText("An invitation is open").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun gatewayRanOut() {
        render("gateway-ran-out") { Gateway(UiFixtures.gateway(UiFixtures.GATEWAY_EMPTY).copy(outcome = GatewayOutcome.RAN_OUT)) }
        compose.onNodeWithText("The invitation ran out").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun gatewayConfirm() {
        render("gateway-confirm") { Gateway(UiFixtures.gateway(UiFixtures.GATEWAY_CLAIMED), now = UiFixtures.gatewayLeft(161)) }
        compose.onNodeWithText("Is this your Pixel?").assertIsDisplayed()
        compose.onNodeWithText("Confirm").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun gatewayConfirmNoName() {
        render("gateway-confirm-no-name") {
            val claimed = UiFixtures.GATEWAY_CLAIMED
            Gateway(UiFixtures.gateway(claimed.copy(claim = claimed.claim!!.copy(name = null))), now = UiFixtures.gatewayLeft(48))
        }
        compose.onNodeWithText("This Link Gateway version sends no name.").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun gatewayConfirmNotAtHome() {
        render("gateway-confirm-not-at-home") {
            Gateway(UiFixtures.gateway(UiFixtures.GATEWAY_CLAIMED).copy(pairAtHome = true), now = UiFixtures.gatewayLeft(130))
        }
        compose.onNodeWithText("Pair at home").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun gatewayClaimGone() {
        render("gateway-claim-gone") { Gateway(UiFixtures.gateway(UiFixtures.GATEWAY_EMPTY).copy(outcome = GatewayOutcome.CLAIM_GONE)) }
        compose.onNodeWithText("The Pixel wasn't paired").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun gatewayJustPaired() {
        render("gateway-just-paired") {
            val paired = UiFixtures.GATEWAY_PAIRED.copy(
                switches = GatewaySwitches(calls = false, sms = false),
                selected = GatewaySwitches(calls = false, sms = true),
                calls = GatewayStatus.ROUTE_OFF,
                sms = GatewayStatus.ROUTE_OFF,
                pixel = UiFixtures.GATEWAY_READY.pixel,
            )
            Gateway(UiFixtures.gateway(paired, ageS = 2).copy(notice = GatewayNotice(1, GatewayRules.PAIRED_NOTICE)))
        }
        compose.onNodeWithText(GatewayRules.PAIRED_NOTICE).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun gatewayPaired() {
        render("gateway-paired") { Gateway(UiFixtures.gateway(UiFixtures.GATEWAY_PAIRED), health = UiFixtures.status(UiFixtures.STATUS_GOOD)) }
        compose.onNodeWithText("Last 24 hours").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("No service for 5 minutes since 05:10").assertIsDisplayed()
        compose.onNodeWithText("Updated 4 s ago").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("Calls, not ready, call audio needs a permission on the Pixel").performScrollTo().assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun gatewayPairedScrolled() {
        render("gateway-paired-scrolled") { Gateway(UiFixtures.gateway(UiFixtures.GATEWAY_PAIRED), health = UiFixtures.status(UiFixtures.STATUS_GOOD)) }
        compose.onNodeWithText(REMOVE_PIXEL).performScrollTo()
        compose.waitForIdle()
        save("gateway-paired-scrolled-$theme")
        compose.onNodeWithText("Link Gateway 0.9.4").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun gatewayOffline() {
        render("gateway-offline") {
            val now = Instant.parse("2033-05-18T03:38:20Z").toEpochMilli()
            Gateway(UiFixtures.gateway(UiFixtures.gatewayFixture("gateway_status_offline.json"), now = now, ageS = 3), now = now)
        }
        compose.onNodeWithText("The Pixel hasn't reported for 8 minutes").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun gatewayRemove() {
        render("gateway-remove") {
            val bothOn = UiFixtures.GATEWAY_PAIRED.copy(switches = GatewaySwitches(calls = true, sms = true))
            Gateway(UiFixtures.gateway(bothOn), overlay = { RemoveGatewayDialog(bothOff = false, onCancel = {}, onRemove = {}) })
        }
        compose.onNodeWithText("Remove the Gateway?").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun gatewayTidyingUp() {
        render("gateway-tidying-up") { Gateway(UiFixtures.gateway(UiFixtures.GATEWAY_EMPTY).copy(tidying = true)) }
        compose.onNodeWithText("Removed, Link is still tidying up").assertIsDisplayed()
        compose.onNodeWithText("Try now").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun gatewaySwitchFailed() {
        render("gateway-switch-failed") {
            val calls = UiFixtures.GATEWAY_READY.copy(switches = GatewaySwitches(calls = false, sms = true), calls = GatewayStatus.ROUTE_OFF)
            Gateway(
                UiFixtures.gateway(calls, ageS = 1).copy(
                    pendingTexts = true,
                    notice = GatewayNotice(2, "Calls weren't turned on: Link couldn't reload its call setup.", GatewayRules.Act.CALLS_ON),
                ),
            )
        }
        compose.onNodeWithText("Try again").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun gatewayUnreachable() {
        render("gateway-unreachable") {
            val bothOn = UiFixtures.GATEWAY_PAIRED.copy(switches = GatewaySwitches(calls = true, sms = true))
            Gateway(UiFixtures.gateway(bothOn, ageS = 120).copy(unreachable = true))
        }
        compose.onNodeWithText("Can't reach Link").assertIsDisplayed()
        compose.onNodeWithText("05:33 or later").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun gatewayPaused() {
        render("gateway-paused") { Gateway(UiFixtures.gateway(UiFixtures.GATEWAY_PAIRED).copy(paused = true)) }
        compose.onNodeWithText("This phone is paused on the server and won't ring.").assertIsDisplayed()
    }

    // ---- This Pixel (docs/pixel-management.md; docs/design/pixel-management/android) ---------------

    @Test
    @Config(qualifiers = COVER_WHOLE_PAGE)
    fun pixelManagementBefore() {
        // A Link without `management`: the page as it was before This Pixel.
        render("pixel-management-before") { Gateway(UiFixtures.gateway(UiFixtures.GATEWAY_PAIRED), care = UiFixtures.quietHours(UiFixtures.SETTINGS_DEFAULT)) }
        compose.onNodeWithText("This Pixel").assertDoesNotExist()
        compose.onNodeWithText("Pixel health").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = COVER_WHOLE_PAGE)
    fun pixelManagementAfter() {
        render("pixel-management-after") { Gateway(UiFixtures.gateway(UiFixtures.gatewayManaged()), care = UiFixtures.quietHours(UiFixtures.SETTINGS_DEFAULT)) }
        compose.onNodeWithText("This Pixel").assertIsDisplayed()
        compose.onNodeWithText("Reported 8 s ago").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun pixelManagement() {
        render("pixel-management") { Gateway(UiFixtures.gateway(UiFixtures.gatewayManaged())) }
        compose.onNodeWithText(PixelManagementRules.FOOTER).performScrollTo()
        compose.waitForIdle()
        save("pixel-management-$theme")
        compose.onNodeWithText("On the Pixel now").assertIsDisplayed()
        compose.onNodeWithText("Changed on the Pixel by hand").assertIsDisplayed()
        compose.onNodeWithText("Apply again").assertIsDisplayed()
        compose.onNodeWithText("Restore previous settings").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun pixelManagementHealth() {
        render("pixel-management-health") { Gateway(UiFixtures.gateway(UiFixtures.gatewayManaged())) }
        compose.onNodeWithText("No warnings · 26.4 °C").performScrollTo()
        compose.waitForIdle()
        save("pixel-management-health-$theme")
        compose.onNodeWithText("Off · on for 1 min 30 s, 3 wakes since Link Gateway started").assertIsDisplayed()
        compose.onNodeWithText("To enable, open Link Gateway › Recovery › Allow spam labels").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun pixelManagementPending() {
        // All three just saved on Link; the Pixel's report is still for the older revision.
        val m = UiFixtures.MANAGEMENT.copy(revision = "fedcba9876543210", media = true)
        render("pixel-management-pending") { Gateway(UiFixtures.gateway(UiFixtures.gatewayManaged(m)).copy(managing = GatewayRules.Act.SILENT_OFF)) }
        compose.onNodeWithText(PixelManagementRules.FOOTER).performScrollTo()
        compose.waitForIdle()
        save("pixel-management-pending-$theme")
        compose.onNodeWithText("Restoring on the Pixel…").assertIsDisplayed()
        compose.onAllNodesWithText("Waiting for the Pixel…").assertCountEquals(2)
        compose.onNodeWithText("Apply again").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = COVER)
    fun pixelManagementNeedsConsent() {
        val report = UiFixtures.MANAGEMENT.report!!.copy(consent = false, silent = "unavailable", screen = "unavailable")
        render("pixel-management-consent") { Gateway(UiFixtures.gateway(UiFixtures.gatewayManaged(UiFixtures.MANAGEMENT.copy(report = report)))) }
        compose.onNodeWithText(PixelManagementRules.FOOTER).performScrollTo()
        compose.waitForIdle()
        save("pixel-management-consent-$theme")
        compose.onAllNodesWithText(PixelManagementRules.NEEDS_CONSENT).assertCountEquals(3)
        compose.onNodeWithText("Asks the Pixel to apply these settings once more").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun pixelManagementStale() {
        // The Pixel stopped reporting 8 minutes ago: Link no longer knows where its settings are.
        val now = Instant.parse("2033-05-18T03:38:20Z").toEpochMilli()
        val offline = UiFixtures.gatewayFixture("gateway_status_offline.json").copy(management = UiFixtures.MANAGEMENT.copy(report = null))
        render("pixel-management-stale") { Gateway(UiFixtures.gateway(offline, now = now, ageS = 3), now = now) }
        compose.onNodeWithText("Not known while the Pixel isn't reporting. It shows again with its next report.").performScrollTo()
        compose.waitForIdle()
        save("pixel-management-stale-$theme")
        compose.onAllNodesWithText(PixelManagementRules.STALE).assertCountEquals(2)
        compose.onNodeWithText("Apply again").assertDoesNotExist()
        compose.onNodeWithText("Restore previous settings").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun pixelManagementUnreachable() {
        render("pixel-management-unreachable") { Gateway(UiFixtures.gateway(UiFixtures.gatewayManaged(), ageS = 120).copy(unreachable = true)) }
        compose.onNodeWithText("Not known while Link can't be reached.").performScrollTo()
        compose.waitForIdle()
        save("pixel-management-unreachable-$theme")
        compose.onNode(isToggleable() and hasText("Silence this Pixel")).assertIsNotEnabled()
        compose.onNodeWithText(PixelManagementRules.FOOTER).assertDoesNotExist()
        // The Pixel's last word isn't shown as if it were current; Apply again waits for Link.
        compose.onNodeWithText("On the Pixel now").assertDoesNotExist()
        compose.onAllNodesWithText(PixelManagementRules.STALE).assertCountEquals(2)
        compose.onNodeWithText("Apply again").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = COVER)
    fun gatewayOldTrial() {
        render("gateway-old-trial") { Gateway(UiFixtures.gateway(UiFixtures.gatewayFixture("gateway_status_legacy_trial.json"))) }
        compose.onNodeWithText("Paired for the old trial").assertIsDisplayed()
        compose.onNodeWithText("12 s ago").assertExists()
    }

    @Test
    @Config(qualifiers = UNFOLDED)
    fun homeUnfoldedGateway() {
        render("home-unfolded-gateway") { Gateway(UiFixtures.gateway(UiFixtures.GATEWAY_READY), twoPane = true) }
        compose.onNodeWithContentDescription("Calls, ready, through the Pixel").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun linkGatewayStates() {
        // The Link tab's Gateway row for two more states (README 3.1).
        var state by mutableStateOf(UiFixtures.gateway(UiFixtures.GATEWAY_READY))
        var now by mutableStateOf(UiFixtures.GATEWAY_NOW)
        render("link-gateway-ready") { Home(HomeTab.LINK, link = linkTab(gateway = state, now = now)) }
        compose.onNodeWithText("Calls and texts ready").performScrollTo().assertExists()
        // Board 1's example: the Pixel claimed it 2:20 into the invitation's five minutes.
        state = UiFixtures.gateway(UiFixtures.GATEWAY_CLAIMED, now = UiFixtures.gatewayLeft(160))
        now = UiFixtures.gatewayLeft(160)
        compose.waitForIdle()
        compose.onNodeWithText("Confirm the Pixel · 2:40 left").performScrollTo().assertExists()
        save("link-gateway-claimed-$theme")
    }

    // ---- Messages (docs/sms.md section 5) --------------------------------------------------------

    @Test
    @Config(qualifiers = COVER)
    fun messages() {
        render("messages") { Home(HomeTab.MESSAGES) }
        compose.onNodeWithText("06 8765 4321").assertIsDisplayed()
        compose.onNodeWithText("Not sure it was sent").assertIsDisplayed()
        compose.onNodeWithText("You: Thanks, see you Monday.").assertIsDisplayed()
        compose.onNodeWithContentDescription(NEW_MESSAGE).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun messagesContacts() {
        render("messages-contacts") {
            Home(HomeTab.MESSAGES, messages = { MessagesScreen(UiFixtures.inbox(contacts = UiFixtures.BOOK), {}, {}) })
        }
        compose.onNodeWithText("Anna de Vries").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun conversationContact() {
        render("conversation-contact") {
            Home(HomeTab.MESSAGES, detail = {
                ConversationScreen(UiFixtures.conversation(contacts = UiFixtures.CONTACTS), onBack = {}, onCall = {}, onText = {}, onSend = {}, onAction = { _, _ -> })
            })
        }
        compose.onNodeWithText("Anna de Vries").assertIsDisplayed()
        compose.onNodeWithText("06 1234 5678 · Mobile").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun newMessageContact() {
        render("new-message-contact") {
            Home(HomeTab.MESSAGES, detail = {
                NewMessageScreen(
                    UiFixtures.newMessage(to = "06 1234 5678", toName = "Anna de Vries"),
                    onBack = {}, onTo = {}, onText = {}, onSend = {}, onPickContact = {},
                )
            })
        }
        compose.onNodeWithText("Anna de Vries · Mobile").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun messagesUnsupportedAndEmpty() {
        render("messages-unsupported") {
            Home(HomeTab.MESSAGES, messages = {
                MessagesScreen(UiFixtures.inbox(banner = "The Pixel can't send or receive SMS.", messages = emptyList()), {}, {})
            })
        }
        compose.onNodeWithText("No messages yet").assertIsDisplayed()
        compose.onNodeWithText("The Pixel can't send or receive SMS.").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun conversation() {
        render("conversation") {
            Home(HomeTab.MESSAGES, detail = {
                ConversationScreen(UiFixtures.conversation(), onBack = {}, onCall = {}, onText = {}, onSend = {}, onAction = { _, _ -> })
            })
        }
        compose.onNodeWithText("On my way!").assertIsDisplayed()
        compose.onNodeWithText("Not sure it was sent").assertIsDisplayed()
        compose.onNodeWithText("Check now").assertIsDisplayed()
        compose.onNodeWithText("Try again").assertIsDisplayed()
        compose.onNodeWithText("13/70").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun conversationReliability() {
        val p = PendingSend("sample", UiFixtures.FRIEND, "Almost there", Instant.parse("2026-12-10T16:05:00Z"),
            PendingSend.State.UNSURE, SmsRules.unconfirmed, lookupClosed = true)
        render("conversation-check") {
            Home(HomeTab.MESSAGES, detail = {
                ConversationScreen(UiFixtures.conversation(pending = listOf(p)), onBack = {}, onCall = {}, onText = {}, onSend = {}, onAction = { _, _ -> })
            })
        }
        compose.onNodeWithText(SmsRules.unconfirmed).assertIsDisplayed()
        compose.onNodeWithText("Delete").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun conversationFromASender() {
        render("conversation-sender") {
            Home(HomeTab.MESSAGES, detail = {
                ConversationScreen(UiFixtures.conversation(peer = "Odido", draft = ""), onBack = {}, onCall = {}, onText = {}, onSend = {}, onAction = { _, _ -> })
            })
        }
        compose.onNodeWithText("You can't reply to Odido.").assertIsDisplayed()
        compose.onNodeWithContentDescription("Call Odido").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = COVER)
    fun newMessage() {
        render("new-message") {
            Home(HomeTab.MESSAGES, detail = {
                NewMessageScreen(UiFixtures.newMessage(), onBack = {}, onTo = {}, onText = {}, onSend = {}, onPickContact = {})
            })
        }
        compose.onNodeWithText("31/70").assertIsDisplayed()
        compose.onNodeWithText("Mobile").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun newMessageRefused() {
        render("new-message-refused") {
            Home(HomeTab.MESSAGES, detail = {
                NewMessageScreen(
                    UiFixtures.newMessage(to = "0900 1234", body = "Hi 😀", toError = "Premium-rate numbers can't be texted from Link."),
                    onBack = {}, onTo = {}, onText = {}, onSend = {}, onPickContact = {},
                )
            })
        }
        compose.onNodeWithText("Premium-rate numbers can't be texted from Link.").assertIsDisplayed()
        compose.onNodeWithText("Emoji and some symbols can't be sent by SMS.").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = UNFOLDED)
    fun messagesUnfolded() {
        render("messages-unfolded") {
            Home(
                HomeTab.MESSAGES,
                twoPane = true,
                unseen = 0,
                messages = { MessagesScreen(UiFixtures.inbox(selected = UiFixtures.FRIEND), {}, {}) },
                detail = {
                    ConversationScreen(UiFixtures.conversation(), onBack = null, onCall = {}, onText = {}, onSend = {}, onAction = { _, _ -> }, onKeypad = {}, onTitle = {})
                },
            )
        }
        compose.onNodeWithText("Is the bike still for sale?").assertIsDisplayed()
        compose.onNodeWithText("Café Américain, by the door.").assertIsDisplayed()
    }

    // ---- contacts design: board 1, Contacts ------------------------------------------------------

    @Test
    @Config(qualifiers = COVER)
    fun contacts() {
        render("contacts", photos = FakePhotos) { Home(HomeTab.CONTACTS) }
        // Favourites live on Calls now; Contacts is A to Z.
        compose.onNodeWithText("Favourites").assertDoesNotExist()
        compose.onNodeWithText("Anna de Vries").assertIsDisplayed()
        compose.onNodeWithText("Bram Jansen").assertIsDisplayed()
        compose.onNodeWithContentDescription("Dial").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun contactsSearch() {
        render("contacts-search") { Home(HomeTab.CONTACTS, search = UiFixtures.search("jans")) }
        compose.onAllNodesWithText("Huisarts Jansen").onFirst().assertIsDisplayed()
        compose.onAllNodesWithText("Bram Jansen").onFirst().assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun contactsSearchNumber() {
        render("contacts-search-number") { Home(HomeTab.CONTACTS, search = UiFixtures.search("0698")) }
        compose.onNodeWithText("Recents and Messages").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun contactsNotAllowed() {
        render("contacts-not-allowed") { Home(HomeTab.CONTACTS, contacts = UiFixtures.contacts(allowed = false)) }
        compose.onNodeWithText("Show your contacts here").assertIsDisplayed()
        compose.onNodeWithText("Not now").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun contactsNotAllowedHint() {
        render("contacts-not-allowed-hint") { Home(HomeTab.CONTACTS, contacts = UiFixtures.contacts(allowed = false, dismissed = true)) }
        compose.onNodeWithText("Contacts not allowed: Link shows numbers.").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun contactsLoading() {
        render("contacts-loading") { Home(HomeTab.CONTACTS, contacts = UiFixtures.contacts(loading = true)) }
        compose.onNodeWithContentDescription("Loading contacts").assertExists()
    }

    @Test
    @Config(qualifiers = COVER)
    fun contactsEmpty() {
        render("contacts-empty") {
            Home(HomeTab.CONTACTS, contacts = UiFixtures.contacts(book = ContactIndex.of(emptyList())))
        }
        compose.onNodeWithText("No contacts with a phone number").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun callsNoFavourites() {
        render("calls-no-favourites") { Home(HomeTab.CALLS, favourites = UiFixtures.favourites(favourites = emptyList())) }
        compose.onNodeWithText("Star a number to keep it here").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun contactsOffline() {
        render("contacts-offline") { Home(HomeTab.CONTACTS, contacts = UiFixtures.contacts(line = LineStatus.OFFLINE)) }
        compose.onNodeWithText("Can't reach the Link server. At home on Wi-Fi, or Tailscale on?").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun callsOffline() {
        render("calls-offline") {
            Home(
                HomeTab.CALLS,
                favourites = UiFixtures.favourites(canEdit = false),
                recents = UiFixtures.recents(offline = true, line = LineStatus.OFFLINE),
            )
        }
        compose.onNodeWithText("Can't reach the Link server. At home on Wi-Fi, or Tailscale on?").assertIsDisplayed()
        compose.onNodeWithText("Can't reach the Link server").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun contactsPinMismatch() {
        render("contacts-pin-mismatch") { Home(HomeTab.CONTACTS, contacts = UiFixtures.contacts(line = LineStatus.PIN_MISMATCH)) }
        compose.onNodeWithText("Server key changed. Open Settings to check the connection, or sign out and enroll again.").assertIsDisplayed()
    }

    // ---- board 2, favourites ----------------------------------------------------------------------

    @Test
    @Config(qualifiers = COVER)
    fun favouriteSheet() {
        val tile = UiFixtures.favourites().favourites.first()
        render("favourite-sheet") {
            Home(HomeTab.CONTACTS, overlay = { FavouriteSheet(tile, "Anna", canEdit = true, {}, {}, {}, {}, {}) })
        }
        compose.onNodeWithText("Open Anna's page").assertIsDisplayed()
        compose.onNodeWithText("Remove from favourites").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun editFavourites() {
        render("edit-favourites") {
            Home(HomeTab.CONTACTS, detail = { EditFavouritesScreen(UiFixtures.favourites().favourites, {}, { _, _ -> }, {}, {}) })
        }
        compose.onNodeWithText("Add favourite").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun addFavourite() {
        render("add-favourite") { Home(HomeTab.CONTACTS, detail = { AddFavouriteScreen(UiFixtures.addFavourite(), {}, {}, {}) }) }
        compose.onNodeWithText("Suggested, from your calls and texts").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun addFavouriteSearch() {
        render("add-favourite-search") { Home(HomeTab.CONTACTS, detail = { AddFavouriteScreen(UiFixtures.addFavourite("eline"), {}, {}, {}) }) }
        compose.onNodeWithText("2 numbers").assertIsDisplayed()
    }

    // ---- board 3, the person page -----------------------------------------------------------------

    @Test
    @Config(qualifiers = COVER)
    fun personContact() {
        render("person-contact", photos = FakePhotos) { Home(HomeTab.CONTACTS, detail = { PersonScreen(UiFixtures.person(), {}, {}, {}, onBack = {}) }) }
        compose.onAllNodesWithText("Anna de Vries").onFirst().assertIsDisplayed()
        compose.onNodeWithText("Calls and texts").assertExists()
    }

    @Test
    @Config(qualifiers = COVER)
    fun personNumber() {
        render("person-number") {
            Home(HomeTab.CONTACTS, detail = { PersonScreen(UiFixtures.person(contactId = null, number = "+31687654321"), {}, {}, {}, onBack = {}) })
        }
        compose.onNodeWithText("Not in your contacts").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun personNotCallable() {
        render("person-not-callable") { Home(HomeTab.CONTACTS, detail = { PersonScreen(UiFixtures.person(contactId = 8), {}, {}, {}, onBack = {}) }) }
        compose.onNodeWithText("Use phone app").assertExists()
    }

    // ---- board 4, the keypad ----------------------------------------------------------------------

    @Test
    @Config(qualifiers = COVER)
    fun keypadEmpty() {
        render("keypad-empty") { Home(HomeTab.CALLS, keypadOpen = true, keypad = UiFixtures.keypad("")) }
        compose.onNodeWithText("Hold 1 for voicemail").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun keypadSuggestions() {
        render("keypad-suggestions") { Home(HomeTab.CALLS, keypadOpen = true, keypad = UiFixtures.keypad("0612", suggestions = true)) }
        compose.onNodeWithText("Anna de Vries").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun keypadChips() {
        render("keypad-chips") { Home(HomeTab.CALLS, keypadOpen = true, keypad = UiFixtures.keypad("0687654321")) }
        compose.onNodeWithText("Add contact").assertIsDisplayed()
        compose.onNodeWithContentDescription("Add to favourites").assertIsDisplayed()
    }

    // ---- board 5, Recents and Messages with names -------------------------------------------------

    @Test
    @Config(qualifiers = COVER)
    fun recentsFolded() {
        render("recents-folded") {
            Home(HomeTab.CALLS, recents = UiFixtures.recents(expandedId = "c-2104a", contacts = UiFixtures.BOOK, history = UiFixtures.FOLDED_HISTORY))
        }
        compose.onNodeWithText("Anna de Vries (2)").assertIsDisplayed()
        compose.onNodeWithText("Open").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun recentsSearch() {
        render("recents-search") {
            Home(HomeTab.CALLS, search = UiFixtures.search("huis"))
        }
        compose.onAllNodesWithText("Huisarts Jansen").onFirst().assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun recentsLineBannerAndSheet() {
        render("recents-sheet") {
            Home(
                HomeTab.CALLS,
                recents = UiFixtures.recents(contacts = UiFixtures.BOOK, line = LineStatus.PUSH_NOT_SET_UP),
                overlay = { NumberSheet("06 9876 5432", "Mobile", AvatarSpec.NUMBER, starrable = true, starred = false, canEdit = true, {}, {}) },
            )
        }
        compose.onNodeWithText("Add to favourites").assertIsDisplayed()
        compose.onNodeWithText("Copy number").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun messagesSearch() {
        render("messages-search") {
            Home(HomeTab.MESSAGES, search = UiFixtures.search("an"))
        }
        compose.onAllNodesWithText("Anna de Vries").onFirst().assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun newMessageSuggestions() {
        render("new-message-suggestions") {
            Home(HomeTab.MESSAGES, detail = {
                NewMessageScreen(UiFixtures.newMessage(to = "br", body = "", suggestions = true), onBack = {}, onTo = {}, onText = {}, onSend = {}, onPickContact = {})
            })
        }
        compose.onNodeWithText("06 2233 4455 · Mobile").assertIsDisplayed()
    }

    // ---- board 6, unfolded ------------------------------------------------------------------------

    @Test
    @Config(qualifiers = UNFOLDED)
    fun contactsUnfolded() {
        render("contacts-unfolded") { Home(HomeTab.CONTACTS, twoPane = true, keypad = UiFixtures.keypad(""), unseen = 2) }
        compose.onNodeWithText("Hold 1 for voicemail").assertIsDisplayed()
        compose.onNodeWithText("Bram Jansen").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = UNFOLDED)
    fun personUnfolded() {
        render("person-unfolded") {
            Home(
                HomeTab.CONTACTS,
                twoPane = true,
                contacts = UiFixtures.contacts(selected = 1),
                detail = { PersonScreen(UiFixtures.person(compact = true), {}, {}, {}, onKeypad = {}) },
            )
        }
        compose.onNodeWithContentDescription("Keypad").assertIsDisplayed()
    }

    // ---- the Fold8's cover screen, folded: compact height ---------------------------------------

    /** The keypad's call button, whole and on screen (the keypad page has no tab bar), with the status chip and the number above it. */
    private fun assertCallRowFits(callDescription: String) {
        val call = compose.onNodeWithContentDescription(callDescription).getUnclippedBoundsInRoot()
        val root = compose.onRoot().getUnclippedBoundsInRoot()
        val chip = compose.onNodeWithText("Mobile · ready").getUnclippedBoundsInRoot()
        assertTrue("call button height ${call.bottom - call.top}", call.bottom - call.top >= 63.dp)
        assertTrue("call button (bottom ${call.bottom}) below the screen (${root.bottom})", call.bottom <= root.bottom)
        assertTrue("status chip (top ${chip.top}) off screen", chip.top >= 0.dp)
        assertTrue("status chip below the call button", chip.bottom < call.top)
    }

    /** [description]'s whole button is on screen: nothing essential needs scrolling. */
    private fun assertOnScreen(description: String, byText: Boolean = false, tab: Boolean = false) {
        val node = when {
            // A tab in the floating tab bar (its Large Title shows the same word at the top).
            tab -> compose.onNode(hasText(description) and isSelectable())
            byText -> compose.onNodeWithText(description)
            else -> compose.onNodeWithContentDescription(description)
        }
        val b = node.getUnclippedBoundsInRoot()
        val root = compose.onRoot().getUnclippedBoundsInRoot()
        assertTrue("$description (top ${b.top}) above the screen", b.top >= root.top)
        assertTrue("$description (bottom ${b.bottom}) below the screen (${root.bottom})", b.bottom <= root.bottom)
    }

    @Test
    @Config(qualifiers = FOLD8_COVER)
    fun fold8KeypadEmpty() {
        render("fold8-keypad-empty") { Home(HomeTab.CALLS, keypadOpen = true, keypad = UiFixtures.keypad("")) }
        assertCallRowFits("Call")
    }

    @Test
    @Config(qualifiers = FOLD8_COVER_TIGHT)
    fun fold8TightKeypadEmpty() {
        render("fold8-tight-keypad-empty") { Home(HomeTab.CALLS, keypadOpen = true, keypad = UiFixtures.keypad("")) }
        assertCallRowFits("Call")
    }

    @Test
    @Config(qualifiers = FOLD8_COVER)
    fun fold8KeypadContact() {
        render("fold8-keypad-contact") {
            Home(HomeTab.CALLS, keypadOpen = true, keypad = UiFixtures.keypad("0612345678", contactName = "Anna de Vries", contactLabel = "Mobile", favourite = true))
        }
        assertCallRowFits("Call 06 1234 5678")
        compose.onNodeWithText("Anna de Vries · Mobile").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = FOLD8_COVER_TIGHT)
    fun fold8TightKeypadContact() {
        render("fold8-tight-keypad-contact") {
            Home(HomeTab.CALLS, keypadOpen = true, keypad = UiFixtures.keypad("0612345678", contactName = "Anna de Vries", contactLabel = "Mobile", favourite = true))
        }
        assertCallRowFits("Call 06 1234 5678")
        compose.onNodeWithText("Anna de Vries · Mobile").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = FOLD8_COVER)
    fun fold8KeypadSuggestions() {
        render("fold8-keypad-suggestions", photos = FakePhotos) { Home(HomeTab.CALLS, keypadOpen = true, keypad = UiFixtures.keypad("0612", suggestions = true)) }
        assertCallRowFits("Call ${PhoneFormat.format("0612")}")
        compose.onNodeWithText("Anna de Vries").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = FOLD8_COVER_TIGHT)
    fun fold8TightKeypadSuggestions() {
        render("fold8-tight-keypad-suggestions", photos = FakePhotos) { Home(HomeTab.CALLS, keypadOpen = true, keypad = UiFixtures.keypad("0612", suggestions = true)) }
        assertCallRowFits("Call ${PhoneFormat.format("0612")}")
        compose.onNodeWithText("Anna de Vries").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = FOLD8_COVER)
    fun fold8Contacts() {
        render("fold8-contacts", photos = FakePhotos) { Home(HomeTab.CONTACTS) }
        compose.onNodeWithText("Anna de Vries").assertIsDisplayed()
        assertOnScreen("Dial")
        assertOnScreen("Contacts", tab = true)
    }

    @Test
    @Config(qualifiers = FOLD8_COVER)
    fun fold8Calls() {
        render("fold8-calls", photos = FakePhotos) { Home(HomeTab.CALLS) }
        compose.onNodeWithText("Anna · Mobile").assertIsDisplayed()
        assertOnScreen("Dial")
        assertOnScreen("Link", byText = true)
    }

    @Test
    @Config(qualifiers = FOLD8_COVER_TIGHT)
    fun fold8TightCalls() {
        render("fold8-tight-calls", photos = FakePhotos) { Home(HomeTab.CALLS) }
        compose.onNodeWithText("Anna · Mobile").assertIsDisplayed()
        assertOnScreen("Dial")
        assertOnScreen("Link", byText = true)
    }

    @Test
    @Config(qualifiers = FOLD8_COVER_TIGHT)
    fun fold8TightContacts() {
        render("fold8-tight-contacts", photos = FakePhotos) { Home(HomeTab.CONTACTS) }
        compose.onNodeWithText("Anna de Vries").assertIsDisplayed()
        assertOnScreen("Dial")
        assertOnScreen("Contacts", tab = true)
    }

    @Test
    @Config(qualifiers = FOLD8_COVER)
    fun fold8Person() {
        render("fold8-person", photos = FakePhotos) { Home(HomeTab.CONTACTS, detail = { PersonScreen(UiFixtures.person(), {}, {}, {}, onBack = {}) }) }
        assertOnScreen("Call", byText = true)
        assertOnScreen("Call 06 1234 5678")
    }

    @Test
    @Config(qualifiers = FOLD8_COVER_TIGHT)
    fun fold8TightPerson() {
        render("fold8-tight-person", photos = FakePhotos) { Home(HomeTab.CONTACTS, detail = { PersonScreen(UiFixtures.person(), {}, {}, {}, onBack = {}) }) }
        assertOnScreen("Call", byText = true)
        assertOnScreen("Call 06 1234 5678")
    }

    @Test
    @Config(qualifiers = FOLD8_COVER)
    fun fold8InCall() {
        render("fold8-in-call", photos = FakePhotos) { InCall(CONNECTED.copy(name = "Anna de Vries", contactLabel = "Mobile"), T0 + 192_000) }
        assertOnScreen("Hang up")
        assertOnScreen("Mute")
    }

    @Test
    @Config(qualifiers = FOLD8_COVER_TIGHT)
    fun fold8TightInCall() {
        render("fold8-tight-in-call", photos = FakePhotos) { InCall(CONNECTED.copy(name = "Anna de Vries", contactLabel = "Mobile"), T0 + 192_000) }
        assertOnScreen("Hang up")
        assertOnScreen("Mute")
        assertOnScreen("Audio output: Galaxy Buds")
    }

    @Test
    @Config(qualifiers = FOLD8_COVER)
    fun fold8InCallKeypad() {
        render("fold8-in-call-keypad") { InCall(CONNECTED.copy(muted = false, dtmf = "12#"), T0 + 245_000, keypad = true) }
        assertOnScreen("Hang up")
        assertOnScreen("#")
    }

    @Test
    @Config(qualifiers = FOLD8_COVER_TIGHT)
    fun fold8TightInCallKeypad() {
        render("fold8-tight-in-call-keypad") { InCall(CONNECTED.copy(muted = false, dtmf = "12#"), T0 + 245_000, keypad = true) }
        assertOnScreen("Hang up")
        assertOnScreen("#")
    }

    @Test
    @Config(qualifiers = FOLD8_COVER)
    fun fold8Incoming() {
        render("fold8-incoming", photos = FakePhotos) {
            IncomingCallScreen(
                UiFixtures.ringing(number = "+31612345678", contacts = UiFixtures.CONTACTS).copy(assistantOffered = true, transcribe = false),
                {}, {}, locked = true, onMessage = {},
            )
        }
        assertOnScreen("Answer", byText = true)
        assertOnScreen("Decline", byText = true)
        assertOnScreen("Message", byText = true)
        assertOnScreen("Assistant", byText = true)
        assertOnScreen("Transcribe", byText = true)
    }

    @Test
    @Config(qualifiers = FOLD8_COVER_TIGHT)
    fun fold8TightIncoming() {
        render("fold8-tight-incoming", photos = FakePhotos) {
            IncomingCallScreen(
                UiFixtures.ringing(number = "+31612345678", contacts = UiFixtures.CONTACTS).copy(assistantOffered = true, transcribe = false),
                {}, {}, locked = true, onMessage = {},
            )
        }
        assertOnScreen("Answer", byText = true)
        assertOnScreen("Decline", byText = true)
        assertOnScreen("Message", byText = true)
        assertOnScreen("Assistant", byText = true)
        assertOnScreen("Transcribe", byText = true)
    }

    @Test
    @Config(qualifiers = COVER)
    fun signedOut() {
        render("signed-out") { SignedOutScreen(onEnrollAgain = {}) }
        compose.onNodeWithText("This phone was signed out").assertIsDisplayed()
    }

    // ---- in-app updates (nl.digitalpals.link.update) --------------------------------------------

    private val update = UpdateState(
        installedName = "0.2.0",
        installedCode = 41,
        available = AndroidAppRelease(
            versionCode = 57, versionName = "0.3.0", sizeBytes = 48_213_504, sha256 = "3f".repeat(32),
            releaseNotes = "Calls sound clearer on a weak connection.\nThe keypad pastes numbers.",
        ),
    )

    @Composable
    private fun UpdateRow(state: UpdateState) = UpdateSettingsRow(state, {}, {}, UiFixtures.ZONE, UiFixtures.TODAY)

    @Test
    @Config(qualifiers = COVER)
    fun keypadUpdateBanner() {
        render("keypad-update") {
            Home(HomeTab.CALLS, keypadOpen = true, banner = { UpdateBanner("0.3.0", onUpdate = {}, onDismiss = {}) })
        }
        compose.onNodeWithText("Update available · 0.3.0").assertIsDisplayed()
        compose.onNodeWithContentDescription("Not now").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = UNFOLDED)
    fun homeUnfoldedUpdateBanner() {
        render("home-unfolded-update") {
            Home(
                HomeTab.CALLS, twoPane = true, keypad = UiFixtures.keypad("0612345678"),
                recents = UiFixtures.recents(selectedId = "c-2051"), unseen = 0,
                banner = { UpdateBanner("0.3.0", onUpdate = {}, onDismiss = {}) },
            )
        }
        compose.onNodeWithText("Update available · 0.3.0").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun thisPhoneUpToDate() {
        val upToDate = update.copy(available = null, lastCheckedMs = T0 + 120_000)
        render("this-phone-update-none") { ThisPhone(updates = { UpdateRow(upToDate) }) }
        compose.onNodeWithText("Check for updates").performScrollTo()
        compose.onNodeWithText("Version 0.2.0 (41) · up to date, checked at 21:02").assertExists()
        compose.onNodeWithText("Check for updates").assertExists()
    }

    @Test
    @Config(qualifiers = COVER)
    fun thisPhoneUpdateAvailable() {
        render("this-phone-update") { ThisPhone(updates = { UpdateRow(update) }) }
        compose.onNodeWithText("Update to 0.3.0").performScrollTo()
        compose.onNodeWithText("0.3.0 is available · you have 0.2.0 (41)").assertExists()
        compose.onNodeWithText("Update to 0.3.0").assertExists()
    }

    @Test
    @Config(qualifiers = UNFOLDED)
    fun homeUnfoldedThisPhoneUpdate() {
        render("home-unfolded-this-phone-update") {
            ThisPhone(twoPane = true, updates = { UpdateRow(update) })
        }
        compose.onNodeWithText("Update to 0.3.0").assertExists()
    }

    @Test
    @Config(qualifiers = COVER)
    fun updateDialog() {
        render("update-dialog") {
            Home(HomeTab.CALLS, keypadOpen = true, overlay = { UpdateDialog(update, {}, {}, {}, {}, {}) })
        }
        compose.onNodeWithText("Update Link to 0.3.0?").assertIsDisplayed()
        compose.onNodeWithText("The keypad pastes numbers.", substring = true).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun updateDialogDownloading() {
        val downloading = update.copy(phase = UpdatePhase.Downloading(21_000_000, 48_213_504), dialogOpen = true)
        render("update-dialog-downloading") { Home(HomeTab.CALLS, keypadOpen = true, overlay = { UpdateDialog(downloading, {}, {}, {}, {}, {}) }) }
        compose.onNodeWithText("Downloading 0.3.0: 21 MB of 48 MB").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun updateDialogFailed() {
        val failed = update.copy(phase = UpdatePhase.Failed(UpdateRules.SIGNER_MISMATCH, canRetry = false))
        render("update-dialog-failed") { Home(HomeTab.CALLS, keypadOpen = true, overlay = { UpdateDialog(failed, {}, {}, {}, {}, {}) }) }
        compose.onNodeWithText("Update didn't work").assertIsDisplayed()
        compose.onAllNodesWithText("Try again").assertCountEquals(0)
    }

    // ---- swipe to delete ------------------------------------------------------------------------

    @Test
    @Config(qualifiers = COVER)
    fun recentsSwipe() {
        val recents = UiFixtures.recents(history = UiFixtures.FOLDED_HISTORY)
        val row = recents.sections.first().rows.first()
        render("recents-swipe-start") { Home(HomeTab.CALLS, recents = recents, onDeleteRecent = {}) }
        swipePartly(row.title)
        save("recents-swipe-$theme")
        compose.onNodeWithContentDescription("Delete").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun recentsUndo() {
        val all = UiFixtures.recents(history = UiFixtures.FOLDED_HISTORY)
        val row = all.sections.first().rows.first()
        val left = UiFixtures.recents(history = UiFixtures.FOLDED_HISTORY.filterNot { it.callId in row.callIds })
        render("recents-undo") {
            Home(HomeTab.CALLS, recents = left, onDeleteRecent = {}, undo = UndoBar("${row.callIds.size} calls deleted") {})
        }
        compose.onNodeWithText("2 calls deleted").assertIsDisplayed()
        compose.onNodeWithText("Undo").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun messagesSwipe() {
        val inbox = UiFixtures.inbox()
        val row = inbox.rows.first()
        render("messages-swipe-start") {
            Home(HomeTab.MESSAGES, messages = { MessagesScreen(inbox, {}, {}, onDelete = {}) })
        }
        swipePartly(row.title)
        save("messages-swipe-$theme")
        compose.onNodeWithContentDescription("Delete").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun messagesUndo() {
        val peer = UiFixtures.inbox().rows.first().peer
        val left = UiFixtures.inbox(messages = UiFixtures.SMS.filterNot { it.peer == peer })
        render("messages-undo") {
            Home(
                HomeTab.MESSAGES,
                messages = { MessagesScreen(left, {}, {}, onDelete = {}) },
                undo = UndoBar("Conversation deleted") {},
            )
        }
        compose.onNodeWithText("Conversation deleted").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun conversationMessageMenu() {
        render("conversation-menu-start") {
            Home(HomeTab.MESSAGES, detail = {
                ConversationScreen(
                    UiFixtures.conversation(), onBack = {}, onCall = {}, onText = {}, onSend = {}, onAction = { _, _ -> },
                    onDeleteBubble = {},
                )
            })
        }
        compose.onNodeWithText("On my way!").performTouchInput { longClick() }
        compose.waitForIdle()
        compose.onNodeWithText("Copy").assertIsDisplayed()
        compose.onNodeWithText("Delete").assertIsDisplayed()
        save("conversation-menu-$theme", popups = true)
    }

    // ---- phones and battery care (docs/server-settings.md, section B) ---------------------------

    /** Settings › Manage phones as HomeRoute shows it: over the Link tab on the cover screen, its right pane unfolded. */
    @Composable
    private fun Phones(
        state: PhonesState,
        step: GateStep = GateStep.IDLE,
        now: Long = UiFixtures.PHONES_NOW,
        twoPane: Boolean = false,
        overlay: (@Composable () -> Unit)? = null,
        serverPin: String? = null,
    ) {
        LinkPage(twoPane = twoPane, overlay = overlay, selected = Opened.Phones) {
            PhonesScreen(state, step, now, UiFixtures.ZONE, PhonesActions(), serverPin = serverPin)
        }
    }

    @Test
    @Config(qualifiers = COVER)
    fun linkPhones() {
        render("link-phones") { Home(HomeTab.LINK, detail = { Directory() }) }
        compose.onNodeWithText("Manage phones").performScrollTo()
        compose.waitForIdle()
        save("link-phones-$theme")
        compose.onNodeWithText("Manage phones").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun phonesLocked() {
        render("phones-locked") { Phones(PhonesState()) }
        compose.onNodeWithText("Confirm it's you").assertIsDisplayed()
        compose.onNodeWithText("Unlock").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun phonesNoScreenLock() {
        render("phones-no-screen-lock") { Phones(PhonesState(), step = GateStep.NO_SCREEN_LOCK) }
        compose.onNodeWithText("Set a screen lock to manage phones").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun phonesList() {
        render("phones-list") { Phones(UiFixtures.phones()) }
        compose.onNodeWithText("Galaxy Z Fold8 (this phone)").assertIsDisplayed()
        compose.onNodeWithText("Add a phone").performScrollTo()
        compose.waitForIdle()
        save("phones-list-scrolled-$theme")
    }

    @Test
    @Config(qualifiers = COVER)
    fun phonesMenu() {
        render("phones-menu") { Phones(UiFixtures.phones()) }
        compose.onNodeWithContentDescription("More for Old Pixel").performClick()
        compose.waitForIdle()
        save("phones-menu-$theme", popups = true)
        compose.onNodeWithText("Remove").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun phonesSaving() {
        render("phones-saving") { Phones(UiFixtures.phones(busy = UiFixtures.PHONES[0].deviceId)) }
        compose.onNodeWithContentDescription("Saving").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun phonesNotAtHome() {
        render("phones-not-at-home") {
            Phones(UiFixtures.phones(problem = PhonesRules.problem(PhonesRules.Act.ADD, nl.digitalpals.link.api.ApiException(403, "home_lan_only"))))
        }
        compose.onNodeWithText("Only on home Wi-Fi").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun phonesThisPhone() {
        render("phones-this-phone") {
            Phones(UiFixtures.phones(problem = PhonesRules.problem(PhonesRules.Act.DISABLE, nl.digitalpals.link.api.ApiException(409, "device_self"))))
        }
        compose.onNodeWithText("That's this phone").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun phonesRemoveDialog() {
        render("phones-remove") {
            Phones(UiFixtures.phones(), overlay = { RemovePhoneDialog(UiFixtures.PHONES[2], onCancel = {}, onRemove = {}) })
        }
        compose.onNodeWithText("Remove Old Pixel?").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun phonesAddDialog() {
        render("phones-add") {
            Phones(UiFixtures.phones(), overlay = { PhoneNameDialog(PhonesRules.ADD_TITLE, PhonesRules.ADD_BODY, "Work iPhone", "Make code", {}, {}) })
        }
        compose.onNodeWithText("Make code").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun phonesRenameDialog() {
        render("phones-rename") {
            Phones(UiFixtures.phones(), overlay = { PhoneNameDialog(PhonesRules.RENAME_TITLE, null, "Old Pixel", "Rename", {}, {}) })
        }
        compose.onNodeWithText("Rename phone").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun phonesCode() {
        render("phones-code") { Phones(UiFixtures.phones(code = UiFixtures.SHOWN_CODE), now = UiFixtures.CODE_NOW) }
        compose.onNodeWithText("Works until 05:43 · 9 min left").assertIsDisplayed()
        compose.onNodeWithText("H3RW-8KXQ-PM4T").performScrollTo()
        compose.waitForIdle()
        save("phones-code-scrolled-$theme")
    }

    @Test
    @Config(qualifiers = COVER)
    fun phonesCodeRanOut() {
        render("phones-code-ran-out") { Phones(UiFixtures.phones(code = UiFixtures.SHOWN_CODE), now = UiFixtures.SHOWN_CODE.expiresAtMs) }
        compose.onNodeWithText("This code has run out").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun phonesLargeText() {
        render("phones-large-text", fontScale = 1.3f) { Phones(UiFixtures.phones()) }
        compose.onNodeWithText("Galaxy Z Fold8 (this phone)").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = UNFOLDED)
    fun homeUnfoldedPhones() {
        render("home-unfolded-phones") { Phones(UiFixtures.phones(), twoPane = true) }
        compose.onNodeWithText("iPhone Duo").assertIsDisplayed()
    }

    // ---- phones: the PIN new phones join with ----------------------------------------------------

    @Test
    @Config(qualifiers = COVER)
    fun phonesWithPin() {
        render("phones-pin-set") { Phones(UiFixtures.phones().copy(pin = nl.digitalpals.link.domain.LanPairing.PinStatus.SET), serverPin = homeServer.pin) }
        compose.onNodeWithText("PIN for new phones").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("q3Vx Tz8L Ka2M").performScrollTo().assertIsDisplayed()
        // With a PIN no codes are made here.
        compose.onAllNodesWithText("Add a phone").assertCountEquals(0)
        compose.onNodeWithText(nl.digitalpals.link.domain.LanPairing.ADD_WITH_PIN).performScrollTo()
        compose.waitForIdle()
        save("phones-pin-set-scrolled-$theme")
    }

    @Test
    @Config(qualifiers = COVER)
    fun phonesPinNotSet() {
        render("phones-pin-not-set") { Phones(UiFixtures.phones().copy(pin = nl.digitalpals.link.domain.LanPairing.PinStatus.NOT_SET), serverPin = homeServer.pin) }
        compose.onNodeWithText("Add a phone").performScrollTo()
        compose.waitForIdle()
        save("phones-pin-not-set-scrolled-$theme")
        compose.onNodeWithContentDescription("Set a PIN").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun phonesPinSaved() {
        render("phones-pin-saved") {
            Phones(UiFixtures.phones().copy(pin = nl.digitalpals.link.domain.LanPairing.PinStatus.SET, pinSaved = true), serverPin = homeServer.pin)
        }
        compose.onNodeWithText(nl.digitalpals.link.domain.LanPairing.PIN_SAVED).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun phonesChangePin() {
        val edit = nl.digitalpals.link.store.PinEdit(change = true, stage = nl.digitalpals.link.store.PinEditStage.CURRENT, entered = 2)
        render("phones-change-pin") { Phones(UiFixtures.phones().copy(pin = nl.digitalpals.link.domain.LanPairing.PinStatus.SET, pinEdit = edit)) }
        compose.onNodeWithText("Current PIN").assertIsDisplayed()
        compose.onNodeWithText("Change PIN").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun phonesNewPinMismatch() {
        val edit = nl.digitalpals.link.store.PinEdit(change = false, stage = nl.digitalpals.link.store.PinEditStage.NEW, error = nl.digitalpals.link.domain.LanPairing.NO_MATCH_NEW)
        render("phones-new-pin-mismatch") { Phones(UiFixtures.phones().copy(pin = nl.digitalpals.link.domain.LanPairing.PinStatus.NOT_SET, pinEdit = edit)) }
        compose.onNodeWithText("New PIN").assertIsDisplayed()
        compose.onNodeWithText(nl.digitalpals.link.domain.LanPairing.NO_MATCH_NEW).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = UNFOLDED)
    fun homeUnfoldedPhonesPin() {
        render("home-unfolded-phones-pin") {
            Phones(UiFixtures.phones().copy(pin = nl.digitalpals.link.domain.LanPairing.PinStatus.SET), twoPane = true, serverPin = homeServer.pin)
        }
        compose.onNodeWithText("PIN for new phones").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun gatewayBatteryCare() {
        render("gateway-battery-care") { Gateway(UiFixtures.gateway(UiFixtures.GATEWAY_PAIRED), care = UiFixtures.quietHours(UiFixtures.SETTINGS_DEFAULT)) }
        compose.onNodeWithText(nl.digitalpals.link.domain.BatteryCareRules.WHY).performScrollTo()
        compose.waitForIdle()
        save("gateway-battery-care-$theme")
        compose.onNodeWithText("Charges to 80%, then starts again at 75%").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun gatewayBatteryCareOff() {
        val off = UiFixtures.SETTINGS_DEFAULT.copy(batteryCare = nl.digitalpals.link.api.BatteryCare(false, 80))
        render("gateway-battery-care-off") { Gateway(UiFixtures.gateway(UiFixtures.GATEWAY_PAIRED), care = UiFixtures.quietHours(off)) }
        compose.onNodeWithText(nl.digitalpals.link.domain.BatteryCareRules.WHY).performScrollTo()
        compose.waitForIdle()
        save("gateway-battery-care-off-$theme")
        compose.onNodeWithText("Charges to 100%").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun gatewayBatteryCareLevels() {
        render("gateway-battery-care-levels") { Gateway(UiFixtures.gateway(UiFixtures.GATEWAY_PAIRED), care = UiFixtures.quietHours(UiFixtures.SETTINGS_SCHEDULED)) }
        compose.onNodeWithText("Stop charging at").performScrollTo().performClick()
        compose.waitForIdle()
        save("gateway-battery-care-levels-$theme", popups = true)
        compose.onNodeWithText("60%").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun gatewayBatteryCareError() {
        val state = UiFixtures.quietHours(UiFixtures.SETTINGS_DEFAULT).copy(careError = "Changed on another phone. Try again.")
        render("gateway-battery-care-error") { Gateway(UiFixtures.gateway(UiFixtures.GATEWAY_PAIRED), care = state) }
        compose.onNodeWithText("Changed on another phone. Try again.").performScrollTo()
        compose.waitForIdle()
        save("gateway-battery-care-error-$theme")
    }

    @Test
    @Config(qualifiers = COVER)
    fun statusBatteryHealth() {
        render("status-battery-health") { Status(UiFixtures.status(UiFixtures.STATUS_GOOD)) }
        compose.onNodeWithText("Good · 312 cycles · Limited to 80%").performScrollTo()
        compose.waitForIdle()
        save("status-battery-health-$theme")
    }

    /** A Pixel that can't limit its charge: the battery line in amber, as on the iPhone. */
    @Test
    @Config(qualifiers = COVER)
    fun statusBatteryCareUnavailable() {
        val good = UiFixtures.STATUS_GOOD
        val battery = good.gateway.battery!!.copy(care = nl.digitalpals.link.api.GatewayBattery.CARE_UNAVAILABLE, careLimitPercent = null)
        render("status-battery-care-unavailable") { Status(UiFixtures.status(good.copy(gateway = good.gateway.copy(battery = battery)))) }
        compose.onNodeWithText("Good · 312 cycles · Can't limit charging").performScrollTo()
        compose.waitForIdle()
        save("status-battery-care-unavailable-$theme")
    }

    /** All of the Link tab at once, on a tall window. */
    @Test
    @Config(qualifiers = "w412dp-h1800dp-xhdpi")
    fun linkWhole() {
        render("link-whole") { Home(HomeTab.LINK) }
        compose.onNodeWithText("On your line").assertIsDisplayed()
        compose.onNodeWithText("Manage phones").assertDoesNotExist()
    }

    // ---- call transcripts (contract 4.14, docs/transcripts.md) ----------------------------------

    /** Settings › Transcripts on an older Link: why there is no switch. */
    @Test
    @Config(qualifiers = COVER)
    fun transcriptsOlderLink() {
        render("transcripts-older-link") {
            LinkPage { TranscriptsPage(UiFixtures.quietHours(UiFixtures.SETTINGS_DEFAULT.copy(transcripts = null)), {}, onBack = {}) }
        }
        compose.onNodeWithText("Transcripts need a newer Link server").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun transcriptsOff() {
        render("transcripts-off") { LinkPage { TranscriptsPage(UiFixtures.quietHours(UiFixtures.SETTINGS_DEFAULT), {}, onBack = {}) } }
        compose.onNodeWithText(SHARED_CHIP).assertIsDisplayed()
        compose.onNodeWithText("Off: calls aren't recorded").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun transcriptsOn() {
        val calls = UiFixtures.sections(entries = UiFixtures.TRANSCRIPT_HISTORY, contacts = UiFixtures.CONTACTS).flatMap { it.rows }.filter { r -> r.transcripts.any { it != null } }
        render("transcripts-on") { LinkPage { TranscriptsPage(UiFixtures.quietHours(UiFixtures.SETTINGS_SCHEDULED), {}, onBack = {}, calls = calls) } }
        compose.onNodeWithText("Calls are recorded, transcribed and summarised at home").assertIsDisplayed()
        compose.onNodeWithText("Transcribed calls").performScrollTo().assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = UNFOLDED)
    fun homeUnfoldedTranscripts() {
        render("home-unfolded-transcripts") {
            LinkPage(twoPane = true, selected = Opened.Transcripts) { TranscriptsPage(UiFixtures.quietHours(UiFixtures.SETTINGS_SCHEDULED), {}, onBack = {}) }
        }
        compose.onNodeWithText("Calls are recorded, transcribed and summarised at home").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun recentsTranscriptsBefore() {
        render("recents-transcripts-before") { Home(HomeTab.CALLS, recents = UiFixtures.recents(expandedId = "c-2051", contacts = UiFixtures.CONTACTS)) }
        compose.onAllNodesWithText("Transcript").assertCountEquals(0)
    }

    @Test
    @Config(qualifiers = COVER)
    fun recentsTranscriptsAfter() {
        render("recents-transcripts-after") {
            Home(HomeTab.CALLS, recents = UiFixtures.recents(expandedId = "c-2051", contacts = UiFixtures.CONTACTS, history = UiFixtures.TRANSCRIPT_HISTORY))
        }
        compose.onNodeWithText("Transcript").assertIsDisplayed()
        compose.onNodeWithContentDescription("Transcribing…").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun personTranscriptsBefore() {
        render("person-transcripts-before", photos = FakePhotos) { Home(HomeTab.CONTACTS, detail = { PersonScreen(UiFixtures.person(), {}, {}, {}, onBack = {}) }) }
        compose.onNodeWithText("Calls and texts").performScrollTo()
        compose.waitForIdle()
        save("person-transcripts-before-$theme")
    }

    @Test
    @Config(qualifiers = COVER)
    fun personTranscriptsAfter() {
        render("person-transcripts-after", photos = FakePhotos) {
            Home(HomeTab.CONTACTS, detail = { PersonScreen(UiFixtures.person(history = UiFixtures.TRANSCRIPT_HISTORY), {}, {}, {}, onBack = {}) })
        }
        compose.onNodeWithText("Calls and texts").performScrollTo()
        compose.waitForIdle()
        save("person-transcripts-after-$theme")
        compose.onNodeWithContentDescription("Transcript").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun transcriptReady() {
        render("transcript-ready") { Home(HomeTab.CALLS, detail = { TranscriptScreen(UiFixtures.transcript(), onBack = {}) }) }
        compose.onNodeWithText("Summary").assertIsDisplayed()
        compose.onNodeWithText("Ja, dat past prima. Dank u wel.").performScrollTo()
        compose.waitForIdle()
        save("transcript-ready-end-$theme")
    }

    @Test
    @Config(qualifiers = COVER)
    fun transcriptPending() {
        render("transcript-pending") { Home(HomeTab.CALLS, detail = { TranscriptScreen(UiFixtures.transcript(TranscriptView.Phase.PENDING), onBack = {}) }) }
        compose.onNodeWithText("Transcribing at home…").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun transcriptFailed() {
        render("transcript-failed") { Home(HomeTab.CALLS, detail = { TranscriptScreen(UiFixtures.transcript(TranscriptView.Phase.FAILED), onBack = {}) }) }
        compose.onNodeWithText("Link couldn't make a transcript of this call.").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun transcriptNotFound() {
        render("transcript-not-found") { Home(HomeTab.CALLS, detail = { TranscriptScreen(UiFixtures.transcript(TranscriptView.Phase.NOT_FOUND), onBack = {}) }) }
        compose.onNodeWithText("This call has no transcript, or it was deleted.").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun transcriptUnreachable() {
        render("transcript-unreachable") { Home(HomeTab.CALLS, detail = { TranscriptScreen(UiFixtures.transcript(TranscriptView.Phase.UNREACHABLE), onBack = {}) }) }
        compose.onNodeWithText("Try again").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun transcriptLoading() {
        render("transcript-loading") { Home(HomeTab.CALLS, detail = { TranscriptScreen(UiFixtures.transcript(TranscriptView.Phase.LOADING), onBack = {}) }) }
        compose.onNodeWithContentDescription("Loading the transcript").assertExists()
    }

    // ---- corrections and the vocabulary (docs/transcripts.md) ---------------------------------------

    /** Before: a ready transcript, read only. */
    @Test
    @Config(qualifiers = COVER)
    fun transcriptEditBefore() {
        render("transcript-edit-before") { Home(HomeTab.CALLS, detail = { TranscriptScreen(UiFixtures.transcript(name = "Tandarts De Linden"), onBack = {}) }) }
    }

    /** After: the same, on a Link that lets it be corrected: Update summary and Edit. */
    @Test
    @Config(qualifiers = COVER)
    fun transcriptEditAfter() {
        render("transcript-edit-after") { Home(HomeTab.CALLS, detail = { TranscriptScreen(UiFixtures.editableTranscript(), onBack = {}) }) }
        compose.onNodeWithText(TranscriptRules.UPDATE_SUMMARY).assertIsDisplayed()
        compose.onNodeWithText(TranscriptRules.EDIT).performScrollTo().assertIsDisplayed()
    }

    /** Edit on: a pencil on every line, and the caller's name offered for the vocabulary. */
    @Test
    @Config(qualifiers = COVER)
    fun transcriptEditMode() {
        render("transcript-edit-mode") {
            Home(HomeTab.CALLS, detail = { TranscriptScreen(UiFixtures.editableTranscript(editMode = true, addCaller = "Tandarts De Linden"), onBack = {}) })
        }
        compose.onNodeWithText(TranscriptRules.EDIT_HINT).performScrollTo()
        compose.waitForIdle()
        save("transcript-edit-mode-lines-$theme")
    }

    /** The editor over the detail, then with Remember a spelling on. */
    @Test
    @Config(qualifiers = COVER)
    fun transcriptEditDialog() {
        val turn = UiFixtures.editableTranscript().turns[0]
        render("transcript-edit-dialog") {
            Home(
                HomeTab.CALLS,
                detail = { TranscriptScreen(UiFixtures.editableTranscript(editMode = true), onBack = {}) },
                overlay = { TranscriptEditDialog(turn, sending = false, error = null, onCancel = {}, onSave = { _, _ -> }) },
            )
        }
        val field = compose.onNode(hasSetTextAction() and hasText(TranscriptRules.EDIT_FIELD))
        field.performTextClearance()
        field.performTextInput("Tandartspraktijk De Linden, goedemiddag.")
        compose.onNodeWithText(TranscriptRules.REMEMBER).performClick()
        compose.onNode(hasSetTextAction() and hasText(TranscriptRules.REMEMBER_FIELD)).let {
            it.performTextClearance()
            it.performTextInput("De Linden")
        }
        compose.waitForIdle()
        save("transcript-edit-remember-$theme")
    }

    /** The fixture's answer: the first line corrected, the summary being made again. */
    @Test
    @Config(qualifiers = COVER)
    fun transcriptSummaryUpdating() {
        render("transcript-summary-updating") { Home(HomeTab.CALLS, detail = { TranscriptScreen(UiFixtures.editableTranscript(edited = true), onBack = {}) }) }
        compose.onNodeWithText(TranscriptRules.UPDATING_SUMMARY).assertIsDisplayed()
    }

    /** Settings › Transcripts before the vocabulary, and after with its row. */
    @Test
    @Config(qualifiers = COVER)
    fun transcriptsVocabularyBefore() {
        render("transcripts-vocabulary-before") { LinkPage { TranscriptsPage(UiFixtures.quietHours(UiFixtures.SETTINGS_SCHEDULED), {}, onBack = {}) } }
    }

    @Test
    @Config(qualifiers = COVER)
    fun transcriptsVocabularyAfter() {
        render("transcripts-vocabulary-after") {
            LinkPage { TranscriptsPage(UiFixtures.quietHours(UiFixtures.SETTINGS_SCHEDULED), {}, onBack = {}, onVocabulary = {}) }
        }
        compose.onNodeWithText(VocabularyRules.ROW_LINE).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun vocabularyPage() {
        val v = VocabularyView(VocabularyView.Phase.READY, Vocabulary(3, listOf("De Linden", "Ouderkerk aan de Amstel", "Bram Visser")))
        render("vocabulary") { LinkPage { VocabularyPage(v, onBack = {}, onAdd = {}, onRemove = {}, onRetry = {}) } }
        compose.onNodeWithText(VocabularyRules.count(3)).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun vocabularyAway() {
        render("vocabulary-away") { LinkPage { VocabularyPage(VocabularyView(VocabularyView.Phase.AWAY), onBack = {}, onAdd = {}, onRemove = {}, onRetry = {}) } }
        compose.onNodeWithText(VocabularyRules.HOME_ONLY).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun vocabularyEmpty() {
        render("vocabulary-empty") {
            LinkPage { VocabularyPage(VocabularyView(VocabularyView.Phase.READY, Vocabulary(0, emptyList())), onBack = {}, onAdd = {}, onRemove = {}, onRetry = {}) }
        }
        compose.onNodeWithText(VocabularyRules.EMPTY_LIST).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = UNFOLDED)
    fun homeUnfoldedTranscript() {
        render("home-unfolded-transcript") {
            Home(
                HomeTab.CALLS,
                twoPane = true,
                unseen = 0,
                recents = UiFixtures.recents(selectedId = "c-2051", contacts = UiFixtures.CONTACTS, history = UiFixtures.TRANSCRIPT_HISTORY),
                detail = { TranscriptScreen(UiFixtures.transcript(), onKeypad = {}) },
            )
        }
        compose.onNodeWithText("Summary").assertIsDisplayed()
    }
    // ---- the assistant (contract 4.16, docs/receptionist.md) -------------------------------------

    /** Settings › Assistant on an older Link: why there is no switch. */
    @Test
    @Config(qualifiers = COVER)
    fun assistantOlderLink() {
        render("assistant-older-link") {
            LinkPage { AssistantPage(UiFixtures.quietHours(UiFixtures.SETTINGS_DEFAULT.copy(receptionist = null)), {}, onBack = {}) }
        }
        compose.onNodeWithText("The assistant needs a newer Link server").assertIsDisplayed()
        compose.onAllNodesWithText("Answer after").assertCountEquals(0)
    }

    /** A new server: the assistant is off, its delay and quiet-hours choice rest. */
    @Test
    @Config(qualifiers = COVER)
    fun assistantOff() {
        render("assistant-off") { LinkPage { AssistantPage(UiFixtures.quietHours(UiFixtures.SETTINGS_DEFAULT), {}, onBack = {}) } }
        compose.onNodeWithText("Off: calls you don't pick up go to voicemail").assertIsDisplayed()
        compose.onNodeWithContentDescription(ANSWER_AFTER_SLIDER).assertIsNotEnabled()
    }

    /** On, after 12 s, not during quiet hours (settings_response.json), with the messages it took. */
    @Test
    @Config(qualifiers = COVER)
    fun assistantOn() {
        val messages = UiFixtures.sections(entries = UiFixtures.ASSISTANT_HISTORY, contacts = UiFixtures.BOOK).flatMap { it.rows }
            .filter { r -> r.assistant.any { it == nl.digitalpals.link.api.AssistantOutcome.MESSAGE } }
        render("assistant-on") {
            LinkPage { AssistantPage(UiFixtures.quietHours(UiFixtures.SETTINGS_SCHEDULED), {}, onBack = {}, messages = messages) }
        }
        compose.onNodeWithText("Answers calls you don't pick up after 12\u00A0s").assertIsDisplayed()
        compose.onNodeWithText("How it works").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Messages it took").performScrollTo()
        compose.waitForIdle()
        save("assistant-on-scrolled-$theme")
        compose.onNodeWithText("Messages it took").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = UNFOLDED)
    fun homeUnfoldedAssistant() {
        render("home-unfolded-assistant") { LinkPage(twoPane = true, selected = Opened.Assistant) { AssistantPage(UiFixtures.quietHours(UiFixtures.SETTINGS_SCHEDULED), {}, onBack = {}) } }
        compose.onNodeWithContentDescription(ANSWER_AFTER_SLIDER).assertIsEnabled()
    }

    // ---- suspected spam (contract 4.19, docs/design/android-app/suspected-spam) ----------------

    private val spamRinging get() = UiFixtures.ringing(number = "+31612345678")

    /** Before: a stranger's number rings with nothing beside it. */
    @Test
    @Config(qualifiers = COVER)
    fun spamIncomingBefore() {
        render("spam-incoming-before") { IncomingCallScreen(spamRinging, {}, {}, locked = true) }
        compose.onAllNodesWithText("Suspected spam").assertCountEquals(0)
    }

    /** After: the Pixel's label under the caller, never in place of the number. */
    @Test
    @Config(qualifiers = COVER)
    fun spamIncomingAfter() {
        render("spam-incoming-after") { IncomingCallScreen(spamRinging.copy(suspectedSpam = true), {}, {}, locked = true) }
        compose.onNodeWithText("Suspected spam").assertIsDisplayed()
        compose.onNodeWithText("06 1234 5678").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = UNFOLDED)
    fun spamIncomingUnfolded() {
        render("spam-incoming-unfolded") { IncomingCallScreen(spamRinging.copy(suspectedSpam = true), {}, {}) }
        compose.onNodeWithText("Suspected spam").assertIsDisplayed()
    }

    /** The call screen keeps the label once picked up. */
    @Test
    @Config(qualifiers = COVER)
    fun spamInCall() {
        val call = CONNECTED.copy(direction = nl.digitalpals.link.api.Direction.INBOUND, suspectedSpam = true)
        render("spam-in-call") { InCall(call, T0 + 42_000) }
        compose.onNodeWithText("Suspected spam").assertIsDisplayed()
    }

    private fun spamBar(labelled: Boolean) = nl.digitalpals.link.domain.AssistantCallUi(
        "9e0f1a2b-3c4d-4e5f-8a6b-7c8d9e0f1a2b", number = "+31612345678", suspectedSpam = labelled,
    ).text

    @Test
    @Config(qualifiers = COVER)
    fun spamHomeBarBefore() {
        render("spam-home-bar-before") { Home(HomeTab.MESSAGES, assistantCall = spamBar(labelled = false)) }
        compose.onNodeWithText("The assistant is answering · 06 1234 5678").assertIsDisplayed()
    }

    /** Home's bar on the other tabs while the assistant answers a labelled call. */
    @Test
    @Config(qualifiers = COVER)
    fun spamHomeBar() {
        render("spam-home-bar") { Home(HomeTab.MESSAGES, assistantCall = spamBar(labelled = true)) }
        compose.onNodeWithText("The assistant is answering · 06 1234 5678 · Suspected spam").assertIsDisplayed()
    }

    private fun spamLiveCardHome(labelled: Boolean) {
        render(if (labelled) "spam-live-card" else "spam-live-card-before", photos = FakePhotos) {
            Home(
                HomeTab.CALLS,
                bars = goodBars,
                live = AssistantLiveUi("06 1234 5678", sinceMs = T0, suspectedSpam = labelled),
                recents = UiFixtures.recents(contacts = UiFixtures.BOOK, history = UiFixtures.ASSISTANT_HISTORY),
            )
        }
        compose.onNodeWithText("06 1234 5678").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun spamLiveCardBefore() {
        spamLiveCardHome(labelled = false)
        compose.onAllNodesWithText("Suspected spam").assertCountEquals(0)
    }

    /** Calls' black live card: the mark on its own line under the caller, never instead of it. */
    @Test
    @Config(qualifiers = COVER)
    fun spamLiveCard() {
        spamLiveCardHome(labelled = true)
        compose.onNodeWithText("Suspected spam").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun spamLiveBefore() {
        render("spam-live-before") { AssistantCallScreen(UiFixtures.live(), {}, {}) }
        compose.onAllNodesWithText("Suspected spam").assertCountEquals(0)
    }

    /** The assistant's live view: the label under the number, above what is said. */
    @Test
    @Config(qualifiers = COVER)
    fun spamLiveAfter() {
        render("spam-live-after") { AssistantCallScreen(UiFixtures.live().copy(suspectedSpam = true), {}, {}) }
        compose.onNodeWithText("Suspected spam").assertIsDisplayed()
        compose.onNodeWithText("06 1234 5678").assertIsDisplayed()
    }

    /** The spam history fixture over board 3's list: the label beside each labelled row. */
    private fun spamRecents(labelled: Boolean): RecentsUiState {
        val spam = nl.digitalpals.link.api.LinkJson.decodeFromString(
            nl.digitalpals.link.api.HistoryResponse.serializer(),
            nl.digitalpals.link.RepoFiles.fixture("history_response_spam.json"),
        ).entries.map { if (labelled) it else it.copy(suspectedSpam = null) }
        return UiFixtures.recents(history = spam + UiFixtures.HISTORY, expandedId = spam[1].callId)
    }

    @Test
    @Config(qualifiers = COVER)
    fun spamRecentsBefore() {
        render("spam-recents-before") { Home(HomeTab.CALLS, recents = spamRecents(labelled = false)) }
        compose.onAllNodesWithText("Suspected spam").assertCountEquals(0)
    }

    /** A folded row shows the label when any of its calls has it; the open row says which call. */
    @Test
    @Config(qualifiers = COVER)
    fun spamRecentsAfter() {
        render("spam-recents-after") { Home(HomeTab.CALLS, recents = spamRecents(labelled = true)) }
        compose.onAllNodesWithText("Suspected spam").assertCountEquals(2)
        compose.onAllNodesWithText("06 1234 5678").onFirst().assertIsDisplayed()
    }

    /** Settings › Assistant on a server without the setting: no switch. */
    @Test
    @Config(qualifiers = COVER)
    fun spamSwitchBefore() {
        val older = UiFixtures.SETTINGS_SCHEDULED.let { s -> s.copy(receptionist = s.receptionist!!.copy(spamToAssistant = null)) }
        render("spam-switch-before") { LinkPage { AssistantPage(UiFixtures.quietHours(older), {}, onBack = {}) } }
        compose.onNodeWithText("Also during quiet hours").performScrollTo()
        compose.waitForIdle()
        save("spam-switch-before-scrolled-$theme")
        compose.onAllNodesWithText("Suspected spam goes to the assistant").assertCountEquals(0)
    }

    /** The switch below the quiet-hours choice, on as a new server starts. */
    @Test
    @Config(qualifiers = COVER)
    fun spamSwitchAfter() {
        val on = UiFixtures.SETTINGS_SCHEDULED.let { s -> s.copy(receptionist = s.receptionist!!.copy(spamToAssistant = true)) }
        render("spam-switch-after") { LinkPage { AssistantPage(UiFixtures.quietHours(on), {}, onBack = {}) } }
        compose.onNodeWithText("Suspected spam goes to the assistant").performScrollTo()
        compose.waitForIdle()
        save("spam-switch-after-scrolled-$theme")
        compose.onNodeWithText("Suspected spam goes to the assistant").assertIsDisplayed()
        compose.onNodeWithText("Google Phone on the Pixel flags the call").assertIsDisplayed()
    }

    /** A call the assistant screened rings like any other, with who and why. */
    @Test
    @Config(qualifiers = COVER)
    fun incomingScreened() {
        render("incoming-screened") { IncomingCallScreen(UiFixtures.screened(), {}, {}, locked = true) }
        compose.onNodeWithText("Jan de Vries").assertIsDisplayed()
    }

    /** Before the call view arrives: only that the assistant screened it. */
    @Test
    @Config(qualifiers = COVER)
    fun incomingScreenedLoading() {
        render("incoming-screened-loading") { IncomingCallScreen(UiFixtures.screened(loaded = false), {}, {}, locked = true) }
        compose.onAllNodesWithText("Screened by the assistant", substring = true).onFirst().assertIsDisplayed()
    }

    /** The ring ended because the assistant answered: no missed call. */
    @Test
    @Config(qualifiers = COVER)
    fun incomingAssistantAnswered() {
        render("incoming-assistant-answered") { IncomingCallScreen(UiFixtures.incomingEnded(CallRules.ASSISTANT_ANSWERED), {}, {}, locked = true, endedAt = "21:04") }
        compose.onNodeWithText("The assistant answered").assertIsDisplayed()
    }

    /** While the assistant talks to a caller, Home says so. */
    @Test
    @Config(qualifiers = COVER)
    fun homeAssistantBar() {
        render("home-assistant-bar") { Home(HomeTab.MESSAGES, assistantCall = UiFixtures.ASSISTANT_BAR) }
        compose.onNodeWithText(UiFixtures.ASSISTANT_BAR).assertIsDisplayed()
    }

    // ---- send to the assistant, the live view, transcribe one call (contracts 4.14, 4.16) -------

    /** The first ring: Assistant between Decline and Answer, and the Transcribe switch. */
    @Test
    @Config(qualifiers = COVER)
    fun incomingAssistant() {
        render("incoming-assistant") { IncomingCallScreen(UiFixtures.ringing().copy(assistantOffered = true, transcribe = false), {}, {}, locked = true, onMessage = {}) }
        compose.onNodeWithText("Assistant").assertIsDisplayed()
        compose.onNodeWithText("Transcribe").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun incomingAssistantContact() {
        render("incoming-assistant-contact", photos = FakePhotos) {
            IncomingCallScreen(
                UiFixtures.ringing(number = "+31612345678", contacts = UiFixtures.CONTACTS).copy(assistantOffered = true, transcribe = true),
                {}, {}, locked = true, onMessage = {},
            )
        }
        compose.onNodeWithText("Anna de Vries").assertIsDisplayed()
    }

    /** Sent: quiet at once, every button waits for Link's answer. */
    @Test
    @Config(qualifiers = COVER)
    fun incomingAssistantSending() {
        render("incoming-assistant-sending") {
            IncomingCallScreen(UiFixtures.ringing().copy(assistantOffered = true, sendingToAssistant = true, ringing = false, transcribe = false), {}, {}, locked = true)
        }
        compose.onNodeWithText("Answer").assertIsNotEnabled()
    }

    @Test
    @Config(qualifiers = COVER)
    fun incomingSentToAssistant() {
        render("incoming-sent-to-assistant") { IncomingCallScreen(UiFixtures.incomingEnded(CallRules.SENT_TO_ASSISTANT), {}, {}, locked = true, endedAt = "21:04") }
        compose.onNodeWithText("Sent to the assistant").assertIsDisplayed()
    }

    /** The assistant couldn't take it (503, out of reach): declined instead. */
    @Test
    @Config(qualifiers = COVER)
    fun incomingAssistantDeclined() {
        render("incoming-assistant-declined") { IncomingCallScreen(UiFixtures.incomingEnded(CallRules.ASSISTANT_DECLINED), {}, {}, locked = true, endedAt = "21:04") }
        compose.onNodeWithText("The assistant couldn't take the call").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = UNFOLDED)
    fun incomingAssistantUnfolded() {
        render("incoming-assistant-unfolded") { IncomingCallScreen(UiFixtures.ringing(number = "+31612345678").copy(assistantOffered = true, transcribe = false), {}, {}, onMessage = {}) }
        compose.onNodeWithText("Assistant").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun inCallTranscribe() {
        render("in-call-transcribe") { InCall(CONNECTED.copy(transcribe = false), T0 + 192_000) }
        compose.onNodeWithText("Transcribe").assertIsDisplayed()
    }

    /** Connected with Transcribe on: it stays on until the call ends. */
    @Test
    @Config(qualifiers = COVER)
    fun inCallTranscribeLocked() {
        render("in-call-transcribe-locked") { InCall(CONNECTED.copy(transcribe = true, transcribeLocked = true), T0 + 192_000) }
        // Design B: the white pill reads "Transcribing" with a lock; TalkBack says it stays on.
        compose.onNodeWithText(TRANSCRIBING).assertIsDisplayed()
        compose.onNodeWithContentDescription(TranscriptRules.CALL_SWITCH)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, TranscriptRules.CALL_LOCKED))
    }

    @Test
    @Config(qualifiers = COVER)
    fun inCallCallingTranscribe() {
        render("in-call-calling-transcribe") { InCall(CALLING.copy(transcribe = true), T0) }
        compose.onNodeWithText("Transcribe").assertIsDisplayed()
    }

    /** A pick-up whose join didn't come up (never connected, so the incoming screen ends it): the assistant has the call again. */
    @Test
    @Config(qualifiers = COVER)
    fun incomingBackToAssistant() {
        render("incoming-back-to-assistant") { IncomingCallScreen(UiFixtures.incomingEnded(CallRules.BACK_TO_ASSISTANT), {}, {}, endedAt = "21:04") }
        compose.onNodeWithText("The assistant has the call again").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun keypadTranscribe() {
        render("keypad-transcribe") { Home(HomeTab.CALLS, keypadOpen = true, keypad = UiFixtures.keypad("0612345678").copy(transcribe = true)) }
        compose.onNodeWithContentDescription("Transcribe this call").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun keypadTranscribeOff() {
        render("keypad-transcribe-off") { Home(HomeTab.CALLS, keypadOpen = true, keypad = UiFixtures.keypad("", quietHours = true).copy(transcribe = false)) }
        compose.onNodeWithContentDescription("Transcribe this call").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = UNFOLDED)
    fun keypadTranscribeUnfolded() {
        render("keypad-transcribe-unfolded") { Home(HomeTab.CALLS, twoPane = true, keypad = UiFixtures.keypad("0612345678").copy(transcribe = true)) }
        compose.onNodeWithContentDescription("Transcribe this call").assertIsDisplayed()
    }

    /** The live view: who calls, what the caller and the assistant say (the last line still being said), Pick up. */
    @Test
    @Config(qualifiers = COVER)
    fun liveAssistant() {
        render("live-assistant") { AssistantCallScreen(UiFixtures.live(), {}, {}) }
        compose.onNodeWithText("Pick up").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun liveAssistantContact() {
        render("live-assistant-contact") { AssistantCallScreen(UiFixtures.live(name = "Jan de Vries"), {}, {}) }
        compose.onNodeWithText("Jan de Vries").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun liveConnecting() {
        render("live-connecting") { AssistantCallScreen(UiFixtures.live(stage = LiveStage.CONNECTING, segments = emptyList()).copy(transcriptLoaded = false), {}, {}) }
        compose.onNodeWithText("Connecting to the assistant…").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun livePickingUp() {
        render("live-picking-up") { AssistantCallScreen(UiFixtures.live().copy(pickingUp = true), {}, {}) }
        compose.onNodeWithText("Picking up…").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun livePickUpRefused() {
        render("live-pick-up-refused") { AssistantCallScreen(UiFixtures.live().copy(notice = "The call can't be picked up right now."), {}, {}) }
        compose.onNodeWithText("The call can't be picked up right now.").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun liveScreening() {
        render("live-screening") { AssistantCallScreen(UiFixtures.live(stage = LiveStage.SCREENING), {}, {}) }
        compose.onNodeWithText("Putting the call through").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun liveHere() {
        render("live-here") { AssistantCallScreen(UiFixtures.live(stage = LiveStage.HERE), {}, {}, onReturnToCall = {}) }
        compose.onNodeWithText("Return to call").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun liveElsewhere() {
        render("live-elsewhere") { AssistantCallScreen(UiFixtures.live(stage = LiveStage.ELSEWHERE), {}, {}) }
        compose.onNodeWithText("Answered on another phone").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun liveEnded() {
        render("live-ended") { AssistantCallScreen(UiFixtures.live(stage = LiveStage.ENDED).copy(endReason = EndReason.CALLER_CANCELLED), {}, {}) }
        compose.onNodeWithText("The caller hung up").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun liveGone() {
        render("live-gone") { AssistantCallScreen(UiFixtures.live(stage = LiveStage.ENDED, segments = emptyList()), {}, {}) }
        compose.onNodeWithText("This call has ended").assertIsDisplayed()
    }

    /** Link didn't take the ring's Transcribe change: before, the switch only went back to Link's value. */
    @Test
    @Config(qualifiers = COVER)
    fun incomingTranscribeRefusedBefore() {
        render("incoming-transcribe-refused-before") { IncomingCallScreen(UiFixtures.ringing().copy(assistantOffered = true, transcribe = true), {}, {}, locked = true) }
        compose.onNodeWithText("Couldn't turn it off: Link records this call").assertDoesNotExist()
    }

    /** Now the line under it says what Link does with the call. */
    @Test
    @Config(qualifiers = COVER)
    fun incomingTranscribeRefusedAfter() {
        render("incoming-transcribe-refused-after") {
            IncomingCallScreen(UiFixtures.ringing().copy(assistantOffered = true, transcribe = true, transcribeFailed = true), {}, {}, locked = true)
        }
        compose.onNodeWithText("Couldn't turn it off: Link records this call").assertIsDisplayed()
    }

    /** The dialer's choice didn't reach Link: the call goes on, and the switch says Link records it. */
    @Test
    @Config(qualifiers = COVER)
    fun inCallTranscribeRefused() {
        render("in-call-transcribe-refused") { InCall(CALLING.copy(transcribe = true, transcribeFailed = true), T0) }
        compose.onNodeWithText("Couldn't turn it off: Link records this call").assertIsDisplayed()
    }

    /** An older Link's live view: before, it offered Pick up, which that Link doesn't have. */
    @Test
    @Config(qualifiers = COVER)
    fun liveOlderLinkBefore() {
        render("live-older-link-before") { AssistantCallScreen(UiFixtures.live(segments = emptyList()).copy(noLiveTranscript = true), {}, {}) }
        compose.onNodeWithText("Pick up").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun liveOlderLinkAfter() {
        render("live-older-link-after") {
            AssistantCallScreen(UiFixtures.live(segments = emptyList()).copy(noLiveTranscript = true, pickUpOffered = false), {}, {})
        }
        compose.onNodeWithText("Pick up").assertDoesNotExist()
    }

    /** Over the lock screen after Assistant on the ring: before, the whole conversation showed there. */
    @Test
    @Config(qualifiers = COVER)
    fun liveLockedBefore() {
        render("live-locked-before") { AssistantCallScreen(UiFixtures.live(), {}, {}) }
        compose.onNodeWithText("06 1234 5678 · 0:05").assertExists()
    }

    /** Now who and where show, and what is said only once the phone is unlocked. */
    @Test
    @Config(qualifiers = COVER)
    fun liveLockedAfter() {
        render("live-locked-after") { AssistantCallScreen(UiFixtures.live(), {}, {}, locked = true) }
        compose.onNodeWithText("Unlock to see what's said").assertIsDisplayed()
        compose.onNodeWithText("06 1234 5678 · 0:05").assertDoesNotExist()
    }

    /** An older Link without a live transcript, and Link out of reach. */
    @Test
    @Config(qualifiers = COVER)
    fun liveNoTranscriptUnreachable() {
        render("live-no-transcript") {
            AssistantCallScreen(UiFixtures.live(segments = emptyList()).copy(noLiveTranscript = true, reachable = false), {}, {})
        }
        compose.onNodeWithText("This Link server shows no live transcript.").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = UNFOLDED)
    fun liveUnfolded() {
        render("live-unfolded") { AssistantCallScreen(UiFixtures.live(name = "Jan de Vries"), {}, {}, crease = crease) }
        compose.onNodeWithText("Pick up").assertIsDisplayed()
        assertBesideCrease(compose.onNodeWithText("Jan de Vries"), left = true)
        assertBesideCrease(compose.onNodeWithText("Pick up"), left = true)
    }

    @Test
    @Config(qualifiers = FOLD8_COVER)
    fun liveLargeText() {
        render("live-large-text", fontScale = 1.3f) { AssistantCallScreen(UiFixtures.live(), {}, {}) }
        compose.onNodeWithText("Pick up").assertIsDisplayed()
    }

    /**
     * The tightest cover at 200 % text, a contact, Link out of reach and a refused pick-up: Pick up
     * stays whole on screen and the rest scrolls above it, the transcript keeping a height of its own.
     */
    @Test
    @Config(qualifiers = FOLD8_COVER_TIGHT)
    fun fold8TightLiveLargeTextUnreachable() {
        render("fold8-tight-live-large-text-unreachable", fontScale = 2f) {
            AssistantCallScreen(
                UiFixtures.live(name = "Jan de Vries").copy(reachable = false, notice = "The call can't be picked up right now."),
                {},
                {},
            )
        }
        // Whole: the 76 dp circle and its label, not squeezed.
        compose.onNodeWithText("Pick up").assertHeightIsAtLeast(100.dp)
        assertOnScreen("Pick up", byText = true)
        compose.onNodeWithText(ReceptionistRules.CANT_REACH, substring = true).performScrollTo().assertIsDisplayed()
        // Scrolled to the end, the transcript shows at a height of its own, Pick up still under it.
        val scrolls = compose.onAllNodes(hasScrollAction())
        scrolls.onFirst().performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 100_000f) }
        compose.waitForIdle()
        scrolls[1].assertIsDisplayed().assertHeightIsAtLeast(150.dp)
        compose.onNodeWithText("Pick up").assertHeightIsAtLeast(100.dp)
        assertOnScreen("Pick up", byText = true)
    }

    @Test
    @Config(qualifiers = COVER)
    fun recentsAssistantBefore() {
        render("recents-assistant-before") { Home(HomeTab.CALLS, recents = UiFixtures.recents(history = UiFixtures.TRANSCRIPT_HISTORY)) }
    }

    /** The message on top, opened, and the call it put through. */
    @Test
    @Config(qualifiers = COVER)
    fun recentsAssistantAfter() {
        render("recents-assistant-after") {
            Home(
                HomeTab.CALLS,
                recents = UiFixtures.recents(expandedId = UiFixtures.ASSISTANT_ENTRIES[0].callId, history = UiFixtures.ASSISTANT_HISTORY),
            )
        }
        compose.onNodeWithText("Read message").assertIsDisplayed()
        compose.onNodeWithText("Urgent").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun assistantMessage() {
        render("assistant-message") { Home(HomeTab.CALLS, detail = { TranscriptScreen(UiFixtures.assistantMessage(), onBack = {}) }) }
        compose.onNodeWithText("Call back").assertIsDisplayed()
        compose.onAllNodesWithText("Assistant", substring = true).onFirst().performScrollTo()
        compose.onNodeWithText(UiFixtures.ASSISTANT_TRANSCRIPT.segments.last().text).performScrollTo()
        compose.waitForIdle()
        save("assistant-message-end-$theme")
    }

    /** The message shows while the transcript is still on its way. */
    @Test
    @Config(qualifiers = COVER)
    fun assistantMessagePending() {
        render("assistant-message-pending") {
            Home(HomeTab.CALLS, detail = { TranscriptScreen(UiFixtures.assistantMessage(TranscriptView.Phase.PENDING), onBack = {}) })
        }
        compose.onNodeWithText("Call back").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = UNFOLDED)
    fun homeUnfoldedAssistantMessage() {
        render("home-unfolded-assistant-message") {
            Home(
                HomeTab.CALLS,
                twoPane = true,
                unseen = 0,
                recents = UiFixtures.recents(selectedId = UiFixtures.ASSISTANT_ENTRIES[0].callId, history = UiFixtures.ASSISTANT_HISTORY),
                detail = { TranscriptScreen(UiFixtures.assistantMessage(), onKeypad = {}) },
            )
        }
        compose.onNodeWithText("Call back").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun personAssistantBefore() {
        render("person-assistant-before", photos = FakePhotos) { Home(HomeTab.CONTACTS, detail = { PersonScreen(UiFixtures.person(history = UiFixtures.TRANSCRIPT_HISTORY), {}, {}, {}, onBack = {}) }) }
        compose.onNodeWithText("Calls and texts").performScrollTo()
        compose.waitForIdle()
        save("person-assistant-before-$theme")
    }

    @Test
    @Config(qualifiers = COVER)
    fun personAssistantAfter() {
        render("person-assistant-after", photos = FakePhotos) {
            Home(HomeTab.CONTACTS, detail = { PersonScreen(UiFixtures.person(history = UiFixtures.ASSISTANT_HISTORY), {}, {}, {}, onBack = {}) })
        }
        compose.onNodeWithText("Calls and texts").performScrollTo()
        compose.waitForIdle()
        save("person-assistant-after-$theme")
    }

    // ---- Link AI (docs/android-app.md, “Link AI”) -------------------------------------------------

    /** Before: the Link server's shared settings without Link AI. */
    @Test
    @Config(qualifiers = COVER)
    fun aiServerBefore() {
        render("ai-server-before") { Server() }
    }

    /** After: a Link AI row with the month's warning. */
    @Test
    @Config(qualifiers = COVER)
    fun aiServerAfter() {
        render("ai-server-after") {
            LinkPage(selected = Opened.Server) {
                val shared = UiFixtures.ai()
                SettingsDirectory(UiFixtures.thisPhone(), shared, {}, {}, aiStatus = UiFixtures.AI_STATUS.status)
            }
        }
        compose.onNodeWithText(AiRules.PAGE).performScrollTo().assertIsDisplayed()
    }

    /** Settings › Link AI: this month with its warnings, the rules, the known numbers. */
    @Test
    @Config(qualifiers = COVER_WHOLE_PAGE)
    fun aiPage() {
        render("ai-page") { LinkPage { AiPage(UiFixtures.ai(), UiFixtures.AI_STATUS, {}, {}, onBack = {}) } }
        compose.onNodeWithText("This month's estimate is at 84% of the budget.").assertIsDisplayed()
        compose.onNodeWithText(AiRules.BREAK_QUIET).assertIsDisplayed()
    }

    /** An older Link: no `ai` group and no status. */
    @Test
    @Config(qualifiers = COVER)
    fun aiPageOlderLink() {
        render("ai-page-older") {
            LinkPage { AiPage(UiFixtures.ai(ai = null), nl.digitalpals.link.store.AiStatusState(notFound = true), {}, {}, onBack = {}) }
        }
        compose.onNodeWithText(AiRules.NOT_OFFERED).assertIsDisplayed()
    }

    /** Shortening how long notes are kept asks first. */
    @Test
    @Config(qualifiers = COVER)
    fun aiRetentionConfirm() {
        render("ai-retention-confirm") {
            LinkPage(overlay = { RetentionDialog(7, {}, {}) }) { AiPage(UiFixtures.ai(), UiFixtures.AI_STATUS, {}, {}, onBack = {}) }
        }
        compose.onNodeWithText(AiRules.SHORTEN_CONFIRM).assertIsDisplayed()
    }

    /** Before: searching “afspraak” finds no person, call or text. */
    @Test
    @Config(qualifiers = COVER)
    fun aiSearchBefore() {
        render("ai-search-before") { Home(HomeTab.CALLS, search = UiFixtures.search("afspraak")) }
    }

    /** After: the calls whose conversation mentions it, with their summaries, and More. */
    @Test
    @Config(qualifiers = COVER)
    fun aiSearchAfter() {
        render("ai-search-after") { Home(HomeTab.CALLS, search = UiFixtures.searchSaid(more = true)) }
        compose.onNodeWithText(ConversationSearchRules.SECTION).assertIsDisplayed()
        compose.onNodeWithText(ConversationSearchRules.MORE).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun aiSearchMoreAfterEmptyPage() {
        render("ai-search-more") { Home(HomeTab.CALLS, search = UiFixtures.searchSaid(more = true, found = emptyList())) }
        compose.onNodeWithText(ConversationSearchRules.MORE).assertIsDisplayed()
        compose.onNodeWithText("No matches").assertDoesNotExist()
    }

    /** While Link searches, and when it can't be reached. */
    @Test
    @Config(qualifiers = COVER)
    fun aiSearchSearching() {
        render("ai-search-searching") { Home(HomeTab.CALLS, search = UiFixtures.searchSaid(loading = true, found = emptyList())) }
        compose.onNodeWithText(ConversationSearchRules.SEARCHING).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun aiSearchUnreachable() {
        render("ai-search-unreachable") { Home(HomeTab.CALLS, search = UiFixtures.searchSaid(note = ConversationSearchRules.CANT_REACH, found = emptyList())) }
        compose.onNodeWithText(TranscriptRules.TRY_AGAIN).assertIsDisplayed()
    }

    /** Before: the summary with Copy and Share. */
    @Test
    @Config(qualifiers = COVER)
    fun aiSummaryBefore() {
        render("ai-summary-before") { Home(HomeTab.CALLS, detail = { TranscriptScreen(UiFixtures.transcript(), onBack = {}) }) }
    }

    /** After: Call back, Reminder and Calendar under it. */
    @Test
    @Config(qualifiers = COVER)
    fun aiSummaryAfter() {
        render("ai-summary-after") {
            Home(HomeTab.CALLS, detail = { TranscriptScreen(UiFixtures.transcript().copy(actions = true, callBack = UiFixtures.CALLBACK_CALLER), onBack = {}) })
        }
        compose.onNodeWithText(SummaryActionRules.CALL_BACK).assertIsDisplayed()
        compose.onNodeWithText(SummaryActionRules.EVENT).assertIsDisplayed()
    }

    /** Call back asks first: nothing is dialled before Call. */
    @Test
    @Config(qualifiers = COVER)
    fun aiCallBackConfirm() {
        render("ai-callback-confirm") {
            Home(
                HomeTab.CALLS,
                overlay = { CallBackDialog(UiFixtures.CALLBACK_CALLER, "Anna de Vries", {}, {}) },
                detail = { TranscriptScreen(UiFixtures.transcript().copy(actions = true, callBack = UiFixtures.CALLBACK_CALLER), onBack = {}) },
            )
        }
        compose.onNodeWithText(CallbackRules.title("Anna de Vries", "06 1234 5678")).assertIsDisplayed()
    }

    /** A calendar event to change before the calendar app gets it; the summary stays out unless chosen. */
    @Test
    @Config(qualifiers = COVER)
    fun aiEventDialog() {
        val now = java.time.ZonedDateTime.of(2026, 12, 16, 15, 0, 0, 0, UiFixtures.ZONE)
        render("ai-event-dialog") {
            Home(
                HomeTab.CALLS,
                overlay = { SummaryActionDialog(SummaryActionRules.draft(SummaryActionRules.Kind.EVENT, "Anna de Vries", now), now, null, {}, {}) },
                detail = { TranscriptScreen(UiFixtures.transcript().copy(actions = true, callBack = UiFixtures.CALLBACK_CALLER), onBack = {}) },
            )
        }
        compose.onNodeWithText(SummaryActionRules.INCLUDE_SUMMARY).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun aiReminderDialog() {
        val now = java.time.ZonedDateTime.of(2026, 12, 16, 15, 0, 0, 0, UiFixtures.ZONE)
        render("ai-reminder-dialog") {
            Home(
                HomeTab.CALLS,
                overlay = { SummaryActionDialog(SummaryActionRules.draft(SummaryActionRules.Kind.REMINDER, "Anna de Vries", now), now, null, {}, {}) },
                detail = { TranscriptScreen(UiFixtures.transcript().copy(actions = true, callBack = UiFixtures.CALLBACK_CALLER), onBack = {}) },
            )
        }
    }

    // ---- Link AI reliability: follow-ups, cost, the assistant's words (docs/android-app.md, “Link AI”) ----
    // Saved as reliability-*-after; the matching *-before shots came from the code before it.

    private val followUpNow = java.time.ZonedDateTime.of(2026, 12, 16, 15, 0, 0, 0, UiFixtures.ZONE)

    /** A made-up summary with an appointment written out in full, and one that isn't sure of it. */
    private val appointment = "Afspraak bij de tandarts op 18 maart 2030 om 14:30."
    private val tentative = "Afspraak bij de tandarts op 18 maart 2030 om 14:30 (?)"

    /** The 20:51 call's detail with [summary] and its actions, as HomeRoute builds it. */
    private fun followUpDetail(summary: String) = UiFixtures.transcript().copy(summary = summary, actions = true, callBack = UiFixtures.CALLBACK_CALLER)

    /** The summary's Call back: the number, and that the call came from it. */
    @Test
    @Config(qualifiers = COVER)
    fun reliabilityCallBackAfter() {
        render("reliability-callback-after") {
            Home(
                HomeTab.CALLS,
                overlay = { CallBackDialog(UiFixtures.CALLBACK_CALLER, "Anna de Vries", {}, {}) },
                detail = { TranscriptScreen(UiFixtures.transcript().copy(actions = true, callBack = UiFixtures.CALLBACK_CALLER), onBack = {}) },
            )
        }
        compose.onNodeWithText("Call Anna de Vries?").assertIsDisplayed()
        compose.onNodeWithText("06 1234 5678 is the number this call came from. Link calls it from your mobile number.").assertIsDisplayed()
    }

    /** The message's Call back asks too: the number the caller left, named by no one else. */
    @Test
    @Config(qualifiers = COVER)
    fun reliabilityMessageCallBackAfter() {
        val state = UiFixtures.assistantMessage()
        assertEquals(CallbackRules.Source.MESSAGE, state.callBack!!.source)
        render("reliability-message-callback-after") {
            Home(HomeTab.CALLS, overlay = { CallBackDialog(state.callBack!!, null, {}, {}) }, detail = { TranscriptScreen(state, onBack = {}) })
        }
        compose.onNodeWithText("Call 06 1234 5678?").assertIsDisplayed()
        compose.onNodeWithText("06 1234 5678 is the number the caller left with the assistant. Link calls it from your mobile number.").assertIsDisplayed()
    }

    /**
     * A message whose number Link won't call: it says so, and its button names the caller's number
     * it calls instead and says where that came from (then asks, as every Call back does).
     */
    @Test
    @Config(qualifiers = COVER)
    fun reliabilityMessageRefusedAfter() {
        val e = UiFixtures.ASSISTANT_ENTRIES[0].let { it.copy(assistant = it.assistant!!.copy(message = it.assistant!!.message!!.copy(callbackNumber = "112"))) }
        val state = UiFixtures.assistantMessage().copy(assistant = assistantDetail(e.assistant!!), callBack = CallbackRules.forEntry(e))
        assertEquals(CallbackRules.Source.CALLER, state.callBack!!.source)
        render("reliability-message-refused-after") { Home(HomeTab.CALLS, detail = { TranscriptScreen(state, onBack = {}) }) }
        compose.onNodeWithText("Emergency numbers can't be called from Link.").assertIsDisplayed()
        compose.onNodeWithText("Call 06 1234 5678 instead").assertIsDisplayed()
        compose.onNodeWithText(CallbackRules.FALLBACK_NOTE).assertIsDisplayed()
        compose.onNodeWithText("Call back").assertDoesNotExist()
    }

    /** Calendar: the appointment the summary gives in full, filled in to check; the summary stays out. */
    @Test
    @Config(qualifiers = COVER)
    fun reliabilityEventFoundAfter() {
        val draft = SummaryActionRules.draft(SummaryActionRules.Kind.EVENT, "Anna de Vries", followUpNow, appointment)
        render("reliability-event-found-after") {
            Home(
                HomeTab.CALLS,
                overlay = { SummaryActionDialog(draft, followUpNow, null, {}, {}) },
                detail = { TranscriptScreen(followUpDetail(appointment), onBack = {}) },
            )
        }
        compose.onNodeWithText("From the summary: Mon 18 Mar 2030 at 14:30. Check it.").assertIsDisplayed()
        compose.onNodeWithText(SummaryActionRules.INCLUDE_SUMMARY_LINE).assertIsDisplayed()
        compose.onNodeWithText(SummaryActionRules.SYNC_NOTE).assertIsDisplayed()
    }

    /** Calendar: a date the summary isn't sure of is never filled in; it says what to check. */
    @Test
    @Config(qualifiers = COVER)
    fun reliabilityEventUnsureAfter() {
        val draft = SummaryActionRules.draft(SummaryActionRules.Kind.EVENT, "Anna de Vries", followUpNow, tentative)
        render("reliability-event-unsure-after") {
            Home(
                HomeTab.CALLS,
                overlay = { SummaryActionDialog(draft, followUpNow, null, {}, {}) },
                detail = { TranscriptScreen(followUpDetail(tentative), onBack = {}) },
            )
        }
        compose.onNodeWithText(AppointmentRules.Doubt.TENTATIVE.text).assertIsDisplayed()
        compose.onNodeWithText("Thu 17 Dec 2026").assertIsDisplayed()
    }

    /**
     * Calendar: 02:30 on the night the clocks go forward in Amsterdam doesn't exist. The summary's
     * time isn't filled in, and the same time typed in (here: already in the field) is refused,
     * never moved to 03:30.
     */
    @Test
    @Config(qualifiers = COVER)
    fun reliabilityEventClockChangeAfter() {
        val skipped = "Afspraak bij de tandarts op 31 maart 2030 om 02:30."
        val draft = SummaryActionRules.draft(SummaryActionRules.Kind.EVENT, "Anna de Vries", followUpNow, skipped)
            .copy(date = java.time.LocalDate.of(2030, 3, 31), time = java.time.LocalTime.of(2, 30))
        assertEquals(AppointmentRules.Found.Unsure(AppointmentRules.Doubt.SKIPPED_TIME, java.time.LocalDate.of(2030, 3, 31)), draft.found)
        render("reliability-event-clock-change-after") {
            Home(
                HomeTab.CALLS,
                overlay = { SummaryActionDialog(draft, followUpNow, null, {}, {}) },
                detail = { TranscriptScreen(followUpDetail(skipped), onBack = {}) },
            )
        }
        compose.onNodeWithText(AppointmentRules.Doubt.SKIPPED_TIME.text).assertIsDisplayed()
        compose.onNodeWithText(SummaryActionRules.SKIPPED_TIME).assertIsDisplayed()
        compose.onNodeWithText(SummaryActionRules.NEXT).assertIsNotEnabled()
    }

    /** A reminder says what leaves Link and where it may sync; the summary only when turned on. */
    @Test
    @Config(qualifiers = COVER)
    fun reliabilityReminderAfter() {
        val draft = SummaryActionRules.draft(SummaryActionRules.Kind.REMINDER, "Anna de Vries", followUpNow, appointment)
        render("reliability-reminder-after") {
            Home(
                HomeTab.CALLS,
                overlay = { SummaryActionDialog(draft, followUpNow, null, {}, {}) },
                detail = { TranscriptScreen(followUpDetail(appointment), onBack = {}) },
            )
        }
        compose.onNodeWithText(SummaryActionRules.SYNC_NOTE).assertIsDisplayed()
        compose.onNodeWithText("From the summary", substring = true).assertDoesNotExist()
    }

    /** Link AI with OpenAI down and a budget without a rate. */
    private val unpricedAi = UiFixtures.ai(
        ai = nl.digitalpals.link.api.AiSettings(
            favouritesBreakQuiet = true,
            knownNumbers = listOf("+31612345678"),
            favouritesRule = nl.digitalpals.link.api.AiRule.RING,
            unknownRule = nl.digitalpals.link.api.AiRule.ASSISTANT,
            retentionDays = 30,
            budgetCents = 2500,
            rateCentsPerMinute = 0,
        ),
    )
    private val openAiDown = nl.digitalpals.link.store.AiStatusState(
        status = nl.digitalpals.link.api.AiStatus("2026-12", 1260, 0, listOf(nl.digitalpals.link.api.AiIssue.OPENAI_UNAVAILABLE)),
    )

    /** OpenAI down stops only the assistant; Ring and Favourites keep spam calls; the budget needs a rate. */
    @Test
    @Config(qualifiers = COVER_WHOLE_PAGE)
    fun reliabilityAiPageAfter() {
        render("reliability-ai-page-after") { LinkPage { AiPage(unpricedAi, openAiDown, {}, {}, onBack = {}) } }
        compose.onNodeWithText(AiRules.issueText(nl.digitalpals.link.api.AiIssue.OPENAI_UNAVAILABLE, openAiDown.status!!, null)).assertIsDisplayed()
        compose.onNodeWithText(AiRules.NO_RATE).assertIsDisplayed()
        compose.onNodeWithText(AiRules.WHO_FOOTER).assertIsDisplayed()
    }

    /** Both editors in US dollars: the budget warns without a rate, the rate says its limit. */
    @Test
    @Config(qualifiers = COVER)
    fun reliabilityCostEditorAfter() {
        render("reliability-cost-editor-after") { LinkPage { AiPage(unpricedAi, openAiDown, {}, {}, onBack = {}) } }
        compose.onNodeWithText(AiRules.RATE).performScrollTo().performClick()
        compose.onNodeWithText(AiRules.BUDGET).performScrollTo().performClick()
        compose.waitForIdle()
        val fields = compose.onAllNodes(hasSetTextAction())
        fields[fields.fetchSemanticsNodes().size - 2].performTextReplacement("25,50")
        fields[fields.fetchSemanticsNodes().size - 1].performTextReplacement("100.01")
        compose.onNodeWithText("At most $100.00 a minute.").performScrollTo().assertIsDisplayed()
        compose.onAllNodesWithText(AiRules.NO_RATE).onFirst().assertExists()
        compose.waitForIdle()
        save("reliability-cost-editor-after-$theme")
        // The rate's Save is off while it is too much; the budget's (25,50) is on.
        val saves = compose.onAllNodesWithText(AiRules.SAVE)
        saves[0].assertIsEnabled()
        saves[1].assertIsNotEnabled()
    }

    /** Settings › Assistant: favourites and Ring callers keep spam calls; quiet hours keep messages quiet. */
    @Test
    @Config(qualifiers = COVER)
    fun reliabilityAssistantAfter() {
        render("reliability-assistant-after") { LinkPage { AssistantPage(UiFixtures.quietHours(UiFixtures.SETTINGS_SCHEDULED), {}, onBack = {}) } }
        compose.onNodeWithText(ReceptionistRules.SPAM_FOOTER).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(ReceptionistRules.WHEN_FOOTER).assertIsDisplayed()
        compose.waitForIdle()
        save("reliability-assistant-after-$theme")
    }

    /** Quiet hours: the assistant's messages wait without a notification. */
    @Test
    @Config(qualifiers = COVER)
    fun reliabilityQuietHoursAfter() {
        val scheduled = UiFixtures.SETTINGS_SCHEDULED
        val answering = scheduled.receptionist!!.copy(enabled = true, duringQuietHours = true)
        render("reliability-quiet-hours-after") { Quiet(UiFixtures.quietHours(scheduled.copy(receptionist = answering))) }
        compose.onNodeWithText(QuietHoursWords.LET_ASSISTANT).performScrollTo().assertIsOn()
        compose.onNodeWithText(
            "All calls go straight to the assistant. Its messages wait in Recents without a notification. Texts still arrive.",
        ).performScrollTo().assertIsDisplayed()
        compose.waitForIdle()
        save("reliability-quiet-hours-after-$theme")
    }

    /**
     * The call service's unanswered assistant call (missed: the assistant couldn't answer), over a
     * made-up call the assistant answered and then stopped working on.
     */
    private fun unansweredRecents(): RecentsUiState {
        val unanswered = nl.digitalpals.link.api.LinkJson.decodeFromString(
            nl.digitalpals.link.api.HistoryResponse.serializer(),
            nl.digitalpals.link.RepoFiles.fixture("history_response_assistant_unanswered.json"),
        ).entries.single()
        val stopped = unanswered.copy(
            callId = "5a6b7c8d-9e0f-4a1b-8c2d-3e4f5a6b7c8d",
            outcome = "assistant",
            device = "assistant",
            remote = nl.digitalpals.link.api.RemoteParty("+31201234567", "allowed"),
            startedAt = "2026-12-10T20:40:05Z",
            endedAt = "2026-12-10T20:41:30Z",
            assistant = nl.digitalpals.link.api.HistoryAssistant("2026-12-10T20:40:18Z", nl.digitalpals.link.api.AssistantOutcome.FAILED),
        )
        return UiFixtures.recents(history = listOf(unanswered, stopped) + UiFixtures.HISTORY, expandedId = unanswered.callId)
    }

    @Test
    @Config(qualifiers = COVER)
    fun reliabilityRecentsAfter() {
        render("reliability-recents-after") { Home(HomeTab.CALLS, recents = unansweredRecents()) }
        // Missed, and why, once: the open row adds only when.
        compose.onNodeWithText("Missed · assistant couldn't answer").assertIsDisplayed()
        compose.onAllNodesWithText("couldn't answer", substring = true).assertCountEquals(1)
        compose.onNodeWithText("Today, 22:04").assertIsDisplayed()
        compose.onNodeWithText("Assistant failed", substring = true).assertIsDisplayed()
        compose.onAllNodesWithText("voicemail", substring = true).assertCountEquals(0)
    }

    /** The live view of the call service's unanswered call: it never answered, and no voicemail is promised. */
    @Test
    @Config(qualifiers = COVER)
    fun reliabilityLiveEndedAfter() {
        val view = nl.digitalpals.link.api.LinkJson.decodeFromString(
            nl.digitalpals.link.api.CallView.serializer(),
            nl.digitalpals.link.RepoFiles.fixture("call_inbound_assistant_unanswered.json"),
        )
        val state = UiFixtures.live(stage = AssistantLiveRules.stage(view), segments = emptyList())
            .copy(number = null, withheld = true, endReason = view.endReasonValue, assistantAnswered = view.assistant != null)
        render("reliability-live-ended-after") { AssistantCallScreen(state, {}, {}) }
        compose.onNodeWithText(ReceptionistRules.COULDNT_ANSWER).assertIsDisplayed()
        compose.onAllNodesWithText("voicemail", substring = true).assertCountEquals(0)
    }

    /** Link sees the AI worker gone or behind, maybe with no recorded call waiting; 12% of the budget. */
    private val workerStalled = nl.digitalpals.link.store.AiStatusState(
        status = nl.digitalpals.link.api.AiStatus("2026-12", 1260, 120, listOf(nl.digitalpals.link.api.AiIssue.TRANSCRIPTION_STALLED)),
    )

    /** Settings › Link AI: the worker's card says what Link knows, never that recorded calls wait. */
    @Test
    @Config(qualifiers = COVER)
    fun reliabilityTranscriptionStalledAfter() {
        render("reliability-transcription-stalled-after") { LinkPage { AiPage(UiFixtures.ai(), workerStalled, {}, {}, onBack = {}) } }
        compose.onNodeWithText(AiRules.issueText(nl.digitalpals.link.api.AiIssue.TRANSCRIPTION_STALLED, workerStalled.status!!, null)).assertIsDisplayed()
    }

    /** Settings › Link server: the Link AI row with the worker's warning as its only one. */
    @Test
    @Config(qualifiers = COVER)
    fun reliabilityTranscriptionStalledRowAfter() {
        val shared = UiFixtures.ai()
        val line = AiRules.rowLine(workerStalled.status, shared.shownAi)
        render("reliability-transcription-stalled-row-after") {
            LinkPage(selected = Opened.Server) {
                SettingsDirectory(UiFixtures.thisPhone(), shared, {}, {}, aiStatus = workerStalled.status)
            }
        }
        compose.onNodeWithText(line).assertIsDisplayed()
    }

    // ---- Link AI reliability, round 2: dayparts, put-off appointments, a changed time, unpriced cost ----
    // Saved as reliability-*-after; the matching *-before shots came from the code before it.

    /** The event dialog over the 20:51 call's detail, with [summary] as its summary. */
    @Composable
    private fun EventDialog(summary: String) {
        val draft = SummaryActionRules.draft(SummaryActionRules.Kind.EVENT, "Anna de Vries", followUpNow, summary)
        Home(
            HomeTab.CALLS,
            overlay = { SummaryActionDialog(draft, followUpNow, null, {}, {}) },
            detail = { TranscriptScreen(followUpDetail(summary), onBack = {}) },
        )
    }

    /** “3 uur 's middags” is 15:00. */
    @Test
    @Config(qualifiers = COVER)
    fun reliabilityEventDaypartAfter() {
        render("reliability-event-daypart-after") { EventDialog("Afspraak bij de tandarts op 18 maart 2030 om 3 uur 's middags.") }
        compose.onNodeWithText("From the summary: Mon 18 Mar 2030 at 15:00. Check it.").assertIsDisplayed()
        compose.onNode(hasSetTextAction() and hasText("15:00")).assertIsDisplayed()
    }

    /** “3 uur” alone could be morning or afternoon: never filled in as 03:00. */
    @Test
    @Config(qualifiers = COVER)
    fun reliabilityEventHourAfter() {
        render("reliability-event-hour-after") { EventDialog("Afspraak bij de tandarts op 18 maart 2030 om 3 uur.") }
        compose.onNodeWithText(AppointmentRules.Doubt.AMBIGUOUS_TIME.text).assertIsDisplayed()
        // The day it gives, and the usual 10:00 to check; never 03:00.
        compose.onNodeWithText("Mon 18 Mar 2030").assertIsDisplayed()
        compose.onNode(hasSetTextAction() and hasText("10:00")).assertIsDisplayed()
    }

    /** “11 uur 's nachts” could be 11:00 or 23:00: never filled in as the morning. */
    @Test
    @Config(qualifiers = COVER)
    fun reliabilityEventNightAfter() {
        render("reliability-event-night-after") { EventDialog("Ophalen van Schiphol op 18 maart 2030 om 11 uur 's nachts.") }
        compose.onNodeWithText(AppointmentRules.Doubt.AMBIGUOUS_TIME.text).assertIsDisplayed()
        // The day it gives, and the usual 10:00 to check; never 11:00.
        compose.onNodeWithText("Mon 18 Mar 2030").assertIsDisplayed()
        compose.onNode(hasSetTextAction() and hasText("10:00")).assertIsDisplayed()
    }

    /** A put-off appointment's old day and time are never filled in. */
    @Test
    @Config(qualifiers = COVER)
    fun reliabilityEventPostponedAfter() {
        render("reliability-event-postponed-after") { EventDialog("Uitgesteld: tandarts op 18 maart 2030 om 14:30.") }
        compose.onNodeWithText(AppointmentRules.Doubt.CANCELLED.text).assertIsDisplayed()
        compose.onNodeWithText("Thu 17 Dec 2026").assertIsDisplayed()
    }

    /** Once Alex changes the day or the time, the summary's line no longer applies and goes. */
    @Test
    @Config(qualifiers = COVER)
    fun reliabilityEventEditedAfter() {
        val line = "From the summary: Mon 18 Mar 2030 at 14:30. Check it."
        render("reliability-event-edited-after") { EventDialog(appointment) }
        compose.onNodeWithText(line).assertIsDisplayed()
        compose.onNode(hasSetTextAction() and hasText("14:30")).performTextReplacement("16:00")
        compose.waitForIdle()
        save("reliability-event-edited-after-$theme")
        compose.onNodeWithText(line).assertDoesNotExist()
        compose.onNodeWithText("Mon 18 Mar 2030").assertIsDisplayed()
    }

    /** Another day: the line goes too, and stays gone back on the summary's day, as on the iPhone. */
    @Test
    @Config(qualifiers = COVER)
    fun eventDayChangedDropsTheSummaryLine() {
        val line = "From the summary: Mon 18 Mar 2030 at 14:30. Check it."
        compose.setContent { LinkTheme(darkTheme = dark, dynamicColor = false) { EventDialog(appointment) } }
        compose.onNodeWithText(line).assertIsDisplayed()
        compose.onNodeWithContentDescription("Day after").performClick()
        compose.onNodeWithText(line).assertDoesNotExist()
        compose.onNodeWithText("Tue 19 Mar 2030").assertIsDisplayed()
        compose.onNodeWithContentDescription("Day before").performClick()
        compose.onNodeWithText(line).assertDoesNotExist()
    }

    /** A doubt goes the same way once Alex types a time. */
    @Test
    @Config(qualifiers = COVER)
    fun eventTimeChangedDropsTheDoubt() {
        compose.setContent { LinkTheme(darkTheme = dark, dynamicColor = false) { EventDialog(tentative) } }
        compose.onNodeWithText(AppointmentRules.Doubt.TENTATIVE.text).assertIsDisplayed()
        compose.onNode(hasSetTextAction() and hasText("10:00")).performTextReplacement("11:00")
        compose.onNodeWithText(AppointmentRules.Doubt.TENTATIVE.text).assertDoesNotExist()
    }

    /** No rate (budget $25), and Link's answer from before the rate was cleared: $21.00 and a budget warning. */
    private val staleUnpriced = nl.digitalpals.link.store.AiStatusState(
        status = nl.digitalpals.link.api.AiStatus("2026-12", 1260, 2100, listOf(nl.digitalpals.link.api.AiIssue.BUDGET_WARNING)),
    )

    /** The budget cleared, and Link's answer from before that: its budget warning. */
    private val staleCleared = nl.digitalpals.link.store.AiStatusState(
        status = nl.digitalpals.link.api.AiStatus("2026-12", 1260, 840, listOf(nl.digitalpals.link.api.AiIssue.BUDGET_WARNING)),
    )

    private val clearedBudget = UiFixtures.ai(ai = UiFixtures.ai().shownAi!!.copy(budgetCents = 0))

    /** Settings › Link AI without a rate: no cost, no percentage and no budget warning, only the minutes. */
    @Test
    @Config(qualifiers = COVER_WHOLE_PAGE)
    fun reliabilityCostUnpricedAfter() {
        render("reliability-cost-unpriced-after") { LinkPage { AiPage(unpricedAi, staleUnpriced, {}, {}, onBack = {}) } }
        compose.onNodeWithText("${AiRules.COST_UNKNOWN} · 21 min").assertIsDisplayed()
        compose.onNodeWithText("$21.00", substring = true).assertDoesNotExist()
        compose.onNodeWithText("This month's estimate is", substring = true).assertDoesNotExist()
        compose.onNodeWithText(AiRules.NO_RATE).assertIsDisplayed()
    }

    /** The Link server page's Link AI row without a rate. */
    @Test
    @Config(qualifiers = COVER)
    fun reliabilityCostRowUnpricedAfter() {
        val st = staleUnpriced.status!!
        val ai = unpricedAi.shownAi
        assertTrue(AiRules.rowWarnings(st, ai).isNotEmpty())
        render("reliability-cost-row-unpriced-after") {
            LinkPage(selected = Opened.Server) {
                SettingsDirectory(UiFixtures.thisPhone(), unpricedAi, {}, {}, aiStatus = st)
            }
        }
        compose.onNodeWithText(AiRules.NO_RATE_ROW).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("This month's estimate is", substring = true).assertDoesNotExist()
    }

    /** The Link server page's Link AI row once the budget is cleared. */
    @Test
    @Config(qualifiers = COVER)
    fun reliabilityCostRowClearedAfter() {
        val st = staleCleared.status!!
        val ai = clearedBudget.shownAi
        assertTrue(AiRules.rowWarnings(st, ai).isEmpty())
        render("reliability-cost-row-cleared-after") {
            LinkPage(selected = Opened.Server) {
                SettingsDirectory(UiFixtures.thisPhone(), clearedBudget, {}, {}, aiStatus = st)
            }
        }
        compose.onNodeWithText("$8.40 this month").performScrollTo().assertIsDisplayed()
    }

    /** An amount that isn't one: Save is off, to the eye and to TalkBack. */
    @Test
    @Config(qualifiers = COVER)
    fun reliabilityCostSaveAfter() {
        render("reliability-cost-save-after") { LinkPage { AiPage(UiFixtures.ai(), UiFixtures.AI_STATUS, {}, {}, onBack = {}) } }
        compose.onNodeWithText(AiRules.BUDGET).performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText(AiRules.SAVE).assertIsEnabled()
        compose.onNode(hasSetTextAction() and hasText("10.00")).performTextReplacement("12.345")
        compose.onNodeWithText(AiRules.NOT_AMOUNT).performScrollTo().assertIsDisplayed()
        compose.waitForIdle()
        save("reliability-cost-save-after-$theme")
        // Off for TalkBack too, and a tap keeps the editor open with what was typed.
        compose.onNodeWithText(AiRules.SAVE).assertIsNotEnabled()
        compose.onNodeWithText(AiRules.SAVE).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Disabled))
        compose.onNode(hasSetTextAction() and hasText("12.345")).assertExists()
        // A real amount turns it back on.
        compose.onNode(hasSetTextAction() and hasText("12.345")).performTextReplacement("12,50")
        compose.onNodeWithText(AiRules.SAVE).assertIsEnabled()
    }
}
