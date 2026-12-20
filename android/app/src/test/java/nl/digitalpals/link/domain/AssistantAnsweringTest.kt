package nl.digitalpals.link.domain

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import nl.digitalpals.link.RepoFiles
import nl.digitalpals.link.api.ApiException
import nl.digitalpals.link.api.CallView
import nl.digitalpals.link.api.LinkJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `assistant.answered` pushes (contract 5.7): one notice per call naming the caller as this phone
 * does, the neutral words when it can't, and none for a call that ended, a phone took, or the
 * live view already shows. Names and numbers are made up.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AssistantAnsweringTest {
    private class Shown : AnsweringNotifier {
        val alerts = mutableListOf<AnsweringAlert>()
        val cancelled = mutableListOf<String>()
        var cancelledAll = 0
        override fun show(alert: AnsweringAlert) { alerts += alert }
        override fun cancel(callId: String) { cancelled += callId }
        override fun cancelAll() { cancelledAll++ }
    }

    private val fixture = PushMessage.parse(
        Json.decodeFromString(MapSerializer(String.serializer(), String.serializer()), RepoFiles.fixture("push_fcm_assistant_answered.json")),
    )!!

    private val assistantCall: CallView =
        LinkJson.decodeFromString(CallView.serializer(), RepoFiles.fixture("call_inbound_assistant.json"))

    private inner class Rig(
        var enrolled: Boolean = true,
        val now: Long = fixture.sentAtMs + 1_000,
        var call: suspend (String) -> CallView = { assistantCall },
        var book: Map<String, ContactMatch> = emptyMap(),
        var shows: String? = null,
    ) {
        val shown = Shown()
        var saved: Map<String, Long> = emptyMap()
        val lookups = mutableListOf<String>()
        val answering = AssistantAnswering(
            enrolled = { enrolled },
            dedupe = PushDedupe(),
            saveDedupe = { saved = it },
            notifier = shown,
            call = { id -> lookups += id; call(id) },
            contacts = { n -> book[n] },
            liveShows = { id -> id == shows },
            clock = { now },
        )
    }

    @Test
    fun aCallThatEndsDuringTheLookupPostsNothing() = runTest {
        val looking = CompletableDeferred<CallView>()
        val r = Rig(call = { looking.await() })
        val pending = async { r.answering.onPush(fixture) }
        runCurrent()
        assertEquals(listOf(fixture.callId), r.lookups)
        // The call ends (or a phone takes it) while Link is read: its notification goes, before it exists.
        r.answering.over(fixture.callId)
        // The lookup's view was read just before the end.
        looking.complete(assistantCall)
        assertNull(pending.await())
        assertTrue(r.shown.alerts.isEmpty())
    }

    @Test
    fun theLiveViewShowingTakesItAwayWithoutBlockingTheCall() = runTest {
        val r = Rig()
        r.answering.shown(fixture.callId)
        assertEquals(listOf(fixture.callId), r.shown.cancelled)
        // Shown and closed before the push came: the notice still posts (the call is still with the assistant).
        assertEquals(fixture.callId, r.answering.onPush(fixture)!!.callId)
        // Ended before its push came: none.
        val s = Rig()
        s.answering.over(fixture.callId)
        assertNull(s.answering.onPush(fixture))
        assertTrue(s.lookups.isEmpty())
    }

    @Test
    fun theFixtureParsesAsAnAnsweredPush() {
        assertEquals(PushMessage.Kind.ASSISTANT_ANSWERED, fixture.kind)
        assertEquals("7c8d9e0f-1a2b-4c3d-8e4f-5a6b7c8d9e0f", fixture.callId)
        assertEquals(assistantCall.callId, fixture.callId)
    }

    @Test
    fun onceACallNamingTheContact() = runTest {
        val r = Rig(book = mapOf("+31612345678" to ContactMatch("Anna de Vries", "Mobile")))
        val alert = r.answering.onPush(fixture)!!
        assertEquals("The assistant is answering", alert.title)
        assertEquals("Anna de Vries", alert.body)
        assertTrue(alert.private)
        assertEquals(fixture.expiresAtS * 1000, alert.expiresAtMs)
        assertEquals(listOf(alert), r.shown.alerts)
        assertTrue(r.saved.containsKey("${fixture.callId}|assistant.answered"))
        // FCM delivers it again: shown once.
        assertNull(r.answering.onPush(fixture))
        assertEquals(1, r.shown.alerts.size)
        assertFalse("Anna" in alert.toString())
    }

    // ---- suspected spam (4.19) ----

    private val spamPush = PushMessage.parse(
        Json.decodeFromString(MapSerializer(String.serializer(), String.serializer()), RepoFiles.fixture("push_fcm_assistant_answered_spam.json")),
    )!!

    private val spamCall: CallView =
        LinkJson.decodeFromString(CallView.serializer(), RepoFiles.fixture("call_inbound_spam_assistant.json"))

    @Test
    fun suspectedSpamHasItsOwnWordsAndTheCallerBesideThem() = runTest {
        val r = Rig(call = { spamCall }, book = mapOf("+31612345678" to ContactMatch("Anna de Vries", "Mobile")))
        val alert = r.answering.onPush(spamPush)!!
        assertEquals("Suspected spam call", alert.title)
        assertEquals("The assistant is answering it. Open Link to follow it or pick up.", alert.body)
        assertTrue(alert.suspectedSpam)
        // The contact's name beside the words, never in place of them, and never on the lock screen.
        assertEquals("Anna de Vries", alert.caller)
        assertTrue(alert.private)
        assertFalse("Anna" in alert.toString())
        // Without a contact: the number.
        assertEquals("06 1234 5678", Rig(call = { spamCall }).answering.onPush(spamPush)!!.caller)
    }

    @Test
    fun suspectedSpamWordsWhenLinkCantSayWho() = runTest {
        val r = Rig(call = { throw IOException("offline") })
        val alert = r.answering.onPush(spamPush)!!
        assertEquals("Suspected spam call", alert.title)
        assertEquals("The assistant is answering it. Open Link to follow it or pick up.", alert.body)
        assertNull(alert.caller)
        assertFalse(alert.private)
    }

    @Test
    fun theCallViewsLabelIsEnoughWithoutThePushFlag() = runTest {
        // A push without the flag (an older server's words) for a call whose view has the label.
        val plain = spamPush.copy(suspectedSpam = false)
        val alert = Rig(call = { spamCall }).answering.onPush(plain)!!
        assertEquals("Suspected spam call", alert.title)
        assertTrue(alert.suspectedSpam)
        // Neither says so: the words as before.
        val none = Rig(call = { spamCall.copy(suspectedSpam = null) }).answering.onPush(plain)!!
        assertEquals("The assistant is answering", none.title)
        assertEquals("06 1234 5678", none.body)
        assertFalse(none.suspectedSpam)
        assertNull(none.caller)
    }

    @Test
    fun theNumberWithoutAContactAndWithheldWithoutANumber() = runTest {
        val r = Rig()
        assertEquals("06 1234 5678", r.answering.onPush(fixture)!!.body)
        val w = Rig(call = { assistantCall.copy(remote = assistantCall.remote.copy(number = null, presentation = "restricted")) })
        assertEquals("Withheld number", w.answering.onPush(fixture)!!.body)
    }

    @Test
    fun theNeutralWordsWhenLinkCantSay() = runTest {
        for (failure in listOf<suspend (String) -> CallView>({ throw IOException("offline") }, { throw ApiException(500, "internal") })) {
            val r = Rig(call = failure)
            val alert = r.answering.onPush(fixture)!!
            assertEquals("The assistant is answering a call", alert.title)
            assertEquals("Open Link to follow it or pick up.", alert.body)
            assertFalse(alert.private)
        }
        // Too slow: the neutral words, without waiting longer than the lookup's limit.
        val slow = Rig(call = { awaitCancellation() })
        assertEquals("Open Link to follow it or pick up.", slow.answering.onPush(fixture)!!.body)
    }

    @Test
    fun noneForACallThatIsOverOrGone() = runTest {
        for (over in listOf(
            assistantCall.copy(state = "ended", endReason = "caller_cancelled"),
            assistantCall.copy(state = "answering", device = "answered_elsewhere"),
            assistantCall.copy(state = "answering", device = "answered"),
        )) {
            val r = Rig(call = { over })
            assertNull(r.answering.onPush(fixture))
            assertTrue(r.shown.alerts.isEmpty())
        }
        val gone = Rig(call = { throw ApiException(404, "call_not_found") })
        assertNull(gone.answering.onPush(fixture))
        assertTrue(gone.shown.alerts.isEmpty())
    }

    @Test
    fun noneWhileTheLiveViewShowsTheCall() = runTest {
        val r = Rig(shows = fixture.callId)
        assertNull(r.answering.onPush(fixture))
        assertTrue(r.lookups.isEmpty())
        assertTrue(r.shown.alerts.isEmpty())
        // The live view opening (or the call ending) takes a shown one away.
        val s = Rig()
        s.answering.onPush(fixture)
        s.answering.over(fixture.callId)
        assertEquals(listOf(fixture.callId), s.shown.cancelled)
    }

    @Test
    fun ignoredWhenExpiredSignedOutOrAnotherKind() = runTest {
        assertNull(Rig(now = fixture.expiresAtS * 1000).answering.onPush(fixture))
        assertNull(Rig(enrolled = false).answering.onPush(fixture))
        val r = Rig()
        assertNull(r.answering.onPush(fixture.copy(kind = PushMessage.Kind.ASSISTANT_MESSAGE)))
        assertTrue(r.shown.alerts.isEmpty())
        r.answering.clear()
        assertEquals(1, r.shown.cancelledAll)
    }

    @Test
    fun aSignOutDuringTheLookupPostsNothing() = runTest {
        lateinit var r: Rig
        r = Rig(call = { r.answering.clear(); r.enrolled = false; assistantCall })
        assertNull(r.answering.onPush(fixture))
        assertTrue(r.shown.alerts.isEmpty())
    }
}
