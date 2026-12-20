package io.github.sparkcyf.voicesipagent.privileged.shell

import io.github.sparkcyf.voicesipagent.privileged.UsbTetherStatus
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UsbTetherServiceTest {
    private val appUid = 10_247
    private var myUid = 0
    private var callerUid = appUid
    private var identityCleared = false
    private val restored = mutableListOf<Long>()
    private var nextToken = 42L
    private val platform = FakeTetherPlatform().apply {
        onCall = { assertTrue("Binder identity must be cleared", identityCleared) }
    }

    private fun newService(ownerUid: Int = appUid) = UsbTetherService(
        appUid = ownerUid,
        engine = UsbTetherEngine(platform, waitMillis = 50, pause = {}),
        myUid = { myUid },
        callingUid = { callerUid },
        clearIdentity = {
            assertFalse(identityCleared)
            identityCleared = true
            nextToken++
        },
        restoreIdentity = { token ->
            identityCleared = false
            restored += token
        },
    )

    @Test fun ownAppAsRootGetsTheFixedOperations() {
        val service = newService()
        assertEquals(0, service.uid)
        val status = UsbTetherStatus.fromBundle(service.tetherStatus())
        assertEquals(UsbTetherStatus(true, true, "ncm0", "192.168.42.129/24", UsbTetherStatus.UPSTREAM_CELLULAR), status)
        assertEquals(UsbTetherStatus.OK, service.startUsbTether())
        assertEquals(UsbTetherStatus.OK, service.stopUsbTether())
        assertTrue(service.reboot())
        assertFalse(identityCleared)
        assertEquals(listOf(42L, 43L, 44L, 45L), restored)
    }

    @Test fun anyOtherCallerIsRefused() {
        val service = newService()
        for (caller in listOf(0, 1000, 2000, appUid + 1, -1)) {
            callerUid = caller
            assertRefused { service.uid }
            assertRefused { service.tetherStatus() }
            assertRefused { service.startUsbTether() }
            assertRefused { service.stopUsbTether() }
            assertRefused { service.reboot() }
        }
        callerUid = 0
        assertRefused { newService(ownerUid = 0).startUsbTether() }
        assertTrue(restored.isEmpty())
        assertEquals(0, platform.registered + platform.starts + platform.stops + platform.reboots)
    }

    @Test fun notRootDoesNothing() {
        val service = newService()
        myUid = 2000 // Shizuku's shell UID is never enough.
        assertEquals(2000, service.uid)
        assertRefused { service.tetherStatus() }
        assertRefused { service.startUsbTether() }
        assertRefused { service.reboot() }
        assertEquals(0, platform.registered + platform.starts + platform.reboots)
    }

    private fun assertRefused(block: () -> Unit) {
        assertThrows(SecurityException::class.java) { block() }
    }
}
