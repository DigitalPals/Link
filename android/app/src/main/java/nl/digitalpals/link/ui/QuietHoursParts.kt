package nl.digitalpals.link.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import nl.digitalpals.link.api.QuietHours
import nl.digitalpals.link.domain.QuietHoursRules
import nl.digitalpals.link.ui.theme.IosType
import java.time.ZoneId
import kotlin.math.max

/**
 * The words of the Quiet hours page (docs/design/unified-settings): the summary card's
 * label and status, the schedule's zone note, and the line under the exceptions.
 */
object QuietHoursWords {
    const val EVERY_DAY = "Every day"
    const val OFF = "Off"
    const val OFF_SPOKEN = "Quiet hours off"
    const val SCHEDULE = "Schedule"
    const val DURING = "During quiet hours"
    const val LET_FAVOURITES = "Let favourites ring"
    const val LET_ASSISTANT = "Let the assistant answer"

    /** The small line over the status: “Every day” for a schedule, else the page's name. */
    fun label(q: QuietHours): String = if (q.mode == QuietHours.SCHEDULED) EVERY_DAY else QuietHoursRules.TITLE

    /** “Amsterdam time” for Europe/Amsterdam: the city of the settings' zone. */
    fun zoneNote(zone: ZoneId): String {
        val city = zone.id.substringAfterLast('/').replace('_', ' ')
        return "$city time"
    }

    /**
     * What happens to calls while quiet hours apply, with the exceptions as they are:
     * favourites ring through ([favourites]), the assistant takes the rest ([assistant]).
     */
    fun during(favourites: Boolean, assistant: Boolean): String = buildString {
        append(if (favourites) "Other calls" else "All calls")
        if (assistant) {
            append(" go straight to the assistant. Its messages wait in Recents without a notification.")
        } else {
            append(" go straight to voicemail.")
        }
        append(" Texts still arrive.")
    }
}

/**
 * The summary card at the top of Quiet hours: a canal skyline at dusk behind the [label] and
 * Link's [status] (null: off). TalkBack reads it as one line, the status.
 */
@Composable
internal fun QuietSkylineCard(label: String, status: String?, modifier: Modifier = Modifier) {
    val scene = remember { SkylineScene() }
    Column(
        modifier
            .padding(horizontal = Seg.Side)
            .fillMaxWidth()
            .heightIn(min = 147.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(Skyline.Base)
            .drawBehind { scene.draw(this) }
            .semantics(mergeDescendants = true) {}
            .padding(horizontal = 16.dp, vertical = 19.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            label,
            style = Skyline.LabelStyle,
            color = Skyline.LabelInk,
            modifier = Modifier.clearAndSetSemantics {},
        )
        if (status != null) {
            Text(status, style = Skyline.StatusStyle, color = Color.White)
        } else {
            // “Off” only on screen: the Off choice below is the one node that says it.
            Text(
                QuietHoursWords.OFF,
                style = Skyline.StatusStyle,
                color = Color.White,
                modifier = Modifier.clearAndSetSemantics { contentDescription = QuietHoursWords.OFF_SPOKEN },
            )
        }
    }
}

private object Skyline {
    const val W = 338f
    const val H = 151f
    val Base = Color(0xFF26245D)
    val LabelInk = Color(0xFFE2E4FF)
    val LabelStyle = IosType.footnote.copy(fontWeight = FontWeight.SemiBold)
    val StatusStyle = IosType.title3.copy(fontWeight = FontWeight.Bold)
    val Sky = arrayOf(0f to Color(0xFF1B205F), 0.44f to Color(0xFF474A9C), 0.72f to Color(0xFFAD8ED6), 1f to Color(0xFFF8A67E))
    val Moon = Color(0xFFFFF5CD)
    val Hills = Color(0xFF6261AB)
    val Water = Color(0xFF282D71)
    val WaterLight = Color(0xFF9299EE)
    val WaterGlow = Color(0xFFF7C497)
    val WindowLit = Color(0xFFFFCD90)
    val WindowDim = Color(0xFF9699DA)
    val Houses = listOf(Color(0xFF282965), Color(0xFF353780), Color(0xFF22245B), Color(0xFF484993))
    val Heights = intArrayOf(9, 16, 10, 19, 14, 24, 16, 24, 30, 18, 22, 32, 28, 40, 26, 34, 25)
}

private fun path(d: String): Path = PathParser().parsePathString(d).toPath()

@Immutable
private class SkylineHouse(val x: Float, val y: Float, val body: Path, val fill: Color, val windows: List<SkylineWindow>)

@Immutable
private class SkylineWindow(val x: Float, val y: Float, val color: Color, val alpha: Float)

/** The design's SVG (a 338 × 151 view box, cropped to fill like `xMidYMid slice`), drawn once per size. */
private class SkylineScene {
    private val moon = path("M272 24a21 21 0 1 0 15 31 22 22 0 0 1-15-31")
    private val sparkles = path("M227 22l1 4 4 1-4 1-1 4-1-4-4-1 4-1ZM308 38l1 3 3 1-3 1-1 3-1-3-3-1 3-1Z")
    private val hills = path(
        "M0 97l22-8 22 8 15-12 17 10h12V82h7v13h14l13-8 14 8 25-13 18 10h14V74h4l3-20 3 20h4v17h12V80h30v10h89v36H0Z",
    )
    private val ripples = path("M0 130h338M7 138h46m8 5h16m20-8h30m25 6h71m3 5h23m42-10h35")
    private val glints = path("M44 133h17m-14 3h7m107-3h12m-9 4h15m78-4h29m-36 4h25m-13 4h22m-15 3h9")
    private val stars = List(27) { i ->
        Triple(((i * 47) % 146 + 180).toFloat(), ((i * 19) % 72 + 4).toFloat(), if (i % 3 == 0) 1f else 0.6f)
    }
    private val houses = Skyline.Heights.mapIndexed { i, h ->
        val roof = when (i % 3) {
            0 -> "M0 0h3v-4h3v-4h6v4h3v4h3"
            1 -> "M0 0l9-10 9 10"
            else -> "M0 0l4-5h10l4 5"
        }
        val windows = List((h / 8) * 3) { j ->
            SkylineWindow(
                x = 3f + 5f * (j % 3),
                y = 3f + 8f * (j / 3),
                color = if ((7 * i + 3 * j) % 5 < 2) Skyline.WindowLit else Skyline.WindowDim,
                alpha = if ((i + j) % 3 == 0) 0.45f else 1f,
            )
        }
        SkylineHouse(i * 20f, 126f - h, path("${roof}v${h}H0Z"), Skyline.Houses[i % 4], windows)
    }
    private val sky = Brush.verticalGradient(colorStops = Skyline.Sky, startY = 0f, endY = 140f)
    private val halo = Brush.radialGradient(
        0f to Color(0xFFDBDBFF).copy(alpha = 0.38f),
        1f to Color(0xFFA8A9FF).copy(alpha = 0f),
        center = Offset(266f, 43f),
        radius = 63f,
    )

    fun draw(scope: DrawScope) = with(scope) {
        val s = max(size.width / Skyline.W, size.height / Skyline.H)
        val dx = (size.width - Skyline.W * s) / 2f
        val dy = (size.height - Skyline.H * s) / 2f
        withTransform({
            translate(dx, dy)
            scale(s, s, pivot = Offset.Zero)
        }) {
            drawRect(sky, size = Size(Skyline.W, 140f))
            drawCircle(halo, radius = 63f, center = Offset(266f, 43f))
            drawPath(moon, Skyline.Moon)
            stars.forEach { (x, y, r) -> drawCircle(Color.White, radius = r, center = Offset(x, y), alpha = 0.72f) }
            drawPath(sparkles, Color.White)
            drawPath(hills, Skyline.Hills)
            houses.forEach { house ->
                translate(house.x, house.y) {
                    drawPath(house.body, house.fill)
                    house.windows.forEach { w ->
                        drawRect(w.color, topLeft = Offset(w.x, w.y), size = Size(2.6f, 4f), alpha = w.alpha)
                    }
                }
            }
            drawRect(Skyline.Water, topLeft = Offset(0f, 125f), size = Size(Skyline.W, 28f))
            drawPath(ripples, Skyline.WaterLight, alpha = 0.55f, style = Stroke(width = 1f))
            drawPath(glints, Skyline.WaterGlow, alpha = 0.8f, style = Stroke(width = 1f))
        }
    }
}
