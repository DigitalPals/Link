package nl.digitalpals.link.gateway

import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.Executor
import nl.digitalpals.link.gateway.contract.CommandOutcome
import nl.digitalpals.link.gateway.contract.Release
import org.junit.Assert.*
import org.junit.Test

/** The Gateway's own updater (contract README, "Updates"), without Android or Link. */
class SelfUpdateTest {
    private val dir: File = Files.createTempDirectory("updates").toFile()
    private var now = 1_000_000_000L
    private val idle = Quiet(inCall = false, textsWaiting = false, screenOpen = false, unlocked = true)

    private fun apk(code: Long, fill: Int = code.toInt(), size: Int = 300_000) =
        ByteArray(size) { (it * 31 + fill).toByte() }.also { it[0] = 'P'.code.toByte(); it[1] = 'K'.code.toByte() }

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun release(code: Long, bytes: ByteArray = apk(code), name: String = "0.${code - 4}.0") =
        Release(code, name, bytes.size.toLong(), sha(bytes))

    /** Link as the updater sees it: what is published and what each download sends. */
    private inner class Link : UpdateSource {
        var offer: Offer = Offer.None
        var body: ByteArray? = null
        var fetch: Fetch = Fetch.done
        var fail: Exception? = null
        val checks = mutableListOf<Long>()
        val downloads = mutableListOf<Release>()

        fun publish(code: Long, bytes: ByteArray = apk(code)): Release {
            val r = release(code, bytes)
            offer = Offer.Available(r)
            body = bytes
            return r
        }

        override fun release(): Offer = offer.also { checks += now }

        override fun download(release: Release, sink: OutputStream, progress: (Long) -> Unit): Fetch {
            downloads += release
            fail?.let { throw it }
            if (fetch != Fetch.done) return fetch
            val data = checkNotNull(body)
            data.toList().chunked(64 * 1024).forEach { part ->
                sink.write(part.toByteArray())
                progress(part.size.toLong())
            }
            return Fetch.done
        }
    }

    private class Marks : UpdateMarks {
        var locked = false
        override var checkedMs: Long? = null
            get() = field.also { check(!locked) }
            set(value) { check(!locked); field = value }
        override var refused: String? = null
            get() = field.also { check(!locked) }
            set(value) { check(!locked); field = value }
    }

    private class Installer : UpdateInstaller {
        var allowed = true
        var problem: UpdateProblem? = null
        var refuse = false
        val checked = mutableListOf<Release>()
        val installed = mutableListOf<Pair<Release, ByteArray>>()
        override fun allowed() = allowed
        override fun check(apk: File, release: Release): UpdateProblem? = problem.also { checked += release }
        override fun install(apk: File, release: Release) {
            if (refuse) throw IOException("session")
            installed += release to apk.readBytes()
        }
    }

    private val link = Link()
    private val marks = Marks()
    private val installer = Installer()
    private val phases = mutableListOf<UpdatePhase>()

    private fun updater(code: Long = 16, automatic: Boolean = true, executor: Executor = Executor { it.run() }) =
        SelfUpdate(link, marks, installer, { dir }, "0.${code - 4}.0", code, automatic, { now }, executor) { phases += it }

    @Test fun rules() {
        assertTrue(UpdateRules.due(null, 5, UpdateRules.CHECK_MS))
        assertFalse(UpdateRules.due(5, 5 + UpdateRules.CHECK_MS - 1, UpdateRules.CHECK_MS))
        assertTrue(UpdateRules.due(5, 5 + UpdateRules.CHECK_MS, UpdateRules.CHECK_MS))
        assertTrue("clock went back", UpdateRules.due(5, 4, UpdateRules.CHECK_MS))
        assertTrue(UpdateRules.newer(release(17), 16))
        assertFalse(UpdateRules.newer(release(16), 16))
        assertFalse(UpdateRules.newer(release(9), 16))
        assertTrue(UpdateRules.signersMatch(setOf("a"), setOf("a"), emptySet()))
        assertTrue("rotated key with the old one in its history", UpdateRules.signersMatch(setOf("a"), setOf("b"), setOf("a", "b")))
        assertFalse(UpdateRules.signersMatch(setOf("a"), setOf("b"), setOf("b")))
        assertFalse(UpdateRules.signersMatch(emptySet(), setOf("a"), setOf("a")))
        assertFalse(UpdateRules.signersMatch(setOf("a"), emptySet(), setOf("a")))
        val r = release(16)
        assertTrue(UpdateRules.identity("nl.digitalpals.link.gateway", 16, r.versionName, r))
        assertFalse(UpdateRules.identity("nl.digitalpals.link.gateway.debug", 16, r.versionName, r))
        assertFalse(UpdateRules.identity("nl.digitalpals.link", 16, r.versionName, r))
        assertFalse(UpdateRules.identity("nl.digitalpals.link.gateway", 17, r.versionName, r))
        assertFalse(UpdateRules.identity("nl.digitalpals.link.gateway", 16, "0.12.1", r))
        val bytes = apk(16)
        val file = File(dir, "x.apk").apply { writeBytes(bytes) }
        assertNull(UpdateRules.verify(file, release(16, bytes)))
        file.writeBytes(bytes.copyOf().also { it[100]++ })
        assertEquals(UpdateProblem.damaged, UpdateRules.verify(file, release(16, bytes)))
        file.writeBytes(bytes.copyOf(bytes.size - 1))
        assertEquals(UpdateProblem.damaged, UpdateRules.verify(file, release(16, bytes)))
        assertEquals(UpdateProblem.damaged, UpdateRules.verify(File(dir, "missing"), release(16, bytes)))
    }

    /** Check, download, verify, then wait for an idle Pixel; Android's installer gets the exact bytes. */
    @Test fun updatesWhenIdle() {
        val u = updater(16)
        val r = link.publish(17)
        u.tick(idle.copy(screenOpen = true))
        assertEquals(UpdatePhase.Ready(r), u.state.phase)
        assertEquals(listOf(r), link.downloads)
        assertEquals(listOf(r), installer.checked)
        assertTrue(installer.installed.isEmpty())
        assertEquals(now, u.state.checkedMs)
        assertEquals(true, u.state.reached)
        for (busy in listOf(idle.copy(inCall = true), idle.copy(textsWaiting = true), idle.copy(textsWaiting = null),
            idle.copy(screenOpen = true), idle.copy(unlocked = false),
            idle.copy(held = true))) {
            u.tick(busy)
            assertEquals(busy.toString(), UpdatePhase.Ready(r), u.state.phase)
            assertTrue(busy.toString(), installer.installed.isEmpty())
        }
        u.tick(idle)
        assertEquals(UpdatePhase.Installing(r), u.state.phase)
        assertEquals(r, installer.installed.single().first)
        assertArrayEquals(link.body, installer.installed.single().second)
        assertEquals(1, link.checks.size)
        assertEquals(1, link.downloads.size)
        u.installed(InstallResult.success)
        assertEquals(UpdatePhase.Idle, u.state.phase)
        // Each phase reported once, never the progress.
        assertEquals(listOf(UpdatePhase.Downloading(r, 0), UpdatePhase.Ready(r), UpdatePhase.Installing(r), UpdatePhase.Idle), phases)
    }

    @Test fun backupCanStartWhileAnUpdateDownloads() {
        var held = false
        val u = SelfUpdate(link, marks, installer, { dir }, "0.12.0", 16, true, { now }, { it.run() },
            whenAvailable = { install -> if (held) false else { install(); true } },
            changed = { if (it is UpdatePhase.Downloading) held = true })
        val release = link.publish(17)
        u.tick(idle)
        assertEquals(UpdatePhase.Ready(release), u.state.phase)
        assertTrue(installer.installed.isEmpty())
        held = false
        u.tick(idle)
        assertEquals(release, installer.installed.single().first)
        assertEquals(1, link.downloads.size)
    }

    @Test fun nothingNewerOrNothingPublished() {
        val u = updater(16)
        link.publish(16)
        u.tick(idle)
        assertEquals(UpdatePhase.Idle, u.state.phase)
        assertTrue(link.downloads.isEmpty())
        link.publish(12) // A rollback on Link: Android would refuse a lower version anyway.
        now += UpdateRules.CHECK_MS
        u.tick(idle)
        assertEquals(UpdatePhase.Idle, u.state.phase)
        link.offer = Offer.None
        now += UpdateRules.CHECK_MS
        u.tick(idle)
        assertEquals(3, link.checks.size)
        assertTrue(link.downloads.isEmpty())
        assertTrue(installer.installed.isEmpty())
    }

    /** At start unless checked in the last 15 minutes, then hourly; opening the screen checks after a minute. */
    @Test fun checksWhenDue() {
        marks.checkedMs = now - 10 * 60_000L
        var u = updater()
        u.tick(idle)
        assertTrue("checked 10 minutes ago", link.checks.isEmpty())
        now += 5 * 60_000L
        u.tick(idle)
        assertTrue("an hour after the last check", link.checks.isEmpty())
        u.opened()
        u.tick(idle)
        assertEquals(1, link.checks.size)
        u.opened()
        now += 59_000
        u.tick(idle)
        assertEquals("within a minute", 1, link.checks.size)
        now += UpdateRules.CHECK_MS
        u.tick(idle)
        assertEquals(2, link.checks.size)
        now -= 1000 // The clock went back.
        u.tick(idle)
        assertEquals(3, link.checks.size)
        // A new process: checks at once when the last check is 15 minutes old.
        now += UpdateRules.START_GAP_MS
        u = updater()
        u.tick(idle)
        assertEquals(4, link.checks.size)
        // Never before the first unlock: the marks and downloads are behind the PIN.
        marks.locked = true
        now += UpdateRules.CHECK_MS
        updater().tick(idle.copy(unlocked = false))
        u.tick(idle.copy(unlocked = false))
        assertEquals(4, link.checks.size)
    }

    @Test fun aFailedCheckWaitsForTheNext() {
        val u = updater()
        link.offer = Offer.Failed
        u.tick(idle)
        assertEquals(false, u.state.reached)
        assertEquals(UpdatePhase.Idle, u.state.phase)
        val r = link.publish(17)
        now += UpdateRules.CHECK_MS - 1
        u.tick(idle)
        assertEquals(1, link.checks.size)
        now += 1
        u.tick(idle.copy(screenOpen = true))
        assertEquals(UpdatePhase.Ready(r), u.state.phase)
        // Unpaired, or a failed check, keeps what this Pixel has.
        for (offer in listOf(Offer.Unpaired, Offer.Failed)) {
            link.offer = offer
            now += UpdateRules.CHECK_MS
            u.tick(idle.copy(screenOpen = true))
            assertEquals(UpdatePhase.Ready(r), u.state.phase)
        }
    }

    /** A damaged download is deleted and fetched again at the next check; nothing damaged is installed. */
    @Test fun damagedDownload() {
        val u = updater()
        val r = link.publish(17)
        link.body = apk(17).also { it[5000]++ }
        u.tick(idle)
        assertEquals(UpdatePhase.Failed(r, UpdateProblem.damaged), u.state.phase)
        assertTrue(installer.checked.isEmpty())
        assertTrue(dir.listFiles().orEmpty().isEmpty())
        link.body = apk(17).copyOf(100) // Short.
        now += UpdateRules.CHECK_MS
        u.tick(idle)
        assertEquals(UpdatePhase.Failed(r, UpdateProblem.damaged), u.state.phase)
        link.body = apk(17)
        now += UpdateRules.CHECK_MS
        u.tick(idle)
        assertEquals(UpdatePhase.Installing(r), u.state.phase)
        assertArrayEquals(apk(17), installer.installed.single().second)
    }

    /** Another app or another signer: deleted, and that build is never downloaded again. A new build is. */
    @Test fun wrongAppOrSigner() {
        for (problem in listOf(UpdateProblem.signer, UpdateProblem.wrongApp)) {
            dir.listFiles()?.forEach { it.delete() }
            marks.refused = null
            marks.checkedMs = null
            link.downloads.clear()
            val u = updater()
            installer.problem = problem
            val r = link.publish(17, apk(17, fill = problem.ordinal))
            u.tick(idle)
            assertEquals(UpdatePhase.Failed(r, problem), u.state.phase)
            assertTrue(dir.listFiles().orEmpty().isEmpty())
            now += UpdateRules.CHECK_MS
            updater().tick(idle) // Also after a restart.
            assertEquals(1, link.downloads.size)
            installer.problem = null
            val fixed = link.publish(18)
            now += UpdateRules.CHECK_MS
            u.tick(idle)
            assertEquals(UpdatePhase.Installing(fixed), u.state.phase)
            assertEquals(2, link.downloads.size)
            installer.installed.clear()
        }
    }

    /** Link published another build during the download: check again at the next step and fetch that one. */
    @Test fun anotherBuildDuringTheDownload() {
        val u = updater()
        link.publish(17)
        link.fetch = Fetch.changed
        u.tick(idle)
        assertEquals(UpdatePhase.Idle, u.state.phase)
        assertTrue(dir.listFiles().orEmpty().isEmpty())
        link.fetch = Fetch.done
        val newer = link.publish(18)
        u.tick(idle) // No hour's wait.
        assertEquals(2, link.checks.size)
        assertEquals(UpdatePhase.Installing(newer), u.state.phase)
    }

    @Test fun downloadFailures() {
        val u = updater()
        val r = link.publish(17)
        for ((fetch, phase) in listOf(Fetch.failed to UpdatePhase.Failed(r, UpdateProblem.download),
            Fetch.unpaired to UpdatePhase.Failed(r, UpdateProblem.download), Fetch.none to UpdatePhase.Idle)) {
            link.fetch = fetch
            now += UpdateRules.CHECK_MS
            u.tick(idle)
            assertEquals(fetch.name, phase, u.state.phase)
            assertTrue(dir.listFiles().orEmpty().isEmpty())
        }
        link.fetch = Fetch.done
        link.fail = IOException("disk full")
        now += UpdateRules.CHECK_MS
        u.tick(idle)
        assertEquals(UpdatePhase.Failed(r, UpdateProblem.storage), u.state.phase)
        assertTrue(dir.listFiles().orEmpty().isEmpty())
        assertTrue(installer.installed.isEmpty())
    }

    /** Without “Install unknown apps” it waits, and says so once; once allowed it installs. */
    @Test fun needsPermission() {
        val u = updater()
        installer.allowed = false
        val r = link.publish(17)
        u.tick(idle)
        u.tick(idle)
        assertEquals(UpdatePhase.NeedsPermission(r), u.state.phase)
        assertEquals(1, phases.count { it is UpdatePhase.NeedsPermission })
        installer.allowed = true
        u.tick(idle.copy(inCall = true))
        assertEquals(UpdatePhase.Ready(r), u.state.phase)
        u.tick(idle)
        assertEquals(UpdatePhase.Installing(r), u.state.phase)
    }

    /** Android asks the owner after all, or refuses: the download stays and installs again at the next check. */
    @Test fun installerAnswers() {
        val u = updater()
        val r = link.publish(17)
        u.tick(idle)
        u.installed(InstallResult.needsYou)
        assertEquals(UpdatePhase.NeedsYou(r), u.state.phase)
        now += UpdateRules.CHECK_MS
        u.tick(idle)
        assertEquals("waits for the owner", UpdatePhase.NeedsYou(r), u.state.phase)
        assertEquals(1, installer.installed.size)
        u.installed(InstallResult.aborted)
        assertEquals(UpdatePhase.Failed(r, UpdateProblem.installer), u.state.phase)
        now += UpdateRules.CHECK_MS
        u.tick(idle)
        assertEquals(UpdatePhase.Installing(r), u.state.phase)
        assertEquals("no second download", 1, link.downloads.size)
        u.installed(InstallResult.failed)
        assertEquals(UpdatePhase.Failed(r, UpdateProblem.installer), u.state.phase)
        installer.refuse = true
        now += UpdateRules.CHECK_MS
        u.tick(idle)
        assertEquals(UpdatePhase.Failed(r, UpdateProblem.installer), u.state.phase)
        // An answer with nothing installing changes nothing.
        val fresh = updater()
        fresh.installed(InstallResult.success)
        assertEquals(UpdatePhase.Idle, fresh.state.phase)
    }

    /** A verified download survives a restart; a damaged one is fetched again; installed ones go. */
    @Test fun restartKeepsAVerifiedDownload() {
        val r = link.publish(17)
        updater().tick(idle.copy(screenOpen = true))
        assertEquals(1, link.downloads.size)
        File(dir, "gateway-16.apk").writeBytes(apk(16))
        File(dir, "gateway-17.apk.part").writeBytes(byteArrayOf(1))
        File(dir, "other.bin").writeBytes(byteArrayOf(1))
        now += UpdateRules.START_GAP_MS
        val u = updater()
        u.tick(idle)
        assertEquals(1, link.downloads.size)
        assertEquals(UpdatePhase.Installing(r), u.state.phase)
        assertEquals(setOf("gateway-17.apk"), dir.list().orEmpty().toSet())
        // The file changed under it: deleted before Android sees it, and fetched again at once.
        val v = updater()
        now += UpdateRules.START_GAP_MS
        File(dir, "gateway-17.apk").writeBytes(apk(17).also { it[9]++ })
        v.tick(idle.copy(screenOpen = true))
        assertEquals(2, link.downloads.size)
        assertEquals(UpdatePhase.Ready(r), v.state.phase)
        File(dir, "gateway-17.apk").writeBytes(apk(17).also { it[9]++ })
        v.tick(idle)
        assertEquals(UpdatePhase.Idle, v.state.phase)
        assertEquals(1, installer.installed.size)
        v.tick(idle)
        assertEquals(UpdatePhase.Installing(r), v.state.phase)
        assertArrayEquals(apk(17), installer.installed.last().second)
        // Once this version runs, its download is removed.
        val after = updater(17)
        now += UpdateRules.START_GAP_MS
        link.publish(17)
        after.tick(idle)
        assertTrue(dir.list().orEmpty().isEmpty())
    }

    @Test fun testBuildsAndOverlappingTicks() {
        val queue = ArrayDeque<Runnable>()
        val test = updater(automatic = false, executor = Executor { queue += it })
        link.publish(17)
        test.tick(idle)
        assertTrue(queue.isEmpty())
        assertFalse(test.state.automatic)
        val u = updater(executor = Executor { queue += it })
        repeat(5) { u.tick(idle) }
        assertEquals(1, queue.size)
        queue.removeFirst().run()
        assertTrue(u.state.phase is UpdatePhase.Installing)
        u.tick(idle)
        assertEquals(1, queue.size)
    }

    /** A failing disk never leaves a download showing. */
    @Test fun aFailingDisk() {
        val r = link.publish(17)
        val broken = object : UpdateSource {
            override fun release() = link.release()
            override fun download(release: Release, sink: OutputStream, progress: (Long) -> Unit): Fetch {
                progress(1)
                throw IllegalStateException("prefs")
            }
        }
        val v = SelfUpdate(broken, marks, installer, { dir }, "0.12.0", 16, true, { now }, { it.run() })
        v.tick(idle)
        assertEquals(UpdatePhase.Failed(r, UpdateProblem.storage), v.state.phase)
        assertTrue(dir.listFiles().orEmpty().isEmpty())
    }

    /** Link's check_update: one check now, past the wait, saying how it went in fixed words. */
    @Test fun checkNowAnswersLinksCommand() {
        val u = updater(16)
        val outcomes = mutableListOf<CommandOutcome>()
        u.tick(idle)
        assertEquals(1, link.checks.size)
        // Nothing newer: up to date, even right after a check.
        u.checkNow(idle) { outcomes += it }
        link.publish(16)
        u.checkNow(idle) { outcomes += it }
        assertEquals(listOf(CommandOutcome.up_to_date, CommandOutcome.up_to_date), outcomes)
        assertEquals(3, link.checks.size)
        // Newer while busy: downloaded and checked, waiting to install.
        outcomes.clear()
        val r = link.publish(17)
        u.checkNow(idle.copy(inCall = true)) { outcomes += it }
        assertEquals(UpdatePhase.Ready(r), u.state.phase)
        installer.allowed = false
        u.checkNow(idle) { outcomes += it }
        assertEquals(UpdatePhase.NeedsPermission(r), u.state.phase)
        installer.allowed = true
        u.checkNow(idle) { outcomes += it }
        assertEquals(UpdatePhase.Installing(r), u.state.phase)
        assertEquals(listOf(CommandOutcome.update_waiting, CommandOutcome.update_waiting, CommandOutcome.update_installing), outcomes)
        assertEquals(listOf(r), link.downloads)
        // No answer, a refused pairing, a damaged download or a locked Pixel: failed.
        outcomes.clear()
        val v = updater(16)
        link.offer = Offer.Failed
        v.checkNow(idle) { outcomes += it }
        link.offer = Offer.Unpaired
        v.checkNow(idle) { outcomes += it }
        link.publish(18)
        link.body = apk(18, fill = 3)
        v.checkNow(idle) { outcomes += it }
        v.checkNow(idle.copy(unlocked = false)) { outcomes += it }
        assertEquals(List(4) { CommandOutcome.failed }, outcomes)
        // A test build can't be updated by Link.
        outcomes.clear()
        updater(automatic = false, executor = Executor { error("queued") }).checkNow(idle) { outcomes += it }
        assertEquals(listOf(CommandOutcome.unsupported), outcomes)
    }
}
