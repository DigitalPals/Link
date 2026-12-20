package nl.digitalpals.link.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Contacts
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import nl.digitalpals.link.ui.theme.IosType
import nl.digitalpals.link.ui.theme.LinkTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

/**
 * This phone › Colours › Wallpaper in dark mode: the wallpaper's primary is a light pastel, so what
 * sits on the tint takes the scheme's onPrimary (dark), never white (about 1.7 : 1 on the pastel).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "w412dp-h915dp-xhdpi")
class OnTintTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    /** A wallpaper's dark scheme as Material You makes one: a pastel blue primary, a dark navy onPrimary. */
    private val wallpaper = darkColorScheme(
        primary = Color(0xFFA8C7FA),
        onPrimary = Color(0xFF062E6F),
        primaryContainer = Color(0xFF0842A0),
        onPrimaryContainer = Color(0xFFD3E3FD),
        secondaryContainer = Color(0xFF3E4759),
        onSecondaryContainer = Color(0xFFDAE2F9),
    )

    /** What sits on the tint, one at a time on black, each with its text or glyph. */
    private val pieces: List<Pair<String, @Composable () -> Unit>> = listOf(
        "BigButton" to { BigButton("Pair this phone", {}) },
        "PillButton" to { PillButton("Call back", {}, filled = true) },
        "our bubble" to { ChatBubble(mine = true) { Text("On my way!", style = IosType.body, color = bubbleTextColor(true)) } },
        "active line status" to { LineStatusIcon(Icons.Rounded.Mic, on = true) },
        "the call button" to { CallPill({}, "Call") },
        "Settings selected" to { SettingsButton({}, selected = true) },
        "an icon square in the tint" to { IconSquare(Icons.Filled.Contacts, size = 58.dp, container = LinkTheme.ios.tint) },
    )

    @Test
    fun theWallpapersOnPrimaryIsTheOnTint() {
        var tint = Color.Unspecified
        var onTint = Color.Unspecified
        var onDial = Color.Unspecified
        compose.setContent {
            LinkTheme(darkTheme = true, dynamicColor = true, wallpaper = wallpaper) {
                tint = LinkTheme.ios.tint
                onTint = LinkTheme.ios.onTint
                onDial = LinkTheme.colors.onDial
            }
        }
        compose.waitForIdle()
        assertEquals(wallpaper.primary, tint)
        assertEquals(wallpaper.onPrimary, onTint)
        assertEquals(wallpaper.onPrimary, onDial)
    }

    @Test
    fun linkBlueKeepsWhiteOnTheTint() {
        var onTint = Color.Unspecified
        compose.setContent { LinkTheme(darkTheme = true, dynamicColor = false) { onTint = LinkTheme.ios.onTint } }
        compose.waitForIdle()
        assertEquals(Color.White, onTint)
    }

    @Test
    fun whatSitsOnAWallpaperTintIsDrawnInItsOnPrimary() {
        var which by mutableIntStateOf(0)
        compose.setContent {
            LinkTheme(darkTheme = true, dynamicColor = true, wallpaper = wallpaper) {
                Box(Modifier.fillMaxSize().background(Color.Black).padding(24.dp), contentAlignment = Alignment.Center) {
                    pieces[which].second()
                }
            }
        }
        pieces.forEachIndexed { i, (name, _) ->
            which = i
            compose.waitForIdle()
            val pixels = window()
            val white = pixels.count { near(it, Color.White, 24) }
            val onPrimary = pixels.count { near(it, wallpaper.onPrimary, 40) }
            assertEquals("$name: white on the pastel tint", 0, white)
            assertTrue("$name: nothing drawn in the scheme's onPrimary ($onPrimary pixels)", onPrimary > 20)
        }
    }

    /** The window's pixels, as the screenshot tests draw it. */
    private fun window(): IntArray {
        var out = IntArray(0)
        compose.runOnUiThread {
            val view = compose.activity.window.decorView
            val bmp = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bmp))
            out = IntArray(bmp.width * bmp.height).also { bmp.getPixels(it, 0, bmp.width, 0, 0, bmp.width, bmp.height) }
        }
        return out
    }

    private fun near(argb: Int, color: Color, tolerance: Int): Boolean {
        val c = color.toArgb()
        return abs(((argb shr 16) and 0xFF) - ((c shr 16) and 0xFF)) <= tolerance &&
            abs(((argb shr 8) and 0xFF) - ((c shr 8) and 0xFF)) <= tolerance &&
            abs((argb and 0xFF) - (c and 0xFF)) <= tolerance
    }
}
