package nl.digitalpals.link.gateway.pairing

import android.content.Context
import java.util.TimeZone
import nl.digitalpals.link.gateway.contract.Routes
import nl.digitalpals.link.gateway.contract.Signal
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Item 8: heat, power loss and drain from the Pixel's battery readings, offline. Each warning goes up
 * only when sustained, comes down again on its own, and a missing reading neither raises nor clears
 * one. Nothing here changes a charging setting: the watch only reads.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PowerWatchTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var zone: TimeZone
    private fun s(id: Int, vararg args: Any) = context.getString(id, *args)
    private fun board(facts: Facts) = Dashboard(facts, context.resources, "nl.digitalpals.link.gateway")

    @Before fun clock() { zone = Fixtures.clock() }
    @After fun restore() = TimeZone.setDefault(zone)

    private var now = 1_000_000L
    private val watch = BatteryWatch { now }
    private fun on(percent: Int = 80, deciC: Int = 310, status: ChargeStatus = ChargeStatus.charging) =
        BatteryReading(plugged = true, status = status, percent = percent, deciC = deciC)
    private fun off(percent: Int = 80, deciC: Int = 310) =
        BatteryReading(plugged = false, status = ChargeStatus.discharging, percent = percent, deciC = deciC)
    private fun at(millis: Long, reading: BatteryReading?, paired: Boolean = true): PowerWatch {
        now += millis
        return watch.update(reading, paired)
    }

    @Test fun overheatingWarnsOnlyWhenSustainedAndClearsOnceCool() {
        assertEquals(emptySet<PowerAlert>(), at(0, on(deciC = 455)).alerts)
        // Hot for under 5 minutes, dipping to 44 °C on the way: not yet.
        assertEquals(emptySet<PowerAlert>(), at(2 * 60_000, on(deciC = 440)).alerts)
        assertEquals(emptySet<PowerAlert>(), at(2 * 60_000, on(deciC = 460)).alerts)
        assertEquals(setOf(PowerAlert.hot), at(60_000, on(deciC = 450)).alerts)
        // 43 °C is still too warm to clear; below 42 °C clears.
        assertEquals(setOf(PowerAlert.hot), at(60_000, on(deciC = 430)).alerts)
        assertEquals(emptySet<PowerAlert>(), at(60_000, on(deciC = 415)).alerts)
        // Cooling below 42 °C starts the 5 minutes again.
        at(0, on(deciC = 455))
        assertEquals(emptySet<PowerAlert>(), at(60_000, on(deciC = 410)).alerts)
        assertEquals(emptySet<PowerAlert>(), at(10 * 60_000, on(deciC = 455)).alerts)
        assertEquals(setOf(PowerAlert.hot), at(BatteryWatch.HOT_MILLIS, on(deciC = 455)).alerts)
        // Heat counts on battery and without a pairing too.
        val unpaired = BatteryWatch { now }
        unpaired.update(off(deciC = 470), paired = false)
        now += BatteryWatch.HOT_MILLIS
        assertEquals(setOf(PowerAlert.hot), unpaired.update(off(deciC = 470), paired = false).alerts)
    }

    @Test fun unpluggingWarnsAfterAMinuteWhilePairedAndClearsOnPower() {
        assertEquals(emptySet<PowerAlert>(), at(0, on()).alerts)
        // Reseating the cable doesn't count.
        assertEquals(emptySet<PowerAlert>(), at(10_000, off()).alerts)
        assertEquals(emptySet<PowerAlert>(), at(30_000, on()).alerts)
        assertEquals(emptySet<PowerAlert>(), at(10_000, off()).alerts)
        assertEquals(emptySet<PowerAlert>(), at(59_000, off()).alerts)
        assertEquals(setOf(PowerAlert.unplugged), at(1_000, off(percent = 79)).alerts)
        assertEquals(PowerAlert.unplugged, watch.now.alert)
        // Plugged in again: cleared at once.
        assertEquals(emptySet<PowerAlert>(), at(5_000, on(percent = 79)).alerts)
        // Not paired: a Pixel on battery is nobody's gateway. The pairing ending clears it too.
        assertEquals(emptySet<PowerAlert>(), at(5 * 60_000, off(), paired = false).alerts)
        at(0, off())
        assertEquals(setOf(PowerAlert.unplugged), at(2 * 60_000, off()).alerts)
        assertEquals(emptySet<PowerAlert>(), at(1_000, off(), paired = false).alerts)
        assertEquals(emptySet<PowerAlert>(), at(1_000, null, paired = false).alerts)
    }

    @Test fun drainOnPowerWarnsAndRecovers() {
        // Charging normally, then losing charge on a weak charger: 5 points below the stretch's peak.
        at(0, on(percent = 90))
        assertEquals(emptySet<PowerAlert>(), at(60_000, on(percent = 88)).alerts)
        assertEquals(emptySet<PowerAlert>(), at(60_000, on(percent = 86)).alerts)
        assertEquals(setOf(PowerAlert.draining), at(60_000, on(percent = 85)).alerts)
        // Still going down, then one point up: not yet. Two above the lowest: recovered.
        assertEquals(setOf(PowerAlert.draining), at(60_000, on(percent = 83)).alerts)
        assertEquals(setOf(PowerAlert.draining), at(60_000, on(percent = 84)).alerts)
        assertEquals(emptySet<PowerAlert>(), at(60_000, on(percent = 85)).alerts)
        // A new stretch from there: Android saying discharging on power needs only 2 points.
        assertEquals(emptySet<PowerAlert>(), at(60_000, on(percent = 84, status = ChargeStatus.discharging)).alerts)
        assertEquals(setOf(PowerAlert.draining), at(60_000, on(percent = 83, status = ChargeStatus.discharging)).alerts)
        // Android holding the charge on purpose (a limit, or full) clears it and starts again.
        assertEquals(emptySet<PowerAlert>(), at(60_000, on(percent = 83, status = ChargeStatus.paused)).alerts)
        assertEquals(emptySet<PowerAlert>(), at(60_000, on(percent = 80, status = ChargeStatus.paused)).alerts)
        assertEquals(emptySet<PowerAlert>(), at(60_000, on(percent = 79)).alerts)
        assertEquals(emptySet<PowerAlert>(), at(60_000, on(percent = 100, status = ChargeStatus.full)).alerts)
        assertEquals(emptySet<PowerAlert>(), at(60_000, on(percent = 97)).alerts)
        // Unplugged: draining goes, and after a minute on battery that warning takes over.
        at(60_000, on(percent = 92))
        assertEquals(setOf(PowerAlert.draining), watch.now.alerts)
        assertEquals(emptySet<PowerAlert>(), at(1_000, off(percent = 92)).alerts)
        assertEquals(setOf(PowerAlert.unplugged), at(BatteryWatch.UNPLUGGED_MILLIS, off(percent = 91)).alerts)
        // On battery, the level going down is expected: no drain warning.
        assertEquals(setOf(PowerAlert.unplugged), at(60_000, off(percent = 80)).alerts)
    }

    @Test fun aMissingReadingNeitherRaisesNorClearsAWarning() {
        // Never read: nothing known, nothing raised.
        assertEquals(PowerWatch(last = null, missing = true), at(0, null))
        // Hot, then the readings stop: the warning stays and says it's from before.
        at(0, on(deciC = 460))
        at(BatteryWatch.HOT_MILLIS, on(deciC = 460))
        val missing = at(10 * 60_000, null)
        assertEquals(setOf(PowerAlert.hot), missing.alerts)
        assertTrue(missing.missing)
        assertEquals(460, missing.last?.deciC)
        // Missing readings don't count as on battery or as cool.
        at(0, off(deciC = 460))
        assertEquals(setOf(PowerAlert.hot), at(30 * 60_000, null).alerts)
        // The next reading decides: cool clears heat, and the unplugged minute had already passed.
        val back = at(1_000, off(deciC = 300))
        assertFalse(back.missing)
        assertEquals(setOf(PowerAlert.unplugged), back.alerts)
        assertEquals(emptySet<PowerAlert>(), at(1_000, on(deciC = 300)).alerts)
    }

    // ---- What the owner sees --------------------------------------------------------------------

    private fun warned(vararg alerts: PowerAlert, missing: Boolean = false, last: BatteryReading? = on(percent = 64, deciC = 462)) =
        Fixtures.paired().copy(battery = PowerWatch(last, missing, alerts.toSet()))

    @Test fun statusShowsPowerOnlyWithAWarningOrWithoutAReading() {
        fun row(facts: Facts) = board(facts).pixelLines().singleOrNull { it.title == s(R.string.px_power) }
        assertNull(row(Fixtures.paired()))
        assertNull(row(warned()))
        row(warned(PowerAlert.hot, PowerAlert.draining))!!.let {
            assertEquals(s(R.string.px_power_hot, 46), it.detail)
            assertEquals(Tone.err, it.chip.tone)
            assertEquals(Focus.power, it.focus)
            assertNull(it.note)
        }
        row(warned(PowerAlert.unplugged, last = off(percent = 41))).let {
            assertEquals(s(R.string.px_power_unplugged, 41), it?.detail)
            assertEquals(Tone.warn, it?.chip?.tone)
        }
        assertEquals(s(R.string.px_power_draining, 64), row(warned(PowerAlert.draining))?.detail)
        // Missing readings are said, never shown as fine: with a warning from before, and on their own.
        assertEquals(s(R.string.px_power_missing), row(warned(PowerAlert.draining, missing = true))?.note)
        row(warned(missing = true))!!.let {
            assertEquals(s(R.string.px_power_none), it.detail)
            assertEquals(Tone.neutral, it.chip.tone)
            assertEquals(s(R.string.px_power_last, s(R.string.rv_power_plugged, s(R.string.rv_charge_charging), 64, 46)), it.note)
        }
        assertEquals(s(R.string.px_power_none), row(warned(missing = true, last = null))?.detail)
    }

    @Test fun recoveryListsEachWarningWithoutChangingCharging() {
        val items = board(warned(PowerAlert.draining, PowerAlert.hot)).needs
        assertEquals(listOf(s(R.string.rec_hot_title), s(R.string.rec_draining_title)), items.map { it.title })
        assertTrue(items.all { it.focus == Focus.power && it.actions.isEmpty() && it.code == null })
        assertEquals(Tone.err, items[0].tone)
        assertEquals(s(R.string.rec_unplugged_text), board(warned(PowerAlert.unplugged)).needs.single().text)
        assertEquals(s(R.string.rec_draining_text) + " " + s(R.string.rec_power_missing),
            board(warned(PowerAlert.draining, missing = true)).needs.single().text)
        assertEquals(1, board(warned(PowerAlert.hot)).badge)
        // Gone again once the watch clears it, and nothing before pairing.
        assertTrue(board(warned()).needs.isEmpty())
        assertTrue(board(Fixtures.setup().copy(battery = PowerWatch(on(), alerts = setOf(PowerAlert.hot)))).needs.isEmpty())
    }

    @Test fun theReportGivesTheReadingAndItsWarnings() {
        fun line(facts: Facts) = board(facts).report().lines().single { it.startsWith("Power:") }
        assertEquals("Power: not checked", line(Fixtures.paired()))
        assertEquals("Power: no reading", line(warned(missing = true, last = null)))
        assertEquals("Power: plugged in, charging, 64%, 46 °C", line(warned()))
        assertEquals("Power: plugged in, holding its charge, 80%, 31 °C",
            line(warned(last = on(status = ChargeStatus.paused))))
        assertEquals("Power: on battery, 41%, 31 °C; warnings: on battery", line(warned(PowerAlert.unplugged, last = off(percent = 41))))
        assertEquals("Power: plugged in, charging, 64%, 46 °C (no reading at the last check); warnings: too hot, losing charge while plugged in",
            line(warned(PowerAlert.draining, PowerAlert.hot, missing = true)))
    }

    @Test fun theOngoingNoticeWarnsOnceTheRoutesNeedNothingElse() {
        fun notice(facts: Facts) = RecoveryService.running(facts)
        assertEquals(Running.working, notice(warned()))
        assertEquals(Running.powerHot, notice(warned(PowerAlert.hot, PowerAlert.unplugged)))
        assertEquals(Running.powerUnplugged, notice(warned(PowerAlert.unplugged, PowerAlert.draining)))
        assertEquals(Running.powerDraining, notice(warned(PowerAlert.draining)))
        for (kind in listOf(Running.powerHot, Running.powerUnplugged, Running.powerDraining)) {
            assertEquals(R.string.nt_needs_you, kind.title)
            assertFalse(kind.quiet)
        }
        // A route problem says more; Recovery lists both.
        val paused = warned(PowerAlert.hot).copy(eligible = Routes(calls = true, sms = false))
        assertEquals(Running.needsYou, notice(paused))
        assertEquals(listOf(Focus.texts, Focus.power).sorted(), board(paused.copy(permissions = Fixtures.all.copy(texts = false)))
            .needs.map { it.focus }.sorted())
        assertEquals(Running.waiting, notice(Fixtures.offline().copy(battery = PowerWatch(on(), alerts = setOf(PowerAlert.hot)))))
        // Before the first unlock: calls work, and the Pixel is unplugged.
        val locked = warned(PowerAlert.unplugged).copy(unlocked = false, eligible = Routes(calls = true, sms = false),
            evidence = Fixtures.ready.copy(sms = Signal.needs_unlock))
        assertEquals(Running.powerUnplugged, notice(locked))
        assertEquals(Running.beforeUnlock, notice(locked.copy(battery = PowerWatch(on()))))
        // Once recovered, the notice is quiet again.
        assertEquals(Running.working, notice(warned(last = on(deciC = 300))))
    }
}
