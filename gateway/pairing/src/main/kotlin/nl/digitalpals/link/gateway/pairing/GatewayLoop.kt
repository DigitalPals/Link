package nl.digitalpals.link.gateway.pairing

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.lang.ref.WeakReference
import java.util.concurrent.Executors
import nl.digitalpals.link.gateway.*
import nl.digitalpals.link.gateway.contract.CommandKind
import nl.digitalpals.link.gateway.contract.CommandOutcome
import nl.digitalpals.link.gateway.contract.REPORT_MILLIS
import nl.digitalpals.link.gateway.contract.Routes
import nl.digitalpals.link.gateway.contract.Selection
import nl.digitalpals.link.gateway.contract.Signal
import nl.digitalpals.link.gateway.pairing.PairingActivity.Memory

/**
 * One owner for the screen, an ongoing call and the optional foreground service.
 * Android callbacks run on main. Pairing changes and fresh polls share one worker.
 * A lost network invalidates work immediately, even during a blocked poll. A locked
 * screen pauses nothing; the first unlock after a restart opens the text journal.
 */
internal class GatewayLoop internal constructor(
    private val app: Context,
    private val voice: VoiceOwner? = app as? VoiceOwner,
    internal val localNetwork: LocalNetworkMonitor = LocalNetworkMonitor(app),
    /** Battery care: the charge limit, applied through the root helper. One per process. */
    private val care: BatteryCare = BatteryCare.get(app),
    /** Link's remote control, one per process: this loop runs its commands. */
    private val remote: RemoteControl = Remote.get(app),
    private val evidence: PixelEvidence = PixelEvidence(app, localNetwork = localNetwork, care = care, remote = remote) {
        voice?.checkVoice(it)
    },
    /** Stay awake while plugged in: holds only while this loop runs. */
    internal val standby: Standby = Standby(AndroidStandbyLock(app)),
    /** USB tethering for a Whombat box and its backup guard: off until the owner turns it on. One per process. */
    private val usb: UsbControl = UsbControl.get(app),
    /** One piece of maintenance at a time: Link's commands and the Whombat box's actions share it. */
    private val slot: MaintenanceSlot = MaintenanceSlot.process,
    createGateway: (PairingStore, Evidence, () -> Unit) -> PixelGateway = { store, ev, onReject ->
        PixelGateway(store, ev, SystemClock::elapsedRealtime, onReject)
    },
) {
    private val store = SmsRuntime.pairing(app)
    private val handler = Handler(Looper.getMainLooper())
    internal val gateway = createGateway(store, evidence) {
        // Voice runs inside a check and SMS runs independently. Discard any
        // earlier success and collect the rejection without waiting for a timer.
        handler.post {
            if (watching) {
                invalidate(forceStopVoice = true)
                refresh()
            }
        }
    }
    private val management = PixelManagement(app, store, voice, ::busy) {
        handler.post { if (watching) refresh() }
    }
    private val health = SmsRuntime.health(app)
    /** This Gateway updating itself through Link. Never changes routes or the pairing. */
    private val updates = Updates.create(app, gateway)
    /** What may hold an install back, as the last check saw it, for Link's check_update. */
    @Volatile private var quiet: Quiet? = null
    /** Link's side as the last current check found it, for the Whombat box's report. */
    @Volatile private var seen: LinkSeen? = null

    /**
     * The paired Whombat box's view of this Pixel and its fixed actions (Whombat over USB): for the
     * USB listener's service, on the endpoint's threads. Independent of Link: it reads this Pixel and
     * acts through the same parts as Link's commands, with the same guard and maintenance slot.
     */
    internal val whombatDevice: WhombatDevice by lazy {
        WhombatDevice(app, voice, usb, care, management, whombatLoop, evidence::radio, slot)
    }

    private val whombatLoop = object : WhombatLoop {
        override fun running() = watching
        override fun textsWaiting(): Boolean? =
            if (!evidence.unlocked()) false else gateway.waitingSms(SmsRuntime.journal(app))
        override fun link() = seen
        override fun versionName(): String? = try {
            app.packageManager.getPackageInfo(app.packageName, 0).versionName
        } catch (_: PackageManager.NameNotFoundException) { null }
        override fun updateState() = updates.state
        override fun unlocked() = evidence.unlocked()
        override fun restartCalls(canRun: () -> Boolean, done: (Boolean) -> Unit) {
            handler.post {
                val ran = watching && canRun()
                if (ran) restart()
                done(ran)
            }
        }
        override fun checkUpdate(done: (CommandOutcome) -> Unit) = updates.checkNow(quietNow(), done)
        override fun reconnected() {
            handler.post { if (watching) { gateway.resetBackoff(); refresh() } }
        }
    }

    init {
        remote.runner = CommandRunner(::command)
        evidence.management = management
        evidence.standby = standby
    }

    /**
     * Whombat over USB's endpoint and listener: they run while this loop runs, and listen only while the owner
     * turned it on and its secret opens. Turning it on or off, or the box unpairing, asks for a fresh check:
     * with Start by itself the background service follows it, with or without a Link pairing.
     */
    private val whombat: WhombatBridge by lazy {
        val pairing = WhombatUsb.get(app)
        WhombatBridge(pairing, phoneOf { whombatDevice }, usb.phoneGuard, load = { pairing.load() },
            report = { usb.report }, follow = usb::follow,
            optedIn = { on ->
                handler.post {
                    if (watching) {
                        // Ask for the service again, once, now that it is needed.
                        if (on && service == null) attempted = false
                        refresh()
                    }
                }
            })
    }
    private var screen: GatewayScreen? = null
    private var service: RecoveryService? = null
    private var refused: Set<Ask> = emptySet()
    @Volatile private var watching = false
    private var listening = false
    private var checking: Long? = null
    private var claiming = false
    private var forgetting = false
    private var pending = false
    private val saving = mutableSetOf<RecoverySetting>()
    /** The last value asked for each setting: a tap during a save is saved right after it. */
    private val wanted = mutableMapOf<RecoverySetting, Boolean>()
    /** Step 5's chosen SIM before pairing, for the root helper's SIM PIN check. */
    @Volatile private var picked: Int? = null
    private var testing = false
    private val expireCoveredTest = Runnable { watchTest(false) }
    private var saveError = false
    private var attempted = false
    /** Setup's root step shows: each gather also runs its check. */
    @Volatile private var preparing = false
    /** The last result and delay, so setup's own checks can gather again without asking Link. */
    @Volatile private var last: Pair<Status, Long>? = null
    private val progress by lazy { Progress(app) }
    @Volatile private var generation = 0L
    private val poll = Runnable { refresh() }
    /**
     * A suspected spam label asks for one exchange now, or at its retry, in this loop (contract
     * README, "When Gateway sends it"). Only while a label is still due when the time comes: its call
     * may have ended, or another exchange took it. One running now looks again when it ends.
     */
    private val spamWake: (Long) -> Unit = { delay ->
        handler.postDelayed({ if (watching && checking == null && SpamLabels.reports.due()) refresh() }, delay)
    }
    private val connectivity = app.getSystemService(ConnectivityManager::class.java)
    private var localWifi: LocalWifi? = null
    internal val defaultCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onLost(network: Network) {
            localNetwork.noteDefaultLost(network)
            changed()
        }
        override fun onAvailable(network: Network) {
            localNetwork.noteDefaultAvailable(network)
            changed()
        }
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            localNetwork.noteDefaultAvailable(network)
            changed()
        }
        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
            localNetwork.noteDefaultAvailable(network)
            changed()
        }
    }
    internal val wifiCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onLost(network: Network) {
            localNetwork.noteWifiLost(network)
            changed()
        }
        override fun onAvailable(network: Network) {
            localNetwork.noteWifiAvailable(network)
            changed()
        }
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            localNetwork.noteWifiAvailable(network)
            changed()
        }
        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
            localNetwork.noteWifiAvailable(network)
            changed()
        }
    }
    /** The switch and the pairing as the last check saw them, for battery broadcasts between checks. */
    @Volatile private var standbyInputs: Pair<Boolean, Boolean>? = null
    /** On power at the last battery broadcast, for battery care's power-connected check. Null before the first. */
    @Volatile private var wasPlugged: Boolean? = null
    /** The power warnings the last check showed. */
    @Volatile private var powerAlerts: Set<PowerAlert> = emptySet()
    // Each battery broadcast: let go of standby at once on unplugging or heat, and hold again on power.
    // A change gets a fresh check rather than a look at the last one, which may predate a withdrawal.
    private val battery = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!watching || intent.action != Intent.ACTION_BATTERY_CHANGED) return
            val (enabled, paired) = standbyInputs ?: return
            val reading = BatteryReading.from(intent)
            // Power connected: battery care applies the limit again at once.
            val plugged = reading?.plugged
            if (plugged == true && wasPlugged == false) worker.execute { care.check(force = true) }
            if (plugged != null) wasPlugged = plugged
            val before = standby.state
            val alerts = evidence.watchPower(reading, paired).alerts
            if (standby.update(enabled, paired, reading) != before || alerts != powerAlerts) refresh()
        }
    }
    // Android sends USER_UNLOCKED only to running receivers. Texts resume and a kept
    // pairing moves; calls carry on untouched, so nothing is invalidated.
    private val unlock = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (watching && intent.action == Intent.ACTION_USER_UNLOCKED) {
                gateway.resetBackoff()
                refresh(force = true)
            }
        }
    }

    fun show(view: GatewayScreen, denied: Set<Ask>) {
        if (testing) {
            handler.removeCallbacks(expireCoveredTest)
            if (view.wizard.page == Page.test) TestEvidence.uncover() else watchTest(false)
        }
        screen = view
        view.claiming = claiming
        withdraw()
        refused = denied
        attempted = false
        evidence.invalidateSubscriptions()
        voice?.refreshSubscriptions()
        updates.opened()
        watch()
    }

    fun hide(view: GatewayScreen, finishing: Boolean, rotating: Boolean) {
        if (screen !== view) return
        if (testing && !rotating) {
            // If Android's dialer covered Setup, finish only that call. Bound the time to return.
            if (!finishing && TestEvidence.coverCall()) handler.postDelayed(expireCoveredTest, 3 * 60_000L)
            else watchTest(false)
        }
        screen = null
        refused = emptySet()
        if (service != null || !finishing && !rotating && voice?.inCall() == true) return
        stop()
        if (!rotating) paused(view.board?.facts)
    }

    fun attach(owner: RecoveryService) {
        service = owner
        evidence.invalidateSubscriptions()
        voice?.refreshSubscriptions()
        watch()
    }

    fun detach(owner: RecoveryService) {
        if (service !== owner) return
        service = null
        if (screen == null) stop() else refresh()
    }

    private fun bindLocal(local: LocalWifi): LocalWifi {
        if (local.connected) {
            if (localNetwork.bindProcess(local.network)) return local
            localNetwork.bindProcess(null)
            return LocalWifi(Wifi.off)
        }
        localNetwork.bindProcess(null)
        return local
    }

    private fun watch() {
        if (!watching) {
            watching = true
            localNetwork.seedDefault()
            val initial = bindLocal(evidence.localWifi())
            localWifi = initial
            processClock.wifi(initial.connected)
            connectivity?.registerDefaultNetworkCallback(defaultCallback, handler)
            connectivity?.registerNetworkCallback(LocalNetworkMonitor.wifiRequest(), wifiCallback, handler)
            listening = !evidence.unlocked()
            if (listening) app.registerReceiver(unlock, IntentFilter(Intent.ACTION_USER_UNLOCKED), Context.RECEIVER_NOT_EXPORTED)
            standby.open()
            runCatching { management.display.start(app) }
            // At start: battery care applies the limit Link last gave, or its own default.
            worker.execute { care.check(force = true) }
            runCatching { app.registerReceiver(battery, IntentFilter(Intent.ACTION_BATTERY_CHANGED), Context.RECEIVER_NOT_EXPORTED) }
            voice?.watch { handler.post { if (watching) refresh() } }
            SpamLabels.reports.wake = spamWake
            usb.start(::busy)
            whombat.start()
        }
        refresh()
    }

    private fun changed() {
        if (!watching) return
        val now = bindLocal(evidence.localWifi())
        val previous = localWifi
        if (now == previous) return
        val restored = previous?.connected != true && now.connected
        val switchedLocal = previous?.connected == true && now.connected &&
            (previous.network != now.network || previous.addresses != now.addresses)
        localWifi = now
        processClock.wifi(now.connected)
        invalidate(forceStopVoice = false, localNetworkRestored = restored || switchedLocal)
        if (restored || switchedLocal) gateway.resetBackoff()
        // A burst of capabilities/link callbacks must not queue a series of HTTPS requests.
        handler.removeCallbacks(poll)
        handler.postDelayed(poll, 500)
    }

    private fun paused(facts: Facts?) {
        if (facts?.saved == Saved.paired && facts.requested?.let { it.calls || it.sms } == true &&
            voice?.inCall() != true) Notices.closed(app)
    }

    private fun invalidate(forceStopVoice: Boolean = false, localNetworkRestored: Boolean = false) {
        generation++
        gateway.disconnect()
        SmsRuntime.pause(gateway)
        worker.execute {
            if (localNetworkRestored) voice?.onLocalNetworkRestored()
            else voice?.update(null, gateway, forceStop = forceStopVoice)
        }
        withdraw()
    }

    private val expire = Runnable { withdraw() }

    /** Never display a previous admission through shutdown or a slow replacement poll. */
    private fun withdraw() {
        handler.removeCallbacks(expire)
        val view = screen ?: return
        val facts = view.board?.facts ?: return
        if (!facts.reachable) return
        val stale = facts.copy(eligible = Routes.OFF, state = State.retry, unlocked = evidence.unlocked(),
            wifi = evidence.wifi(), evidence = Readiness(), nextCheck = 1_000)
        view.show(Dashboard(stale, app.resources, app.packageName))
    }

    private fun stop() {
        if (!watching) return
        watching = false
        checking = null
        pending = false
        voice?.watch(null)
        if (SpamLabels.reports.wake === spamWake) SpamLabels.reports.wake = null
        invalidate(forceStopVoice = true)
        runCatching { connectivity?.unregisterNetworkCallback(defaultCallback) }
        runCatching { connectivity?.unregisterNetworkCallback(wifiCallback) }
        localNetwork.clear()
        localNetwork.bindProcess(null)
        worker.execute { if (!watching) localNetwork.bindProcess(null) }
        localWifi = null
        seen = null
        if (listening) runCatching { app.unregisterReceiver(unlock) }
        listening = false
        runCatching { app.unregisterReceiver(battery) }
        standbyInputs = null
        wasPlugged = null
        standby.close()
        runCatching { management.display.stop() }
        usb.stop()
        whombat.stop()
        handler.removeCallbacks(poll)
    }

    /** Setup's root step opened or closed. */
    fun preparing(value: Boolean) {
        if (preparing == value) return
        preparing = value
        if (value) look()
    }

    /**
     * Setup's own check, every two seconds and on return from Android's prompts: this Pixel's facts
     * again, without asking Link. Skipped while a check, claim, forget or save runs; their result follows.
     */
    fun look() {
        if (!watching || checking != null || claiming || forgetting || saving.isNotEmpty()) return
        val (result, delay) = last ?: return refresh()
        val current = generation
        val asked = refused.toSet()
        worker.execute {
            val facts = gather(result, asked, delay)
            handler.post { if (watching && generation == current && checking == null) present(facts, false) }
        }
    }

    fun refresh(force: Boolean = false) {
        if (!watching) return
        if (force) {
            evidence.invalidateSubscriptions()
            voice?.refreshSubscriptions()
        }
        if (checking != null || saving.isNotEmpty() || claiming || forgetting) {
            pending = true
            return
        }
        val background = screen == null && service != null
        schedule(Op.poll) { gateway.poll(automaticOnly = background) }
    }

    fun claim(input: ByteArray, subscription: Int) {
        claiming = true
        screen?.claiming = true
        evidence.invalidateSubscriptions()
        voice?.refreshSubscriptions()
        schedule(Op.claim) {
            try { gateway.claim(input, subscription) } finally { input.fill(0) }
        }
    }

    fun forget(shown: Boolean?) {
        if (forgetting) return
        forgetting = true
        schedule(Op.forget) {
            when {
                shown != false -> gateway.forget()
                // Nothing can be checked before the first unlock: ask again.
                !evidence.unlocked() -> null
                else -> gateway.forgetIfNothingWaits(SmsRuntime.journal(app))
            }
        }
    }

    /** Recovery is the only way to allow device changes or request offline restoration. */
    fun managePixel(on: Boolean) {
        if (screen == null || claiming || forgetting) return
        worker.execute {
            management.consent(on)
            handler.post { if (watching) refresh() }
        }
    }

    /** This Pixel's choices: no pairing needed, readable from boot. */
    fun configure(setting: RecoverySetting, enabled: Boolean) {
        if (screen == null || voice?.inCall() == true) return
        // Accept the other button during a save. A second tap on the same one waits for it: the last tap wins.
        if (saving.isEmpty()) saveError = false
        wanted[setting] = enabled
        if (!saving.add(setting)) return
        // Stay awake on power changes nothing about calls: no need to start them again. Off lets go at once,
        // before the save; on waits for the check after it.
        if (setting != RecoverySetting.standby) invalidate(forceStopVoice = true)
        else if (!enabled) {
            standbyInputs = standbyInputs?.copy(first = false)
            standby.update(enabled = false, paired = false, reading = null)
        }
        worker.execute {
            val saved = runCatching { store.recovery(setting, enabled) }.isSuccess
            // Before the next voice update on this worker: turning root on lets su be asked again.
            if (saved && setting == RecoverySetting.rootAudio) {
                runCatching { voice?.rootConsent(enabled) }
                // USB tethering for a box runs only with Use root; on lets its su be asked again.
                if (enabled) usb.rootAllowed() else usb.checkNow()
            }
            handler.post {
                saving.remove(setting)
                if (!saved) saveError = true
                val next = wanted.remove(setting)
                if (saved && next != null && next != enabled) {
                    configure(setting, next)
                    return@post
                }
                if (saved && setting == RecoverySetting.automatic) {
                    if (!enabled) {
                        attempted = true
                        service?.stopSelf()
                    } else if (screen != null) startService(BootLog.Trigger.screen)
                }
                if (saving.isEmpty()) refresh()
            }
        }
    }

    /**
     * Step 1's choice, then its root consent: Use root turns it on (so su may be asked), the others off.
     * Refused during a call, like the settings it changes.
     */
    fun choose(choice: CallsChoice) {
        if (screen == null || voice?.inCall() == true) return
        worker.execute {
            val saved = runCatching { progress.choose(choice) }.isSuccess
            handler.post {
                if (saved) configure(RecoverySetting.rootAudio, choice == CallsChoice.root)
                else {
                    saveError = true
                    refresh()
                }
            }
        }
    }

    /** The wizard's progress, saved on the worker, then a fresh look. */
    fun record(change: (Progress) -> Unit) {
        worker.execute {
            runCatching { change(progress) }
            handler.post { look() }
        }
    }

    /** Step 7 watches real calls and texts while it shows, across rotation; leaving it forgets them. */
    fun watchTest(on: Boolean) {
        if (testing == on) return
        testing = on
        if (on) TestEvidence.watch() else {
            handler.removeCallbacks(expireCoveredTest)
            TestEvidence.stop()
        }
    }

    fun pick(subscription: Int?) {
        if (picked == subscription) return
        picked = subscription
        if (subscription != null) look()
    }

    private enum class Op { poll, claim, forget }

    private fun allowed(permission: String) = app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun permissions() = Permissions(
        phone = allowed(Manifest.permission.READ_PHONE_STATE),
        calls = allowed(Manifest.permission.CALL_PHONE) && allowed(Manifest.permission.READ_PHONE_NUMBERS),
        texts = allowed(Manifest.permission.SEND_SMS) && allowed(Manifest.permission.RECEIVE_SMS),
        notifications = allowed(Manifest.permission.POST_NOTIFICATIONS),
    )

    private val declared by lazy { DeclaredRoutes.read(app.packageManager) }

    private val version by lazy {
        try {
            val info = app.packageManager.getPackageInfo(app.packageName, 0)
            "${info.versionName} (${info.longVersionCode})"
        } catch (_: PackageManager.NameNotFoundException) { "" }
    }

    /** [operation] returns null when Forget found something new waiting: check and ask again. */
    private fun schedule(op: Op, operation: () -> Status?) {
        handler.removeCallbacks(poll)
        val current = ++generation
        if (op == Op.poll) checking = current
        val asked = refused.toSet()
        worker.execute {
            if (op == Op.poll && current != generation) {
                handler.post {
                    if (checking == current) {
                        checking = null
                        pending = false
                        refresh()
                    }
                }
                return@execute
            }
            val liveWifi = if (watching && current == generation) {
                bindLocal(evidence.localWifi()).also { processClock.wifi(it.connected) }
            } else evidence.localWifi()
            val started = SystemClock.elapsedRealtime()
            val local = gateway.local()
            val before = local.saved
            // Before the poll too, which may wait on Link for a while: a call on the paired SIM that ends
            // meanwhile, just after a restart, is still told. Only local storage is read.
            runCatching { voice?.paired(local.takeIf { it.saved == Saved.paired }?.subscription) }
            if (op != Op.poll) Memory.note = null
            val done = operation()
            val again = done == null
            var result = done ?: gateway.poll()
            // Whatever calls do now: a call on the paired SIM that Link never took is still told.
            runCatching { voice?.paired(gateway.local().takeIf { it.saved == Saved.paired }?.subscription) }
            if (current == generation && result.state == State.paired) SmsRuntime.resume(app, gateway)
            else SmsRuntime.pause(gateway)
            voice?.let { owner ->
                val callsPermitted = permissions().calls
                val session = if (current == generation && result.state == State.paired && result.requested.calls &&
                    result.evidence.network == Signal.ready && callsPermitted
                ) gateway.refreshVoice() else null
                val hardStop = current == generation && when (result.state) {
                    State.rejected, State.changed, State.empty, State.needsUnlock, State.storageError,
                    State.pending, State.invalidInvite, State.missingSim -> true
                    State.paired -> !result.requested.calls || !callsPermitted ||
                        result.evidence.selection == Selection.changed ||
                        (session == null && gateway.local().saved == Saved.none)
                    State.retry -> false
                }
                owner.update(session.takeIf { current == generation }, gateway, forceStop = hardStop)
                // The root helper stopped with the call side: battery care says so at once, not at its next check.
                if (hardStop) runCatching { care.check(force = true) }
                if (session == null || !gateway.stillAdmitted(session)) result = result.copy(eligible = result.eligible.copy(calls = false))
            }
            management.recover()
            remember(if (again) Op.poll else op, before, result)
            val delay = if (result.state == State.paired || result.state == State.pending) {
                (gateway.nextDelayMillis - (SystemClock.elapsedRealtime() - started)).coerceAtLeast(1_000)
            } else gateway.nextDelayMillis
            val gathered = gather(result, asked, delay)
            // After the facts, so the line names the helper this check saw: why calls stay off after a restart.
            BootLog.link(result.state, result.eligible.calls, result.eligible.sms, !gathered.unlocked, gathered.helper)
            val facts = gathered.copy(boot = BootLog.start)
            last = result to delay
            if (current == generation) {
                seen = LinkSeen(result.state, if (result.state == State.paired) result.requested else facts.requested,
                    result.eligible, result.evidence.audio, SystemClock.elapsedRealtime())
            }
            // This poll reached Link's exchange, which takes one due label each time.
            val exchanged = op == Op.poll && result.state in setOf(State.paired, State.retry)
            handler.post {
                if (op == Op.poll) {
                    if (checking != current) return@post
                    checking = null
                }
                if (op == Op.claim) {
                    claiming = false
                    screen?.claiming = false
                }
                if (op == Op.forget) forgetting = false
                if (!watching) return@post
                if (generation == current) {
                    localWifi = liveWifi
                    handler.removeCallbacks(expire)
                    present(facts, again)
                    if (facts.reachable && screen != null) {
                        val age = SystemClock.elapsedRealtime() - started
                        handler.postDelayed(expire, (REPORT_MILLIS - age).coerceAtLeast(0))
                    }
                    if (result.state in setOf(State.pending, State.paired, State.retry, State.needsUnlock)) {
                        handler.postDelayed(poll, delay)
                    }
                }
                // A label already due goes at once, after any exchange, not with the next regular check.
                val labels = exchanged && SpamLabels.reports.due()
                if (pending || labels || (op == Op.claim || op == Op.forget) && generation != current) {
                    pending = false
                    refresh()
                }
            }
        }
    }

    // ---- Remote control (contract README, "Remote control") -------------------------------

    /**
     * Runs Link's command, from the poll's worker inside a check: never blocks it. Restart and
     * reconnect only when idle: no call, and no texts waiting for Link. Reconnect and updates also
     * wait while a Whombat box runs on this Pixel's connection (the USB backup guard). Restart,
     * reconnect and update checks answer busy while one of the box's actions runs, and hold the
     * maintenance slot themselves while they run, so the box's actions wait for them.
     */
    private fun command(kind: CommandKind, done: (CommandOutcome) -> Unit) {
        when (kind) {
            CommandKind.restart -> {
                if (busy()) return done(CommandOutcome.busy)
                val token = slot.take(MaintenanceSlot.Holder.link) ?: return done(CommandOutcome.busy)
                val posted = handler.post {
                    val result = try {
                        when {
                            !watching -> CommandOutcome.failed
                            busy() -> CommandOutcome.busy
                            else -> {
                                restart()
                                CommandOutcome.done
                            }
                        }
                    } catch (_: Exception) {
                        CommandOutcome.failed
                    } finally {
                        slot.release(token)
                    }
                    done(result)
                }
                if (!posted) {
                    slot.release(token)
                    done(CommandOutcome.failed)
                }
            }
            CommandKind.reconnect -> {
                // Airplane mode would cut off a box that runs on this Pixel's connection.
                if (busy() || !usb.allows(Disruption.reconnect)) return done(CommandOutcome.busy)
                val owner = voice
                if (owner == null || !owner.rootRunning()) return done(CommandOutcome.no_root)
                val token = slot.take(MaintenanceSlot.Holder.link) ?: return done(CommandOutcome.busy)
                try {
                    remoteWork.execute {
                        val result = try {
                            usb.runMaintenance {
                                when {
                                    busy() -> CommandOutcome.busy
                                    owner.reconnectMobileNetwork() -> CommandOutcome.done
                                    else -> CommandOutcome.failed
                                }
                            }
                        } finally {
                            slot.release(token)
                        }
                        done(result ?: CommandOutcome.busy)
                        // The SIM registers afresh: check again soon rather than at the next timer.
                        handler.post { if (watching) { gateway.resetBackoff(); refresh() } }
                    }
                } catch (e: Exception) {
                    slot.release(token)
                    throw e
                }
            }
            CommandKind.check_update -> {
                val token = slot.take(MaintenanceSlot.Holder.link) ?: return done(CommandOutcome.busy)
                try {
                    updates.checkNow(quietNow()) { outcome ->
                        slot.release(token)
                        done(outcome)
                    }
                } catch (e: Exception) {
                    slot.release(token)
                    throw e
                }
            }
            CommandKind.send_logs -> remoteWork.execute {
                done(if (gateway.uploadLogs(DiagnosticLog.snapshot())) CommandOutcome.done else CommandOutcome.failed)
            }
        }
    }

    /** Before the first check someone may be at the screen: then an update waits to install, like any update. */
    private fun quietNow(): Quiet = (quiet ?: Quiet(voice?.inCall() == true, null, true, evidence.unlocked()))
        .copy(held = !usb.allows(Disruption.update))

    /** A call, or texts waiting for Link. Before the first unlock the journal can't be read, and nothing in it can move. */
    private fun busy(): Boolean =
        voice?.inCall() == true || evidence.unlocked() && gateway.waitingSms(SmsRuntime.journal(app)) != false

    /** Link's restart: routes off and calls started again in this process, then a fresh check, as after a failure. */
    private fun restart() {
        if (!watching) return
        invalidate(forceStopVoice = true)
        gateway.resetBackoff()
        refresh()
    }

    private fun startService(trigger: BootLog.Trigger) {
        attempted = true
        RecoveryService.start(app, trigger)
    }

    private fun present(facts: Facts, again: Boolean) {
        // After each check with Link: check for an update when due, install it once idle.
        val now = Quiet(facts.inCall, facts.waiting, screen != null, facts.unlocked,
            held = !usb.allows(Disruption.update)).also { quiet = it }
        if (facts.state == State.paired) updates.tick(now)
        val owner = service
        // Whombat over USB needs the service whatever Link's state; Link's own check still decides its routes.
        if (owner == null && screen != null && !attempted && facts.recovery.automatic && (!facts.damaged || facts.whombat)) {
            startService(BootLog.Trigger.screen)
        }
        owner?.report(facts, visible = screen != null)
        if (screen == null && owner == null && voice?.inCall() != true) {
            stop()
            paused(facts)
            return
        }
        screen?.let { view ->
            // Take the current page's checks on the UI thread, never a worker snapshot from a previous visit.
            view.show(Dashboard(facts.copy(monitoring = owner != null, optionError = saveError, test = TestEvidence.snapshot()),
                app.resources, app.packageName))
            if (again) view.confirmForget()
        }
    }

    /** What outlives one check: the routes and time of the last accepted report, and Setup's note. Worker only. */
    private fun remember(op: Op, before: Saved, result: Status) {
        Memory.answered = answeredAfter(Memory.answered, op == Op.claim, result.state)
        val note = when (result.state) {
            State.invalidInvite -> SetupNote.invalid
            State.missingSim -> SetupNote.sim
            State.storageError -> SetupNote.storage.takeIf { op == Op.claim }
            State.rejected -> if (op == Op.claim || before == Saved.pending) SetupNote.declined else SetupNote.ended
            State.changed -> SetupNote.simChanged
            else -> null
        }
        // Each note this check sets is a new event, even when it repeats the last one.
        if (note != null) {
            Memory.note = note
            Memory.noteId++
        }
        if (result.state == State.paired) {
            Memory.requested = result.requested
            Memory.reported = System.currentTimeMillis()
            Memory.note = null
            if (!result.requested.sms) health.drop()
        }
        val ended = result.state == State.rejected || result.state == State.changed || op == Op.forget ||
            result.state == State.empty && before != Saved.none && before != Saved.locked
        if (ended) {
            Memory.requested = null
            Memory.reported = null
            health.reset()
            runCatching { Progress(app).pairingEnded() }
        }
    }

    private fun gather(result: Status, asked: Set<Ask>, delay: Long): Facts {
        val local = gateway.local()
        val answered = local.saved == Saved.pending && Memory.answered
        val unlocked = evidence.unlocked()
        val permissions = permissions()
        val choices = evidence.choices()
        val subscription = local.subscription
        val slot = subscription?.let { id -> choices?.firstOrNull { it.subscription == id }?.slot?.plus(1) }
        val held = local.saved == Saved.paired || local.saved == Saved.changed
        // Locally, without Link: the SIM and network only. Never the text worker's flag.
        val sample = when {
            result.state == State.paired -> result.evidence
            held && subscription != null -> evidence.sampleSms(subscription).copy(sms = Signal.unknown)
            else -> Readiness()
        }
        val access = if (subscription != null && permissions.phone) evidence.smsAccess(subscription).signal()
            else Signal.unknown
        if (local.saved != Saved.locked) Notices.remember(app, local.saved != Saved.none)
        val paired = local.saved == Saved.paired
        standbyInputs = local.recovery.standby to paired
        // Each check: battery care's own check, when due (every minute, or until the root helper runs).
        val careState = runCatching { care.check() }.getOrDefault(care.state)
        // USB tethering's own timer may have slept through a check: this one runs it, on its own thread.
        runCatching { usb.tick() }
        // Link offers reconnect only while the root helper runs.
        evidence.reconnect = runCatching { voice?.rootRunning() == true }.getOrDefault(false)
        val reading = evidence.battery()
        val standing = standby.update(local.recovery.standby, paired, reading)
        val watched = evidence.watchPower(reading, paired).also { powerAlerts = it.alerts }
        return Facts(
            state = result.state,
            saved = local.saved,
            recovery = local.recovery,
            note = Memory.note,
            noteId = Memory.noteId,
            evidence = sample,
            requested = Memory.requested.takeIf { held },
            eligible = if (result.state == State.paired) result.eligible else Routes.OFF,
            unlocked = unlocked,
            permissions = permissions,
            refused = asked,
            wifi = evidence.wifi(),
            choices = choices,
            slot = slot,
            textAccess = access,
            camera = allowed(Manifest.permission.CAMERA),
            choice = progress.choice(local.recovery.rootAudio),
            done = progress.done(),
            testEnd = progress.test(),
            prepared = if (preparing) runCatching { voice?.prepare(local.recovery.rootAudio) }.getOrNull() ?: Prepared() else Prepared(),
            noReply = gateway.noReply,
            boot = BootLog.start,
            power = Power.read(app),
            standby = standing,
            battery = watched,
            care = careState,
            management = management.view(),
            simPin = (subscription ?: picked)?.takeIf { local.recovery.rootAudio }?.let { voice?.simPin(it) } ?: SimPin.notChecked,
            rootBlocked = !local.recovery.rootAudio && voice?.rootHelper() == true,
            rootOffered = voice?.rootAvailable() == true,
            helper = voice?.helper(local.recovery.rootAudio) ?: Helper.notRunning,
            control = sample.callControl.takeIf { result.requested.calls },
            inCall = voice?.inCall() == true,
            reported = Memory.reported.takeIf { held },
            nextCheck = delay,
            text = health.snapshot(),
            waiting = if (unlocked) gateway.waitingSms(SmsRuntime.journal(app)) else null,
            answered = answered,
            comparison = if (answered) gateway.comparison() else null,
            elapsed = SystemClock.elapsedRealtime(),
            now = System.currentTimeMillis(),
            version = version,
            declared = declared,
            update = updates.state,
            updatesAllowed = runCatching { Updates.allowed(app) }.getOrDefault(true),
            spamLabels = when {
                !SpamListener.allowed(app) -> SpamAccess.off
                !SpamListener.running() -> SpamAccess.waiting
                gateway.linkTakesSpam == false -> SpamAccess.linkOlder
                else -> SpamAccess.on
            },
            whombat = whombatOptedIn(app),
        )
    }

    companion object {
        private val worker = Executors.newSingleThreadExecutor()
        /** Link's reconnect and logs upload: seconds of work that must never hold up a check. */
        private val remoteWork = Executors.newSingleThreadExecutor()
        // The visible activity, service or registered callbacks hold the live loop.
        // Never keep a detached Android owner alive just to find it again.
        private var instance = WeakReference<GatewayLoop>(null)

        fun visible() = instance.get()?.screen != null

        /** Only activities and services on the main thread attach here. */
        fun get(context: Context): GatewayLoop {
            val app = context.applicationContext
            return instance.get()?.takeIf { it.app === app } ?: GatewayLoop(app).also { instance = WeakReference(it) }
        }
    }
}

/**
 * The confirmed pairing's SIM as this Pixel saved it, read from local storage without Link: null for none,
 * one waiting for the owner or for a changed SIM, or one that can't be read. For the call side's owner as
 * the app starts, before any check. Any thread but the main one: it may decrypt.
 */
fun savedPairedSubscription(context: Context): Int? = try {
    SmsRuntime.pairing(context).read()?.takeIf { !it.pending && !it.changed }?.subscription
} catch (_: Exception) { null }
