package nl.digitalpals.link.gateway.pairing

import android.app.KeyguardManager
import android.content.Intent
import android.os.BatteryManager
import android.os.UserManager
import nl.digitalpals.link.gateway.contract.Battery
import nl.digitalpals.link.gateway.contract.BatteryHealth
import nl.digitalpals.link.gateway.contract.Care
import nl.digitalpals.link.gateway.contract.Charge
import nl.digitalpals.link.gateway.contract.DEFAULT_CHARGE_LIMIT
import nl.digitalpals.link.gateway.contract.NO_CHARGE_LIMIT
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Battery care against a fake charger: on at 80% by default, Link's limit kept and applied, the
 * charger's own levels saved first and put back when care is off, a check every minute that
 * writes the levels again when something else changed them, and nothing changed without root.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BatteryCareTest {
    /** The charger through the root helper: null levels mean no root helper or no nodes. */
    private class FakeCharger(var levels: Levels? = Levels(100, 0)) : Charger {
        val writes = mutableListOf<Levels>()
        var takes = true
        override fun levels() = levels
        override fun set(levels: Levels): Boolean {
            check(this.levels != null)
            writes += levels
            if (takes) this.levels = levels
            return takes
        }
    }

    private class MemoryStore : CareStore {
        var kept: Int? = null
        var saved: Levels? = null
        var link: Int? = null
        var failing = false
        override fun limit() = kept ?: DEFAULT_CHARGE_LIMIT
        override fun setLimit(limit: Int) { check(!failing); kept = limit }
        override fun original() = saved
        override fun setOriginal(levels: Levels?) { check(!failing); saved = levels }
        override fun linkLimit() = link
        override fun setLinkLimit(limit: Int) { check(!failing); link = limit }
    }

    private var now = 1_000_000L
    private val charger = FakeCharger()
    private val store = MemoryStore()
    private val log = mutableListOf<String>()
    private val trace = mutableListOf<String>()
    private val care = BatteryCare(charger, store, Fixtures.reference, { now }, { log += it }) { trace += it }

    @Test fun aCandidateNeverEvenProbesChargeNodesOrKeepsRemoteLimits() {
        val nodes = object : Charger {
            override fun levels(): Levels = throw AssertionError("read")
            override fun set(levels: Levels): Boolean = throw AssertionError("wrote")
        }
        val other = BatteryCare(nodes, store, Fixtures.candidate, { now }, log = { fail(it) })
        assertFalse(other.supported)
        for (state in listOf(other.check(force = true), other.instruct(70), other.choose(75), other.instruct(NO_CHARGE_LIMIT))) {
            assertEquals(Care.unavailable, state.care)
        }
        assertNull(store.kept)
        assertNull(store.link)
        assertNull(store.saved)
    }

    @Test fun android18KeepsBothLimitsAndOriginalLevelsWithoutTouchingTheCharger() {
        val app = RuntimeEnvironment.getApplication()
        val supported = BatteryCare(charger, AndroidCareStore(app), Fixtures.reference)
        supported.instruct(85)
        supported.choose(70)
        val nodes = object : Charger {
            override fun levels(): Levels = throw AssertionError("read after upgrade")
            override fun set(levels: Levels): Boolean = throw AssertionError("write after upgrade")
        }
        repeat(2) {
            val upgraded = BatteryCare(nodes, AndroidCareStore(app), Fixtures.upgradedPixel)
            assertFalse(upgraded.supported)
            for (state in listOf(upgraded.check(), upgraded.check(force = true), upgraded.instruct(65),
                upgraded.choose(90), upgraded.instruct(NO_CHARGE_LIMIT), upgraded.choose(NO_CHARGE_LIMIT))) {
                assertEquals(CareState(Care.unavailable), state)
            }
            val kept = AndroidCareStore(app)
            assertEquals(70, kept.limit())
            assertEquals(85, kept.linkLimit())
            assertEquals(Levels(100, 0), kept.original())
        }
    }

    @Test fun onAt80ByDefaultSavingTheChargersOwnLevelsFirst() {
        assertEquals(CareState(Care.unavailable), care.state)
        assertEquals(CareState(Care.on, 80), care.check())
        assertEquals(Levels(100, 0), store.saved)
        assertEquals(listOf(Levels(80, 75)), charger.writes)
        assertEquals(listOf("battery care: saved the charger's own levels, stop 100%, start 0%",
            "battery care: on, charging stops at 80% and starts at 75%"), log)
        // Nothing to do on the next checks within a minute.
        assertEquals(CareState(Care.on, 80), care.check())
        assertEquals(1, charger.writes.size)
        // A forced check finds the levels in place and writes nothing.
        care.check(force = true)
        assertEquals(1, charger.writes.size)
        assertEquals(2, log.size)
    }

    @Test fun linksLimitIsKeptAndAppliedAtOnceAndOffPutsTheOwnLevelsBack() {
        care.check()
        assertEquals(CareState(Care.on, 65), care.instruct(65))
        assertEquals(65, store.kept)
        assertEquals(Levels(65, 60), charger.levels)
        // The original stays the charger's own, not care's earlier limit.
        assertEquals(Levels(100, 0), store.saved)
        // The same limit again changes nothing.
        val writes = charger.writes.size
        care.instruct(65)
        assertEquals(writes, charger.writes.size)
        // Off: the charger's own levels come back, and the saved copy goes.
        assertEquals(CareState(Care.off), care.instruct(NO_CHARGE_LIMIT))
        assertEquals(Levels(100, 0), charger.levels)
        assertNull(store.saved)
        assertTrue(log.contains("battery care: the charger's own levels are back"))
        // On again saves the levels found then.
        charger.levels = Levels(100, 10)
        assertEquals(CareState(Care.on, 90), care.instruct(90))
        assertEquals(Levels(100, 10), store.saved)
        assertEquals(Levels(90, 85), charger.levels)
        for (bad in listOf(55, 82, 96, 0, 101, -80)) assertTrue(runCatching { care.instruct(bad) }.isFailure)
        // Log lines carry fixed words and the limit only.
        assertTrue(log.toString(), log.all { it.startsWith("battery care: ") })
    }

    @Test fun aRestartKeepsTheLimitAndTheSavedLevels() {
        care.instruct(70)
        val again = BatteryCare(charger, store, Fixtures.reference, { now }, log = { log += it })
        assertEquals(CareState(Care.on, 70), again.check())
        assertEquals(Levels(100, 0), store.saved)
        assertEquals(CareState(Care.off), again.instruct(NO_CHARGE_LIMIT))
        assertEquals(Levels(100, 0), charger.levels)
    }

    @Test fun everyMinuteItWritesTheLevelsAgainWhenSomethingElseChangedThem() {
        assertEquals(60_000L, BatteryCare.CHECK_MILLIS)
        care.check()
        // The Pixel's own charging code puts its defaults back when its charging policy changes.
        charger.levels = Levels(100, 0)
        now += BatteryCare.CHECK_MILLIS - 1
        care.check()
        assertEquals(Levels(100, 0), charger.levels)
        now += 1
        assertEquals(CareState(Care.on, 80), care.check())
        assertEquals(Levels(80, 75), charger.levels)
        assertTrue(log.contains("battery care: something else changed the charge levels to stop 100%, start 0%; set them again"))
        // Each minute is one read; levels in place write nothing and say so at debug level only.
        val writes = charger.writes.size
        val logged = log.size
        trace.clear()
        repeat(10) { now += BatteryCare.CHECK_MILLIS; care.check() }
        assertEquals(writes, charger.writes.size)
        assertEquals(logged, log.size)
        assertEquals(List(10) { "battery care: levels in place, stop 80%, start 75%" }, trace)
        // Adaptive charging's own levels (stop 80%, start 77%) are put back to care's too.
        charger.levels = Levels(80, 77)
        now += BatteryCare.CHECK_MILLIS
        care.check()
        assertEquals(Levels(80, 75), charger.levels)
        // Power connected forces a check at once.
        charger.levels = Levels(90, 85)
        care.check(force = true)
        assertEquals(Levels(80, 75), charger.levels)
    }

    @Test fun withoutRootOrNodesItChangesNothingAndSaysUnavailable() {
        charger.levels = null
        assertEquals(CareState(Care.unavailable), care.check())
        assertEquals(CareState(Care.unavailable), care.instruct(70))
        assertTrue(charger.writes.isEmpty())
        assertNull(store.saved)
        // The limit is still kept, and applies as soon as the root helper runs: unavailable is checked every time.
        charger.levels = Levels(100, 0)
        assertEquals(CareState(Care.on, 70), care.check())
        // A write that doesn't take: unavailable, and the next check tries again.
        charger.takes = false
        assertEquals(CareState(Care.unavailable), care.instruct(85))
        charger.takes = true
        assertEquals(CareState(Care.on, 85), care.check())
        // When the saved levels can't be kept, nothing is written.
        val fresh = FakeCharger()
        val broken = MemoryStore().apply { failing = true }
        assertEquals(CareState(Care.unavailable), BatteryCare(fresh, broken, Fixtures.reference, { now }, log = {}).check())
        assertTrue(fresh.writes.isEmpty())
        // Off without root: still unavailable, and the saved levels wait to be put back.
        charger.levels = null
        assertEquals(CareState(Care.unavailable), care.instruct(NO_CHARGE_LIMIT))
        assertEquals(Levels(100, 0), store.saved)
        charger.levels = Levels(85, 80)
        assertEquals(CareState(Care.off), care.check())
        assertEquals(Levels(100, 0), charger.levels)
    }

    @Test fun theNewestChangeWinsBetweenLinkAndTheWhombatBox() {
        assertEquals(CareState(Care.on, 80), care.instruct(80))
        // The box asks for 90%: in force at once.
        assertEquals(CareState(Care.on, 90), care.choose(90))
        assertEquals(Levels(90, 85), charger.levels)
        assertTrue(log.contains("battery care: Whombat asked for a limit of 90%"))
        // Link repeats its 80% in every challenge: not a change, the box's 90% stays.
        now += BatteryCare.CHECK_MILLIS
        assertEquals(CareState(Care.on, 90), care.instruct(80))
        assertEquals(Levels(90, 85), charger.levels)
        // Link changes its own limit: that is the newest change now.
        assertEquals(CareState(Care.on, 70), care.instruct(70))
        assertEquals(Levels(70, 65), charger.levels)
        // The box turns care off; Link's repeat keeps it off, and the charger's own levels are back.
        assertEquals(CareState(Care.off), care.choose(NO_CHARGE_LIMIT))
        assertEquals(Levels(100, 0), charger.levels)
        assertEquals(CareState(Care.off), care.instruct(70))
        assertEquals(70, store.link)
        assertEquals(NO_CHARGE_LIMIT, store.kept)
        for (bad in listOf(55, 82, 96, 0, 101)) assertTrue(runCatching { care.choose(bad) }.isFailure)
        assertTrue(log.toString(), log.all { it.startsWith("battery care: ") })
    }

    @Test fun aLimitKeptBeforeTheBoxCouldChangeItCountsAsLinks() {
        // Kept by an earlier version, which saved Link's limit only.
        store.kept = 70
        assertEquals(CareState(Care.on, 85), care.choose(85))
        assertEquals(70, store.link)
        // Link's next challenge repeats its 70%: the box's 85% stays.
        assertEquals(CareState(Care.on, 85), care.instruct(70))
        // A store that can't keep the box's limit throws, and the action ends failed.
        store.failing = true
        assertTrue(runCatching { care.choose(90) }.isFailure)
        store.failing = false
        assertEquals(85, store.kept)
    }

    @Test fun androidStoreDefaultsToOnAt80AndKeepsPlainNumbers() {
        val store = AndroidCareStore(RuntimeEnvironment.getApplication())
        assertEquals(DEFAULT_CHARGE_LIMIT, store.limit())
        assertNull(store.original())
        store.setLimit(NO_CHARGE_LIMIT)
        store.setOriginal(Levels(100, 0))
        val again = AndroidCareStore(RuntimeEnvironment.getApplication())
        assertEquals(NO_CHARGE_LIMIT, again.limit())
        assertEquals(Levels(100, 0), again.original())
        again.setOriginal(null)
        assertNull(again.original())
        assertTrue(runCatching { again.setLimit(82) }.isFailure)
        // Link's own last limit: none kept until Link or the box sets one.
        assertNull(again.linkLimit())
        again.setLinkLimit(75)
        assertEquals(75, AndroidCareStore(RuntimeEnvironment.getApplication()).linkLimit())
        assertTrue(runCatching { again.setLinkLimit(82) }.isFailure)
    }

    @Test fun theReportsBatteryComesFromAndroidsBroadcast() {
        fun intent(health: Int, cycles: Int? = null, present: Boolean = true) = Intent(Intent.ACTION_BATTERY_CHANGED).apply {
            putExtra(BatteryManager.EXTRA_PRESENT, present)
            putExtra(BatteryManager.EXTRA_HEALTH, health)
            if (cycles != null) putExtra(BatteryManager.EXTRA_CYCLE_COUNT, cycles)
        }
        val on = CareState(Care.on, 80)
        assertEquals("""{"health":"good","cycles":312,"care":"on","limit":80}""",
            Json.encodeToString(Battery.serializer(), BatteryReport.from(intent(BatteryManager.BATTERY_HEALTH_GOOD, 312), on)!!))
        val healths = mapOf(
            BatteryManager.BATTERY_HEALTH_GOOD to BatteryHealth.good,
            BatteryManager.BATTERY_HEALTH_OVERHEAT to BatteryHealth.overheat,
            BatteryManager.BATTERY_HEALTH_DEAD to BatteryHealth.dead,
            BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE to BatteryHealth.over_voltage,
            BatteryManager.BATTERY_HEALTH_COLD to BatteryHealth.cold,
            BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE to BatteryHealth.failure,
            BatteryManager.BATTERY_HEALTH_UNKNOWN to BatteryHealth.unknown,
            -1 to BatteryHealth.unknown,
            99 to BatteryHealth.unknown,
        )
        for ((value, word) in healths) assertEquals(word, BatteryReport.from(intent(value), on)?.health)
        // No cycle count, or one out of range: left out.
        for (cycles in listOf(null, -1, 100_001)) assertNull(BatteryReport.from(intent(2, cycles), on)?.cycles)
        assertEquals(0, BatteryReport.from(intent(2, 0), on)?.cycles)
        // Care off or unavailable: no limit.
        BatteryReport.from(intent(2), CareState(Care.off))!!.let { assertEquals(Care.off, it.care); assertNull(it.limit) }
        assertEquals(Care.unavailable, BatteryReport.from(intent(2), CareState(Care.unavailable))?.care)
        // No battery, or another broadcast: none.
        assertNull(BatteryReport.from(intent(2, present = false), on))
        assertNull(BatteryReport.from(Intent(Intent.ACTION_POWER_CONNECTED), on))
        assertNull(BatteryReport.from(null, on))
    }

    @Test fun aChargeHeldByBatteryCareIsNotDrain() {
        var at = 0L
        val watch = BatteryWatch { at }
        fun plugged(percent: Int, status: ChargeStatus) = BatteryReading(true, status, percent, 300)
        // Care brings a full battery down to its limit, on the charger: no warning.
        for (percent in 100 downTo 75) {
            at += 60_000
            assertNull("$percent", watch.update(plugged(percent, ChargeStatus.discharging), paired = true, careLimit = 80).alert)
        }
        // Below the start level it counts again.
        at += 60_000
        watch.update(plugged(74, ChargeStatus.discharging), paired = true, careLimit = 80)
        at += 60_000
        assertEquals(PowerAlert.draining, watch.update(plugged(72, ChargeStatus.discharging), paired = true, careLimit = 80).alert)
        // Without care the same fall from full warns.
        val plain = BatteryWatch { at }
        plain.update(plugged(100, ChargeStatus.charging), paired = true)
        assertEquals(PowerAlert.draining, plain.update(plugged(98, ChargeStatus.discharging), paired = true).alert)
    }

    /**
     * Plugged in and discharging while care holds the charge: the report still carries the
     * observation (as paused), so Link's status keeps the battery. Outside care it stays left out.
     */
    @Test fun aChargeHeldByBatteryCareIsReportedAsPaused() {
        fun plugged(percent: Int, status: ChargeStatus = ChargeStatus.discharging) = BatteryReading(true, status, percent, 300)
        for (percent in listOf(100, 80, 76, 75)) assertEquals("$percent", Charge.paused, reportedCharge(plugged(percent), 80))
        // Below the start level, without care, or care at another limit: a real fault, left out.
        assertNull(reportedCharge(plugged(74), 80))
        assertNull(reportedCharge(plugged(80), null))
        assertNull(reportedCharge(plugged(80, ChargeStatus.unknown), null))
        assertNull(reportedCharge(plugged(80), 90))
        // Everything else as before.
        assertEquals(Charge.charging, reportedCharge(plugged(70, ChargeStatus.charging), 80))
        assertEquals(Charge.full, reportedCharge(plugged(100, ChargeStatus.full), null))
        assertEquals(Charge.paused, reportedCharge(plugged(80, ChargeStatus.paused), null))
        assertEquals(Charge.unplugged, reportedCharge(BatteryReading(false, ChargeStatus.discharging, 80, 300), 80))

        // Through the Pixel's evidence: care on at 80%, the Pixel at 78% and discharging on its charger.
        val app = RuntimeEnvironment.getApplication()
        shadowOf(checkNotNull(app.getSystemService(UserManager::class.java))).setUserUnlocked(true)
        shadowOf(checkNotNull(app.getSystemService(KeyguardManager::class.java))).setIsDeviceLocked(false)
        val battery = Intent(Intent.ACTION_BATTERY_CHANGED)
            .putExtra(BatteryManager.EXTRA_PRESENT, true)
            .putExtra(BatteryManager.EXTRA_PLUGGED, BatteryManager.BATTERY_PLUGGED_USB)
            .putExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_DISCHARGING)
            .putExtra(BatteryManager.EXTRA_SCALE, 100)
            .putExtra(BatteryManager.EXTRA_LEVEL, 78)
            .putExtra(BatteryManager.EXTRA_TEMPERATURE, 300)
        assertNull(PixelEvidence(app).observation(true, battery))
        assertEquals(CareState(Care.on, 80), care.check())
        val observation = checkNotNull(PixelEvidence(app, care = care).observation(true, battery))
        assertEquals(Charge.paused, observation.charge)
        assertEquals(78, observation.percent)
        // Care off: the same reading is left out again.
        care.instruct(NO_CHARGE_LIMIT)
        assertNull(PixelEvidence(app, care = care).observation(true, battery))
    }
}
