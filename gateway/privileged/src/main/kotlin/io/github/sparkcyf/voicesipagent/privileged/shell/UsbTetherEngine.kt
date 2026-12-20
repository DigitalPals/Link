package io.github.sparkcyf.voicesipagent.privileged.shell

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.TetheringInterface
import android.net.TetheringManager
import android.os.Build
import android.os.PowerManager
import io.github.sparkcyf.voicesipagent.privileged.UsbTetherStatus
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * USB tethering and restarting the Pixel inside the root service, after its caller and UID 0 checks.
 * Each operation is fixed: one tethering request (USB, Android's defaults), one read of the tethering
 * service's own state, one restart without a reason. Waits are bounded; any failure reads as not known.
 */
internal class UsbTetherEngine(
    private val platform: Platform,
    private val waitMillis: Long = WAIT_MILLIS,
    private val pause: (Long) -> Unit = Thread::sleep,
) {
    /** Android's tethering, connectivity and power services as the root process reaches them. A fake in tests. */
    interface Platform {
        /** A tethering service is there to ask (Android 16 or newer). */
        fun available(): Boolean

        /**
         * Registers [watcher] with the tethering service, which sends its current state at once.
         * Returns what unregisters it, or null when it couldn't register.
         */
        fun watch(watcher: Watcher): AutoCloseable?

        /** Asks for USB tethering with the fixed request; [answer] gets Android's code. False when it couldn't ask. */
        fun start(answer: (Int) -> Unit): Boolean

        /** Withdraws USB tethering with the same request; [answer] gets Android's code. False when it couldn't ask. */
        fun stop(answer: (Int) -> Unit): Boolean

        /** This Pixel's IPv4 addresses on [iface], as (address bytes, prefix length). */
        fun ipv4(iface: String): List<Pair<ByteArray, Int>>

        /** Starts Android's restart on a thread of its own, since it never returns. False when it couldn't. */
        fun reboot(): Boolean
    }

    /** What the tethering service tells a registered callback, in its order: the upstream first. */
    interface Watcher {
        /** One of the `UPSTREAM_` codes of [UsbTetherStatus]. */
        fun upstream(upstream: Int)

        /** The tethered interfaces as (tethering type, name). */
        fun tethered(interfaces: List<Pair<Int, String?>>)
    }

    /** USB tethering now. Not read when the tethering service doesn't answer within [waitMillis]. */
    fun status(): UsbTetherStatus {
        if (!safe { platform.available() }.isTrue()) return UsbTetherStatus(read = false)
        val upstreamCode = AtomicInteger(UsbTetherStatus.UPSTREAM_UNKNOWN)
        val tethered = AtomicReference<List<Pair<Int, String?>>?>(null)
        val arrived = CountDownLatch(1)
        val watcher = object : Watcher {
            override fun upstream(upstream: Int) {
                // Only the state sent with the registration: later changes belong to the next read.
                if (tethered.get() != null) return
                upstreamCode.set(upstream.takeIf { it in UsbTetherStatus.UPSTREAM_UNKNOWN..UsbTetherStatus.UPSTREAM_WIFI }
                    ?: UsbTetherStatus.UPSTREAM_UNKNOWN)
            }

            override fun tethered(interfaces: List<Pair<Int, String?>>) {
                if (tethered.compareAndSet(null, interfaces.toList())) arrived.countDown()
            }
        }
        val registration = safe { platform.watch(watcher) } ?: return UsbTetherStatus(read = false)
        try {
            if (!await(arrived)) return UsbTetherStatus(read = false)
        } finally {
            runCatching { registration.close() }
        }
        val iface = UsbTetherStatus.usbIface(tethered.get().orEmpty())
            ?: return UsbTetherStatus(read = true, upstream = upstreamCode.get())
        val address = safe { platform.ipv4(iface) }.orEmpty()
            .firstNotNullOfOrNull { (bytes, prefix) -> UsbTetherStatus.privateIpv4(bytes, prefix) }
        return UsbTetherStatus(read = true, tethered = true, iface = iface, address = address, upstream = upstreamCode.get())
    }

    fun start(): Int = ask(platform::start)

    fun stop(): Int = ask(platform::stop)

    /** True once Android was asked to restart. */
    fun reboot(): Boolean {
        if (!safe { platform.reboot() }.isTrue()) return false
        // The app may close this service as soon as it hears back, and libsu then ends this process:
        // give the restart request time to reach Android first. It doesn't wait for the restart itself.
        runCatching { pause(REBOOT_GRACE_MILLIS) }
        return true
    }

    private fun ask(request: ((Int) -> Unit) -> Boolean): Int {
        if (!safe { platform.available() }.isTrue()) return UsbTetherStatus.UNAVAILABLE
        val answer = ArrayBlockingQueue<Int>(1)
        if (!safe { request { code -> answer.offer(code) } }.isTrue()) return UsbTetherStatus.UNAVAILABLE
        return try {
            answer.poll(waitMillis, TimeUnit.MILLISECONDS) ?: UsbTetherStatus.NO_ANSWER
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            UsbTetherStatus.NO_ANSWER
        }
    }

    private fun await(latch: CountDownLatch): Boolean = try {
        latch.await(waitMillis, TimeUnit.MILLISECONDS)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    }

    private inline fun <T> safe(block: () -> T): T? = try { block() } catch (_: Exception) { null }

    private fun Boolean?.isTrue() = this == true

    companion object {
        /** The tethering service answers a start, a stop or a new callback at once; this bounds a stuck one. */
        const val WAIT_MILLIS = 10_000L
        const val REBOOT_GRACE_MILLIS = 2_000L
    }
}

/** The platform for this Android: tethering from Android 16 (API 36), a restart on any. */
internal fun usbTetherPlatform(context: Context): UsbTetherEngine.Platform =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) AndroidTetherPlatform(context) else AndroidRestartPlatform(context)

/** Before Android 16 TetheringManager isn't in the SDK: no tethering, only the restart. */
internal open class AndroidRestartPlatform(context: Context) : UsbTetherEngine.Platform {
    private val power: PowerManager? = runCatching { context.getSystemService(PowerManager::class.java) }.getOrNull()

    override fun available() = false
    override fun watch(watcher: UsbTetherEngine.Watcher): AutoCloseable? = null
    override fun start(answer: (Int) -> Unit) = false
    override fun stop(answer: (Int) -> Unit) = false
    override fun ipv4(iface: String): List<Pair<ByteArray, Int>> = emptyList()

    // REBOOT: the root service runs as UID 0, which holds every permission
    // (ActivityManager.checkComponentPermission); PowerManagerService checks nothing else for a plain restart.
    @SuppressLint("MissingPermission")
    override fun reboot(): Boolean {
        val manager = power ?: return false
        Thread({ runCatching { manager.reboot(null) } }, "link-reboot").apply { isDaemon = true }.start()
        return true
    }
}

/**
 * Android 16 and newer: TetheringManager's public API (startTethering and stopTethering with a
 * TetheringRequest, registerTetheringEventCallback). As UID 0 the tethering service accepts the caller:
 * AppOpsService skips the package check for root, and root holds TETHER_PRIVILEGED.
 */
@TargetApi(Build.VERSION_CODES.BAKLAVA)
internal class AndroidTetherPlatform(context: Context) : AndroidRestartPlatform(context) {
    private val tethering: TetheringManager? = runCatching { context.getSystemService(TetheringManager::class.java) }.getOrNull()
    private val connectivity: ConnectivityManager? = runCatching { context.getSystemService(ConnectivityManager::class.java) }.getOrNull()

    /** Callbacks run on the Binder thread that brings them; the engine only waits for them. */
    private val direct = Executor { it.run() }

    override fun available() = tethering != null

    // ACCESS_NETWORK_STATE: UID 0 holds every permission.
    @SuppressLint("MissingPermission")
    override fun watch(watcher: UsbTetherEngine.Watcher): AutoCloseable? {
        val manager = tethering ?: return null
        val callback = Callback(watcher, connectivity)
        manager.registerTetheringEventCallback(direct, callback)
        return AutoCloseable { manager.unregisterTetheringEventCallback(callback) }
    }

    override fun start(answer: (Int) -> Unit): Boolean {
        val manager = tethering ?: return false
        manager.startTethering(usbRequest(), direct, object : TetheringManager.StartTetheringCallback {
            override fun onTetheringStarted() = answer(TetheringManager.TETHER_ERROR_NO_ERROR)
            override fun onTetheringFailed(error: Int) = answer(error)
        })
        return true
    }

    override fun stop(answer: (Int) -> Unit): Boolean {
        val manager = tethering ?: return false
        manager.stopTethering(usbRequest(), direct, object : TetheringManager.StopTetheringCallback {
            override fun onStopTetheringSucceeded() = answer(TetheringManager.TETHER_ERROR_NO_ERROR)
            override fun onStopTetheringFailed(error: Int) = answer(error)
        })
        return true
    }

    override fun ipv4(iface: String): List<Pair<ByteArray, Int>> =
        NetworkInterface.getByName(iface)?.interfaceAddresses.orEmpty().mapNotNull { entry ->
            (entry.address as? Inet4Address)?.let { it.address to entry.networkPrefixLength.toInt() }
        }

    /**
     * The one request: USB, Android's default scope (global) and addresses, no exemption from the
     * carrier's entitlement check. The public SDK types the Builder for Wi-Fi only; USB is the
     * @SystemApi type 1.
     */
    @SuppressLint("WrongConstant")
    private fun usbRequest() = TetheringManager.TetheringRequest.Builder(UsbTetherStatus.TETHERING_USB).build()

    @TargetApi(Build.VERSION_CODES.BAKLAVA)
    private class Callback(
        private val watcher: UsbTetherEngine.Watcher,
        private val connectivity: ConnectivityManager?,
    ) : TetheringManager.TetheringEventCallback {
        override fun onTetheredInterfacesChanged(interfaces: Set<TetheringInterface>) {
            watcher.tethered(interfaces.map { it.type to it.`interface` })
        }

        /**
         * TetheringEventCallback.onUpstreamChanged: a @SystemApi default method that the public SDK leaves
         * out. This method has its name and signature, so it overrides the default at run time (kept by
         * consumer-rules.pro). The tethering service calls it right after registration, before the
         * tethered interfaces; null means tethering has no upstream.
         */
        @Suppress("unused")
        fun onUpstreamChanged(network: Network?) {
            if (network == null) return watcher.upstream(UsbTetherStatus.UPSTREAM_NONE)
            val capabilities = runCatching { connectivity?.getNetworkCapabilities(network) }.getOrNull()
            watcher.upstream(UsbTetherStatus.upstream(
                capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
                capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
            ))
        }
    }
}
