package io.github.sparkcyf.voicesipagent.privileged

import org.junit.Assert.*
import org.junit.Test

/** The charger's two nodes, behind a fake: what the root helper reads, writes, and refuses. */
class ChargeLevelsTest {
    /**
     * A charger that, like the Pixel's driver, keeps the start strictly below the stop: it refuses a
     * stop at or below the current start, or a start at or above the current stop.
     */
    private class FakeCharger(var stop: String? = "100\n", var start: String? = "0\n") : ChargeLevels.Nodes {
        val writes = mutableListOf<Pair<String, String>>()
        var refuse = false
        override fun read(path: String) = when (path) {
            ChargeLevels.STOP -> stop
            ChargeLevels.START -> start
            else -> error("only the two charge nodes: $path")
        }
        override fun write(path: String, text: String): Boolean {
            writes += path to text
            if (refuse) return false
            val value = text.toInt()
            when (path) {
                ChargeLevels.STOP -> if (value <= start!!.trim().toInt()) return false else stop = text
                ChargeLevels.START -> if (value >= stop!!.trim().toInt()) return false else start = text
                else -> error("only the two charge nodes: $path")
            }
            return true
        }
    }

    @Test fun readsOnlyAValidPair() {
        assertArrayEquals(intArrayOf(100, 0), ChargeLevels.read(FakeCharger()))
        assertArrayEquals(intArrayOf(80, 75), ChargeLevels.read(FakeCharger(" 80\n", "75")))
        for ((stop, start) in listOf(null to "0", "100" to null, "" to "0", "abc" to "0", "101" to "0",
            "-1" to "0", "80" to "81", "80" to "80", "0" to "0", "80.0" to "75", "8e1" to "75", "1000" to "0")) {
            assertNull("$stop/$start", ChargeLevels.read(FakeCharger(stop, start)))
        }
    }

    @Test fun writesInTheOrderTheChargerAcceptsAndChecksTheResult() {
        // Down from no limit: the stop first.
        val charger = FakeCharger()
        assertTrue(ChargeLevels.write(charger, 80, 75))
        assertEquals(listOf(ChargeLevels.STOP to "80", ChargeLevels.START to "75"), charger.writes)
        // Lower still, below the current start: the start first.
        charger.writes.clear()
        assertTrue(ChargeLevels.write(charger, 60, 55))
        assertEquals(listOf(ChargeLevels.START to "55", ChargeLevels.STOP to "60"), charger.writes)
        // Up again, and back to the original values.
        assertTrue(ChargeLevels.write(charger, 95, 90))
        assertTrue(ChargeLevels.write(charger, 100, 0))
        assertArrayEquals(intArrayOf(100, 0), ChargeLevels.read(charger))
    }

    @Test fun everyStepUpAndDownTakes() {
        // Battery care's levels: 60..95 in steps of 5 with the start 5 below, the charger's own 100/0,
        // and originals a Pixel may hold, such as 95/92. Every pair must reach every other pair.
        val pairs = (60..95 step 5).map { it to it - 5 } + listOf(100 to 0, 100 to 95, 95 to 92)
        for (from in pairs) for (to in pairs) {
            val charger = FakeCharger("${from.first}\n", "${from.second}\n")
            assertTrue("$from -> $to", ChargeLevels.write(charger, to.first, to.second))
            assertArrayEquals("$from -> $to", intArrayOf(to.first, to.second), ChargeLevels.read(charger))
        }
        // The step that went wrong: 80/75 down to 75/70 writes the start first.
        val charger = FakeCharger("80", "75")
        assertTrue(ChargeLevels.write(charger, 75, 70))
        assertEquals(listOf(ChargeLevels.START to "70", ChargeLevels.STOP to "75"), charger.writes)
    }

    @Test fun refusesWhatIsOutOfRangeOrDoesNotTake() {
        for ((stop, start) in listOf(101 to 0, 0 to 0, 80 to 81, 80 to 80, 80 to -1, -5 to -10)) {
            assertFalse(ChargeLevels.valid(stop, start))
            assertTrue(runCatching { ChargeLevels.write(FakeCharger(), stop, start) }.isFailure)
        }
        // Missing nodes: nothing written.
        val missing = FakeCharger(null, null)
        assertFalse(ChargeLevels.write(missing, 80, 75))
        assertTrue(missing.writes.isEmpty())
        // A write the kernel refuses is reported.
        val refusing = FakeCharger().apply { refuse = true }
        assertFalse(ChargeLevels.write(refusing, 80, 75))
        assertArrayEquals(intArrayOf(100, 0), ChargeLevels.read(refusing))
    }
}
