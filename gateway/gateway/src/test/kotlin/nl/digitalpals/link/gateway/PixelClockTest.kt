package nl.digitalpals.link.gateway

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import nl.digitalpals.link.gateway.contract.Clock
import nl.digitalpals.link.gateway.contract.MAX_CLOCK_MILLIS
import org.junit.Assert.*
import org.junit.Test

class PixelClockTest {
    private var elapsed = 5_000_000L
    private var awake = 4_000_000L
    private val counter = PixelClock({ elapsed }, { awake })

    private fun Clock.values() = listOf(elapsedMs, awakeMs, offWifiMs)

    private fun pass(millis: Long, asleep: Long = 0) {
        elapsed += millis
        awake += millis - asleep
    }

    @Test fun countsFromItsCreation() {
        assertEquals(listOf(0L, 0L, 0L), counter.clock().values())
        pass(60_000)
        assertEquals(listOf(60_000L, 60_000L, 0L), counter.clock().values())
    }

    @Test fun deepSleepCountsOnlyInTheElapsedTime() {
        pass(60_000)
        pass(3_600_000, asleep = 3_600_000)
        pass(1_000, asleep = 400)
        val clock = counter.clock()
        assertEquals(3_661_000L, clock.elapsedMs)
        assertEquals(60_600L, clock.awakeMs)
        assertTrue(clock.awakeMs < clock.elapsedMs)
    }

    @Test fun timeOffWifiAddsExactlyItsSpan() {
        pass(10_000)
        counter.wifi(home = true)
        pass(5_000)
        counter.wifi(home = false)
        pass(7_000)
        // An ongoing time off counts up to now.
        assertEquals(7_000L, counter.clock().offWifiMs)
        // Hearing "off" again doesn't start it over or count it twice.
        counter.wifi(home = false)
        pass(3_000)
        counter.wifi(home = false)
        assertEquals(10_000L, counter.clock().offWifiMs)
        counter.wifi(home = true)
        pass(20_000)
        counter.wifi(home = true)
        assertEquals(10_000L, counter.clock().offWifiMs)
        counter.wifi(home = false)
        pass(1_000, asleep = 1_000)
        counter.wifi(home = true)
        assertEquals(listOf(46_000L, 45_000L, 11_000L), counter.clock().values())
    }

    @Test fun startsOnHomeWifi() {
        pass(30_000)
        assertEquals(0L, counter.clock().offWifiMs)
        counter.wifi(home = false)
        pass(2_000)
        assertEquals(2_000L, counter.clock().offWifiMs)
    }

    @Test fun clampsHoldAndNothingIsNegative() {
        // Clocks that run backwards or apart never give an invalid count.
        awake += 50_000
        assertEquals(listOf(0L, 0L, 0L), counter.clock().values())
        counter.wifi(home = false)
        elapsed -= 10_000
        assertEquals(listOf(0L, 0L, 0L), counter.clock().values())
        elapsed += 20_000
        val early = counter.clock()
        assertEquals(10_000L, early.elapsedMs)
        assertTrue(early.awakeMs in 0..early.elapsedMs && early.offWifiMs in 0..early.elapsedMs)
        elapsed += 2 * MAX_CLOCK_MILLIS
        awake += 3 * MAX_CLOCK_MILLIS
        val late = counter.clock()
        assertEquals(listOf(MAX_CLOCK_MILLIS, MAX_CLOCK_MILLIS, MAX_CLOCK_MILLIS), late.values())
        counter.wifi(home = true)
        counter.wifi(home = false)
        elapsed += MAX_CLOCK_MILLIS
        assertEquals(MAX_CLOCK_MILLIS, counter.clock().offWifiMs)
    }

    @Test fun safeOnAnyThread() {
        val pool = Executors.newFixedThreadPool(4)
        val shared = PixelClock(System::nanoTime, System::nanoTime)
        repeat(400) { i -> pool.execute { if (i % 2 == 0) shared.wifi(i % 4 == 0) else shared.clock() } }
        pool.shutdown()
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS))
        val clock = shared.clock()
        assertTrue(clock.awakeMs <= clock.elapsedMs && clock.offWifiMs <= clock.elapsedMs)
    }
}
