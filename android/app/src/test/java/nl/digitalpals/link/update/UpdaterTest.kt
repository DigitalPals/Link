package nl.digitalpals.link.update

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nl.digitalpals.link.api.AndroidAppRelease
import nl.digitalpals.link.api.ApiException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class UpdaterTest {
    private val apkBytes = "PK\u0003\u0004 version 57 of Link".toByteArray()
    private val release = AndroidAppRelease(
        versionCode = 57,
        versionName = "0.3.0",
        sizeBytes = apkBytes.size.toLong(),
        sha256 = MessageDigest.getInstance("SHA-256").digest(apkBytes).joinToString("") { "%02x".format(it) },
        releaseNotes = "Clearer calls.",
    )

    private class FakeSource(var release: () -> AndroidAppRelease, var bytes: ByteArray) : UpdateSource {
        var releaseCalls = 0
        var downloads = 0

        override suspend fun release(): AndroidAppRelease {
            releaseCalls++
            return release.invoke()
        }

        override suspend fun download(release: AndroidAppRelease, to: File, onProgress: (Long) -> Unit) {
            downloads++
            to.writeBytes(bytes)
            onProgress(bytes.size.toLong())
        }
    }

    private class FakeMarks : UpdateMarks {
        override var lastCheckMs: Long? = null
        override var dismissedCode: Long? = null
    }

    private class FakeInstaller : UpdateInstaller {
        var allowed = true
        var signerProblem: String? = null
        val installed = mutableListOf<File>()

        override fun canRequestInstalls() = allowed
        override fun checkApk(apk: File, release: AndroidAppRelease) = signerProblem
        override fun install(apk: File) {
            installed += apk
        }
    }

    private val dir: File = Files.createTempDirectory("updates").toFile().apply { deleteOnExit() }
    private val source = FakeSource({ release }, apkBytes)
    private val marks = FakeMarks()
    private val installer = FakeInstaller()

    private fun TestScope.updater(installedCode: Long = 41, signedIn: Boolean = true): Updater {
        val d = StandardTestDispatcher(testScheduler)
        return Updater(
            scope = backgroundScope,
            source = { if (signedIn) source else null },
            marks = marks,
            installer = installer,
            dir = dir,
            installedName = "0.2.0",
            installedCode = installedCode,
            autoChecks = true,
            now = { BASE + testScheduler.currentTime },
            io = d,
        )
    }

    /** Check, then tap Update: the APK is downloaded and verified. */
    private fun TestScope.readyUpdater(): Updater {
        val u = updater()
        u.check()
        runCurrent()
        u.startUpdate()
        runCurrent()
        return u
    }

    @Test
    fun aHigherVersionIsOffered() = runTest {
        val u = updater()
        u.check()
        runCurrent()
        assertEquals(release, u.state.value.available)
        assertFalse(u.state.value.checkFailed)
        assertEquals(BASE, marks.lastCheckMs)
        assertTrue(UpdateRules.bannerVisible(u.state.value))
    }

    @Test
    fun theSameOrALowerVersionIsNot() = runTest {
        val u = updater(installedCode = 57)
        u.check()
        runCurrent()
        assertNull(u.state.value.available)
    }

    @Test
    fun notFoundOrNoNetworkMeansNoUpdateQuietly() = runTest {
        val u = updater()
        source.release = { throw ApiException(404, "not_found") }
        u.check()
        runCurrent()
        assertNull(u.state.value.available)
        assertFalse(u.state.value.checkFailed)
        assertFalse(u.state.value.dialogOpen)

        source.release = { throw IOException("no route to host") }
        u.check()
        runCurrent()
        assertNull(u.state.value.available)
        assertTrue(u.state.value.checkFailed)
        assertFalse(u.state.value.dialogOpen)
        assertFalse(UpdateRules.bannerVisible(u.state.value))
    }

    @Test
    fun signedOutDoesNothing() = runTest {
        val u = updater(signedIn = false)
        u.check()
        runCurrent()
        assertEquals(0, source.releaseCalls)
        assertFalse(u.state.value.checking)
    }

    @Test
    fun checksAtStartThenEverySixHoursInFront() = runTest {
        var foreground = true
        val u = updater()
        u.start(foreground = { foreground }, tickMs = 15 * 60_000L)
        runCurrent()
        assertEquals(1, source.releaseCalls)
        advanceTimeBy(5 * HOUR)
        runCurrent()
        assertEquals("not again within 6 hours", 1, source.releaseCalls)
        foreground = false
        advanceTimeBy(2 * HOUR)
        runCurrent()
        assertEquals("not while the app is behind", 1, source.releaseCalls)
        foreground = true
        advanceTimeBy(15 * 60_000L)
        runCurrent()
        assertEquals(2, source.releaseCalls)
    }

    @Test
    fun aNewProcessSkipsTheStartCheckRightAfterOne() = runTest {
        marks.lastCheckMs = BASE - 5 * 60_000L
        val u = updater()
        u.start(foreground = { true })
        runCurrent()
        assertEquals(0, source.releaseCalls)
    }

    @Test
    fun dismissingTheBannerHoldsForThatVersion() = runTest {
        val u = updater()
        u.check()
        runCurrent()
        u.dismissBanner()
        assertFalse(UpdateRules.bannerVisible(u.state.value))
        assertEquals(57L, marks.dismissedCode)
        source.release = { release.copy(versionCode = 58) }
        u.check()
        runCurrent()
        assertTrue("a newer version shows again", UpdateRules.bannerVisible(u.state.value))
    }

    @Test
    fun downloadVerifiesAndInstallsWithTheAppInFront() = runTest {
        val u = readyUpdater()
        assertEquals(UpdatePhase.Ready, u.state.value.phase)
        assertTrue(u.state.value.dialogOpen)
        assertTrue(File(dir, "link-57.apk").readBytes().contentEquals(apkBytes))

        u.install(foreground = false)
        runCurrent()
        assertTrue("never from the background", installer.installed.isEmpty())

        u.install(foreground = true)
        runCurrent()
        assertEquals(listOf(File(dir, "link-57.apk")), installer.installed)
        assertEquals(UpdatePhase.Installing, u.state.value.phase)
    }

    @Test
    fun neverInstallsDuringACall() = runTest {
        val u = readyUpdater()
        u.setCallActive(true)
        u.install(foreground = true)
        runCurrent()
        assertTrue(installer.installed.isEmpty())
        assertEquals(UpdatePhase.Ready, u.state.value.phase)
        assertFalse("no banner during a call", UpdateRules.bannerVisible(u.state.value))

        u.setCallActive(false)
        u.install(foreground = true)
        runCurrent()
        assertEquals(1, installer.installed.size)
    }

    @Test
    fun aWrongChecksumIsDeleted() = runTest {
        source.bytes = "PK\u0003\u0004 tampered with Link".toByteArray().copyOf(apkBytes.size)
        val u = readyUpdater()
        assertEquals(UpdatePhase.Failed(UpdateRules.HASH_MISMATCH), u.state.value.phase)
        assertTrue(dir.listFiles()!!.isEmpty())
        u.install(foreground = true)
        runCurrent()
        assertTrue(installer.installed.isEmpty())
    }

    @Test
    fun aWrongSizeIsDeleted() = runTest {
        source.bytes = apkBytes + byteArrayOf(1)
        val u = readyUpdater()
        assertEquals(UpdatePhase.Failed(UpdateRules.SIZE_MISMATCH), u.state.value.phase)
        assertTrue(dir.listFiles()!!.isEmpty())
    }

    @Test
    fun anotherSignerIsDeletedAndNotRetried() = runTest {
        installer.signerProblem = UpdateRules.SIGNER_MISMATCH
        val u = readyUpdater()
        assertEquals(UpdatePhase.Failed(UpdateRules.SIGNER_MISMATCH, canRetry = false), u.state.value.phase)
        assertTrue(dir.listFiles()!!.isEmpty())
    }

    @Test
    fun withoutTheUnknownAppsPermissionItAsksFirst() = runTest {
        installer.allowed = false
        val u = readyUpdater()
        u.install(foreground = true)
        runCurrent()
        assertEquals(UpdatePhase.NeedsPermission, u.state.value.phase)
        assertTrue(installer.installed.isEmpty())
        // Back from Settings with the permission on.
        installer.allowed = true
        u.install(foreground = true)
        runCurrent()
        assertEquals(1, installer.installed.size)
    }

    @Test
    fun aCancelledInstallCanBeRetriedWithoutDownloadingAgain() = runTest {
        val u = readyUpdater()
        u.install(foreground = true)
        runCurrent()
        u.onInstallStatus(InstallStatus.Aborted)
        assertTrue(u.state.value.phase is UpdatePhase.Failed)
        u.retry()
        runCurrent()
        assertEquals(UpdatePhase.Ready, u.state.value.phase)
        assertEquals(1, source.downloads)
    }

    @Test
    fun cancelStopsAndForgetsTheDownload() = runTest {
        val u = readyUpdater()
        u.cancel()
        runCurrent()
        assertEquals(UpdatePhase.Idle, u.state.value.phase)
        assertFalse(u.state.value.dialogOpen)
        assertTrue(dir.listFiles()!!.isEmpty())
    }

    @Test
    fun startRemovesDownloadsThatAreInstalledNow() = runTest {
        File(dir, "link-41.apk").writeBytes(apkBytes)
        File(dir, "link-40.apk.part").writeBytes(apkBytes)
        File(dir, "stray.tmp").writeBytes(apkBytes)
        File(dir, "link-57.apk").writeBytes(apkBytes)
        val u = updater(installedCode = 41)
        u.start(foreground = { false })
        runCurrent()
        assertEquals(listOf("link-57.apk"), dir.listFiles()!!.map { it.name })
    }

    private companion object {
        const val BASE = 1_796_932_800_000L
        const val HOUR = 60 * 60 * 1000L
    }
}
