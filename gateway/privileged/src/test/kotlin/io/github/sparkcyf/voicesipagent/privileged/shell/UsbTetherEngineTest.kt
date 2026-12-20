package io.github.sparkcyf.voicesipagent.privileged.shell

import io.github.sparkcyf.voicesipagent.privileged.UsbTetherStatus
import org.junit.Assert.*
import org.junit.Test

/** Android's tethering, connectivity and power services as the root process would reach them. */
internal class FakeTetherPlatform : UsbTetherEngine.Platform {
    var available = true
    /** Sent with each registration, in Android's order; null sends nothing. */
    var upstream: Int? = UsbTetherStatus.UPSTREAM_CELLULAR
    var tethered: List<Pair<Int, String?>>? = listOf(UsbTetherStatus.TETHERING_USB to "ncm0")
    /** An upstream change that comes after the tethered interfaces. */
    var laterUpstream: Int? = null
    var addresses: Map<String, List<Pair<ByteArray, Int>>> =
        mapOf("ncm0" to listOf(byteArrayOf(192.toByte(), 168.toByte(), 42, 129.toByte()) to 24))
    /** Android's answer to a start or stop; null never answers. */
    var startCode: Int? = 0
    var stopCode: Int? = 0
    var canAsk = true
    var crash = false
    var rebootWorks = true
    var registered = 0
    var unregistered = 0
    var starts = 0
    var stops = 0
    var reboots = 0
    /** Runs before each call to Android, to check what the caller set up. */
    var onCall: () -> Unit = {}

    override fun available(): Boolean = available

    override fun watch(watcher: UsbTetherEngine.Watcher): AutoCloseable? {
        onCall()
        if (crash) throw IllegalStateException("tethering service died")
        registered++
        upstream?.let(watcher::upstream)
        tethered?.let(watcher::tethered)
        laterUpstream?.let(watcher::upstream)
        return AutoCloseable { unregistered++ }
    }

    override fun start(answer: (Int) -> Unit): Boolean {
        onCall()
        if (crash) throw IllegalStateException("tethering service died")
        starts++
        if (!canAsk) return false
        startCode?.let(answer)
        return true
    }

    override fun stop(answer: (Int) -> Unit): Boolean {
        onCall()
        stops++
        if (!canAsk) return false
        stopCode?.let(answer)
        return true
    }

    override fun ipv4(iface: String) = addresses[iface].orEmpty()

    override fun reboot(): Boolean {
        onCall()
        reboots++
        return rebootWorks
    }
}

class UsbTetherEngineTest {
    private val platform = FakeTetherPlatform()
    private val pauses = mutableListOf<Long>()
    private val engine = UsbTetherEngine(platform, waitMillis = 50, pause = { pauses += it })

    @Test fun readsTheUsbInterfaceItsAddressAndTheUpstream() {
        assertEquals(UsbTetherStatus(read = true, tethered = true, iface = "ncm0", address = "192.168.42.129/24",
            upstream = UsbTetherStatus.UPSTREAM_CELLULAR), engine.status())
        // Each read registers once and lets go again.
        assertEquals(1, platform.registered)
        assertEquals(1, platform.unregistered)

        platform.upstream = UsbTetherStatus.UPSTREAM_WIFI
        assertEquals(UsbTetherStatus.UPSTREAM_WIFI, engine.status().upstream)
        // No upstream: tethered, but whatever is connected gets no internet.
        platform.upstream = UsbTetherStatus.UPSTREAM_NONE
        assertEquals(UsbTetherStatus.UPSTREAM_NONE, engine.status().upstream)
        // Not sent: unknown, never a guess.
        platform.upstream = null
        assertEquals(UsbTetherStatus.UPSTREAM_UNKNOWN, engine.status().upstream)
        platform.upstream = 42
        assertEquals(UsbTetherStatus.UPSTREAM_UNKNOWN, engine.status().upstream)
    }

    @Test fun onlyTheStateSentWithTheRegistrationCounts() {
        platform.laterUpstream = UsbTetherStatus.UPSTREAM_WIFI
        assertEquals(UsbTetherStatus.UPSTREAM_CELLULAR, engine.status().upstream)
    }

    @Test fun otherTetheringIsNotUsb() {
        // A Wi-Fi hotspot (0) and a local-only NCM interface (type 4) don't count; nor a bad name.
        platform.tethered = listOf(0 to "wlan1", 4 to "ncm1", UsbTetherStatus.TETHERING_USB to "bad name")
        val status = engine.status()
        assertTrue(status.read)
        assertFalse(status.tethered)
        assertNull(status.iface)
        assertNull(status.address)
        platform.tethered = emptyList()
        assertFalse(engine.status().tethered)
    }

    @Test fun onlyAPrivateIpv4AddressIsReported() {
        platform.addresses = mapOf("ncm0" to listOf(
            ByteArray(16) to 64,
            byteArrayOf(169.toByte(), 254.toByte(), 1, 1) to 16,
            byteArrayOf(8, 8, 8, 8) to 24,
        ))
        val status = engine.status()
        assertTrue(status.tethered)
        assertNull(status.address)
        platform.addresses = mapOf("ncm0" to listOf(ByteArray(16) to 64, byteArrayOf(10, 0, 0, 1) to 24))
        assertEquals("10.0.0.1/24", engine.status().address)
    }

    @Test fun noAnswerInTimeIsNotRead() {
        platform.tethered = null
        assertEquals(UsbTetherStatus(read = false), engine.status())
        assertEquals(1, platform.unregistered)
        platform.crash = true
        assertEquals(UsbTetherStatus(read = false), engine.status())
        platform.crash = false
        platform.available = false
        assertEquals(UsbTetherStatus(read = false), engine.status())
        assertEquals(1, platform.registered)
    }

    @Test fun startAndStopPassAndroidsAnswer() {
        assertEquals(UsbTetherStatus.OK, engine.start())
        platform.startCode = 18
        assertEquals(18, engine.start())
        platform.stopCode = 17
        assertEquals(17, engine.stop())
        // No answer in time, couldn't ask, or no tethering service: told apart.
        platform.startCode = null
        assertEquals(UsbTetherStatus.NO_ANSWER, engine.start())
        platform.canAsk = false
        assertEquals(UsbTetherStatus.UNAVAILABLE, engine.start())
        assertEquals(UsbTetherStatus.UNAVAILABLE, engine.stop())
        platform.canAsk = true
        platform.crash = true
        assertEquals(UsbTetherStatus.UNAVAILABLE, engine.start())
        platform.crash = false
        platform.available = false
        val starts = platform.starts
        assertEquals(UsbTetherStatus.UNAVAILABLE, engine.start())
        assertEquals(starts, platform.starts)
    }

    @Test fun restartAsksOnceAndGivesItTime() {
        assertTrue(engine.reboot())
        assertEquals(1, platform.reboots)
        assertEquals(listOf(UsbTetherEngine.REBOOT_GRACE_MILLIS), pauses)
        platform.rebootWorks = false
        assertFalse(engine.reboot())
        assertEquals(1, pauses.size)
    }
}
