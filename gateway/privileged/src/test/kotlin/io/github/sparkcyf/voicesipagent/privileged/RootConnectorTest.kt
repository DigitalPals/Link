package io.github.sparkcyf.voicesipagent.privileged

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class RootConnectorTest {
    private val su = FakeRootBackend()
    private val root = RootConnector(su) {}

    @Test fun grantedRootConnectsOnlyAHelperRunningAsUidZero() {
        root.start()
        assertEquals(RootConnector.State.ASKING, root.state)
        assertEquals(0, su.binds.size)
        su.answer()
        assertEquals(1, su.grants)
        assertEquals(RootConnector.State.BINDING, root.state)
        val helper = su.connect(uid = 0)
        assertEquals(RootConnector.State.CONNECTED, root.state)
        assertSame(helper, root.service)
        assertFalse(root.gaveUp)

        // A duplicate start while running asks nothing and binds nothing.
        root.start()
        assertEquals(1, su.grants)
        assertEquals(1, su.binds.size)

        root.stop()
        assertEquals(RootConnector.State.STOPPED, root.state)
        assertNull(root.service)
        assertEquals(1, helper.closedAudio)
        assertEquals(listOf(su.binds.single().handle), su.unbinds)
    }

    @Test fun helperWithAnotherIdentityIsRefusedAndNotRetriedByPolls() {
        root.start()
        su.answer()
        su.connect(uid = 2000)
        assertEquals(RootConnector.State.FAILED, root.state)
        assertNull(root.service)
        assertTrue(root.gaveUp)
        assertEquals(1, su.unbinds.size)
        assertFalse(root.usable())

        root.stop()
        root.start()
        assertEquals(RootConnector.State.FAILED, root.state)
        assertEquals(0, su.pending)
        assertEquals(1, su.binds.size)
    }

    @Test fun noSuMeansNoPromptAndNothingIsKept() {
        su.su = false
        assertFalse(root.usable())
        root.start()
        assertEquals(RootConnector.State.REFUSED, root.state)
        assertTrue(root.gaveUp)
        assertEquals(0, su.pending)
        assertFalse(root.wasRefused)

        // su appears later (for example after granting in KernelSU): the next start asks.
        root.stop()
        su.su = true
        assertTrue(root.usable())
        root.start()
        assertEquals(RootConnector.State.ASKING, root.state)
    }

    @Test fun refusalIsKeptUntilRetrySoPollsNeverPromptAgain() {
        su.grantAnswer = false
        root.start()
        su.answer()
        assertEquals(RootConnector.State.REFUSED, root.state)
        assertTrue(root.wasRefused)
        assertEquals(0, su.binds.size)

        for (i in 1..3) {
            root.stop()
            root.start()
            assertEquals(RootConnector.State.REFUSED, root.state)
            assertEquals(0, su.pending)
        }
        assertEquals(1, su.grants)

        root.stop()
        root.retry()
        su.grantAnswer = true
        root.start()
        su.answer()
        assertEquals(2, su.grants)
        assertEquals(RootConnector.State.BINDING, root.state)
    }

    @Test fun helperThatNeverAnswersTimesOutAndALateOneIsSentAway() {
        root.start()
        su.answer()
        val binding = su.binds.single()
        su.timeOut()
        assertEquals(RootConnector.State.FAILED, root.state)
        assertTrue(root.gaveUp)
        assertEquals(listOf(binding.handle), su.unbinds)

        // libsu finishes the start after all: that helper is unbound, not adopted.
        val late = su.connect(binding = binding)
        assertEquals(RootConnector.State.FAILED, root.state)
        assertNull(root.service)
        assertEquals(listOf(binding.handle, binding.handle), su.unbinds)
        assertEquals(0, late.closedAudio)
    }

    @Test fun stopWhileTheRootPromptIsOpenIgnoresItsAnswer() {
        root.start()
        root.stop()
        su.answer()
        assertEquals(RootConnector.State.STOPPED, root.state)
        assertEquals(0, su.binds.size)

        // Overlapping restarts: only the newest prompt's answer binds.
        root.start()
        root.stop()
        root.start()
        su.answer()
        assertEquals(1, su.binds.size)
        assertEquals(RootConnector.State.BINDING, root.state)
    }

    @Test fun lostHelperIsNotKeptAgainstTheNextStart() {
        root.start()
        su.answer()
        val first = su.connect()
        su.disconnect()
        assertEquals(RootConnector.State.LOST, root.state)
        assertFalse(root.gaveUp)
        assertTrue(root.usable())

        // A stale disconnect from the first helper after a restart changes nothing.
        val old = su.binds.single()
        root.stop()
        root.start()
        su.answer()
        val second = su.connect()
        su.disconnect(old)
        assertEquals(RootConnector.State.CONNECTED, root.state)
        assertSame(second, root.service)
        assertNotSame(first, second)

        // A helper that died without a callback is noticed on refresh.
        second.alive = false
        root.refresh()
        assertEquals(RootConnector.State.LOST, root.state)
        assertNull(root.service)
    }

    @Test fun helperStoppingWhileStartingCountsAsFailure() {
        root.start()
        su.answer()
        su.disconnect()
        assertEquals(RootConnector.State.FAILED, root.state)
        assertFalse(root.usable())
    }

    @Test fun suIsFoundOnPathWithoutRunningIt() {
        val dir = kotlin.io.path.createTempDirectory("su").toFile()
        try {
            val bin = File(dir, "bin").apply { mkdirs() }
            assertFalse(Su.present("${bin.path}:/nonexistent"))
            assertFalse(Su.present(null))
            assertFalse(Su.present(""))
            File(bin, "su").apply { writeText("#!/bin/sh\n") }.setExecutable(true)
            assertTrue(Su.present("/nonexistent::${bin.path}"))
            File(bin, "su").setExecutable(false)
            assertFalse(Su.present(bin.path))
        } finally {
            dir.deleteRecursively()
        }
    }
}
