package nl.digitalpals.link.ui

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import nl.digitalpals.link.api.RestartTarget
import nl.digitalpals.link.store.ServerPageController
import nl.digitalpals.link.store.StatusState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The restart's confirm sheet holds only the fingerprint check just made: it goes when the Link
 * server's page goes and when the app really stops, so the sheet never comes back by itself and
 * every restart asks again. A rotation or a fold keeps it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RestartAskTest {
    private val ctl = ServerPageController(CoroutineScope(Dispatchers.Unconfined), { null }, MutableStateFlow(StatusState()))
    private val onPage = mutableStateOf(true)

    private fun ActivityScenario<ComponentActivity>.show() = onActivity { a -> a.setContent { EndsWithThePage(a, onPage.value, ctl::dismiss) } }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private val asked get() = ctl.state.value.restart.asked

    @Test
    fun leavingThePageDropsTheConfirm() {
        ActivityScenario.launch(ComponentActivity::class.java).use { s ->
            s.show()
            idle()
            ctl.ask(RestartTarget.CALLSVC)
            assertEquals(RestartTarget.CALLSVC, asked)
            onPage.value = false
            idle()
            assertNull(asked)
            // Back on the page: no sheet until the check passes again.
            onPage.value = true
            idle()
            assertNull(asked)
        }
    }

    @Test
    fun theBackgroundDropsTheConfirmButAFoldKeepsIt() {
        ActivityScenario.launch(ComponentActivity::class.java).use { s ->
            s.show()
            idle()
            ctl.ask(RestartTarget.ASTERISK)
            s.recreate()
            s.show()
            idle()
            assertEquals(RestartTarget.ASTERISK, asked)
            s.moveToState(Lifecycle.State.CREATED)
            assertNull(asked)
        }
    }
}
