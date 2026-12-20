package nl.digitalpals.link.gateway.pairing

import android.app.ActivityManager
import android.os.PowerManager
import android.provider.Settings
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Wizard step 3: done only when Android's “Unrestricted” holds, and each button opens the page that can change it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PowerTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Test fun batteryIsDoneOnlyWhenOptimisationIsOffAndBackgroundUseIsAllowed() {
        val power = shadowOf(checkNotNull(app.getSystemService(PowerManager::class.java)))
        val activity = shadowOf(checkNotNull(app.getSystemService(ActivityManager::class.java)))
        // A fresh install: optimised, so the prompt.
        power.setIgnoringBatteryOptimizations(app.packageName, false)
        activity.setBackgroundRestricted(false)
        Power.read(app).let {
            assertEquals(Power(optimised = true, restricted = false), it)
            assertFalse(it.unrestricted)
            val prompt = Power.prompt(app, it)
            assertEquals(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, prompt.action)
            assertEquals("package:${app.packageName}", prompt.dataString)
        }
        // Optimisation off but background use restricted: the prompt can't lift that, the app's page can.
        power.setIgnoringBatteryOptimizations(app.packageName, true)
        activity.setBackgroundRestricted(true)
        Power.read(app).let {
            assertFalse(it.unrestricted)
            assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Power.prompt(app, it).action)
        }
        activity.setBackgroundRestricted(false)
        assertTrue(Power.read(app).unrestricted)
        // Another app's exemption says nothing about this one.
        power.setIgnoringBatteryOptimizations(app.packageName, false)
        power.setIgnoringBatteryOptimizations("com.example.other", true)
        assertFalse(Power.read(app).unrestricted)
    }

    @Test fun withoutTheRootHelperTheSimPinIsNotCheckedRatherThanGuessed() {
        // The default voice owner (no root helper) never claims the PIN is off.
        val owner = object : VoiceOwner {
            override fun checkVoice(subscription: Int) = null
            override fun update(session: nl.digitalpals.link.gateway.VoiceSession?, gateway: nl.digitalpals.link.gateway.PixelGateway) = Unit
            override fun inCall() = false
        }
        assertEquals(SimPin.notChecked, owner.simPin(7))
        assertEquals(SimPin.notChecked, Facts().simPin)
        assertTrue(Facts().power.unrestricted)
    }
}
