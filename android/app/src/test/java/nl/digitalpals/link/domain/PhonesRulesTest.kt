package nl.digitalpals.link.domain

import java.time.Instant
import java.time.ZoneId
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.DevicesResponse
import nl.digitalpals.link.api.EnrollmentCodeResponse
import nl.digitalpals.link.api.LinkJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Settings › Phones: the words, the name rule and what each refusal says. */
class PhonesRulesTest {
    private val zone = ZoneId.of("Europe/Amsterdam")
    private val phones = LinkJson.decodeFromString(DevicesResponse.serializer(), RepoFiles.fixture("devices_response.json")).devices
    private val now = Instant.parse("2033-05-18T03:40:00Z")

    @Test
    fun rowsSayWhatEachPhoneIs() {
        val (iphone, me, old) = phones
        assertEquals("iPhone Duo", PhonesRules.title(iphone))
        assertEquals("Galaxy Z Fold8 (this phone)", PhonesRules.title(me))
        assertEquals("iPhone · 0.1.0 (1) · Seen 04:58", PhonesRules.subtitle(iphone, now, zone))
        assertEquals("Android · 0.13.0 (13) · Seen 05:33", PhonesRules.subtitle(me, now, zone))
        assertEquals("Disabled · Android · 0.9.0 (9) · Not seen yet", PhonesRules.subtitle(old, now, zone))
        assertEquals("Enable Old Pixel", PhonesRules.switchLabel(old))
        assertEquals("Disable iPhone Duo", PhonesRules.switchLabel(iphone))
    }

    /** contract.validText: 1 to 64 characters, no control characters; the app trims first. */
    @Test
    fun namesFollowTheContract() {
        assertEquals("Work phone", PhonesRules.cleanName("  Work phone "))
        assertNull(PhonesRules.cleanName("   "))
        assertNull(PhonesRules.cleanName(""))
        assertNull(PhonesRules.cleanName("Work\nphone"))
        assertNull(PhonesRules.cleanName("Bad\u0007"))
        assertEquals("x".repeat(64), PhonesRules.cleanName("x".repeat(64)))
        assertNull(PhonesRules.cleanName("x".repeat(65)))
        // Characters, not UTF-16 units: 64 emoji fit.
        val emoji = "📱".repeat(64)
        assertEquals(emoji, PhonesRules.cleanName(emoji))
    }

    @Test
    fun refusalsSayWhatToDo() {
        val self = PhonesRules.problem(PhonesRules.Act.DISABLE, ApiException(409, "device_self"))
        assertEquals("That's this phone", self.title)
        val home = PhonesRules.problem(PhonesRules.Act.ADD, ApiException(403, "home_lan_only"))
        assertEquals("Only on home Wi-Fi", home.title)
        assertEquals("Too many phones", PhonesRules.problem(PhonesRules.Act.ENABLE, ApiException(409, "device_limit_reached")).title)
        assertEquals("That phone is gone", PhonesRules.problem(PhonesRules.Act.REMOVE, ApiException(404, "not_found")).title)
        assertEquals("That name can't be used", PhonesRules.problem(PhonesRules.Act.RENAME, ApiException(422, "invalid_field", field = "name")).title)
        assertEquals("Link didn't make a code", PhonesRules.problem(PhonesRules.Act.ADD, ApiException(500, "internal")).title)
        assertEquals("Can't reach Link", PhonesRules.problem(PhonesRules.Act.LOAD, null).title)
        assertEquals("Set a screen lock to manage phones", PhonesRules.NO_SCREEN_LOCK)
    }

    /** Past 5 codes an hour Link asks for a wait of up to an hour (`retry_after_s` up to ~3600): said in minutes. */
    @Test
    fun aLongWaitForACodeIsSaidInMinutes() {
        val codes = PhonesRules.problem(PhonesRules.Act.ADD, ApiException(429, "rate_limited", retryAfterS = 3300))
        assertEquals(PhonesRules.Problem("Too many codes", "You've made 5 codes this hour. Try again in 55 minutes."), codes)
        assertEquals(
            "You've made 5 codes this hour. Try again in 56 minutes.",
            PhonesRules.problem(PhonesRules.Act.ADD, ApiException(429, "rate_limited", retryAfterS = 3301)).body,
        )
        assertEquals(
            "You've made 5 codes this hour. Try again in 1 minute.",
            PhonesRules.problem(PhonesRules.Act.ADD, ApiException(429, "rate_limited", retryAfterS = 60)).body,
        )
        // A short wait stays as it was.
        assertEquals(
            PhonesRules.Problem("Too many tries", "Wait a moment, then try again."),
            PhonesRules.problem(PhonesRules.Act.ADD, ApiException(429, "rate_limited", retryAfterS = 9)),
        )
        assertEquals(
            PhonesRules.Problem("Too many tries", "Try again in 55 minutes."),
            PhonesRules.problem(PhonesRules.Act.RENAME, ApiException(429, "rate_limited", retryAfterS = 3300)),
        )
    }

    @Test
    fun theCodesExpiryAndAddress() {
        val code = LinkJson.decodeFromString(EnrollmentCodeResponse.serializer(), RepoFiles.fixture("enrollment_code_response.json"))
        val expires = Instant.parse(code.expiresAt)
        assertEquals("Works until 05:43 · 10 min left", PhonesRules.codeExpiry(expires, expires.minusSeconds(600), zone))
        assertEquals("Works until 05:43 · 1 min left", PhonesRules.codeExpiry(expires, expires.minusSeconds(60), zone))
        assertEquals("Works until 05:43 · less than a minute left", PhonesRules.codeExpiry(expires, expires.minusSeconds(59), zone))
        // Live until the last moment: the page shows the code until now >= expiresAt.
        assertEquals("Works until 05:43 · less than a minute left", PhonesRules.codeExpiry(expires, expires.minusMillis(400), zone))
        assertEquals(PhonesRules.CODE_RAN_OUT, PhonesRules.codeExpiry(expires, expires, zone))
        assertEquals(PhonesRules.CODE_RAN_OUT, PhonesRules.codeExpiry(expires, expires.plusMillis(1), zone))
        assertEquals("10.42.0.66", PhonesRules.serverHost(code.enrollUri))
        assertNull(PhonesRules.serverHost("not a link"))
        // A code tried away from home, or with Tailscale on, is used up: the page says so first.
        assertTrue(PhonesRules.CODE_HOW.endsWith("The new phone must be on the home Wi-Fi (without Tailscale)."))
    }
}
