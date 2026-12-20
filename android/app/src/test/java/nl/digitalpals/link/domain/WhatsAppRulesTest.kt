package nl.digitalpals.link.domain

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.api.LinkJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The WhatsApp text and number rules against the vectors the Go and Swift code run too. */
class WhatsAppRulesTest {
    private val vectors: JsonObject =
        LinkJson.parseToJsonElement(RepoFiles.text("server/callsvc/contract/testdata/whatsapp_rules.json")).jsonObject

    private fun JsonObject.str(key: String): String? = this[key]?.takeIf { it != JsonNull }?.jsonPrimitive?.content

    @Test
    fun textVectors() {
        val cases = vectors.getValue("text").jsonArray
        assertTrue(cases.size >= 20)
        for (case in cases.map { it.jsonObject }) {
            val about = case.str("about")!!
            val pad = "a".repeat(case["pad"]?.jsonPrimitive?.int ?: 0)
            val check = WhatsAppRules.checkText(pad + case.str("in")!!)
            val want = case.str("want")
            if (want != null) {
                assertTrue(about, check.ok)
                assertEquals(about, pad + want, check.text)
            } else {
                assertEquals(about, case.str("problem"), check.problem?.wire)
                assertNull(about, check.text)
            }
        }
    }

    @Test
    fun numberVectors() {
        val cases = vectors.getValue("numbers").jsonArray
        assertTrue(cases.size >= 20)
        for (case in cases.map { it.jsonObject }) {
            assertEquals(case.str("about"), case.str("want"), WhatsAppRules.normalizeNumber(case.str("in")!!))
        }
    }

    /** What only a Kotlin (UTF-16) string can hold: a lone surrogate is unsupported, as invalid UTF-8 is in Go. */
    @Test
    fun loneSurrogates() {
        assertEquals(WhatsAppRules.TextProblem.UNSUPPORTED, WhatsAppRules.checkText("a\uD83D").problem)
        assertEquals(WhatsAppRules.TextProblem.UNSUPPORTED, WhatsAppRules.checkText("\uDC4Db").problem)
        assertEquals(WhatsAppRules.TextProblem.UNSUPPORTED, WhatsAppRules.checkText("\uD83D\uD83D\uDC4D").problem)
        assertTrue(WhatsAppRules.checkText("\uD83D\uDC4D").ok)
        assertNull(WhatsAppRules.normalizeNumber("+3161234567\uD83D"))
    }

    @Test
    fun spacesMatchWhiteSpace() {
        // The White_Space list, as Go's unicode.IsSpace has it; Java's isWhitespace differs (no
        // U+00A0, U+2007, U+202F; it has the separators U+001C–U+001F), so the list is explicit.
        val expected = setOf(0x09, 0x0a, 0x0b, 0x0c, 0x0d, 0x20, 0x85, 0xa0, 0x1680, 0x2028, 0x2029, 0x202f, 0x205f, 0x3000) + (0x2000..0x200a)
        for (cp in 0..0x3000) assertEquals(Integer.toHexString(cp), cp in expected, WhatsAppRules.isSpace(cp))
    }

    @Test
    fun ids() {
        assertTrue(WhatsAppRules.isChatId("wc_4f1d2c3b5a6978e0a1b2c3d4e5f60718"))
        assertFalse(WhatsAppRules.isChatId("wm_4f1d2c3b5a6978e0a1b2c3d4e5f60718"))
        assertFalse(WhatsAppRules.isChatId("120363012345678901@g.us"))
        assertTrue(WhatsAppRules.isMessageId("wm_8e7d6c5b4a39281706f5e4d3c2b1a090"))
        assertFalse(WhatsAppRules.isMessageId("wm_8E7D6C5B4A39281706F5E4D3C2B1A090"))
    }

    @Test
    fun checkedTextNeverPrintsIt() {
        val check = WhatsAppRules.checkText("Meet me at the canal")
        assertFalse(check.toString().contains("canal"))
    }
}
