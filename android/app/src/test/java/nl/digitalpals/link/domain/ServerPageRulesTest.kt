package nl.digitalpals.link.domain

import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.Backup
import nl.digitalpals.link.api.BackupsResponse
import nl.digitalpals.link.api.LinkJson
import nl.digitalpals.link.api.Release
import nl.digitalpals.link.api.ReleasesResponse
import nl.digitalpals.link.api.RestartTarget
import nl.digitalpals.link.api.StatusResponse
import nl.digitalpals.link.domain.ServerPageRules.Runner
import nl.digitalpals.link.domain.ServerPageRules.Watch
import nl.digitalpals.link.domain.StatusRules.Tone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Link › Server's App releases, Backups and Maintenance (contract 4.17). */
class ServerPageRulesTest {
    private val zone = ZoneId.of("Europe/Amsterdam")
    private val now = Instant.parse("2026-12-15T10:00:00Z")

    private val releases = LinkJson.decodeFromString(ReleasesResponse.serializer(), RepoFiles.fixture("releases_response.json"))
    private val backups = LinkJson.decodeFromString(BackupsResponse.serializer(), RepoFiles.fixture("backups_response.json"))
    private val status = LinkJson.decodeFromString(StatusResponse.serializer(), RepoFiles.fixture("status_response.json"))

    private val gatewayRelease = Release("0.13.5", 135, "2026-12-14T20:00:00Z", 9_400_000)

    @Test
    fun versionsCompareByTheirParts() {
        assertTrue(Versions.older("0.13.4", "0.13.5"))
        assertTrue(Versions.older("0.9.4", "0.13.0"))
        assertTrue(Versions.older("0.13.0 (13)", "0.13.1"))
        assertFalse(Versions.older("0.13", "0.13.0"))
        assertFalse(Versions.older("0.14.0-beta", "0.13.9"))
        assertFalse(Versions.older(null, "0.13.0"))
        assertFalse(Versions.older("dev", "0.13.0"))
        assertEquals(listOf(0, 13, 4), Versions.parts("0.13.4-rc1"))
    }

    @Test
    fun releasesShowPublishedAgainstRunning() {
        val withGateway = releases.copy(gateway = gatewayRelease)
        val cards = ServerPageRules.releaseCards(withGateway, status, self = "0.3.0", now = now, zone = zone)
        assertEquals(listOf("Link for Android", "Link for iPhone", "Link Gateway"), cards.map { it.title })
        val android = cards[0]
        assertEquals("0.3.0 (57)", android.published)
        assertEquals("Published Thursday 22:04 · 48 MB", android.detail)
        // This phone is shown once, by its own version, not by the status's “this device”.
        assertEquals(listOf(Runner("This phone", "0.3.0", false)), android.runners)
        assertEquals(ServerPageRules.TESTFLIGHT, cards[1].note)
        assertEquals(listOf(Runner("iPhone Duo", "0.1.0 (1)", false)), cards[1].runners)
        assertEquals(listOf(Runner("Pixel", "0.13.4", true)), cards[2].runners)
    }

    @Test
    fun nothingPublishedIsSaid() {
        val cards = ServerPageRules.releaseCards(releases, null, self = "0.2.9", now = now, zone = zone)
        assertEquals(listOf("Link for Android", "Link Gateway"), cards.map { it.title })
        assertTrue(cards[0].runners.single().waiting)
        assertEquals(ServerPageRules.NOTHING_PUBLISHED, cards[1].published)
        assertNull(cards[1].detail)
        assertEquals("No Pixel is paired.", cards[1].note)
    }

    @Test
    fun theServerRowSaysWhoWaits() {
        assertEquals("Android 0.3.0 · iPhone 0.1.0 · Gateway 0.13.4", ServerPageRules.releasesLine(releases, status, "0.3.0"))
        assertEquals("Update waiting: the Pixel", ServerPageRules.releasesLine(releases.copy(gateway = gatewayRelease), status, "0.3.0"))
        assertEquals("Update waiting: this phone, the Pixel", ServerPageRules.releasesLine(releases.copy(gateway = gatewayRelease), status, "0.2.0"))
        assertTrue(ServerPageRules.updateWaiting(releases, status, "0.2.0"))
        assertFalse(ServerPageRules.updateWaiting(null, status, "0.2.0"))
    }

    @Test
    fun backupsSayWhenTheLastOneRan() {
        assertEquals("Last one today at 04:02", ServerPageRules.backupsLine(backups, now, zone))
        assertEquals(Tone.GOOD, ServerPageRules.backupsTone(backups, now))
        val last = ServerPageRules.last(backups, now, zone)!!
        assertEquals("Today at 04:02", last.title)
        assertEquals("2.1 GB · took 1 min 34 s", last.line)
        val rows = backups.recent.map { ServerPageRules.backupRow(it, now, zone) }
        assertEquals(listOf("Today 04:02", "Yesterday 04:01", "Sunday 04:02"), rows.map { it.title })
        assertEquals(listOf(true, false, true), rows.map { it.ok })
        assertEquals("2.1 GB · 1 min 34 s", rows[0].line)
    }

    @Test
    fun noBackupYetPointsAtTheHook() {
        assertEquals(ServerPageRules.NO_BACKUP, ServerPageRules.backupsLine(BackupsResponse(), now, zone))
        assertTrue(ServerPageRules.NO_BACKUP_BODY.contains("Record backups in Link"))
        assertNull(ServerPageRules.last(BackupsResponse(), now, zone))
        assertEquals(Tone.NONE, ServerPageRules.backupsTone(BackupsResponse(), now))
    }

    @Test
    fun aFailedOrOldBackupIsAmber() {
        val failedNewest = backups.copy(recent = listOf(Backup("2026-12-16T03:00:00Z", Backup.FAILED)) + backups.recent)
        assertEquals("The last backup failed", ServerPageRules.backupsLine(failedNewest, now, zone))
        assertEquals(Tone.WARN, ServerPageRules.backupsTone(failedNewest, now))
        val later = Instant.parse("2026-12-18T10:00:00Z")
        assertEquals(Tone.WARN, ServerPageRules.backupsTone(backups, later))
        assertEquals("Over two days ago · 2.1 GB · took 1 min 34 s", ServerPageRules.last(backups, later, zone)!!.line)
    }

    @Test
    fun sizesAndLengths() {
        assertEquals("2.1 GB", ServerPageRules.size(2_147_483_648))
        assertEquals("48 MB", ServerPageRules.size(48_213_504))
        assertEquals("45 s", ServerPageRules.took(45))
        assertEquals("2 min", ServerPageRules.took(120))
        assertEquals("1 h 02 min", ServerPageRules.took(3720))
    }

    @Test
    fun restartRefusalsInPlainWords() {
        val busy = LinkJson.decodeFromString(nl.digitalpals.link.api.ErrorResponse.serializer(), RepoFiles.fixture("error_restart_too_soon.json"))
        assertEquals("One restart a minute: try again in 38 s.", ServerPageRules.refusal(ApiException(429, busy.error.code, retryAfterS = busy.error.retryAfterS)))
        assertEquals("Only while no call is running. Try again when the call has ended.", ServerPageRules.refusal(ApiException(409, "calls_active")))
        assertEquals(ServerPageRules.CANT_REACH, ServerPageRules.refusal(IOException("down")))
        assertEquals("This Link server can't restart from the app yet.", ServerPageRules.refusal(ApiException(404, "not_found")))
        assertEquals("Link couldn't restart that.", ServerPageRules.refusal(ApiException(500, "internal")))
    }

    @Test
    fun theConfirmSaysWhatGoesDown() {
        assertEquals("Restart the call service?", ServerPageRules.confirm(RestartTarget.CALLSVC).title)
        assertEquals("Restart Asterisk?", ServerPageRules.confirm(RestartTarget.ASTERISK).title)
        assertEquals("Restart call service", ServerPageRules.button(RestartTarget.CALLSVC))
        assertEquals("Restarting Asterisk…", ServerPageRules.restarting(RestartTarget.ASTERISK))
    }

    @Test
    fun theCallServiceIsBackWithANewStart() {
        val since = Instant.parse("2033-05-18T03:00:00Z")
        val w = Watch(RestartTarget.CALLSVC, since, startedAt = status.server.startedAt)
        assertFalse(ServerPageRules.done(w, status, since.plusSeconds(5)))
        assertFalse(ServerPageRules.done(w, null, since.plusSeconds(5)))
        val restarted = status.copy(server = status.server.copy(startedAt = "2033-05-18T03:00:03Z"))
        assertTrue(ServerPageRules.done(w, restarted, since.plusSeconds(5)))
        assertFalse(ServerPageRules.overdue(w, since.plusSeconds(170)))
        assertTrue(ServerPageRules.overdue(w, since.plusSeconds(180)))
    }

    @Test
    fun asteriskIsBackWhenAriReconnects() {
        val since = Instant.parse("2033-05-18T03:00:00Z")
        var w = Watch(RestartTarget.ASTERISK, since, startedAt = status.server.startedAt)
        val down = status.copy(server = status.server.copy(ariConnected = false))
        // Still connected right after the request: Asterisk hasn't gone down yet.
        assertFalse(ServerPageRules.done(w, status, since.plusSeconds(5)))
        w = ServerPageRules.observe(w, down)
        assertTrue(w.ariDown)
        assertFalse(ServerPageRules.done(w, down, since.plusSeconds(10)))
        assertTrue(ServerPageRules.done(w, status, since.plusSeconds(15)))
        // A restart that fell between two polls: connected 20 s later counts.
        assertTrue(ServerPageRules.done(Watch(RestartTarget.ASTERISK, since, null), status, since.plusSeconds(20)))
    }
}
