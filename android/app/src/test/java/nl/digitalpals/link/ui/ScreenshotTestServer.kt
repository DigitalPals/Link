package nl.digitalpals.link.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import kotlinx.serialization.KSerializer
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.api.ActivityResponse
import nl.digitalpals.link.api.AssistantVoicesResponse
import nl.digitalpals.link.api.BackupsResponse
import nl.digitalpals.link.api.GatewayCommand
import nl.digitalpals.link.api.GatewayLogs
import nl.digitalpals.link.api.GatewayTiming
import nl.digitalpals.link.api.LinkJson
import nl.digitalpals.link.api.Release
import nl.digitalpals.link.api.ReleasesResponse
import nl.digitalpals.link.api.RestartTarget
import nl.digitalpals.link.domain.ActivityRules
import nl.digitalpals.link.domain.GatewayRules
import nl.digitalpals.link.domain.LinkTiles
import nl.digitalpals.link.domain.ServerAddress
import nl.digitalpals.link.domain.ServerPageRules
import nl.digitalpals.link.store.ActivityState
import nl.digitalpals.link.store.GatewayDiagnosticsState
import nl.digitalpals.link.store.GatewayState
import nl.digitalpals.link.store.RestartUi
import nl.digitalpals.link.store.ServerPageState
import nl.digitalpals.link.store.VoicesState
import nl.digitalpals.link.ui.theme.LinkTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private const val COVER = "w412dp-h915dp-xhdpi"
private const val UNFOLDED = "w884dp-h1104dp-xhdpi"

/**
 * The server page, the activity log, voices and remote control wired to the call service
 * (contract 4.10, 4.17, 4.18), in light and dark. Like [ScreenshotTest],
 * `-Dlink.screenshots.dir=/abs/path` saves one PNG per screen and theme (`event-log-light.png`).
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class)
class ScreenshotTestServer(private val theme: String) {
    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun themes(): List<Array<Any>> = listOf(arrayOf("light"), arrayOf("dark"))

        fun <T> fixture(name: String, s: KSerializer<T>): T = LinkJson.decodeFromString(s, RepoFiles.fixture(name))

        /** The activity fixture's morning. */
        val ACTIVITY_NOW: Instant = Instant.parse("2026-12-15T10:00:00Z")
        val ACTIVITY: ActivityResponse by lazy { fixture("activity_response.json", ActivityResponse.serializer()) }
        val BACKUPS: BackupsResponse by lazy { fixture("backups_response.json", BackupsResponse.serializer()) }

        /** What Link publishes: the fixture's Android release and a Gateway newer than the Pixel's 0.13.4. */
        val RELEASES: ReleasesResponse by lazy {
            fixture("releases_response.json", ReleasesResponse.serializer())
                .copy(gateway = Release("0.13.5", 135, "2033-05-17T20:00:00Z", 9_400_000))
        }
        val VOICES: VoicesState by lazy {
            VoicesState(voices = fixture("assistant_voices_response.json", AssistantVoicesResponse.serializer()).voices, loaded = true)
        }
        val LOGS: GatewayLogs by lazy { fixture("gateway_logs_response.json", GatewayLogs.serializer()) }
        val TIMING: GatewayTiming by lazy { fixture("gateway_timing_response.json", GatewayTiming.serializer()) }
        val ANSWERED: GatewayCommand by lazy { fixture("gateway_command_answered.json", GatewayCommand.serializer()) }
    }

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    /** Sets [content], runs [before] (a scroll), then saves the window. */
    private fun render(name: String, before: () -> Unit = {}, content: @Composable () -> Unit) {
        compose.setContent {
            LinkTheme(darkTheme = theme == "dark", dynamicColor = false) {
                CompositionLocalProvider(LocalPhotos provides PhotoSource.NONE) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) { content() }
                }
            }
        }
        compose.waitForIdle()
        before()
        compose.waitForIdle()
        save("$name-$theme")
    }

    private fun save(name: String) {
        val dirPath = System.getProperty("link.screenshots.dir")?.takeIf { it.isNotBlank() } ?: return
        val dir = File(dirPath).apply { mkdirs() }
        var shot: Bitmap? = null
        compose.runOnUiThread {
            val view = compose.activity.window.decorView
            val bmp = Bitmap.createBitmap(view.width.coerceAtLeast(1), view.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bmp))
            shot = bmp
        }
        FileOutputStream(File(dir, "$name.png")).use { out -> shot?.compress(Bitmap.CompressFormat.PNG, 100, out) }
    }

    private fun scrollTo(text: String) = { compose.onNodeWithText(text).performScrollTo(); Unit }

    // ---- home ------------------------------------------------------------------------------------

    private fun activityRows() = ActivityRules.rows(ACTIVITY.events, "Galaxy Z Fold8", ACTIVITY_NOW, UiFixtures.ZONE)

    @Composable
    private fun LinkTab(twoPane: Boolean = false) {
        LinkTabScreen(
            linkTabState(
                UiFixtures.status(UiFixtures.STATUS_GOOD), UiFixtures.quietHours(UiFixtures.SETTINGS_SCHEDULED), UiFixtures.gateway(UiFixtures.GATEWAY_PAIRED),
                LinkTiles.DEFAULT, home = true, paused = false, phonesOffered = true, nowMs = UiFixtures.GATEWAY_NOW, zone = UiFixtures.ZONE,
            ),
            {}, {},
            activity = activitySetup(activityRows(), notFound = false),
            setupFirst = twoPane,
        )
    }

    /** Home as HomeRoute shows it: [tab] with [detail] over it (cover) or on the right (unfolded). */
    @Composable
    private fun Home(
        tab: HomeTab = HomeTab.LINK,
        twoPane: Boolean = false,
        detail: (@Composable () -> Unit)? = null,
        overlay: (@Composable () -> Unit)? = null,
        recents: RecentsUiState = UiFixtures.recents(),
    ) {
        HomeScreen(
            tab = tab,
            twoPane = twoPane,
            unseenMissed = 0,
            onTab = {},
            keypad = {},
            calls = { RecentsScreen(recents, {}, {}, {}, {}) },
            link = { LinkTab(twoPane) },
            settingsList = if (twoPane) ({
                SettingsDirectory(UiFixtures.thisPhone(), UiFixtures.ai(), {}, {}, current = Opened.Server)
            }) else null,
            linkPane = { StatusScreen(UiFixtures.status(UiFixtures.STATUS_GOOD), UiFixtures.GATEWAY_NOW, UiFixtures.ZONE, onBack = null) },
            detail = detail,
            overlay = overlay,
        )
    }

    // ---- the Link tab and the Event log ------------------------------------------------------------

    @Test
    @Config(qualifiers = COVER)
    fun linkActivity() {
        // Your setup's Activity row: the newest event and when; the Event log has the rest.
        val newest = activityRows().first()
        render("link-activity", before = scrollTo("${newest.text} · ${newest.time}")) { Home() }
        compose.onNodeWithText("${newest.text} · ${newest.time}").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun eventLog() {
        render("event-log") {
            Home(detail = { EventLogPage(ActivityState(events = ACTIVITY.events, more = true, loaded = true), activityRows(), onBack = {}, onMore = {}) })
        }
        compose.onNodeWithText("The line was down for 2 min").assertIsDisplayed()
        compose.onNodeWithText(ActivityRules.OLDER).performScrollTo().assertIsDisplayed()
    }

    // ---- Link server ------------------------------------------------------------------------------

    private val serverState = ServerPageState(releases = RELEASES, backups = BACKUPS)

    @Composable
    private fun Server(restart: RestartUi = RestartUi(), gateNote: String? = null, twoPane: Boolean = false) {
        val now = Instant.ofEpochMilli(UiFixtures.GATEWAY_NOW)
        ServerPage(
            UiFixtures.status(UiFixtures.STATUS_GOOD), UiFixtures.GATEWAY_NOW, UiFixtures.ZONE,
            onBack = if (twoPane) null else ({}),
            appReleases = { shape ->
                val line = ServerPageRules.releasesLine(RELEASES, UiFixtures.STATUS_GOOD, "0.3.0")
                AppReleasesRow(shape, line, line.startsWith(ServerPageRules.UPDATE_WAITING)) {}
            },
            backups = { shape -> BackupsRow(shape, ServerPageRules.backupsLine(BACKUPS, now, UiFixtures.ZONE), ServerPageRules.backupsTone(BACKUPS, Instant.parse("2026-12-15T10:00:00Z"))) {} },
            eventLog = { shape -> EventLogRow(shape) {} },
            maintenance = { MaintenanceCard(restart, {}, gateNote) },
        )
    }

    @Test
    @Config(qualifiers = COVER)
    fun serverMaintenance() {
        render("server-maintenance", before = scrollTo(MAINTENANCE_FOOTER)) { Home(detail = { Server() }) }
        compose.onNodeWithText("Update waiting: the Pixel").assertIsDisplayed()
        compose.onNodeWithText("Restart call service").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun serverRestartSheet() {
        render("server-restart-sheet") {
            Home(detail = { Server() }, overlay = { RestartSheet(RestartTarget.ASTERISK, {}, {}) })
        }
        compose.onNodeWithText("Restart Asterisk?").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun serverRestarting() {
        val watch = ServerPageRules.Watch(RestartTarget.CALLSVC, Instant.ofEpochMilli(UiFixtures.GATEWAY_NOW), "2033-05-17T19:00:00Z")
        render("server-restarting", before = scrollTo("Restarting the call service…")) { Home(detail = { Server(RestartUi(watch = watch)) }) }
        compose.onNodeWithText("Restarting the call service…").assertIsDisplayed()
        compose.onNodeWithText("Restart Asterisk").assertIsNotEnabled()
    }

    @Test
    @Config(qualifiers = UNFOLDED)
    fun serverUnfolded() {
        render("server-unfolded") {
            Home(twoPane = true, detail = {
                Server(
                    RestartUi(message = "Only while no call is running. Try again when the call has ended.", tone = nl.digitalpals.link.domain.StatusRules.Tone.WARN),
                    twoPane = true,
                )
            })
        }
        compose.onNodeWithText("Search settings").assertIsDisplayed()
        compose.onNodeWithText("App releases").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun appReleases() {
        render("app-releases") {
            Home(detail = { AppReleasesPage(serverState, ServerPageRules.releaseCards(RELEASES, UiFixtures.STATUS_GOOD, "0.3.0", Instant.ofEpochMilli(UiFixtures.GATEWAY_NOW), UiFixtures.ZONE), onBack = {}) })
        }
        compose.onNodeWithText(ServerPageRules.UPDATE_WAITING).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun backups() {
        render("backups") { Home(detail = { BackupsPage(serverState, Instant.parse("2026-12-15T10:00:00Z").toEpochMilli(), UiFixtures.ZONE, onBack = {}) }) }
        compose.onNodeWithText("Today at 04:02").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun backupsNone() {
        render("backups-none") { Home(detail = { BackupsPage(ServerPageState(releases = RELEASES, backups = BackupsResponse()), UiFixtures.GATEWAY_NOW, UiFixtures.ZONE, onBack = {}) }) }
        compose.onNodeWithText(ServerPageRules.NO_BACKUP).assertIsDisplayed()
    }

    // ---- Assistant --------------------------------------------------------------------------------

    @Test
    @Config(qualifiers = COVER)
    fun assistantVoice() {
        val shared = UiFixtures.quietHours(UiFixtures.SETTINGS_SCHEDULED)
        // The voice row: its name over its description, the play button before them.
        render("assistant-voice", before = scrollTo("Cedar")) {
            Home(
                detail = {
                    AssistantPage(
                        shared, {}, onBack = {},
                        voice = { shape -> VoiceRow(shape, shared.shownReceptionist!!.voice, VOICES, {}, null) },
                    )
                },
            )
        }
        compose.onNodeWithText("Cedar").assertIsDisplayed()
        compose.onNodeWithText("Dutch").assertIsDisplayed()
        compose.onNodeWithContentDescription("Play Cedar").assertIsDisplayed()
    }

    // ---- Link Gateway -----------------------------------------------------------------------------

    @Composable
    private fun Gateway(state: GatewayState, overlay: (@Composable () -> Unit)? = null) {
        Home(
            overlay = overlay,
            detail = {
                GatewayPage(
                    state, UiFixtures.GATEWAY_NOW, UiFixtures.ZONE, GatewayRules.checks(wifi = true, vpn = false, address = ServerAddress.Kind.HOME), GatewayActions(),
                    remoteControl = { RemoteControlSection(state, RELEASES.gateway?.versionName, {}, {}) },
                    callTiming = { shape -> CallTimingRow(shape, TIMING) {} },
                )
            },
        )
    }

    /** The paired fixture with every command, and its last one [last]. */
    private fun remote(last: GatewayCommand?) = UiFixtures.gateway(
        UiFixtures.GATEWAY_PAIRED.copy(commands = UiFixtures.GATEWAY_PAIRED.commands!!.copy(supported = GatewayCommand.KINDS, last = last)),
    )

    @Test
    @Config(qualifiers = COVER)
    fun gatewayRemote() {
        render("gateway-remote", before = scrollTo("Remote control")) { Gateway(remote(null)) }
        compose.onNodeWithText("Update to 0.13.5").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun gatewayRemoteResult() {
        render("gateway-remote-result", before = scrollTo("Test call answered after 3.1 s")) { Gateway(remote(ANSWERED)) }
        compose.onNodeWithText("Test call answered after 3.1 s").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun gatewayRemoteOpen() {
        val open = ANSWERED.copy(kind = GatewayCommand.SEND_LOGS, state = GatewayCommand.SENT, outcome = null, answerMs = null, finishedAt = null)
        render("gateway-remote-open", before = scrollTo("Send logs: the Pixel is on it…")) { Gateway(remote(open)) }
        compose.onNodeWithText("Restart Gateway").assertIsNotEnabled()
    }

    @Test
    @Config(qualifiers = COVER)
    fun gatewayRestartSheet() {
        render("gateway-restart-sheet") { Gateway(remote(null), overlay = { CommandSheet(GatewayCommand.RESTART, {}, {}) }) }
        compose.onNodeWithText("Restart the Gateway?").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun gatewayLogs() {
        render("gateway-logs") { Home(detail = { GatewayLogsPage(GatewayDiagnosticsState(logs = LOGS, logsLoaded = true), UiFixtures.GATEWAY_NOW, UiFixtures.ZONE, onBack = {}) }) }
        compose.onNodeWithText("command send_logs").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun gatewayLogsNone() {
        render("gateway-logs-none") { Home(detail = { GatewayLogsPage(GatewayDiagnosticsState(noLogs = true, logsLoaded = true), UiFixtures.GATEWAY_NOW, UiFixtures.ZONE, onBack = {}) }) }
        compose.onNodeWithText(nl.digitalpals.link.domain.GatewayRemoteRules.LOGS_NONE).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun callTiming() {
        render("call-timing") { Home(detail = { CallTimingPage(GatewayDiagnosticsState(timing = TIMING), UiFixtures.GATEWAY_NOW, UiFixtures.ZONE, onBack = {}) }) }
        compose.onNodeWithText("1.3 s").assertIsDisplayed()
    }

    // ---- This phone and the calls -----------------------------------------------------------------

    @Test
    @Config(qualifiers = COVER)
    fun thisPhoneHalfFolded() {
        render("this-phone-half-folded", before = scrollTo("Speaker when half-folded")) {
            Home(
                tab = HomeTab.CALLS,
                detail = {
                    ThisPhoneScreen(UiFixtures.thisPhone(), {}, {}, {}, {}, {}, onBack = {}, page = Opened.Local.RINGING, foldRows = { shape -> SpeakerWhenHalfFoldedRow(true, {}, shape) })
                },
            )
        }
        // Design B: the Fold group's rows have no lines; its footer says when they don't apply.
        compose.onNodeWithText("Speaker when half-folded").assertIsDisplayed()
        compose.onNodeWithText(FOLD_FOOTER).assertIsDisplayed()
    }

    /** Board 3 with summaries: the call to Anna and the one answered on the iPhone. */
    private val summarised = UiFixtures.TRANSCRIPT_HISTORY.map {
        when (it.callId) {
            "c-2051" -> it.copy(summary = "Dinner moves to Saturday at 19:00.")
            "c-1930" -> it.copy(transcript = "ready", summary = "The garage confirms the car is ready tomorrow after twelve.")
            else -> it
        }
    }

    @Test
    @Config(qualifiers = COVER)
    fun callsSummaries() {
        val sections = UiFixtures.sections(entries = summarised, contacts = UiFixtures.CONTACTS)
        val recents = UiFixtures.recents(contacts = UiFixtures.CONTACTS, history = summarised)
            .copy(summaries = nl.digitalpals.link.domain.RecentsRules.summaries(sections.flatMap { it.rows }, summarised))
        render("calls-summaries") { Home(tab = HomeTab.CALLS, recents = recents) }
        compose.onNodeWithText("Dinner moves to Saturday at 19:00.").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = COVER)
    fun personSummary() {
        render("person-summary") { Home(tab = HomeTab.CONTACTS, detail = { PersonScreen(UiFixtures.person(history = summarised), {}, {}, {}, onBack = {}) }) }
        compose.onNodeWithText("Dinner moves to Saturday at 19:00.").performScrollTo().assertIsDisplayed()
    }
}
