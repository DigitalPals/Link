package nl.digitalpals.link.gateway

import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import nl.digitalpals.link.gateway.contract.*
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Test

class PixelGatewayTest {
    private val ready = Readiness(Selection.matched, Signal.ready, Signal.ready, Signal.ready, Signal.ready)
    private var current = ready
    private var unlocked = true
    private var now = 0L
    private var wall = 2_000_000_000L
    private var deviceName: () -> String? = { null }
    private var appVersion: () -> String? = { null }
    private var clock: () -> Clock? = { null }
    private var pendingCall: () -> CallReport? = { null }
    private var radio: () -> Radio? = { null }
    private var radioAsked = 0
    private var battery: () -> Battery? = { null }
    /** What battery care and remote control heard and did, in order: "limit N", "battery", "run ID", "result", "reported ID". */
    private val careEvents = mutableListOf<String>()
    /** Link's charge limit in its challenge; null leaves the field out. */
    private var chargeLimit: Int? = null
    private var management: Management? = null
    private val managed = mutableListOf<Management>()
    private val acknowledgedCalls = mutableListOf<Int>()
    /** The unforwarded call waiting for a report, how often it was asked for, and which ones Link answered. */
    private var pendingMissed: () -> MissedCall? = { null }
    private var missedAsked = 0
    private val acknowledgedMissed = mutableListOf<Int>()
    /** Runs as a new pairing clears the missed calls waiting for a report. */
    private var clearMissed: () -> Unit = {}
    /** Link's command in its challenge; null leaves the field out. */
    private var command: Command? = null
    /** The optional Reads tokens, and the outcome remote control has for the report. */
    private var reads: () -> Set<String> = { emptySet() }
    private var outcome: () -> CommandResult? = { null }
    /** Home Wi-Fi as the evidence reports it; and what runs while it samples, before it answers. */
    private var online = true
    private var sampling: () -> Unit = {}
    /** Suspected spam labels, on the same clock; its timer never runs here, so no label expires by itself. */
    private val spamLines = mutableListOf<String>()
    private val spamWakes = mutableListOf<Long>()
    private val spam = SpamReports({ now }, { _, _ -> }) { spamLines += it }.apply { wake = { spamWakes += it } }
    private val evidence = object : Evidence {
        override fun unlocked() = unlocked
        override fun localNetwork() = online
        override fun deviceName() = deviceName.invoke()
        override fun appVersion() = appVersion.invoke()
        override fun clock() = clock.invoke()
        override fun pendingCall() = pendingCall.invoke()
        override fun acknowledgeCall(seq: Int) { acknowledgedCalls += seq }
        override fun radio(subscription: Int): Radio? {
            check(subscription == 43291)
            radioAsked++
            return radio.invoke()
        }
        override fun sample(subscription: Int): Readiness {
            check(subscription == 43291)
            sampling()
            return current
        }
        override fun management(wanted: Management) = decode<Report>(fixture("report-management"))!!.management?.copy(revision = wanted.revision)
        override fun manage(wanted: Management, pair: Pairing) {
            check(!pair.pending && !pair.changed)
            managed += wanted
        }
        override fun chargeLimit(limit: Int) { careEvents += "limit $limit" }
        override fun takeSpam() = spam.take()
        override fun clearSpam() = spam.clear()
        override fun batteryState(): Battery? {
            careEvents += "battery"
            return battery.invoke()
        }
        override fun reads() = reads.invoke()
        override fun command(command: Command) { careEvents += "run ${command.id}" }
        override fun commandResult(): CommandResult? = outcome.invoke().also { careEvents += "result" }
        override fun commandReported(id: String) { careEvents += "reported $id" }
        override fun pendingMissed(): MissedCall? {
            missedAsked++
            return pendingMissed.invoke()
        }
        override fun acknowledgeMissed(seq: Int) { acknowledgedMissed += seq }
        override fun clearMissed() = clearMissed.invoke()
    }

    private class Storage : PrivateStorage {
        var secret: SecretKey? = null
        var data: ByteArray? = null
        var fail = false
        var failDelete = false
        /** Runs as the pairing is written, before it is. */
        var replacing: () -> Unit = {}
        override fun read(): ByteArray? = data
        override fun key(create: Boolean): SecretKey? {
            if (secret == null && create) secret = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            return secret
        }
        override fun replace(bytes: ByteArray) {
            replacing()
            if (fail) throw IOException("private")
            data = bytes
        }
        override fun erase() {
            secret = null
            if (failDelete) throw IOException()
            data = null
        }
    }

    private val disk = Storage()
    private val store = PairingStore(disk)
    private val invitation = checkNotNull(decode<Invitation>(fixture("invitation")))
    private val challenge = checkNotNull(decode<Challenge>(fixture("challenge")))
    private val both = Routes(true, true)
    private var switches = both
    private var acknowledgement = both
    /** What Link's poll answer lists in its Link-Gateway-Accepts header. */
    private var accepts = emptySet<String>()
    private val requests = mutableListOf<String>()
    private val claims = mutableListOf<String>()
    private val reports = mutableListOf<String>()
    private var intercept: (String) -> Unit = {}
    private val scripted = Transport { pair, path, _, body ->
        requests.add(path)
        intercept(path)
        when (path) {
            CLAIM_PATH -> {
                check(store.read()?.claim?.credential == pair.claim.credential)
                check(store.read()?.pending == true)
                claims.add(body.decodeToString())
                Reply(202)
            }
            POLL_PATH -> Reply(200, encode(Challenge(challenge.nonce, switches, chargeLimit, command, management)), accepts = accepts)
            VOICE_PATH -> Reply(200, encode(VoiceProfile(pair.claim.binding, "pixel-0123456789abcdef0123456789abcdef",
                "oKGio6SlpqeoqaqrrK2ur7CxsrO0tba3uLm6u7y9vr8")), leaf = TestCertificate.leaf)
            REPORT_PATH -> {
                val report = checkNotNull(decode<Report>(body))
                check(report.nonce == challenge.nonce)
                reports.add(body.decodeToString())
                if (report.selection == Selection.changed) Reply(401) else Reply(200, encode(acknowledgement))
            }
            else -> error("unknown operation")
        }
    }

    private fun gateway(transport: Transport = scripted) = PixelGateway(store, evidence, { now }, { wall }, transport)
    private fun fixture(name: String) = checkNotNull(javaClass.getResource("/$name.json")).readText().trimEnd().encodeToByteArray()
    private fun claim(gateway: PixelGateway) = gateway.claim(encode(invitation), 43291)

    /** The supervised trial is retired: its invitation and its window are refused like any other extra field. */
    @Test fun theRetiredTrialInvitationAndWindowAreRefused() {
        val trialInvite = (fixture("invitation").decodeToString().dropLast(1) + ""","supervised":true}""").encodeToByteArray()
        assertNull(decode<Invitation>(trialInvite))
        var window: String? = null
        val pixel = gateway(Transport { pair, path, token, body ->
            if (path != POLL_PATH) return@Transport scripted.post(pair, path, token, body)
            val plain = encode(Challenge(challenge.nonce, switches)).decodeToString()
            Reply(200, (window?.let { plain.dropLast(1) + ""","trial":$it}""" } ?: plain).encodeToByteArray())
        })
        assertEquals(State.invalidInvite, pixel.claim(trialInvite, 43291).state)
        assertNull(store.read())
        assertEquals(State.pending, claim(pixel).state)
        assertEquals(both, pixel.poll().eligible)
        for (old in listOf("""{"remainingMs":0,"peer":""}""", """{"remainingMs":5000,"peer":"+31612345678"}""", "null")) {
            window = old
            assertEquals(old, State.retry, pixel.poll().state)
            assertEquals(old, Routes.OFF, pixel.routes())
            assertNull(old, pixel.refreshVoice())
        }
        window = null
        assertEquals(both, pixel.poll().eligible)
    }

    /**
     * What the trial gated is the owner's now: background checks run with Start by itself, without
     * the screen, and the routes hold for the usual thirty seconds, never a shorter window.
     */
    @Test fun backgroundChecksNeedNoScreenAndKeepTheThirtySecondExpiry() {
        val pixel = gateway()
        assertEquals(State.pending, claim(pixel).state)
        assertEquals(both, pixel.poll().eligible)
        // Start by itself off: background checks wait for the owner, as before.
        assertEquals(State.empty, pixel.poll(automaticOnly = true).state)
        store.recovery(RecoverySetting.automatic, true)
        store.recovery(RecoverySetting.rootAudio, true)
        assertEquals(RecoveryOptions(automatic = true, rootAudio = true), pixel.local().recovery)
        assertEquals(both, pixel.poll(automaticOnly = true).eligible)
        assertEquals(10_000L, pixel.nextDelayMillis)
        now += REPORT_MILLIS - 1
        assertEquals(both, pixel.routes())
        now += 1
        assertEquals(Routes.OFF, pixel.routes())
        assertEquals(both, pixel.poll(automaticOnly = true).eligible)
    }

    @Test fun initialVoiceDiagnosticsArePrivate() {
        val number = "+31612345678"
        val party = io.github.sparkcyf.voicesipagent.voice.Party(number, "Private name")
        val settings = io.github.sparkcyf.voicesipagent.gateway.GatewayConfig(number, allowedDialPrefixes = listOf(number))
        val text = listOf(party, settings, io.github.sparkcyf.voicesipagent.voice.redactNumber(number)).joinToString()
        assertFalse(text.contains("78"))
        assertFalse(text.contains("Private name"))
    }

    @Test fun pairingStoreCachesUntilCiphertextOrKeyChanges() {
        val pixel = gateway()
        assertEquals(State.pending, claim(pixel).state)
        assertEquals(both, pixel.poll().eligible)
        // Fresh PairingStore decrypts once, then serves repeated reads without re-decrypting.
        val cached = PairingStore(disk)
        repeat(10) { assertNotNull(cached.read()) }
        assertEquals(1, cached.decryptCount)

        // In-place ciphertext bit-flip is caught despite warm cache.
        disk.data!![0] = (disk.data!![0].toInt() xor 1).toByte()
        assertTrue(runCatching { cached.read() }.isFailure)
        disk.data!![0] = (disk.data!![0].toInt() xor 1).toByte()
        assertNotNull(cached.read())
        assertEquals(2, cached.decryptCount)

        // Key removal fails closed despite unchanged ciphertext.
        val savedKey = disk.secret
        disk.secret = null
        assertTrue(runCatching { cached.read() }.isFailure)
        disk.secret = savedKey
        assertNotNull(cached.read())
        assertEquals(3, cached.decryptCount)
    }

    @Test fun encryptedBeforeClaimAndRestartRequiresFreshEvidence() {
        val pixel = gateway()
        assertEquals(State.pending, claim(pixel).state)
        val pair = checkNotNull(store.read())
        val first = checkNotNull(disk.data)
        val confirmation = checkNotNull(pixel.comparison())
        assertEquals(16, confirmation.length)
        val output = listOf(pair, pair.claim, pixel, pixel.poll(), first.decodeToString()).joinToString()
        listOf(invitation.host, invitation.pin, invitation.invite, pair.claim.binding, pair.claim.credential,
            confirmation, challenge.nonce, "43291").forEach { assertFalse(output.contains(it)) }
        assertFalse(checkNotNull(store.read()).pending)
        assertFalse(first.take(12) == checkNotNull(disk.data).take(12))
        assertNull(pixel.comparison())
        val afterRestart = gateway()
        assertEquals(Routes.OFF, afterRestart.routes())
        assertEquals(both, afterRestart.poll().eligible)
        // Before the first unlock the pairing is readable: calls stay, texts wait for the unlock.
        unlocked = false
        current = ready.copy(sms = Signal.needs_unlock)
        assertEquals(Routes(true, false), afterRestart.routes())
        assertEquals(Routes(true, false), afterRestart.poll().eligible)
        unlocked = true
        current = ready
        disk.data!![0] = (disk.data!![0].toInt() xor 1).toByte()
        assertEquals(State.storageError, afterRestart.poll().state)
        assertEquals(State.storageError, claim(afterRestart).state)
        disk.secret = null
        assertEquals(State.storageError, afterRestart.poll().state)
        assertNull(disk.secret)
    }

    @Test fun claimCarriesOnlyAPlainNameAndTheCodeIgnoresIt() {
        val sent = mutableListOf<String?>()
        for (given in listOf<() -> String?>({ "Pixel 9 Pro XL" }, { "Pixél" }, { "Pixel  9" }, { null }, { error("private") })) {
            deviceName = given
            val pixel = gateway()
            assertEquals(State.pending, claim(pixel).state)
            val pair = checkNotNull(store.read())
            val request = checkNotNull(decode<ClaimRequest>(claims.last().encodeToByteArray()))
            assertEquals(pair.claim.credential, request.credential)
            assertEquals(pair.claim.binding, request.binding)
            sent += request.name
            val stored = encode(pair.claim).decodeToString()
            assertEquals(request.name?.let { stored.dropLast(1) + ""","name":"$it"}""" } ?: stored, claims.last())
            // The code covers only the pin and the two tokens.
            assertEquals(pair.claim.confirmation(pair.pin), pixel.comparison())
            assertEquals(State.empty, pixel.forget().state)
        }
        assertEquals(listOf("Pixel 9 Pro XL", null, null, null, null), sent)
    }

    @Test fun everyReportCarriesThisBuildsVersionOnlyInAFormLinkAccepts() {
        val sent = mutableListOf<String?>()
        for (given in listOf<() -> String?>({ "0.9.4" }, { "0.9.4-dev" }, { "0.9.4 (13)" }, { "" }, { null }, { error("private") })) {
            appVersion = given
            val pixel = gateway()
            assertEquals(State.pending, claim(pixel).state)
            reports.clear()
            repeat(2) { assertEquals(State.paired, pixel.poll().state) }
            assertEquals(2, reports.size)
            for (raw in reports) {
                val report = checkNotNull(decode<Report>(raw.encodeToByteArray()))
                // The 0.9.3 bytes, then the version as the last field when there is one.
                val plain = encode(ready.report(challenge.nonce)).decodeToString()
                assertEquals(report.version?.let { plain.dropLast(1) + ""","version":"$it"}""" } ?: plain, raw)
            }
            sent += decode<Report>(reports.last().encodeToByteArray())?.version
            assertEquals(State.empty, pixel.forget().state)
        }
        assertEquals(listOf("0.9.4", "0.9.4-dev", null, null, null, null), sent)
    }

    /** Only to a Link whose poll answer accepts it, as the last field, and never as evidence for a route. */
    @Test fun reportsCarryTheClockOnlyWhereLinkAcceptsIt() {
        appVersion = { "0.9.4" }
        val counted = Clock(86_400_000, 61_200_000, 420_000)
        clock = { counted }
        val pixel = gateway()
        assertEquals(State.pending, claim(pixel).state)
        val plain = (encode(ready.report(challenge.nonce)).decodeToString().dropLast(1) + ""","version":"0.9.4"}""")
        val withClock = plain.dropLast(1) + ""","clock":{"elapsedMs":86400000,"awakeMs":61200000,"offWifiMs":420000}}"""
        fun sent(automaticOnly: Boolean = false): Pair<Status, String> {
            reports.clear()
            val status = pixel.poll(automaticOnly)
            return status to reports.single()
        }
        // An older Link sends no header: never the clock, whatever evidence holds.
        for (given in listOf(emptySet(), setOf("Clock"), setOf("other"))) {
            accepts = given
            val (status, raw) = sent()
            assertEquals(both, status.eligible)
            assertEquals(plain, raw)
        }
        accepts = setOf("other", CLOCK_FIELD)
        val (status, raw) = sent()
        assertEquals(both, status.eligible)
        assertEquals(both, pixel.routes())
        assertEquals(withClock, raw)
        // Background polls carry it too.
        store.recovery(RecoverySetting.automatic, true)
        val (background, observed) = sent(automaticOnly = true)
        assertEquals(both, background.eligible)
        assertTrue(observed.endsWith(""","version":"0.9.4","clock":{"elapsedMs":86400000,"awakeMs":61200000,"offWifiMs":420000}}"""))
        // A failing or empty count leaves the clock out, and the poll goes on.
        for (failing in listOf<() -> Clock?>({ null }, { error("private") }, { throw IllegalArgumentException() })) {
            clock = failing
            val (status2, raw2) = sent()
            assertEquals(State.paired, status2.state)
            assertEquals(both, status2.eligible)
            assertEquals(plain, raw2)
        }
        // The clock changes no route: what isn't ready stays closed with or without it.
        current = ready.copy(audio = Signal.needs_permission)
        for (given in listOf<() -> Clock?>({ counted }, { null })) {
            clock = given
            assertEquals(Routes(false, true), pixel.poll().eligible)
            assertEquals(Routes(false, true), pixel.routes())
        }
        current = ready.copy(network = Signal.unavailable)
        for (given in listOf<() -> Clock?>({ counted }, { null })) {
            clock = given
            assertEquals(Routes.OFF, pixel.poll().eligible)
        }
    }

    /**
     * A call's flow counters go only to a Link that accepts `flow` as well as `call`; an older Link
     * gets the call exactly as before. Should they push the report past the limit, the call goes without them.
     */
    @Test fun callFlowGoesOnlyWhereLinkAcceptsItAndNeverOverflowsTheReport() {
        appVersion = { "999.999.999-abcdefgh" }
        val flowed = checkNotNull(checkNotNull(decode<Report>(fixture("report-flow"))).call)
        pendingCall = { flowed }
        val pixel = gateway()
        assertEquals(State.pending, claim(pixel).state)
        fun sent(): Report {
            reports.clear()
            assertEquals(both, pixel.poll().eligible)
            assertEquals(both, pixel.routes())
            val raw = reports.single()
            assertTrue(raw.length <= MAX_BYTES)
            return checkNotNull(decode<Report>(raw.encodeToByteArray()))
        }
        fun json(call: CallReport) = kotlinx.serialization.json.Json.encodeToString(CallReport.serializer(), call)
        // No call at all without `call`, even when `flow` is listed: flow lives inside the call.
        for (given in listOf(emptySet(), setOf(FLOW_FIELD), setOf(CLOCK_FIELD, FLOW_FIELD), setOf("Flow", "calls"))) {
            accepts = given
            assertNull(sent().call)
        }
        assertTrue(acknowledgedCalls.isEmpty())
        // A Link that accepts the call but not its flow gets the call's older bytes.
        for (given in listOf(setOf(CALL_FIELD), setOf(CALL_FIELD, CLOCK_FIELD, "flows"))) {
            accepts = given
            val call = checkNotNull(sent().call)
            assertNull(call.flow)
            assertEquals(json(flowed.withoutFlow()), json(call))
        }
        // A Link that accepts both gets them, unchanged.
        accepts = setOf(CLOCK_FIELD, CALL_FIELD, FLOW_FIELD)
        assertEquals(json(flowed), json(checkNotNull(sent().call)))
        assertEquals(listOf(1, 1, 1), acknowledgedCalls)
        // The widest call with every counter at its bound: too long with flow, so the call goes without it.
        val count = MAX_AUDIO_COUNT
        val widest = CallReport(
            seq = MAX_CALL_SEQ, dir = CallDirection.outbound, end = CallEnd.unavailable, agoMs = MAX_CALL_AGO_MS,
            durMs = MAX_CALL_MS, sleepMs = MAX_CALL_MS, dialMs = MAX_CALL_MS, ringMs = MAX_CALL_MS,
            rSleepMs = MAX_CALL_MS, ansMs = MAX_CALL_MS, actMs = MAX_CALL_MS, medMs = MAX_CALL_MS, twoWayMs = MAX_CALL_MS,
            audio = CallAudioReport(MAX_AUDIO_MS, count, MAX_AUDIO_MS, MAX_AUDIO_MS, count, MAX_AUDIO_MS, MAX_AUDIO_MS, count,
                MAX_AUDIO_MS, count, MAX_AUDIO_MS, count, MAX_AUDIO_MS, MAX_AUDIO_MS, count, MAX_AUDIO_MS, count, MAX_AUDIO_MS,
                count, count),
            flow = CallFlowReport(count, count, count, count, count, count, MAX_CALL_MS, MAX_CALL_MS, count, count, 32768, MAX_AUDIO_MS),
        )
        val longest = Clock(MAX_CLOCK_MILLIS, MAX_CLOCK_MILLIS, MAX_CLOCK_MILLIS)
        clock = { longest }
        pendingCall = { widest }
        assertTrue(encode(ready.report(challenge.nonce, null, "999.999.999-abcdefgh", longest, widest)).size > MAX_BYTES)
        val trimmed = checkNotNull(sent().call)
        assertNull(trimmed.flow)
        assertEquals(json(widest.withoutFlow()), json(trimmed))
        assertEquals(MAX_CALL_SEQ, acknowledgedCalls.last())
    }

    /**
     * The selected SIM's reception goes only to a Link that accepts `radio`, as the last field, sampled
     * after the challenge for a matched selection only, and never as evidence for a route.
     */
    @Test fun reportsCarryRadioOnlyWhereLinkAcceptsIt() {
        appVersion = { "0.9.4" }
        val sampled = Radio(Service.inService, 3, Rat.lte, -98, -11, 9, false)
        radio = { sampled }
        val pixel = gateway()
        assertEquals(State.pending, claim(pixel).state)
        val plain = encode(ready.report(challenge.nonce)).decodeToString().dropLast(1) + ""","version":"0.9.4"}"""
        val withRadio = plain.dropLast(1) + ""","radio":{"service":"in","level":3,"rat":"lte","rsrp":-98,"rsrq":-11,"sinr":9,"roaming":false}}"""
        fun sent(automaticOnly: Boolean = false): Pair<Status, String> {
            reports.clear()
            val status = pixel.poll(automaticOnly)
            return status to reports.single()
        }
        // An older Link: never radio, and the Pixel doesn't even sample it.
        for (given in listOf(emptySet(), setOf("Radio"), setOf(CLOCK_FIELD, CALL_FIELD, FLOW_FIELD), setOf("radios"))) {
            accepts = given
            val (status, raw) = sent()
            assertEquals(both, status.eligible)
            assertFalse(raw.contains("radio"))
        }
        assertEquals(0, radioAsked)
        accepts = setOf(CLOCK_FIELD, CALL_FIELD, FLOW_FIELD, RADIO_FIELD)
        val (status, raw) = sent()
        assertEquals(both, status.eligible)
        assertEquals(withRadio, raw)
        assertEquals(1, radioAsked)
        // Last, after the clock and a call.
        clock = { Clock(86_400_000, 61_200_000, 420_000) }
        pendingCall = { checkNotNull(decode<Report>(fixture("report-flow"))).call }
        val (_, full) = sent()
        assertEquals(fixture("report-flow").decodeToString().dropLast(1) +
            ""","radio":{"service":"in","level":3,"rat":"lte","rsrp":-98,"rsrq":-11,"sinr":9,"roaming":false}}""",
            full.replace(""""incomingSip":"ready","audio":"ready","sms":"ready"""", """"incomingSip":"unknown","audio":"needs_permission","sms":"ready""""))
        clock = { null }
        pendingCall = { null }
        // A failing or empty sample leaves radio out, and the poll goes on.
        for (failing in listOf<() -> Radio?>({ null }, { error("private") }, { throw SecurityException() })) {
            radio = failing
            val (status2, raw2) = sent()
            assertEquals(State.paired, status2.state)
            assertEquals(both, status2.eligible)
            assertEquals(plain, raw2)
        }
        // Not the verified selected SIM: not sampled.
        radio = { sampled }
        val asked = radioAsked
        current = ready.copy(selection = Selection.unverified)
        assertFalse(sent().second.contains("radio"))
        current = ready.copy(selection = Selection.missing)
        assertFalse(sent().second.contains("radio"))
        assertEquals(asked, radioAsked)
        // Radio changes no route: no service in it closes nothing the network signal keeps open.
        current = ready
        radio = { Radio(Service.out, 0, Rat.none, roaming = false) }
        assertEquals(both, sent().first.eligible)
        current = ready.copy(network = Signal.unavailable)
        radio = { sampled }
        assertEquals(Routes.OFF, sent().first.eligible)
    }

    /** Beside a call at its widest, radio goes first, then the call's flow, keeping radio when it fits again. */
    @Test fun radioNeverOverflowsTheReport() {
        appVersion = { "999.999.999-abcdefgh" }
        val widestRadio = Radio(Service.emergency, 4, Rat.nr_nsa, RSRP_RANGE.first, RSRQ_RANGE.first, SINR_RANGE.first, false)
        radio = { widestRadio }
        accepts = setOf(CLOCK_FIELD, CALL_FIELD, FLOW_FIELD, RADIO_FIELD)
        val pixel = gateway()
        assertEquals(State.pending, claim(pixel).state)
        fun sent(): Report {
            reports.clear()
            assertEquals(both, pixel.poll().eligible)
            val raw = reports.single()
            assertTrue(raw.length <= MAX_BYTES)
            return checkNotNull(decode<Report>(raw.encodeToByteArray()))
        }
        val count = MAX_AUDIO_COUNT
        val audio = CallAudioReport(MAX_AUDIO_MS, count, MAX_AUDIO_MS, MAX_AUDIO_MS, count, MAX_AUDIO_MS, MAX_AUDIO_MS, count,
            MAX_AUDIO_MS, count, MAX_AUDIO_MS, count, MAX_AUDIO_MS, MAX_AUDIO_MS, count, MAX_AUDIO_MS, count, MAX_AUDIO_MS, count, count)
        val widest = CallReport(
            seq = MAX_CALL_SEQ, dir = CallDirection.outbound, end = CallEnd.unavailable, agoMs = MAX_CALL_AGO_MS,
            durMs = MAX_CALL_MS, sleepMs = MAX_CALL_MS, dialMs = MAX_CALL_MS, ringMs = MAX_CALL_MS,
            rSleepMs = MAX_CALL_MS, ansMs = MAX_CALL_MS, actMs = MAX_CALL_MS, medMs = MAX_CALL_MS, twoWayMs = MAX_CALL_MS,
            audio = audio,
            flow = CallFlowReport(count, count, count, count, count, count, MAX_CALL_MS, MAX_CALL_MS, count, count, 32768, MAX_AUDIO_MS),
        )
        clock = { Clock(MAX_CLOCK_MILLIS, MAX_CLOCK_MILLIS, MAX_CLOCK_MILLIS) }
        pendingCall = { widest }
        val trimmed = sent()
        assertNull(checkNotNull(trimmed.call).flow)
        val withRadio = encode(ready.report(challenge.nonce, null, "999.999.999-abcdefgh", clock(), widest.withoutFlow(), widestRadio)).size
        assertEquals(withRadio <= MAX_BYTES, trimmed.radio != null)
        // A realistic call with flow keeps both.
        pendingCall = { checkNotNull(decode<Report>(fixture("report-flow"))).call }
        val realistic = sent()
        assertNotNull(realistic.call?.flow)
        assertNotNull(realistic.radio)
    }

    @Test fun managementRequiresNegotiationAndConfirmationAndDoesNotDecideRoutes() {
        val pixel = gateway()
        assertEquals(State.pending, claim(pixel).state)
        management = decode<Challenge>(fixture("challenge-management"))!!.management
        assertEquals(both, pixel.poll().eligible)
        assertTrue(managed.isEmpty())
        assertNull(decode<Report>(reports.last().encodeToByteArray())!!.management)
        accepts = setOf(MANAGEMENT)
        switches = Routes.OFF
        assertEquals(Routes.OFF, pixel.poll().eligible)
        assertEquals(listOf(management), managed)
        val reported = decode<Report>(reports.last().encodeToByteArray())!!.management!!
        assertEquals(SettingState.changed, reported.screen)
        assertEquals(management!!.revision, reported.revision)
        current = current.copy(selection = Selection.missing)
        pixel.poll()
        assertEquals(1, managed.size)
        assertNull(decode<Report>(reports.last().encodeToByteArray())!!.management)
        current = ready
        val rejected = gateway(Transport { pair, path, bearer, body ->
            if (path == REPORT_PATH) Reply(401) else scripted.post(pair, path, bearer, body)
        })
        assertEquals(State.rejected, rejected.poll().state)
        assertEquals(1, managed.size)
    }

    @Test fun backgroundChecksHaveRoomForAllDeviceReadingsTogether() {
        val observation = Observation(Charge.unplugged, 100, -500, false, false, false)
        val radio = Radio(Service.emergency, 4, Rat.nr_nsa, RSRP_RANGE.first, RSRQ_RANGE.first, SINR_RANGE.first, false)
        val battery = Battery(BatteryHealth.over_voltage, MAX_CYCLES, Care.on, 95)
        val clock = Clock(MAX_CLOCK_MILLIS, MAX_CLOCK_MILLIS, MAX_CLOCK_MILLIS)
        val status = ManagementReport("0123456789abcdef", SettingState.unavailable, SettingState.unavailable,
            SettingState.unavailable, false, false, false, false, false, Panel.unknown, Int.MAX_VALUE,
            Int.MAX_VALUE, PowerState.unplugged, 1000)
        val report = ready.report(challenge.nonce, observation, "999.999.999-abcdefgh", clock,
            radio = radio, battery = battery, management = status)
        val body = encode(report)
        assertTrue("Background report needs ${body.size} bytes", body.size <= MAX_BYTES)
        assertEquals(status, decode<Report>(body)?.management)
    }

    @Test fun malformedSettingsDoNotDecode() {
        val input = fixture("challenge-management").decodeToString()
        assertNull(decode<Challenge>(input.replace("0123456789abcdef", "xyz").encodeToByteArray()))
        assertNull(decode<Challenge>(input.replace("silent", "shell").encodeToByteArray()))
        val report = fixture("report-management").decodeToString()
        for ((key, value) in listOf("264" to "1001", "applied" to "maybe", "90" to "-1")) {
            assertNull(decode<Report>(report.replace(key, value).encodeToByteArray()))
        }
        assertEquals("charge-limit,media,management", LinkConnection(optional = { setOf(MANAGEMENT) }).reads())
    }

    /** Link's charge limit reaches battery care before the report, and never changes a route. */
    @Test fun theChallengesChargeLimitReachesBatteryCareBeforeTheReport() {
        val pixel = gateway()
        assertEquals(State.pending, claim(pixel).state)
        // An older Link: no limit, nothing told; battery care keeps what it has.
        assertEquals(both, pixel.poll().eligible)
        assertTrue(careEvents.isEmpty())
        accepts = setOf(BATTERY_FIELD)
        for (limit in listOf(70, NO_CHARGE_LIMIT, 95, 60)) {
            careEvents.clear()
            chargeLimit = limit
            assertEquals(both, pixel.poll().eligible)
            assertEquals(listOf("limit $limit", "battery"), careEvents)
        }
        // Battery care failing changes nothing for the poll.
        careEvents.clear()
        val failing = PixelGateway(store, object : Evidence by evidence {
            override fun chargeLimit(limit: Int) = error("private")
            override fun batteryState(): Battery? = error("private")
        }, { now }, { wall }, scripted)
        assertEquals(State.paired, failing.poll().state)
        assertFalse(reports.last().contains("battery"))
        // Routes stay Link's and the report's alone.
        chargeLimit = 80
        switches = Routes.OFF
        assertEquals(Routes.OFF, pixel.poll().eligible)
    }

    /** The battery goes only to a Link that accepts it, as the last field, and never as evidence for a route. */
    @Test fun reportsCarryBatteryOnlyWhereLinkAcceptsIt() {
        appVersion = { "0.9.4" }
        battery = { Battery(BatteryHealth.good, 312, Care.on, 80) }
        radio = { Radio(Service.inService, 3, Rat.lte, -98, -11, 9, false) }
        val pixel = gateway()
        assertEquals(State.pending, claim(pixel).state)
        fun sent(): String {
            reports.clear()
            assertEquals(both, pixel.poll().eligible)
            return reports.single()
        }
        for (given in listOf(emptySet(), setOf(CLOCK_FIELD, CALL_FIELD, FLOW_FIELD, RADIO_FIELD), setOf("Battery"), setOf("batteries"))) {
            accepts = given
            assertFalse(sent().contains("battery"))
        }
        assertFalse(careEvents.contains("battery"))
        accepts = setOf(CLOCK_FIELD, CALL_FIELD, FLOW_FIELD, RADIO_FIELD, BATTERY_FIELD)
        clock = { Clock(86_400_000, 61_200_000, 420_000) }
        val raw = sent().replace(""""incomingSip":"ready","audio":"ready","sms":"ready"""", """"incomingSip":"unknown","audio":"needs_permission","sms":"ready"""")
        assertEquals(fixture("report-battery").decodeToString(), raw)
        // Off and unavailable: no limit. A failing or empty reading leaves it out.
        battery = { Battery(BatteryHealth.unknown, null, Care.unavailable) }
        assertTrue(sent().endsWith(""","battery":{"health":"unknown","care":"unavailable"}}"""))
        for (failing in listOf<() -> Battery?>({ null }, { error("private") })) {
            battery = failing
            assertFalse(sent().contains("battery"))
        }
        // It changes no route.
        battery = { Battery(BatteryHealth.dead, 1, Care.unavailable) }
        assertEquals(both, pixel.poll().eligible)
    }

    /** Beside a call at its widest and the widest radio, battery goes first. */
    @Test fun batteryNeverOverflowsTheReport() {
        appVersion = { "999.999.999-abcdefgh" }
        val widestRadio = Radio(Service.emergency, 4, Rat.nr_nsa, RSRP_RANGE.first, RSRQ_RANGE.first, SINR_RANGE.first, false)
        val widestBattery = Battery(BatteryHealth.over_voltage, MAX_CYCLES, Care.on, 95)
        radio = { widestRadio }
        battery = { widestBattery }
        accepts = setOf(CLOCK_FIELD, CALL_FIELD, FLOW_FIELD, RADIO_FIELD, BATTERY_FIELD)
        val pixel = gateway()
        assertEquals(State.pending, claim(pixel).state)
        fun sent(): Report {
            reports.clear()
            assertEquals(both, pixel.poll().eligible)
            val raw = reports.single()
            assertTrue(raw.length <= MAX_BYTES)
            return checkNotNull(decode<Report>(raw.encodeToByteArray()))
        }
        clock = { Clock(MAX_CLOCK_MILLIS, MAX_CLOCK_MILLIS, MAX_CLOCK_MILLIS) }
        // A realistic call with flow keeps everything.
        pendingCall = { checkNotNull(decode<Report>(fixture("report-flow"))).call }
        sent().let {
            assertNotNull(it.call?.flow)
            assertNotNull(it.radio)
            assertNotNull(it.battery)
        }
        // A call too wide for all of them: battery goes first, and only then anything else.
        val flowed = checkNotNull(decode<Report>(fixture("report-flow"))).call!!
        val wide = CallReport(flowed.seq, flowed.dir, flowed.end, MAX_CALL_AGO_MS, MAX_CALL_MS, MAX_CALL_MS, MAX_CALL_MS,
            MAX_CALL_MS, MAX_CALL_MS, MAX_CALL_MS, MAX_CALL_MS, MAX_CALL_MS, MAX_CALL_MS, flowed.audio, flowed.flow)
        pendingCall = { wide }
        val full = encode(ready.report(challenge.nonce, null, "999.999.999-abcdefgh", clock(), wide, widestRadio, widestBattery)).size
        val noBattery = encode(ready.report(challenge.nonce, null, "999.999.999-abcdefgh", clock(), wide, widestRadio)).size
        assertTrue("$full", full > MAX_BYTES)
        assertTrue("$noBattery", noBattery <= MAX_BYTES)
        sent().let {
            assertNull(it.battery)
            assertNotNull(it.radio)
            assertNotNull(it.call?.flow)
        }
    }

    /**
     * Link's command reaches remote control before the report, in each challenge that carries it. Its
     * outcome goes only to a Link that accepts it, as the last field, until a report carrying it is answered.
     */
    @Test fun aChallengesCommandRunsAndItsOutcomeGoesInTheReport() {
        val restart = Command("0f1e2d3c4b5a6978", CommandKind.restart)
        val done = CommandResult(restart.id, CommandOutcome.done)
        appVersion = { "0.9.4" }
        battery = { Battery(BatteryHealth.good, 312, Care.on, 80) }
        radio = { Radio(Service.inService, 3, Rat.lte, -98, -11, 9, false) }
        val pixel = gateway()
        assertEquals(State.pending, claim(pixel).state)
        fun sent(): String {
            careEvents.clear()
            reports.clear()
            assertEquals(both, pixel.poll().eligible)
            return reports.single()
        }
        // No command, nothing runs; and the decoded challenge fixture carries one.
        assertFalse(sent().contains("command"))
        assertTrue(careEvents.none { it.startsWith("run") })
        assertEquals(restart.id, checkNotNull(decode<Challenge>(fixture("challenge-command"))).command?.id)
        // Each challenge with it hands it on; a Link that doesn't accept the outcome is never asked for it.
        command = restart
        outcome = { done }
        for (given in listOf(emptySet(), setOf(CLOCK_FIELD, CALL_FIELD, FLOW_FIELD, RADIO_FIELD), setOf("Command"), setOf("commands"))) {
            accepts = given
            assertFalse(sent().contains("command"))
            assertEquals(listOf("run ${restart.id}"), careEvents.filter { !it.startsWith("battery") })
        }
        accepts = setOf(CLOCK_FIELD, CALL_FIELD, FLOW_FIELD, RADIO_FIELD, BATTERY_FIELD, COMMAND_FIELD)
        clock = { Clock(86_400_000, 61_200_000, 420_000) }
        val raw = sent().replace(""""incomingSip":"ready","audio":"ready","sms":"ready"""", """"incomingSip":"unknown","audio":"needs_permission","sms":"ready"""")
        assertEquals(fixture("report-command").decodeToString(), raw)
        assertEquals(listOf("run ${restart.id}", "battery", "result", "reported ${restart.id}"), careEvents)
        // While it runs there is no outcome; a failing source leaves it out. Neither is answered.
        for (failing in listOf<() -> CommandResult?>({ null }, { error("private") })) {
            outcome = failing
            assertFalse(sent().contains("command"))
            assertTrue(careEvents.none { it.startsWith("reported") })
        }
        // Running it failing changes nothing for the poll, and the routes stay Link's and the report's alone.
        val failing = PixelGateway(store, object : Evidence by evidence {
            override fun command(command: Command) = error("private")
        }, { now }, { wall }, scripted)
        assertEquals(both, failing.poll().eligible)
        outcome = { done }
        switches = Routes.OFF
        assertEquals(Routes.OFF, pixel.poll().eligible)
        // A refused report drops the outcome so it can't keep routes off; an unanswered one keeps it.
        switches = both
        careEvents.clear()
        val refusing = gateway(Transport { pair, path, token, body ->
            if (path == REPORT_PATH) Reply(400) else scripted.post(pair, path, token, body)
        })
        assertEquals(State.retry, refusing.poll().state)
        assertEquals("reported ${restart.id}", careEvents.last())
        careEvents.clear()
        val silent = gateway(Transport { pair, path, token, body ->
            if (path == REPORT_PATH) throw IOException("lost") else scripted.post(pair, path, token, body)
        })
        assertEquals(State.retry, silent.poll().state)
        assertTrue(careEvents.none { it.startsWith("reported") })
    }

    /** The outcome is never what makes a report too long: the call's parts go first, then the call itself. */
    @Test fun aCommandsOutcomeAlwaysFitsTheReport() {
        appVersion = { "999.999.999-abcdefgh" }
        val widestRadio = Radio(Service.emergency, 4, Rat.nr_nsa, RSRP_RANGE.first, RSRQ_RANGE.first, SINR_RANGE.first, false)
        radio = { widestRadio }
        battery = { Battery(BatteryHealth.over_voltage, MAX_CYCLES, Care.on, 95) }
        clock = { Clock(MAX_CLOCK_MILLIS, MAX_CLOCK_MILLIS, MAX_CLOCK_MILLIS) }
        accepts = setOf(CLOCK_FIELD, CALL_FIELD, FLOW_FIELD, RADIO_FIELD, BATTERY_FIELD, COMMAND_FIELD)
        val result = CommandResult("0f1e2d3c4b5a6978", CommandOutcome.update_installing)
        outcome = { result }
        val pixel = gateway()
        assertEquals(State.pending, claim(pixel).state)
        fun sent(): Report {
            reports.clear()
            acknowledgedCalls.clear()
            assertEquals(both, pixel.poll().eligible)
            val raw = reports.single()
            assertTrue(raw.length <= MAX_BYTES)
            return checkNotNull(decode<Report>(raw.encodeToByteArray()))
        }
        // A realistic call keeps everything.
        pendingCall = { checkNotNull(decode<Report>(fixture("report-flow"))).call }
        sent().let {
            assertEquals(result.outcome, it.command?.outcome)
            assertEquals(listOf(checkNotNull(it.call).seq), acknowledgedCalls)
        }
        // The widest call: without flow, radio and battery, beside the outcome; or, when even that is
        // too long, not at all, and it isn't marked delivered: it goes in the next report.
        val count = MAX_AUDIO_COUNT
        val widest = CallReport(
            seq = MAX_CALL_SEQ, dir = CallDirection.outbound, end = CallEnd.unavailable, agoMs = MAX_CALL_AGO_MS,
            durMs = MAX_CALL_MS, sleepMs = MAX_CALL_MS, dialMs = MAX_CALL_MS, ringMs = MAX_CALL_MS,
            rSleepMs = MAX_CALL_MS, ansMs = MAX_CALL_MS, actMs = MAX_CALL_MS, medMs = MAX_CALL_MS, twoWayMs = MAX_CALL_MS,
            audio = CallAudioReport(MAX_AUDIO_MS, count, MAX_AUDIO_MS, MAX_AUDIO_MS, count, MAX_AUDIO_MS, MAX_AUDIO_MS, count,
                MAX_AUDIO_MS, count, MAX_AUDIO_MS, count, MAX_AUDIO_MS, MAX_AUDIO_MS, count, MAX_AUDIO_MS, count, MAX_AUDIO_MS,
                count, count),
            flow = CallFlowReport(count, count, count, count, count, count, MAX_CALL_MS, MAX_CALL_MS, count, count, 32768, MAX_AUDIO_MS),
        )
        pendingCall = { widest }
        val bare = encode(ready.report(challenge.nonce, null, "999.999.999-abcdefgh", clock(), widest.withoutFlow(), command = result)).size
        sent().let {
            assertEquals(result.outcome, it.command?.outcome)
            assertNull(it.battery)
            if (bare <= MAX_BYTES) {
                assertNull(it.call?.flow)
                assertEquals(listOf(MAX_CALL_SEQ), acknowledgedCalls)
            } else {
                assertNull(it.call)
                assertTrue(acknowledgedCalls.isEmpty())
            }
        }
        // Once the outcome is answered, the call goes as before.
        outcome = { null }
        assertEquals(MAX_CALL_SEQ, sent().call?.seq)
        assertEquals(listOf(MAX_CALL_SEQ), acknowledgedCalls)
    }

    /**
     * An incoming call Link never took goes only to a Link that accepts `missed`, as the very last field,
     * one per report, until a report carrying it is answered; a refused report drops it. Never evidence for a route.
     */
    @Test fun aMissedCallGoesOnlyWhereLinkAcceptsItAsTheLastField() {
        val missed = MissedCall(3, MissedEnd.missed, "not_admitted", 24_300, 5_200)
        val wire = ""","missed":{"seq":3,"end":"missed","reason":"not_admitted","ringMs":24300,"agoMs":5200}}"""
        pendingMissed = { missed }
        appVersion = { "0.16.0" }
        val pixel = gateway()
        assertEquals(State.pending, claim(pixel).state)
        fun sent(): String {
            reports.clear()
            assertEquals(both, pixel.poll().eligible)
            return reports.single()
        }
        for (given in listOf(emptySet(), setOf(CLOCK_FIELD, CALL_FIELD, FLOW_FIELD, RADIO_FIELD, BATTERY_FIELD, COMMAND_FIELD),
            setOf("Missed"), setOf("misses"))) {
            accepts = given
            missedAsked = 0
            assertFalse(sent().contains("missed"))
            assertEquals("never asked for one Link can't read", 0, missedAsked)
        }
        assertTrue(acknowledgedMissed.isEmpty())
        // Accepted, alone: the last field, in exactly this form, and answered once Link's 200 arrives.
        accepts = setOf(MISSED_FIELD)
        val alone = sent()
        assertTrue(alone, alone.endsWith(""""version":"0.16.0"""" + wire))
        assertEquals(3, decode<Report>(alone.encodeToByteArray())?.missed?.seq)
        assertEquals(listOf(3), acknowledgedMissed)
        // Beside everything else, still last: after the command's outcome.
        val restart = Command("0f1e2d3c4b5a6978", CommandKind.restart)
        val done = CommandResult(restart.id, CommandOutcome.done)
        command = restart
        outcome = { done }
        battery = { Battery(BatteryHealth.good, 312, Care.on, 80) }
        radio = { Radio(Service.inService, 3, Rat.lte, -98, -11, 9, false) }
        clock = { Clock(86_400_000, 61_200_000, 420_000) }
        pendingCall = { checkNotNull(decode<Report>(fixture("report-flow"))).call }
        accepts = setOf(CLOCK_FIELD, CALL_FIELD, FLOW_FIELD, RADIO_FIELD, BATTERY_FIELD, COMMAND_FIELD, MISSED_FIELD)
        acknowledgedMissed.clear()
        val full = sent()
        assertTrue(full, full.endsWith(""","command":{"id":"0f1e2d3c4b5a6978","outcome":"done"}""" + wire))
        assertTrue(full.length <= MAX_BYTES)
        assertEquals(1, Regex("\"missed\":").findAll(full).count())
        assertEquals(listOf(3), acknowledgedMissed)
        // None waiting, or a failing source: left out, and the poll goes on as before.
        for (none in listOf<() -> MissedCall?>({ null }, { error("private") })) {
            pendingMissed = none
            acknowledgedMissed.clear()
            assertFalse(sent().contains("missed"))
            assertTrue(acknowledgedMissed.isEmpty())
        }
        pendingMissed = { missed }
        // A refused report drops it, so it can't poison the next ones; an unanswered or failed one keeps it.
        acknowledgedMissed.clear()
        assertEquals(State.retry, gateway(Transport { pair, path, token, body ->
            if (path == REPORT_PATH) Reply(400) else scripted.post(pair, path, token, body)
        }).poll().state)
        assertEquals(listOf(3), acknowledgedMissed)
        // No reply, or another failure: kept for the next report.
        acknowledgedMissed.clear()
        assertEquals(State.retry, gateway(Transport { pair, path, token, body ->
            if (path == REPORT_PATH) throw IOException("lost") else scripted.post(pair, path, token, body)
        }).poll().state)
        assertEquals(State.retry, gateway(Transport { pair, path, token, body ->
            if (path == REPORT_PATH) Reply(500) else scripted.post(pair, path, token, body)
        }).poll().state)
        assertTrue(acknowledgedMissed.isEmpty())
        // A 200 means Link has it, even when its routes then can't be read.
        assertEquals(State.retry, gateway(Transport { pair, path, token, body ->
            if (path == REPORT_PATH) Reply(200, "{".encodeToByteArray()) else scripted.post(pair, path, token, body)
        }).poll().state)
        assertEquals(listOf(3), acknowledgedMissed)
        // Link withdrawing routes still gets it, and its routes stay Link's alone.
        switches = Routes.OFF
        assertEquals(Routes.OFF, pixel.poll().eligible)
    }

    /**
     * A new pairing starts with an empty missed-call queue: a call queued before it, or one still recorded for
     * the time before it, never goes to its Link. An invitation refused before anything is saved clears nothing.
     */
    @Test fun aNewPairingStartsWithNoMissedCall() {
        val queue = MissedCallStore()
        pendingMissed = { queue.peekForReport(now) }
        clearMissed = { queue.clear() }
        val before = queue.pairing
        assertNotNull(queue.record(MissedEnd.missed, Unforwarded.not_admitted, 4_000, now))
        val pixel = gateway()
        assertEquals(State.invalidInvite, pixel.claim("{}".encodeToByteArray(), 43291).state)
        assertNotNull("kept until a pairing is claimed", queue.peekForReport(now))
        assertEquals(State.pending, claim(pixel).state)
        assertNull(queue.peekForReport(now))
        assertNull("recorded for before the pairing", queue.record(MissedEnd.missed, Unforwarded.no_endpoint, 1_000, now, before))
        accepts = setOf(MISSED_FIELD)
        assertEquals(both, pixel.poll().eligible)
        assertFalse(reports.single(), reports.single().contains("missed"))
    }

    /** The missed call fits beside everything else at its widest; only the call's parts and the call make room. */
    @Test fun aMissedCallAlwaysFitsTheReport() {
        appVersion = { "999.999.999-abcdefgh" }
        radio = { Radio(Service.emergency, 4, Rat.nr_nsa, RSRP_RANGE.first, RSRQ_RANGE.first, SINR_RANGE.first, false) }
        battery = { Battery(BatteryHealth.over_voltage, MAX_CYCLES, Care.on, 95) }
        clock = { Clock(MAX_CLOCK_MILLIS, MAX_CLOCK_MILLIS, MAX_CLOCK_MILLIS) }
        val result = CommandResult("0f1e2d3c4b5a6978", CommandOutcome.update_installing)
        outcome = { result }
        val widestMissed = MissedCall(MAX_CALL_SEQ, MissedEnd.declined, "a".repeat(32), MAX_MISSED_RING_MS, MAX_CALL_AGO_MS)
        pendingMissed = { widestMissed }
        accepts = setOf(CLOCK_FIELD, CALL_FIELD, FLOW_FIELD, RADIO_FIELD, BATTERY_FIELD, COMMAND_FIELD, MISSED_FIELD, MANAGEMENT)
        management = decode<Challenge>(fixture("challenge-management"))!!.management
        val pixel = gateway()
        assertEquals(State.pending, claim(pixel).state)
        fun sent(missed: Boolean = true): Report {
            reports.clear()
            acknowledgedCalls.clear()
            acknowledgedMissed.clear()
            assertEquals(both, pixel.poll().eligible)
            val raw = reports.single()
            assertTrue("${raw.length}", raw.length <= MAX_BYTES)
            assertEquals(missed, raw.endsWith(""","missed":{"seq":999999,"end":"declined","reason":"${"a".repeat(32)}","ringMs":600000,"agoMs":3600000}}"""))
            return checkNotNull(decode<Report>(raw.encodeToByteArray()))
        }
        // A realistic call still goes with it.
        pendingCall = { checkNotNull(decode<Report>(fixture("report-flow"))).call }
        sent().let {
            assertEquals(result.outcome, it.command?.outcome)
            assertNotNull(it.call)
            assertEquals(listOf(checkNotNull(it.call).seq), acknowledgedCalls)
            assertEquals(listOf(MAX_CALL_SEQ), acknowledgedMissed)
        }
        // The widest call gives way first: it waits, unacknowledged, for the next report.
        val count = MAX_AUDIO_COUNT
        val widest = CallReport(
            seq = MAX_CALL_SEQ, dir = CallDirection.outbound, end = CallEnd.unavailable, agoMs = MAX_CALL_AGO_MS,
            durMs = MAX_CALL_MS, sleepMs = MAX_CALL_MS, dialMs = MAX_CALL_MS, ringMs = MAX_CALL_MS,
            rSleepMs = MAX_CALL_MS, ansMs = MAX_CALL_MS, actMs = MAX_CALL_MS, medMs = MAX_CALL_MS, twoWayMs = MAX_CALL_MS,
            audio = CallAudioReport(MAX_AUDIO_MS, count, MAX_AUDIO_MS, MAX_AUDIO_MS, count, MAX_AUDIO_MS, MAX_AUDIO_MS, count,
                MAX_AUDIO_MS, count, MAX_AUDIO_MS, count, MAX_AUDIO_MS, MAX_AUDIO_MS, count, MAX_AUDIO_MS, count, MAX_AUDIO_MS,
                count, count),
            flow = CallFlowReport(count, count, count, count, count, count, MAX_CALL_MS, MAX_CALL_MS, count, count, 32768, MAX_AUDIO_MS),
        )
        pendingCall = { widest }
        sent().let {
            assertNull(it.battery)
            assertNull(it.call?.flow)
            assertEquals(it.call?.seq?.let(::listOf).orEmpty(), acknowledgedCalls)
            assertEquals(listOf(MAX_CALL_SEQ), acknowledgedMissed)
        }
        // Once the missed call and the outcome are answered, the call goes as before.
        pendingMissed = { null }
        outcome = { null }
        assertEquals(MAX_CALL_SEQ, sent(missed = false).call?.seq)
        assertEquals(listOf(MAX_CALL_SEQ), acknowledgedCalls)
    }

    /**
     * Beside a spam label the missed call still goes, last, after the label, with everything at its widest.
     * A 400 for that report refused the label: the missed call goes again with the next report, as the outcome does.
     */
    @Test fun aMissedCallGoesAfterTheSpamLabel() {
        appVersion = { "999.999.999-abcdefgh" }
        radio = { Radio(Service.emergency, 4, Rat.nr_nsa, RSRP_RANGE.first, RSRQ_RANGE.first, SINR_RANGE.first, false) }
        battery = { Battery(BatteryHealth.over_voltage, MAX_CYCLES, Care.on, 95) }
        clock = { Clock(MAX_CLOCK_MILLIS, MAX_CLOCK_MILLIS, MAX_CLOCK_MILLIS) }
        pendingCall = { checkNotNull(decode<Report>(fixture("report-flow"))).call }
        val result = CommandResult("ffffffffffffffff", CommandOutcome.update_installing)
        outcome = { result }
        val widestMissed = MissedCall(MAX_CALL_SEQ, MissedEnd.declined, "a".repeat(32), MAX_MISSED_RING_MS, MAX_CALL_AGO_MS)
        val wire = ""","missed":{"seq":999999,"end":"declined","reason":"${"a".repeat(32)}","ringMs":600000,"agoMs":3600000}}"""
        pendingMissed = { widestMissed }
        var reportAnswer = 200
        val pixel = gateway(Transport { pair, path, token, body ->
            if (path == REPORT_PATH && reportAnswer != 200) {
                reports.add(body.decodeToString())
                Reply(reportAnswer)
            } else scripted.post(pair, path, token, body)
        })
        assertEquals(State.pending, claim(pixel).state)
        assertEquals(both, pixel.poll().eligible)
        accepts = setOf(CLOCK_FIELD, CALL_FIELD, FLOW_FIELD, RADIO_FIELD, BATTERY_FIELD, COMMAND_FIELD, SPAM_FIELD, MISSED_FIELD)
        // Answered: all three go in one report, in the contract's order, and count as delivered.
        label()
        reports.clear()
        careEvents.clear()
        acknowledgedCalls.clear()
        acknowledgedMissed.clear()
        assertEquals(both, pixel.poll().eligible)
        val raw = reports.single()
        assertTrue("${raw.length}", raw.length <= MAX_BYTES)
        assertTrue(raw, raw.endsWith(""""outcome":"update_installing"},"spam":{"sipCallId":"$SPAM_ID"}""" + wire))
        val sent = checkNotNull(decode<Report>(raw.encodeToByteArray()))
        assertNull(sent.call)
        assertNotNull(sent.radio)
        assertNotNull(sent.battery)
        assertTrue(acknowledgedCalls.isEmpty())
        assertEquals(listOf(MAX_CALL_SEQ), acknowledgedMissed)
        assertEquals("reported ${result.id}", careEvents.last())
        assertEquals(SpamReports.REPORTED, spamLines.last())
        // Refused beside a label: the label goes, the outcome and the missed call wait for the next report.
        reportAnswer = 400
        label()
        reports.clear()
        careEvents.clear()
        acknowledgedMissed.clear()
        assertEquals(State.retry, pixel.poll().state)
        assertTrue(reports.single(), reports.single().endsWith(""""spam":{"sipCallId":"$SPAM_ID"}""" + wire))
        assertEquals(SpamReports.REFUSED, spamLines.last())
        assertTrue(acknowledgedMissed.isEmpty())
        assertFalse(careEvents.toString(), careEvents.any { it.startsWith("reported") })
        reportAnswer = 200
        reports.clear()
        assertEquals(both, pixel.poll().eligible)
        val again = checkNotNull(decode<Report>(reports.single().encodeToByteArray()))
        assertNull(again.spam)
        assertEquals(MAX_CALL_SEQ, again.missed?.seq)
        assertTrue(reports.single().endsWith(wire))
        assertEquals(listOf(MAX_CALL_SEQ), acknowledgedMissed)
        assertEquals("reported ${result.id}", careEvents.last())
    }

    /** After send_logs, the newest lines that fit go to Link with the pairing's credential, off the poll. */
    @Test fun logsUploadOnlyForAConfirmedPairing() {
        val uploads = mutableListOf<Logs>()
        var status = 202
        appVersion = { "0.15.0" }
        val pixel = gateway(Transport { pair, path, token, body ->
            if (path != LOGS_PATH) return@Transport scripted.post(pair, path, token, body)
            assertEquals(pair.claim.credential, token)
            assertTrue(body.size <= MAX_LOGS_BYTES)
            uploads += checkNotNull(decode<Logs>(body))
            Reply(status)
        })
        val lines = (1..400).map { LogLine(1_765_000_000_000L + it, "line $it of the diagnostic log") }
        assertFalse("unpaired", pixel.uploadLogs(lines))
        assertEquals(State.pending, claim(pixel).state)
        assertFalse("waiting for the owner", pixel.uploadLogs(lines))
        assertEquals(both, pixel.poll().eligible)
        assertTrue(pixel.uploadLogs(lines))
        val logs = uploads.single()
        assertEquals(checkNotNull(store.read()).claim.binding, logs.binding)
        assertEquals("0.15.0", logs.version)
        assertEquals(lines.takeLast(logs.lines.size).map { it.text }, logs.lines.map { it.text })
        assertEquals("line 400 of the diagnostic log", logs.lines.last().text)
        assertFalse(pixel.uploadLogs(emptyList()))
        for (refused in listOf(409, 400, 401, 429, 200)) {
            status = refused
            assertFalse("$refused", pixel.uploadLogs(lines))
        }
        unlocked = false // Logs need no unlock: they are in memory.
        status = 202
        assertTrue(pixel.uploadLogs(lines.take(1)))
        // A failing transport or no home network: false, and the routes stay as they were.
        val offline = PixelGateway(store, object : Evidence by evidence {
            override fun localNetwork() = false
        }, { now }, { wall }, scripted)
        assertFalse(offline.uploadLogs(lines))
        assertFalse(gateway(Transport { _, _, _, _ -> throw IOException("lost") }).uploadLogs(lines))
        assertFalse(checkNotNull(store.read()).pending)
    }

    @Test fun everyPollAndOnlyAPollListsTheChallengeFieldsItReads() {
        val connection = LinkConnection()
        assertEquals(State.pending, claim(gateway()).state)
        val pair = checkNotNull(store.read())
        val poll = connection.request(pair, POLL_PATH, challenge.nonce, 10)
        assertTrue(poll, poll.contains("\r\nLink-Gateway-Reads: charge-limit,media\r\n"))
        assertEquals(1, Regex("Link-Gateway-Reads").findAll(poll).count())
        assertTrue(poll.endsWith("Content-Length: 10\r\nConnection: close\r\n\r\n"))
        for (path in listOf(CLAIM_PATH, REPORT_PATH, MEDIA_PATH, VOICE_PATH, SMS_NEXT_PATH, SMS_INCOMING_PATH, SMS_RESULT_PATH, RELEASE_PATH, LOGS_PATH)) {
            assertFalse(path, connection.request(pair, path, challenge.nonce, 10).contains("Link-Gateway-Reads"))
        }
        // Remote control, asked for each poll: command, and reconnect only beside it. Nothing else, ever.
        var optional: () -> Set<String> = { setOf(COMMAND_READ) }
        val remote = LinkConnection(optional = { optional() })
        fun reads() = Regex("\r\nLink-Gateway-Reads: ([^\r]*)\r\n").find(remote.request(pair, POLL_PATH, challenge.nonce, 10))!!.groupValues[1]
        assertEquals("charge-limit,media,command", reads())
        optional = { setOf(RECONNECT_READ, COMMAND_READ, "later", "Bad Token,") }
        assertEquals("charge-limit,media,command,reconnect", reads())
        for (without in listOf(setOf(RECONNECT_READ), emptySet(), setOf(CHARGE_LIMIT_READ))) {
            optional = { without }
            assertEquals("charge-limit,media", reads())
        }
        optional = { error("private") }
        assertEquals("charge-limit,media", reads())
        assertFalse(remote.request(pair, REPORT_PATH, challenge.nonce, 10).contains("Link-Gateway-Reads"))
    }

    /** A ringing call's label, with an INVITE already sent ("" is a Call-ID of another shape). */
    private var callKeys = 0L
    private fun label(id: String? = SPAM_ID) = assertTrue(spam.seen(RingingCall(++callKeys, 0L) { id }))

    /**
     * A label rides on the next exchange: a normal full report with `spam` last, only for a Link
     * whose poll answer lists it. An older Link gets the report without it, and the label goes.
     */
    @Test fun aSpamLabelGoesOnlyToALinkThatListsIt() {
        appVersion = { "0.9.4" }
        val pixel = gateway()
        assertNull(pixel.linkTakesSpam)
        assertEquals(State.pending, claim(pixel).state)
        assertEquals(both, pixel.poll().eligible)
        assertEquals(false, pixel.linkTakesSpam)
        val plain = encode(ready.report(challenge.nonce, version = "0.9.4")).decodeToString()
        val tail = ""","spam":{"sipCallId":"$SPAM_ID"}}"""
        for (given in listOf(emptySet(), setOf(CLOCK_FIELD, CALL_FIELD, FLOW_FIELD, RADIO_FIELD, BATTERY_FIELD), setOf("Spam", "spams"))) {
            accepts = given
            label()
            reports.clear()
            assertEquals(both, pixel.poll().eligible)
            assertFalse(reports.single(), reports.single().contains("spam"))
            assertEquals(SpamReports.NOT_ACCEPTED, spamLines.last())
            assertEquals(0, spam.waiting())
            assertEquals(false, pixel.linkTakesSpam)
        }
        accepts = setOf(SPAM_FIELD)
        label()
        assertEquals(listOf(0L), spamWakes.distinct())
        reports.clear()
        assertEquals(both, pixel.poll().eligible)
        assertEquals(true, pixel.linkTakesSpam)
        assertEquals(both, pixel.routes())
        assertEquals(plain.dropLast(1) + tail, reports.single())
        assertEquals(SpamReports.REPORTED, spamLines.last())
        // Once per call: the next report has none.
        reports.clear()
        assertEquals(both, pixel.poll().eligible)
        assertEquals(plain, reports.single())
        // With every other field Link accepts, still last and within the limit.
        accepts = setOf(CLOCK_FIELD, CALL_FIELD, FLOW_FIELD, RADIO_FIELD, BATTERY_FIELD, SPAM_FIELD)
        label()
        reports.clear()
        assertEquals(both, pixel.poll().eligible)
        assertTrue(reports.single().endsWith(tail))
        assertTrue(reports.single().length <= MAX_BYTES)
        // It never changes a route: what isn't ready stays closed with it.
        current = ready.copy(audio = Signal.needs_permission)
        label()
        assertEquals(Routes(false, true), pixel.poll().eligible)
        assertEquals(SpamReports.REPORTED, spamLines.last())
        fixedWords(spamLines)
    }

    /** A report with the label carries no call: a queued call waits for the next report. */
    @Test fun aReportWithTheLabelCarriesNoCall() {
        val queued = checkNotNull(checkNotNull(decode<Report>(fixture("report-flow"))).call)
        pendingCall = { queued }
        val pixel = gateway()
        assertEquals(State.pending, claim(pixel).state)
        assertEquals(both, pixel.poll().eligible)
        acknowledgedCalls.clear()
        accepts = setOf(CALL_FIELD, FLOW_FIELD, SPAM_FIELD)
        label()
        reports.clear()
        assertEquals(both, pixel.poll().eligible)
        val sent = checkNotNull(decode<Report>(reports.single().encodeToByteArray()))
        assertEquals(SPAM_ID, sent.spam?.sipCallId)
        assertNull(sent.call)
        assertTrue(acknowledgedCalls.isEmpty())
        reports.clear()
        assertEquals(both, pixel.poll().eligible)
        val next = checkNotNull(decode<Report>(reports.single().encodeToByteArray()))
        assertNull(next.spam)
        assertEquals(queued.seq, next.call?.seq)
        assertEquals(listOf(queued.seq), acknowledgedCalls)
    }

    /** Beside a command's outcome both go, the outcome first, with everything else but the call. */
    @Test fun theLabelGoesBesideACommandsOutcome() {
        appVersion = { "999.999.999-abcdefgh" }
        radio = { Radio(Service.emergency, 4, Rat.nr_nsa, RSRP_RANGE.first, RSRQ_RANGE.first, SINR_RANGE.first, false) }
        battery = { Battery(BatteryHealth.over_voltage, MAX_CYCLES, Care.on, 95) }
        clock = { Clock(MAX_CLOCK_MILLIS, MAX_CLOCK_MILLIS, MAX_CLOCK_MILLIS) }
        pendingCall = { checkNotNull(decode<Report>(fixture("report-flow"))).call }
        val result = CommandResult("0f1e2d3c4b5a6978", CommandOutcome.update_installing)
        outcome = { result }
        val pixel = gateway()
        assertEquals(State.pending, claim(pixel).state)
        assertEquals(both, pixel.poll().eligible)
        accepts = setOf(CLOCK_FIELD, CALL_FIELD, FLOW_FIELD, RADIO_FIELD, BATTERY_FIELD, COMMAND_FIELD, SPAM_FIELD)
        label()
        reports.clear()
        acknowledgedCalls.clear()
        assertEquals(both, pixel.poll().eligible)
        val raw = reports.single()
        assertTrue(raw.length <= MAX_BYTES)
        assertTrue(raw.indexOf("\"command\":") in 0 until raw.indexOf("\"spam\":"))
        val sent = checkNotNull(decode<Report>(raw.encodeToByteArray()))
        assertEquals(result.outcome, sent.command?.outcome)
        assertEquals(SPAM_ID, sent.spam?.sipCallId)
        assertNull(sent.call)
        assertNotNull(sent.radio)
        assertNotNull(sent.battery)
        assertTrue(acknowledgedCalls.isEmpty())
        assertEquals(SpamReports.REPORTED, spamLines.last())
        assertEquals("reported ${result.id}", careEvents.last())
    }

    /** Link refusing a report with both (400) refused the label: the outcome goes again, alone. */
    @Test fun aRefusedLabelKeepsTheCommandsOutcome() {
        val result = CommandResult("0f1e2d3c4b5a6978", CommandOutcome.update_installing)
        outcome = { result }
        var reportAnswer = 200
        val pixel = gateway(Transport { pair, path, token, body ->
            if (path == REPORT_PATH && reportAnswer != 200) {
                reports.add(body.decodeToString())
                Reply(reportAnswer)
            } else scripted.post(pair, path, token, body)
        })
        assertEquals(State.pending, claim(pixel).state)
        assertEquals(both, pixel.poll().eligible)
        accepts = setOf(COMMAND_FIELD, SPAM_FIELD)
        reportAnswer = 400
        label()
        careEvents.clear()
        reports.clear()
        assertEquals(State.retry, pixel.poll().state)
        val refused = checkNotNull(decode<Report>(reports.single().encodeToByteArray()))
        assertEquals(result.outcome, refused.command?.outcome)
        assertEquals(SPAM_ID, refused.spam?.sipCallId)
        assertEquals(SpamReports.REFUSED, spamLines.last())
        assertFalse(careEvents.toString(), careEvents.any { it.startsWith("reported") })
        reportAnswer = 200
        reports.clear()
        assertEquals(both, pixel.poll().eligible)
        val again = checkNotNull(decode<Report>(reports.single().encodeToByteArray()))
        assertEquals(result.outcome, again.command?.outcome)
        assertNull(again.spam)
        assertEquals("reported ${result.id}", careEvents.last())
        // Alone, a refused outcome still goes for good, so it can't keep the routes closed.
        careEvents.clear()
        reportAnswer = 400
        assertEquals(State.retry, pixel.poll().state)
        assertEquals("reported ${result.id}", careEvents.last())
    }

    /**
     * Each answer as the contract says: a transport error, 5xx, 429 or 409 try again after a second;
     * 400, another refusal and a 202 poll drop the label. Either way the poll itself goes on as before.
     */
    @Test fun eachAnswerDropsTheLabelOrTriesAgain() {
        var pollAnswer = 200
        var reportAnswer = 200
        val pixel = gateway(Transport { pair, path, token, body ->
            val answer = when (path) {
                POLL_PATH -> pollAnswer
                REPORT_PATH -> reportAnswer
                else -> 200
            }
            when (answer) {
                200 -> scripted.post(pair, path, token, body)
                NO_ANSWER -> throw IOException("private")
                else -> {
                    if (path == REPORT_PATH) reports.add(body.decodeToString())
                    Reply(answer)
                }
            }
        })
        assertEquals(State.pending, claim(pixel).state)
        assertEquals(both, pixel.poll().eligible)
        accepts = setOf(SPAM_FIELD)
        for ((poll, report, dropped) in listOf(
            Triple(NO_ANSWER, 200, null), Triple(503, 200, null), Triple(500, 200, null), Triple(429, 200, null),
            Triple(200, NO_ANSWER, null), Triple(200, 409, null), Triple(200, 429, null), Triple(200, 502, null),
            Triple(202, 200, SpamReports.REFUSED), Triple(400, 200, SpamReports.REFUSED),
            Triple(200, 400, SpamReports.REFUSED), Triple(200, 403, SpamReports.REFUSED),
        )) {
            val case = "poll $poll, report $report"
            pollAnswer = poll
            reportAnswer = report
            label()
            spamLines.clear()
            spamWakes.clear()
            // Like any exchange that fails: both routes close until a fresh one succeeds.
            assertEquals(case, State.retry, pixel.poll().state)
            assertEquals(case, Routes.OFF, pixel.routes())
            pollAnswer = 200
            reportAnswer = 200
            if (dropped != null) {
                assertEquals(case, listOf(dropped), spamLines)
                assertTrue(case, spamWakes.isEmpty())
                assertEquals(case, 0, spam.waiting())
                continue
            }
            assertTrue(case, spamLines.isEmpty())
            assertEquals(case, listOf(1_000L), spamWakes)
            // Not before its second, then a fresh poll carries it.
            now += 999
            reports.clear()
            assertEquals(case, both, pixel.poll().eligible)
            assertFalse(case, reports.single().contains("spam"))
            now += 1
            reports.clear()
            assertEquals(case, both, pixel.poll().eligible)
            assertTrue(case, reports.single().contains(SPAM_ID))
            assertEquals(case, listOf(SpamReports.REPORTED), spamLines)
        }
        fixedWords(spamLines)
    }

    /**
     * A label's exchange is an exchange like any other: when Link's challenge turned both routes off
     * and the report then got 409, nothing stays open that Link closed.
     */
    @Test fun aLabelsFailedExchangeKeepsNothingOpen() {
        var reportAnswer = 200
        val pixel = gateway(Transport { pair, path, token, body ->
            if (path == REPORT_PATH && reportAnswer != 200) Reply(reportAnswer) else scripted.post(pair, path, token, body)
        })
        assertEquals(State.pending, claim(pixel).state)
        assertEquals(both, pixel.poll().eligible)
        accepts = setOf(SPAM_FIELD)
        switches = Routes(false, false)
        reportAnswer = 409
        label()
        val status = pixel.poll()
        assertEquals(State.retry, status.state)
        assertEquals(Routes.OFF, status.eligible)
        assertEquals(Routes.OFF, pixel.routes())
        assertNull(pixel.refreshVoice())
    }

    /** At most four tries: after 1, 2 and 4 seconds, then the label goes. */
    @Test fun fourTriesAtMost() {
        var reportAnswer = 200
        val pixel = gateway(Transport { pair, path, token, body ->
            if (path == REPORT_PATH && reportAnswer != 200) {
                reports.add(body.decodeToString())
                Reply(reportAnswer)
            } else scripted.post(pair, path, token, body)
        })
        assertEquals(State.pending, claim(pixel).state)
        assertEquals(both, pixel.poll().eligible)
        reportAnswer = 503
        accepts = setOf(SPAM_FIELD)
        label()
        spamWakes.clear()
        reports.clear()
        repeat(4) {
            pixel.poll()
            now += spamWakes.lastOrNull() ?: 0
        }
        assertEquals(4, reports.count { SPAM_ID in it })
        assertEquals(listOf(1_000L, 2_000L, 4_000L), spamWakes)
        assertEquals(SpamReports.TIMED_OUT, spamLines.last())
        reportAnswer = 200
        reports.clear()
        assertEquals(both, pixel.poll().eligible)
        assertFalse(reports.single().contains("spam"))
    }

    /** 401 on either request ends the pairing and its labels; so does forgetting it. */
    @Test fun unpairingDropsTheLabel() {
        for (path in listOf(POLL_PATH, REPORT_PATH)) {
            var refuse = false
            val pixel = gateway(Transport { pair, at, token, body ->
                if (refuse && at == path) Reply(401) else scripted.post(pair, at, token, body)
            })
            assertEquals(State.pending, claim(pixel).state)
            assertEquals(both, pixel.poll().eligible)
            accepts = setOf(SPAM_FIELD)
            label()
            // A second label still waiting for its INVITE goes too.
            label(null)
            spamLines.clear()
            refuse = true
            assertEquals(path, State.rejected, pixel.poll().state)
            assertNull(store.read())
            assertEquals(path, 0, spam.waiting())
            assertEquals(path, listOf(SpamReports.REFUSED, SpamReports.REFUSED), spamLines)
        }
        val pixel = gateway()
        assertEquals(State.pending, claim(pixel).state)
        assertEquals(both, pixel.poll().eligible)
        label(null)
        spamLines.clear()
        assertEquals(State.empty, pixel.forget().state)
        assertEquals(listOf(SpamReports.REFUSED), spamLines)
        assertEquals(0, spam.waiting())
    }

    /** Fixed words only: never a Call-ID. */
    private fun fixedWords(seen: List<String>) {
        val fixed = setOf(SpamReports.SEEN, SpamReports.REPORTED, SpamReports.NO_CALL_ID, SpamReports.NOT_ACCEPTED,
            SpamReports.REFUSED, SpamReports.TIMED_OUT)
        seen.forEach { assertTrue(it, it in fixed) }
    }

    @Test fun linkListsTheFieldsItAcceptsInAHeader() {
        val parser = LinkConnection()
        fun accepted(header: String?) = parser.response(("HTTP/1.1 200 OK\r\nCache-Control: no-store\r\n" +
            "Content-Type: application/json\r\n" + (header?.let { "$it\r\n" } ?: "") + "Content-Length: 2\r\n\r\n{}")
            .byteInputStream()).accepts
        assertEquals(emptySet<String>(), accepted(null))
        for (header in listOf("Link-Gateway-Accepts: clock", "link-gateway-accepts:clock", "LINK-GATEWAY-ACCEPTS:  clock  ",
            "Link-Gateway-Accepts: other , clock", "Link-Gateway-Accepts: clock,later-1")) {
            assertTrue(header, CLOCK_FIELD in accepted(header))
        }
        assertEquals(setOf("other", "clock"), accepted("Link-Gateway-Accepts: other , clock"))
        // An exact lowercase token only. Anything malformed lists nothing, and the reply still counts.
        for (header in listOf("Link-Gateway-Accepts: Clock", "Link-Gateway-Accepts: clocks", "Link-Gateway-Accepts:",
            "Link-Gateway-Accepts: clock;q=1", "Link-Gateway-Accepts: clock,,other", "Link-Gateway-Accepts: \"clock\"",
            "Link-Gateway-Accept: clock", "X-Link-Gateway-Accepts: clock")) {
            assertFalse(header, CLOCK_FIELD in accepted(header))
        }
        val refused = parser.response("HTTP/1.1 202 Accepted\r\nCache-Control: no-store\r\nLink-Gateway-Accepts: clock\r\nContent-Length: 0\r\n\r\n".byteInputStream())
        assertEquals(202, refused.status)
    }

    @Test fun noSilentReplacementOrTransmissionBeforeCommit() {
        val pixel = gateway()
        wall = invitation.expires
        assertEquals(State.invalidInvite, claim(pixel).state)
        // More than the clock slack behind Link: refused before anything is saved or sent.
        wall = invitation.expires - INVITE_SECONDS - CLOCK_SLACK_SECONDS - 1
        assertEquals(State.invalidInvite, claim(pixel).state)
        wall = invitation.expires - 1
        current = Readiness(Selection.missing)
        assertEquals(State.missingSim, claim(pixel).state)
        current = ready
        disk.fail = true
        assertEquals(State.storageError, claim(pixel).state)
        assertTrue(requests.isEmpty())
        disk.fail = false
        assertEquals(State.pending, claim(pixel).state)
        val saved = disk.data
        assertEquals(State.storageError, claim(pixel).state)
        assertSame(saved, disk.data)
        assertEquals(1, requests.size)
    }

    @Test fun noReplayOrReuseAfterLossTimeoutOrDisconnect() {
        val pixel = gateway()
        intercept = { throw IOException("private") }
        assertEquals(State.retry, claim(pixel).state)
        assertNotNull(disk.data)
        repeat(8) { assertEquals(State.retry, pixel.poll().state) }
        assertEquals(60_000L, pixel.nextDelayMillis)
        intercept = {}
        assertEquals(both, pixel.poll().eligible)
        assertEquals(10_000L, pixel.nextDelayMillis)
        assertEquals(1, requests.count { it == CLAIM_PATH })
        now += 30_000
        assertEquals(Routes.OFF, pixel.routes())
        intercept = { if (it == REPORT_PATH) now += 30_000 }
        assertEquals(Routes.OFF, pixel.poll().eligible)
        intercept = { if (it == REPORT_PATH) pixel.disconnect() }
        assertEquals(Routes.OFF, pixel.poll().eligible)
        intercept = { if (it == REPORT_PATH) throw IOException("private") }
        assertEquals(State.retry, pixel.poll().state)
        intercept = {}
        assertEquals(both, pixel.poll().eligible)
        assertEquals(listOf(REPORT_PATH, POLL_PATH, REPORT_PATH), requests.takeLast(3))
        pixel.disconnect()
        assertEquals(Routes.OFF, pixel.routes())
    }

    @Test fun localEvidenceAndAcknowledgementOnlyNarrowRoutes() {
        val pixel = gateway()
        claim(pixel)
        switches = Routes.OFF
        assertEquals(Routes.OFF, pixel.poll().eligible)
        switches = both
        acknowledgement = Routes(false, true)
        assertEquals(acknowledgement, pixel.poll().eligible)
        acknowledgement = both
        intercept = { if (it == POLL_PATH) current = ready.copy(audio = Signal.unknown) }
        assertEquals(Routes(false, true), pixel.poll().eligible)
        current = ready
        assertEquals(Routes(false, true), pixel.routes())
        current = ready.copy(sms = Signal.needs_permission)
        assertEquals(Routes.OFF, pixel.routes())
        intercept = {}
        assertEquals(Routes(true, false), pixel.poll().eligible)
        current = ready.copy(selection = Selection.missing)
        assertEquals(Routes.OFF, pixel.poll().eligible)
        current = ready.copy(selection = Selection.changed)
        intercept = { if (it == REPORT_PATH) throw IOException() }
        assertEquals(State.retry, pixel.poll().state)
        current = ready
        intercept = {}
        assertEquals(State.changed, gateway().poll().state)
        assertNull(disk.data)
    }

    @Test fun faultOnlyGoesToAnAcceptingLink() {
        val pixel = gateway()
        admitted(pixel)
        pendingCall = { CallReport(1, CallDirection.inbound, CallEnd.normal, 100, 8000, 0, fault = "network") }
        for (supported in listOf(false, true, false)) {
            accepts = if (supported) setOf(CALL_FIELD, MEDIA_FEATURE) else setOf(CALL_FIELD)
            assertEquals(both, pixel.poll().eligible)
            val call = checkNotNull(decode<Report>(reports.last().encodeToByteArray())?.call)
            assertEquals(CallEnd.normal, call.end)
            assertEquals(if (supported) "network" else null, call.fault)
        }
    }

    @Test fun mediaReadinessUsesOnlyNegotiatedPinnedTransport() {
        val id = "3b2f6c1e-8d4a-4f7b-9c2e-5a1d0e6f7b8c"
        val binding = checkNotNull(decode<Poll>(fixture("poll"))).binding
        assertArrayEquals(fixture("media"), encode(MediaReady.forCall(binding, id)))
        var sends = 0
        val pixel = gateway(Transport { pair, path, token, body ->
            if (path != MEDIA_PATH) return@Transport scripted.post(pair, path, token, body)
            assertEquals(pair.claim.credential, token)
            assertArrayEquals(encode(MediaReady.forCall(pair.claim.binding, id)), body)
            Reply(if (++sends == 1) 409 else 202)
        })
        val session = admitted(pixel)
        pixel.reportMediaReady(session, id)
        assertEquals(0, sends)
        accepts = setOf(MEDIA_FEATURE)
        assertEquals(both, pixel.poll().eligible)
        pixel.reportMediaReady(session, id)
        assertEquals(2, sends)
        assertEquals(both, pixel.routes())
        online = false
        pixel.reportMediaReady(session, id)
        assertEquals(2, sends)
    }

    /** A paired Pixel with both routes and a current voice profile, after one poll at [now]. */
    private fun admitted(pixel: PixelGateway): VoiceSession {
        assertEquals(State.pending, claim(pixel).state)
        assertEquals(both, pixel.poll().eligible)
        return checkNotNull(pixel.refreshVoice()).also { assertTrue(pixel.stillAdmitted(it)) }
    }

    /**
     * The 15 December missed call: a call arriving while a routine poll or recheck runs meets the last
     * acknowledgement, never a gap. Each round trip and each sample inside one still admits it.
     */
    @Test fun aCallArrivingDuringAPollOrRecheckMeetsTheLastAcknowledgement() {
        val pixel = gateway()
        val session = admitted(pixel)
        val seen = mutableListOf<String>()
        intercept = { seen += "$it ${pixel.stillAdmitted(session)}" }
        sampling = { seen += "sample ${pixel.stillAdmitted(session)}" }
        now += 9_000
        assertEquals(both, pixel.poll().eligible)
        // The SIM check, the challenge, the poll's sample, the report and the recheck after it.
        assertEquals(listOf("sample true", "$POLL_PATH true", "sample true", "$REPORT_PATH true", "sample true"), seen)
        assertTrue(pixel.stillAdmitted(session))
        // The recheck before each use, and canCall's, keep it while they sample too.
        seen.clear()
        assertEquals(both, pixel.routes())
        assertTrue(pixel.canCall(session))
        assertEquals(listOf("sample true", "sample true"), seen)
        // Texts still see only what a poll finished with: the SMS worker waits for the monitor.
        assertTrue(pixel.stillAdmitted(session))
    }

    /** The last acknowledgement still expires on time, even while a slow poll holds it. */
    @Test fun theLastAcknowledgementStillExpiresDuringASlowPoll() {
        val pixel = gateway()
        val session = admitted(pixel)
        val seen = mutableListOf<Boolean>()
        now += 20_000
        intercept = {
            when (it) {
                POLL_PATH -> now = REPORT_MILLIS - 1
                REPORT_PATH -> now = REPORT_MILLIS
            }
            seen += pixel.stillAdmitted(session)
        }
        assertEquals(both, pixel.poll().eligible)
        assertEquals(listOf(true, false), seen)
        // The fresh acknowledgement from that poll admits calls again.
        assertTrue(pixel.stillAdmitted(session))
        // A recheck can't revive an expired one either: it ends while it samples.
        intercept = {}
        seen.clear()
        now += REPORT_MILLIS
        sampling = { seen += pixel.stillAdmitted(session) }
        assertEquals(Routes.OFF, pixel.routes())
        assertEquals(listOf(false), seen)
        assertFalse(pixel.stillAdmitted(session))
    }

    /**
     * Each definite loss a poll finds closes calls at once, before it goes on; [at] is where an arriving
     * call is checked inside the poll (null: only after it). Every loss leaves nothing behind after it.
     */
    private fun lossDuringPoll(name: String, at: String?, expected: State, transport: Transport = scripted, setup: () -> Unit) {
        disk.data = null
        disk.secret = null
        switches = both
        current = ready
        online = true
        intercept = {}
        sampling = {}
        val pixel = gateway(transport)
        val session = admitted(pixel)
        var seen: Boolean? = null
        setup()
        if (at != null) {
            val before = intercept
            intercept = { path -> before(path); if (path == at && seen == null) seen = pixel.stillAdmitted(session) }
        }
        assertEquals(name, expected, pixel.poll().state)
        if (at != null) assertEquals(name, false, seen)
        assertFalse(name, pixel.stillAdmitted(session))
        intercept = {}
        sampling = {}
    }

    @Test fun aDefiniteLossClosesCallsAtOnceDuringAPoll() {
        // Link's switch for calls is off in the fresh challenge: closed before the sample and report.
        lossDuringPoll("calls off", REPORT_PATH, State.paired) { switches = Routes(false, true) }
        // Fresh evidence narrows calls: closed before the report goes.
        lossDuringPoll("narrowed", REPORT_PATH, State.paired) {
            intercept = { if (it == POLL_PATH) current = ready.copy(audio = Signal.unknown) }
        }
        // The SIM changed in the poll's sample: the pairing ends, and calls with it at once.
        lossDuringPoll("changed in sample", REPORT_PATH, State.changed) {
            intercept = { if (it == POLL_PATH) current = Readiness(Selection.changed) }
        }
        // A SIM change seen before the poll goes to Link.
        lossDuringPoll("changed before", POLL_PATH, State.changed) { current = Readiness(Selection.changed) }
        // Leaving home Wi-Fi mid-poll.
        lossDuringPoll("offline", POLL_PATH, State.retry) { intercept = { if (it == POLL_PATH) online = false } }
        // A sample that throws ends the poll and the acknowledgement.
        lossDuringPoll("sample fails", null, State.storageError) { sampling = { error("private") } }
        // Link fails the report, or refuses this Pixel: nothing is left after either.
        var reports = 0
        lossDuringPoll("report fails", null, State.retry, Transport { pair, path, token, body ->
            if (path == REPORT_PATH && ++reports > 1) Reply(500) else scripted.post(pair, path, token, body)
        }) {}
        var polls = 0
        lossDuringPoll("revoked", null, State.rejected, Transport { pair, path, token, body ->
            if (path == POLL_PATH && ++polls > 1) Reply(401) else scripted.post(pair, path, token, body)
        }) {}
    }

    /**
     * A SIM that isn't the paired one for certain as a poll starts closes calls before anything else:
     * missing or uncertain, before Link is asked; changed, before its record is even written.
     */
    @Test fun aSimNotMatchedAsAPollStartsClosesCallsFirst() {
        for (selection in listOf(Selection.missing, Selection.unverified)) {
            lossDuringPoll(selection.name, POLL_PATH, State.paired) { current = ready.copy(selection = selection) }
        }
        disk.data = null
        disk.secret = null
        current = ready
        val pixel = gateway()
        val session = admitted(pixel)
        var written: Boolean? = null
        disk.replacing = { if (written == null) written = pixel.stillAdmitted(session) }
        current = Readiness(Selection.changed)
        try {
            assertEquals(State.changed, pixel.poll().state)
        } finally { disk.replacing = {} }
        assertEquals("closed before the changed pairing is written", false, written)
        assertFalse(pixel.stillAdmitted(session))
    }

    /**
     * Texts finding the SIM missing or uncertain close calls until a poll finds it again; finding it changed
     * closes them at once, before the changed pairing is written.
     */
    @Test fun textsFindingTheSimLostCloseCallsFirst() {
        val pixel = gateway()
        val session = admitted(pixel)
        for (selection in listOf(Selection.missing, Selection.unverified)) {
            current = ready.copy(selection = selection)
            assertEquals(selection.name, SmsOutcome.skipped, outcome(pixel))
            assertFalse(selection.name, pixel.stillAdmitted(session))
            current = ready
            assertEquals(both, pixel.poll().eligible)
            assertTrue(selection.name, pixel.stillAdmitted(session))
        }
        var written: Boolean? = null
        disk.replacing = { if (written == null) written = pixel.stillAdmitted(session) }
        current = Readiness(Selection.changed)
        try {
            assertEquals(SmsOutcome.skipped, outcome(pixel))
        } finally { disk.replacing = {} }
        assertEquals("closed before the changed pairing is written", false, written)
        assertFalse(pixel.stillAdmitted(session))
        assertEquals(Saved.changed, pixel.local().saved)
    }

    /**
     * Link refusing a report (400), or answering it with calls off, closes calls before what the report
     * carried is marked delivered: an arriving call meets the closed acknowledgement while a mark is written.
     */
    @Test fun aReportsAnswerClosesCallsBeforeItsPartsAreMarkedDelivered() {
        var refuse = false
        val seen = mutableListOf<Boolean>()
        lateinit var session: VoiceSession
        lateinit var pixel: PixelGateway
        pixel = PixelGateway(store, object : Evidence by evidence {
            override fun commandReported(id: String) { seen += pixel.stillAdmitted(session) }
        }, { now }, { wall }, Transport { pair, path, token, body ->
            if (path == REPORT_PATH && refuse) Reply(400) else scripted.post(pair, path, token, body)
        })
        session = admitted(pixel)
        accepts = setOf(COMMAND_FIELD)
        outcome = { CommandResult("0f1e2d3c4b5a6978", CommandOutcome.done) }
        refuse = true
        assertEquals(State.retry, pixel.poll().state)
        assertEquals("refused: closed before the outcome is dropped", listOf(false), seen)
        refuse = false
        outcome = { null }
        assertEquals(both, pixel.poll().eligible)
        session = checkNotNull(pixel.refreshVoice())
        assertTrue(pixel.stillAdmitted(session))
        outcome = { CommandResult("0f1e2d3c4b5a6978", CommandOutcome.done) }
        acknowledgement = Routes(false, true)
        assertEquals(Routes(false, true), pixel.poll().eligible)
        assertEquals("calls off: closed before the outcome is marked", listOf(false, false), seen)
        assertFalse(pixel.stillAdmitted(session))
    }

    /** A disconnect from another thread mid-poll fences an arriving call at once. */
    @Test fun aDisconnectDuringAPollFencesArrivingCallsAtOnce() {
        val pixel = gateway()
        val session = admitted(pixel)
        var seen: Boolean? = null
        intercept = { if (it == POLL_PATH) { pixel.disconnect(); seen = pixel.stillAdmitted(session) } }
        assertEquals(State.retry, pixel.poll().state)
        assertEquals(false, seen)
        intercept = {}
        assertEquals(both, pixel.poll().eligible)
    }

    /** The recheck: its sample doesn't open a gap, and what fresh evidence takes away goes at once. */
    @Test fun aRecheckKeepsTheAcknowledgementWhileItSamplesAndNarrowsAtOnce() {
        val pixel = gateway()
        val session = admitted(pixel)
        var seen: Boolean? = null
        sampling = {
            seen = pixel.stillAdmitted(session)
            current = ready.copy(incomingSip = Signal.unavailable)
        }
        assertEquals(Routes(false, true), pixel.routes())
        assertEquals(true, seen)
        assertFalse(pixel.stillAdmitted(session))
        // A loss can close a route but never open one, even when the evidence comes back.
        sampling = {}
        current = ready
        assertEquals(Routes(false, true), pixel.routes())
        assertFalse(pixel.stillAdmitted(session))
        // A SIM change in the recheck's sample ends the pairing and the acknowledgement.
        assertEquals(both, pixel.poll().eligible)
        assertTrue(pixel.stillAdmitted(session))
        current = Readiness(Selection.changed)
        assertEquals(Routes.OFF, pixel.routes())
        assertFalse(pixel.stillAdmitted(session))
        current = ready
        assertEquals(State.changed, pixel.poll().state)
    }

    @Test fun offlineSimChangeSurvivesRestartAndReturnOfOriginalSim() {
        val pixel = gateway()
        claim(pixel)
        assertEquals(both, pixel.poll().eligible)
        pixel.disconnect()
        current = Readiness(Selection.changed)
        intercept = { throw IOException() }
        assertEquals(State.retry, pixel.poll().state)
        assertEquals(Routes.OFF, pixel.routes())

        current = ready
        intercept = {}
        val restarted = PixelGateway(PairingStore(disk), evidence, { now }, { wall }, scripted)
        val result = restarted.poll()
        assertEquals(Routes.OFF, result.eligible)
        assertEquals(State.changed, result.state)
        assertEquals(listOf(POLL_PATH, REPORT_PATH), requests.takeLast(2))
        assertEquals(State.empty, restarted.poll().state)
    }

    @Test fun changeDuringFailedExchangeAlsoInvalidatesPairing() {
        val pixel = gateway()
        for (path in listOf(POLL_PATH, REPORT_PATH)) {
            assertEquals(State.pending, claim(pixel).state)
            assertEquals(both, pixel.poll().eligible)
            intercept = {
                if (it == path) {
                    current = Readiness(Selection.changed)
                    pixel.disconnect()
                    throw IOException()
                }
            }
            assertEquals(State.retry, pixel.poll().state)
            current = ready
            intercept = {}
            assertEquals(State.changed, pixel.poll().state)
            assertNull(disk.data)
        }
    }

    @Test fun uncertainSelectionWhileOfflineDoesNotRevokePairing() {
        val pixel = gateway()
        claim(pixel)
        assertEquals(both, pixel.poll().eligible)
        intercept = { throw IOException() }
        for (selection in listOf(Selection.missing, Selection.unverified)) {
            current = Readiness(selection)
            assertEquals(State.retry, pixel.poll().state)
            assertEquals(Routes.OFF, pixel.routes())
        }
        current = ready
        intercept = {}
        assertEquals(both, pixel.poll().eligible)
    }

    @Test fun aClaimWithoutReplySaysWhetherNothingAnsweredOrItWasntLink() {
        // The pin check fails inside the handshake, wrapped like JSSE wraps a trust manager's refusal.
        val wrongServer = gateway(Transport { _, _, _, _ ->
            throw javax.net.ssl.SSLHandshakeException("alert").apply { initCause(java.security.cert.CertificateException()) }
        })
        assertEquals(State.retry, claim(wrongServer).state)
        assertEquals(NoReply.notLink, wrongServer.noReply)
        // A poll that nothing answers replaces it: the latest request decides.
        val silent = gateway(Transport { _, _, _, _ -> throw java.net.SocketTimeoutException() })
        assertEquals(State.retry, silent.poll().state)
        assertEquals(NoReply.noAnswer, silent.noReply)
        // Any reply clears it, even a pending one.
        val answered = gateway(Transport { _, _, _, _ -> Reply(202) })
        answered.poll()
        assertNull(answered.noReply)
        // An ordinary claim that Link answers never shows a failure.
        store.erase()
        val ordinary = gateway()
        assertEquals(State.pending, claim(ordinary).state)
        assertNull(ordinary.noReply)
    }

    @Test fun pendingPollCannotKeepComparisonAfterSimChange() {
        val pixel = gateway()
        claim(pixel)
        assertNotNull(pixel.comparison())
        current = Readiness(Selection.changed)
        val pending = gateway(Transport { _, _, _, _ -> Reply(202) })
        assertEquals(State.retry, pending.poll().state)
        assertNull(pending.comparison())
        current = ready
        assertEquals(State.changed, pixel.poll().state)
    }

    @Test fun failedChangeWriteDuringPollCannotRestorePairing() = failedChangeWrite(atUse = false)

    @Test fun failedChangeWriteAtUseCannotRestorePairing() = failedChangeWrite(atUse = true)

    @Test fun changedOnFirstConfirmedPollCannotRestoreEvenIfCiphertextRemains() {
        val pixel = gateway()
        assertEquals(State.pending, claim(pixel).state)
        disk.fail = true
        disk.failDelete = true
        intercept = {
            if (it == POLL_PATH) current = Readiness(Selection.changed)
            if (it == REPORT_PATH) throw IOException()
        }
        assertEquals(State.retry, pixel.poll().state)
        assertNull(disk.secret)
        assertNotNull(disk.data)

        current = ready
        disk.fail = false
        disk.failDelete = false
        intercept = {}
        val restarted = PixelGateway(PairingStore(disk), evidence, { now }, { wall }, scripted)
        assertEquals(State.storageError, restarted.poll().state)
        assertEquals(Routes.OFF, restarted.routes())
        assertNull(disk.secret)
    }

    private fun failedChangeWrite(atUse: Boolean) {
        val pixel = gateway()
        assertEquals(State.pending, claim(pixel).state)
        assertEquals(both, pixel.poll().eligible)
        disk.fail = true
        current = Readiness(Selection.changed)
        intercept = { if (it == REPORT_PATH) throw IOException() }
        if (atUse) assertEquals(Routes.OFF, pixel.routes())
        else assertEquals(Routes.OFF, pixel.poll().eligible)

        // The original SIM returns before Link learns about the change.
        disk.fail = false
        current = ready
        intercept = {}
        val restarted = PixelGateway(PairingStore(disk), evidence, { now }, { wall }, scripted)
        assertEquals(Routes.OFF, restarted.poll().eligible)
        assertEquals(Routes.OFF, restarted.routes())
        assertNull(disk.secret)
        assertNull(disk.data)
    }

    @Test fun failedChangeWriteCanOnlyReportRevocationOnReconnect() {
        val pixel = gateway()
        claim(pixel)
        assertEquals(both, pixel.poll().eligible)
        disk.fail = true
        current = Readiness(Selection.changed)
        assertEquals(Routes.OFF, pixel.routes())
        current = ready
        intercept = { if (it == REPORT_PATH) throw IOException() }
        assertEquals(State.retry, pixel.poll().state)
        assertNull(disk.secret)
        assertNull(disk.data)
        intercept = {}
        assertEquals(State.changed, pixel.poll().state)
        assertEquals(listOf(POLL_PATH, REPORT_PATH, POLL_PATH, REPORT_PATH), requests.takeLast(4))
        assertEquals(State.empty, pixel.poll().state)
    }

    @Test fun smsChecksAgainAfterWaitingAndNeverNeedsVoice() {
        val journal = SmsJournal(Storage())
        val sms = object : NativeSms {
            override fun divide(subscription: Int, text: String): List<String> = error("division without permission")
            override fun submit(subscription: Int, recipient: String, parts: List<String>,
                callbacks: List<PartCallbacks>, authorized: () -> Boolean) = error("unauthorized submission")
        }
        var requests = 0
        val pixel = gateway(Transport { pair, path, token, body ->
            if (path == SMS_NEXT_PATH) {
                requests++
                current = ready.copy(sms = Signal.needs_permission)
                val raw = fixture("sms-command").decodeToString()
                    .replace(checkNotNull(decode<Poll>(fixture("poll"))).binding, pair.claim.binding)
                Reply(200, raw.encodeToByteArray())
            } else scripted.post(pair, path, token, body)
        })
        claim(pixel)
        assertEquals(both, pixel.poll().eligible)
        pixel.exchangeSms(journal, sms)
        assertEquals(Routes(true, false), pixel.routes())
        pixel.exchangeSms(journal, sms)
        // Before the first unlock: no journal, so no request either.
        unlocked = false
        current = ready.copy(sms = Signal.needs_unlock)
        assertEquals(Routes(true, false), pixel.poll().eligible)
        pixel.exchangeSms(journal, sms)
        unlocked = true
        current = ready
        assertEquals(both, pixel.poll().eligible)
        now += REPORT_MILLIS
        assertTrue(runCatching { pixel.exchangeSms(journal, sms) }.isFailure)
        assertEquals(1, requests)
    }

    @Test fun disputedRefusalIsReportedBeforePollingForAnotherCommand() {
        val smsDisk = Storage()
        val journal = SmsJournal(smsDisk)
        var polls = 0
        val results = mutableListOf<SmsSend>()
        val pixel = gateway(Transport { pair, path, token, body ->
            when (path) {
                SMS_NEXT_PATH -> {
                    polls++
                    val raw = fixture("sms-command").decodeToString()
                        .replace(checkNotNull(decode<Poll>(fixture("poll"))).binding, pair.claim.binding)
                    if (polls == 1) Reply(200, raw.encodeToByteArray()) else Reply(202)
                }
                SMS_RESULT_PATH -> {
                    results += checkNotNull(decode<SmsResult>(body)).send
                    Reply(if (results.size == 2) 409 else 202)
                }
                else -> scripted.post(pair, path, token, body)
            }
        })
        claim(pixel)
        assertEquals(both, pixel.poll().eligible)
        val pair = checkNotNull(store.read())
        lateinit var part: PartCallbacks
        val sms = object : NativeSms {
            override fun divide(subscription: Int, text: String) = listOf(text)
            override fun submit(subscription: Int, recipient: String, parts: List<String>,
                callbacks: List<PartCallbacks>, authorized: () -> Boolean) {
                part = callbacks.single()
                journal.callback(pair, part.sent, send = SmsSend.failed)
            }
        }
        pixel.exchangeSms(journal, sms)
        assertTrue(journal.pending(pair).isEmpty())
        journal.callback(pair, part.delivered, delivery = SmsDelivery.delivered)
        assertTrue(runCatching { pixel.exchangeSms(SmsJournal(smsDisk), sms) }.isFailure)
        assertEquals(Routes(true, false), pixel.routes())
        assertEquals(both, pixel.poll().eligible)
        pixel.exchangeSms(SmsJournal(smsDisk), sms)
        assertEquals(1, polls)
        assertEquals(listOf(SmsSend.failed, SmsSend.uncertain, SmsSend.uncertain), results)
        assertTrue(journal.pending(pair).isEmpty())
        pixel.exchangeSms(journal, sms)
        assertEquals(2, polls)
    }

    @Test fun lateSmsRejectionCannotEraseOrPauseANewPairing() {
        lateinit var pixel: PixelGateway
        val delayed = Transport { pair, path, token, body ->
            if (path == SMS_NEXT_PATH) {
                assertEquals(State.empty, pixel.forget().state)
                assertEquals(State.pending, claim(pixel).state)
                assertEquals(both, pixel.poll().eligible)
                assertNotEquals(pair.claim.binding, store.read()?.claim?.binding)
                Reply(401)
            } else scripted.post(pair, path, token, body)
        }
        pixel = PixelGateway(store, evidence, { now }, { wall }, delayed) { fail("stale rejection") }
        claim(pixel)
        assertEquals(both, pixel.poll().eligible)
        assertEquals(SmsOutcome.skipped, outcome(pixel))
        assertEquals(Saved.paired, pixel.local().saved)
        assertEquals(both, pixel.routes())
        assertEquals(both, pixel.poll().eligible)
    }

    @Test fun failedSmsExchangeClosesOnlyTextsUntilFreshReport() {
        val pixel = gateway(Transport { pair, path, token, body ->
            if (path == SMS_NEXT_PATH) throw IOException("sensitive")
            scripted.post(pair, path, token, body)
        })
        val native = object : NativeSms {
            override fun divide(subscription: Int, text: String): List<String> = error("unexpected command")
            override fun submit(subscription: Int, recipient: String, parts: List<String>,
                callbacks: List<PartCallbacks>, authorized: () -> Boolean) = error("unexpected submission")
        }
        claim(pixel)
        assertEquals(both, pixel.poll().eligible)
        val failure = runCatching { pixel.exchangeSms(SmsJournal(Storage()), native) }.exceptionOrNull()
        assertTrue(failure != null && !failure.toString().contains("sensitive"))
        assertEquals(Routes(true, false), pixel.routes())
        assertEquals(both, pixel.poll().eligible)
    }

    private val noCommands = object : NativeSms {
        override fun divide(subscription: Int, text: String): List<String> = error("unexpected command")
        override fun submit(subscription: Int, recipient: String, parts: List<String>,
            callbacks: List<PartCallbacks>, authorized: () -> Boolean) = error("unexpected submission")
    }

    private fun outcome(pixel: PixelGateway, journal: SmsJournal = SmsJournal(Storage())): SmsOutcome =
        try { pixel.exchangeSms(journal, noCommands) } catch (e: SmsUnavailable) {
            assertEquals("SMS unavailable", e.message)
            e.outcome
        }

    @Test fun eachSmsExitHasItsOwnOutcomeWithoutACause() {
        var answer: () -> Reply = { Reply(202) }
        val pixel = gateway(Transport { pair, path, token, body ->
            if (path == SMS_NEXT_PATH) answer() else scripted.post(pair, path, token, body)
        })
        // No acknowledged poll, then no pairing at all.
        assertEquals(SmsOutcome.skipped, outcome(pixel))
        claim(pixel)
        assertEquals(SmsOutcome.skipped, outcome(pixel))
        assertEquals(both, pixel.poll().eligible)
        assertEquals(SmsOutcome.exchanged, outcome(pixel))
        // Before the first unlock, or a newer poll or disconnect: nothing was asked of Link.
        unlocked = false
        assertEquals(SmsOutcome.skipped, outcome(pixel))
        unlocked = true
        pixel.disconnect()
        assertEquals(SmsOutcome.skipped, outcome(pixel))
        // Texts off at Link.
        switches = Routes(true, false)
        assertEquals(Routes(true, false), pixel.poll().eligible)
        assertEquals(SmsOutcome.skipped, outcome(pixel))
        switches = both
        // The route closes just before a request: closed, not failing.
        assertEquals(both, pixel.poll().eligible)
        now += REPORT_MILLIS
        assertEquals(SmsOutcome.skipped, outcome(pixel))
        // A request that doesn't complete, or an unexpected reply.
        assertEquals(both, pixel.poll().eligible)
        answer = { throw IOException("+31612345678") }
        assertEquals(SmsOutcome.failed, outcome(pixel))
        assertEquals(both, pixel.poll().eligible)
        answer = { Reply(500) }
        assertEquals(SmsOutcome.failed, outcome(pixel))
        // The journal can't be read or written.
        assertEquals(both, pixel.poll().eligible)
        answer = { Reply(202) }
        assertEquals(SmsOutcome.failed, outcome(pixel, SmsJournal(Storage().apply { fail = true })))
        assertEquals(both, pixel.poll().eligible)
        assertEquals(SmsOutcome.exchanged, outcome(pixel))
    }

    @Test fun applyingTheOffSwitchStopsLocalReceiptsAfterDisconnect() {
        val smsDisk = Storage()
        val journal = SmsJournal(smsDisk)
        val pixel = gateway(Transport { pair, path, token, body ->
            if (path == SMS_NEXT_PATH || path == SMS_INCOMING_PATH) Reply(202) else scripted.post(pair, path, token, body)
        })
        claim(pixel)
        assertEquals(both, pixel.poll().eligible)
        assertEquals(SmsOutcome.exchanged, outcome(pixel, journal))
        val pair = checkNotNull(store.read())
        fun receive(id: Byte) = SmsJournal(smsDisk).receive(pair, pair.subscription, "3gpp",
            listOf(ReceivedPart(byteArrayOf(id), 1, "Link", "made-up")), 1)

        receive(1)
        assertTrue(journal.waiting(pair))
        assertEquals(SmsOutcome.exchanged, outcome(pixel, journal))
        assertFalse(journal.waiting(pair))

        switches = Routes.OFF
        acknowledgement = Routes.OFF
        assertEquals(Routes.OFF, pixel.poll().requested)
        // The text worker still has to save the switch even when no exchange is eligible.
        assertEquals(SmsOutcome.skipped, outcome(pixel, journal))
        pixel.disconnect()
        receive(2)
        assertFalse(SmsJournal(smsDisk).waiting(pair))
    }

    @Test fun localKindAndWaitingNeedNoLink() {
        val journal = SmsJournal(Storage())
        val pixel = gateway(Transport { pair, path, token, body ->
            if (path == SMS_NEXT_PATH) Reply(202) else scripted.post(pair, path, token, body)
        })
        assertEquals(Saved.none, pixel.local().saved)
        assertEquals(false, pixel.waitingSms(journal))
        claim(pixel)
        assertEquals(Saved.pending, pixel.local().saved)
        assertEquals(43291, pixel.local().subscription)
        assertEquals(false, pixel.waitingSms(journal))
        assertEquals(both, pixel.poll().eligible)
        assertEquals(Saved.paired, pixel.local().saved)
        pixel.exchangeSms(journal, noCommands)
        val pair = checkNotNull(store.read())
        journal.receive(pair, 43291, "3gpp", listOf(ReceivedPart(byteArrayOf(1), 1, "+31612345678", "made-up")), 1)
        assertEquals(true, pixel.waitingSms(journal))
        // Before the first unlock the pairing reads as usual; only the text journal waits.
        unlocked = false
        assertEquals(Saved.paired, pixel.local().saved)
        assertNull(pixel.waitingSms(journal))
        unlocked = true
        disk.data = byteArrayOf(1, 2, 3)
        assertEquals(Saved.unreadable, pixel.local().saved)
        assertNull(pixel.waitingSms(journal))
        disk.data = null
        disk.secret = null
        assertEquals(Saved.none, pixel.local().saved)
    }

    @Test fun smsExchangeDrainsBoundedBacklogAndStopsOnDisputeOrExpiry() {
        val smsDisk = Storage()
        val journal = SmsJournal(smsDisk)
        val uploaded = mutableListOf<String>()
        var onIncoming: (() -> Unit)? = null
        val pixel = gateway(Transport { pair, path, token, body ->
            when (path) {
                SMS_NEXT_PATH -> Reply(202)
                SMS_INCOMING_PATH -> {
                    val incoming = checkNotNull(decode<SmsIncoming>(body))
                    uploaded += incoming.text()
                    onIncoming?.invoke()
                    Reply(202)
                }
                SMS_RESULT_PATH -> Reply(202)
                else -> scripted.post(pair, path, token, body)
            }
        })
        claim(pixel)
        assertEquals(both, pixel.poll().eligible)
        assertEquals(SmsOutcome.exchanged, pixel.exchangeSms(journal, noCommands))
        val pair = checkNotNull(store.read())

        // Buffer 10 receipts offline: first exchange drains the batch limit (8) and flags smsMorePending.
        for (i in 1..10) {
            assertTrue(journal.receive(pair, pair.subscription, "3gpp",
                listOf(ReceivedPart(byteArrayOf(i.toByte()), i.toLong(), "+31612345678", "msg-$i")), i.toLong()))
        }
        // Duplicate receipt returns false so receivers don't spuriously wake the worker.
        assertFalse(journal.receive(pair, pair.subscription, "3gpp",
            listOf(ReceivedPart(byteArrayOf(1), 1L, "+31612345678", "msg-1")), 1L))

        assertEquals(SmsOutcome.exchanged, pixel.exchangeSms(journal, noCommands))
        assertEquals(8, uploaded.size)
        assertEquals(9, pixel.lastSmsRequests)
        assertTrue(pixel.smsMorePending)
        assertEquals(true, pixel.waitingSms(journal))

        // Second exchange drains the remaining 2 receipts in order and clears smsMorePending.
        assertEquals(SmsOutcome.exchanged, pixel.exchangeSms(journal, noCommands))
        assertEquals((1..10).map { "msg-$it" }, uploaded)
        assertEquals(3, pixel.lastSmsRequests)
        assertFalse(pixel.smsMorePending)
        assertEquals(false, pixel.waitingSms(journal))

        // Route expiry mid-batch stops before the next upload.
        uploaded.clear()
        for (i in 11..14) {
            assertTrue(journal.receive(pair, pair.subscription, "3gpp",
                listOf(ReceivedPart(byteArrayOf(i.toByte()), i.toLong(), "+31612345678", "msg-$i")), i.toLong()))
        }
        onIncoming = { if (uploaded.size == 2) now += REPORT_MILLIS }
        assertEquals(SmsOutcome.skipped, outcome(pixel, journal))
        assertEquals(listOf("msg-11", "msg-12"), uploaded)
        onIncoming = null
        assertEquals(both, pixel.poll().eligible)
        assertEquals(SmsOutcome.exchanged, pixel.exchangeSms(journal, noCommands))
        assertEquals(listOf("msg-11", "msg-12", "msg-13", "msg-14"), uploaded)
    }

    @Test fun forgettingAfterNothingWaitedStopsWhenATextArrives() {
        val journal = SmsJournal(Storage())
        val pixel = gateway(Transport { pair, path, token, body ->
            if (path == SMS_NEXT_PATH || path == SMS_INCOMING_PATH) Reply(202) else scripted.post(pair, path, token, body)
        })
        claim(pixel)
        assertEquals(both, pixel.poll().eligible)
        pixel.exchangeSms(journal, noCommands)
        val pair = checkNotNull(store.read())
        // A text arrives after the person was told nothing is waiting: keep everything.
        journal.receive(pair, 43291, "3gpp", listOf(ReceivedPart(byteArrayOf(1), 1, "+31612345678", "made-up")), 1)
        assertNull(pixel.forgetIfNothingWaits(journal))
        assertEquals(Saved.paired, pixel.local().saved)
        assertEquals(true, pixel.waitingSms(journal))
        // Locked or unreadable: can't check, so nothing is deleted either.
        unlocked = false
        assertNull(pixel.forgetIfNothingWaits(journal))
        unlocked = true
        assertEquals(Saved.paired, pixel.local().saved)
        // Once Link has it, forgetting goes ahead.
        pixel.exchangeSms(journal, noCommands)
        assertEquals(false, pixel.waitingSms(journal))
        assertEquals(State.empty, pixel.forgetIfNothingWaits(journal)?.state)
        assertEquals(Saved.none, pixel.local().saved)
        assertEquals(State.empty, pixel.forgetIfNothingWaits(journal)?.state)
    }

    @Test fun rejectUnexpectedResponses() {
        val parser = LinkConnection()
        val prefix = "HTTP/1.1 200 OK\r\nCache-Control: no-store\r\nContent-Type: application/json\r\n"
        for (header in listOf("Content-Length: 1025", "Content-Length: 2", "Content-Length: 1\r\nContent-Length: 1",
            "Transfer-Encoding: chunked", "Content-Length: 1\r\n" + "x".repeat(4096))) {
            assertTrue(runCatching { parser.response("$prefix$header\r\n\r\nx".byteInputStream()) }.isFailure)
        }
        val pixel = gateway()
        claim(pixel)
        for (unexpected in listOf(Reply(302), Reply(429), Reply(200, "{}".encodeToByteArray()))) {
            val result = gateway(Transport { _, _, _, _ -> unexpected }).poll()
            assertEquals(State.retry, result.state)
            assertNotNull(disk.data)
        }
    }

    /** The APK answer: exactly the published bytes of the APK type, or an empty refusal. */
    @Test fun apkAnswers() {
        val parser = LinkConnection()
        val body = ByteArray(200_000) { (it * 7).toByte() }
        fun answer(head: String, data: ByteArray = body) =
            ("HTTP/1.1 $head\r\n\r\n").encodeToByteArray() + data
        val ok = "200 OK\r\nCache-Control: no-store\r\nContent-Type: $APK_CONTENT_TYPE\r\nContent-Length: ${body.size}"
        val sink = java.io.ByteArrayOutputStream()
        var seen = 0L
        assertEquals(200, parser.apk(answer(ok).inputStream(), body.size.toLong(), sink) { seen = it })
        assertArrayEquals(body, sink.toByteArray())
        assertEquals(body.size.toLong(), seen)
        for (status in listOf(409, 404, 401, 429, 503)) {
            val refused = java.io.ByteArrayOutputStream()
            assertEquals(status, parser.apk(answer("$status X\r\nCache-Control: no-store\r\nContent-Length: 0", byteArrayOf()).inputStream(),
                body.size.toLong(), refused))
            assertEquals(0, refused.size())
        }
        for (bad in listOf(
            answer(ok, body.copyOf(body.size - 1)),
            answer(ok.replace("Content-Length: ${body.size}", "Content-Length: ${body.size + 1}")),
            answer(ok.replace(APK_CONTENT_TYPE, "application/json")),
            answer(ok.replace("Cache-Control: no-store\r\n", "")),
            answer(ok + "\r\nTransfer-Encoding: chunked"),
            answer(ok + "\r\nContent-Encoding: gzip"),
            answer(ok.replace("Content-Length: ${body.size}", "Content-Length: -1")),
            answer("409 Conflict\r\nCache-Control: no-store\r\nContent-Length: 2", "{}".encodeToByteArray()),
        )) assertTrue(runCatching { parser.apk(bad.inputStream(), body.size.toLong(), java.io.ByteArrayOutputStream()) }.isFailure)
    }

    /** Update requests prove the pairing like a poll and never touch it, its routes or the setup's card. */
    @Test fun updateRequests() {
        val release = checkNotNull(decode<Release>(fixture("release")))
        var answer = Reply(200, encode(release))
        var status = 200
        val sent = mutableListOf<Triple<String, String, String>>()
        val transport = object : Transport {
            override fun post(pair: Pairing, path: String, bearer: String, body: ByteArray): Reply {
                if (path != RELEASE_PATH) return scripted.post(pair, path, bearer, body)
                sent += Triple(path, bearer, body.decodeToString())
                return answer
            }
            override fun download(pair: Pairing, bearer: String, body: ByteArray, size: Long, sink: java.io.OutputStream, progress: (Long) -> Unit): Int {
                sent += Triple(RELEASE_APK_PATH, bearer, body.decodeToString())
                assertEquals(release.sizeBytes, size)
                if (status == -1) throw IOException("reset")
                return status
            }
        }
        val pixel = gateway(transport)
        assertEquals(Offer.Unpaired, pixel.release())
        assertEquals(Fetch.unpaired, pixel.download(release, java.io.ByteArrayOutputStream()) {})
        claim(pixel)
        assertEquals("a claim waiting for the owner", Offer.Unpaired, pixel.release())
        assertTrue(sent.isEmpty())
        assertEquals(both, pixel.poll().eligible)
        val pair = checkNotNull(store.read())
        assertEquals(Offer.Available(release), pixel.release())
        assertEquals(Triple(RELEASE_PATH, pair.claim.credential, encode(Poll(pair.claim.binding)).decodeToString()), sent.last())
        assertEquals(Fetch.done, pixel.download(release, java.io.ByteArrayOutputStream()) {})
        assertEquals(Triple(RELEASE_APK_PATH, pair.claim.credential, encode(Download(pair.claim.binding, release.sha256)).decodeToString()),
            sent.last())
        for ((reply, offer) in listOf(Reply(404) to Offer.None, Reply(401) to Offer.Unpaired, Reply(503) to Offer.Failed,
            Reply(429) to Offer.Failed, Reply(200, "{}".encodeToByteArray()) to Offer.Failed)) {
            answer = reply
            assertEquals(offer, pixel.release())
        }
        for ((code, fetch) in listOf(409 to Fetch.changed, 404 to Fetch.none, 401 to Fetch.unpaired, 503 to Fetch.failed, -1 to Fetch.failed)) {
            status = code
            assertEquals(fetch, pixel.download(release, java.io.ByteArrayOutputStream()) {})
        }
        // A refusal is the poll's business: the pairing, its routes and the setup card stay.
        assertEquals(pair.claim.credential, store.read()?.claim?.credential)
        assertEquals(both, pixel.routes())
        assertNull(pixel.noReply)
        // Off the home network: no request at all.
        val count = sent.size
        val offline = PixelGateway(store, object : Evidence by evidence {
            override fun localNetwork() = false
        }, { now }, { wall }, transport)
        assertEquals(Offer.Failed, offline.release())
        assertEquals(Fetch.failed, offline.download(release, java.io.ByteArrayOutputStream()) {})
        assertEquals(count, sent.size)
    }

    /** Against the real Link handler over loopback TLS: check, download and verify a published build. */
    @Test(timeout = 60_000) fun updateFromLink() {
        val executable = System.getProperty("link.peer")
        assumeNotNull(executable)
        val peer = ProcessBuilder(executable, "-test.run=^TestPixelPeer$").apply {
            environment()["LINK_GATEWAY_PEER"] = "1"
        }.start()
        try {
            val reader = peer.inputStream.bufferedReader()
            val writer = peer.outputStream.bufferedWriter()
            fun command(input: String): String {
                writer.write(input)
                writer.newLine()
                writer.flush()
                return checkNotNull(reader.readLine())
            }
            val connection = LinkConnection { address -> Socket(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), address.port) }
            val pixel = gateway(connection)
            val invite = checkNotNull(decode<Invitation>(command("invite").encodeToByteArray()))
            wall = invite.expires - INVITE_SECONDS
            assertEquals(State.pending, pixel.claim(encode(invite), 43291).state)
            // Not yet confirmed: Link answers nothing about updates.
            assertEquals(Offer.Unpaired, pixel.release())
            assertEquals("paired", command("confirm " + checkNotNull(pixel.comparison())))
            assertEquals(Routes.OFF, pixel.poll().eligible)
            assertEquals(Offer.None, pixel.release())
            val size = 3 * 1024 * 1024 + 5
            val sha = command("release 16 0.12.0 $size")
            val release = (pixel.release() as Offer.Available).release
            assertEquals(Release(16, "0.12.0", size.toLong(), sha), release)
            val file = java.io.File.createTempFile("gateway", ".apk")
            try {
                var progress = 0L
                assertEquals(Fetch.done, file.outputStream().use { pixel.download(release, it) { done -> progress = done } })
                assertEquals(size.toLong(), progress)
                assertNull(UpdateRules.verify(file, release))
                assertEquals("PK", file.readBytes().copyOf(2).decodeToString())
                // Published again since the check: Link refuses the old one.
                val newer = command("release 17 0.12.1 4096")
                assertEquals(Fetch.changed, java.io.ByteArrayOutputStream().use { pixel.download(release, it) {} })
                assertEquals(newer, (pixel.release() as Offer.Available).release.sha256)
                // The routes and the pairing are untouched by all this.
                assertEquals(Routes.OFF, pixel.poll().eligible)
                assertTrue(command("status").startsWith("paired"))
                command("revoke")
                assertEquals(Offer.Unpaired, pixel.release())
            } finally { file.delete() }
        } finally {
            peer.destroy()
            peer.waitFor(5, TimeUnit.SECONDS)
        }
    }

    @Test(timeout = 30_000) fun localTLSWithLink() {
        val executable = System.getProperty("link.peer")
        assumeNotNull(executable)
        val peer = ProcessBuilder(executable, "-test.run=^TestPixelPeer$").apply {
            environment()["LINK_GATEWAY_PEER"] = "1"
        }.start()
        try {
            val reader = peer.inputStream.bufferedReader()
            val writer = peer.outputStream.bufferedWriter()
            fun command(input: String): String {
                writer.write(input)
                writer.newLine()
                writer.flush()
                return checkNotNull(reader.readLine())
            }
            val connection = LinkConnection(optional = evidence::reads) { address -> Socket(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), address.port) }
            // Every mark the Pixel may send, so Link's canonical decode sees each one.
            val name = "Alex's Pixel 9 (Gateway-1) #2 +._"
            deviceName = { name }
            appVersion = { "0.9.4" }
            val pixel = gateway(connection)
            val actual = checkNotNull(decode<Invitation>(command("invite").encodeToByteArray()))
            // This Pixel's clock runs ten seconds behind Link's.
            wall = actual.expires - INVITE_SECONDS - 10
            // A mismatched pin or IP SAN must fail before consuming the invitation.
            for ((host, pin) in listOf(actual.host to invitation.pin, "192.168.10.3" to actual.pin)) {
                val wrong = Invitation(1, host, actual.port, pin, actual.invite, actual.expires)
                assertEquals(State.retry, pixel.claim(encode(wrong), 43291).state)
                assertTrue(command("status").startsWith("invited"))
                pixel.forget()
            }
            // Link holds the claim until the owner confirms it in the Link app.
            // Meanwhile the Pixel polls, stays pending and shows its code.
            val claimed = pixel.claim(encode(actual), 43291)
            assertEquals(State.pending, claimed.state)
            assertTrue(command("status").startsWith("claimed"))
            assertEquals(State.pending, pixel.poll().state)
            val waiting = checkNotNull(store.read())
            assertTrue(waiting.pending)
            val code = checkNotNull(pixel.comparison())
            assertEquals(waiting.claim.confirmation(waiting.pin), code)
            // The Link app shows the same code and this Pixel's own name.
            assertEquals("$code|$name", command("compare"))
            assertEquals("gateway_not_claimed", command("confirm 0000000000000000"))
            assertEquals(State.pending, pixel.poll().state)
            assertEquals("paired", command("confirm $code"))
            assertTrue(command("status").startsWith("paired"))
            assertEquals("|false", command("seen"))
            assertEquals(Routes.OFF, pixel.poll().eligible)
            // Link accepted the report with this build's version, for the Link app's Settings › Gateway.
            assertEquals("0.9.4|true", command("seen"))
            assertFalse(checkNotNull(store.read()).pending)
            assertNull(pixel.comparison())
            // The real Go and Kotlin peers negotiate settings in both directions. The
            // next SMS poll carries them without losing route evidence or needing Calls.
            assertTrue(managed.isEmpty())
            val revision = command("manage")
            reads = { setOf(MANAGEMENT) }
            command("sms on")
            assertEquals(Routes(false, true), pixel.poll().eligible)
            assertEquals(Management(revision, silent = true, screen = true, media = false, reapply = true), managed.single())
            assertEquals("reported", command("managed"))
            reads = { emptySet() }
            val smsDisk = Storage()
            val journal = SmsJournal(smsDisk)
            val messages = "雪🌎".repeat(250)
            val pair = checkNotNull(store.read())
            journal.configure(pair, true)
            journal.receive(pair, pair.subscription, "3gpp", listOf(ReceivedPart(byteArrayOf(1), 1, "Link", messages)), 42)
            assertEquals("waiting", command("sms-fixture"))
            var submissions = 0
            val sms = object : NativeSms {
                override fun divide(subscription: Int, text: String) = text.chunked(60)
                override fun submit(subscription: Int, recipient: String, parts: List<String>, callbacks: List<PartCallbacks>, authorized: () -> Boolean) {
                    check(subscription == pair.subscription && parts.joinToString("") == messages && parts.size > 1)
                    submissions++
                    callbacks.reversed().forEach { journal.callback(pair, it.sent, send = SmsSend.sent) }
                }
            }
            // Lose each acknowledgement after the real Link handler has
            // committed it. Restart the Pixel worker with only disk state.
            val lost = mutableSetOf(SMS_INCOMING_PATH, SMS_RESULT_PATH)
            val interrupted = Transport { saved, path, bearer, body ->
                val reply = connection.post(saved, path, bearer, body)
                if (lost.remove(path)) {
                    check(reply.status == 202)
                    throw IOException()
                }
                reply
            }
            repeat(2) {
                val restarted = gateway(interrupted)
                restarted.exchangeSms(SmsJournal(smsDisk), sms)
                assertEquals(Routes(false, true), restarted.poll().eligible)
                assertTrue(runCatching { restarted.exchangeSms(SmsJournal(smsDisk), sms) }.isFailure)
            }
            assertTrue(lost.isEmpty())
            assertEquals(Routes(false, true), pixel.poll().eligible)
            pixel.exchangeSms(journal, sms)
            assertEquals("received", command("sms-check"))
            assertTrue(journal.pending(pair).isEmpty())
            assertEquals(1, submissions)
            command("calls on")
            assertNull(pixel.refreshVoice())
            assertEquals("selected", command("select-for-fixture"))
            current = ready.copy(incomingSip = Signal.unknown, audio = Signal.unknown)
            assertEquals(Routes(false, true), pixel.poll().eligible)
            val session = checkNotNull(pixel.refreshVoice())
            assertEquals(43291, session.subscription)
            assertTrue(session.profile.matches(checkNotNull(store.read()).claim))
            assertFalse(pixel.canCall(session))
            current = ready
            assertEquals(both, pixel.poll().eligible)
            assertTrue(session.same(checkNotNull(pixel.refreshVoice())))
            assertTrue(pixel.canCall(session))
            assertTrue(pixel.stillAdmitted(session))
            // A locked screen, or no unlock since the restart, never stops a call.
            unlocked = false
            assertTrue(pixel.stillAdmitted(session))
            unlocked = true
            now += REPORT_MILLIS
            assertFalse(pixel.stillAdmitted(session))
            assertEquals(both, pixel.poll().eligible)
            assertTrue(pixel.canCall(checkNotNull(pixel.refreshVoice())))
            assertFalse(session.toString().contains(session.profile.password))
            pixel.dropVoice(session)
            assertFalse(pixel.stillAdmitted(session))
            assertFalse(pixel.canCall(session))
            assertEquals(Routes(false, true), pixel.routes())
            assertEquals(both, pixel.poll().eligible)
            assertTrue(pixel.canCall(checkNotNull(pixel.refreshVoice())))
            command("revoke")
            assertEquals(State.rejected, pixel.poll().state)
            assertNull(disk.data)

            fun pairAndEnable() {
                val next = checkNotNull(decode<Invitation>(command("invite").encodeToByteArray()))
                wall = next.expires - 300
                assertEquals(State.pending, pixel.claim(encode(next), 43291).state)
                assertEquals("paired", command("confirm " + checkNotNull(pixel.comparison())))
                assertEquals("selected", command("select-for-fixture"))
                assertEquals(Routes.OFF, pixel.poll().eligible)
                command("calls on")
                command("sms on")
                assertEquals(both, pixel.poll().eligible)
            }

            // The real authenticated peer can also reject either route between checks.
            for (voice in listOf(true, false)) {
                pairAndEnable()
                val active = checkNotNull(pixel.refreshVoice())
                assertTrue(pixel.canCall(active))
                command("revoke")
                if (voice) assertNull(pixel.refreshVoice())
                else assertEquals(SmsOutcome.skipped, outcome(pixel))
                assertFalse(pixel.stillAdmitted(active))
                assertEquals(Routes.OFF, pixel.routes())
                assertEquals(Saved.none, pixel.local().saved)
                assertEquals(State.rejected, pixel.poll().state)
            }

            // Even a SIM restored before the timeout cannot undo a locally observed change.
            pairAndEnable()
            current = Readiness(Selection.changed)
            val offline = gateway(Transport { _, _, _, _ ->
                current = ready
                throw IOException()
            })
            assertEquals(State.retry, offline.poll().state)
            assertEquals(State.changed, pixel.poll().state)
            assertTrue(command("status").startsWith("empty"))

            // A failed local write cannot prevent a live Link from revoking the slot.
            pairAndEnable()
            disk.fail = true
            current = Readiness(Selection.changed)
            assertEquals(State.changed, pixel.poll().state)
            assertTrue(command("status").startsWith("empty"))
            assertNull(disk.data)
            assertNull(disk.secret)
            disk.fail = false
            current = ready

            // A pairing the retired supervised trial left on Link reads as an ordinary
            // challenge with both routes off here: no window, no switch, until removed.
            pairAndEnable()
            assertEquals("legacy", command("legacy"))
            assertTrue(command("status").startsWith("legacy_trial"))
            val legacy = pixel.poll()
            assertEquals(State.paired, legacy.state)
            assertEquals(Routes.OFF, legacy.requested)
            assertEquals(Routes.OFF, legacy.eligible)
            assertEquals("refused", command("refuse calls on"))
            assertEquals("refused", command("refuse sms on"))
            assertEquals(Routes.OFF, pixel.poll().eligible)
            assertNull(pixel.refreshVoice())
            assertEquals(Routes.OFF, pixel.routes())
            // Fresh authorization: remove it, then pair again with a new code.
            command("revoke")
            assertEquals(State.rejected, pixel.poll().state)
            assertTrue(command("status").startsWith("empty"))
            pairAndEnable()
            assertTrue(command("status").startsWith("paired"))
            command("revoke")
            assertEquals(State.rejected, pixel.poll().state)
            writer.close()
            assertTrue(peer.waitFor(5, TimeUnit.SECONDS))
            assertEquals(0, peer.exitValue())
        } finally { peer.destroyForcibly() }
    }

    private companion object {
        /** A Call-ID of the contract's form, as pjsua makes them on Android. */
        const val SPAM_ID = "3b2f6c1e-8d4a-4f7b-9c2e-5a1d0e6f7b8c"
        /** The transport fails: no answer at all. */
        const val NO_ANSWER = -1
    }
}
