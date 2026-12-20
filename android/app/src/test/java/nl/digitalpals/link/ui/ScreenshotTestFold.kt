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
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import java.io.File
import java.io.FileOutputStream
import nl.digitalpals.link.ui.theme.LinkTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The Fold's inner screen turned sideways and half-folded on a table, the hinge across the middle.
 * Robolectric draws no system bars, so the hinge sits at half the window's height.
 */
private const val TABLETOP = "w1104dp-h884dp-land-xhdpi"

/**
 * The call screens half-folded (the redesign's tabletop), in light and dark. Like [ScreenshotTest],
 * `-Dlink.screenshots.dir=/abs/path` saves one PNG per screen and theme (`in-call-tabletop-light.png`).
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = TABLETOP)
class ScreenshotTestFold(private val theme: String) {
    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun themes(): List<Array<Any>> = listOf(arrayOf("light"), arrayOf("dark"))
    }

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val hinge = Hinge(442.dp, 442.dp)

    private fun render(name: String, content: @Composable () -> Unit) {
        compose.setContent {
            LinkTheme(darkTheme = theme == "dark", dynamicColor = false) {
                CompositionLocalProvider(LocalPhotos provides PhotoSource.NONE) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) { content() }
                }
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
            val view = compose.activity.window.decorView
            val bmp = Bitmap.createBitmap(view.width.coerceAtLeast(1), view.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bmp))
            shot = bmp
        }
        FileOutputStream(File(dir, "$name.png")).use { out -> shot?.compress(Bitmap.CompressFormat.PNG, 100, out) }
    }

    /** Anna on the speaker the fold turned on, transcribed, 12:41 in. */
    private val connected = UiFixtures.CONNECTED.copy(
        name = "Anna de Vries",
        contactLabel = "Mobile",
        muted = false,
        routes = listOf(UiFixtures.EARPIECE, UiFixtures.SPEAKER),
        route = UiFixtures.SPEAKER,
        speakerByFold = true,
        transcribe = true,
        transcribeLocked = true,
    )

    @Composable
    private fun InCall(call: nl.digitalpals.link.domain.CallUi, keypad: Boolean = false) {
        InCallScreen(call, UiFixtures.T0 + 761_000, keypad, false, {}, {}, {}, {}, {}, {}, {}, tabletop = hinge)
    }

    @Test
    fun inCallTabletop() {
        render("in-call-tabletop") { InCall(connected) }
        compose.onNodeWithText("Speaker on · half-folded").assertIsDisplayed()
    }

    @Test
    fun inCallTabletopCalling() {
        render("in-call-tabletop-calling") { InCall(UiFixtures.CALLING.copy(transcribe = false)) }
        compose.onNodeWithText("Calling…").assertIsDisplayed()
    }

    @Test
    fun inCallKeypadTabletop() {
        render("in-call-keypad-tabletop") { InCall(connected.copy(dtmf = "12#"), keypad = true) }
        compose.onNodeWithText("Hide").assertIsDisplayed()
    }

    @Test
    fun incomingTabletop() {
        render("incoming-tabletop") {
            IncomingCallScreen(
                UiFixtures.ringing(number = "+31612345678", contacts = UiFixtures.CONTACTS).copy(assistantOffered = true, transcribe = false),
                {}, {},
                locked = true,
                tabletop = hinge,
                onMessage = {},
            )
        }
        compose.onNodeWithText("Answer").assertIsDisplayed()
    }

    @Test
    fun liveTabletop() {
        render("live-tabletop") { AssistantCallScreen(UiFixtures.live(name = "Jan de Vries"), {}, {}, tabletop = hinge) }
        compose.onNodeWithText("Pick up").assertIsDisplayed()
    }
}
