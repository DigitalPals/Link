package nl.digitalpals.link.gateway.pairing

import android.Manifest
import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.os.BatteryManager
import nl.digitalpals.link.gateway.RecoveryOptions
import nl.digitalpals.link.gateway.RecoverySetting
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager

/** Stay awake while plugged in: off by default, and every way it starts and stops holding. Offline only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StandbyTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    /** Android's wake lock as Standby sees it: every hold and release, with a lease that lapses by itself. */
    private class FakeLock(var allowed: Boolean = true) : Standby.Lock {
        var until: Long? = null
        val holds = mutableListOf<Long>()
        var releases = 0
        var now = 0L
        override fun allowed() = allowed
        override val held get() = until?.let { now < it } == true
        override fun hold(millis: Long) {
            holds += millis
            until = now + millis
        }
        override fun release() {
            releases++
            until = null
        }
    }

    private fun reading(plugged: Boolean = true, deciC: Int = 310, percent: Int = 80,
        status: ChargeStatus = if (plugged) ChargeStatus.charging else ChargeStatus.discharging) =
        BatteryReading(plugged, status, percent, deciC)

    private fun battery(plugged: Int = BatteryManager.BATTERY_PLUGGED_USB, status: Int = BatteryManager.BATTERY_STATUS_CHARGING,
        level: Int = 160, scale: Int = 200, temperature: Int = 310, present: Boolean = true) =
        Intent(Intent.ACTION_BATTERY_CHANGED)
            .putExtra(BatteryManager.EXTRA_PRESENT, present)
            .putExtra(BatteryManager.EXTRA_PLUGGED, plugged)
            .putExtra(BatteryManager.EXTRA_STATUS, status)
            .putExtra(BatteryManager.EXTRA_LEVEL, level)
            .putExtra(BatteryManager.EXTRA_SCALE, scale)
            .putExtra(BatteryManager.EXTRA_TEMPERATURE, temperature)

    @After fun reset() = AndroidSettings(app).write(RecoveryOptions())

    @Test fun itIsOffByDefaultAndKeptAsThisPixelsOwnChoice() {
        assertFalse(RecoveryOptions().standby)
        assertFalse(AndroidSettings(app).read().standby)
        AndroidSettings(app).write(RecoveryOptions().with(RecoverySetting.standby, true))
        assertEquals(RecoveryOptions(standby = true), AndroidSettings(app).read())
        // A pairing kept from 0.9.x never carried it, and carrying its choices keeps this Pixel's.
        assertEquals(RecoveryOptions(automatic = true, rootAudio = true, standby = true),
            RecoveryOptions(standby = true).carry(RecoveryOptions(automatic = true, rootAudio = true)))
        // Without the switch nothing is ever held, whatever the battery says.
        val lock = FakeLock()
        val standby = Standby(lock) { lock.now }
        standby.open()
        assertEquals(StandbyState.off, standby.update(enabled = false, paired = true, reading = reading()))
        assertTrue(lock.holds.isEmpty())
    }

    @Test fun itHoldsOnlyWhilePairedSwitchedOnCoolAndPluggedInAndLetsGoOnEachChange() {
        val lock = FakeLock()
        val standby = Standby(lock) { lock.now }
        fun update(enabled: Boolean = true, paired: Boolean = true, reading: BatteryReading? = reading()) =
            standby.update(enabled, paired, reading)
        // Not running yet: nothing.
        assertEquals(StandbyState.off, update())
        assertFalse(lock.held)
        standby.open()
        assertEquals(StandbyState.awake, update())
        assertTrue(lock.held)
        assertEquals(listOf(Standby.LEASE_MILLIS), lock.holds)

        // Unplugged: let go at once; on power again: hold again.
        assertEquals(StandbyState.unplugged, update(reading = reading(plugged = false)))
        assertFalse(lock.held)
        assertEquals(StandbyState.awake, update())
        assertTrue(lock.held)

        // Heat: let go at 45 °C, and hold again only below 42 °C.
        assertEquals(StandbyState.hot, update(reading = reading(deciC = 450)))
        assertFalse(lock.held)
        assertEquals(StandbyState.hot, update(reading = reading(deciC = 440)))
        assertEquals(StandbyState.hot, update(reading = reading(deciC = 420)))
        assertFalse(lock.held)
        assertEquals(StandbyState.awake, update(reading = reading(deciC = 419)))
        assertTrue(lock.held)
        // 44.9 °C is warm, not hot.
        assertEquals(StandbyState.awake, update(reading = reading(deciC = 449)))

        // No battery reading: power and heat can't be checked, so let go.
        assertEquals(StandbyState.unknown, update(reading = null))
        assertFalse(lock.held)
        // Hot before a missing reading stays hot after it.
        update(reading = reading(deciC = 460))
        assertEquals(StandbyState.unknown, update(reading = null))
        assertEquals(StandbyState.hot, update(reading = reading(deciC = 430)))
        assertEquals(StandbyState.awake, update(reading = reading(deciC = 300)))

        // The pairing ended, or isn't confirmed yet.
        assertEquals(StandbyState.notPaired, update(paired = false))
        assertFalse(lock.held)
        assertEquals(StandbyState.awake, update())

        // Switched off.
        assertEquals(StandbyState.off, update(enabled = false))
        assertFalse(lock.held)
        assertEquals(StandbyState.awake, update())

        // Stopped (Start by itself off and the screen closed, a forget, a crash path): let go and stay so.
        standby.close()
        assertFalse(lock.held)
        assertEquals(StandbyState.off, standby.state)
        assertEquals(StandbyState.off, update())
        assertFalse(lock.held)
        standby.open()
        assertEquals(StandbyState.awake, update())
        assertTrue(lock.held)

        // Every hold is one bounded lease.
        assertTrue(lock.holds.all { it == Standby.LEASE_MILLIS })
        assertTrue(Standby.LEASE_MILLIS <= 10 * 60_000L)
    }

    @Test fun itRenewsItsLeaseAtMostEveryFiveMinutesAndALapsedLeaseEndsIt() {
        val lock = FakeLock()
        val standby = Standby(lock) { lock.now }
        standby.open()
        standby.update(true, true, reading())
        // A check every ten seconds doesn't take the lock again each time.
        repeat(29) {
            lock.now += 10_000
            standby.update(true, true, reading())
        }
        assertEquals(1, lock.holds.size)
        lock.now = Standby.RENEW_MILLIS
        standby.update(true, true, reading())
        assertEquals(2, lock.holds.size)
        assertTrue(lock.held)
        // No more checks (a stuck loop): Android ends the lock when its lease runs out.
        lock.now += Standby.LEASE_MILLIS
        assertFalse(lock.held)
        // The next check takes it again at once.
        standby.update(true, true, reading())
        assertEquals(3, lock.holds.size)
        assertTrue(lock.held)
    }

    @Test fun withoutAndroidsPermissionItNeverHolds() {
        val lock = FakeLock(allowed = false)
        val standby = Standby(lock) { lock.now }
        standby.open()
        assertEquals(StandbyState.unavailable, standby.update(true, true, reading()))
        assertTrue(lock.holds.isEmpty())
    }

    @Test fun androidsLockIsPartialNotCountedLeasedAndNeedsTheDeclaredPermission() {
        val info = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS)
        assertTrue(info.requestedPermissions.orEmpty().contains(Manifest.permission.WAKE_LOCK))
        shadowOf(app).denyPermissions(Manifest.permission.WAKE_LOCK)
        assertFalse(AndroidStandbyLock(app).allowed())
        shadowOf(app).grantPermissions(Manifest.permission.WAKE_LOCK)
        val lock = AndroidStandbyLock(app)
        assertTrue(lock.allowed())
        assertFalse(lock.held)
        lock.hold(Standby.LEASE_MILLIS)
        val wake = checkNotNull(ShadowPowerManager.getLatestWakeLock())
        assertTrue(wake.isHeld)
        assertTrue(lock.held)
        assertEquals(AndroidStandbyLock.TAG, shadowOf(wake).tag)
        assertFalse(shadowOf(wake).isReferenceCounted)
        // Extending the lease is the same lock, and one release ends it.
        lock.hold(Standby.LEASE_MILLIS)
        lock.release()
        assertFalse(wake.isHeld)
        lock.release()
        assertFalse(lock.held)
    }

    @Test fun batteryReadingsAreReadAsAndroidGivesThemAndMissingOnesStayMissing() {
        assertEquals(BatteryReading(true, ChargeStatus.charging, 80, 310), BatteryReading.from(battery()))
        assertEquals(BatteryReading(false, ChargeStatus.discharging, 80, 310),
            BatteryReading.from(battery(plugged = 0, status = BatteryManager.BATTERY_STATUS_DISCHARGING)))
        // On power yet discharging (a weak charger): read as it is.
        assertEquals(ChargeStatus.discharging,
            BatteryReading.from(battery(status = BatteryManager.BATTERY_STATUS_DISCHARGING))?.status)
        assertEquals(ChargeStatus.paused, BatteryReading.from(battery(status = BatteryManager.BATTERY_STATUS_NOT_CHARGING))?.status)
        assertEquals(ChargeStatus.full, BatteryReading.from(battery(status = BatteryManager.BATTERY_STATUS_FULL))?.status)
        assertEquals(ChargeStatus.unknown, BatteryReading.from(battery(status = BatteryManager.BATTERY_STATUS_UNKNOWN))?.status)
        assertEquals(true, BatteryReading.from(battery(plugged = BatteryManager.BATTERY_PLUGGED_WIRELESS))?.plugged)
        for (missing in listOf(null, Intent("other"), battery(present = false), battery(plugged = 99), battery(plugged = -1),
            battery(scale = 0), battery(level = 201), battery(level = -1), battery(temperature = 1001),
            Intent(Intent.ACTION_BATTERY_CHANGED).putExtra(BatteryManager.EXTRA_PRESENT, true))) {
            assertNull(BatteryReading.from(missing))
        }
    }
}
