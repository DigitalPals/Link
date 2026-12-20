// Modified by DigitalPals for Link Gateway, 2026-12-20. See gateway/licenses/THIRD_PARTY_NOTICES.md.
package nl.digitalpals.link.gateway.pairing

import android.Manifest
import android.app.Application
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import android.os.Looper
import android.os.UserManager
import android.telephony.ServiceState
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import java.io.ByteArrayInputStream
import java.io.IOException
import java.lang.reflect.Proxy
import java.net.InetAddress
import java.net.Socket
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import nl.digitalpals.link.gateway.*
import nl.digitalpals.link.gateway.contract.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import org.robolectric.shadows.ShadowNetworkInfo
import org.robolectric.shadows.ShadowSubscriptionManager
import org.robolectric.util.ReflectionHelpers

/**
 * Offline Robolectric simulations for trusted local Wi-Fi revalidation,
 * WAN-only loss, mobile default route, Wi-Fi return, idle SIP recovery,
 * active-call preservation, manual stop and first-unlock SMS protections.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalConnectivityRecoveryTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val cm get() = checkNotNull(app.getSystemService(ConnectivityManager::class.java))

    private class Disk : PrivateStorage {
        var key: SecretKey? = null
        var data: ByteArray? = null
        var reads = 0
        override fun read(): ByteArray? { reads++; return data }
        override fun key(create: Boolean): SecretKey? {
            if (create && key == null) key = KeyGenerator.getInstance("AES").generateKey()
            return key
        }
        override fun replace(bytes: ByteArray) { data = bytes }
        override fun erase() { key = null; data = null }
    }

    private val cert: X509Certificate = CertificateFactory.getInstance("X.509").generateCertificate(
        ByteArrayInputStream(
            """
            -----BEGIN CERTIFICATE-----
            MIIBfDCCASOgAwIBAgIUMhyjGThRUk4ag2B0vzyBCZHvBogwCgYIKoZIzj0EAwIw
            EzERMA8GA1UEAwwIcGJ4LnRlc3QwIBcNMjYxMTA4MTgzMTM1WhgPMjEyNjEwMTUx
            ODMxMzVaMBMxETAPBgNVBAMMCHBieC50ZXN0MFkwEwYHKoZIzj0CAQYIKoZIzj0D
            AQcDQgAEKYedsZVM60WGGU4aTlMjiYSKca4EB3xIKzffbxrvS0LUSVUF422/8Gy8
            9Hi+KYb/VSAJrwaBkIeCu7XgsVXyhqNTMFEwHQYDVR0OBBYEFOHFKBspwYfS1663
            8Za3CY7d8dWwMB8GA1UdIwQYMBaAFOHFKBspwYfS16638Za3CY7d8dWwMA8GA1Ud
            EwEB/wQFMAMBAf8wCgYIKoZIzj0EAwIDRwAwRAIgEWTD4NNB2SK9VgmRI3I4J9BW
            mZ+yYRXd0n03YkDs7GYCIFF4BGNkjG5YddQgygXklSp/gTaRnnkI1D54PR9FJ4D1
            -----END CERTIFICATE-----
            """.trimIndent().encodeToByteArray(),
        ),
    ) as X509Certificate

    private fun fixture(name: String) =
        checkNotNull(javaClass.getResource("/$name.json")).readText().trim().encodeToByteArray()

    private val claim = checkNotNull(decode<Claim>(fixture("claim")))
    private val pin = checkNotNull(decode<Invitation>(fixture("invitation"))).pin
    private val pair = Pairing("192.168.10.2", 8443, pin, claim, 7, false, false)
    private val profile = checkNotNull(decode<VoiceProfile>(fixture("voice")))

    private fun linkAddress(ip: String, prefix: Int): LinkAddress =
        ReflectionHelpers.callConstructor(
            LinkAddress::class.java,
            ReflectionHelpers.ClassParameter.from(InetAddress::class.java, InetAddress.getByName(ip)),
            ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, prefix),
        )

    private fun linkProps(vararg addresses: Pair<String, Int>): LinkProperties =
        LinkProperties().apply {
            for ((ip, prefix) in addresses) {
                ReflectionHelpers.callInstanceMethod<Boolean>(
                    this,
                    "addLinkAddress",
                    ReflectionHelpers.ClassParameter.from(LinkAddress::class.java, linkAddress(ip, prefix)),
                )
            }
        }

    /** Constructs PixelGateway's internal transport constructor for offline tests without widening public API. */
    private fun testGateway(
        store: PairingStore,
        evidence: Evidence,
        elapsed: () -> Long,
        onReject: () -> Unit,
        post: (String) -> Triple<Int, ByteArray, X509Certificate?>,
        /** What Link's answers list in Link-Gateway-Accepts. */
        accepts: () -> Set<String> = { emptySet() },
        /** Each request's path and body, before [post] answers it. */
        seen: (String, ByteArray) -> Unit = { _, _ -> },
    ): PixelGateway {
        val transportClass = Class.forName("nl.digitalpals.link.gateway.Transport")
        val replyClass = Class.forName("nl.digitalpals.link.gateway.Reply")
        val replyCtor = replyClass.getDeclaredConstructor(
            Int::class.javaPrimitiveType,
            ByteArray::class.java,
            X509Certificate::class.java,
            Set::class.java,
        ).apply { isAccessible = true }
        val transport = Proxy.newProxyInstance(transportClass.classLoader, arrayOf(transportClass)) { _, method, args ->
            if (method.name == "post") {
                val path = args[1] as String
                evidence.bind(Socket())
                seen(path, args[3] as ByteArray)
                val (status, body, leaf) = post(path)
                replyCtor.newInstance(status, body, leaf, accepts())
            } else {
                throw UnsupportedOperationException(method.name)
            }
        }
        val ctor = PixelGateway::class.java.getDeclaredConstructor(
            PairingStore::class.java,
            Evidence::class.java,
            Function0::class.java,
            Function0::class.java,
            transportClass,
            Function0::class.java,
        ).apply { isAccessible = true }
        return ctor.newInstance(store, evidence, elapsed, { 0L }, transport, onReject)
    }

    private fun caps(transport: Int, vararg capabilities: Int): NetworkCapabilities =
        ShadowNetworkCapabilities.newInstance().apply {
            shadowOf(this).addTransportType(transport)
            for (c in capabilities) shadowOf(this).addCapability(c)
        }

    @Suppress("DEPRECATION")
    private fun networkInfo(type: Int): NetworkInfo =
        ShadowNetworkInfo.newInstance(NetworkInfo.DetailedState.CONNECTED, type, 0, true, NetworkInfo.State.CONNECTED)

    @Suppress("DEPRECATION")
    private fun addNetwork(
        netId: Int,
        infoType: Int,
        capabilities: NetworkCapabilities,
        properties: LinkProperties? = null,
        active: Boolean = false,
    ): Network {
        val info = networkInfo(infoType)
        val network = if (active) {
            shadowOf(cm).setActiveNetworkInfo(info)
            shadowOf(cm).setDefaultNetworkActive(true)
            checkNotNull(cm.activeNetwork)
        } else {
            ShadowNetwork.newInstance(netId).also { shadowOf(cm).addNetwork(it, info) }
        }
        shadowOf(cm).setNetworkCapabilities(network, capabilities)
        if (properties != null) shadowOf(cm).setLinkProperties(network, properties)
        return network
    }

    @Suppress("DEPRECATION")
    private fun removeNetwork(network: Network) {
        val wasActive = cm.activeNetwork == network
        shadowOf(cm).setNetworkCapabilities(network, null)
        shadowOf(cm).setLinkProperties(network, null)
        shadowOf(cm).removeNetwork(network)
        if (wasActive) shadowOf(cm).setDefaultNetworkActive(false)
    }

    @Suppress("DEPRECATION")
    private fun clearNetworks() {
        val shadow = shadowOf(cm)
        shadow.clearAllNetworks()
        shadow.setActiveNetworkInfo(null)
        shadow.setDefaultNetworkActive(false)
        cm.bindProcessToNetwork(null)
    }

    @Before fun setUp() {
        clearNetworks()
        shadowOf(checkNotNull(app.getSystemService(UserManager::class.java))).setUserUnlocked(true)
    }

    @After fun tearDown() {
        SmsRuntime.use(null, null)
        AndroidSettings(app).write(RecoveryOptions())
        clearNetworks()
        shadowOf(checkNotNull(app.getSystemService(UserManager::class.java))).setUserUnlocked(true)
    }

    @Suppress("DEPRECATION")
    @Test fun wanOnlyLossKeepsTrustedLocalWifiAndBindsSocketsToHomeWifi() {
        val monitor = LocalNetworkMonitor(app)
        val evidence = PixelEvidence(app, localNetwork = monitor)

        val wifi = addNetwork(
            netId = 101,
            infoType = ConnectivityManager.TYPE_WIFI,
            capabilities = caps(
                NetworkCapabilities.TRANSPORT_WIFI,
                NetworkCapabilities.NET_CAPABILITY_NOT_VPN,
                NetworkCapabilities.NET_CAPABILITY_INTERNET,
                NetworkCapabilities.NET_CAPABILITY_VALIDATED,
            ),
            properties = linkProps("10.42.0.50" to 23, "2001:db8::50" to 64),
            active = true,
        )
        monitor.seedDefault()
        monitor.noteWifiAvailable(wifi)

        assertEquals(Wifi.connected, evidence.wifi())
        assertTrue(evidence.localNetwork())
        assertEquals(wifi, evidence.localWifi().network)
        evidence.bind(Socket())

        // WAN-only loss: VALIDATED and INTERNET disappear, ISP IPv6 drops, and Android may drop
        // activeNetwork when mobile data is off — home LAN IPv4 stays intact on Wi-Fi.
        shadowOf(cm).setNetworkCapabilities(
            wifi,
            caps(NetworkCapabilities.TRANSPORT_WIFI, NetworkCapabilities.NET_CAPABILITY_NOT_VPN),
        )
        shadowOf(cm).setLinkProperties(wifi, linkProps("10.42.0.50" to 23))
        shadowOf(cm).setDefaultNetworkActive(false)
        monitor.noteDefaultLost(wifi)
        assertNull(cm.activeNetwork)

        assertEquals(Wifi.connected, evidence.wifi())
        assertTrue(evidence.localNetwork())
        assertEquals(wifi, evidence.localWifi().network)
        assertEquals(setOf(InetAddress.getByName("10.42.0.50")), evidence.localWifi().addresses)
        evidence.bind(Socket())
    }

    @Suppress("DEPRECATION")
    @Test fun mobileDefaultRouteUsesTrustedLocalWifiAndRefusesMobileOnlyNonHomeWifiAndVpn() {
        val monitor = LocalNetworkMonitor(app)
        val evidence = PixelEvidence(app, localNetwork = monitor)

        val mobile = addNetwork(
            netId = 201,
            infoType = ConnectivityManager.TYPE_MOBILE,
            capabilities = caps(
                NetworkCapabilities.TRANSPORT_CELLULAR,
                NetworkCapabilities.NET_CAPABILITY_NOT_VPN,
                NetworkCapabilities.NET_CAPABILITY_INTERNET,
                NetworkCapabilities.NET_CAPABILITY_VALIDATED,
            ),
            properties = linkProps("100.64.10.2" to 24),
            active = true,
        )
        val wifi = addNetwork(
            netId = 202,
            infoType = ConnectivityManager.TYPE_WIFI,
            capabilities = caps(NetworkCapabilities.TRANSPORT_WIFI, NetworkCapabilities.NET_CAPABILITY_NOT_VPN),
            properties = linkProps("10.42.0.50" to 23),
            active = false,
        )
        monitor.noteDefaultAvailable(mobile)
        monitor.noteWifiAvailable(wifi)

        // Mobile is the default route, but home Wi-Fi is up: bind strictly to Wi-Fi, never mobile.
        assertEquals(mobile, cm.activeNetwork)
        assertEquals(Wifi.connected, evidence.wifi())
        assertTrue(evidence.localNetwork())
        assertEquals(wifi, evidence.localWifi().network)
        evidence.bind(Socket())

        // Home Wi-Fi drops, leaving only mobile data: must fail closed and refuse binding.
        monitor.noteWifiLost(wifi)
        removeNetwork(wifi)
        assertEquals(Wifi.off, evidence.wifi())
        assertFalse(evidence.localNetwork())
        assertThrows(IllegalStateException::class.java) { evidence.bind(Socket()) }

        // Non-home Wi-Fi (public IPv4 only, no RFC 1918 site-local address) while mobile is default.
        val publicWifi = addNetwork(
            netId = 203,
            infoType = ConnectivityManager.TYPE_WIFI,
            capabilities = caps(NetworkCapabilities.TRANSPORT_WIFI, NetworkCapabilities.NET_CAPABILITY_NOT_VPN),
            properties = linkProps("198.51.100.10" to 24),
            active = false,
        )
        monitor.noteWifiAvailable(publicWifi)
        assertEquals(Wifi.notHome, evidence.wifi())
        assertFalse(evidence.localNetwork())
        assertThrows(IllegalStateException::class.java) { evidence.bind(Socket()) }

        // Restore home Wi-Fi, bind the process to it, then activate a VPN as the system default network:
        // the VPN trust boundary MUST still refuse local connectivity even if activeNetwork reports Wi-Fi
        // (as real Android does when bindProcessToNetwork is active).
        shadowOf(cm).setLinkProperties(publicWifi, linkProps("10.42.0.50" to 23))
        assertEquals(Wifi.connected, evidence.wifi())
        assertTrue(monitor.bindProcess(publicWifi))
        val vpn = addNetwork(
            netId = 204,
            infoType = ConnectivityManager.TYPE_VPN,
            capabilities = caps(NetworkCapabilities.TRANSPORT_VPN, NetworkCapabilities.NET_CAPABILITY_INTERNET),
            active = false,
        )
        monitor.noteDefaultAvailable(vpn)
        assertEquals(Wifi.notHome, evidence.wifi())
        assertFalse(evidence.localNetwork())
        assertThrows(IllegalStateException::class.java) { evidence.bind(Socket()) }
    }

    @Suppress("DEPRECATION")
    @Test fun wifiHandoffPrefersNewestVerifiedLocalWifiNetwork() {
        val monitor = LocalNetworkMonitor(app)
        val evidence = PixelEvidence(app, localNetwork = monitor)
        val mobile = addNetwork(
            netId = 210,
            infoType = ConnectivityManager.TYPE_MOBILE,
            capabilities = caps(NetworkCapabilities.TRANSPORT_CELLULAR, NetworkCapabilities.NET_CAPABILITY_NOT_VPN),
            active = true,
        )
        val wifi1 = addNetwork(
            netId = 211,
            infoType = ConnectivityManager.TYPE_WIFI,
            capabilities = caps(NetworkCapabilities.TRANSPORT_WIFI, NetworkCapabilities.NET_CAPABILITY_NOT_VPN),
            properties = linkProps("10.42.0.50" to 23),
        )
        val wifi2 = addNetwork(
            netId = 212,
            infoType = ConnectivityManager.TYPE_WIFI,
            capabilities = caps(NetworkCapabilities.TRANSPORT_WIFI, NetworkCapabilities.NET_CAPABILITY_NOT_VPN),
            properties = linkProps("10.42.0.51" to 23),
        )
        monitor.noteDefaultAvailable(mobile)
        monitor.noteWifiAvailable(wifi1)
        assertEquals(wifi1, evidence.localWifi().network)
        // New Wi-Fi arrives before the old one receives onLost.
        monitor.noteWifiAvailable(wifi2)
        assertEquals(wifi2, evidence.localWifi().network)
        assertEquals(setOf(InetAddress.getByName("10.42.0.51")), evidence.localWifi().addresses)
    }

    /** Offline GatewayLoop + VoiceSupervisor harness running real Android connectivity callbacks. */
    private inner class LoopHarness {
        val pairingDisk = Disk().also { PairingStore(it).write(pair, first = true) }
        val smsDisk = Disk()
        val settings = AndroidSettings(app).also { it.write(RecoveryOptions(automatic = true)) }
        val store = PairingStore(pairingDisk, settings)
        val journal = SmsJournal(smsDisk)
        var now = 10_000L
        var linkUp = true
        var contactUp = true
        var callsSwitch = true
        var revokeOnPoll = false
        /** Set: each poll waits on it before Link answers, as a poll hanging on a timeout. */
        @Volatile var pollGate: CountDownLatch? = null
        var pollCount = 0
        var voiceCalls = 0
        var inActiveCall = false
        var onReady: (() -> Unit)? = null
        val runtimes = mutableListOf<FakeVoiceRuntime>()
        val recovery = VoiceRecovery { now }

        inner class FakeVoiceRuntime(
            override val session: VoiceSession,
            override val gateway: PixelGateway,
        ) : VoiceRuntime {
            var started = false
            var stopped = false
            var sipStartedFlag = false
            var sipRegisteredFlag = false
            var cellReady = false

            override fun start() { started = true }
            override fun stop() {
                stopped = true
                inActiveCall = false
                gateway.dropVoice(session)
            }
            override fun inCall(): Boolean = inActiveCall && !stopped
            override fun available(): Boolean = supervisor.isCurrent(this) && sipRegisteredFlag && !stopped
            override fun sipStarted(): Boolean = sipStartedFlag
            override fun sipRegistered(): Boolean = sipRegisteredFlag && !stopped
            override fun control(): Boolean = true
            override fun audioReady(): Boolean = true
            override fun helperError(): Boolean = false
            override fun waitingForHelper(): Boolean = false
            override fun refreshHelper() = Unit
            override fun startSip() { sipStartedFlag = true }
            override fun setCellReadiness(ready: Boolean) { cellReady = ready }

            fun register() {
                sipRegisteredFlag = true
                supervisor.onSipStatus(this, ready = true, detail = "registered")
            }

            fun dropSip(detail: String = "disconnected") {
                sipRegisteredFlag = false
                supervisor.onSipStatus(this, ready = false, detail = detail)
            }

            fun endCall() {
                inActiveCall = false
                supervisor.onCallEnded(this)
            }
        }

        val supervisor: VoiceSupervisor<FakeVoiceRuntime> = VoiceSupervisor(
            recovery = recovery,
            onWake = { onReady?.invoke() },
        ) { session, gw -> FakeVoiceRuntime(session, gw).also { runtimes += it } }

        val voiceOwner = object : VoiceOwner {
            override fun checkVoice(subscription: Int): VoiceCheck? {
                val rt = supervisor.current?.takeIf { it.session.subscription == subscription } ?: return null
                return VoiceCheck(Signal.ready, supported = true, control = true, registered = rt.sipRegistered())
            }
            override fun update(session: VoiceSession?, gateway: PixelGateway) =
                supervisor.update(session, gateway, forceStop = false)
            override fun update(session: VoiceSession?, gateway: PixelGateway, forceStop: Boolean) =
                supervisor.update(session, gateway, forceStop)
            override fun onLocalNetworkRestored() = supervisor.onLocalNetworkRestored()
            override fun inCall(): Boolean = supervisor.inCall()
            override fun watch(onReadyChange: (() -> Unit)?) { onReady = onReadyChange }
            override fun rootRunning() = rooted
            override fun reconnectMobileNetwork() = rooted.also { reconnects++ }
            override fun paired(subscription: Int?) { paired += subscription }
        }
        /** The paired SIM after each check, as the loop told it. */
        val paired = java.util.concurrent.CopyOnWriteArrayList<Int?>()
        /** The root helper runs, so reconnect works; and how often it was asked to. */
        var rooted = false
        var reconnects = 0
        /** Link's command in each challenge, what its answers accept, and the reports and logs it got. */
        var command: Command? = null
        var accepts = emptySet<String>()
        val outcomes = mutableListOf<CommandResult>()
        /** The Call-IDs of the suspected spam labels Link got, in order. */
        val labels = mutableListOf<String>()
        /** Runs on the worker while Link answers a poll, the exchange in flight. */
        var duringPoll: () -> Unit = {}
        val uploads = mutableListOf<Logs>()
        val marks = object : CommandMarks {
            var saved: CommandMark? = null
            override fun read() = saved
            override fun write(mark: CommandMark) { saved = mark }
        }
        val remote = RemoteControl(marks)

        /** The charger as battery care sees it: readable only while the call side (and its root helper) runs. */
        var chargerLevels = Levels(100, 0)
        val care = BatteryCare(object : Charger {
            override fun levels() = chargerLevels.takeIf { supervisor.current != null }
            override fun set(levels: Levels) = (supervisor.current != null).also { if (it) chargerLevels = levels }
        }, object : CareStore {
            var saved: Levels? = null
            override fun limit() = DEFAULT_CHARGE_LIMIT
            override fun setLimit(limit: Int) = Unit
            override fun original() = saved
            override fun setOriginal(levels: Levels?) { saved = levels }
        }, Fixtures.reference, { now }, log = {}, trace = {})

        val monitor = LocalNetworkMonitor(app)
        val rawEvidence = PixelEvidence(app, localNetwork = monitor, remote = remote) { voiceOwner.checkVoice(it) }
        val handleRequest: (String) -> Triple<Int, ByteArray, X509Certificate?> = { path ->
            if (!linkUp) throw IOException("offline")
            when (path) {
                POLL_PATH -> {
                    pollGate?.await(5, TimeUnit.SECONDS)
                    pollCount++
                    duringPoll()
                    if (revokeOnPoll) Triple(401, byteArrayOf(), null)
                    else Triple(200, encode(Challenge(checkNotNull(decode<Challenge>(fixture("challenge"))).nonce,
                        Routes(callsSwitch, true), command = command)), null)
                }
                LOGS_PATH -> Triple(202, byteArrayOf(), null)
                REPORT_PATH -> Triple(200, encode(Routes(contactUp && callsSwitch, true)), null)
                VOICE_PATH -> {
                    voiceCalls++
                    Triple(200, encode(profile), cert)
                }
                SMS_NEXT_PATH -> Triple(202, byteArrayOf(), null)
                else -> error("unexpected path $path")
            }
        }

        /** USB tethering turned on on this Pixel, without a root service: only its backup guard matters here. */
        val usb = UsbControl(app, MemoryUsbStore(on = true), clock = { now }, log = {}, access = null)
        val loop: GatewayLoop
        val serviceController = Robolectric.buildService(RecoveryService::class.java).create()
        val service: RecoveryService = serviceController.get()

        init {
            SmsRuntime.use(store, journal)
            shadowOf(app).grantPermissions(
                Manifest.permission.READ_PHONE_STATE,
                Manifest.permission.CALL_PHONE,
                Manifest.permission.READ_PHONE_NUMBERS,
                Manifest.permission.SEND_SMS,
                Manifest.permission.RECEIVE_SMS,
            )
            val subs = shadowOf(checkNotNull(app.getSystemService(SubscriptionManager::class.java)))
            subs.setActiveSubscriptionInfos(
                ShadowSubscriptionManager.SubscriptionInfoBuilder.newBuilder()
                    .setId(7).setSimSlotIndex(0).buildSubscriptionInfo(),
            )
            SubscriptionCache.forContext(app).clear()
            val phone = checkNotNull(app.getSystemService(TelephonyManager::class.java))
            shadowOf(phone).setTelephonyManagerForSubscriptionId(7, phone)
            val serviceState = ServiceState().apply { state = ServiceState.STATE_IN_SERVICE }
            shadowOf(phone).setServiceState(serviceState)

            loop = GatewayLoop(app, voice = voiceOwner, care = care, localNetwork = monitor, remote = remote, evidence = rawEvidence,
                usb = usb) { st, ev, onReject ->
                testGateway(st, ev, { now }, onReject, handleRequest, { accepts }) { path, body ->
                    if (path == REPORT_PATH) decode<Report>(body)?.let { report ->
                        report.command?.let { outcomes += it }
                        report.spam?.let { labels += it.sipCallId }
                    }
                    if (path == LOGS_PATH) uploads += checkNotNull(decode<Logs>(body))
                }
            }
        }

        fun drainWorkerAndMain() {
            val field = GatewayLoop::class.java.getDeclaredField("worker").apply { isAccessible = true }
            val worker = field.get(null) as java.util.concurrent.ExecutorService
            repeat(4) {
                shadowOf(Looper.getMainLooper()).idle()
                val done = CountDownLatch(1)
                worker.execute { done.countDown() }
                assertTrue(done.await(5, TimeUnit.SECONDS))
                shadowOf(Looper.getMainLooper()).idle()
            }
        }

        /** Waits for the reconnect and logs work, then for what it posted. */
        fun drainRemote() {
            val field = GatewayLoop::class.java.getDeclaredField("remoteWork").apply { isAccessible = true }
            val work = field.get(null) as java.util.concurrent.ExecutorService
            val done = CountDownLatch(1)
            work.execute { done.countDown() }
            assertTrue(done.await(5, TimeUnit.SECONDS))
            drainWorkerAndMain()
        }

        fun advanceAndDrain(millis: Long) {
            now += millis
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis))
            drainWorkerAndMain()
        }

        fun attachAndBringUp(): FakeVoiceRuntime {
            loop.attach(service)
            drainWorkerAndMain()
            val rt = checkNotNull(supervisor.current)
            // Second poll starts SIP after preflight reports control=true.
            loop.refresh()
            drainWorkerAndMain()
            assertTrue(rt.sipStartedFlag)
            rt.register()
            drainWorkerAndMain()
            assertTrue(rt.cellReady)
            assertTrue(loop.gateway.routes().calls)
            return rt
        }

        fun teardown() {
            loop.detach(service)
            drainWorkerAndMain()
            serviceController.destroy()
        }
    }

    @Suppress("DEPRECATION")
    @Test fun gatewayLoopSurvivesWanOnlyLossAndMobileDefaultRouteWhileIdleAndInCall() {
        val wifi = addNetwork(
            netId = 301,
            infoType = ConnectivityManager.TYPE_WIFI,
            capabilities = caps(
                NetworkCapabilities.TRANSPORT_WIFI,
                NetworkCapabilities.NET_CAPABILITY_NOT_VPN,
                NetworkCapabilities.NET_CAPABILITY_INTERNET,
                NetworkCapabilities.NET_CAPABILITY_VALIDATED,
            ),
            properties = linkProps("10.42.0.50" to 23, "2001:db8::50" to 64),
            active = true,
        )
        val harness = LoopHarness()
        try {
            val rt = harness.attachAndBringUp()
            assertEquals(wifi, cm.boundNetworkForProcess)

            // WAN-only loss + mobile becomes default route + ISP IPv6 disappears while home Wi-Fi LAN stays up.
            val mobile = addNetwork(
                netId = 302,
                infoType = ConnectivityManager.TYPE_MOBILE,
                capabilities = caps(
                    NetworkCapabilities.TRANSPORT_CELLULAR,
                    NetworkCapabilities.NET_CAPABILITY_NOT_VPN,
                    NetworkCapabilities.NET_CAPABILITY_INTERNET,
                    NetworkCapabilities.NET_CAPABILITY_VALIDATED,
                ),
                properties = linkProps("100.64.20.1" to 24),
                active = true,
            )
            shadowOf(cm).setNetworkCapabilities(
                wifi,
                caps(NetworkCapabilities.TRANSPORT_WIFI, NetworkCapabilities.NET_CAPABILITY_NOT_VPN),
            )
            shadowOf(cm).setLinkProperties(wifi, linkProps("10.42.0.50" to 23))
            harness.loop.defaultCallback.onAvailable(mobile)
            harness.loop.wifiCallback.onCapabilitiesChanged(wifi, checkNotNull(cm.getNetworkCapabilities(wifi)))
            harness.loop.wifiCallback.onLinkPropertiesChanged(wifi, checkNotNull(cm.getLinkProperties(wifi)))
            harness.drainWorkerAndMain()

            // Idle SIP must stay registered without recycling, and process stays pinned to home Wi-Fi.
            assertFalse(rt.stopped)
            assertSame(rt, harness.supervisor.current)
            assertEquals(wifi, cm.boundNetworkForProcess)
            assertEquals(1, harness.runtimes.size)
            assertTrue(harness.loop.gateway.routes().calls)

            // Active call during WAN return (default route switches back to Wi-Fi) and another WAN loss.
            harness.inActiveCall = true
            shadowOf(cm).setNetworkCapabilities(
                wifi,
                caps(
                    NetworkCapabilities.TRANSPORT_WIFI,
                    NetworkCapabilities.NET_CAPABILITY_NOT_VPN,
                    NetworkCapabilities.NET_CAPABILITY_INTERNET,
                    NetworkCapabilities.NET_CAPABILITY_VALIDATED,
                ),
            )
            shadowOf(cm).setActiveNetworkInfo(networkInfo(ConnectivityManager.TYPE_WIFI))
            harness.loop.defaultCallback.onAvailable(wifi)
            harness.drainWorkerAndMain()
            assertTrue(harness.inActiveCall)
            assertFalse(rt.stopped)
            assertSame(rt, harness.supervisor.current)
            assertEquals(wifi, cm.boundNetworkForProcess)

            // End call cleanly.
            rt.endCall()
            harness.drainWorkerAndMain()
            assertFalse(rt.stopped)
        } finally {
            harness.teardown()
        }
    }

    @Suppress("DEPRECATION")
    @Test fun gatewayLoopRecoversCallingWhenWifiReturnsUnderMobileDefaultRouteWithBoundedBackoff() {
        val wifi1 = addNetwork(
            netId = 401,
            infoType = ConnectivityManager.TYPE_WIFI,
            capabilities = caps(NetworkCapabilities.TRANSPORT_WIFI, NetworkCapabilities.NET_CAPABILITY_NOT_VPN),
            properties = linkProps("10.42.0.50" to 23),
            active = true,
        )
        val harness = LoopHarness()
        try {
            val first = harness.attachAndBringUp()
            assertEquals(wifi1, cm.boundNetworkForProcess)

            // Home Wi-Fi drops completely and mobile becomes the default route.
            val mobile = addNetwork(
                netId = 402,
                infoType = ConnectivityManager.TYPE_MOBILE,
                capabilities = caps(
                    NetworkCapabilities.TRANSPORT_CELLULAR,
                    NetworkCapabilities.NET_CAPABILITY_NOT_VPN,
                    NetworkCapabilities.NET_CAPABILITY_INTERNET,
                    NetworkCapabilities.NET_CAPABILITY_VALIDATED,
                ),
                active = true,
            )
            removeNetwork(wifi1)
            harness.loop.wifiCallback.onLost(wifi1)
            harness.loop.defaultCallback.onAvailable(mobile)
            harness.advanceAndDrain(600)

            assertTrue(first.stopped)
            assertNull(harness.supervisor.current)
            assertNull(cm.boundNetworkForProcess)
            assertEquals(Saved.paired, harness.loop.gateway.local().saved)

            // Let Gateway poll backoff climb while off Wi-Fi without ever touching mobile.
            val pollsWhileOff = harness.pollCount
            repeat(5) {
                harness.advanceAndDrain(harness.loop.gateway.nextDelayMillis)
            }
            assertEquals(pollsWhileOff, harness.pollCount)
            assertEquals(Routes.OFF, harness.loop.gateway.routes())

            // Home Wi-Fi returns WITHOUT WAN internet validation, so mobile STAYS the default route.
            val wifi2 = addNetwork(
                netId = 403,
                infoType = ConnectivityManager.TYPE_WIFI,
                capabilities = caps(NetworkCapabilities.TRANSPORT_WIFI, NetworkCapabilities.NET_CAPABILITY_NOT_VPN),
                properties = linkProps("10.42.0.51" to 23),
                active = false,
            )
            assertEquals(mobile, cm.activeNetwork)
            harness.loop.wifiCallback.onAvailable(wifi2)
            harness.loop.wifiCallback.onLinkPropertiesChanged(wifi2, checkNotNull(cm.getLinkProperties(wifi2)))
            assertEquals(wifi2, cm.boundNetworkForProcess)

            // Debounced recovery poll runs after 500 ms and restores calling over wifi2.
            harness.advanceAndDrain(600)
            val second = checkNotNull(harness.supervisor.current)
            assertNotSame(first, second)
            harness.loop.refresh()
            harness.drainWorkerAndMain()
            assertTrue(second.sipStartedFlag)
            second.register()
            harness.drainWorkerAndMain()
            assertTrue(second.cellReady)
            assertTrue(harness.loop.gateway.routes().calls)

            // Idle SIP registration drop on wifi2 recovers with bounded 10 s backoff.
            second.dropSip("disconnected")
            harness.drainWorkerAndMain()
            assertTrue(second.stopped)
            assertNull(harness.supervisor.current)

            harness.advanceAndDrain(9_000)
            harness.loop.refresh()
            harness.drainWorkerAndMain()
            assertNull("must respect 10 s bounded backoff", harness.supervisor.current)

            harness.advanceAndDrain(1_000)
            harness.loop.refresh()
            harness.drainWorkerAndMain()
            val third = checkNotNull(harness.supervisor.current)
            harness.loop.refresh()
            harness.drainWorkerAndMain()
            third.register()
            harness.drainWorkerAndMain()
            assertTrue(third.cellReady)
            assertTrue(harness.loop.gateway.routes().calls)
        } finally {
            harness.teardown()
        }
    }

    @Suppress("DEPRECATION")
    @Test fun gatewayLoopPreservesActiveCallAcrossWifiFlapHonorsManualStopAndProtectsLockedSms() {
        val wifi1 = addNetwork(
            netId = 501,
            infoType = ConnectivityManager.TYPE_WIFI,
            capabilities = caps(NetworkCapabilities.TRANSPORT_WIFI, NetworkCapabilities.NET_CAPABILITY_NOT_VPN),
            properties = linkProps("10.42.0.50" to 23),
            active = true,
        )
        // Start before the first unlock: calls work while SMS stays locked out of the encrypted journal.
        shadowOf(checkNotNull(app.getSystemService(UserManager::class.java))).setUserUnlocked(false)
        val harness = LoopHarness()
        try {
            val rt = harness.attachAndBringUp()
            assertEquals(0, harness.smsDisk.reads)

            // Active call in progress when Wi-Fi drops and switches to a new Wi-Fi network.
            harness.inActiveCall = true
            removeNetwork(wifi1)
            harness.loop.wifiCallback.onLost(wifi1)
            harness.loop.defaultCallback.onLost(wifi1)
            harness.advanceAndDrain(600)

            assertFalse("active call must not be dropped on transient Wi-Fi loss", rt.stopped)
            assertSame(rt, harness.supervisor.current)
            assertTrue(harness.inActiveCall)
            assertEquals(Routes.OFF, harness.loop.gateway.routes())
            assertNull(cm.boundNetworkForProcess)

            val wifi2 = addNetwork(
                netId = 502,
                infoType = ConnectivityManager.TYPE_WIFI,
                capabilities = caps(NetworkCapabilities.TRANSPORT_WIFI, NetworkCapabilities.NET_CAPABILITY_NOT_VPN),
                properties = linkProps("10.42.0.52" to 23),
                active = true,
            )
            harness.loop.wifiCallback.onAvailable(wifi2)
            harness.loop.defaultCallback.onAvailable(wifi2)
            harness.advanceAndDrain(600)
            assertFalse("active call must remain up when Wi-Fi returns", rt.stopped)
            assertEquals(wifi2, cm.boundNetworkForProcess)

            // Call ends -> idle recovery recycles SIP onto wifi2 before first unlock, SMS journal untouched.
            rt.endCall()
            harness.drainWorkerAndMain()
            assertTrue(rt.stopped)
            val recovered = checkNotNull(harness.supervisor.current)
            harness.loop.refresh()
            harness.drainWorkerAndMain()
            recovered.register()
            harness.drainWorkerAndMain()
            assertTrue(recovered.cellReady)
            assertTrue(harness.loop.gateway.routes().calls)
            assertFalse(harness.loop.gateway.routes().sms)
            assertEquals(0, harness.smsDisk.reads)

            // Manual stop (detaching RecoveryService) tears down voice and unbinds the process network.
            harness.inActiveCall = true
            harness.loop.detach(harness.service)
            harness.drainWorkerAndMain()
            assertTrue(recovered.stopped)
            assertNull(harness.supervisor.current)
            assertNull(cm.boundNetworkForProcess)
        } finally {
            harness.serviceController.destroy()
        }
    }

    @Suppress("DEPRECATION")
    @Test fun gatewayLoopTearsDownActiveCallOnRevocationAndRecoversAfterCellularServiceReturn() {
        addNetwork(
            netId = 601,
            infoType = ConnectivityManager.TYPE_WIFI,
            capabilities = caps(NetworkCapabilities.TRANSPORT_WIFI, NetworkCapabilities.NET_CAPABILITY_NOT_VPN),
            properties = linkProps("10.42.0.50" to 23),
            active = true,
        )
        val harness = LoopHarness()
        try {
            val first = harness.attachAndBringUp()

            // Idle cellular service loss pauses calling without altering pairing; service return restores it.
            val phone = checkNotNull(app.getSystemService(TelephonyManager::class.java))
            shadowOf(phone).setServiceState(ServiceState().apply { state = ServiceState.STATE_OUT_OF_SERVICE })
            harness.loop.refresh()
            harness.drainWorkerAndMain()
            assertTrue(first.stopped)
            assertNull(harness.supervisor.current)
            assertEquals(Saved.paired, harness.loop.gateway.local().saved)

            shadowOf(phone).setServiceState(ServiceState().apply { state = ServiceState.STATE_IN_SERVICE })
            harness.loop.refresh()
            harness.drainWorkerAndMain()
            val second = checkNotNull(harness.supervisor.current)
            harness.loop.refresh()
            harness.drainWorkerAndMain()
            second.register()
            harness.drainWorkerAndMain()
            assertTrue(second.cellReady)
            assertTrue(harness.loop.gateway.routes().calls)

            // Link revocation (401) must tear down even an active call and clear the pairing.
            harness.inActiveCall = true
            harness.revokeOnPoll = true
            harness.loop.refresh()
            harness.drainWorkerAndMain()
            assertTrue(second.stopped)
            assertNull(harness.supervisor.current)
            assertEquals(Saved.none, harness.loop.gateway.local().saved)
        } finally {
            harness.teardown()
        }
    }

    /**
     * After each check the call side's owner hears the confirmed pairing's SIM, also with calls off in
     * Link or Link out of reach, so a call that rings then is still told; a revoked pairing clears it.
     */
    @Test fun gatewayLoopTellsThePairedSimWhateverCallsDo() {
        addNetwork(
            netId = 641,
            infoType = ConnectivityManager.TYPE_WIFI,
            capabilities = caps(NetworkCapabilities.TRANSPORT_WIFI, NetworkCapabilities.NET_CAPABILITY_NOT_VPN),
            properties = linkProps("10.42.0.50" to 23),
            active = true,
        )
        val harness = LoopHarness()
        try {
            harness.attachAndBringUp()
            assertEquals(pair.subscription, harness.paired.last())
            // Calls off in the Link app: the call side stops, the paired SIM stays.
            harness.callsSwitch = false
            harness.loop.refresh()
            harness.drainWorkerAndMain()
            assertNull(harness.supervisor.current)
            assertEquals(pair.subscription, harness.paired.last())
            // Link out of reach: still paired.
            harness.linkUp = false
            harness.loop.refresh()
            harness.drainWorkerAndMain()
            assertEquals(pair.subscription, harness.paired.last())
            // Link ends the pairing: none.
            harness.linkUp = true
            harness.revokeOnPoll = true
            harness.loop.refresh()
            harness.drainWorkerAndMain()
            assertEquals(Saved.none, harness.loop.gateway.local().saved)
            assertNull(harness.paired.last())
        } finally {
            harness.teardown()
        }
    }

    /**
     * The paired SIM is told before each poll too, from local storage: the first one after a restart may
     * hang on Link, and a call on that SIM ending meanwhile is still checked against it.
     */
    @Test fun gatewayLoopTellsThePairedSimBeforeItsFirstPoll() {
        addNetwork(
            netId = 642,
            infoType = ConnectivityManager.TYPE_WIFI,
            capabilities = caps(NetworkCapabilities.TRANSPORT_WIFI, NetworkCapabilities.NET_CAPABILITY_NOT_VPN),
            properties = linkProps("10.42.0.50" to 23),
            active = true,
        )
        val harness = LoopHarness()
        val gate = CountDownLatch(1)
        harness.pollGate = gate
        try {
            harness.loop.attach(harness.service)
            shadowOf(Looper.getMainLooper()).idle()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (harness.paired.isEmpty() && System.nanoTime() < deadline) Thread.sleep(10)
            assertEquals("told while the poll still waits on Link", listOf<Int?>(pair.subscription), harness.paired.toList())
            assertEquals(0, harness.pollCount)
        } finally {
            gate.countDown()
            harness.teardown()
        }
    }

    /**
     * Battery care needs the root helper, which runs with the call side only. When Calls are turned
     * off, the loop checks care again at once, so the Pixel says "needs Calls on" without waiting
     * for care's next timed check.
     */
    @Test fun gatewayLoopChecksBatteryCareAtOnceWhenCallsStop() {
        addNetwork(
            netId = 651,
            infoType = ConnectivityManager.TYPE_WIFI,
            capabilities = caps(NetworkCapabilities.TRANSPORT_WIFI, NetworkCapabilities.NET_CAPABILITY_NOT_VPN),
            properties = linkProps("10.42.0.50" to 23),
            active = true,
        )
        val harness = LoopHarness()
        try {
            val rt = harness.attachAndBringUp()
            harness.care.check(force = true)
            assertEquals(CareState(Care.on, DEFAULT_CHARGE_LIMIT), harness.care.state)
            assertEquals(Levels(80, 75), harness.chargerLevels)

            // Calls off in the Link app: the next poll hard-stops voice, well within care's check interval.
            harness.callsSwitch = false
            harness.loop.refresh()
            harness.drainWorkerAndMain()
            assertTrue(rt.stopped)
            assertNull(harness.supervisor.current)
            assertEquals(CareState(Care.unavailable), harness.care.state)
        } finally {
            harness.teardown()
        }
    }

    /** Stay awake while plugged in, through the real loop: on power it holds; each battery broadcast and stop lets go. */
    @Test fun gatewayLoopKeepsThePixelAwakeOnlyOnPowerAndLetsGoWhenItStops() {
        addNetwork(
            netId = 701,
            infoType = ConnectivityManager.TYPE_WIFI,
            capabilities = caps(NetworkCapabilities.TRANSPORT_WIFI, NetworkCapabilities.NET_CAPABILITY_NOT_VPN),
            properties = linkProps("10.42.0.50" to 23),
            active = true,
        )
        fun battery(plugged: Boolean, deciC: Int = 310) = android.content.Intent(android.content.Intent.ACTION_BATTERY_CHANGED)
            .putExtra(android.os.BatteryManager.EXTRA_PRESENT, true)
            .putExtra(android.os.BatteryManager.EXTRA_PLUGGED, if (plugged) android.os.BatteryManager.BATTERY_PLUGGED_AC else 0)
            .putExtra(android.os.BatteryManager.EXTRA_STATUS, android.os.BatteryManager.BATTERY_STATUS_CHARGING)
            .putExtra(android.os.BatteryManager.EXTRA_LEVEL, 80)
            .putExtra(android.os.BatteryManager.EXTRA_SCALE, 100)
            .putExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, deciC)
        @Suppress("DEPRECATION") fun send(intent: android.content.Intent) = app.sendStickyBroadcast(intent)
        shadowOf(app).grantPermissions(Manifest.permission.WAKE_LOCK)
        send(battery(plugged = true))
        val harness = LoopHarness()
        harness.settings.write(RecoveryOptions(automatic = true, standby = true))
        try {
            val rt = harness.attachAndBringUp()
            val standby = harness.loop.standby
            assertEquals(StandbyState.awake, standby.state)
            val lock = checkNotNull(org.robolectric.shadows.ShadowPowerManager.getLatestWakeLock())
            assertTrue(lock.isHeld)

            // Unplugged: the battery broadcast lets go before the next check. Calls carry on.
            send(battery(plugged = false))
            harness.drainWorkerAndMain()
            assertEquals(StandbyState.unplugged, standby.state)
            assertFalse(lock.isHeld)
            assertFalse(rt.stopped)
            send(battery(plugged = true))
            harness.drainWorkerAndMain()
            assertTrue(lock.isHeld)

            // Too hot: let go until it cools below 42 °C.
            send(battery(plugged = true, deciC = 455))
            harness.drainWorkerAndMain()
            assertEquals(StandbyState.hot, standby.state)
            assertFalse(lock.isHeld)
            send(battery(plugged = true, deciC = 430))
            harness.drainWorkerAndMain()
            assertFalse(lock.isHeld)
            send(battery(plugged = true, deciC = 400))
            harness.drainWorkerAndMain()
            assertTrue(lock.isHeld)

            // The owner's switch, as the screen sends it: off lets go at once, before the save, and the call
            // runtime is never force-stopped. On holds after the next check.
            val screenField = GatewayLoop::class.java.getDeclaredField("screen").apply { isAccessible = true }
            val activity = org.robolectric.Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
            screenField.set(harness.loop, GatewayScreen(activity, object : Actions {
                override fun refresh() = Unit
                override fun submit(input: ByteArray, subscription: Int) = Unit
                override fun startOver() = Unit
                override fun forget(shown: Boolean?) = Unit
                override fun ask(ask: Ask) = Unit
                override fun openWifi() = Unit
                override fun openShizuku() = Unit
                override fun allowShizuku() = Unit
                override fun copy(report: String) = Unit
                override fun dismiss() = Unit
                override fun recovery(setting: RecoverySetting, enabled: Boolean) = Unit
                override fun moved() = Unit
            }))
            harness.loop.configure(RecoverySetting.standby, false)
            assertEquals(StandbyState.off, standby.state)
            assertFalse(lock.isHeld)
            // A battery broadcast before the save and the next check doesn't take it again.
            send(battery(plugged = true))
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(lock.isHeld)
            harness.drainWorkerAndMain()
            assertEquals(RecoveryOptions(automatic = true, standby = false), harness.settings.read())
            assertEquals(StandbyState.off, standby.state)
            assertFalse(lock.isHeld)
            assertFalse(rt.stopped)
            harness.loop.configure(RecoverySetting.standby, true)
            harness.drainWorkerAndMain()
            assertEquals(RecoveryOptions(automatic = true, standby = true), harness.settings.read())
            assertTrue(lock.isHeld)
            assertFalse(rt.stopped)
            assertSame(rt, harness.supervisor.current)
            screenField.set(harness.loop, null)
        } finally {
            harness.teardown()
        }
        // The loop stopped: nothing held, and a late broadcast takes nothing.
        assertEquals(StandbyState.off, harness.loop.standby.state)
        assertFalse(checkNotNull(org.robolectric.shadows.ShadowPowerManager.getLatestWakeLock()).isHeld)
        send(battery(plugged = true))
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(checkNotNull(org.robolectric.shadows.ShadowPowerManager.getLatestWakeLock()).isHeld)
        @Suppress("DEPRECATION") app.removeStickyBroadcast(battery(plugged = true))
    }

    /**
     * Item 8: the loop's checks and battery broadcasts feed the watch, so a minute on battery and
     * sustained heat raise a warning and clear again, with calls untouched. Which notice that gives
     * is in PowerWatchTest: here a text route still needs the owner, and that comes first.
     */
    @Test fun gatewayLoopWarnsAboutPowerAndHeatAndRecovers() {
        addNetwork(
            netId = 702,
            infoType = ConnectivityManager.TYPE_WIFI,
            capabilities = caps(NetworkCapabilities.TRANSPORT_WIFI, NetworkCapabilities.NET_CAPABILITY_NOT_VPN),
            properties = linkProps("10.42.0.50" to 23),
            active = true,
        )
        fun battery(plugged: Boolean, deciC: Int = 310) = android.content.Intent(android.content.Intent.ACTION_BATTERY_CHANGED)
            .putExtra(android.os.BatteryManager.EXTRA_PRESENT, true)
            .putExtra(android.os.BatteryManager.EXTRA_PLUGGED, if (plugged) android.os.BatteryManager.BATTERY_PLUGGED_AC else 0)
            .putExtra(android.os.BatteryManager.EXTRA_STATUS, if (plugged) android.os.BatteryManager.BATTERY_STATUS_CHARGING
                else android.os.BatteryManager.BATTERY_STATUS_DISCHARGING)
            .putExtra(android.os.BatteryManager.EXTRA_LEVEL, 80)
            .putExtra(android.os.BatteryManager.EXTRA_SCALE, 100)
            .putExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, deciC)
        @Suppress("DEPRECATION") fun send(intent: android.content.Intent) = app.sendStickyBroadcast(intent)
        send(battery(plugged = true))
        val harness = LoopHarness()
        fun alerts() = harness.rawEvidence.power.alerts
        try {
            val rt = harness.attachAndBringUp()
            assertEquals(emptySet<PowerAlert>(), alerts())
            assertTrue(harness.rawEvidence.power.last?.plugged == true)
            // Unplugged: nothing for the first minute, then the next check warns. Calls carry on.
            send(battery(plugged = false))
            harness.drainWorkerAndMain()
            harness.advanceAndDrain(30_000)
            assertEquals(emptySet<PowerAlert>(), alerts())
            harness.advanceAndDrain(35_000)
            assertEquals(setOf(PowerAlert.unplugged), alerts())
            assertFalse(rt.stopped)
            assertTrue(harness.loop.gateway.routes().calls)
            // Plugged in again: the battery broadcast clears it before the next check.
            send(battery(plugged = true))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(emptySet<PowerAlert>(), alerts())
            // Too hot for 5 minutes, then cool again.
            send(battery(plugged = true, deciC = 465))
            harness.drainWorkerAndMain()
            assertEquals(emptySet<PowerAlert>(), alerts())
            repeat(6) { harness.advanceAndDrain(60_000) }
            assertEquals(setOf(PowerAlert.hot), alerts())
            send(battery(plugged = true, deciC = 400))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(emptySet<PowerAlert>(), alerts())
            assertFalse(rt.stopped)
        } finally {
            harness.teardown()
            @Suppress("DEPRECATION") app.removeStickyBroadcast(battery(plugged = true, deciC = 400))
        }
    }

    /**
     * Link's remote control through the live loop: each command once, its outcome in the next report.
     * Restart and reconnect only when idle; reconnect only with the root helper and never while the
     * USB backup guard holds; logs to Link.
     */
    @Test fun linksCommandsRunOnceAndTheirOutcomesReachLink() {
        addNetwork(
            netId = 501,
            infoType = ConnectivityManager.TYPE_WIFI,
            capabilities = caps(
                NetworkCapabilities.TRANSPORT_WIFI,
                NetworkCapabilities.NET_CAPABILITY_NOT_VPN,
                NetworkCapabilities.NET_CAPABILITY_INTERNET,
                NetworkCapabilities.NET_CAPABILITY_VALIDATED,
            ),
            properties = linkProps("10.42.0.50" to 23),
            active = true,
        )
        val harness = LoopHarness()
        try {
            val first = harness.attachAndBringUp()
            harness.accepts = setOf(COMMAND_FIELD)
            fun check() {
                harness.loop.refresh()
                harness.drainWorkerAndMain()
                harness.drainRemote()
            }
            fun outcome(id: String) = harness.outcomes.lastOrNull { it.id == id }?.outcome

            // Restart while idle: done, and calls start again in this process, as after a failure.
            harness.command = Command("0f1e2d3c4b5a6978", CommandKind.restart)
            check()
            check()
            assertEquals(CommandOutcome.done, outcome("0f1e2d3c4b5a6978"))
            assertTrue(first.stopped)
            val second = checkNotNull(harness.supervisor.current)
            assertNotSame(first, second)
            // Link repeats it until the outcome arrives: it never runs twice, and once answered it goes no more.
            val sent = harness.outcomes.size
            check()
            assertEquals(sent, harness.outcomes.size)
            assertSame(second, harness.supervisor.current)

            // In a call: busy, and the call carries on.
            harness.inActiveCall = true
            harness.command = Command("1a2b3c4d5e6f7081", CommandKind.restart)
            check()
            assertEquals(CommandOutcome.busy, outcome("1a2b3c4d5e6f7081"))
            assertSame(second, harness.supervisor.current)
            assertFalse(second.stopped)
            harness.command = Command("2b3c4d5e6f708192", CommandKind.reconnect)
            check()
            assertEquals(CommandOutcome.busy, outcome("2b3c4d5e6f708192"))
            harness.inActiveCall = false

            // Reconnect: only with the root helper, which polls offer only while it runs.
            harness.command = Command("3c4d5e6f708192a3", CommandKind.reconnect)
            check()
            assertEquals(CommandOutcome.no_root, outcome("3c4d5e6f708192a3"))
            assertEquals(setOf(COMMAND_READ, MANAGEMENT), harness.rawEvidence.reads())
            harness.rooted = true
            harness.command = Command("4d5e6f708192a3b4", CommandKind.reconnect)
            check()
            check()
            assertEquals(CommandOutcome.done, outcome("4d5e6f708192a3b4"))
            assertEquals(1, harness.reconnects)
            assertEquals(setOf(COMMAND_READ, RECONNECT_READ, MANAGEMENT), harness.rawEvidence.reads())

            // A Whombat box runs on this Pixel's connection: its backup guard holds airplane mode back.
            assertNotNull(harness.usb.holdBackup(60_000))
            harness.command = Command("4e5f708192a3b4c5", CommandKind.reconnect)
            check()
            assertEquals(CommandOutcome.busy, outcome("4e5f708192a3b4c5"))
            assertEquals(1, harness.reconnects)
            harness.usb.releaseBackup()

            // One of the Whombat box's actions runs: Link's restart, reconnect and update check wait their turn.
            val whombat = checkNotNull(MaintenanceSlot.process.take(MaintenanceSlot.Holder.whombat))
            val running = harness.supervisor.current
            try {
                harness.command = Command("4e5f708192a3b4d6", CommandKind.restart)
                check()
                assertEquals(CommandOutcome.busy, outcome("4e5f708192a3b4d6"))
                harness.command = Command("4e5f708192a3b4e7", CommandKind.reconnect)
                check()
                assertEquals(CommandOutcome.busy, outcome("4e5f708192a3b4e7"))
                harness.command = Command("4e5f708192a3b4f8", CommandKind.check_update)
                check()
                assertEquals(CommandOutcome.busy, outcome("4e5f708192a3b4f8"))
                assertEquals(1, harness.reconnects)
                assertSame(running, harness.supervisor.current)
            } finally {
                MaintenanceSlot.process.release(whombat)
            }
            // Link's own reconnect holds the slot only while it runs.
            assertNull(MaintenanceSlot.process.holder())

            // Logs: the recent fixed-word lines, uploaded with the pairing's binding.
            harness.command = Command("5e6f708192a3b4c5", CommandKind.send_logs)
            check()
            check()
            assertEquals(CommandOutcome.done, outcome("5e6f708192a3b4c5"))
            val logs = harness.uploads.single()
            assertEquals(harness.store.read()?.claim?.binding, logs.binding)
            assertTrue(logs.lines.any { it.text == "command kind=send_logs" })
            assertTrue(logs.lines.all { logText(it.text) })

            // A test build can't be updated by Link.
            harness.command = Command("6f708192a3b4c5d6", CommandKind.check_update)
            check()
            check()
            assertEquals(CommandOutcome.unsupported, outcome("6f708192a3b4c5d6"))
        } finally {
            harness.teardown()
        }
    }
    /** Two labels during one exchange: each goes in an exchange of its own at once, never with the next regular one. */
    @Test fun gatewayLoopSendsEveryQueuedLabelAtOnce() {
        addNetwork(
            netId = 502,
            infoType = ConnectivityManager.TYPE_WIFI,
            capabilities = caps(
                NetworkCapabilities.TRANSPORT_WIFI,
                NetworkCapabilities.NET_CAPABILITY_NOT_VPN,
                NetworkCapabilities.NET_CAPABILITY_INTERNET,
                NetworkCapabilities.NET_CAPABILITY_VALIDATED,
            ),
            properties = linkProps("10.42.0.50" to 23),
            active = true,
        )
        val harness = LoopHarness()
        try {
            harness.attachAndBringUp()
            harness.accepts = setOf(SPAM_FIELD)
            val first = "3b2f6c1e-8d4a-4f7b-9c2e-5a1d0e6f7b8c"
            val second = "0f8e7d6c-5b4a-4392-8170-6f5e4d3c2b1a"
            harness.duringPoll = {
                harness.duringPoll = {}
                assertTrue(SpamLabels.reports.seen(RingingCall(901L, 0L) { first }))
                assertTrue(SpamLabels.reports.seen(RingingCall(902L, 0L) { second }))
            }
            val polls = harness.pollCount
            harness.loop.refresh()
            harness.drainWorkerAndMain()
            assertEquals(listOf(first, second), harness.labels)
            assertEquals(polls + 3, harness.pollCount)
            assertEquals(0, SpamLabels.reports.waiting())
            // Nothing more waits: the loop rests until its next regular check.
            harness.drainWorkerAndMain()
            assertEquals(polls + 3, harness.pollCount)
        } finally {
            SpamLabels.reports.clear()
            harness.teardown()
        }
    }
    /**
     * A regular exchange and the first queued label's both fail: the second label, already due,
     * still goes at once, not behind the first one's retry.
     */
    @Test fun gatewayLoopSendsADueLabelAfterAFailedExchange() {
        addNetwork(
            netId = 503,
            infoType = ConnectivityManager.TYPE_WIFI,
            capabilities = caps(
                NetworkCapabilities.TRANSPORT_WIFI,
                NetworkCapabilities.NET_CAPABILITY_NOT_VPN,
                NetworkCapabilities.NET_CAPABILITY_INTERNET,
                NetworkCapabilities.NET_CAPABILITY_VALIDATED,
            ),
            properties = linkProps("10.42.0.50" to 23),
            active = true,
        )
        val harness = LoopHarness()
        try {
            harness.attachAndBringUp()
            harness.accepts = setOf(SPAM_FIELD)
            val first = "3b2f6c1e-8d4a-4f7b-9c2e-5a1d0e6f7b8c"
            val second = "0f8e7d6c-5b4a-4392-8170-6f5e4d3c2b1a"
            harness.duringPoll = {
                harness.duringPoll = {}
                assertTrue(SpamLabels.reports.seen(RingingCall(911L, 0L) { first }))
                assertTrue(SpamLabels.reports.seen(RingingCall(912L, 0L) { second }))
                // Link goes away: this exchange's report fails, and so does the next one's.
                harness.linkUp = false
            }
            harness.loop.refresh()
            harness.drainWorkerAndMain()
            // Each label had its try; none waits for a try now.
            assertFalse(SpamLabels.reports.due())
            assertEquals(2, SpamLabels.reports.waiting())
            assertTrue(harness.labels.isEmpty())
            // Link is back: both go with their retries.
            harness.linkUp = true
            harness.advanceAndDrain(1_000)
            assertEquals(listOf(first, second), harness.labels)
            assertEquals(0, SpamLabels.reports.waiting())
        } finally {
            SpamLabels.reports.clear()
            harness.teardown()
        }
    }
    /**
     * A label's exchange fails and its retry is set; the call ends and a regular exchange drops the
     * label. When the retry's time comes, nothing is due: no extra exchange.
     */
    @Test fun gatewayLoopSkipsARetryWhoseLabelWasDropped() {
        addNetwork(
            netId = 504,
            infoType = ConnectivityManager.TYPE_WIFI,
            capabilities = caps(
                NetworkCapabilities.TRANSPORT_WIFI,
                NetworkCapabilities.NET_CAPABILITY_NOT_VPN,
                NetworkCapabilities.NET_CAPABILITY_INTERNET,
                NetworkCapabilities.NET_CAPABILITY_VALIDATED,
            ),
            properties = linkProps("10.42.0.50" to 23),
            active = true,
        )
        val harness = LoopHarness()
        try {
            val existing = harness.attachAndBringUp()
            harness.inActiveCall = true
            harness.accepts = setOf(SPAM_FIELD)
            var onPixel = true
            harness.linkUp = false
            assertTrue(SpamLabels.reports.seen(RingingCall(934L, 0L, onPixel = { onPixel }) { "3b2f6c1e-8d4a-4f7b-9c2e-5a1d0e6f7b8c" }))
            harness.drainWorkerAndMain()
            assertEquals(1, SpamLabels.reports.waiting())
            // The call ends; Link is back and a regular exchange drops its label before the retry.
            onPixel = false
            harness.linkUp = true
            harness.loop.refresh()
            harness.drainWorkerAndMain()
            assertEquals(0, SpamLabels.reports.waiting())
            assertTrue(harness.labels.isEmpty())
            val polls = harness.pollCount
            harness.inActiveCall = false
            assertTrue(harness.loop.gateway.stillAdmitted(existing.session))
            harness.advanceAndDrain(1_000)
            assertEquals(polls, harness.pollCount)
            // No exchange came between: a new call may still be taken.
            assertTrue(harness.loop.gateway.stillAdmitted(existing.session))
        } finally {
            SpamLabels.reports.clear()
            harness.teardown()
        }
    }
}
