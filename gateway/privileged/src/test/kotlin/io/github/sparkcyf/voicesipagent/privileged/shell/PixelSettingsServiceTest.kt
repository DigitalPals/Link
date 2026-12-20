package io.github.sparkcyf.voicesipagent.privileged.shell

import android.app.NotificationManager
import io.github.sparkcyf.voicesipagent.privileged.IPixelSettingsService
import io.github.sparkcyf.voicesipagent.privileged.PixelSettingsBridge
import io.github.sparkcyf.voicesipagent.privileged.PixelSettingsField
import io.github.sparkcyf.voicesipagent.privileged.SettingsTable
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PixelSettingsServiceTest {
    private val appUid = 10_247
    private var currentMyUid = 0
    private var currentCallerUid = appUid
    private var identityCleared = false
    private val restoredTokens = mutableListOf<Long>()
    private var nextToken = 42L
    private var throwInStore = false
    private var stored = mutableMapOf<Pair<SettingsTable, String>, String>(
        (SettingsTable.SECURE to "doze_always_on") to "1",
    )

    private val audio = object : PixelSettingsEngine.AudioControl {
        var ringer = 2
        var media = 12
        override fun ringerMode(): Int {
            assertTrue("Binder identity must be cleared", identityCleared)
            return ringer
        }
        override fun setRingerMode(mode: Int): Boolean {
            assertTrue("Binder identity must be cleared", identityCleared)
            ringer = mode
            return true
        }
        override fun interruptionFilter(): Int {
            assertTrue("Binder identity must be cleared", identityCleared)
            return NotificationManager.INTERRUPTION_FILTER_ALL
        }
        override fun mediaVolume(): Int {
            assertTrue("Binder identity must be cleared", identityCleared)
            return media
        }
        override fun mediaVolumeRange(): IntRange = 0..25
        override fun setMediaVolume(index: Int): Boolean {
            assertTrue("Binder identity must be cleared", identityCleared)
            media = index
            return true
        }
    }

    private val settings = object : PixelSettingsEngine.SettingsStore {
        override fun get(table: SettingsTable, key: String): PixelSettingsEngine.SettingsStore.ReadResult {
            assertTrue("Binder identity must be cleared", identityCleared)
            if (throwInStore) error("boom")
            val v = stored[table to key] ?: return PixelSettingsEngine.SettingsStore.ReadResult.Absent
            return PixelSettingsEngine.SettingsStore.ReadResult.Value(v)
        }
        override fun put(table: SettingsTable, key: String, value: Int): Boolean {
            assertTrue("Binder identity must be cleared", identityCleared)
            if (throwInStore) error("boom")
            stored[table to key] = value.toString()
            return true
        }
        override fun delete(table: SettingsTable, key: String): Boolean {
            assertTrue("Binder identity must be cleared", identityCleared)
            if (throwInStore) error("boom")
            stored.remove(table to key)
            return true
        }
    }

    private fun newService(ownerUid: Int = appUid) = PixelSettingsService(
        appUid = ownerUid,
        engine = PixelSettingsEngine(audio, settings),
        myUid = { currentMyUid },
        callingUid = { currentCallerUid },
        clearIdentity = {
            assertFalse(identityCleared)
            identityCleared = true
            nextToken++
        },
        restoreIdentity = { token ->
            assertTrue(identityCleared)
            identityCleared = false
            restoredTokens += token
        },
    )

    @Test fun allowsOwnCallerAsUidZeroAndClearsAndRestoresIdentity() {
        val service = newService()
        assertEquals(0, service.uid)

        assertEquals(1L, service.readField(PixelSettingsField.DOZE_ALWAYS_ON.id))
        assertFalse(identityCleared)
        assertEquals(listOf(42L), restoredTokens)

        assertTrue(service.writeField(PixelSettingsField.DOZE_ALWAYS_ON.id, 0))
        assertEquals(0L, service.readField(PixelSettingsField.DOZE_ALWAYS_ON.id))
        assertTrue(service.writeField(PixelSettingsField.DOZE_ALWAYS_ON.id, PixelSettingsField.ABSENT))
        assertEquals(PixelSettingsField.ABSENT.toLong(), service.readField(PixelSettingsField.DOZE_ALWAYS_ON.id))
        assertFalse(identityCleared)
        assertEquals(listOf(42L, 43L, 44L, 45L, 46L), restoredTokens)
    }

    @Test fun rejectsOtherCallersAndInvalidOwnerUid() {
        val service = newService()
        for (badCaller in listOf(0, 1000, 2000, appUid + 1, -1)) {
            currentCallerUid = badCaller
            assertSecurityException { service.uid }
            assertSecurityException { service.readField(PixelSettingsField.RINGER.id) }
            assertSecurityException { service.writeField(PixelSettingsField.RINGER.id, 0) }
        }
        assertTrue(restoredTokens.isEmpty())

        // Invalid appUid (<= 0) refuses even matching caller.
        currentCallerUid = 0
        val invalidOwner = newService(ownerUid = 0)
        assertSecurityException { invalidOwner.uid }
        assertSecurityException { invalidOwner.readField(PixelSettingsField.RINGER.id) }
        assertSecurityException { invalidOwner.writeField(PixelSettingsField.RINGER.id, 0) }
    }

    @Test fun rejectsNonRootHelperProcessUid() {
        val service = newService()
        currentMyUid = 2000 // Shizuku shell UID must never be accepted.
        assertEquals(2000, service.uid)
        assertSecurityException { service.readField(PixelSettingsField.RINGER.id) }
        assertSecurityException { service.writeField(PixelSettingsField.RINGER.id, 0) }
        assertTrue(restoredTokens.isEmpty())

        currentMyUid = appUid
        assertEquals(appUid, service.uid)
        assertSecurityException { service.readField(PixelSettingsField.DOZE_ALWAYS_ON.id) }
        assertSecurityException { service.writeField(PixelSettingsField.DOZE_ALWAYS_ON.id, 0) }
    }

    @Test fun rejectsUnknownFieldIdsAndInvalidValuesWithoutClearingIdentity() {
        val service = newService()
        assertEquals(PixelSettingsField.READ_FAILED, service.readField(0))
        assertEquals(PixelSettingsField.READ_FAILED, service.readField(999))
        assertFalse(service.writeField(0, 0))
        assertFalse(service.writeField(999, 0))
        assertFalse(service.writeField(PixelSettingsField.RINGER.id, PixelSettingsField.ABSENT))
        assertFalse(service.writeField(PixelSettingsField.MEDIA.id, PixelSettingsField.ABSENT))
        assertFalse(service.writeField(PixelSettingsField.DOZE_ALWAYS_ON.id, 2))
        assertTrue(restoredTokens.isEmpty())
    }

    @Test fun restoresIdentityAndReturnsFailureWhenEngineThrows() {
        val service = newService()
        throwInStore = true
        assertEquals(PixelSettingsField.READ_FAILED, service.readField(PixelSettingsField.DOZE_ALWAYS_ON.id))
        assertFalse(identityCleared)
        assertFalse(service.writeField(PixelSettingsField.DOZE_ALWAYS_ON.id, 0))
        assertFalse(identityCleared)
        assertEquals(listOf(42L, 43L), restoredTokens)
    }

    @Test fun endToEndBridgeThroughBinderServiceAndEngine() {
        val store = mutableMapOf<Pair<SettingsTable, String>, String>(
            (SettingsTable.SYSTEM to "screen_off_timeout") to "1800000",
            (SettingsTable.GLOBAL to "stay_on_while_plugged_in") to "0",
        )
        var ringer = 2
        var media = 25
        var filter = NotificationManager.INTERRUPTION_FILTER_ALL
        val engine = PixelSettingsEngine(
            audio = object : PixelSettingsEngine.AudioControl {
                override fun ringerMode() = ringer
                override fun setRingerMode(mode: Int): Boolean { ringer = mode; return true }
                override fun interruptionFilter() = filter
                override fun mediaVolume() = media
                override fun mediaVolumeRange() = 0..25
                override fun setMediaVolume(index: Int): Boolean { media = index; return true }
            },
            settings = object : PixelSettingsEngine.SettingsStore {
                override fun get(table: SettingsTable, key: String): PixelSettingsEngine.SettingsStore.ReadResult =
                    store[table to key]?.let { PixelSettingsEngine.SettingsStore.ReadResult.Value(it) }
                        ?: PixelSettingsEngine.SettingsStore.ReadResult.Absent
                override fun put(table: SettingsTable, key: String, value: Int): Boolean {
                    store[table to key] = value.toString()
                    return true
                }
                override fun delete(table: SettingsTable, key: String): Boolean {
                    store.remove(table to key)
                    return true
                }
            },
        )
        val binderService = PixelSettingsService(
            appUid = appUid,
            engine = engine,
            myUid = { 0 },
            callingUid = { appUid },
            clearIdentity = { 1L },
            restoreIdentity = {},
        )
        val asInterface = IPixelSettingsService.Stub.asInterface(binderService.asBinder())
        assertSame(binderService, asInterface)

        val unbinds = mutableListOf<Any>()
        val bridge = PixelSettingsBridge(
            backend = object : PixelSettingsBridge.Backend {
                override fun isMainThread() = false
                override fun suPresent() = true
                override fun grant(retry: Boolean) = true
                override fun bind(
                    onConnected: (Any, IPixelSettingsService?) -> Unit,
                    onDisconnected: (Any) -> Unit,
                    onBindFailed: (Any) -> Unit,
                ): Any {
                    val handle = Any()
                    onConnected(handle, asInterface)
                    return handle
                }
                override fun unbind(handle: Any) { unbinds += handle }
                override fun isAlive(service: IPixelSettingsService) = service.asBinder()?.pingBinder() == true
            },
            bindTimeoutMillis = 100,
        )

        assertTrue(bridge.open(retry = false))
        assertEquals(2, bridge.read("ringer"))
        assertEquals(25, bridge.read("media"))
        assertEquals(1_800_000, bridge.read("screen_off_timeout"))
        assertEquals(Int.MIN_VALUE, bridge.read("doze_tap_gesture"))

        // Apply targets.
        assertTrue(bridge.write("ringer", 0))
        assertTrue(bridge.write("media", 0))
        assertTrue(bridge.write("screen_off_timeout", 15_000))
        assertTrue(bridge.write("doze_tap_gesture", 0))
        assertEquals(0, bridge.read("ringer"))
        assertEquals(0, bridge.read("media"))
        assertEquals(15_000, bridge.read("screen_off_timeout"))
        assertEquals(0, bridge.read("doze_tap_gesture"))

        // DND active refuses ringer restore without affecting other settings.
        filter = NotificationManager.INTERRUPTION_FILTER_PRIORITY
        assertFalse(bridge.write("ringer", 2))
        assertEquals(0, bridge.read("ringer"))

        // Restore once DND is off, including deleting absent-on-restore setting.
        filter = NotificationManager.INTERRUPTION_FILTER_ALL
        assertTrue(bridge.write("ringer", 2))
        assertTrue(bridge.write("media", 25))
        assertTrue(bridge.write("screen_off_timeout", 1_800_000))
        assertTrue(bridge.write("doze_tap_gesture", Int.MIN_VALUE))

        assertEquals(2, bridge.read("ringer"))
        assertEquals(25, bridge.read("media"))
        assertEquals(1_800_000, bridge.read("screen_off_timeout"))
        assertEquals(Int.MIN_VALUE, bridge.read("doze_tap_gesture"))

        bridge.close()
        assertEquals(1, unbinds.size)
    }

    private fun assertSecurityException(block: () -> Unit) {
        try {
            block()
            fail("expected SecurityException")
        } catch (_: SecurityException) {
            // expected
        }
    }
}
