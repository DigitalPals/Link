package nl.digitalpals.link.domain

import java.time.ZoneId
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.api.LinkJson
import nl.digitalpals.link.api.QuietHours
import nl.digitalpals.link.api.QuietHoursPatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Quiet hours: the merge and checks against the call service's vectors, and the words the app shows. */
class QuietHoursRulesTest {
    private fun group(o: JsonObject) = QuietHoursRules.Group(
        o.getValue("mode").jsonPrimitive.content,
        o.getValue("from").jsonPrimitive.content,
        o.getValue("until").jsonPrimitive.content,
    )

    /** The request's quiet_hours as sent: decoded by the app's own type. */
    private fun patch(o: JsonObject?): QuietHoursPatch? = o?.let { LinkJson.decodeFromJsonElement(QuietHoursPatch.serializer(), it) }

    /** contract/testdata/settings_rules.json `patch_cases` (`notice` is the server's alone). */
    @Test
    fun patchCasesMatchTheContract() {
        val cases = LinkJson.parseToJsonElement(RepoFiles.text("server/callsvc/contract/testdata/settings_rules.json"))
            .jsonObject.getValue("patch_cases").jsonArray
        assertTrue(cases.size >= 20)
        for (c in cases.map { it.jsonObject }) {
            val about = c.getValue("about").jsonPrimitive.content
            val stored = group(c.getValue("stored").jsonObject)
            val p = c.getValue("patch").let { if (it is JsonNull) null else it.jsonObject }
            val result = QuietHoursRules.merge(stored, patch(p))
            val error = c.getValue("error").let { if (it is JsonNull) null else it.jsonObject }
            if (error == null) {
                val want = group(c.getValue("want").jsonObject)
                assertEquals(about, QuietHoursRules.Merge.Ok(want), result)
            } else {
                assertEquals(about, 422, error.getValue("status").jsonPrimitive.int)
                assertEquals(about, "invalid_field", error.getValue("code").jsonPrimitive.content)
                val invalid = result as? QuietHoursRules.Merge.Invalid ?: throw AssertionError("$about: $result")
                assertEquals(about, error.getValue("field").jsonPrimitive.contentOrNull, invalid.field)
            }
        }
    }

    @Test
    fun equalTimesSayStartAndEndCantBeTheSame() {
        val stored = QuietHoursRules.Group(QuietHours.SCHEDULED, "22:00", "07:00")
        val same = QuietHoursRules.merge(stored, QuietHoursPatch(from = "07:00")) as QuietHoursRules.Merge.Invalid
        assertEquals(QuietHoursRules.Problem.SAME, same.problem)
        assertEquals("Start and end can't be the same.", QuietHoursRules.refusal(same.problem))
        // Link's 422 for the same change reads the same.
        assertEquals("Start and end can't be the same.", QuietHoursRules.refusal("quiet_hours.until", stored, QuietHoursPatch(from = "07:00")))
        assertEquals("That time can't be used.", QuietHoursRules.refusal("quiet_hours.from", stored, QuietHoursPatch(from = "23:00")))
        assertEquals("Link didn't take the change. Try again.", QuietHoursRules.refusal("version", stored, QuietHoursPatch(mode = "on")))
    }

    @Test
    fun settingsRowSaysOffOnOrTheHours() {
        assertEquals("Off", QuietHoursRules.summary(QuietHours(QuietHours.OFF, "22:00", "07:00")))
        assertEquals("On", QuietHoursRules.summary(QuietHours(QuietHours.ON, "22:00", "07:00", active = true)))
        assertEquals("22:30–07:00", QuietHoursRules.summary(QuietHours(QuietHours.SCHEDULED, "22:30", "07:00", active = true)))
        // A mode from a newer Link: what applies now.
        assertEquals("On", QuietHoursRules.summary(QuietHours("weekends", "22:00", "07:00", active = true)))
        assertEquals("Off", QuietHoursRules.summary(QuietHours("weekends", "22:00", "07:00", active = false)))
    }

    @Test
    fun statusLineReadsChangesAtInTheSettingsZone() {
        val amsterdam = QuietHoursRules.zone("Europe/Amsterdam")
        assertNull(QuietHoursRules.statusLine(QuietHours(QuietHours.OFF, "22:00", "07:00"), amsterdam))
        assertEquals("On now", QuietHoursRules.statusLine(QuietHours(QuietHours.ON, "22:00", "07:00", active = true), amsterdam))
        // 05:00 UTC in May is 07:00 in Amsterdam (CEST), whatever the phone's own zone.
        val active = QuietHours(QuietHours.SCHEDULED, "22:30", "07:00", active = true, changesAt = "2033-05-18T05:00:00Z")
        assertEquals("On until 07:00", QuietHoursRules.statusLine(active, amsterdam))
        // 21:30 UTC in December is 22:30 in Amsterdam (CET).
        val later = QuietHours(QuietHours.SCHEDULED, "22:30", "07:00", active = false, changesAt = "2026-12-14T21:30:00Z")
        assertEquals("Starts at 22:30", QuietHoursRules.statusLine(later, amsterdam))
        // Not the phone's zone: the same instant in London would be 21:30.
        assertEquals("Starts at 21:30", QuietHoursRules.statusLine(later, ZoneId.of("Europe/London")))
        // Without changes_at, the schedule's own end or start.
        assertEquals("On until 07:00", QuietHoursRules.statusLine(active.copy(changesAt = null), amsterdam))
        assertEquals("Starts at 22:30", QuietHoursRules.statusLine(later.copy(changesAt = null), amsterdam))
        // An unknown zone falls back to contract.SettingsTimeZone.
        assertEquals(ZoneId.of("Europe/Amsterdam"), QuietHoursRules.zone("Mars/Olympus"))
        assertEquals(ZoneId.of("Europe/Amsterdam"), QuietHoursRules.zone(null))
    }

    @Test
    fun timesForThePicker() {
        assertEquals(22 to 30, QuietHoursRules.parts("22:30"))
        assertEquals(0 to 0, QuietHoursRules.parts("00:00"))
        assertNull(QuietHoursRules.parts("7:00"))
        assertNull(QuietHoursRules.parts("24:00"))
        assertEquals("07:05", QuietHoursRules.time(7, 5))
        assertEquals("23:59", QuietHoursRules.time(23, 59))
        assertTrue(QuietHoursRules.validTime(QuietHoursRules.time(0, 0)))
    }
}
