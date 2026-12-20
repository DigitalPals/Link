package io.github.sparkcyf.voicesipagent.privileged

import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import org.junit.Assert.*
import org.junit.Test

class HelperRecoveryTest {
    private class FakeService(private val helperUid: Int) : IPrivilegedService {
        var alive = true
        var closedAudio = 0
        override fun asBinder(): IBinder? = null
        override fun destroy() = Unit
        override fun getUid() = helperUid
        override fun openCallAudio(method: Int, sampleRate: Int): ParcelFileDescriptor = error("unused")
        override fun closeCallAudio() { closedAudio++ }
        override fun audioStats() = ""
        override fun setLocalOutputMuted(muted: Boolean) = ""
        override fun callAudioStatus(): Bundle = error("unused")
        override fun setDirectOutputMuteBlocked(blocked: Boolean) = Unit
        override fun voiceHealth(packageName: String): Bundle = error("unused")
        override fun injectedFrames() = -1L
        override fun setUpCallAccess(packageName: String): Bundle = error("unused")
        override fun simLock(subscription: Int): Int = error("unused")
        override fun chargeLevels(): IntArray = error("unused")
        override fun setChargeLevels(stop: Int, start: Int): Boolean = error("unused")
        override fun reconnectMobileNetwork(): Boolean = error("unused")
        override fun endMobileReconnect(): Boolean = error("unused")
    }

    private class FakeBackend : ShizukuConnector.Backend {
        var binderAlive = false
        var preV11 = false
        var apiVersion = 13
        var helperUid = 2000
        var granted = false
        var refused = false
        var bindCalls = 0
        var unbindCalls = 0
        var permissionRequests = 0
        var onBinderReceived: (() -> Unit)? = null
        var onBinderDead: (() -> Unit)? = null
        var onPermissionResult: ((Int, Boolean) -> Unit)? = null
        val connections = mutableListOf<Pair<(IPrivilegedService?) -> Unit, () -> Unit>>()

        override fun pingBinder() = binderAlive
        override fun isPreV11() = preV11
        override fun version() = apiVersion
        override fun uid() = helperUid
        override fun permissionGranted() = granted
        override fun permissionRefused() = refused
        override fun requestPermission(code: Int) { permissionRequests++ }
        override fun addListeners(
            onBinderReceived: () -> Unit,
            onBinderDead: () -> Unit,
            onPermissionResult: (code: Int, granted: Boolean) -> Unit,
        ) {
            this.onBinderReceived = onBinderReceived
            this.onBinderDead = onBinderDead
            this.onPermissionResult = onPermissionResult
            if (binderAlive) onBinderReceived()
        }
        override fun removeListeners() {
            onBinderReceived = null
            onBinderDead = null
            onPermissionResult = null
        }
        override fun bind(onConnected: (IPrivilegedService?) -> Unit, onDisconnected: () -> Unit): Any {
            bindCalls++
            val token = Any()
            connections += onConnected to onDisconnected
            return token
        }
        override fun unbind(handle: Any, remove: Boolean) { unbindCalls++ }
        override fun isAlive(service: IPrivilegedService) = (service as FakeService).alive
    }

    @Test fun shellRemainsAvailableWithoutRoot() {
        assertTrue(ShizukuConnector.allowedHelper(2000, false))
        assertTrue(ShizukuConnector.allowedHelper(2000, true))
        assertFalse(ShizukuConnector.allowedHelper(0, false))
    }

    @Test fun rootedShizukuRequiresExplicitConsentAndKnownIdentity() {
        assertTrue(ShizukuConnector.allowedHelper(0, true))
        for (uid in listOf(-1, 1000, 10042)) {
            assertFalse(ShizukuConnector.allowedHelper(uid, true))
            assertFalse(ShizukuConnector.allowedHelper(uid, false))
        }
    }

    @Test fun unrootedShellRecoversAfterBinderDeathAndIgnoresStaleDisconnect() {
        val backend = FakeBackend().apply {
            binderAlive = true
            granted = true
            helperUid = 2000
        }
        val connector = ShizukuConnector(backend) {}
        connector.start(allowRootAudio = false)
        assertEquals(ShizukuConnector.State.BINDING, connector.state)
        assertEquals(1, backend.bindCalls)
        val first = FakeService(2000)
        backend.connections[0].first(first)
        assertEquals(ShizukuConnector.State.CONNECTED, connector.state)
        assertSame(first, connector.service)

        // Shizuku crashes; a late disconnect from the dead helper must not poison the next bind.
        backend.binderAlive = false
        backend.onBinderDead!!.invoke()
        assertEquals(ShizukuConnector.State.SHIZUKU_NOT_RUNNING, connector.state)
        assertNull(connector.service)
        backend.connections[0].second()
        assertEquals(ShizukuConnector.State.SHIZUKU_NOT_RUNNING, connector.state)

        // Shizuku restarts as unrooted shell and reconnects cleanly.
        backend.binderAlive = true
        backend.onBinderReceived!!.invoke()
        assertEquals(ShizukuConnector.State.BINDING, connector.state)
        assertEquals(2, backend.bindCalls)
        val second = FakeService(2000)
        backend.connections[1].first(second)
        assertEquals(ShizukuConnector.State.CONNECTED, connector.state)
        assertSame(second, connector.service)

        connector.stop()
        assertEquals(ShizukuConnector.State.STOPPED, connector.state)
        assertEquals(1, second.closedAudio)
        assertEquals(2, backend.unbindCalls)
    }

    @Test fun manualPermissionGrantInShizukuAppBindsImmediatelyOnRefresh() {
        val backend = FakeBackend().apply {
            binderAlive = true
            granted = false
            helperUid = 2000
        }
        val connector = ShizukuConnector(backend) {}
        connector.start(allowRootAudio = false)
        assertEquals(ShizukuConnector.State.PERMISSION_REQUIRED, connector.state)
        assertEquals(0, backend.bindCalls)

        // User refuses the prompt; refresh must preserve PERMISSION_DENIED while still denied.
        backend.onPermissionResult!!.invoke(ShizukuConnector.PERMISSION_REQUEST, false)
        assertEquals(ShizukuConnector.State.PERMISSION_DENIED, connector.state)
        connector.refresh()
        assertEquals(ShizukuConnector.State.PERMISSION_DENIED, connector.state)
        assertEquals(0, backend.bindCalls)

        // User enables Link Gateway inside the Shizuku app and returns: refresh binds immediately.
        backend.granted = true
        connector.refresh()
        assertEquals(ShizukuConnector.State.BINDING, connector.state)
        assertEquals(1, backend.bindCalls)
        val svc = FakeService(2000)
        backend.connections.single().first(svc)
        assertEquals(ShizukuConnector.State.CONNECTED, connector.state)
        assertSame(svc, connector.service)
    }

    @Test fun rootedHelperIsBlockedByDefaultAndWorksOnlyWithConsent() {
        val backend = FakeBackend().apply {
            binderAlive = true
            granted = true
            helperUid = 0
        }
        val connector = ShizukuConnector(backend) {}
        connector.start(allowRootAudio = false)
        assertEquals(ShizukuConnector.State.ERROR, connector.state)
        assertEquals(0, backend.bindCalls)
        assertNull(connector.service)
        connector.stop()

        // Explicit opt-in permits rooted Shizuku.
        connector.start(allowRootAudio = true)
        assertEquals(ShizukuConnector.State.BINDING, connector.state)
        assertEquals(1, backend.bindCalls)
        val svc = FakeService(0)
        backend.connections.single().first(svc)
        assertEquals(ShizukuConnector.State.CONNECTED, connector.state)
        assertSame(svc, connector.service)

        // Turning rooted Shizuku off blocks it again on the next start.
        connector.stop()
        connector.start(allowRootAudio = false)
        assertEquals(ShizukuConnector.State.ERROR, connector.state)
        assertEquals(1, backend.bindCalls)
        assertNull(connector.service)
    }

    @Test fun unexpectedHelperUidAndDeadServiceBinderAreRejected() {
        val backend = FakeBackend().apply {
            binderAlive = true
            granted = true
            helperUid = 1000
        }
        val connector = ShizukuConnector(backend) {}
        connector.start(allowRootAudio = true)
        assertEquals(ShizukuConnector.State.ERROR, connector.state)
        assertEquals(0, backend.bindCalls)
        connector.stop()

        // A helper reporting a different UID than Shizuku is refused on connect.
        backend.helperUid = 2000
        connector.start(allowRootAudio = true)
        assertEquals(1, backend.bindCalls)
        backend.connections[0].first(FakeService(0))
        assertEquals(ShizukuConnector.State.ERROR, connector.state)
        assertNull(connector.service)
        connector.stop()

        // A silently dead helper binder is unbound and re-bound on refresh.
        connector.start(allowRootAudio = false)
        val svc = FakeService(2000)
        backend.connections[1].first(svc)
        assertEquals(ShizukuConnector.State.CONNECTED, connector.state)
        val unbindsBefore = backend.unbindCalls
        svc.alive = false
        connector.refresh()
        assertEquals(ShizukuConnector.State.BINDING, connector.state)
        assertEquals(3, backend.bindCalls)
        assertEquals(unbindsBefore + 1, backend.unbindCalls)
    }
}
