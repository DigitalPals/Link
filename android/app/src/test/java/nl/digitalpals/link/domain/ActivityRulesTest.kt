package nl.digitalpals.link.domain

import java.time.Instant
import java.time.ZoneId
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.api.ActivityEvent
import nl.digitalpals.link.api.ActivityResponse
import nl.digitalpals.link.api.GatewayCommand
import nl.digitalpals.link.api.LinkJson
import nl.digitalpals.link.api.RestartTarget
import nl.digitalpals.link.domain.ActivityRules.Icon
import nl.digitalpals.link.domain.StatusRules.Tone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The activity log's sentences (contract 4.17), for every kind the call service writes. */
class ActivityRulesTest {
    private val zone = ZoneId.of("Europe/Amsterdam")
    private val now = Instant.parse("2026-12-15T10:00:00Z")

    private val fixture = LinkJson.decodeFromString(ActivityResponse.serializer(), RepoFiles.fixture("activity_response.json"))

    private fun event(kind: String, id: String = "1", at: String = "2026-12-15T09:00:00Z", by: String? = null, phone: String? = null, issue: String? = null, version: String? = null, target: String? = null, outcome: String? = null, command: String? = null) =
        ActivityEvent(id = id, at = at, kind = kind, by = by, phone = phone, issue = issue, version = version, target = target, outcome = outcome, command = command)

    /** contract.AllActivityKinds, read from the Go source: the names in the list, then their values. */
    private fun goKinds(): List<String> {
        val src = RepoFiles.text("server/callsvc/contract/activity.go")
        val values = Regex("""(Activity\w+)\s+ActivityKind = "([a-z_]+)"""").findAll(src).associate { it.groupValues[1] to it.groupValues[2] }
        val list = src.substringAfter("var AllActivityKinds = []ActivityKind{").substringBefore("}")
        return Regex("""Activity\w+""").findAll(list).map { values.getValue(it.value) }.toList()
    }

    @Test
    fun knowsEveryKindTheServerWrites() {
        assertEquals(goKinds(), ActivityEvent.KINDS)
    }

    /** Typical fields per kind, as activityFields in activity.go allows them. */
    private fun sample(kind: String): ActivityEvent = when (kind) {
        ActivityEvent.LINE_DOWN, ActivityEvent.LINE_RESTORED -> event(kind, issue = LineAlerts.GATEWAY_NO_SERVICE)
        ActivityEvent.PHONE_ADDED, ActivityEvent.PHONE_REMOVED, ActivityEvent.PHONE_DISABLED, ActivityEvent.PHONE_ENABLED, ActivityEvent.PHONE_RENAMED ->
            event(kind, phone = "Work phone", by = "iPhone")
        ActivityEvent.GATEWAY_UPDATED -> event(kind, version = "0.13.4")
        ActivityEvent.SERVER_STARTED -> event(kind, version = "0.31.0")
        ActivityEvent.SERVER_RESTART -> event(kind, target = RestartTarget.CALLSVC, by = "iPhone")
        ActivityEvent.BACKUP_OK -> event(kind, outcome = "ok")
        ActivityEvent.BACKUP_FAILED -> event(kind, outcome = "failed")
        ActivityEvent.GATEWAY_COMMAND -> event(kind, command = GatewayCommand.RESTART, outcome = GatewayCommand.OUTCOME_DONE)
        else -> event(kind, by = "iPhone")
    }

    @Test
    fun everyKindHasItsOwnSentenceAndIcon() {
        val kinds = goKinds()
        val sentences = kinds.map { kind ->
            val e = sample(kind)
            val s = ActivityRules.sentence(e)
            assertFalse("$kind falls back: $s", s.startsWith("Something") || s.contains("changed something"))
            assertNotEquals("$kind has no icon", Icon.OTHER, ActivityRules.icon(e))
            assertFalse("$kind: no digits beyond versions: $s", Regex("""\d{4,}""").containsMatchIn(s))
            s
        }
        assertEquals("one sentence per kind", kinds.size, sentences.toSet().size)
    }

    @Test
    fun aPhonesChangeStartsWithThePhone() {
        assertEquals("iPhone turned quiet hours on", ActivityRules.sentence(event(ActivityEvent.QUIET_HOURS_ON, by = "iPhone")))
        assertEquals("Quiet hours turned on", ActivityRules.sentence(event(ActivityEvent.QUIET_HOURS_ON)))
        assertEquals("This phone scheduled quiet hours", ActivityRules.sentence(event(ActivityEvent.QUIET_HOURS_SCHEDULED, by = "Galaxy Z Fold8"), "Galaxy Z Fold8"))
        assertEquals("iPhone changed the Pixel's charge limit", ActivityRules.sentence(event(ActivityEvent.BATTERY_CARE_CHANGED, by = "iPhone")))
        assertEquals("iPhone added Work phone", ActivityRules.sentence(sample(ActivityEvent.PHONE_ADDED)))
        assertEquals("Work phone was removed", ActivityRules.sentence(event(ActivityEvent.PHONE_REMOVED, phone = "Work phone")))
        assertEquals("iPhone renamed a phone to Work phone", ActivityRules.sentence(sample(ActivityEvent.PHONE_RENAMED)))
        assertEquals("Gateway updated to 0.13.4", ActivityRules.sentence(sample(ActivityEvent.GATEWAY_UPDATED)))
        assertEquals("Link server 0.31.0 started", ActivityRules.sentence(sample(ActivityEvent.SERVER_STARTED)))
        assertEquals("Backup made", ActivityRules.sentence(sample(ActivityEvent.BACKUP_OK)))
        assertEquals("Asterisk restarted", ActivityRules.sentence(event(ActivityEvent.SERVER_RESTART, target = RestartTarget.ASTERISK)))
    }

    @Test
    fun theFixtureReadsAsSentences() {
        val rows = ActivityRules.rows(fixture.events, selfName = "Galaxy Z Fold8", now = now, zone = zone)
        assertEquals(
            listOf(
                "This phone restarted Asterisk",
                "iPhone changed the assistant's settings",
                "This phone asked for a test call: answered",
                "Backup made",
                "The line was down for 2 min",
                "Gateway updated to 0.9.4",
                "Texts through the Pixel turned on",
                "This phone added iPhone",
                "Link server 0.31.0 started",
                "A call rang only on the Pixel",
            ),
            rows.map { it.text },
        )
        // The down event is folded into its return.
        assertFalse(rows.any { it.id == "207" })
        assertEquals("Today 10:41", rows[0].time)
        assertEquals("Yesterday 23:30", rows[4].time)
        assertEquals(Icon.RESTART, rows[0].icon)
        assertEquals(Icon.REMOTE, rows[2].icon)
        assertEquals(Tone.NONE, rows[2].tone)
        assertEquals(Icon.BACKUP, rows[3].icon)
        // A call that rang only on the Pixel stands out in amber.
        assertEquals("Yesterday 21:12", rows[9].time)
        assertEquals(Icon.MISSED_CALL, rows[9].icon)
        assertEquals(Tone.WARN, rows[9].tone)
    }

    @Test
    fun anotherPhoneSeesTheNameNotThisPhone() {
        val rows = ActivityRules.rows(fixture.events, selfName = "iPhone", now = now, zone = zone)
        assertEquals("Galaxy Z Fold8 restarted Asterisk", rows[0].text)
        assertEquals("This phone changed the assistant's settings", rows[1].text)
    }

    @Test
    fun aLineIssueThatCameBackIsOneRowWithItsLength() {
        val events = listOf(
            event(ActivityEvent.LINE_RESTORED, id = "5", at = "2026-12-15T09:05:00Z", issue = LineAlerts.GATEWAY_NO_SERVICE),
            event(ActivityEvent.LINE_DOWN, id = "4", at = "2026-12-15T09:00:00Z", issue = LineAlerts.GATEWAY_NO_SERVICE),
        )
        val rows = ActivityRules.rows(events, null, now, zone)
        assertEquals(1, rows.size)
        assertEquals("The Pixel had no service for 5 min", rows[0].text)
        assertEquals(Icon.SIGNAL, rows[0].icon)
        assertEquals(Tone.NONE, rows[0].tone)
    }

    @Test
    fun aLineIssueStillDownIsRed() {
        val rows = ActivityRules.rows(listOf(event(ActivityEvent.LINE_DOWN, issue = LineAlerts.SMS_UNAVAILABLE)), null, now, zone)
        assertEquals("Texts stopped working", rows.single().text)
        assertEquals(Tone.BAD, rows.single().tone)
        // trunk_unregistered keeps its wire name: it is the Pixel's connection to Link for calls.
        val pixel = ActivityRules.rows(listOf(event(ActivityEvent.LINE_DOWN, issue = LineAlerts.TRUNK_UNREGISTERED)), null, now, zone)
        assertEquals("The Pixel lost its connection to Link for calls", pixel.single().text)
    }

    @Test
    fun aReturnWithoutItsStartSaysItIsBack() {
        // Its down is older than the page: no length, and it stays green.
        val rows = ActivityRules.rows(listOf(event(ActivityEvent.LINE_RESTORED, issue = LineAlerts.ASTERISK_UNREACHABLE)), null, now, zone)
        assertEquals("Link reaches its phone system again", rows.single().text)
        assertEquals(Tone.GOOD, rows.single().tone)
    }

    @Test
    fun pairsOnlyTheSameIssueAndTheNearestDown() {
        val events = listOf(
            event(ActivityEvent.LINE_RESTORED, id = "9", at = "2026-12-15T09:30:00Z", issue = LineAlerts.TRUNK_UNREGISTERED),
            event(ActivityEvent.LINE_DOWN, id = "8", at = "2026-12-15T09:20:00Z", issue = LineAlerts.GATEWAY_NO_SERVICE),
            event(ActivityEvent.LINE_DOWN, id = "7", at = "2026-12-15T09:10:00Z", issue = LineAlerts.TRUNK_UNREGISTERED),
            event(ActivityEvent.LINE_RESTORED, id = "6", at = "2026-12-15T09:00:00Z", issue = LineAlerts.TRUNK_UNREGISTERED),
            event(ActivityEvent.LINE_DOWN, id = "5", at = "2026-12-15T08:00:00Z", issue = LineAlerts.TRUNK_UNREGISTERED),
        )
        val rows = ActivityRules.rows(events, null, now, zone)
        assertEquals(
            listOf("The line was down for 20 min", "The Pixel lost mobile service", "The line was down for 1 h 00 min"),
            rows.map { it.text },
        )
    }

    @Test
    fun gatewayCommandsSayWhatAndHow() {
        assertEquals(
            "iPhone asked for a Gateway restart: done",
            ActivityRules.sentence(event(ActivityEvent.GATEWAY_COMMAND, by = "iPhone", command = GatewayCommand.RESTART, outcome = GatewayCommand.OUTCOME_DONE)),
        )
        assertEquals(
            "Test call: answered",
            ActivityRules.sentence(event(ActivityEvent.GATEWAY_COMMAND, command = GatewayCommand.TEST_CALL, outcome = GatewayCommand.OUTCOME_ANSWERED)),
        )
        assertEquals(
            "This phone asked for a network reconnect: the Pixel was busy",
            ActivityRules.sentence(event(ActivityEvent.GATEWAY_COMMAND, by = "Fold", command = GatewayCommand.RECONNECT, outcome = GatewayCommand.OUTCOME_BUSY), "Fold"),
        )
        for (kind in GatewayCommand.KINDS) {
            for (outcome in GatewayCommand.OUTCOMES) {
                val e = event(ActivityEvent.GATEWAY_COMMAND, command = kind, outcome = outcome)
                assertTrue(ActivityRules.sentence(e).isNotBlank())
                assertEquals(if (GatewayRemoteRules.good(outcome)) Tone.NONE else Tone.WARN, ActivityRules.tone(e))
            }
        }
        // A newer server's command or outcome still reads.
        assertEquals("Command on the Pixel: finished", ActivityRules.sentence(event(ActivityEvent.GATEWAY_COMMAND, command = "wipe", outcome = "later")))
    }

    @Test
    fun aNewerServersKindStillReads() {
        assertEquals("Something changed on Link", ActivityRules.sentence(event("future_kind")))
        assertEquals("iPhone changed something on Link", ActivityRules.sentence(event("future_kind", by = "iPhone")))
        assertEquals(Icon.OTHER, ActivityRules.icon(event("future_kind")))
    }

    @Test
    fun failuresAreRed() {
        assertEquals(Tone.BAD, ActivityRules.tone(sample(ActivityEvent.BACKUP_FAILED)))
        assertEquals(Tone.NONE, ActivityRules.tone(sample(ActivityEvent.BACKUP_OK)))
    }
}
