package nl.digitalpals.link.gateway.contract

import io.github.sparkcyf.voicesipagent.gateway.GatewayConfig
import io.github.sparkcyf.voicesipagent.voice.VoiceFormat
import java.util.Properties
import org.junit.Assert.*
import org.junit.Test

class VoiceTest {
    private fun fixture(name: String) = checkNotNull(javaClass.getResource("/$name")).readText().removeSuffix("\n")

    private fun rows(name: String) = fixture("voice-$name.csv").lines().drop(1)
        .also { check(it.isNotEmpty()) }.map { it.split(',') }

    private fun profile() = checkNotNull(decode<VoiceProfile>(fixture("voice.json").toByteArray()))

    @Test fun privateProfile() {
        val raw = fixture("voice.json")
        val voice = profile()
        val claim = checkNotNull(decode<Claim>(fixture("claim.json").toByteArray()))
        assertTrue(voice.matches(claim))
        assertFalse(voice.matches(Claim(claim.credential, voice.password)))
        assertFalse(voice.matches(Claim(voice.password, voice.binding)))
        val output = listOf(voice, Registration(voice.account, true, 300, 0)).toString()
        for (secret in listOf(voice.binding, voice.account, voice.password)) assertFalse(output.contains(secret))
        for (bad in listOf(
            raw.replace(voice.account, "pixel-1"),
            raw.replace(voice.account, voice.account.uppercase()),
            raw.replace(voice.password, voice.binding),
            raw.replace(voice.password, voice.password + "="),
            raw.replace("}", ""","host":"192.168.10.2"}"""),
            raw.replace("{", """{"account":"extra","""),
            raw.replace("password", "Password"),
        )) assertNull(decode<VoiceProfile>(bad.toByteArray()))
    }

    @Test fun sipAndMediaProfile() {
        val p = Properties().apply { load(fixture("voice.properties").reader()) }
        assertEquals(p["path"], VOICE_PATH)
        assertEquals(p["port"], SIP_PORT.toString())
        assertEquals(p["registerSeconds"], REGISTER_SECONDS.toString())
        assertEquals(p["incoming"], INCOMING_TARGET)
        assertEquals(p["caller"], CALLER_HEADER)
        val names = mapOf("opus/48000/2" to "opus", "PCMU/8000" to "ulaw", "PCMA/8000" to "alaw")
        assertEquals(p["codecs"], voiceCodecs.joinToString(",") { names.getValue(it) })
        assertEquals(p["pcmHz"], DigitalAudio.format.sampleRate.toString())
        assertEquals(p["frameMs"], VoiceFormat.FRAME_MS.toString())
        assertEquals(320, DigitalAudio.format.frameSamples)
    }

    @Test fun admission() {
        val account = profile().account
        for (r in rows("admission")) {
            val observed = if (r[3].toBooleanStrict()) account else "pixel-" + "0".repeat(32)
            val registration = Registration(observed, r[4].toBooleanStrict(), r[5].toInt(), r[6].toLong())
            for (sms in listOf(true, false)) {
                val routes = Routes(r[2].toBooleanStrict(), sms)
                val result = routes.admitCall(r[1].toBooleanStrict(), registration.current(account), r[7].toBooleanStrict())
                assertEquals(r[0], Admission.valueOf(r[8]), result)
            }
        }
        assertFalse(Registration("", true, 300, 0).current(""))
    }

    @Test fun callerPrivacyAndCanonicalTargets() {
        for (r in rows("caller")) {
            val value = incomingCaller(Presentation.valueOf(r[1]), r[2].ifEmpty { null })
            assertTrue(r[0], r[3] == value)
        }
        for (r in rows("target")) assertEquals(r[0], r[2].toBooleanStrict(), dialTarget(r[1]))
        assertFalse(dialTarget("1233\n"))
    }

    @Test fun preflightAllowsSetupWithoutOpeningCallAudio() {
        val nonce = checkNotNull(decode<Challenge>(fixture("challenge.json").toByteArray())).nonce
        val challenge = Challenge(nonce, Routes(true, true))
        for (r in rows("preflight")) {
            val audio = AudioPreflight(Signal.valueOf(r[1]), Signal.valueOf(r[2])).signal()
            assertEquals(r[0], Signal.valueOf(r[3]), audio)
            val report = Report(nonce, Selection.matched, Signal.ready, Signal.ready, audio, Signal.ready)
            assertEquals(r[0], Routes(r[4].toBooleanStrict(), true), challenge.eligible(true, report, 0))
        }
    }

    @Test fun verifyBothPathsAfterConnection() {
        assertEquals(GatewayConfig().mediaSetupTimeoutMs, DigitalAudio.SETUP_MILLIS)
        for (r in rows("audio")) {
            val audio = DigitalAudio(Signal.valueOf(r[3]), Signal.valueOf(r[4]))
            val result = audio.verify(MediaState.valueOf(r[1]), r[2].toLong())
            assertEquals(r[0], MediaState.valueOf(r[5]), result)
        }
        for (down in Signal.entries) for (up in Signal.entries) {
            val result = DigitalAudio(down, up).verify(MediaState.verifying, 0)
            assertEquals(down == Signal.ready && up == Signal.ready, result == MediaState.verified)
        }
    }

    @Test fun onlyConnectedKeypadEvents() {
        for (digit in "0123456789*#") {
            assertTrue(keypadTone(true, digit))
            assertFalse(keypadTone(false, digit))
        }
        for (digit in "ABCD+,; \n") assertFalse(keypadTone(true, digit))
    }
}
