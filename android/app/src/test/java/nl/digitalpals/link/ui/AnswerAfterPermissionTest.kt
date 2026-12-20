package nl.digitalpals.link.ui

import android.app.Application
import android.content.Intent
import android.os.Bundle
import nl.digitalpals.link.call.CallKeyExtras
import nl.digitalpals.link.domain.CallKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Answer pressed while the phone asks for the microphone answers the ring it was pressed on
 * (contract 4.2, Rings), also when the call screen is made again meanwhile; CallManager then
 * does nothing when a later ring shows by the time the person replied.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AnswerAfterPermissionTest {
    private val first = CallKey("3f2c8a1e-7b4d-4c6e-9a1f-2b3c4d5e6f70", 1, 3)

    @Test
    fun theReplyAnswersTheRingAnswerWasPressedOn() {
        val answered = mutableListOf<CallKey>()
        val waiting = AnswerAfterPermission { answered += it }
        waiting.asked(first)
        waiting.replied()
        assertEquals(listOf(first), answered)
        // Only once.
        waiting.replied()
        assertEquals(listOf(first), answered)
    }

    @Test
    fun theRingSurvivesTheScreenBeingMadeAgain() {
        val before = AnswerAfterPermission { error("the old screen never answers") }
        before.asked(first)
        val saved = Bundle()
        before.save(saved)
        val answered = mutableListOf<CallKey>()
        val after = AnswerAfterPermission { answered += it }
        after.restore(saved)
        assertEquals(first, after.waiting)
        after.replied()
        assertEquals(listOf(first), answered)
        // Nothing waiting: nothing saved, nothing answered.
        val none = Bundle()
        AnswerAfterPermission { }.save(none)
        val fresh = AnswerAfterPermission { error("nothing to answer") }
        fresh.restore(none)
        fresh.replied()
        assertNull(fresh.waiting)
    }

    @Test
    fun aKeyGoesThroughAnIntentWhole() {
        val withRing = CallKeyExtras.read(CallKeyExtras.put(Intent("x"), CallKey("a", 2, 9)))
        assertEquals(CallKey("a", 2, 9), withRing)
        // A Link before rings: no ring, and none made up.
        assertEquals(CallKey("a", null, 9), CallKeyExtras.read(CallKeyExtras.put(Intent("x"), CallKey("a", null, 9))))
        // An intent without a key: none.
        assertNull(CallKeyExtras.read(Intent("x")))
        assertTrue(CallKeyExtras.read(null as Intent?) == null)
    }
}
