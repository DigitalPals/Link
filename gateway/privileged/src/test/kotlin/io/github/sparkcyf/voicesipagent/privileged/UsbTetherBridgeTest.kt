package io.github.sparkcyf.voicesipagent.privileged

import android.os.Bundle
import android.os.IBinder
import org.junit.Assert.*
import org.junit.Test

class UsbTetherBridgeTest {
    private class FakeService(private val serviceUid: Int = 0) : IUsbTetherService {
        var alive = true
        var crash = false
        val calls = mutableListOf<String>()
        override fun asBinder(): IBinder? = null
        override fun getUid(): Int = serviceUid
        // Bundles need Android: the status round trip is UsbTetherStatusTest's.
        override fun tetherStatus(): Bundle? {
            calls += "status"
            return null
        }
        override fun startUsbTether(): Int {
            calls += "start"
            if (crash) throw IllegalStateException("service died")
            return 18
        }
        override fun stopUsbTether(): Int {
            calls += "stop"
            return 0
        }
        override fun reboot(): Boolean {
            calls += "reboot"
            return true
        }
    }

    private class FakeBackend : UsbTetherBridge.Backend {
        var mainThread = false
        var su = true
        var grantAnswer = true
        val grants = mutableListOf<Boolean>()
        /** Connects each binding at once with a new service; null leaves it hanging. */
        var answer: (() -> IUsbTetherService?)? = { FakeService() }
        val binds = mutableListOf<Any>()
        val unbinds = mutableListOf<Any>()

        override fun isMainThread() = mainThread
        override fun suPresent() = su
        override fun grant(retry: Boolean): Boolean {
            grants += retry
            return grantAnswer
        }
        override fun bind(connected: (Any, IUsbTetherService?) -> Unit, lost: (Any) -> Unit): Any {
            val handle = Any()
            binds += handle
            answer?.let { connected(handle, it()) }
            return handle
        }
        override fun unbind(handle: Any) { unbinds += handle }
        override fun isAlive(service: IUsbTetherService) = (service as? FakeService)?.alive ?: true
    }

    private val backend = FakeBackend()
    private val bridge = UsbTetherBridge(backend, bindTimeoutMillis = 50)

    @Test fun constructionAndClosedCallsAskNothing() {
        assertNull(bridge.status())
        assertEquals(UsbTetherStatus.UNAVAILABLE, bridge.start())
        assertEquals(UsbTetherStatus.UNAVAILABLE, bridge.stop())
        assertFalse(bridge.reboot())
        bridge.close()
        assertTrue(backend.grants.isEmpty())
        assertTrue(backend.binds.isEmpty())
    }

    @Test fun opensOnceAndPassesTheFixedOperations() {
        val service = FakeService()
        backend.answer = { service }
        assertTrue(bridge.open(retry = false))
        assertTrue(bridge.open(retry = false))
        assertEquals(1, backend.binds.size)
        assertEquals(18, bridge.start())
        assertEquals(0, bridge.stop())
        assertTrue(bridge.reboot())
        assertEquals(UsbTetherStatus(read = false), bridge.status())
        assertEquals(listOf("start", "stop", "reboot", "status"), service.calls)
        bridge.close()
        assertEquals(backend.binds, backend.unbinds)
        assertEquals(UsbTetherStatus.UNAVAILABLE, bridge.start())
    }

    @Test fun neverFromTheMainThreadOrWithoutSu() {
        backend.mainThread = true
        assertFalse(bridge.open(retry = true))
        backend.mainThread = false
        backend.su = false
        assertFalse(bridge.open(retry = true))
        assertTrue(backend.grants.isEmpty())
        assertTrue(backend.binds.isEmpty())
    }

    @Test fun aRefusalIsKeptUntilTheOwnerAsksAgain() {
        backend.grantAnswer = false
        assertFalse(bridge.open(retry = false))
        backend.grantAnswer = true
        assertFalse(bridge.open(retry = false))
        assertEquals(listOf(false), backend.grants)
        assertTrue(bridge.open(retry = true))
        assertEquals(listOf(false, true), backend.grants)
    }

    @Test fun aServiceThatIsNotRootIsLetGoAndKept() {
        backend.answer = { FakeService(serviceUid = 2000) }
        assertFalse(bridge.open(retry = false))
        assertEquals(backend.binds, backend.unbinds)
        backend.answer = { FakeService() }
        assertFalse(bridge.open(retry = false))
        assertEquals(1, backend.binds.size)
        assertTrue(bridge.open(retry = true))
    }

    @Test fun aServiceThatDidNotComeIsTriedAgainWithoutAPrompt() {
        backend.answer = null
        assertFalse(bridge.open(retry = false))
        assertEquals(backend.binds, backend.unbinds)
        backend.answer = { null }
        assertFalse(bridge.open(retry = false))
        backend.answer = { FakeService() }
        assertTrue(bridge.open(retry = false))
        assertEquals(listOf(false, false, false), backend.grants)
        assertEquals(3, backend.binds.size)
    }

    @Test fun aDeadServiceIsDropped() {
        val service = FakeService()
        backend.answer = { service }
        assertTrue(bridge.open(retry = false))
        service.crash = true
        service.alive = false
        assertEquals(UsbTetherStatus.UNAVAILABLE, bridge.start())
        assertEquals(1, backend.unbinds.size)
        assertEquals(UsbTetherStatus.UNAVAILABLE, bridge.stop())
        // The next open binds a new one.
        backend.answer = { FakeService() }
        assertTrue(bridge.open(retry = false))
        assertEquals(2, backend.binds.size)
        assertEquals(18, bridge.start())
    }
}
