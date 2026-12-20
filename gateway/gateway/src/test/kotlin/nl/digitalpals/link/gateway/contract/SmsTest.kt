package nl.digitalpals.link.gateway.contract

import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

class SmsTest {
    private fun fixture(name: String) = checkNotNull(javaClass.getResource("/$name")).readText().removeSuffix("\n")

    private fun rows(name: String) = fixture("sms-$name.csv").lines().drop(1)
        .also { check(it.isNotEmpty()) }.map { it.split(',') }

    private inline fun <reified T : Message> message(name: String) =
        checkNotNull(decode<T>(fixture("$name.json").toByteArray()))

    private val command = message<SmsCommand>("sms-command")
    private val incoming = message<SmsIncoming>("sms-incoming")
    private val result = message<SmsResult>("sms-result")
    private val binding = message<Poll>("poll").binding
    private val text = "Groet 🌍\n東京 <&> e\u0301\u2028".repeat(4)

    @Test fun orderedMultipartReceiptAndUnicode() {
        assertTrue(command.binding == binding && command.recipient() == "+31612345678" && command.text() == text)
        assertTrue(incoming.binding == binding && incoming.id != command.id && incoming.origin() == "Link")
        assertTrue(incoming.text() == text && incoming.received == 2000000000123L)
        // Split across a surrogate pair. Validate after joining, without normalizing.
        val parts = listOf(text.take(7), text.drop(7))
        val joined = SmsIncoming.received(binding, incoming.id, incoming.received, "Link", parts)
        assertTrue(encode(joined).contentEquals(encode(incoming)))
        for (invalid in listOf(emptyList(), listOf(""), listOf("\uD800"), List(256) { "a" })) {
            assertThrows(IllegalArgumentException::class.java) {
                SmsIncoming.received(binding, incoming.id, 1, "Link", invalid)
            }
        }
        val large = "a".repeat(MAX_SMS_TEXT_BYTES)
        val raw = encode(SmsIncoming.received(binding, incoming.id, 1, "Link", listOf(large)))
        assertTrue(raw.size in (MAX_BYTES + 1)..MAX_SMS_BYTES)
        assertTrue(decode<SmsIncoming>(raw)?.text() == large)
        assertThrows(IllegalArgumentException::class.java) {
            SmsIncoming.received(binding, incoming.id, 1, "Link", listOf(large + "a"))
        }
    }

    @Test fun canonicalPrivateMessagesOnly() {
        val raw = fixture("sms-command.json")
        fun encoded(value: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(value.encodeToByteArray())
        val output = listOf(command, incoming, result).toString()
        for (secret in listOf(binding, command.id, incoming.id, text, command.recipient(), incoming.origin())) {
            assertFalse(output.contains(secret) || output.contains(encoded(secret)))
        }
        for (bad in listOf(
            "{}", raw + raw, raw.replace(command.id, binding), raw.replace("{", """{"id":"extra","""),
            raw.replace("}", ""","subscription":1}"""), raw.replace("body", "Body"),
        )) assertNull(decode<SmsCommand>(bad.toByteArray()))
        for (bad in listOf("_w", "YR", encoded(text) + "=", "")) {
            assertNull(decode<SmsCommand>(raw.replace(encoded(text), bad).toByteArray()))
        }
        for (bad in listOf("1233", "112", "+31900123456", "0612345678", "+31612345678\n")) {
            assertNull(decode<SmsCommand>(raw.replace(encoded(command.recipient()), encoded(bad)).toByteArray()))
        }
    }

    @Test fun neverResubmitAReservedCommand() {
        for (r in rows("dispatch")) {
            val current = if (r[1] == "old") message<Challenge>("challenge").nonce else binding
            val previous = when (r[3]) {
                "none" -> null
                "same" -> message<SmsCommand>("sms-command")
                "changed" -> checkNotNull(decode<SmsCommand>(
                    fixture("sms-command.json").replaceAfter("\"body\":", "\"YQ\"}").toByteArray(),
                ))
                else -> error("unknown case")
            }
            for (calls in listOf(true, false)) {
                val routes = Routes(calls, r[2].toBooleanStrict())
                assertEquals(r[0], SmsDecision.valueOf(r[4]), command.decide(current, routes, previous))
            }
        }
    }

    @Test fun sendAndDeliveryAreIndependent() {
        for (r in rows("outcomes")) {
            val parts = r[1].split(' ').map {
                SmsPart(SmsSend.valueOf(it.substringBefore(':')), SmsDelivery.valueOf(it.substringAfter(':')))
            }
            val summary = SmsResult.summarize(binding, command.id, parts)
            assertEquals(r[0], SmsSend.valueOf(r[2]), summary.send)
            assertEquals(r[0], SmsDelivery.valueOf(r[3]), summary.delivery)
            if (r[0] == "all_sent") assertTrue(encode(summary).contentEquals(encode(result)))
        }
        val raw = fixture("sms-result.json")
        for (bad in listOf(
            raw.replace("sent", "queued"), raw.replace("unknown", "sent"),
            raw.replace("sent", "uncertain").replace("unknown", "delivered"),
            raw.replace("\"parts\":2", "\"parts\":0"), raw.replace("\"parts\":2", "\"parts\":256"),
        )) assertNull(decode<SmsResult>(bad.toByteArray()))
    }

    @Test fun accessAndPossibleDelaysDoNotControlVoice() {
        val challenge = Challenge(message<Challenge>("challenge").nonce, Routes(true, true))
        for (restriction in ProtectedTexts.entries) {
            val access = SmsAccess(true, true, true, Signal.ready, restriction)
            for ((sample, expected) in listOf(
                access to Signal.ready,
                access.copy(canReceive = false) to Signal.needs_permission,
                access.copy(canSend = false) to Signal.needs_permission,
                access.copy(unlocked = false, canSend = false) to Signal.needs_unlock,
                access.copy(nativeAccess = Signal.unavailable) to Signal.unavailable,
            )) {
                assertEquals(expected, sample.signal())
                val report = Report(challenge.nonce, Selection.matched, Signal.ready, Signal.ready, Signal.ready, sample.signal())
                assertEquals(Routes(true, expected == Signal.ready), challenge.eligible(true, report, 0))
            }
        }
    }
}
