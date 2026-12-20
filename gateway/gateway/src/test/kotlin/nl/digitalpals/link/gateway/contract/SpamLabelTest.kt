package nl.digitalpals.link.gateway.contract

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The suspected spam rule against the shared vectors (gateway/contract/README.md, "Suspected spam"). */
class SpamLabelTest {
    private fun fixture(name: String) =
        checkNotNull(javaClass.getResource("/$name")).readText()

    @Test fun followsTheSharedVectors() {
        val cases = Json.parseToJsonElement(fixture("spam-labels.json")).jsonObject.getValue("cases").jsonArray
        assertTrue(cases.size >= 50)
        var labelled = 0
        for (case in cases.map { it.jsonObject }) {
            val about = case.getValue("about").jsonPrimitive.content
            val texts = case.getValue("texts").jsonArray.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
            val want = case.getValue("spam").jsonPrimitive.boolean
            if (want) labelled++
            assertEquals(about, want, SpamLabel.suspectedSpam(texts))
        }
        assertTrue(labelled in 1 until cases.size)
    }

    @Test fun readsOnlyGooglePhoneAndKnowsItsNegatives() {
        assertEquals("com.google.android.dialer", SpamLabel.DIALER_PACKAGE)
        assertEquals(listOf("not spam", "geen spam", "kein spam"), SpamLabel.NEGATIVES)
        // A CharSequence that isn't a String, as Notification extras give them.
        assertTrue(SpamLabel.suspectedSpam(listOf(StringBuilder("Likely spam"))))
        assertFalse(SpamLabel.suspectedSpam(emptyList()))
    }
}
