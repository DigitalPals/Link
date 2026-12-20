package nl.digitalpals.link.gateway.pairing

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.os.Parcel
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/** The real screen and worker. Without Android's keystore every check ends in a storage error. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PairingActivityTest {
    private fun screen(controller: ActivityController<PairingActivity>) =
        controller.get().findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as GatewayScreen

    /** Runs the main thread until [done], while the worker answers in the background. */
    private fun settle(done: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!done()) {
            assertTrue("timed out", System.currentTimeMillis() < end)
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
    }

    @Test fun aClaimAnsweredAfterThePixelLockedNeverLeavesSetupBusy() {
        val controller = Robolectric.buildActivity(PairingActivity::class.java).setup()
        val screen = screen(controller)
        settle { screen.board != null }
        screen.actions.submit("made-up".encodeToByteArray(), 1)
        assertTrue(screen.claiming)
        // Locked before Link answered: that answer is stale when it arrives.
        controller.pause().stop()
        val stale = screen.board
        controller.start().resume()
        settle { !screen.claiming && screen.board !== stale }
        controller.pause().stop().destroy()
    }

    @Test fun manualRecoveryOpensAndroidSettingsWithoutPassingAnySavedValues() {
        val controller = Robolectric.buildActivity(PairingActivity::class.java).create()
        screen(controller).actions.openAndroidSettings()
        val intent = shadowOf(controller.get()).nextStartedActivity
        assertEquals(Settings.ACTION_SETTINGS, intent.action)
        assertNull(intent.data)
        assertNull(intent.extras)
        controller.destroy()
    }

    @Test fun aFreshLaunchFromTheNoticeOpensStatusEvenWhilePairing() {
        val pending = Fixtures.setup().copy(saved = nl.digitalpals.link.gateway.Saved.pending,
            state = nl.digitalpals.link.gateway.State.pending)
        for ((intent, wizard) in listOf(
            Intent().setAction(Notices.OPEN_STATUS) to false,
            Intent() to true,
        )) {
            val app = org.robolectric.RuntimeEnvironment.getApplication()
            val controller = Robolectric.buildActivity(PairingActivity::class.java,
                intent.setClass(app, PairingActivity::class.java)).create()
            val screen = screen(controller)
            screen.show(Dashboard(pending, controller.get().resources, controller.get().packageName))
            // From the notice: Status. Otherwise the wizard, where it resumes.
            assertEquals(intent.action.toString(), wizard, screen.wizard.page != null)
            if (!wizard) assertEquals(Place.status, screen.place)
            controller.destroy()
        }
    }

    @Test fun anEndingFromBeforeTheScreenOpenedLeavesTheNoticeOnStatus() {
        // Link ended the pairing while an earlier screen was open.
        PairingActivity.Memory.note = SetupNote.ended
        PairingActivity.Memory.noteId++
        val ended = Fixtures.setup().copy(note = SetupNote.ended, noteId = PairingActivity.Memory.noteId)
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val controller = Robolectric.buildActivity(PairingActivity::class.java,
            Intent(app, PairingActivity::class.java).setAction(Notices.OPEN_STATUS)).create()
        val screen = screen(controller)
        screen.show(Dashboard(ended, controller.get().resources, controller.get().packageName))
        assertEquals(Place.status, screen.place)
        assertNull(screen.wizard.page)
        // A new ending after it opened still opens the wizard at the SIM step.
        PairingActivity.Memory.noteId++
        screen.show(Dashboard(ended.copy(noteId = PairingActivity.Memory.noteId), controller.get().resources,
            controller.get().packageName))
        assertEquals(Page.sim, screen.wizard.page)
        PairingActivity.Memory.note = null
        controller.destroy()
    }

    @Test fun rotationKeepsTheConfirmedSimButNeverTheInvitation() {
        val two = listOf(Choice(Fixtures.SUBSCRIPTION, 0), Choice(40001, 1, embedded = true))
        // Steps 1 to 4 done: the wizard resumes at the SIM step.
        val facts = Fixtures.setup(choices = two).copy(done = setOf(Step.root, Step.permissions, Step.battery, Step.startByItself),
            choice = CallsChoice.textsOnly)
        fun show(controller: ActivityController<PairingActivity>) = screen(controller).show(
            Dashboard(facts, controller.get().resources, controller.get().packageName))
        fun all(view: View): List<View> = listOf(view) + if (view is ViewGroup)
            (0 until view.childCount).flatMap { all(view.getChildAt(it)) } else emptyList()
        val first = Robolectric.buildActivity(PairingActivity::class.java).create()
        show(first)
        val screen = screen(first)
        all(screen).first { it.contentDescription?.startsWith("SIM 1,") == true }.performClick()
        all(screen).filterIsInstance<CheckBox>().single().performClick()
        all(screen).filterIsInstance<Button>().single { it.text == first.get().getString(R.string.act_continue) }.performClick()
        assertEquals(Page.scan, screen.wizard.page)
        all(screen).filterIsInstance<Button>().single { it.text == first.get().getString(R.string.wz_type) }.performClick()
        assertNotNull(screen.field.parent)
        screen.field.setText(Fixtures.INVITATION)
        val state = Bundle()
        first.saveInstanceState(state)
        first.destroy()
        // Nothing typed reaches the saved state, in any form.
        val parcel = Parcel.obtain()
        try {
            state.writeToParcel(parcel, 0)
            val bytes = parcel.marshall()
            for (encoded in listOf(Fixtures.INVITATION.toByteArray(Charsets.UTF_16LE), Fixtures.INVITATION.toByteArray())) {
                assertFalse((0..bytes.size - encoded.size).any { i -> encoded.indices.all { bytes[i + it] == encoded[it] } })
            }
        } finally { parcel.recycle() }
        // The new screen opens on the same page, typing, with SIM 1 still chosen and confirmed.
        val second = Robolectric.buildActivity(PairingActivity::class.java).create(state)
        show(second)
        val again = screen(second)
        assertEquals(Page.scan, again.wizard.page)
        assertEquals(Fixtures.SUBSCRIPTION, again.wizard.chosen)
        assertTrue(all(again).filterIsInstance<CheckBox>().isEmpty())
        assertNotNull(again.field.parent)
        assertTrue(again.field.text.isEmpty())
        second.destroy()
    }

    @Test fun theNoticeOpensStatusAndNothingElseMoves() {
        val controller = Robolectric.buildActivity(PairingActivity::class.java).setup()
        val screen = screen(controller)
        settle { screen.board != null }
        screen.openGuide(Guide.report)
        controller.newIntent(Intent(controller.get(), PairingActivity::class.java))
        assertEquals(Guide.report, screen.guide)
        controller.newIntent(Intent(controller.get(), PairingActivity::class.java).setAction(Notices.OPEN_STATUS))
        assertEquals(Place.status, screen.place)
        assertNull(screen.guide)
        controller.pause().stop().destroy()
    }
    /** A settings page Android guards (a SecurityException): the next one opens, and the screen goes on. */
    @Test fun aGuardedSettingsPageOpensTheNext() {
        val controller = Robolectric.buildActivity(PairingActivity::class.java).setup()
        val activity = controller.get()
        val instrumentation = Activity::class.java.getDeclaredField("mInstrumentation")
            .apply { isAccessible = true }.get(activity) as Instrumentation
        val guard = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action == Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS) throw SecurityException("guarded")
                return null
            }
        }
        instrumentation.addMonitor(guard)
        try {
            screen(controller).actions.spamLabels()
            assertEquals(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS, shadowOf(activity).nextStartedActivity?.action)
        } finally {
            instrumentation.removeMonitor(guard)
        }
        controller.pause().stop().destroy()
    }

    @Test fun theWhombatCodeIsNeverSavedWithTheScreen() {
        val controller = Robolectric.buildActivity(PairingActivity::class.java).create()
        val screen = screen(controller)
        screen.show(Dashboard(Fixtures.paired(), controller.get().resources, controller.get().packageName))
        screen.openGuide(Guide.whombat)
        screen.showWhombat(WhombatUsbScreen(WhombatUsbView(WhombatState.on, 1), tetherOn = true, checked = true,
            phase = UsbPhase.waitingForUsb, tethered = false, upstream = Upstream.none, answer = null, adb = false))
        screen.reveal(Fixtures.WHOMBAT_CODE)
        val code = screen.findViewWithTag<ViewGroup>(WhombatPage.CODE)
        assertEquals("5be1 07c2 9d44 a8f3", (code.getChildAt(0) as android.widget.TextView).text.toString())
        val state = Bundle()
        controller.saveInstanceState(state)
        val parcel = Parcel.obtain()
        try {
            state.writeToParcel(parcel, 0)
            val bytes = parcel.marshall()
            for (words in listOf(Fixtures.WHOMBAT_CODE, Fixtures.WHOMBAT_CODE.replace(" ", ""), "5be1")) {
                for (encoded in listOf(words.toByteArray(Charsets.UTF_16LE), words.toByteArray())) {
                    assertFalse(words, (0..bytes.size - encoded.size).any { i -> encoded.indices.all { bytes[i + it] == encoded[it] } })
                }
            }
        } finally { parcel.recycle() }
        // The place comes back, the code doesn't.
        val next = Robolectric.buildActivity(PairingActivity::class.java).create(state)
        val again = screen(next)
        again.show(Dashboard(Fixtures.paired(), next.get().resources, next.get().packageName))
        again.showWhombat(WhombatUsbScreen(WhombatUsbView(WhombatState.on, 1), tetherOn = true, checked = true,
            phase = UsbPhase.waitingForUsb, tethered = false, upstream = Upstream.none, answer = null, adb = false))
        assertEquals(Guide.whombat, again.guide)
        assertNull(again.findViewWithTag<View>(WhombatPage.CODE))
        controller.destroy()
        next.destroy()
    }
}
