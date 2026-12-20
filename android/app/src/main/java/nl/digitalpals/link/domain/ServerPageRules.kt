package nl.digitalpals.link.domain

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.Backup
import nl.digitalpals.link.api.BackupsResponse
import nl.digitalpals.link.api.Release
import nl.digitalpals.link.api.ReleasesResponse
import nl.digitalpals.link.api.RestartTarget
import nl.digitalpals.link.api.StatusResponse
import nl.digitalpals.link.domain.StatusRules.Tone

/**
 * Link › Server's App releases, Backups and Maintenance (contract 4.17): what is published
 * against what runs, the backups Proxmox reported, and the restart flow's words and its
 * “has it come back?” rule. Pure and unit tested.
 */
object ServerPageRules {
    // ---- App releases --------------------------------------------------------------------------

    const val RELEASES_TITLE = "App releases"
    const val UPDATE_WAITING = "Update waiting"
    const val NOTHING_PUBLISHED = "Nothing published"
    const val TESTFLIGHT = "The iPhone updates through TestFlight, so Link publishes no iPhone release."
    const val RELEASES_HOW =
        "Phones update themselves when Link publishes a newer release. The Pixel's Gateway updates when it's idle, or from Remote control on the Gateway page."

    /** One phone or the Pixel, with the version it runs and whether a newer release waits for it. */
    data class Runner(val name: String, val version: String, val waiting: Boolean)

    /** One app's card: what is published, and who runs which version. */
    data class AppCard(val title: String, val published: String, val detail: String?, val runners: List<Runner>, val note: String?)

    /**
     * The cards for Android, iPhone (only with an iPhone on Link) and the Gateway. [self] is this
     * phone's own version; the other phones and the Pixel come from [status] (null before it is read).
     */
    fun releaseCards(r: ReleasesResponse, status: StatusResponse?, self: String, now: Instant, zone: ZoneId): List<AppCard> {
        val today = LocalDate.ofInstant(now, zone)
        val phones = status?.phones.orEmpty()
        val android = listOf(Runner("This phone", self, Versions.older(self, r.android?.versionName))) +
            phones.filter { it.platform == ANDROID && !it.thisDevice }
                .map { Runner(it.name, it.appVersion, Versions.older(it.appVersion, r.android?.versionName)) }
        val iphones = phones.filter { it.platform == IOS }.map { Runner(it.name, it.appVersion, false) }
        val pixel = status?.gateway?.takeIf { it.state == "paired" || it.state == "legacy_trial" }
        val gatewayRunners = listOfNotNull(
            pixel?.let { Runner("Pixel", it.appVersion ?: "Not reported", Versions.older(it.appVersion, r.gateway?.versionName)) },
        )
        return listOfNotNull(
            AppCard("Link for Android", published(r.android), detail(r.android, today, zone), android, null),
            if (iphones.isEmpty()) null else AppCard("Link for iPhone", "TestFlight", null, iphones, TESTFLIGHT),
            AppCard("Link Gateway", published(r.gateway), detail(r.gateway, today, zone), gatewayRunners, if (pixel == null) "No Pixel is paired." else null),
        )
    }

    /** The Server page's row line: “Update waiting: Pixel” when something runs older, else the versions. */
    fun releasesLine(r: ReleasesResponse?, status: StatusResponse?, self: String): String {
        val phones = status?.phones.orEmpty()
        val waiting = buildList {
            if (r == null) return@buildList
            if (Versions.older(self, r.android?.versionName)) add("this phone")
            phones.filter { it.platform == ANDROID && !it.thisDevice && Versions.older(it.appVersion, r.android?.versionName) }.forEach { add(it.name) }
            if (Versions.older(status?.gateway?.appVersion, r.gateway?.versionName)) add("the Pixel")
        }
        if (waiting.isNotEmpty()) return "$UPDATE_WAITING: ${waiting.joinToString(", ")}"
        val iphone = phones.filter { it.platform == IOS }.map { it.appVersion.substringBefore(" (") }.maxWithOrNull { a, b -> Versions.compare(a, b) }
        return listOfNotNull(
            "Android ${r?.android?.versionName ?: self}",
            iphone?.let { "iPhone $it" },
            (r?.gateway?.versionName ?: status?.gateway?.appVersion)?.let { "Gateway $it" },
        ).joinToString(" · ")
    }

    /** Whether [releasesLine] reports a waiting update (the row then shows in amber). */
    fun updateWaiting(r: ReleasesResponse?, status: StatusResponse?, self: String): Boolean =
        releasesLine(r, status, self).startsWith(UPDATE_WAITING)

    private fun published(r: Release?): String = r?.let { "${it.versionName} (${it.versionCode})" } ?: NOTHING_PUBLISHED

    private fun detail(r: Release?, today: LocalDate, zone: ZoneId): String? {
        r ?: return null
        val at = Timestamps.parse(r.publishedAt)?.let { "Published ${People.dayTimeInline(it, zone, today)}" }
        return listOfNotNull(at, size(r.sizeBytes)).joinToString(" · ")
    }

    private const val ANDROID = "android"
    private const val IOS = "ios"

    // ---- Backups -------------------------------------------------------------------------------

    const val BACKUPS_TITLE = "Backups"
    const val NO_BACKUP = "No backup recorded yet"
    const val NO_BACKUP_BODY =
        "Link can't see Proxmox's backups itself. A hook installed once on the Proxmox node tells it about each backup of the container " +
            "(runbook, “Record backups in Link”). Until then, backups may still run: Link just hasn't heard of one."
    const val RECENT = "Recent"
    const val BACKUPS_HOW = "Proxmox backs up the whole container: settings, history, texts and the call service. Link keeps the last 10."

    /** The Server page's row line: “Last one today at 03:02”, or [NO_BACKUP]. */
    fun backupsLine(b: BackupsResponse?, now: Instant, zone: ZoneId): String {
        b ?: return "Proxmox backups of the container"
        val last = b.last ?: return if (b.recent.any { it.outcome == Backup.FAILED }) "The last backup failed" else NO_BACKUP
        val at = Timestamps.parse(last.at) ?: return "Last one recorded"
        val newest = b.recent.firstOrNull()
        if (newest != null && newest.outcome == Backup.FAILED && newest.at > last.at) return "The last backup failed"
        return "Last one ${dayAt(at, now, zone)}"
    }

    /** The row's tone: amber when the newest backup failed or the last good one is over two days old. */
    fun backupsTone(b: BackupsResponse?, now: Instant): Tone {
        b ?: return Tone.NONE
        val newest = b.recent.firstOrNull()
        if (newest?.outcome == Backup.FAILED) return Tone.WARN
        val last = b.last?.let { Timestamps.parse(it.at) } ?: return Tone.NONE
        return if (Duration.between(last, now) > STALE) Tone.WARN else Tone.GOOD
    }

    private val STALE: Duration = Duration.ofHours(48)

    /** The big card on the Backups page: “Today at 03:02” and “2.1 GB · took 1 min 34 s”. */
    data class Last(val title: String, val line: String, val tone: Tone)

    fun last(b: BackupsResponse, now: Instant, zone: ZoneId): Last? {
        val last = b.last ?: return null
        val at = Timestamps.parse(last.at)
        val title = at?.let { dayAt(it, now, zone).replaceFirstChar { c -> c.uppercaseChar() } } ?: "Recorded"
        val stale = at != null && Duration.between(at, now) > STALE
        val line = listOfNotNull(last.sizeBytes?.let(::size), last.durationS?.let { "took ${took(it)}" }).joinToString(" · ")
            .replaceFirstChar { it.uppercaseChar() }
        return Last(title, if (stale) listOf("Over two days ago", line).filter { it.isNotEmpty() }.joinToString(" · ") else line.ifEmpty { "Backup made" }, if (stale) Tone.WARN else Tone.GOOD)
    }

    /** One backup in the recent list: “Today 03:02” and “2.1 GB · 1 min 34 s” or “Failed”. */
    data class BackupRow(val title: String, val line: String, val ok: Boolean)

    fun backupRow(b: Backup, now: Instant, zone: ZoneId): BackupRow {
        val today = LocalDate.ofInstant(now, zone)
        val title = Timestamps.parse(b.at)?.let { People.dayTime(it, zone, today) } ?: b.at
        val ok = b.outcome == Backup.OK
        val line = if (!ok) {
            "Failed: see the Proxmox task log"
        } else {
            listOfNotNull(b.sizeBytes?.let(::size), b.durationS?.let(::took)).joinToString(" · ").ifEmpty { "Backup made" }
        }
        return BackupRow(title, line, ok)
    }

    /** “today at 03:02”, “yesterday at 03:01”, “Monday at 03:02”, “1 Dec at 03:02”. */
    private fun dayAt(at: Instant, now: Instant, zone: ZoneId): String {
        val today = LocalDate.ofInstant(now, zone)
        val day = RecentsRules.dayLabel(LocalDate.ofEpochDay(Timestamps.epochDay(at, zone)), today)
        val word = if (day == "Today" || day == "Yesterday") day.lowercase(Locale.ENGLISH) else day
        return "$word at ${Timestamps.hhmm(at, zone)}"
    }

    /** “2.1 GB”, “480 MB”: decimal, as Android shows sizes. */
    fun size(bytes: Long): String = when {
        bytes >= 1_000_000_000 -> String.format(Locale.ENGLISH, "%.1f GB", bytes / 1e9)
        bytes >= 1_000_000 -> "${(bytes + 500_000) / 1_000_000} MB"
        else -> "${(bytes + 500) / 1_000} KB"
    }

    /** “45 s”, “1 min 34 s”, “1 h 02 min”. */
    fun took(s: Int): String = when {
        s < 60 -> "$s s"
        s < 3600 -> if (s % 60 == 0) "${s / 60} min" else "${s / 60} min ${s % 60} s"
        else -> String.format(Locale.ENGLISH, "%d h %02d min", s / 3600, (s % 3600) / 60)
    }

    // ---- Maintenance ---------------------------------------------------------------------------

    const val MAINTENANCE = "Maintenance"
    const val MAINTENANCE_NOTE = "Needs your fingerprint, at home or over Tailscale."
    const val ONLY_IDLE = "Only while no call is running."
    const val PROMPT_TITLE = "Restart Link"
    const val PROMPT_SUBTITLE = "Confirm it's you to restart part of Link"
    const val NO_SCREEN_LOCK = "Set a screen lock to restart Link: it asks for your fingerprint, face or screen lock first."
    const val CANT_REACH = "Can't reach Link."

    fun button(target: String): String = if (target == RestartTarget.ASTERISK) "Restart Asterisk" else "Restart call service"

    data class Confirm(val title: String, val body: String, val action: String)

    fun confirm(target: String): Confirm = if (target == RestartTarget.ASTERISK) {
        Confirm(
            "Restart Asterisk?",
            "Asterisk, Link's phone system, restarts. For about 10 seconds no call can come in or go out; texts aren't affected. Nothing in Link's settings changes.",
            "Restart Asterisk",
        )
    } else {
        Confirm(
            "Restart the call service?",
            "The call service stops and starts again within a few seconds. The phones reconnect by themselves; a call or text in that moment waits. Nothing in Link's settings changes.",
            "Restart",
        )
    }

    fun restarting(target: String): String = if (target == RestartTarget.ASTERISK) "Restarting Asterisk…" else "Restarting the call service…"

    fun restarted(target: String): String = if (target == RestartTarget.ASTERISK) "Asterisk restarted" else "The call service restarted"

    fun slow(target: String): String =
        "${if (target == RestartTarget.ASTERISK) "Asterisk" else "The call service"} hasn't come back after 3 minutes. Check Link › Status."

    /** What a refused restart says. */
    fun refusal(e: Throwable): String {
        val api = e as? ApiException ?: return CANT_REACH
        return when (api.code) {
            "calls_active" -> "$ONLY_IDLE Try again when the call has ended."
            "restart_too_soon" -> api.retryAfterS?.let { "One restart a minute: try again in ${it.coerceAtLeast(1)} s." } ?: "One restart a minute: try again shortly."
            "device_disabled" -> "This phone is paused on Link."
            "rate_limited" -> "Too many tries. Wait a moment."
            else -> if (api.httpStatus == 404) "This Link server can't restart from the app yet." else "Link couldn't restart that."
        }
    }

    /**
     * A restart Link accepted, watched through GET /v1/status: [startedAt] is the call service's
     * start before it, [ariDown] whether a status since showed Asterisk disconnected.
     */
    data class Watch(val target: String, val since: Instant, val startedAt: String?, val ariDown: Boolean = false)

    /** Fold a fresh status into [w]: remembers seeing Asterisk disconnected. */
    fun observe(w: Watch, status: StatusResponse): Watch = if (!status.server.ariConnected) w.copy(ariDown = true) else w

    /**
     * Whether the restart is over: the call service reports a new `started_at`; Asterisk is
     * connected again after the status showed it down, or 20 s after the request (a restart that
     * fell between two polls of 5 s).
     */
    fun done(w: Watch, status: StatusResponse?, now: Instant): Boolean {
        status ?: return false
        return when (w.target) {
            RestartTarget.ASTERISK -> status.server.ariConnected && (w.ariDown || Duration.between(w.since, now) >= ASTERISK_QUIET)
            else -> w.startedAt != null && status.server.startedAt != w.startedAt ||
                w.startedAt == null && Duration.between(w.since, now) >= ASTERISK_QUIET
        }
    }

    /** No sign of it after 3 minutes: the page stops saying “Restarting…” and says so. */
    fun overdue(w: Watch, now: Instant): Boolean = Duration.between(w.since, now) >= OVERDUE

    private val ASTERISK_QUIET: Duration = Duration.ofSeconds(20)
    private val OVERDUE: Duration = Duration.ofMinutes(3)
}
