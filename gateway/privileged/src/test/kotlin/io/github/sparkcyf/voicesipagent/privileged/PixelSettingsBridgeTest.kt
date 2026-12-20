package io.github.sparkcyf.voicesipagent.privileged

import android.os.IBinder
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Executors

class PixelSettingsBridgeTest {
    private class FakeSettingsBinder(
        private val helperUid: Int = 0,
    ) : IPixelSettingsService {
        var alive = true
        var throwOnUid = false
        var throwOnRead: Throwable? = null
        var throwOnWrite: Throwable? = null
        var nextReadOverride: Long? = null
        val values = mutableMapOf<Int, Int>()
        val readIds = mutableListOf<Int>()
        val writeCalls = mutableListOf<Pair<Int, Int>>()

        override fun asBinder(): IBinder? = null

        override fun getUid(): Int {
            if (throwOnUid) throw SecurityException("caller not allowed")
            return helperUid
        }

        override fun readField(fieldId: Int): Long {
            readIds += fieldId
            throwOnRead?.let { throw it }
            nextReadOverride?.let { return it }
            val field = PixelSettingsField.byId(fieldId) ?: return PixelSettingsField.READ_FAILED
            val v = values[fieldId]
            return when {
                v != null -> v.toLong()
                field.isSetting -> PixelSettingsField.ABSENT.toLong()
                else -> PixelSettingsField.READ_FAILED
            }
        }

        override fun writeField(fieldId: Int, value: Int): Boolean {
            writeCalls += fieldId to value
            throwOnWrite?.let { throw it }
            val field = PixelSettingsField.byId(fieldId) ?: return false
            if (!field.isValidWriteValue(value)) return false
            if (value == PixelSettingsField.ABSENT) values.remove(fieldId) else values[fieldId] = value
            return true
        }
    }

    private class FakeBackend : PixelSettingsBridge.Backend {
        class BindRequest(
            val handle: Any,
            val onConnected: (Any, IPixelSettingsService?) -> Unit,
            val onDisconnected: (Any) -> Unit,
            val onBindFailed: (Any) -> Unit,
        )

        var mainThread = false
        var su = true
        var suChecks = 0
        var grantAnswer = true
        val grantCalls = mutableListOf<Boolean>()
        var bindThrows = false
        var autoConnect: ((BindRequest) -> Unit)? = { req ->
            val binder = nextBinderFactory()
            req.onConnected(req.handle, binder)
        }
        var nextBinderFactory: () -> IPixelSettingsService? = { FakeSettingsBinder(helperUid = 0) }
        val binds = mutableListOf<BindRequest>()
        val unbinds = mutableListOf<Any>()

        override fun isMainThread(): Boolean = mainThread

        override fun suPresent(): Boolean {
            suChecks++
            return su
        }

        override fun grant(retry: Boolean): Boolean {
            grantCalls += retry
            return grantAnswer
        }

        override fun bind(
            onConnected: (Any, IPixelSettingsService?) -> Unit,
            onDisconnected: (Any) -> Unit,
            onBindFailed: (Any) -> Unit,
        ): Any {
            if (bindThrows) throw IllegalStateException("bind crashed")
            val handle = Any()
            val req = BindRequest(handle, onConnected, onDisconnected, onBindFailed)
            binds += req
            autoConnect?.invoke(req)
            return handle
        }

        override fun unbind(handle: Any) {
            unbinds += handle
        }

        override fun isAlive(service: IPixelSettingsService): Boolean = when (service) {
            is FakeSettingsBinder -> service.alive
            else -> true
        }
    }

    @Test fun constructionAndClosedCallsNeverPromptOrBind() {
        val backend = FakeBackend()
        val bridge = PixelSettingsBridge(backend, bindTimeoutMillis = 100)

        assertEquals(0, backend.suChecks)
        assertTrue(backend.grantCalls.isEmpty())
        assertTrue(backend.binds.isEmpty())

        assertNull(bridge.read("ringer"))
        assertFalse(bridge.write("ringer", 0))
        bridge.close()

        assertEquals(0, backend.suChecks)
        assertTrue(backend.grantCalls.isEmpty())
        assertTrue(backend.binds.isEmpty())
        assertTrue(backend.unbinds.isEmpty())
    }

    @Test fun opensReadsWritesClosesAndReopensPerBatch() {
        val backend = FakeBackend()
        val service = FakeSettingsBinder(helperUid = 0).apply {
            values[PixelSettingsField.RINGER.id] = 2
            values[PixelSettingsField.MEDIA.id] = 15
        }
        backend.nextBinderFactory = { service }
        val bridge = PixelSettingsBridge(backend, bindTimeoutMillis = 100)

        assertTrue(bridge.open(retry = false))
        assertEquals(listOf(false), backend.grantCalls)
        assertEquals(1, backend.binds.size)

        // Idempotent open while already connected does not re-grant or re-bind.
        assertTrue(bridge.open(retry = false))
        assertEquals(1, backend.grantCalls.size)
        assertEquals(1, backend.binds.size)

        assertEquals(2, bridge.read("ringer"))
        assertTrue(bridge.write("ringer", 0))
        assertEquals(0, bridge.read("ringer"))

        assertEquals(15, bridge.read("media"))
        assertTrue(bridge.write("media", 0))
        assertEquals(0, bridge.read("media"))

        // Absent setting reads as Int.MIN_VALUE and delete restores absence.
        assertEquals(Int.MIN_VALUE, bridge.read("doze_always_on"))
        assertTrue(bridge.write("doze_always_on", 0))
        assertEquals(0, bridge.read("doze_always_on"))
        assertTrue(bridge.write("doze_always_on", Int.MIN_VALUE))
        assertEquals(Int.MIN_VALUE, bridge.read("doze_always_on"))

        bridge.close()
        assertEquals(listOf(backend.binds[0].handle), backend.unbinds)
        assertNull(bridge.read("ringer"))
        assertFalse(bridge.write("ringer", 2))
        // Repeated close is a no-op.
        bridge.close()
        assertEquals(1, backend.unbinds.size)

        // Next batch opens a fresh short-lived binding and closes it again.
        assertTrue(bridge.open(retry = false))
        assertEquals(2, backend.binds.size)
        assertEquals(0, bridge.read("ringer"))
        bridge.close()
        assertEquals(listOf(backend.binds[0].handle, backend.binds[1].handle), backend.unbinds)
    }

    @Test fun refusesMainThreadWithoutPromptingOrLatching() {
        val backend = FakeBackend().apply { mainThread = true }
        val bridge = PixelSettingsBridge(backend, bindTimeoutMillis = 100)

        assertFalse(bridge.open(retry = false))
        assertEquals(0, backend.suChecks)
        assertTrue(backend.grantCalls.isEmpty())
        assertTrue(backend.binds.isEmpty())

        // Once called from the dedicated worker thread, open succeeds without retry.
        backend.mainThread = false
        assertTrue(bridge.open(retry = false))
        bridge.close()
    }

    @Test fun missingSuDoesNotPromptAndIsNotLatched() {
        val backend = FakeBackend().apply { su = false }
        val bridge = PixelSettingsBridge(backend, bindTimeoutMillis = 100)

        assertFalse(bridge.open(retry = false))
        assertEquals(1, backend.suChecks)
        assertTrue(backend.grantCalls.isEmpty())
        assertTrue(backend.binds.isEmpty())

        // If su appears later (e.g., enabled in KernelSU), open(false) can now proceed.
        backend.su = true
        assertTrue(bridge.open(retry = false))
        assertEquals(listOf(false), backend.grantCalls)
        bridge.close()
    }

    @Test fun refusalIsLatchedAcrossBatchesAndCloseUntilExplicitRetry() {
        val backend = FakeBackend().apply { grantAnswer = false }
        val bridge = PixelSettingsBridge(backend, bindTimeoutMillis = 100)

        assertFalse(bridge.open(retry = false))
        assertEquals(listOf(false), backend.grantCalls)
        assertTrue(backend.binds.isEmpty())

        // Subsequent non-retry opens and closes never ask su again.
        repeat(3) {
            bridge.close()
            assertFalse(bridge.open(retry = false))
        }
        assertEquals(1, backend.grantCalls.size)
        assertEquals(1, backend.suChecks)

        // Retry still refused re-latches refusal.
        assertFalse(bridge.open(retry = true))
        assertEquals(listOf(false, true), backend.grantCalls)
        assertFalse(bridge.open(retry = false))
        assertEquals(2, backend.grantCalls.size)

        // Explicit local retry after root is granted succeeds.
        backend.grantAnswer = true
        assertTrue(bridge.open(retry = true))
        assertEquals(listOf(false, true, true), backend.grantCalls)
        assertEquals(1, backend.binds.size)
        bridge.close()
    }

    @Test fun rejectsNonRootUidAndThrowsOnUidAndLatchesUntilRetry() {
        val backend = FakeBackend()
        backend.nextBinderFactory = { FakeSettingsBinder(helperUid = 2000) }
        val bridge = PixelSettingsBridge(backend, bindTimeoutMillis = 100)

        assertFalse(bridge.open(retry = false))
        assertEquals(1, backend.binds.size)
        assertEquals(listOf(backend.binds[0].handle), backend.unbinds)
        assertNull(bridge.read("ringer"))

        // Latched until explicit retry.
        assertFalse(bridge.open(retry = false))
        assertEquals(1, backend.binds.size)

        // SecurityException from getUid() also rejects, unbinds, and latches.
        backend.nextBinderFactory = { FakeSettingsBinder(helperUid = 0).apply { throwOnUid = true } }
        assertFalse(bridge.open(retry = true))
        assertEquals(2, backend.binds.size)
        assertEquals(2, backend.unbinds.size)

        // Retry with valid UID 0 succeeds.
        backend.nextBinderFactory = { FakeSettingsBinder(helperUid = 0) }
        assertTrue(bridge.open(retry = true))
        bridge.close()
    }

    @Test fun boundedTimeoutFailsLatchesAndUnbindsLateConnection() {
        val backend = FakeBackend().apply { autoConnect = null }
        val bridge = PixelSettingsBridge(backend, bindTimeoutMillis = 40)

        assertFalse(bridge.open(retry = false))
        val timedOutBind = backend.binds.single()
        assertEquals(listOf(timedOutBind.handle), backend.unbinds)

        // Latched until retry.
        assertFalse(bridge.open(retry = false))
        assertEquals(1, backend.binds.size)

        // Late onServiceConnected after timeout is unbound immediately and never adopted.
        val late = FakeSettingsBinder(helperUid = 0)
        timedOutBind.onConnected(timedOutBind.handle, late)
        assertEquals(listOf(timedOutBind.handle, timedOutBind.handle), backend.unbinds)
        assertNull(bridge.read("ringer"))

        // Retry with asynchronous connection succeeds cleanly.
        val exec = Executors.newSingleThreadExecutor()
        try {
            backend.autoConnect = { req ->
                exec.execute {
                    Thread.sleep(10)
                    req.onConnected(req.handle, FakeSettingsBinder(helperUid = 0))
                }
            }
            assertTrue(bridge.open(retry = true))
            bridge.close()
        } finally {
            exec.shutdownNow()
        }
    }

    @Test fun nullBindingBindFailureAndBindExceptionFailFastAndLatch() {
        val backend = FakeBackend()
        val bridge = PixelSettingsBridge(backend, bindTimeoutMillis = 5_000)

        // Null binder returned on connect.
        backend.nextBinderFactory = { null }
        assertFalse(bridge.open(retry = false))
        assertEquals(1, backend.unbinds.size)
        assertFalse(bridge.open(retry = false))
        assertEquals(1, backend.binds.size)

        // onBindFailed callback (onNullBinding / onBindingDied during bind).
        backend.autoConnect = { req -> req.onBindFailed(req.handle) }
        assertFalse(bridge.open(retry = true))
        assertEquals(2, backend.unbinds.size)

        // bind() throwing synchronously.
        backend.bindThrows = true
        assertFalse(bridge.open(retry = true))
        assertFalse(bridge.open(retry = false))
    }

    @Test fun midBatchDisconnectAndDeadBinderClearWithoutLatchingRefusal() {
        val backend = FakeBackend()
        val first = FakeSettingsBinder(helperUid = 0).apply { values[PixelSettingsField.RINGER.id] = 2 }
        val second = FakeSettingsBinder(helperUid = 0).apply { values[PixelSettingsField.RINGER.id] = 1 }
        var created = 0
        backend.nextBinderFactory = { if (created++ == 0) first else second }
        val bridge = PixelSettingsBridge(backend, bindTimeoutMillis = 100)

        assertTrue(bridge.open(retry = false))
        val firstBind = backend.binds.single()
        assertEquals(2, bridge.read("ringer"))

        // Service dies mid-batch via callback.
        firstBind.onDisconnected(firstBind.handle)
        assertNull(bridge.read("ringer"))
        assertFalse(bridge.write("ringer", 0))

        // Next batch can reconnect with retry=false (loss does not latch refusal).
        assertTrue(bridge.open(retry = false))
        assertEquals(1, bridge.read("ringer"))

        // Stale disconnect from first binding does not disturb second binding.
        firstBind.onDisconnected(firstBind.handle)
        assertEquals(1, bridge.read("ringer"))

        // Silent death without callback detected via isAlive on read/write.
        second.alive = false
        assertNull(bridge.read("ringer"))
        assertTrue(backend.unbinds.contains(backend.binds[1].handle))
        bridge.close()
    }

    @Test fun validatesKeysInputsAndServiceResponsesAtBridgeBoundary() {
        val backend = FakeBackend()
        val binder = FakeSettingsBinder(helperUid = 0)
        backend.nextBinderFactory = { binder }
        val bridge = PixelSettingsBridge(backend, bindTimeoutMillis = 100)
        assertTrue(bridge.open(retry = false))

        // Unknown keys never cross Binder.
        for (badKey in listOf("", "unknown", "alarm", "zen_mode", "ringer; reboot", "RINGER")) {
            assertNull(bridge.read(badKey))
            assertFalse(bridge.write(badKey, 0))
        }
        // Invalid write values never cross Binder.
        assertFalse(bridge.write("ringer", Int.MIN_VALUE))
        assertFalse(bridge.write("ringer", -1))
        assertFalse(bridge.write("ringer", 3))
        assertFalse(bridge.write("media", Int.MIN_VALUE))
        assertFalse(bridge.write("media", -1))
        assertFalse(bridge.write("doze_always_on", 2))
        assertFalse(bridge.write("ring_vibration_intensity", 4))
        assertFalse(bridge.write("screen_off_timeout", 9_999))
        assertFalse(bridge.write("stay_on_while_plugged_in", 16))
        assertTrue(binder.readIds.isEmpty())
        assertTrue(binder.writeCalls.isEmpty())

        // Rogue or malformed service read responses are rejected as null.
        binder.nextReadOverride = PixelSettingsField.READ_FAILED
        assertNull(bridge.read("doze_always_on"))
        binder.nextReadOverride = Int.MAX_VALUE.toLong() + 1L
        assertNull(bridge.read("screen_off_timeout"))
        binder.nextReadOverride = Int.MIN_VALUE.toLong()
        assertNull(bridge.read("ringer")) // audio fields never accept absent sentinel
        assertNull(bridge.read("media"))
        assertEquals(Int.MIN_VALUE, bridge.read("doze_always_on")) // settings accept absent sentinel
        binder.nextReadOverride = 2L
        assertNull(bridge.read("doze_always_on")) // out-of-range boolean rejected
        binder.nextReadOverride = 5_000L
        assertNull(bridge.read("screen_off_timeout")) // below min rejected

        bridge.close()
    }
}
