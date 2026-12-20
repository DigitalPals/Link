package io.github.sparkcyf.voicesipagent.privileged

import org.junit.Assert.*
import org.junit.Test

/** Link's reconnect on the Pixel: airplane mode on and off again, behind a fake shell. */
class MobileReconnectTest {
    /** Android's airplane mode as `cmd connectivity` reports and sets it. */
    private class FakeAndroid(var airplane: Boolean = false) : MobileReconnect.Shell {
        val commands = mutableListOf<String>()
        var refuseOn = false
        /** Turning it off fails this many times. */
        var stuckOff = 0
        var unreadable = false
        override fun run(command: List<String>): String? {
            commands += command.last()
            return when (command) {
                MobileReconnect.READ -> if (unreadable) null else if (airplane) "enabled\n" else "disabled\n"
                MobileReconnect.ENABLE -> if (refuseOn) null else "".also { airplane = true }
                MobileReconnect.DISABLE -> if (stuckOff-- > 0) null else "".also { airplane = false }
                else -> error("only the fixed commands: $command")
            }
        }
    }

    private val pauses = mutableListOf<Long>()

    @Test fun onForAboutThreeSecondsThenOffAgain() {
        val android = FakeAndroid()
        assertTrue(MobileReconnect.cycle(android) { pauses += it })
        assertFalse(android.airplane)
        assertEquals(listOf("airplane-mode", "enable", "disable", "airplane-mode"), android.commands)
        assertEquals(listOf(MobileReconnect.PAUSE_MS), pauses)
    }

    @Test fun neverUndoesTheOwnersAirplaneModeOrActsBlind() {
        val owners = FakeAndroid(airplane = true)
        assertFalse(MobileReconnect.cycle(owners) { pauses += it })
        assertTrue(owners.airplane)
        assertEquals(listOf("airplane-mode"), owners.commands)
        val blind = FakeAndroid().apply { unreadable = true }
        assertFalse(MobileReconnect.cycle(blind) { pauses += it })
        assertEquals(listOf("airplane-mode"), blind.commands)
        assertTrue(pauses.isEmpty())
    }

    @Test fun neverLeavesAirplaneModeOn() {
        // Off fails twice: tried again, a second apart, and it ends off.
        val stuck = FakeAndroid().apply { stuckOff = 2 }
        assertTrue(MobileReconnect.cycle(stuck) { pauses += it })
        assertFalse(stuck.airplane)
        assertEquals(listOf(MobileReconnect.PAUSE_MS, 1_000L, 1_000L), pauses)
        // Never off again: failed, after three tries.
        val broken = FakeAndroid().apply { stuckOff = 9 }
        assertFalse(MobileReconnect.cycle(broken) { })
        assertEquals(MobileReconnect.OFF_TRIES, broken.commands.count { it == "disable" })
        // On refused: still off again, and failed.
        val refused = FakeAndroid().apply { refuseOn = true }
        assertFalse(MobileReconnect.cycle(refused) { pauses += it })
        assertFalse(refused.airplane)
        assertTrue("disable" in refused.commands)
        // A shell that throws counts as a failure, never as success.
        assertFalse(MobileReconnect.cycle({ error("private") }) { })
    }

    @Test fun endTurnsItOffWithTheSameFixedCommands() {
        // Link's own airplane mode, left on by a reconnect that was cut off.
        val left = FakeAndroid(airplane = true)
        assertTrue(MobileReconnect.end(left) { pauses += it })
        assertFalse(left.airplane)
        assertEquals(listOf("disable", "airplane-mode"), left.commands)
        val stuck = FakeAndroid(airplane = true).apply { stuckOff = 9 }
        assertFalse(MobileReconnect.end(stuck) { pauses += it })
        assertEquals(MobileReconnect.OFF_TRIES, stuck.commands.count { it == "disable" })
        assertFalse(MobileReconnect.end({ error("private") }) { })
    }
}
