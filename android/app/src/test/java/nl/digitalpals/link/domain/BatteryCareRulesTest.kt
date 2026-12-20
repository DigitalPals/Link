package nl.digitalpals.link.domain

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.api.BatteryCare
import nl.digitalpals.link.api.BatteryCarePatch
import nl.digitalpals.link.api.GatewayBattery
import nl.digitalpals.link.api.LinkJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Battery care: the merge, checks and notice against the call service's vectors, and the words the app shows. */
class BatteryCareRulesTest {
    private fun care(o: JsonObject) = BatteryCare(o.getValue("enabled").jsonPrimitive.boolean, o.getValue("limit_percent").jsonPrimitive.int)

    /** The request's battery_care as sent: decoded by the app's own type. */
    private fun patch(o: JsonObject?): BatteryCarePatch? = o?.let { LinkJson.decodeFromJsonElement(BatteryCarePatch.serializer(), it) }

    /** contract/testdata/battery_care_rules.json `patch_cases`, with contract.BatteryCareNotice. */
    @Test
    fun patchCasesMatchTheContract() {
        val cases = LinkJson.parseToJsonElement(RepoFiles.text("server/callsvc/contract/testdata/battery_care_rules.json"))
            .jsonObject.getValue("patch_cases").jsonArray
        assertTrue(cases.size >= 15)
        for (c in cases.map { it.jsonObject }) {
            val about = c.getValue("about").jsonPrimitive.content
            val stored = care(c.getValue("stored").jsonObject)
            val p = c.getValue("patch").let { if (it is JsonNull) null else it.jsonObject }
            val result = BatteryCareRules.merge(stored, patch(p))
            val error = c.getValue("error").let { if (it is JsonNull) null else it.jsonObject }
            val notice = c.getValue("notice").jsonPrimitive.contentOrNull
            if (error == null) {
                val want = care(c.getValue("want").jsonObject)
                assertEquals(about, BatteryCareRules.Merge.Ok(want), result)
                assertEquals(about, notice, BatteryCareRules.notice(stored, want))
            } else {
                assertEquals(about, 422, error.getValue("status").jsonPrimitive.int)
                assertEquals(about, "invalid_field", error.getValue("code").jsonPrimitive.content)
                val invalid = result as? BatteryCareRules.Merge.Invalid ?: throw AssertionError("$about: $result")
                assertEquals(about, error.getValue("field").jsonPrimitive.contentOrNull, invalid.field)
                assertNull(about, notice)
            }
        }
    }

    @Test
    fun theLevelsAreSixtyToNinetyFiveInFives() {
        assertEquals(listOf(60, 65, 70, 75, 80, 85, 90, 95), BatteryCareRules.LIMITS)
        assertTrue(BatteryCareRules.LIMITS.all(BatteryCareRules::limitValid))
        listOf(55, 59, 61, 82, 96, 100, 0, -80).forEach { assertFalse("$it", BatteryCareRules.limitValid(it)) }
        assertEquals(80, BatteryCareRules.DEFAULT_PERCENT)
    }

    @Test
    fun theSectionsWords() {
        assertEquals("Charges to 80%, then starts again at 75%", BatteryCareRules.switchLine(BatteryCare(true, 80)))
        assertEquals("Charges to 100%", BatteryCareRules.switchLine(BatteryCare(false, 80)))
        assertEquals("Link can't use that level.", BatteryCareRules.refusal("battery_care.limit_percent"))
        assertEquals("Protects the Pixel's battery while it's always plugged in.", BatteryCareRules.WHY)
    }

    /** Status: “Good · 312 cycles · Limited to 80%” after the level. */
    @Test
    fun theStatusLine() {
        val b = GatewayBattery(80, GatewayBattery.CHARGING, 304, health = "good", cycles = 312, care = "on", careLimitPercent = 80)
        assertEquals("Good · 312 cycles · Limited to 80%", BatteryCareRules.healthLine(b))
        assertEquals("Good · Charges to 100%", BatteryCareRules.healthLine(b.copy(cycles = null, care = "off", careLimitPercent = null)))
        assertEquals("Overheating · 1 cycle · Can't limit charging", BatteryCareRules.healthLine(b.copy(health = "overheat", cycles = 1, care = "unavailable", careLimitPercent = null)))
        // An older Gateway reports none of it.
        assertNull(BatteryCareRules.healthLine(GatewayBattery(80, GatewayBattery.CHARGING, 304)))
        assertTrue(BatteryCareRules.healthBad("cold"))
        assertFalse(BatteryCareRules.healthBad("good"))
        assertFalse(BatteryCareRules.healthBad("unknown"))
        assertFalse(BatteryCareRules.healthBad("something_new"))
        GatewayBattery.HEALTHS.forEach { assertTrue(it, BatteryCareRules.health(it).isNotBlank()) }
        assertEquals("Health unknown", BatteryCareRules.health("something_new"))
    }
}
