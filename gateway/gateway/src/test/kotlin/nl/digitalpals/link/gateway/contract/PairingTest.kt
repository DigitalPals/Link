package nl.digitalpals.link.gateway.contract

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class PairingTest {
    private fun fixture(name: String) =
        checkNotNull(javaClass.getResource("/$name")).readText().removeSuffix("\n")

    private inline fun <reified T : Message> message(name: String): T =
        checkNotNull(decode<T>(fixture("$name.json").toByteArray()))

    @Test fun sharedMessagesAndRedaction() {
        val i = message<Invitation>("invitation")
        val claim = message<Claim>("claim")
        val poll = message<Poll>("poll")
        val challenge = message<Challenge>("challenge")
        val report = message<Report>("report")
        assertTrue(i.current(2000000000L))
        // One second behind Link is within the clock slack; sixteen is not.
        assertTrue(i.current(1999999999L))
        assertFalse(i.current(1999999984L))
        assertFalse(i.current(i.expires))
        assertTrue(claim.binding == poll.binding)
        assertTrue(claim.confirmation(i.pin) == fixture("confirmation.txt"))
        assertTrue(challenge.nonce == report.nonce)
        assertEquals(Routes.OFF, challenge.enabled)
        assertEquals(Routes.OFF, message<Routes>("routes"))
        val output = listOf(i, claim, poll, challenge, report).toString()
        for (secret in listOf(i.host, i.pin, i.invite, claim.credential, claim.binding, report.nonce)) {
            assertFalse(output.contains(secret))
        }
    }

    @Test fun invitationAllowsAPixelClockAFewSecondsBehindLink() {
        val i = message<Invitation>("invitation")
        // Link made it just now by its own clock.
        val issued = i.expires - INVITE_SECONDS
        assertTrue(i.current(issued))
        assertTrue(i.current(issued - 10))
        assertTrue(i.current(issued - 15))
        assertEquals(15L, CLOCK_SLACK_SECONDS)
        assertFalse(i.current(issued - 16))
        // Expiry itself has no slack: Link refuses it anyway.
        assertTrue(i.current(i.expires - 1))
        assertFalse(i.current(i.expires))
        assertFalse(i.current(i.expires + 1))
        assertFalse(i.current(-1))
    }

    @Test fun typedInvitationIgnoresOnlyWhitespace() {
        val raw = fixture("invitation.json")
        // In a Link checkout, the same invitation as the call service API's fixture.
        val api = File("../../server/callsvc/api/fixtures/gateway_invitation_response.json")
        if (System.getProperty("link.peer") != null) assertTrue(api.isFile)
        if (api.isFile) {
            assertEquals(raw, Json.parseToJsonElement(api.readText()).jsonObject.getValue("invitation").jsonPrimitive.content)
        }
        val expected = message<Invitation>("invitation")
        fun same(i: Invitation?) = i != null && i.host == expected.host && i.port == expected.port &&
            i.pin == expected.pin && i.invite == expected.invite && i.expires == expected.expires
        // As the Link app shows it: groups of four, with a line break and a tab where a space was.
        val typed = raw.chunked(4).joinToString(" ").replaceFirst(" ", "\n").replaceFirst(" ", "\t") + "\r\n "
        assertTrue(typed.count { it.isWhitespace() } > raw.length / 4)
        assertArrayEquals(raw.encodeToByteArray(), typedInvitation(typed))
        assertTrue(same(decode<Invitation>(typedInvitation(typed))))
        assertArrayEquals(raw.encodeToByteArray(), typedInvitation(raw))
        assertTrue(same(decode<Invitation>(typedInvitation(raw))))
        // Nothing else is normalised: any other changed character gives other bytes,
        // which decode to nothing or to a different invitation.
        for (at in raw.indices) {
            val changed = raw.substring(0, at) + (if (raw[at] == 'x') 'y' else 'x') + raw.substring(at + 1)
            val bytes = typedInvitation(changed.chunked(4).joinToString(" "))
            assertFalse(bytes.contentEquals(raw.encodeToByteArray()))
            assertFalse(same(decode<Invitation>(bytes)))
        }
        for (bad in listOf(raw.replace(",", ",\u200b"), raw.replace("version", "Version"), raw.replace(":", "："),
            raw.replace("\"", "”"), raw.uppercase(), raw.dropLast(1))) {
            assertNull(bad, decode<Invitation>(typedInvitation(bad)))
        }
    }

    @Test fun onlyAPlainAsciiNameIsSent() {
        for (name in listOf("Pixel 9 Pro XL", "a", "7", "Alex's Pixel (2)", "Gateway-1.home_2+#", "x".repeat(MAX_NAME_CHARS))) {
            assertEquals(name, pixelName(name))
        }
        // Link would accept some of these, but the Pixel sends only what encodes the same everywhere.
        for (name in listOf(null, "", " ", " Pixel", "Pixel ", "Pixel  9", "x".repeat(MAX_NAME_CHARS + 1), "Pixél",
            "Alex’s Pixel", "Pixel\t9", "Pixel\n9", "Pixel\u00a09", "Pixel\u202e9", "Pixel/9", "Pixel & 9", "<b>Pixel</b>",
            "Pixel \"9\"", "Pixel\\9", "Pixel;9", "Pixel@home", "\uff30ixel", "Pixel 9\u0000")) {
            assertNull(name, pixelName(name))
        }
    }

    @Test fun claimRequestHasOneRepresentationWithAndWithoutAName() {
        val raw = fixture("claim.json")
        val claim = message<Claim>("claim")
        // Without a name the request is exactly the stored claim, as Gateway 0.9 sent it.
        assertEquals(raw, encode(ClaimRequest(claim, null)).decodeToString())
        assertEquals(
            """{"credential":"QEFCQ0RFRkdISUpLTE1OT1BRUlNUVVZXWFlaW1xdXl8","binding":"YGFiY2RlZmdoaWprbG1ub3BxcnN0dXZ3eHl6e3x9fn8","name":"Pixel 9 Pro XL"}""",
            encode(ClaimRequest(claim, "Pixel 9 Pro XL")).decodeToString(),
        )
        // Every allowed mark is sent as itself, never escaped, as Go encodes it.
        val named = raw.removeSuffix("}") + ""","name":"Alex's Pixel (9) -._+#"}"""
        assertEquals(named, encode(ClaimRequest(claim, "Alex's Pixel (9) -._+#")).decodeToString())
        assertNotNull(decode<ClaimRequest>(named.encodeToByteArray()))
        assertNotNull(decode<ClaimRequest>(raw.encodeToByteArray()))
        for (bad in listOf(
            raw.removeSuffix("}") + ""","name":null}""", raw.removeSuffix("}") + ""","name":""}""",
            raw.removeSuffix("}") + ""","name":" Pixel"}""", named.replace("'", "\\u0027"),
            """{"name":"Pixel","credential":"${claim.credential}","binding":"${claim.binding}"}""",
        )) {
            assertNull(bad, decode<ClaimRequest>(bad.encodeToByteArray()))
        }
        for (bad in listOf("", "Pixél", "Pixel ", "x".repeat(MAX_NAME_CHARS + 1))) {
            assertTrue(bad, runCatching { ClaimRequest(claim, bad) }.isFailure)
        }
        // The stored claim keeps its 0.8.0 form, and the code never depends on the name.
        assertNull(decode<Claim>(named.encodeToByteArray()))
        assertEquals(fixture("confirmation.txt"), claim.confirmation(message<Invitation>("invitation").pin))
        assertFalse(ClaimRequest(claim, "Pixel").toString().contains(claim.credential))
    }

    @Test fun backgroundEvidenceHasOneCompactRepresentation() {
        val raw = fixture("observation.json")
        val observation = checkNotNull(message<Report>("observation").observation)
        assertEquals(Charge.charging, observation.charge)
        assertEquals(304, observation.deciC)
        assertTrue(observation.saved && observation.exchanged && observation.continued)
        for (bad in listOf(
            raw.replace("charging", "private"), raw.replace("304", "1001"),
            raw.replace("78,", "101,"), raw.replace("continued", "other"),
            raw.replace("true", "1"), raw.replace(""""saved":true,""", ""),
        )) assertNull(decode<Report>(bad.toByteArray()))
    }

    @Test fun reportVersionIsTheLastFieldInTheBytesLinkDecodes() {
        // Gateway 0.9.3 sent none: that report keeps its exact bytes.
        val plain = fixture("report.json")
        assertNull(message<Report>("report").version)
        val raw = fixture("report-version.json")
        assertEquals(plain.removeSuffix("}") + ""","version":"0.9.4"}""", raw)
        val report = message<Report>("report-version")
        assertEquals("0.9.4", report.version)
        val sent = Report(report.nonce, report.selection, report.network, report.incomingSip, report.audio, report.sms,
            version = "0.9.4")
        assertEquals(raw, encode(sent).decodeToString())
        // After background evidence, still last.
        val observed = fixture("observation.json").removeSuffix("}") + ""","version":"0.9.4"}"""
        val both = checkNotNull(decode<Report>(observed.encodeToByteArray()))
        assertEquals(observed, encode(both).decodeToString())
        for (bad in listOf(
            fixture("observation.json").replace(""""observation":""", """"version":"0.9.4","observation":"""),
            raw.replace("\"0.9.4\"", "\"\""), raw.replace("\"0.9.4\"", "null"), raw.replace("\"0.9.4\"", "094"),
            raw.replace("\"version\"", "\"Version\""), raw.replace(""","version":"0.9.4"""", ""","version":"0.9.4","version":"0.9.4""""),
            raw.replace("\"0.9.4\"", "\"0.9.\\u0034\""),
        )) assertNull(bad, decode<Report>(bad.encodeToByteArray()))
        // The same vectors as Link's check (Go reads this file too).
        val rows = fixture("versions.csv").lines()
        assertEquals("version,valid", rows.first())
        assertTrue(rows.size > 10)
        for (row in rows.drop(1)) {
            val version = row.substringBeforeLast(',')
            val valid = row.substringAfterLast(',').toBooleanStrict()
            assertEquals(version, if (valid) version else null, gatewayVersion(version))
            assertEquals(version, valid, runCatching { Report(report.nonce, Selection.matched, Signal.ready, Signal.ready,
                Signal.ready, Signal.ready, version = version) }.isSuccess)
            val decoded = decode<Report>(raw.replace("\"0.9.4\"", "\"$version\"").encodeToByteArray())
            assertEquals(version, if (valid) version else null, decoded?.version)
        }
        // The longest report still fits, including full call timing and audio diagnostics.
        val longest = Report(report.nonce, Selection.unverified, Signal.needs_permission, Signal.needs_permission,
            Signal.needs_permission, Signal.needs_permission, Observation(Charge.unplugged, 100, -500, false, false, false),
            "999.999.999-abcdefgh", Clock(MAX_CLOCK_MILLIS, MAX_CLOCK_MILLIS, MAX_CLOCK_MILLIS),
            CallReport(
                seq = MAX_CALL_SEQ, dir = CallDirection.outbound, end = CallEnd.unavailable, agoMs = MAX_CALL_AGO_MS,
                durMs = MAX_CALL_MS, sleepMs = MAX_CALL_MS, dialMs = MAX_CALL_MS, ringMs = MAX_CALL_MS,
                rSleepMs = MAX_CALL_MS, ansMs = MAX_CALL_MS, actMs = MAX_CALL_MS, medMs = MAX_CALL_MS,
                twoWayMs = MAX_CALL_MS,
                audio = CallAudioReport(
                    dnMax = MAX_AUDIO_MS, dn40 = MAX_AUDIO_COUNT, dnJit = MAX_AUDIO_MS,
                    upMax = MAX_AUDIO_MS, up40 = MAX_AUDIO_COUNT, upJit = MAX_AUDIO_MS,
                    wrMax = MAX_AUDIO_MS, wr40 = MAX_AUDIO_COUNT,
                    brMax = MAX_AUDIO_MS, br40 = MAX_AUDIO_COUNT, brJit = MAX_AUDIO_MS, brStv = MAX_AUDIO_COUNT,
                    rtpJit = MAX_AUDIO_MS, rtpMax = MAX_AUDIO_MS, rtpLoss = MAX_AUDIO_COUNT,
                    jbMax = MAX_AUDIO_MS, jbEmpty = MAX_AUDIO_COUNT, rtt = MAX_AUDIO_MS,
                    fDrop = MAX_AUDIO_COUNT, fUnder = MAX_AUDIO_COUNT,
                ),
            ))
        assertTrue("longest report is ${encode(longest).size} bytes", encode(longest).size <= MAX_BYTES)
        assertNotNull(decode<Report>(encode(longest)))
    }

    @Test fun reportClockIsTheLastFieldInTheBytesLinkDecodes() {
        val raw = fixture("report-clock.json")
        val versioned = fixture("report-version.json")
        val clock = ""","clock":{"elapsedMs":86400000,"awakeMs":61200000,"offWifiMs":420000}"""
        assertEquals(versioned.removeSuffix("}") + clock + "}", raw)
        val report = message<Report>("report-clock")
        val got = checkNotNull(report.clock)
        assertEquals(listOf(86_400_000L, 61_200_000L, 420_000L), listOf(got.elapsedMs, got.awakeMs, got.offWifiMs))
        assertEquals("0.9.4", report.version)
        assertEquals(raw, encode(report).decodeToString())
        val sent = Report(report.nonce, report.selection, report.network, report.incomingSip, report.audio, report.sms,
            version = "0.9.4", clock = Clock(86_400_000, 61_200_000, 420_000))
        assertEquals(raw, encode(sent).decodeToString())
        // After background evidence and the version, still last; and without a version.
        for (text in listOf(
            fixture("observation.json").removeSuffix("}") + ""","version":"0.9.4"""" + clock + "}",
            fixture("observation.json").removeSuffix("}") + clock + "}",
            fixture("report.json").removeSuffix("}") + clock + "}",
        )) {
            val decoded = checkNotNull(decode<Report>(text.encodeToByteArray()))
            assertNotNull(decoded.clock)
            assertEquals(text, encode(decoded).decodeToString())
        }
        // The edges hold; zero is a fresh process.
        val max = MAX_CLOCK_MILLIS
        assertEquals(315_360_000_000L, max)
        for (edge in listOf(""""elapsedMs":0,"awakeMs":0,"offWifiMs":0""", """"elapsedMs":$max,"awakeMs":$max,"offWifiMs":$max""")) {
            assertNotNull(edge, decode<Report>(raw.replace(""""elapsedMs":86400000,"awakeMs":61200000,"offWifiMs":420000""", edge).encodeToByteArray()))
        }
        val fields = """"elapsedMs":86400000,"awakeMs":61200000,"offWifiMs":420000"""
        for (bad in listOf(
            versioned.replace(""","version":"0.9.4"""", clock + ""","version":"0.9.4""""),
            raw.replace(fields, """"elapsedMs":86400000,"awakeMs":86400001,"offWifiMs":420000"""),
            raw.replace(fields, """"elapsedMs":86400000,"awakeMs":61200000,"offWifiMs":86400001"""),
            raw.replace(fields, """"elapsedMs":-1,"awakeMs":0,"offWifiMs":0"""),
            raw.replace(fields, """"elapsedMs":86400000,"awakeMs":-1,"offWifiMs":420000"""),
            raw.replace(fields, """"elapsedMs":86400000,"awakeMs":61200000,"offWifiMs":-1"""),
            raw.replace(fields, """"elapsedMs":${max + 1},"awakeMs":0,"offWifiMs":0"""),
            raw.replace(""","offWifiMs":420000""", ""),
            raw.replace(""""elapsedMs":86400000,""", ""),
            raw.replace(""","offWifiMs":420000""", ""","offWifiMs":420000,"other":1"""),
            raw.replace("86400000", "86400000.5"), raw.replace("86400000", "1.5"), raw.replace("86400000", "\"86400000\""),
            raw.replace("86400000", "8.64e7"), raw.replace("420000", "0420000"),
            raw.replace(""","offWifiMs":420000""", ""","offWifiMs":420000,"offWifiMs":420000"""),
            raw.replace(""","awakeMs":61200000""", ""","offWifiMs":420000,"awakeMs":61200000""").replace(""","offWifiMs":420000}""", "}"),
            raw.replace("\"elapsedMs\"", "\"ElapsedMs\""),
            versioned.removeSuffix("}") + ""","clock":null}""", versioned.removeSuffix("}") + ""","clock":{}}""",
            raw + raw,
        )) assertNull(bad, decode<Report>(bad.encodeToByteArray()))
        for ((e, a, o) in listOf(Triple(-1L, 0L, 0L), Triple(1L, 2L, 0L), Triple(1L, 0L, 2L), Triple(max + 1, 0L, 0L))) {
            assertTrue(runCatching { Clock(e, a, o) }.isFailure)
        }
    }

    @Test fun reportCallMatchesSharedFixtureAndStrictBounds() {
        val raw = fixture("report-call.json")
        val clocked = fixture("report-clock.json")
        assertTrue(raw.startsWith(clocked.removeSuffix("}") + ""","call":{"""))
        val report = message<Report>("report-call")
        val call = checkNotNull(report.call)
        assertEquals(1, call.seq)
        assertEquals(CallDirection.inbound, call.dir)
        assertEquals(CallEnd.normal, call.end)
        assertEquals(4200L, call.agoMs)
        assertEquals(32500L, call.durMs)
        assertEquals(120L, call.sleepMs)
        assertEquals(45L, call.ringMs)
        assertEquals(590L, call.twoWayMs)
        val audio = checkNotNull(call.audio)
        assertEquals(1L, audio.dn40)
        assertEquals(2L, audio.br40)
        assertEquals(12L, audio.rtpMax)
        assertEquals(raw, encode(report).decodeToString())
        // Minimal call report (unanswered, no audio) and zero-valued optional stages.
        val minimal = fixture("report.json").removeSuffix("}") +
            ""","call":{"seq":2,"dir":"out","end":"cancelled","agoMs":0,"durMs":0,"sleepMs":0}}"""
        val decodedMin = checkNotNull(decode<Report>(minimal.encodeToByteArray()))
        assertEquals(minimal, encode(decodedMin).decodeToString())
        assertNull(decodedMin.call?.audio)
        assertNull(decodedMin.call?.twoWayMs)
        for (bad in listOf(
            raw.replace("\"seq\":1", "\"seq\":0"),
            raw.replace("\"seq\":1", "\"seq\":1000000"),
            raw.replace("\"dir\":\"in\"", "\"dir\":\"inbound\""),
            raw.replace("\"end\":\"normal\"", "\"end\":\"private\""),
            raw.replace("\"agoMs\":4200", "\"agoMs\":-1"),
            raw.replace("\"agoMs\":4200", "\"agoMs\":3600001"),
            raw.replace("\"sleepMs\":120", "\"sleepMs\":32501"),
            raw.replace("\"rSleepMs\":120", "\"rSleepMs\":121"),
            raw.replace("\"twoWayMs\":590", "\"twoWayMs\":32501"),
            raw.replace("\"dn40\":1", "\"dn40\":-1"),
            raw.replace("\"dnMax\":65", "\"dnMax\":600001"),
            raw.replace(",\"fUnder\":0", ""),
            raw.replace("\"fUnder\":0", "\"fUnder\":0,\"extra\":1"),
            clocked.removeSuffix("}") + ""","call":null}""",
            clocked.removeSuffix("}") + ""","call":{}}""",
        )) {
            assertNull(bad, decode<Report>(bad.encodeToByteArray()))
        }
    }

    @Test fun reportCallFlowIsTheCallsLastFieldInTheBytesLinkDecodes() {
        val raw = fixture("report-flow.json")
        val call = fixture("report-call.json")
        val flow = ""","flow":{"lkUnder":2,"phUnder":1,"lkDrop":0,"phDrop":3,"lkDepth":4,"phDepth":6,"lkGap":12400,"phGap":8100,"peerLoss":1,"gainCuts":5,"gainPeak":200,"pumpMax":23}"""
        assertEquals(call.removeSuffix("}}") + flow + "}}", raw)
        assertEquals("flow", FLOW_FIELD)
        val report = message<Report>("report-flow")
        val got = checkNotNull(report.call?.flow)
        assertEquals(listOf(2L, 1L, 0L, 3L, 4L, 6L, 12_400L, 8_100L, 1L, 5L, 200L, 23L), listOf(got.lkUnder, got.phUnder,
            got.lkDrop, got.phDrop, got.lkDepth, got.phDepth, got.lkGap, got.phGap, got.peerLoss, got.gainCuts, got.gainPeak, got.pumpMax))
        assertNotNull(report.call?.audio)
        assertEquals(raw, encode(report).decodeToString())
        // Without flow the call is exactly the bytes an older Link decodes.
        val older = Report(report.nonce, report.selection, report.network, report.incomingSip, report.audio, report.sms,
            report.observation, report.version, report.clock, checkNotNull(report.call).withoutFlow())
        assertEquals(call, encode(older).decodeToString())
        val bare = checkNotNull(message<Report>("report-call").call)
        assertSame(bare, bare.withoutFlow())
        // Flow without audio, zero counters and the bounds themselves.
        for (text in listOf(
            fixture("report.json").removeSuffix("}") +
                ""","call":{"seq":2,"dir":"out","end":"normal","agoMs":0,"durMs":5000,"sleepMs":0,"flow":{"lkUnder":0,"phUnder":0,"lkDrop":0,"phDrop":0,"lkDepth":0,"phDepth":0,"lkGap":0,"phGap":0,"peerLoss":0,"gainCuts":0,"gainPeak":0,"pumpMax":0}}}""",
            fixture("report.json").removeSuffix("}") +
                ""","call":{"seq":3,"dir":"in","end":"normal","agoMs":0,"durMs":86400000,"sleepMs":0,"flow":{"lkUnder":9999999,"phUnder":9999999,"lkDrop":9999999,"phDrop":9999999,"lkDepth":9999999,"phDepth":9999999,"lkGap":86400000,"phGap":86400000,"peerLoss":9999999,"gainCuts":9999999,"gainPeak":32768,"pumpMax":600000}}}""",
        )) {
            val decoded = checkNotNull(decode<Report>(text.encodeToByteArray()), { text })
            assertNotNull(decoded.call?.flow)
            assertEquals(text, encode(decoded).decodeToString())
        }
        for (bad in listOf(
            raw.replace("\"lkUnder\":2", "\"lkUnder\":-1"),
            raw.replace("\"phUnder\":1", "\"phUnder\":10000000"),
            raw.replace("\"phDrop\":3", "\"phDrop\":10000000"),
            raw.replace("\"lkDepth\":4", "\"lkDepth\":-1"),
            raw.replace("\"lkGap\":12400", "\"lkGap\":32501"), // past the call's duration
            raw.replace("\"phGap\":8100", "\"phGap\":-1"),
            raw.replace("\"gainPeak\":200", "\"gainPeak\":32769"),
            raw.replace("\"pumpMax\":23", "\"pumpMax\":600001"),
            raw.replace("\"pumpMax\":23", "\"pumpMax\":23.5"),
            raw.replace("\"pumpMax\":23", "\"pumpMax\":\"23\""),
            raw.replace(",\"pumpMax\":23", ""),
            raw.replace("\"pumpMax\":23", "\"pumpMax\":23,\"extra\":1"),
            raw.replace("\"lkUnder\":2", "\"lkUnder\":2,\"lkUnder\":2"),
            raw.replace("\"lkUnder\":2,\"phUnder\":1", "\"phUnder\":1,\"lkUnder\":2"),
            raw.replace("\"lkUnder\"", "\"LkUnder\""),
            raw.replace(flow, ",\"flow\":null"),
            raw.replace(flow, ",\"flow\":{}"),
            raw.replace(flow, "").replace(",\"audio\":{", flow + ",\"audio\":{"),
            raw.removeSuffix("}") + flow + "}",
        )) assertNull(bad, decode<Report>(bad.encodeToByteArray()))
        assertTrue(runCatching { CallFlowReport(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, MAX_AUDIO_MS + 1) }.isFailure)
        assertTrue(runCatching { CallFlowReport(0, 0, 0, 0, 0, 0, MAX_CALL_MS + 1, 0, 0, 0, 0, 0) }.isFailure)
        assertTrue(runCatching {
            CallReport(1, CallDirection.inbound, CallEnd.normal, 0, 1_000, 0, flow = CallFlowReport(0, 0, 0, 0, 0, 0, 0, 1_001, 0, 0, 0, 0))
        }.isFailure)
        // At every bound at once, flow no longer fits beside the widest call: the Pixel then leaves it out.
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
        fun longest(call: CallReport) = Report(report.nonce, Selection.unverified, Signal.needs_permission,
            Signal.needs_permission, Signal.needs_permission, Signal.needs_permission,
            Observation(Charge.unplugged, 100, -500, false, false, false), "999.999.999-abcdefgh",
            Clock(MAX_CLOCK_MILLIS, MAX_CLOCK_MILLIS, MAX_CLOCK_MILLIS), call)
        assertTrue(encode(longest(widest)).size > MAX_BYTES)
        assertNull(decode<Report>(encode(longest(widest))))
        assertTrue(encode(longest(widest.withoutFlow())).size <= MAX_BYTES)
    }

    @Test fun reportRadioIsTheLastFieldInTheBytesLinkDecodes() {
        val raw = fixture("report-radio.json")
        val radio = ""","radio":{"service":"in","level":3,"rat":"lte","rsrp":-98,"rsrq":-11,"sinr":9,"roaming":false}"""
        assertEquals(fixture("report-clock.json").removeSuffix("}") + radio + "}", raw)
        assertEquals("radio", RADIO_FIELD)
        val report = message<Report>("report-radio")
        val got = checkNotNull(report.radio)
        assertEquals(Service.inService, got.service)
        assertEquals(listOf(3, -98, -11, 9), listOf(got.level, got.rsrp, got.rsrq, got.sinr))
        assertEquals(Rat.lte, got.rat)
        assertFalse(got.roaming)
        assertEquals(raw, encode(report).decodeToString())
        val sent = Report(report.nonce, report.selection, report.network, report.incomingSip, report.audio, report.sms,
            version = "0.9.4", clock = report.clock, radio = Radio(Service.inService, 3, Rat.lte, -98, -11, 9, false))
        assertEquals(raw, encode(sent).decodeToString())
        // Last, after call; without a call, clock or version; and with no signal numbers.
        for (text in listOf(
            fixture("report-flow.json").removeSuffix("}") + radio + "}",
            fixture("report.json").removeSuffix("}") + radio + "}",
            fixture("observation.json").removeSuffix("}") + radio + "}",
            fixture("report-version.json").removeSuffix("}") + ""","radio":{"service":"out","level":0,"rat":"none","roaming":false}}""",
            raw.replace(radio, ""","radio":{"service":"in","level":4,"rat":"nr","sinr":0,"roaming":true}"""),
            raw.replace(radio, ""","radio":{"service":"emergency","level":1,"rat":"umts","roaming":false}"""),
        )) {
            val decoded = checkNotNull(decode<Report>(text.encodeToByteArray())) { text }
            assertNotNull(decoded.radio)
            assertEquals(text, encode(decoded).decodeToString())
        }
        for (bad in listOf(
            fixture("report-flow.json").replace(""","call":""", "$radio,\"call\":"),
            fixture("report-clock.json").replace(""","clock":""", "$radio,\"clock\":"),
            raw.replace(radio, ""","radio":null"""), raw.replace(radio, ""","radio":{}"""),
            raw.replace(""","roaming":false""", ""), raw.replace(""""service":"in",""", ""),
            raw.replace(""""roaming":false""", """"roaming":false,"extra":1"""),
            raw.replace(""""roaming":false""", """"roaming":false,"roaming":false"""),
            raw.replace(""""rsrp":-98,"rsrq":-11""", """"rsrq":-11,"rsrp":-98"""),
            raw.replace(""""rsrp":-98""", """"rsrp":null"""), raw.replace(""""rsrp":-98""", """"rsrp":-98.5"""),
            raw.replace(""""rsrp":-98""", """"rsrp":"-98""""), raw.replace(""""level":3""", """"level":"3""""),
            raw.replace(""""rat":"lte"""", """"rat":"umts""""), raw.replace(""""rat":"lte"""", """"rat":"none""""),
            raw.replace("\"service\"", "\"Service\""),
            raw.replace(""""roaming":false""", """"roaming":false,"cell":12345"""),
            raw.replace(""""roaming":false""", """"roaming":false,"band":20"""),
            raw.replace(""""roaming":false""", """"roaming":false,"plmn":"20416""""),
        )) assertNull(bad, decode<Report>(bad.encodeToByteArray()))
        // The same vectors as Link's check. A row replaces one field of the fixture's radio; a rat row
        // also drops the signal numbers.
        val rows = fixture("radio.csv").lines()
        assertEquals("field,value,valid", rows.first())
        assertTrue(rows.size > 40)
        val fields = mapOf("service" to "\"in\"", "level" to "3", "rat" to "\"lte\"", "rsrp" to "-98", "rsrq" to "-11",
            "sinr" to "9", "roaming" to "false")
        for (row in rows.drop(1)) {
            val (field, value, valid) = row.split(',').also { assertEquals(row, 3, it.size) }
            val old = checkNotNull(fields[field]) { field }
            var text = if (field == "rat") raw.replace(""","rsrp":-98,"rsrq":-11,"sinr":9""", "") else raw
            val quoted = if (field == "service" || field == "rat") "\"$value\"" else value
            text = text.replace("\"$field\":$old", "\"$field\":$quoted")
            assertEquals(row, valid == "true", decode<Report>(text.encodeToByteArray()) != null)
        }
        for (make in listOf(
            { Radio(Service.inService, 5, Rat.lte, roaming = false) },
            { Radio(Service.inService, -1, Rat.lte, roaming = false) },
            { Radio(Service.inService, 2, Rat.gsm, rsrp = -98, roaming = false) },
            { Radio(Service.inService, 2, Rat.lte, rsrp = -157, roaming = false) },
            { Radio(Service.inService, 2, Rat.nr, rsrq = 21, roaming = false) },
            { Radio(Service.inService, 2, Rat.nr, sinr = 41, roaming = false) },
        )) assertTrue(runCatching(make).isFailure)
        // The widest radio fits beside every other field at its bounds and a realistic call with flow.
        val widest = Radio(Service.emergency, 4, Rat.nr_nsa, RSRP_RANGE.first, RSRQ_RANGE.first, SINR_RANGE.first, false)
        val longest = Report(report.nonce, Selection.unverified, Signal.needs_permission, Signal.needs_permission,
            Signal.needs_permission, Signal.needs_permission, Observation(Charge.unplugged, 100, -500, false, false, false),
            "999.999.999-abcdefgh", Clock(MAX_CLOCK_MILLIS, MAX_CLOCK_MILLIS, MAX_CLOCK_MILLIS), radio = widest)
        assertTrue(encode(longest).size <= MAX_BYTES)
        assertNotNull(decode<Report>(encode(longest)))
        val flow = message<Report>("report-flow")
        val observed = Report(flow.nonce, flow.selection, flow.network, flow.incomingSip, flow.audio, flow.sms,
            message<Report>("observation").observation, flow.version, flow.clock, flow.call, widest)
        assertTrue(encode(observed).size <= MAX_BYTES)
    }

    /** Battery care's limit in the challenge: the shared example and Link's vectors, strictly. */
    @Test fun challengeChargeLimitFollowsTheSharedVectors() {
        assertEquals("Link-Gateway-Reads", READS_HEADER)
        assertEquals("charge-limit", CHARGE_LIMIT_READ)
        val raw = fixture("challenge-charge-limit.json")
        assertEquals(fixture("challenge.json").removeSuffix("}") + ""","chargeLimit":80}""", raw)
        val challenge = message<Challenge>("challenge-charge-limit")
        assertEquals(80, challenge.chargeLimit)
        assertEquals(Routes.OFF, challenge.enabled)
        assertEquals(raw, encode(challenge).decodeToString())
        assertEquals(raw, encode(Challenge(challenge.nonce, Routes.OFF, 80)).decodeToString())
        // Without it (an older Link): none, never "off".
        assertNull(message<Challenge>("challenge").chargeLimit)
        val rows = fixture("charge-limit.csv").lines()
        assertEquals("value,valid", rows.first())
        assertTrue(rows.size > 20)
        for (row in rows.drop(1)) {
            val (value, valid) = csv(row).also { assertEquals(row, 2, it.size) }
            val text = raw.replace(""""chargeLimit":80""", """"chargeLimit":$value""")
            assertEquals(row, valid == "true", decode<Challenge>(text.encodeToByteArray()) != null)
            value.toIntOrNull()?.let { assertEquals(row, valid == "true", validChargeLimit(it)) }
        }
        for (bad in listOf(
            raw.replace(""","chargeLimit":80""", ""","chargeLimit":80,"chargeLimit":80"""),
            raw.replace(""""enabled":{"calls":false,"sms":false},"chargeLimit":80""", """"chargeLimit":80,"enabled":{"calls":false,"sms":false}"""),
            raw.replace("chargeLimit", "chargelimit"), raw.replace(""","chargeLimit":80""", ""","chargeLimit":80,"later":1"""),
        )) assertNull(bad, decode<Challenge>(bad.encodeToByteArray()))
        for (n in listOf(55, 82, 96, 0, 101)) assertTrue(runCatching { Challenge(challenge.nonce, Routes.OFF, n) }.isFailure)
        assertNotNull(Challenge(challenge.nonce, Routes.OFF, NO_CHARGE_LIMIT))
    }

    /** The report's battery: last, after radio, only fixed words and numbers, and Link's vectors. */
    @Test fun reportBatteryIsTheLastFieldAndFollowsTheSharedVectors() {
        assertEquals("battery", BATTERY_FIELD)
        val raw = fixture("report-battery.json")
        val battery = ""","battery":{"health":"good","cycles":312,"care":"on","limit":80}"""
        assertEquals(fixture("report-radio.json").removeSuffix("}") + battery + "}", raw)
        val report = message<Report>("report-battery")
        val got = checkNotNull(report.battery)
        assertEquals(BatteryHealth.good, got.health)
        assertEquals(312, got.cycles)
        assertEquals(Care.on, got.care)
        assertEquals(80, got.limit)
        assertEquals(raw, encode(report).decodeToString())
        val sent = Report(report.nonce, report.selection, report.network, report.incomingSip, report.audio, report.sms,
            version = "0.9.4", clock = report.clock, radio = report.radio, battery = Battery(BatteryHealth.good, 312, Care.on, 80))
        assertEquals(raw, encode(sent).decodeToString())
        // Last, also without radio or anything else optional.
        for (text in listOf(
            fixture("report.json").removeSuffix("}") + battery + "}",
            fixture("report-flow.json").removeSuffix("}") + battery + "}",
            fixture("report-version.json").removeSuffix("}") + ""","battery":{"health":"unknown","care":"unavailable"}}""",
        )) {
            val decoded = checkNotNull(decode<Report>(text.encodeToByteArray())) { text }
            assertNotNull(decoded.battery)
            assertEquals(text, encode(decoded).decodeToString())
        }
        for (bad in listOf(
            fixture("report-radio.json").replace(""","radio":""", "$battery,\"radio\":"),
            raw.replace(battery, ""","battery":null"""), raw.replace(battery, ""","battery":{}"""),
            raw.replace(""""limit":80""", """"limit":80,"serial":"x""""),
            raw.replace(""""cycles":312,"care":"on"""", """"care":"on","cycles":312"""),
        )) assertNull(bad, decode<Report>(bad.encodeToByteArray()))
        // The same vectors as Link's check: each row is a whole battery, "-" leaves a field out.
        val rows = fixture("battery.csv").lines()
        assertEquals("health,cycles,care,limit,valid", rows.first())
        assertTrue(rows.size > 40)
        for (row in rows.drop(1)) {
            val cells = csv(row).also { assertEquals(row, 5, it.size) }
            val fields = listOf("health", "cycles", "care", "limit").zip(cells).filter { it.second != "-" }.joinToString(",") { (name, value) ->
                if (name == "health" || name == "care") "\"$name\":\"$value\"" else "\"$name\":$value"
            }
            val text = raw.replace(battery, ""","battery":{$fields}""")
            assertEquals(row, cells[4] == "true", decode<Report>(text.encodeToByteArray()) != null)
        }
        for (make in listOf(
            { Battery(BatteryHealth.good, -1, Care.on, 80) },
            { Battery(BatteryHealth.good, MAX_CYCLES + 1, Care.on, 80) },
            { Battery(BatteryHealth.good, 1, Care.on, null) },
            { Battery(BatteryHealth.good, 1, Care.on, 100) },
            { Battery(BatteryHealth.good, 1, Care.off, 80) },
            { Battery(BatteryHealth.good, 1, Care.unavailable, 80) },
        )) assertTrue(runCatching(make).isFailure)
        // The widest battery fits beside every other field at its bounds and the widest radio.
        val longest = Report(report.nonce, Selection.unverified, Signal.needs_permission, Signal.needs_permission,
            Signal.needs_permission, Signal.needs_permission, Observation(Charge.unplugged, 100, -500, false, false, false),
            "999.999.999-abcdefgh", Clock(MAX_CLOCK_MILLIS, MAX_CLOCK_MILLIS, MAX_CLOCK_MILLIS),
            radio = Radio(Service.emergency, 4, Rat.nr_nsa, RSRP_RANGE.first, RSRQ_RANGE.first, SINR_RANGE.first, false),
            battery = Battery(BatteryHealth.over_voltage, MAX_CYCLES, Care.on, 95))
        assertTrue(encode(longest).size <= MAX_BYTES)
        assertNotNull(decode<Report>(encode(longest)))
    }

    /** Spam is the last field but for [Report.missed] (MissedFixtureTest), which always follows it. */
    @Test fun reportSpamIsTheLastFieldAndFollowsTheSharedVectors() {
        assertEquals("spam", SPAM_FIELD)
        val raw = fixture("report-spam.json")
        val spam = ""","spam":{"sipCallId":"3b2f6c1e-8d4a-4f7b-9c2e-5a1d0e6f7b8c"}"""
        assertEquals(fixture("report-battery.json").removeSuffix("}") + spam + "}", raw)
        val report = message<Report>("report-spam")
        assertEquals("3b2f6c1e-8d4a-4f7b-9c2e-5a1d0e6f7b8c", checkNotNull(report.spam).sipCallId)
        assertEquals(raw, encode(report).decodeToString())
        // Never the Call-ID in a log line or a message.
        assertEquals("Spam", report.spam.toString())
        val sent = Report(report.nonce, report.selection, report.network, report.incomingSip, report.audio, report.sms,
            version = "0.9.4", clock = report.clock, radio = report.radio, battery = report.battery,
            spam = Spam("3b2f6c1e-8d4a-4f7b-9c2e-5a1d0e6f7b8c"))
        assertEquals(raw, encode(sent).decodeToString())
        // Last, also without battery, radio or anything else optional.
        for (text in listOf(
            fixture("report.json").removeSuffix("}") + spam + "}",
            fixture("report-version.json").removeSuffix("}") + spam + "}",
            fixture("report-radio.json").removeSuffix("}") + spam + "}",
            fixture("observation.json").removeSuffix("}") + spam + "}",
        )) {
            val decoded = checkNotNull(decode<Report>(text.encodeToByteArray())) { text }
            assertNotNull(decoded.spam)
            assertEquals(text, encode(decoded).decodeToString())
        }
        val battery = ""","battery":{"health":"good","cycles":312,"care":"on","limit":80}"""
        for (bad in listOf(
            raw.replace(battery + spam, spam + battery),
            raw.replace(spam, ""","spam":null"""), raw.replace(spam, ""","spam":{}"""), raw.replace(spam, ""","spam":true"""),
            raw.replace(spam, ""","spam":{"sipCallId":null}"""), raw.replace(spam, ""","spam":{"sipCallId":""}"""),
            raw.replace(spam, ""","spam":"3b2f6c1e-8d4a-4f7b-9c2e-5a1d0e6f7b8c""""),
            raw.replace(""""sipCallId"""", """"SipCallId""""), raw.replace(spam, spam + spam),
            raw.replace("""7b8c"}""", """7b8c","number":"+31612345678"}"""),
            // The report that carries the label carries no call.
            fixture("report-call.json").removeSuffix("}") + spam + "}",
        )) assertNull(bad, decode<Report>(bad.encodeToByteArray()))
        assertTrue(runCatching {
            Report(report.nonce, report.selection, report.network, report.incomingSip, report.audio, report.sms,
                call = message<Report>("report-call").call, spam = report.spam)
        }.isFailure)
        // The same vectors as Link's check.
        val rows = fixture("spam-call-ids.csv").lines()
        assertEquals("value,valid", rows.first())
        assertTrue(rows.size > 20)
        for (row in rows.drop(1)) {
            val cells = csv(row).also { assertEquals(row, 2, it.size) }
            val valid = cells[1] == "true"
            assertEquals(row, valid, sipCallId(cells[0]))
            assertEquals(row, valid, runCatching { Spam(cells[0]) }.isSuccess)
            val text = raw.replace(spam, ""","spam":{"sipCallId":"${cells[0]}"}""")
            assertEquals(row, valid, decode<Report>(text.encodeToByteArray()) != null)
        }
        // The widest spam report fits: every field at its bounds but a call's, the widest radio and battery.
        val longest = Report(report.nonce, Selection.unverified, Signal.needs_permission, Signal.needs_permission,
            Signal.needs_permission, Signal.needs_permission, Observation(Charge.unplugged, 100, -500, false, false, false),
            "999.999.999-abcdefgh", Clock(MAX_CLOCK_MILLIS, MAX_CLOCK_MILLIS, MAX_CLOCK_MILLIS),
            radio = Radio(Service.emergency, 4, Rat.nr_nsa, RSRP_RANGE.first, RSRQ_RANGE.first, SINR_RANGE.first, false),
            battery = Battery(BatteryHealth.over_voltage, MAX_CYCLES, Care.on, 95),
            spam = Spam("ffffffff-ffff-ffff-ffff-ffffffffffff"))
        assertTrue(encode(longest).size <= MAX_BYTES)
        assertNotNull(decode<Report>(encode(longest)))
    }

    /** One CSV row: commas split cells; a quoted cell keeps its commas and turns "" into ". */
    private fun csv(row: String): List<String> {
        val cells = mutableListOf<String>()
        var i = 0
        while (i <= row.length) {
            if (i < row.length && row[i] == '"') {
                val cell = StringBuilder()
                i++
                while (true) {
                    if (row[i] == '"' && i + 1 < row.length && row[i + 1] == '"') { cell.append('"'); i += 2 }
                    else if (row[i] == '"') { i++; break }
                    else cell.append(row[i++])
                }
                cells += cell.toString()
                i++
            } else {
                val end = row.indexOf(',', i).let { if (it < 0) row.length else it }
                cells += row.substring(i, end)
                i = end + 1
            }
        }
        return cells
    }

    @Test fun rejectUntrustedOrIncompleteInput() {
        val i = fixture("invitation.json")
        for (host in listOf("localhost", "10.0.0.01", "::1", "127.0.0.1", "192.169.1.1", "172.32.0.1", "10.0.0.1/path")) {
            assertNull(decode<Invitation>(i.replace("192.168.10.2", host).toByteArray()))
        }
        val claim = message<Claim>("claim")
        val prefix = claim.credential.take(42)
        for (bad in listOf("", claim.binding, claim.credential + "=", prefix + "9", prefix + "+")) {
            assertNull(decode<Claim>(fixture("claim.json").replace(claim.credential, bad).toByteArray()))
        }
        val raw = fixture("report.json")
        val sms = ""","sms":"ready""""
        for (bad in listOf(
            "null", "{}", raw + raw, "x".repeat(MAX_BYTES + 1),
            raw.replace(sms, sms + sms), raw.replace(sms, ""","sms":null"""), raw.replace(sms, ""),
            raw.replace("incomingSip", "IncomingSip"), raw.replace("ready", "unexpected"),
            raw.replace("matched", "unexpected"), raw.replace("}", ""","body":"private"}"""),
        )) {
            assertNull(decode<Report>(bad.toByteArray()))
        }
        assertNull(decode<Routes>("""{"calls":true}""".toByteArray()))
    }

    @Test fun readinessMatchesLink() {
        val nonce = message<Challenge>("challenge").nonce
        val both = Challenge(nonce, Routes(true, true))
        val ready = Signal.ready
        val wrong = Report(message<Poll>("poll").binding, Selection.matched, ready, ready, ready, ready)
        assertEquals(Routes.OFF, both.eligible(true, null, 0))
        assertEquals(Routes.OFF, both.eligible(true, wrong, 0))
        val rows = fixture("readiness.csv").lines().drop(1)
        assertTrue(rows.isNotEmpty())
        for (line in rows) {
            val row = line.split(',')
            val challenge = Challenge(nonce, routes(row[2]))
            val report = Report(
                nonce, Selection.valueOf(row[4]), Signal.valueOf(row[5]), Signal.valueOf(row[6]),
                Signal.valueOf(row[7]), Signal.valueOf(row[8]),
            )
            val got = challenge.eligible(row[1].toBooleanStrict(), report, row[3].toLong())
            assertEquals(row[0], routes(row[9]), got)
        }
    }

    private fun routes(choice: String) = when (choice) {
        "off" -> Routes.OFF
        "calls" -> Routes(true, false)
        "sms" -> Routes(false, true)
        "both" -> Routes(true, true)
        else -> error("unknown route choice")
    }
}
