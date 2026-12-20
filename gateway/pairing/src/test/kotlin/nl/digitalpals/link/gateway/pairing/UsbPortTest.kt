package nl.digitalpals.link.gateway.pairing

import android.content.Intent
import android.provider.Settings
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UsbPortTest {
    private fun state(vararg on: String) = Intent(UsbPort.ACTION).apply { for (extra in on) putExtra(extra, true) }

    @Test fun shortUptimeCannotCarryAGuardIntoAnotherBoot() {
        val app = RuntimeEnvironment.getApplication()
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 7)
        AndroidUsbStore(app).setGuardUntil(180_000L)
        assertEquals(180_000L, AndroidUsbStore(app).guardUntil())
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 8)
        assertNull(AndroidUsbStore(app).guardUntil())
    }

    @Test fun readsAndroidsUsbState() {
        // A box or computer, NCM tethering configured.
        assertEquals(UsbPort(connected = true, configured = true, ncm = true, adb = false),
            UsbPort.from(state(UsbPort.CONNECTED, UsbPort.CONFIGURED, UsbPort.NCM)))
        // Debugging over USB, no tethering.
        assertEquals(UsbPort(connected = true, configured = true, ncm = false, adb = true),
            UsbPort.from(state(UsbPort.CONNECTED, UsbPort.CONFIGURED, UsbPort.ADB)))
        // Unplugged, or a charger only: no host.
        assertEquals(UsbPort(connected = false, configured = false, ncm = false, adb = false), UsbPort.from(state()))
    }

    @Test fun anythingElseIsNotUsbState() {
        assertNull(UsbPort.from(null))
        assertNull(UsbPort.from(Intent(Intent.ACTION_BATTERY_CHANGED).putExtra(UsbPort.CONNECTED, true)))
    }
}
