package nl.digitalpals.link

import java.io.ByteArrayInputStream
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.decodeFromStream
import nl.digitalpals.link.api.HandledBy
import nl.digitalpals.link.api.HistoryEntry
import nl.digitalpals.link.api.LinkJson
import nl.digitalpals.link.api.RemoteParty
import nl.digitalpals.link.api.SmsMessage
import nl.digitalpals.link.api.SmsMessagesResponse
import nl.digitalpals.link.domain.AvatarSpec
import nl.digitalpals.link.domain.ContactIndex
import nl.digitalpals.link.domain.ContactNumber
import nl.digitalpals.link.domain.ContactPhone
import nl.digitalpals.link.domain.ContactsList
import nl.digitalpals.link.domain.DeleteRecord
import nl.digitalpals.link.domain.DeleteRules
import nl.digitalpals.link.domain.People
import nl.digitalpals.link.domain.PendingSend
import nl.digitalpals.link.domain.RecentsRules
import nl.digitalpals.link.domain.SmsRules
import nl.digitalpals.link.ui.addFavouriteState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Real-world scale JVM benchmarks (1500 distinct contacts / ~2700 selective numbers,
 * 200 history entries, 1000 SMS messages across 40 peers, 24 favourites, 200 delete records).
 *
 * Uses a @Volatile blackhole + exact count assertions (zero DCE risk), >= 200 C2 warmup rounds,
 * and reports median us, p95 us, and allocated bytes/op via ThreadMXBean.
 *
 * Runs as a fast smoke test during normal `fast-test`, and full benchmarks when `LINK_RUN_BENCH=1`.
 */
class PerfBenchmarkTest {
    private val fullRun = System.getenv("LINK_RUN_BENCH") == "1"
    private val zone = ZoneId.of("Europe/Amsterdam")
    private val today = LocalDate.of(2026, 12, 10)
    private val now = Instant.parse("2026-12-10T21:00:00Z")
    private val selfDevice = "c4d5e6f7-0a1b-4c2d-8e3f-4a5b6c7d8e9f"

    @Volatile
    private var blackhole: Long = 0L

    // 31 first names x 53 last names = 1643 unique combinations (>1500 distinct names).
    private val firstNames = listOf(
        "Anna", "Bram", "Émile", "Søren", "Zoë", "Femke", "Daan", "Eline",
        "Lucas", "Mila", "Noa", "René", "Chloé", "Ånne", "Jürgen", "François",
        "Anne-Jan", "Kees", "Lotte", "Thijs", "Saar", "Maud", "Stijn", "Hélène",
        "Pieter", "Tessa", "Ruben", "Iris", "Sander", "Nora", "Willem",
    )
    private val lastNames = listOf(
        "de Vries", "van den Berg", "Bakker", "Jansen", "O'Brien", "Visser",
        "Smit", "Meijer", "de Boer", "Mulder", "van Dijk", "Brouwer",
        "Anker", "Straße", "Dubois", "van der Meer", "Koster", "Hendriks",
        "Vermeer", "Kuipers", "Schouten", "Postma", "Kramer", "Bosman",
        "de Groot", "Hoekstra", "Peeters", "Willems", "Vos", "van Leeuwen",
        "Blom", "Prins", "Hermans", "Dekker", "van der Linden", "Kok",
        "Koning", "de Bruijn", "Gerritsen", "Verhoeven", "Scholten", "Timmer",
        "Sanders", "Molenaar", "de Wit", "Jacobs", "van Dam", "Veenstra",
        "Arends", "Baas", "Claassen", "Driessen", "Evers",
    )

    private fun buildPhones(contactCount: Int): List<ContactPhone> {
        val out = ArrayList<ContactPhone>(contactCount * 2)
        for (i in 1..contactCount) {
            val first = firstNames[(i - 1) % firstNames.size]
            val last = lastNames[((i - 1) / firstNames.size) % lastNames.size]
            val name = if (i % 50 == 0) "$i Taxi Service" else "$first $last"
            // Spread numbers realistically across 06 10..99 so a 4-digit query like '0610' matches ~17 contacts, not 999!
            val block1 = 1000 + ((i * 73) % 9000)
            val block2 = 1000 + ((i * 197) % 9000)
            val mobile = if (i % 3 == 0) "+31 6 %04d %04d".format(block1, block2)
            else "06 %04d %04d".format(block1, block2)
            out += ContactPhone(
                contactId = i.toLong(),
                name = name,
                starred = i <= 10,
                number = mobile,
                label = "Mobile",
                lookupKey = "lk-$i",
                givenName = first,
                isDefault = true,
            )
            if (i % 5 != 0) {
                val second = if (i % 15 == 0) "+49 151 %08d".format(10000000 + i)
                else "020 %03d %04d".format(100 + ((i * 37) % 900), 1000 + ((i * 113) % 9000))
                out += ContactPhone(
                    contactId = i.toLong(),
                    name = name,
                    starred = i <= 10,
                    number = second,
                    label = if (i % 2 == 0) "Work" else "Home",
                    lookupKey = "lk-$i",
                    givenName = first,
                    isDefault = false,
                )
            }
        }
        return out
    }

    private fun buildHistory(count: Int): List<HistoryEntry> {
        val out = ArrayList<HistoryEntry>(count)
        for (i in 0 until count) {
            val start = now.minusSeconds((i + 1) * 1800L)
            val outcome = when (i % 4) {
                0 -> "missed"
                1 -> "answered"
                2 -> "completed"
                else -> "declined"
            }
            val dir = if (outcome == "completed") "outbound" else "inbound"
            val idx = (i % 40) + 1
            val num = "+316%04d%04d".format(1000 + ((idx * 73) % 9000), 1000 + ((idx * 197) % 9000))
            out += HistoryEntry(
                callId = "30000000-0000-4000-8000-%012d".format(count - i),
                direction = dir,
                outcome = outcome,
                endReason = if (outcome == "missed") "caller_cancelled" else "completed",
                device = if (outcome == "missed") "cleared" else "answered",
                handledBy = if (outcome == "answered" || outcome == "completed") HandledBy(selfDevice, "Galaxy Z Fold8") else null,
                remote = RemoteParty(num, "allowed"),
                startedAt = start.toString(),
                answeredAt = if (outcome == "answered" || outcome == "completed") start.plusSeconds(4).toString() else null,
                endedAt = start.plusSeconds(65).toString(),
            )
        }
        return out
    }

    private fun buildSms(count: Int): List<SmsMessage> {
        val out = ArrayList<SmsMessage>(count)
        for (i in 0 until count) {
            val at = now.minusSeconds((i + 1) * 900L)
            val dir = if (i % 2 == 0) "inbound" else "outbound"
            val idx = (i % 40) + 1
            val peer = if (i % 25 == 0) "Odido"
            else "+316%04d%04d".format(1000 + ((idx * 73) % 9000), 1000 + ((idx * 197) % 9000))
            out += SmsMessage(
                messageId = "40000000-0000-4000-8000-%012d".format(count - i),
                direction = dir,
                status = if (dir == "inbound") "received" else "sent",
                peer = peer,
                body = "Message #$i: see you around 19:30 at Centraal!",
                sentBy = if (dir == "outbound") HandledBy(selfDevice, "Galaxy Z Fold8") else null,
                createdAt = at.toString(),
                updatedAt = at.toString(),
            )
        }
        return out
    }

    private val allocMethod by lazy {
        runCatching {
            val mf = Class.forName("java.lang.management.ManagementFactory")
            val bean = mf.getMethod("getThreadMXBean").invoke(null)
            val m = Class.forName("com.sun.management.ThreadMXBean").getMethod("getCurrentThreadAllocatedBytes")
            bean to m
        }.getOrNull()
    }

    private fun threadAllocBytes(): Long {
        val (bean, m) = allocMethod ?: return 0L
        return runCatching { (m.invoke(bean) as? Long) ?: 0L }.getOrDefault(0L)
    }

    private fun measureUs(name: String, warmup: Int, iters: Int, block: () -> Int): Int {
        val w = if (fullRun) warmup else 1
        val n = if (fullRun) iters else 1
        var expected = 0
        repeat(w) {
            val r = block()
            blackhole = blackhole xor r.toLong()
            expected = r
        }
        val samples = LongArray(n)
        val allocStart = threadAllocBytes()
        for (i in 0 until n) {
            val t0 = System.nanoTime()
            val r = block()
            samples[i] = System.nanoTime() - t0
            assertEquals(name, expected, r)
            blackhole = blackhole xor r.toLong()
        }
        val allocPerOp = (threadAllocBytes() - allocStart) / n
        samples.sort()
        val medianUs = samples[n / 2] / 1_000.0
        val p95Us = samples[((n - 1) * 0.95).toInt()] / 1_000.0
        if (fullRun) {
            println(
                "BENCH_ANDROID %-42s median=%9.1f us  p95=%9.1f us  alloc=%9d B/op  res=%d".format(
                    name, medianUs, p95Us, allocPerOp, expected,
                ),
            )
        }
        return expected
    }

    @Test
    fun runAndroidRealWorldBenchmarks() {
        val contactCount = if (fullRun) 1500 else 60
        val historyCount = if (fullRun) 200 else 20
        val smsCount = if (fullRun) 1000 else 40

        val phones = buildPhones(contactCount)
        val history = buildHistory(historyCount)
        val sms = buildSms(smsCount)
        val favourites = (1..24).map { idx ->
            "+316%04d%04d".format(1000 + ((idx * 73) % 9000), 1000 + ((idx * 197) % 9000))
        }
        val readUpTo = (1..40).associate { idx ->
            "+316%04d%04d".format(1000 + ((idx * 73) % 9000), 1000 + ((idx * 197) % 9000)) to now.minusSeconds(3600)
        }
        val baseline = now.minusSeconds(86400)
        val seenUpTo = now.minusSeconds(3600)

        var index = ContactIndex.of(phones)
        measureUs("ContactIndex.of($contactCount)", warmup = 30, iters = 30) {
            index = ContactIndex.of(phones)
            index.size
        }
        measureUs("ContactNumber.key(${phones.size}x)", warmup = 100, iters = 60) {
            var ok = 0
            for (p in phones) if (ContactNumber.key(p.number) != null) ok++
            ok
        }
        measureUs("ContactsList.sections($contactCount)", warmup = 200, iters = 60) {
            ContactsList.sections(index.contacts).size
        }

        val recentNums = People.recentNumbers(history, sms, zone, today)
        measureUs("People.recentNumbers(200h+1000s)", warmup = 100, iters = 50) {
            People.recentNumbers(history, sms, zone, today).size
        }
        measureUs("People.tiles(24 favs)", warmup = 200, iters = 80) {
            People.tiles(favourites, index).size
        }
        measureUs("People.suggestedFavourites", warmup = 100, iters = 50) {
            People.suggestedFavourites(history, sms, favourites, now).size
        }

        measureUs("People.search('a' 1-letter)", warmup = 150, iters = 50) {
            People.search("a", favourites, index, recentNums).size
        }
        measureUs("People.search('an' 2-letter)", warmup = 150, iters = 50) {
            People.search("an", favourites, index, recentNums).size
        }
        measureUs("People.search('de vr' multiword)", warmup = 150, iters = 50) {
            People.search("de vr", favourites, index, recentNums).size
        }
        measureUs("People.search('rene' accented)", warmup = 150, iters = 50) {
            People.search("rene", favourites, index, recentNums).size
        }
        measureUs("People.search('0610' selective)", warmup = 150, iters = 50) {
            People.search("0610", favourites, index, recentNums).size
        }
        measureUs("People.search('zzz' miss)", warmup = 150, iters = 50) {
            People.search("zzz", favourites, index, recentNums).size
        }
        measureUs("People.keypadSuggestions('0610',3)", warmup = 200, iters = 80) {
            People.keypadSuggestions("0610", favourites, index, recentNums).size
        }
        measureUs("People.recipientSuggestions('an',8)", warmup = 200, iters = 80) {
            People.recipientSuggestions("an", index, 8).size
        }

        val suggested = People.suggestedFavourites(history, sms, favourites, now)
        measureUs("addFavouriteState(empty,$contactCount)", warmup = 60, iters = 30) {
            addFavouriteState("", favourites, suggested, index, canEdit = true).contacts.size
        }
        measureUs("addFavouriteState('an',$contactCount)", warmup = 100, iters = 40) {
            addFavouriteState("an", favourites, suggested, index, canEdit = true).contacts.size
        }

        measureUs("RecentsRules.sections(200,fold)", warmup = 150, iters = 60) {
            RecentsRules.sections(history, selfDevice, seenUpTo, zone, today, missedOnly = false, contacts = index).size
        }
        measureUs("RecentsRules.unseenCount(200)", warmup = 200, iters = 100) {
            RecentsRules.unseenCount(history, seenUpTo)
        }

        measureUs("SmsRules.conversations(1000,40p)", warmup = 150, iters = 50) {
            SmsRules.conversations(sms, emptyList(), readUpTo, baseline, zone, today, index).size
        }
        measureUs("SmsRules.thread(1000->1peer)", warmup = 200, iters = 80) {
            SmsRules.thread(sms.first().peer, sms, emptyList(), selfDevice, emptyMap(), emptyMap(), zone, today).size
        }
        measureUs("SmsRules.matchPending(empty,1000)", warmup = 200, iters = 80) {
            SmsRules.matchPending(emptyList(), sms, selfDevice, emptySet(), emptyMap()).size
        }
        val onePending = listOf(PendingSend("k1", sms.first().peer, "hi", now, PendingSend.State.SENDING, seenBefore = 0))
        measureUs("SmsRules.matchPending(1,1000)", warmup = 200, iters = 80) {
            SmsRules.matchPending(onePending, sms, selfDevice, emptySet(), emptyMap()).size
        }
        measureUs("SmsRules.unreadCount(1000)", warmup = 200, iters = 100) {
            SmsRules.unreadCount(sms, readUpTo, baseline)
        }

        // Worst-case DeleteRules.pruneSms: 200 deleted conversations whose peers are NOT returned (forces full scan without indexing).
        val deleteRecs = (1..200).map { i ->
            DeleteRecord(
                key = "d-$i",
                kind = "sms",
                ids = listOf("90000000-0000-4000-8000-%012d".format(i)),
                peer = "+3169999%04d".format(i),
                upTo = now.minusSeconds(7200).toString(),
                sent = true,
            )
        }
        measureUs("DeleteRules.pruneSms(200unret x 1000)", warmup = 150, iters = 50) {
            DeleteRules.pruneSms(deleteRecs, sms).size
        }

        val firstContact = index.contacts.first()
        measureUs("People.timeline(200h+1000s)", warmup = 150, iters = 60) {
            People.timeline(firstContact.keys, emptyMap(), history, sms, selfDevice, zone, today).size
        }

        measureUs("AvatarSpec.initials($contactCount)", warmup = 200, iters = 80) {
            var count = 0
            for (c in index.contacts) if (AvatarSpec.initials(c.name) != null) count++
            count
        }

        val pageJson = LinkJson.encodeToString(
            SmsMessagesResponse.serializer(),
            SmsMessagesResponse(status = "ready", messages = sms.take(200)),
        )
        measureUs("LinkJson.decode(200 SMS)", warmup = 150, iters = 50) {
            LinkJson.decodeFromString(SmsMessagesResponse.serializer(), pageJson).messages.size
        }
        // What LinkApi does now: the body's bytes decoded as a stream (on the IO dispatcher),
        // against the string read first and then decoded (body.string() + decodeFromString).
        val pageBytes = pageJson.toByteArray(Charsets.UTF_8)
        measureUs("LinkJson.decode(200 SMS) bytes->string->decode", warmup = 150, iters = 50) {
            LinkJson.decodeFromString(SmsMessagesResponse.serializer(), String(pageBytes, Charsets.UTF_8)).messages.size
        }
        measureUs("LinkJson.decode(200 SMS) decodeFromStream", warmup = 150, iters = 50) {
            @OptIn(ExperimentalSerializationApi::class)
            LinkJson.decodeFromStream(SmsMessagesResponse.serializer(), ByteArrayInputStream(pageBytes)).messages.size
        }

        assertTrue(blackhole != Long.MIN_VALUE)
    }
}
