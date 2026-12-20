package nl.digitalpals.link.sip

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nl.digitalpals.link.domain.AudioRoute
import nl.digitalpals.link.domain.RouteType
import nl.digitalpals.link.domain.VoiceBoost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies [LinphoneSipEngine]'s Core lifecycle and Link account invariants,
 * modelling liblinphone 5.5.47's behaviour across stop()/start() restarts.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LinphoneSipEngineTest {
    private val baseConfig = SipConfig(
        host = "10.42.0.66",
        port = 5060,
        username = "dev-26e5de36f1e04e7794d86ed363f3a322",
        password = "pw",
        realm = "link",
        transports = listOf("tcp", "udp"),
    )

    private class FakeScheduler : SipScheduler {
        val pending = mutableListOf<Pair<Runnable, Long>>()
        override fun runOnMain(block: () -> Unit) = block()
        override fun postDelayed(runnable: Runnable, delayMs: Long) {
            pending += runnable to delayMs
        }
        override fun cancel(runnable: Runnable) {
            pending.removeAll { it.first === runnable }
        }
        fun runAllDelayed() {
            val copy = pending.toList()
            pending.clear()
            copy.forEach { it.first.run() }
        }
    }

    private object NoopLogger : SipLogger {
        override fun i(tag: String, msg: String) = Unit
        override fun w(tag: String, msg: String) = Unit
    }

    private data class FakeAccount(
        val id: Int,
        val generation: Int,
        val config: SipConfig,
        val transport: String,
    ) : SipAccount

    private class FakeCall(
        val callId: String,
        val account: FakeAccount,
        val transport: String,
        /** The core's [FakeCore.audio]: speaker mutes and playback gains in the order they came. */
        val audio: MutableList<String> = mutableListOf(),
    ) : SipCall {
        var terminated = false
        var micMuted = false
        var spkMuted = false
        /** What `Call.playVolume` reads: Linphone's incoming level, before its gain. */
        var level = MsVolumeModel.MS_VOLUME_DB_LOWEST
        val dtmf = mutableListOf<Char>()
        override fun terminate() { terminated = true }
        override fun setMuted(muted: Boolean) { micMuted = muted }
        override fun setSpeakerMuted(muted: Boolean) {
            spkMuted = muted
            audio += "speakerMuted($muted)"
        }
        override fun sendDtmf(digit: Char) { dtmf += digit }
        override fun incomingLevel(): Float = level
    }

    private data class RecordedInvite(
        val account: FakeAccount,
        val config: SipConfig,
        val extension: String,
        val transport: String,
        val callId: String,
        val ipv6EnabledAtInvite: Boolean,
    )

    /**
     * Simulates liblinphone 5.5.47's real lifecycle:
     * - stop() transitions to OFF and releases accounts.
     * - start() from OFF re-initialises the C++ core (new generation), reverting
     *   in-memory IPv6 to true and clearing accounts/authInfos.
     * - Old FakeAccount instances from an earlier generation are detached, so
     *   binding them to CallParams fails (weak_ptr expires).
     */
    private class FakeCore(private val callbacks: SipCoreCallbacks) : SipCore {
        enum class State { READY, ON, OFF }

        var state = State.READY
        var generation = 1
        var ipv6Enabled = true
        var startShouldSucceed = true
        var failConfigureAccount = false
        var forceInvalidAccount = false
        var forceUnboundOnInvite = false

        var nextAccountId = 1
        val accounts = mutableListOf<FakeAccount>()
        var defaultAccount: FakeAccount? = null
        val authInfos = mutableListOf<Pair<String, String>>()
        val invites = mutableListOf<RecordedInvite>()
        val events = mutableListOf<String>()
        var registerEnabled = false
        /** `Core.playbackGainDb` as the engine set it, in Linphone's units. */
        val playbackGains = mutableListOf<Float>()
        val audio = mutableListOf<String>()
        var lastCall: FakeCall? = null

        override val isStarted: Boolean get() = state == State.ON

        override fun start(): Boolean {
            events += "start(from=$state)"
            if (!startShouldSucceed) return false
            if (state == State.OFF) {
                // Re-init from Off: new C++ Core generation, IPv6 reverts, in-memory accounts/auth wiped.
                generation++
                ipv6Enabled = true
                accounts.clear()
                defaultAccount = null
                authInfos.clear()
            }
            state = State.ON
            return true
        }

        override fun stop() {
            events += "stop"
            state = State.OFF
            accounts.clear()
            defaultAccount = null
            registerEnabled = false
        }

        override fun applyRuntimeSettings() {
            events += "applyRuntimeSettings(state=$state)"
            ipv6Enabled = false
        }

        override fun clearAccountsAndAuth() {
            events += "clearAccountsAndAuth(state=$state)"
            accounts.clear()
            defaultAccount = null
            authInfos.clear()
        }

        override fun configureAccount(config: SipConfig, transport: String): SipAccount? {
            events += "configureAccount(state=$state,user=${config.username},transport=$transport)"
            if (failConfigureAccount) return null
            check(state == State.ON) { "account must only be configured while Core is On" }
            authInfos += config.username to config.realm
            val acc = FakeAccount(nextAccountId++, generation, config, transport)
            accounts += acc
            defaultAccount = acc
            return acc
        }

        override fun hasValidAccount(account: SipAccount, config: SipConfig, transport: String): Boolean {
            if (forceInvalidAccount) return false
            if (state != State.ON || ipv6Enabled) return false
            val fake = account as? FakeAccount ?: return false
            if (fake.generation != generation) return false
            if (fake !in accounts || defaultAccount != fake) return false
            if (fake.config.username != config.username || !fake.config.host.equals(config.host, ignoreCase = true)) return false
            if (fake.config.port != config.port || fake.transport != transport) return false
            return authInfos.any { it.first == config.username && it.second == config.realm }
        }

        override fun invite(account: SipAccount, config: SipConfig, extension: String, transport: String, callId: String): InviteResult {
            val fake = account as? FakeAccount ?: return InviteResult.Failed("missing sip account")
            if (forceUnboundOnInvite || fake.generation != generation || fake !in accounts) {
                return InviteResult.Failed("account not bound to call")
            }
            invites += RecordedInvite(fake, config, extension, transport, callId, ipv6Enabled)
            events += "invite(user=${fake.config.username},transport=$transport,gen=${fake.generation})"
            return InviteResult.Placed(FakeCall(callId, fake, transport, audio).also { lastCall = it })
        }

        override fun setRegisterEnabled(account: SipAccount, enabled: Boolean): Boolean {
            val fake = account as? FakeAccount ?: return false
            if (fake.generation != generation || fake !in accounts) return false
            registerEnabled = enabled
            events += "register($enabled)"
            return true
        }

        /** The outputs Linphone offers, and the one the call plays through. */
        var routes = emptyList<AudioRoute>()
        var currentRouteId: String? = null

        override fun audioRoutes(currentCall: SipCall?): Pair<List<AudioRoute>, AudioRoute?> =
            routes to routes.firstOrNull { it.id == currentRouteId }
        override fun selectRoute(call: SipCall, routeId: String) {
            currentRouteId = routeId
            audio += "route($routeId)"
        }
        override fun preferBluetooth(call: SipCall) = Unit
        override fun setPlaybackGainDb(linphoneDb: Float) {
            playbackGains += linphoneDb
            audio += "playbackGain($linphoneDb)"
        }

        fun emitCall(call: FakeCall, event: SipCallEvent) = callbacks.onCallStateChanged(call, event)
        fun emitDevicesChanged() = callbacks.onAudioDevicesChanged()
        fun emitRegistration(event: SipRegistrationEvent) = callbacks.onRegistrationStateChanged(event)
    }

    private class Rig {
        val scheduler = FakeScheduler()
        var nowMs = 1_000_000L
        lateinit var core: FakeCore
        var createdCores = 0
        val engine = LinphoneSipEngine(
            driver = object : SipDriver {
                override fun createCore(callbacks: SipCoreCallbacks): SipCore {
                    createdCores++
                    return FakeCore(callbacks).also { core = it }
                }
            },
            scheduler = scheduler,
            dispatcher = Dispatchers.Unconfined,
            clock = { nowMs },
            log = NoopLogger,
        )
    }

    @Test
    fun reconfiguresAccountAndRuntimeSettingsAfterIdleStopAndRestart() {
        val r = Rig()
        var lastPlaced: FakeCall? = null
        val engine = LinphoneSipEngine(
            driver = object : SipDriver {
                override fun createCore(callbacks: SipCoreCallbacks): SipCore {
                    r.createdCores++
                    val fake = FakeCore(callbacks).also { r.core = it }
                    return object : SipCore by fake {
                        override fun invite(
                            account: SipAccount,
                            config: SipConfig,
                            extension: String,
                            transport: String,
                            callId: String,
                        ): InviteResult {
                            val res = fake.invite(account, config, extension, transport, callId)
                            if (res is InviteResult.Placed) lastPlaced = res.call as FakeCall
                            return res
                        }
                    }
                }
            },
            scheduler = r.scheduler,
            dispatcher = Dispatchers.Unconfined,
            clock = { r.nowMs },
            log = NoopLogger,
        )

        // Call 1 (cold start) places, connects, and finishes.
        engine.join(baseConfig, "attach1111", "call-1", r.nowMs + 15_000)
        val call1 = lastPlaced!!
        assertEquals(baseConfig.username, r.core.invites[0].account.config.username)
        assertFalse(r.core.invites[0].ipv6EnabledAtInvite)
        r.core.emitCall(call1, SipCallEvent.Connected("G722", streamsRunning = true))
        assertEquals(SipLegState.CONNECTED, engine.leg.value?.state)
        r.core.emitCall(call1, SipCallEvent.End())
        r.core.emitCall(call1, SipCallEvent.Released)

        // Idle stop runs core.stop(), transitioning core to OFF.
        r.scheduler.runAllDelayed()
        assertEquals(FakeCore.State.OFF, r.core.state)
        assertTrue(r.core.accounts.isEmpty())

        // Call 2 (e.g. answered inbound or outbound after idle stop) MUST start core first,
        // re-disable IPv6, create a fresh Link account in the new generation, and invite with it.
        engine.join(baseConfig, "attach2222", "call-2", r.nowMs + 10_000)
        assertEquals(2, r.core.invites.size)
        val invite1 = r.core.invites[0]
        val invite2 = r.core.invites[1]
        assertNotEquals(invite1.account.generation, invite2.account.generation)
        assertEquals(r.core.generation, invite2.account.generation)
        assertEquals(baseConfig.username, invite2.account.config.username)
        assertEquals(baseConfig.host, invite2.account.config.host)
        assertFalse(invite2.ipv6EnabledAtInvite)
        assertEquals(SipLegState.DIALING, engine.leg.value?.state)
        assertEquals(invite2.account, r.core.defaultAccount)
    }

    @Test
    fun joinCancelsInFlightAccountCheckAndTerminatesStaleCall() = runTest {
        val r = Rig()
        var lastPlaced: FakeCall? = null
        val engine = LinphoneSipEngine(
            driver = object : SipDriver {
                override fun createCore(callbacks: SipCoreCallbacks): SipCore {
                    val fake = FakeCore(callbacks).also { r.core = it }
                    return object : SipCore by fake {
                        override fun invite(
                            account: SipAccount,
                            config: SipConfig,
                            extension: String,
                            transport: String,
                            callId: String,
                        ): InviteResult {
                            val res = fake.invite(account, config, extension, transport, callId)
                            if (res is InviteResult.Placed) lastPlaced = res.call as FakeCall
                            return res
                        }
                    }
                }
            },
            scheduler = r.scheduler,
            dispatcher = Dispatchers.Unconfined,
            clock = { r.nowMs },
            log = NoopLogger,
        )

        val check = async { engine.checkAccount(baseConfig) }
        runCurrent()
        assertTrue(r.core.registerEnabled)

        // Incoming/outbound join arrives while account check is still waiting.
        engine.join(baseConfig, "attachc1", "call-1", r.nowMs + 15_000)
        assertFalse(check.await())
        val firstCall = lastPlaced!!
        assertEquals(1, r.core.invites.size)

        // A second join before the first call releases terminates the stale call cleanly.
        engine.join(baseConfig, "attachc2", "call-2", r.nowMs + 15_000)
        assertTrue(firstCall.terminated)
        assertEquals(2, r.core.invites.size)
    }

    @Test
    fun checkAccountFollowedByStopAndCallUsesFreshLinkAccount() = runTest {
        val r = Rig()
        val deferred = async { r.engine.checkAccount(baseConfig) }
        runCurrent()
        assertTrue(r.core.registerEnabled)
        r.core.emitRegistration(SipRegistrationEvent.OK)
        assertTrue(deferred.await())
        assertFalse(r.core.registerEnabled)

        // Idle timer stops the core after checkAccount.
        r.scheduler.runAllDelayed()
        assertEquals(FakeCore.State.OFF, r.core.state)

        // Subsequent call must start, re-apply settings, and bind a fresh Link account.
        r.engine.join(baseConfig, "attach3333", "call-after-check", r.nowMs + 15_000)
        assertEquals(1, r.core.invites.size)
        assertEquals(r.core.generation, r.core.invites.single().account.generation)
        assertEquals(baseConfig.username, r.core.invites.single().account.config.username)
        assertFalse(r.core.invites.single().ipv6EnabledAtInvite)
    }

    @Test
    fun refusesToInviteWhenAccountCannotBeConfiguredAndFailsVisibly() {
        val r = Rig()
        // Pre-create core via a check or driver hook where configureAccount fails.
        val engine = LinphoneSipEngine(
            driver = object : SipDriver {
                override fun createCore(callbacks: SipCoreCallbacks): SipCore =
                    FakeCore(callbacks).apply { failConfigureAccount = true }.also { r.core = it }
            },
            scheduler = r.scheduler,
            dispatcher = Dispatchers.Unconfined,
            clock = { r.nowMs },
            log = NoopLogger,
        )

        engine.join(baseConfig, "attach4444", "call-fail", r.nowMs + 15_000)
        assertTrue(r.core.invites.isEmpty())
        assertEquals(SipLegState.FAILED, engine.leg.value?.state)
        assertEquals("sip account not configured", engine.leg.value?.failure)
    }

    @Test
    fun refusesToInviteWhenAccountValidationFails() {
        val r = Rig()
        val engine = LinphoneSipEngine(
            driver = object : SipDriver {
                override fun createCore(callbacks: SipCoreCallbacks): SipCore =
                    FakeCore(callbacks).apply { forceInvalidAccount = true }.also { r.core = it }
            },
            scheduler = r.scheduler,
            dispatcher = Dispatchers.Unconfined,
            clock = { r.nowMs },
            log = NoopLogger,
        )

        engine.join(baseConfig, "attach5555", "call-invalid-acc", r.nowMs + 15_000)
        assertTrue(r.core.invites.isEmpty())
        assertEquals(SipLegState.FAILED, engine.leg.value?.state)
        assertEquals("sip account not configured", engine.leg.value?.failure)
    }

    @Test
    fun failsVisiblyIfAccountNotBoundToCallParams() {
        val r = Rig()
        val engine = LinphoneSipEngine(
            driver = object : SipDriver {
                override fun createCore(callbacks: SipCoreCallbacks): SipCore =
                    FakeCore(callbacks).apply { forceUnboundOnInvite = true }.also { r.core = it }
            },
            scheduler = r.scheduler,
            dispatcher = Dispatchers.Unconfined,
            clock = { r.nowMs },
            log = NoopLogger,
        )

        engine.join(baseConfig, "attach6666", "call-unbound", r.nowMs + 15_000)
        assertTrue(r.core.invites.isEmpty())
        assertEquals(SipLegState.FAILED, engine.leg.value?.state)
        assertEquals("account not bound to call", engine.leg.value?.failure)
    }

    @Test
    fun refusesToInviteWhenSipConfigIsIncomplete() {
        val badConfigs = listOf(
            baseConfig.copy(host = "") to "missing sip host",
            baseConfig.copy(port = 0) to "invalid sip port",
            baseConfig.copy(port = 70000) to "invalid sip port",
            baseConfig.copy(username = "  ") to "missing sip username",
            baseConfig.copy(password = "") to "missing sip password",
            baseConfig.copy(realm = "") to "missing sip realm",
        )
        for ((bad, expected) in badConfigs) {
            val r = Rig()
            r.engine.join(bad, "attach7777", "call-bad", r.nowMs + 15_000)
            assertEquals(0, r.createdCores)
            assertEquals(SipLegState.FAILED, r.engine.leg.value?.state)
            assertEquals(expected, r.engine.leg.value?.failure)
        }
    }

    @Test
    fun refusesToInviteWhenCoreFailsToStart() {
        val r = Rig()
        val engine = LinphoneSipEngine(
            driver = object : SipDriver {
                override fun createCore(callbacks: SipCoreCallbacks): SipCore =
                    FakeCore(callbacks).apply { startShouldSucceed = false }.also { r.core = it }
            },
            scheduler = r.scheduler,
            dispatcher = Dispatchers.Unconfined,
            clock = { r.nowMs },
            log = NoopLogger,
        )

        engine.join(baseConfig, "attach8888", "call-nostart", r.nowMs + 15_000)
        assertTrue(r.core.invites.isEmpty())
        assertEquals(SipLegState.FAILED, engine.leg.value?.state)
        assertEquals("sip core did not start", engine.leg.value?.failure)
    }

    @Test
    fun udpFallbackUpdatesAccountTransportBeforeInviting() {
        val r = Rig()
        var lastPlaced: FakeCall? = null
        val engine = LinphoneSipEngine(
            driver = object : SipDriver {
                override fun createCore(callbacks: SipCoreCallbacks): SipCore {
                    val fake = FakeCore(callbacks).also { r.core = it }
                    return object : SipCore by fake {
                        override fun invite(
                            account: SipAccount,
                            config: SipConfig,
                            extension: String,
                            transport: String,
                            callId: String,
                        ): InviteResult {
                            val res = fake.invite(account, config, extension, transport, callId)
                            if (res is InviteResult.Placed) lastPlaced = res.call as FakeCall
                            return res
                        }
                    }
                }
            },
            scheduler = r.scheduler,
            dispatcher = Dispatchers.Unconfined,
            clock = { r.nowMs },
            log = NoopLogger,
        )

        engine.join(baseConfig, "attach9999", "call-fallback", r.nowMs + 15_000)
        assertEquals(1, r.core.invites.size)
        assertEquals("tcp", r.core.invites[0].transport)
        assertEquals("tcp", r.core.invites[0].account.transport)

        r.core.emitCall(lastPlaced!!, SipCallEvent.Error("IOError", transportProblem = true))
        assertEquals(2, r.core.invites.size)
        assertEquals("udp", r.core.invites[1].transport)
        assertEquals("udp", r.core.invites[1].account.transport)
        assertEquals(baseConfig.username, r.core.invites[1].account.config.username)
    }

    @Test
    fun rebuildsAccountWhenCredentialsChangeWithoutStop() {
        val r = Rig()
        r.engine.join(baseConfig, "attachaaaa", "call-old", r.nowMs + 15_000)
        assertEquals(baseConfig.username, r.core.invites[0].account.config.username)

        val rotated = baseConfig.copy(username = "dev-new-device", password = "pw2")
        r.engine.join(rotated, "attachbbbb", "call-new", r.nowMs + 15_000)
        assertEquals(2, r.core.invites.size)
        assertEquals("dev-new-device", r.core.invites[1].account.config.username)
        assertEquals(1, r.core.accounts.size)
    }

    @Test
    fun normalizesTransportsAndMatchesHosts() {
        assertEquals(listOf("tcp", "udp"), LinphoneSipEngine.normalizeTransports(listOf("TCP", "udp", "tcp")))
        assertEquals(listOf("udp"), LinphoneSipEngine.normalizeTransports(listOf("tls", "UDP")))
        assertEquals(listOf("tcp", "udp"), LinphoneSipEngine.normalizeTransports(emptyList()))
        assertTrue(LinphoneSipEngine.hostMatches("10.42.0.66", "10.42.0.66"))
        assertTrue(LinphoneSipEngine.hostMatches("Link.Example.com", "link.example.com"))
        assertFalse(LinphoneSipEngine.hostMatches(null, "10.42.0.66"))
    }

    @Test
    fun appliesMicAndSpeakerMuteImmediatelyAndResetsOnNewCall() {
        val r = Rig()
        var currentCall: FakeCall? = null
        val engine = LinphoneSipEngine(
            driver = object : SipDriver {
                override fun createCore(callbacks: SipCoreCallbacks): SipCore {
                    val fake = FakeCore(callbacks).also { r.core = it }
                    return object : SipCore by fake {
                        override fun invite(
                            account: SipAccount,
                            config: SipConfig,
                            extension: String,
                            transport: String,
                            callId: String,
                        ): InviteResult {
                            val res = fake.invite(account, config, extension, transport, callId)
                            if (res is InviteResult.Placed) currentCall = res.call as FakeCall
                            return res
                        }
                    }
                }
            },
            scheduler = r.scheduler,
            dispatcher = Dispatchers.Unconfined,
            clock = { r.nowMs },
            log = NoopLogger,
        )

        engine.join(baseConfig, "attach1111", "call-1", r.nowMs + 15_000)
        val first = currentCall!!
        engine.setMuted(true)
        engine.setSpeakerMuted(true)
        assertTrue(first.micMuted)
        assertTrue(first.spkMuted)
        assertEquals(true, engine.leg.value?.muted)

        // Re-applied when media connects, then cleared on unmute.
        r.core.emitCall(first, SipCallEvent.Connected(codec = "G722", streamsRunning = true))
        assertTrue(first.micMuted)
        assertTrue(first.spkMuted)
        assertEquals(true, engine.leg.value?.muted)

        engine.setSpeakerMuted(false)
        engine.setMuted(false)
        assertFalse(first.micMuted)
        assertFalse(first.spkMuted)
        assertEquals(false, engine.leg.value?.muted)

        // Ending while muted does not leak mute into the next call.
        engine.setMuted(true)
        engine.setSpeakerMuted(true)
        r.core.emitCall(first, SipCallEvent.Released)
        engine.join(baseConfig, "attach2222", "call-2", r.nowMs + 15_000)
        val second = currentCall!!
        assertFalse(second.micMuted)
        assertFalse(second.spkMuted)
        assertEquals(false, engine.leg.value?.muted)
    }

    // ---- Louder: extra gain on the other person's voice -----------------------------------------

    /** `Call.playVolume` values: about -43 dBFS (room for the full boost) and about -11 dBFS (none). */
    private val quiet = -20f
    private val loud = -4f

    private fun Rig.connected(routes: List<AudioRoute> = emptyList()): FakeCall {
        engine.join(baseConfig, "attach1111", "call-1", nowMs + 15_000)
        // The core exists from the join on: its outputs, the first of them in use, before the call connects.
        core.routes = routes
        core.currentRouteId = routes.firstOrNull()?.id
        val call = core.lastCall!!
        core.emitCall(call, SipCallEvent.Connected(codec = "opus", streamsRunning = true))
        return call
    }

    private fun Rig.guardReads(): Boolean = scheduler.pending.any { it.second == LouderVoice.POLL_MS }

    /** [n] of the guard's readings, [LouderVoice.POLL_MS] apart. */
    private fun Rig.ticks(n: Int) = repeat(n) {
        nowMs += LouderVoice.POLL_MS
        scheduler.runAllDelayed()
    }

    @Test
    fun louderSetsLinphonesPlaybackGainForThisCallOnly() {
        val r = Rig()
        val call = r.connected()
        call.level = quiet
        r.engine.setBoost(VoiceBoost.LOW)
        // A real +0.5 dB at once (0.25 in Linphone's units: its MSVolume applies 10^(dB/10)), then
        // half a decibel per reading up to a real +3 dB, 1.5 there.
        assertEquals(listOf(0.25f), r.core.playbackGains)
        r.ticks(6)
        assertEquals(listOf(0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f), r.core.playbackGains)
        assertEquals(VoiceBoost.LOW, r.engine.leg.value?.boost)
        assertTrue("the guard reads the level", r.guardReads())

        // Loud: back to 0 dB at the next reading.
        call.level = loud
        r.ticks(1)
        assertEquals(0f, r.core.playbackGains.last())
        assertTrue(r.guardReads())

        // Off: no more readings and nothing more to set.
        r.engine.setBoost(VoiceBoost.OFF)
        assertFalse(r.guardReads())
        assertEquals(VoiceBoost.OFF, r.engine.leg.value?.boost)
        assertEquals(7, r.core.playbackGains.size)

        // On again once the loud part is long past, then the call ends: 0 dB at once for the next call.
        call.level = quiet
        r.nowMs += 5_000
        r.engine.setBoost(VoiceBoost.LOW)
        r.ticks(2)
        assertEquals(listOf(0.25f, 0.5f, 0.75f), r.core.playbackGains.takeLast(3))
        r.core.emitCall(call, SipCallEvent.End())
        assertEquals(0f, r.core.playbackGains.last())
        assertFalse(r.guardReads())
        r.core.emitCall(call, SipCallEvent.Released)
        r.engine.join(baseConfig, "attach2222", "call-2", r.nowMs + 15_000)
        assertEquals(VoiceBoost.OFF, r.engine.leg.value?.boost)
        assertEquals(11, r.core.playbackGains.size)

        // Neither the microphone nor the speaker mute was touched.
        assertFalse(call.micMuted)
        assertFalse(call.spkMuted)
        assertTrue(r.core.audio.all { it.startsWith("playbackGain(") })
    }

    @Test
    fun rockerStepsMoveTheGainInSmallStepsAndOffFadesToUnity() {
        val r = Rig()
        r.connected().level = quiet
        fun phase(limit: VoiceBoost, readings: Int, endsAt: Float) {
            r.engine.setBoost(limit)
            assertEquals(limit, r.engine.leg.value?.boost)
            r.ticks(readings)
            assertEquals("$limit", endsAt, r.core.playbackGains.last(), 0f)
        }
        phase(VoiceBoost.LOW, 6, 1.5f)
        phase(VoiceBoost.HIGH, 6, 3f)
        phase(VoiceBoost.LOW, 3, 1.5f)
        phase(VoiceBoost.OFF, 2, 0f)
        assertFalse("faded out: the readings stop", r.guardReads())
        val steps = r.core.playbackGains.zipWithNext { a, b -> b - a }
        // Linphone's units are half the real decibels: up 0.5 dB, down 1 dB at most per reading.
        assertTrue("${r.core.playbackGains}", steps.all { it in -0.5f..0.25f && it != 0f })
    }

    @Test
    fun louderTurnedOnWhileTheOtherPersonIsLoudStartsAtZero() {
        val r = Rig()
        val call = r.connected()
        call.level = loud
        r.engine.setBoost(VoiceBoost.LOW)
        r.ticks(10)
        assertTrue("held at 0 dB: nothing to set", r.core.playbackGains.isEmpty())
        assertEquals(VoiceBoost.LOW, r.engine.leg.value?.boost)
        assertTrue(r.guardReads())
    }

    @Test
    fun louderAddsNothingUntilLinphoneHasALevel() {
        val r = Rig()
        val call = r.connected()
        // Linphone's lowest value: no audio through its filter yet.
        r.engine.setBoost(VoiceBoost.HIGH)
        r.ticks(10)
        assertTrue(r.core.playbackGains.isEmpty())
        assertTrue(r.guardReads())
        call.level = quiet
        r.ticks(1)
        assertEquals(listOf(0.25f), r.core.playbackGains)
    }

    @Test
    fun withLouderOffLinphonesGainIsNeverTouched() {
        val r = Rig()
        val call = r.connected(listOf(earpiece, speaker))
        call.level = quiet
        r.engine.setBoost(VoiceBoost.OFF)
        r.engine.selectRoute(speaker.id)
        r.scheduler.runAllDelayed()
        r.core.emitCall(call, SipCallEvent.End())
        r.core.emitCall(call, SipCallEvent.Released)
        assertTrue(r.core.playbackGains.isEmpty())
        assertFalse(r.guardReads())
        assertFalse(call.micMuted)
        assertFalse(call.spkMuted)
    }

    @Test
    fun louderWithoutACallDoesNothing() {
        val r = Rig()
        r.engine.setBoost(VoiceBoost.LOW)
        assertTrue(r.scheduler.pending.isEmpty())
        assertEquals(null, r.engine.leg.value)
        r.engine.join(baseConfig, "attach1111", "call-1", r.nowMs + 15_000)
        assertEquals(VoiceBoost.OFF, r.engine.leg.value?.boost)
        assertTrue(r.core.playbackGains.isEmpty())
    }

    private val earpiece = AudioRoute("earpiece-1", RouteType.EARPIECE, "Earpiece")
    private val speaker = AudioRoute("speaker-1", RouteType.SPEAKER, "Speaker")
    private val buds = AudioRoute("bt-1", RouteType.BLUETOOTH, "Earbuds")

    @Test
    fun aNewOutputStartsWithoutTheBoostAndFadesItBackIn() {
        val r = Rig()
        val call = r.connected(listOf(earpiece, speaker))
        call.level = quiet
        r.engine.setBoost(VoiceBoost.HIGH)
        r.ticks(12)
        assertEquals(3f, r.core.playbackGains.last())

        // The person picks the speaker: the boost goes first, then the switch.
        r.core.audio.clear()
        r.engine.selectRoute(speaker.id)
        assertEquals(listOf("playbackGain(0.0)", "route(${speaker.id})"), r.core.audio)
        assertEquals(RouteType.SPEAKER, r.engine.leg.value?.route?.type)
        // Nothing while the new output settles, then the fade-in again.
        r.ticks((LouderVoice.ROUTE_SETTLE_MS / LouderVoice.POLL_MS).toInt() - 1)
        assertEquals(listOf("playbackGain(0.0)", "route(${speaker.id})"), r.core.audio)
        r.ticks(13)
        assertEquals(3f, r.core.playbackGains.last())
        assertTrue(r.core.playbackGains.takeLast(13).zipWithNext { a, b -> b - a }.all { it in 0f..0.25f })
        assertEquals("the person's limit stays", VoiceBoost.HIGH, r.engine.leg.value?.boost)

        // Earbuds connect and Linphone moves the call to them by itself: the same.
        r.core.routes = listOf(earpiece, speaker, buds)
        r.core.currentRouteId = buds.id
        r.core.emitDevicesChanged()
        assertEquals(0f, r.core.playbackGains.last())
        assertEquals(RouteType.BLUETOOTH, r.engine.leg.value?.route?.type)
        // The list changing without a new output takes nothing away.
        r.ticks(40)
        val back = r.core.playbackGains.size
        r.core.routes = listOf(earpiece, speaker, buds, AudioRoute("usb-1", RouteType.WIRED, "Headset"))
        r.core.emitDevicesChanged()
        assertEquals(back, r.core.playbackGains.size)
    }

    @Test
    fun louderWaitsWhileTheSpeakerIsMutedForASimCall() {
        val r = Rig()
        val call = r.connected()
        call.level = quiet
        r.engine.setSpeakerMuted(true)
        // Linphone's playback gain would undo the speaker mute: it waits.
        r.engine.setBoost(VoiceBoost.LOW)
        r.ticks(10)
        assertTrue(r.core.playbackGains.isEmpty())
        assertEquals(VoiceBoost.LOW, r.engine.leg.value?.boost)
        r.engine.setSpeakerMuted(false)
        assertEquals(listOf("speakerMuted(true)", "speakerMuted(false)", "playbackGain(1.5)"), r.core.audio)
        // Off while muted: 0 dB once the speaker is back, before anything else is heard.
        r.engine.setSpeakerMuted(true)
        r.engine.setBoost(VoiceBoost.OFF)
        r.ticks(5)
        assertEquals(1, r.core.playbackGains.size)
        r.engine.setSpeakerMuted(false)
        assertEquals(
            listOf("speakerMuted(true)", "speakerMuted(false)", "playbackGain(1.5)", "speakerMuted(true)", "speakerMuted(false)", "playbackGain(0.0)"),
            r.core.audio,
        )
    }

    @Test
    fun aCallEndingDuringASimCallKeepsTheSpeakerMutedUntilReleased() {
        val r = Rig()
        val call = r.connected()
        call.level = quiet
        r.engine.setBoost(VoiceBoost.LOW)
        r.ticks(6)
        r.engine.setSpeakerMuted(true)
        // The other side hangs up during the SIM call: 0 dB would undo the mute of the ending stream.
        r.core.emitCall(call, SipCallEvent.End())
        assertEquals(listOf("playbackGain(1.5)", "speakerMuted(true)"), r.core.audio.takeLast(2))
        assertFalse(r.guardReads())
        // Released: the call is gone, and Linphone's gain goes back to 0 dB for the next one.
        r.core.emitCall(call, SipCallEvent.Released)
        assertEquals(listOf("playbackGain(1.5)", "speakerMuted(true)", "playbackGain(0.0)"), r.core.audio.takeLast(3))
    }

    // ---- prepare: the core warmed up while it rings or while the call is placed ----

    @Test
    fun preparedCoreIsReadyForTheJoinWithoutRegistering() {
        val r = Rig()
        r.engine.prepare(baseConfig)
        assertEquals(1, r.createdCores)
        assertEquals(FakeCore.State.ON, r.core.state)
        assertFalse("a prepared core never registers", r.core.registerEnabled)
        assertTrue(r.core.invites.isEmpty())
        assertEquals(null, r.engine.leg.value)
        // A safety stop is waiting for a join that may never come.
        assertEquals(listOf(LinphoneSipEngine.PREPARED_IDLE_MS), r.scheduler.pending.map { it.second })

        val before = r.core.events.toList()
        r.engine.join(baseConfig, "attach1111", "call-1", r.nowMs + 10_000)
        val joinEvents = r.core.events.drop(before.size)
        // The join only invites: no second start, no new account.
        assertEquals(listOf("invite(user=${baseConfig.username},transport=tcp,gen=1)"), joinEvents)
        assertTrue("the join cancels the safety stop", r.scheduler.pending.isEmpty())
        assertEquals(SipLegState.DIALING, r.engine.leg.value?.state)
    }

    @Test
    fun unprepareStopsTheCoreAndASecondPrepareDuringACallDoesNothing() {
        val r = Rig()
        r.engine.prepare(baseConfig)
        r.engine.unprepare()
        assertEquals(listOf(1_000L), r.scheduler.pending.map { it.second })
        r.scheduler.runAllDelayed()
        assertEquals(FakeCore.State.OFF, r.core.state)

        // Prepared again after a stop: a fresh generation and account, as a join would make.
        r.engine.prepare(baseConfig)
        assertEquals(FakeCore.State.ON, r.core.state)
        r.engine.join(baseConfig, "attach2222", "call-2", r.nowMs + 10_000)
        assertEquals(r.core.generation, r.core.invites.single().account.generation)
        val events = r.core.events.size
        r.engine.prepare(baseConfig)
        r.engine.unprepare()
        assertEquals("prepare and unprepare leave a live call alone", events, r.core.events.size)
        assertTrue(r.scheduler.pending.isEmpty())
    }

    @Test
    fun aPrepareThatCannotConfigureTheAccountStopsAgain() {
        val r = Rig()
        r.engine.prepare(baseConfig.copy(host = ""))
        assertEquals(0, r.createdCores)
        assertEquals(listOf(1_000L), r.scheduler.pending.map { it.second })
    }

    @Test
    fun unprepareCancelsQueuedPrepareBeforeItStartsTheCore() {
        val posted = mutableListOf<() -> Unit>()
        val queueingScheduler = object : SipScheduler {
            override fun runOnMain(block: () -> Unit) = block()
            override fun post(block: () -> Unit) {
                posted += block
            }
            override fun postDelayed(runnable: Runnable, delayMs: Long) = Unit
            override fun cancel(runnable: Runnable) = Unit
        }
        var created = 0
        val engine = LinphoneSipEngine(
            driver = object : SipDriver {
                override fun createCore(callbacks: SipCoreCallbacks): SipCore {
                    created++
                    return FakeCore(callbacks)
                }
            },
            scheduler = queueingScheduler,
            dispatcher = Dispatchers.Unconfined,
            clock = { 1_000_000L },
            log = NoopLogger,
        )

        engine.prepare(baseConfig)
        assertEquals(1, posted.size)
        engine.unprepare()
        posted.forEach { it() }
        assertEquals("a queued prepare cancelled by unprepare must not start the core", 0, created)
    }
}
