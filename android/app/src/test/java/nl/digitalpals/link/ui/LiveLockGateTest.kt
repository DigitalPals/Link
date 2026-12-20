package nl.digitalpals.link.ui

import android.app.Application
import android.app.KeyguardManager
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The live view and the lock screen (contract 4.16): over it only for the intent of the ring this
 * phone sent to the assistant, never left over for a later one; while locked, what is said stays
 * hidden until the phone is unlocked.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class LiveLockGateTest {
    @Test
    fun overTheLockScreenOnlyForTheRingsOwnIntent() {
        ActivityScenario.launch(ComponentActivity::class.java).use { s ->
            s.onActivity { a ->
                val gate = LiveLockGate(a)
                gate.take(fromRing = true)
                assertTrue(shadowOf(a).showWhenLocked)
                // Home's bar or a notification later: not over the lock screen any more.
                gate.take(fromRing = false)
                assertFalse(shadowOf(a).showWhenLocked)
            }
        }
    }

    @Test
    fun lockedUntilTheSystemUnlocks() {
        ActivityScenario.launch(ComponentActivity::class.java).use { s ->
            s.onActivity { a ->
                val keyguard = shadowOf(a.getSystemService(KeyguardManager::class.java))
                keyguard.setKeyguardLocked(true)
                val gate = LiveLockGate(a)
                gate.take(fromRing = true)
                assertTrue(gate.locked.value)
                gate.unlock()
                assertTrue("still locked until the person unlocks", gate.locked.value)
                keyguard.setKeyguardLocked(false)
                assertFalse(gate.locked.value)
                // Locked again (the screen went off): checked again when it comes back.
                keyguard.setKeyguardLocked(true)
                gate.refresh()
                assertTrue(gate.locked.value)
            }
        }
    }
}
