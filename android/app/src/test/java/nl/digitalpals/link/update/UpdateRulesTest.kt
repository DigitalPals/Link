package nl.digitalpals.link.update

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.api.AndroidAppRelease
import nl.digitalpals.link.api.LinkJson
import nl.digitalpals.link.domain.CallPhase
import nl.digitalpals.link.ui.UiFixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateRulesTest {
    private val fixture: AndroidAppRelease =
        LinkJson.decodeFromString(AndroidAppRelease.serializer(), RepoFiles.fixture("app_android_response.json"))

    @Test
    fun theFixtureDecodes() {
        assertEquals(57L, fixture.versionCode)
        assertEquals("0.3.0", fixture.versionName)
        assertEquals(48_213_504L, fixture.sizeBytes)
        assertEquals(64, fixture.sha256.length)
        assertTrue(fixture.releaseNotes.contains('\n'))
        assertEquals("/v1/app/android/apk", fixture.downloadPath)
    }

    @Test
    fun anUpdateIsAHigherVersionCode() {
        assertTrue(UpdateRules.isNewer(fixture, 56))
        assertFalse(UpdateRules.isNewer(fixture, 57))
        assertFalse(UpdateRules.isNewer(fixture, 58))
        assertFalse(UpdateRules.isNewer(null, 1))
    }

    @Test
    fun checksAreThrottled() {
        val h = 60 * 60 * 1000L
        assertTrue(UpdateRules.checkDue(null, 10 * h))
        assertFalse(UpdateRules.checkDue(10 * h, 10 * h + 5 * h))
        assertTrue(UpdateRules.checkDue(10 * h, 16 * h))
        // The clock went back: check rather than wait.
        assertTrue(UpdateRules.checkDue(10 * h, 9 * h))
        // At start the gap is 15 minutes.
        assertFalse(UpdateRules.checkDue(10 * h, 10 * h + 10 * 60_000, UpdateRules.START_GAP_MS))
        assertTrue(UpdateRules.checkDue(10 * h, 10 * h + 15 * 60_000, UpdateRules.START_GAP_MS))
    }

    @Test
    fun anyCallThatIsNotOverBlocksTheUpdater() {
        assertFalse(UpdateRules.callActive(null))
        assertTrue(UpdateRules.callActive(UiFixtures.ringing()))
        assertTrue(UpdateRules.callActive(UiFixtures.CALLING))
        assertTrue(UpdateRules.callActive(UiFixtures.CONNECTED))
        assertTrue(UpdateRules.callActive(UiFixtures.CONNECTED.copy(phase = CallPhase.ANSWERING)))
        assertFalse(UpdateRules.callActive(UiFixtures.ENDED))

        assertTrue(UpdateRules.mayInterrupt(callActive = false, foreground = true))
        assertFalse(UpdateRules.mayInterrupt(callActive = true, foreground = true))
        assertFalse(UpdateRules.mayInterrupt(callActive = false, foreground = false))
        assertFalse(UpdateRules.mayInterrupt(callActive = true, foreground = false))
    }

    @Test
    fun theBannerHidesDuringCallsAndOnceDismissed() {
        val s = UpdateState(installedName = "0.2.0", installedCode = 41, available = fixture)
        assertTrue(UpdateRules.bannerVisible(s))
        assertFalse(UpdateRules.bannerVisible(s.copy(callActive = true)))
        assertFalse(UpdateRules.bannerVisible(s.copy(dismissedCode = 57)))
        assertTrue(UpdateRules.bannerVisible(s.copy(dismissedCode = 56)))
        assertFalse(UpdateRules.bannerVisible(s.copy(available = null)))
    }

    private fun tempApk(bytes: ByteArray): File = Files.createTempFile("link", ".apk").toFile().apply {
        writeBytes(bytes)
        deleteOnExit()
    }

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun theDownloadMustMatchSizeAndSha256() {
        val bytes = "PK\u0003\u0004 a release".toByteArray()
        val release = fixture.copy(sizeBytes = bytes.size.toLong(), sha256 = sha(bytes))
        val f = tempApk(bytes)
        assertNull(UpdateRules.verifyDownload(f, release))
        assertNull(UpdateRules.verifyDownload(f, release.copy(sha256 = release.sha256.uppercase())))
        assertEquals(UpdateRules.SIZE_MISMATCH, UpdateRules.verifyDownload(f, release.copy(sizeBytes = bytes.size + 1L)))
        val flipped = bytes.copyOf().also { it[it.size - 1] = 'X'.code.toByte() }
        assertEquals(UpdateRules.HASH_MISMATCH, UpdateRules.verifyDownload(tempApk(flipped), release))
        assertEquals("The download is missing.", UpdateRules.verifyDownload(File(f.path + ".gone"), release))
    }

    @Test
    fun theSignerMustBeTheInstalledOne() {
        val a = "a".repeat(64)
        val b = "b".repeat(64)
        assertTrue(UpdateRules.signersMatch(setOf(a), setOf(a), setOf(a)))
        assertFalse(UpdateRules.signersMatch(setOf(a), setOf(b), setOf(b)))
        // Key rotation: the new signer's history holds the installed one.
        assertTrue(UpdateRules.signersMatch(setOf(a), setOf(b), setOf(a, b)))
        assertFalse(UpdateRules.signersMatch(emptySet(), setOf(a), setOf(a)))
        assertFalse(UpdateRules.signersMatch(setOf(a), emptySet(), emptySet()))
        assertFalse(UpdateRules.signersMatch(setOf(a, b), setOf(a), setOf(a)))
    }

    @Test
    fun sizesAreShort() {
        assertEquals("48 MB", UpdateRules.sizeText(48_213_504))
        assertEquals("900 KB", UpdateRules.sizeText(900_000))
    }

    @Test
    fun settingsRowTexts() {
        val zone = UiFixtures.ZONE
        val today = UiFixtures.TODAY
        val base = UpdateState(installedName = "0.2.0", installedCode = 41)
        fun text(s: UpdateState) = UpdateText.settingsSubtitle(s, zone, today)
        assertEquals("Version 0.2.0 (41)", text(base))
        assertEquals("Version 0.2.0 (41) · debug build: checks only from here", text(base.copy(autoChecks = false)))
        assertEquals("Version 0.2.0 (41) · checking…", text(base.copy(checking = true)))
        assertEquals("Version 0.2.0 (41) · couldn't reach the Link server", text(base.copy(checkFailed = true)))
        // 2026-12-10T20:02:00Z is 21:02 in Amsterdam.
        assertEquals("Version 0.2.0 (41) · up to date, checked at 21:02", text(base.copy(lastCheckedMs = UiFixtures.T0 + 120_000)))
        assertEquals("Version 0.2.0 (41) · up to date, checked on 8 Dec", text(base.copy(lastCheckedMs = UiFixtures.T0 - 2 * 86_400_000L)))
        val avail = base.copy(available = fixture)
        assertEquals("0.3.0 is available · you have 0.2.0 (41)", text(avail))
        assertEquals("Downloading 0.3.0 · 50%", text(avail.copy(phase = UpdatePhase.Downloading(50, 100))))
        assertEquals("0.3.0 is ready to install", text(avail.copy(phase = UpdatePhase.Ready)))
        assertEquals("Updating to 0.3.0 failed", text(avail.copy(phase = UpdatePhase.Failed("x"))))
    }
}
