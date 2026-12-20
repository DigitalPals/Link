package nl.digitalpals.link.ui

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Access to Phones ends when the app really stops, not when a rotation or a fold recreates the activity. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PhonesLockTest {
    private var locks = 0

    private fun ActivityScenario<ComponentActivity>.show() = onActivity { a -> a.setContent { LockOnStop(a) { locks++ } } }

    @Test
    fun aRotationOrAFoldKeepsAccess() {
        ActivityScenario.launch(ComponentActivity::class.java).use { s ->
            s.show()
            shadowOf(Looper.getMainLooper()).idle()
            s.recreate()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(0, locks)
            // The new activity's screen: going to the background (or the phone locking) still locks.
            s.show()
            shadowOf(Looper.getMainLooper()).idle()
            s.moveToState(Lifecycle.State.CREATED)
            assertEquals(1, locks)
        }
    }

    @Test
    fun theBackgroundLocks() {
        ActivityScenario.launch(ComponentActivity::class.java).use { s ->
            s.show()
            shadowOf(Looper.getMainLooper()).idle()
            s.moveToState(Lifecycle.State.CREATED)
            assertEquals(1, locks)
        }
    }
}
