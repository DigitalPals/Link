package nl.digitalpals.link.domain

import java.io.IOException
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.GatewayManagement
import nl.digitalpals.link.api.GatewayManagementReport
import nl.digitalpals.link.api.GatewayStatus
import nl.digitalpals.link.api.LinkJson
import nl.digitalpals.link.domain.GatewayRules.Act
import nl.digitalpals.link.domain.GatewayRules.Failure
import nl.digitalpals.link.domain.GatewayRules.Mark
import nl.digitalpals.link.domain.PixelManagementRules.Effect
import nl.digitalpals.link.domain.PixelManagementRules.HealthKind
import nl.digitalpals.link.domain.PixelManagementRules.Setting
import nl.digitalpals.link.domain.PixelManagementRules.StateLine
import nl.digitalpals.link.domain.PixelManagementRules.Tone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** This Pixel's words: saved against applied, Apply again and Restore, and the Pixel's health. */
class PixelManagementRulesTest {
    private val report = GatewayManagementReport(
        revision = "0123456789abcdef",
        silent = GatewayManagementReport.APPLIED,
        screen = GatewayManagementReport.CHANGED,
        media = GatewayManagementReport.OFF,
        consent = true,
        root = true,
        unlocked = true,
        spam = false,
        standby = false,
        display = GatewayManagementReport.DISPLAY_OFF,
        screenOnS = 90,
        wakes = 3,
        power = GatewayManagementReport.POWER_OK,
        tempDeciC = 264,
    )
    private val managed = GatewayManagement("0123456789abcdef", silent = true, screen = true, media = false, report = report)

    private fun all(m: GatewayManagement, fresh: Boolean = true) = Setting.entries.map { PixelManagementRules.effect(m, it, fresh) }

    @Test
    fun theSavedChoiceAgainstWhatThePixelSaid() {
        assertEquals(listOf(Effect.APPLIED, Effect.CHANGED, Effect.OFF), all(managed))
        // A report for an older revision: the Pixel hasn't seen the newest choice, whatever it says.
        assertEquals(List(3) { Effect.PENDING }, all(managed.copy(revision = "fedcba9876543210")))
        // Every state, and one this app doesn't know.
        assertEquals(Effect.PENDING, PixelManagementRules.effect(managed.copy(report = report.copy(silent = "pending")), Setting.SILENT, true))
        assertEquals(Effect.UNAVAILABLE, PixelManagementRules.effect(managed.copy(report = report.copy(media = "unavailable")), Setting.MEDIA, true))
        assertEquals(Effect.UNKNOWN, PixelManagementRules.effect(managed.copy(report = report.copy(silent = "sleepy")), Setting.SILENT, true))
        // No report: unknown while the Pixel reports (an older Link Gateway), stale when it doesn't.
        assertEquals(List(3) { Effect.UNKNOWN }, all(managed.copy(report = null), fresh = true))
        assertEquals(List(3) { Effect.STALE }, all(managed.copy(report = null), fresh = false))
        assertEquals(List(3) { Effect.STALE }, all(managed, fresh = false))
    }

    @Test
    fun theLineUnderEachSwitch() {
        fun line(on: Boolean, e: Effect, r: GatewayManagementReport? = report) = PixelManagementRules.stateLine(on, e, r)
        assertEquals(StateLine("On the Pixel now", Tone.GOOD), line(true, Effect.APPLIED))
        assertEquals(StateLine("Waiting for the Pixel…", Tone.QUIET), line(true, Effect.PENDING))
        assertEquals(StateLine("Changed on the Pixel by hand", Tone.WARN), line(true, Effect.CHANGED))
        assertEquals(StateLine("Still off on the Pixel", Tone.WARN), line(true, Effect.OFF))
        assertEquals(StateLine("The Pixel hasn't reported it yet", Tone.QUIET), line(true, Effect.UNKNOWN))
        assertEquals(StateLine("No recent report", Tone.QUIET), line(true, Effect.STALE, null))
        // Why the Pixel can't: the owner's OK on the Pixel first, then root, else not supported.
        assertEquals(StateLine("On the Pixel, open Link Gateway › Recovery › Allow Pixel controls", Tone.WARN), line(true, Effect.UNAVAILABLE, report.copy(consent = false, root = false)))
        assertEquals(StateLine("Needs the Pixel's root helper", Tone.WARN), line(true, Effect.UNAVAILABLE, report.copy(root = false)))
        assertEquals(StateLine("Gateway couldn’t verify the change", Tone.WARN), line(true, Effect.UNAVAILABLE))
        // Off: nothing when the Pixel agrees or doesn't know; else where it is.
        assertNull(line(false, Effect.OFF))
        assertNull(line(false, Effect.UNKNOWN))
        assertNull(line(false, Effect.STALE, null))
        assertEquals(StateLine("Restoring on the Pixel…", Tone.QUIET), line(false, Effect.PENDING))
        assertEquals(StateLine("Still active on the Pixel", Tone.WARN), line(false, Effect.APPLIED))
        assertEquals(StateLine("Left as someone set it on the Pixel", Tone.QUIET), line(false, Effect.CHANGED))
        assertEquals(StateLine("Gateway couldn’t verify the change", Tone.WARN), line(false, Effect.UNAVAILABLE))
        assertEquals(
            StateLine("On the Pixel, open Link Gateway › Recovery › Retry restore", Tone.WARN),
            line(false, Effect.UNAVAILABLE, report.copy(consent = false)),
        )
    }

    @Test
    fun applyAgainAndRestoreShowOnlyWhenTheyDoSomething() {
        // Screen wakes were changed by hand: Apply again puts it back.
        assertTrue(PixelManagementRules.offerReapply(managed, fresh = true))
        assertEquals("Puts back what was changed on the Pixel by hand", PixelManagementRules.reapplyLine(managed, fresh = true))
        assertTrue(PixelManagementRules.offerRestore(managed, fresh = true))
        // Everything as saved: nothing to apply again.
        val held = managed.copy(report = report.copy(screen = GatewayManagementReport.APPLIED))
        assertFalse(PixelManagementRules.offerReapply(held, fresh = true))
        // Refused or still off: ask once more (after the owner allowed it on the Pixel, say).
        val refused = managed.copy(report = report.copy(consent = false, silent = "unavailable", screen = "unavailable"))
        assertTrue(PixelManagementRules.offerReapply(refused, fresh = true))
        assertEquals("Asks the Pixel to apply these settings once more", PixelManagementRules.reapplyLine(refused, fresh = true))
        // Still waiting, or no fresh report: a second ask wouldn't help.
        assertFalse(PixelManagementRules.offerReapply(managed.copy(revision = "fedcba9876543210"), fresh = true))
        assertFalse(PixelManagementRules.offerReapply(managed.copy(report = null), fresh = false))
        // Off but still applied on the Pixel: both.
        val stuck = GatewayManagement("0123456789abcdef", silent = false, screen = false, media = false, report = report.copy(screen = "off"))
        assertTrue(PixelManagementRules.offerReapply(stuck, fresh = true))
        assertTrue(PixelManagementRules.offerRestore(stuck, fresh = true))
        // All off and restored: neither. A setting left as changed by hand while off is respected.
        val restored = stuck.copy(report = report.copy(silent = "off", screen = "changed", media = "off"))
        assertFalse(PixelManagementRules.offerReapply(restored, fresh = true))
        assertFalse(PixelManagementRules.offerRestore(restored, fresh = true))
        val failed = report.copy(silent = "unavailable", screen = "off", media = "off")
        assertTrue(PixelManagementRules.offerReapply(stuck.copy(report = failed), fresh = true))
        assertFalse(PixelManagementRules.offerReapply(stuck.copy(report = failed.copy(consent = false)), fresh = true))
    }

    @Test
    fun thePixelsHealth() {
        assertEquals(
            listOf(
                PixelManagementRules.HealthLine(HealthKind.CONSENT, "Settings control", "Allowed on the Pixel", Mark.TICK),
                PixelManagementRules.HealthLine(HealthKind.ROOT, "Root access", "Available", Mark.TICK),
                PixelManagementRules.HealthLine(HealthKind.UNLOCKED, "Unlocked since it started", "Yes", Mark.TICK),
                PixelManagementRules.HealthLine(HealthKind.SPAM, "Spam labels", "To enable, open Link Gateway › Recovery › Allow spam labels", Mark.QUESTION),
                PixelManagementRules.HealthLine(HealthKind.STANDBY, "Standby", "Off", Mark.NONE),
                PixelManagementRules.HealthLine(HealthKind.SCREEN, "Screen", "Off · on for 1 min 30 s, 3 wakes since Link Gateway started", Mark.NONE),
                PixelManagementRules.HealthLine(HealthKind.POWER, "Power", "No warnings · 26.4 °C", Mark.TICK),
            ),
            PixelManagementRules.health(report),
        )
        val worse = report.copy(consent = false, root = false, unlocked = false, spam = true, standby = true, display = "doze", screenOnS = 7_500, wakes = 1, power = "hot", tempDeciC = 461)
        val lines = PixelManagementRules.health(worse).associate { it.kind to (it.value to it.mark) }
        assertEquals("On the Pixel, open Link Gateway › Recovery › Allow Pixel controls" to Mark.WARN, lines[HealthKind.CONSENT])
        assertEquals("Unavailable for device settings" to Mark.WARN, lines[HealthKind.ROOT])
        assertEquals("Unlock the Pixel once to resume texts" to Mark.WARN, lines[HealthKind.UNLOCKED])
        assertEquals("Available" to Mark.TICK, lines[HealthKind.SPAM])
        assertEquals("On · Gateway stays awake with the screen off" to Mark.NONE, lines[HealthKind.STANDBY])
        assertEquals("Dimmed (ambient display) · on for 2 h 5 min, 1 wake since Link Gateway started" to Mark.NONE, lines[HealthKind.SCREEN])
        assertEquals("Too hot · 46.1 °C" to Mark.WARN, lines[HealthKind.POWER])
        // Every power and display word, and no temperature without one.
        assertEquals("Not plugged in", PixelManagementRules.power(report.copy(power = "unplugged", tempDeciC = null)).value)
        assertEquals("Plugged in, but the battery is draining · 26.4 °C", PixelManagementRules.power(report.copy(power = "draining")).value)
        assertEquals("Not known" to Mark.QUESTION, PixelManagementRules.power(report.copy(power = "unknown", tempDeciC = null)).let { it.value to it.mark })
        assertEquals("Not known" to Mark.QUESTION, PixelManagementRules.power(report.copy(power = "brownout", tempDeciC = null)).let { it.value to it.mark })
        assertTrue(PixelManagementRules.screen(report.copy(display = "on")).startsWith("On · "))
        assertTrue(PixelManagementRules.screen(report.copy(display = "unknown")).startsWith("Not known · "))
        assertEquals("-0.5 °C", PixelManagementRules.temperature(-5))
        assertEquals(listOf("0 s", "45 s", "1 min", "1 min 30 s", "1 h", "2 h 5 min"), listOf<Long>(-3, 45, 60, 90, 3600, 7_500).map(PixelManagementRules::duration))
        assertEquals("Reported 8 s ago", PixelManagementRules.reported(8))

        val paired = LinkJson.decodeFromString(GatewayStatus.serializer(), RepoFiles.fixture("gateway_status_paired.json"))
        assertEquals("Waiting for a device report. Check that Link Gateway is up to date.", PixelManagementRules.noReport(paired))
        assertEquals("Not known while the Pixel isn't reporting. It shows again with its next report.", PixelManagementRules.noReport(paired.copy(pixel = null)))
    }

    @Test
    fun aChangeThatFails() {
        fun api(status: Int, code: String) = ApiException(status, code)
        val acts = Act.entries.filter { it.management }
        assertEquals(listOf(Act.SILENT_ON, Act.SILENT_OFF, Act.SCREEN_ON, Act.SCREEN_OFF, Act.MEDIA_ON, Act.MEDIA_OFF, Act.REAPPLY, Act.RESTORE), acts)
        for (act in acts) {
            // Another phone changed them first: read Link again, and never send it again by itself.
            assertEquals(Failure.Notice(PixelManagementRules.CHANGED_ELSEWHERE, retry = false, reread = true), GatewayRules.failure(act, api(409, "settings_changed")))
            assertEquals(Failure.Notice("The Gateway was removed on another phone.", retry = false, reread = true), GatewayRules.failure(act, api(409, "gateway_not_paired")))
            assertEquals(Failure.Notice(PixelManagementRules.NOT_HERE, retry = false, reread = true), GatewayRules.failure(act, api(404, "not_found")))
            assertEquals(Failure.Notice(PixelManagementRules.REFUSED, retry = false, reread = true), GatewayRules.failure(act, api(422, "invalid_field")))
            assertEquals(Failure.Notice(PixelManagementRules.CANT_SAVE, retry = true, reread = true), GatewayRules.failure(act, api(500, "internal")))
            assertEquals(Failure.Notice(GatewayRules.CANT_REACH, retry = true), GatewayRules.failure(act, IOException("no route")))
        }
        for (s in Setting.entries) {
            assertTrue(PixelManagementRules.act(s, true).management)
            assertTrue(PixelManagementRules.act(s, false).management)
        }
        assertFalse(Act.CALLS_ON.management)
    }
}
