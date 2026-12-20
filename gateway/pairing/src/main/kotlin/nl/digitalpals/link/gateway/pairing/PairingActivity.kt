package nl.digitalpals.link.gateway.pairing

import android.Manifest
import android.app.Activity
import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.provider.Settings
import android.view.WindowManager
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random
import nl.digitalpals.link.gateway.PixelGateway
import nl.digitalpals.link.gateway.RecoverySetting
import nl.digitalpals.link.gateway.RingingCall
import nl.digitalpals.link.gateway.VoiceCheck
import nl.digitalpals.link.gateway.VoiceSession
import nl.digitalpals.link.gateway.contract.Routes

interface VoiceOwner {
    /** Independent of the call runtime. Only a local action can authorise device management. */
    val settingsAccess: SettingsAccess? get() = null
    /**
     * The root service for USB tethering and restarting the Pixel (USB.md), independent of the call
     * helper and the pairing. Used only after the owner turned USB tethering on, with Use root.
     */
    val usbAccess: UsbRootAccess? get() = null
    fun checkVoice(subscription: Int): VoiceCheck?
    fun update(session: VoiceSession?, gateway: PixelGateway)
    fun update(session: VoiceSession?, gateway: PixelGateway, forceStop: Boolean) = update(session, gateway)
    /** Trusted local Wi-Fi returned or switched to a new local network or IPv4 address. */
    fun onLocalNetworkRestored() = Unit
    fun inCall(): Boolean
    /** The call helper (root or Shizuku) as Link Gateway sees it for this root consent, without starting it. */
    fun helper(rootAllowed: Boolean): Helper = Helper.notRunning
    /** Calls need root consent here: root is available and unrooted Shizuku isn't running. */
    fun rootHelper(): Boolean = false
    /** Root could run the call helper on this phone (su, or Shizuku running as root). */
    fun rootAvailable(): Boolean = false
    /**
     * The owner asked to allow the helper, with root consent as the screen showed it: asks su again
     * after root refused or didn't start, or shows Shizuku's own prompt. Never grants anything itself.
     */
    fun allowHelper(rootAllowed: Boolean) = Unit
    /** The owner just saved root consent. Turning it on lets su be asked again after a refusal. */
    fun rootConsent(allowed: Boolean) = Unit
    /** Registers or clears a lightweight callback fired when the helper connects or SIP registers. */
    fun watch(onReadyChange: (() -> Unit)?) = Unit
    /** Forces the voice runtime's SIM slot cache to refresh on the next lookup. */
    fun refreshSubscriptions() = Unit
    /**
     * After each check: the confirmed, unchanged pairing's SIM, or null without one. Whatever the call
     * side does, a call on that SIM that Link never took is still checked and told. Starts nothing.
     */
    fun paired(subscription: Int?) = Unit
    /** Whether this SIM asks for its PIN at start-up, read by the root helper when it runs. Starts nothing. */
    fun simPin(subscription: Int): SimPin = SimPin.notChecked
    /**
     * Setup's root step: starts the call helper with this root consent when no call session runs, and
     * with root sets call control as the session would. Never changes the default phone app.
     */
    fun prepare(rootAllowed: Boolean): Prepared = Prepared()
    /** Battery care: the charger's [stop, start] levels, read by the root helper when it runs. Starts nothing. */
    fun chargeLevels(): IntArray? = null
    /** Battery care: writes the charger's two levels through the root helper when it runs. Starts nothing. */
    fun setChargeLevels(stop: Int, start: Int): Boolean = false
    /** Link's reconnect: the root helper runs now, so it could. Starts nothing. */
    fun rootRunning(): Boolean = false
    /**
     * Link's reconnect: airplane mode on for about three seconds and off again, through the root helper
     * when it runs. Blocks for those seconds. Starts nothing. True when it went on and off again.
     */
    fun reconnectMobileNetwork(): Boolean = false
    /**
     * The one incoming call this Gateway took over that rings now, for a suspected spam label; null
     * for none, another call or more than one. Main thread.
     */
    fun ringingCall(): RingingCall? = null
}

/** Only a local user action can claim. Intent data and extras are never read. */
class PairingActivity : Activity() {
    private val voice get() = application as? VoiceOwner
    private val loop by lazy { GatewayLoop.get(applicationContext) }
    private val handler = Handler(Looper.getMainLooper())
    private var active = false
    private var backing = false
    private val refused = mutableSetOf<Ask>()
    private lateinit var screen: GatewayScreen
    private val back = OnBackInvokedCallback { screen.back() }
    private val whombat by lazy { WhombatUsb.get(applicationContext) }
    private val usb by lazy { UsbControl.get(applicationContext) }
    private var whombatWatch: AutoCloseable? = null
    private val whombatQueued = AtomicBoolean()
    /** USB tethering's report changes without telling the screen: read it again while the screen shows. */
    private val whombatTick = object : Runnable {
        override fun run() {
            pushWhombat()
            handler.postDelayed(this, WHOMBAT_TICK_MILLIS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        Notices.channel(this)
        screen = GatewayScreen(this, object : Actions {
            override fun refresh() = this@PairingActivity.refresh()
            override fun submit(input: ByteArray, subscription: Int) = loop.claim(input, subscription)
            override fun startOver() = loop.forget(null)
            override fun forget(shown: Boolean?) = loop.forget(shown)
            override fun recovery(setting: RecoverySetting, enabled: Boolean) = loop.configure(setting, enabled)
            override fun ask(ask: Ask) = this@PairingActivity.ask(ask)
            override fun openWifi() = open(Intent(Settings.Panel.ACTION_WIFI), Intent(Settings.ACTION_WIFI_SETTINGS))
            override fun openShizuku() {
                packageManager.getLaunchIntentForPackage(SHIZUKU)?.let { open(it) }
            }
            override fun allowShizuku() {
                voice?.allowHelper(screen.board?.facts?.recovery?.rootAudio == true)
                handler.postDelayed({ if (active) refresh() }, 1_000)
            }
            override fun copy(report: String) {
                // The report holds fixed states only: not sensitive, never synced.
                val clip = ClipData.newPlainText(getString(R.string.g_report), report)
                clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false) }
                getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
            }
            override fun dismiss() {
                SmsRuntime.health(applicationContext).dismiss()
                refresh()
            }
            override fun moved() = updateBack()
            override fun look() = loop.look()
            override fun preparing(on: Boolean) = loop.preparing(on)
            override fun choose(choice: CallsChoice) = loop.choose(choice)
            override fun startByItself(on: Boolean) = loop.configure(RecoverySetting.automatic, on)
            override fun managePixel(on: Boolean) = loop.managePixel(on)
            override fun standby(on: Boolean) = loop.configure(RecoverySetting.standby, on)
            override fun askAll(asks: List<Ask>) = this@PairingActivity.askAll(asks)
            override fun askCamera() = this@PairingActivity.askCamera()
            override fun openBattery() = open(Power.prompt(this@PairingActivity, screen.board?.facts?.power ?: Power()), settings())
            override fun openAndroidSettings() = open(Intent(Settings.ACTION_SETTINGS))
            override fun openSecurity() = open(Intent(Settings.ACTION_SECURITY_SETTINGS))
            override fun allowUpdates() =
                open(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.fromParts("package", packageName, null)), settings())
            // This listener's own page, else the list; App info last, where Android's restricted setting is allowed.
            override fun spamLabels() = open(*SpamListener.settings(this@PairingActivity).toTypedArray(), settings())
            override fun mark(step: Step) = loop.record { it.mark(step) }
            override fun endTest(end: TestEnd) = loop.record { it.endTest(end) }
            override fun watchTest(on: Boolean) = loop.watchTest(on)
            override fun pick(subscription: Int?) = loop.pick(subscription)
            override fun pairUsb(shown: WhombatUsbView) {
                val tappedAt = android.os.SystemClock.elapsedRealtime()
                WhombatUsb.owner.execute {
                    whombat.allowPairing(shown, tappedAt)
                    pushWhombat()
                }
            }
            override fun whombat(act: WhombatAct) = whombatAct(act)
            override fun revealCode() = WhombatUsb.owner.execute {
                // Memory only: the code goes from the manager to this screen and nowhere else.
                val code = runCatching { whombat.code() }.getOrNull()
                handler.post { if (active) screen.reveal(code) }
            }
        })
        savedInstanceState?.let { state ->
            state.getStringArrayList(REFUSED)?.mapNotNullTo(refused) { name -> Ask.entries.firstOrNull { it.name == name } }
            screen.restoreSetup(state)
            screen.restore(state.getString(PLACE), state.getString(GUIDE))
        }
        if (savedInstanceState == null) {
            // A new screen: notes from before it opened don't move it.
            screen.noteSeen = Memory.noteId
            // Opened fresh from the notice: Status, whatever the first check finds.
            if (intent?.action == Notices.OPEN_STATUS) screen.open(Place.status)
        }
        setContentView(screen)
        updateBack()
    }

    /** The notice opens Status. Only the action is read, never data or extras. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == Notices.OPEN_STATUS) screen.open(Place.status)
    }

    override fun onSaveInstanceState(state: Bundle) {
        super.onSaveInstanceState(state)
        // Where the person was, and the SIM step as they left it. Never the invitation or the code.
        state.putString(PLACE, screen.place.name)
        state.putString(GUIDE, screen.guide?.name)
        screen.saveSetup(state)
        state.putStringArrayList(REFUSED, ArrayList(refused.map { it.name }))
    }

    private fun updateBack() {
        val want = screen.canGoBack
        if (want == backing) return
        if (want) onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, back)
        else onBackInvokedDispatcher.unregisterOnBackInvokedCallback(back)
        backing = want
    }

    override fun onStart() {
        super.onStart()
        // Android can start and immediately stop us behind the keyguard. Leave polling to the service
        // until the screen actually resumes, so a hidden launch can't act on an unfinished pairing.
        if (behindLockScreen()) {
            RecoveryService.lockedLaunch(applicationContext)
        } else showScreen()
    }

    override fun onResume() {
        super.onResume()
        // Android may even resume briefly before it pauses us behind the lock screen.
        if (!active && !behindLockScreen()) showScreen()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !active && !behindLockScreen()) showScreen()
    }

    private fun behindLockScreen(): Boolean {
        val lock = getSystemService(KeyguardManager::class.java)
        return lock?.isKeyguardLocked == true || lock?.isDeviceLocked == true
    }

    private fun showScreen() {
        active = true
        Notices.clear(this)
        loop.show(screen, refused)
        whombatWatch = whombat.observe { pushWhombat() }
        WhombatUsb.owner.execute { runCatching { whombat.load() } }
        handler.post(whombatTick)
        // Android's installer asked the owner to confirm an update: show its own screen, once.
        Updates.confirmation()?.let { runCatching { startActivity(it) } }
    }

    override fun onStop() {
        if (active) loop.hide(screen, isFinishing, isChangingConfigurations)
        active = false
        whombatWatch?.close()
        whombatWatch = null
        handler.removeCallbacks(whombatTick)
        screen.conceal()
        super.onStop()
    }

    private fun refresh() = loop.refresh(force = true)

    /** Whombat over USB, the owner's own action: off the main thread, then the screen shows the outcome. */
    private fun whombatAct(act: WhombatAct) = WhombatUsb.owner.execute {
        runCatching {
            when (act) {
                // The screen offers it only with Use root; checked again here, where it is saved.
                WhombatAct.turnOn -> if (AndroidSettings(applicationContext).read().rootAudio) whombat.turnOn()
                WhombatAct.cancelPairing -> whombat.cancelPairing()
                WhombatAct.turnOff -> whombat.turnOff()
                WhombatAct.newCode -> whombat.newCode()
                WhombatAct.retryTether -> if (whombat.view().on) usb.setEnabled(true) { pushWhombat() }
            }
        }
        pushWhombat()
    }

    /** Reads Whombat over USB and USB tethering off the main thread; the screen redraws only on a change. */
    private fun pushWhombat() {
        if (!whombatQueued.compareAndSet(false, true)) return
        WhombatUsb.owner.execute {
            whombatQueued.set(false)
            val state = runCatching { WhombatUsbScreen.of(whombat.view(), usb.report, usb.enabled()) }.getOrNull()
            if (state != null) handler.post { if (active) screen.showWhombat(state) }
        }
    }

    private fun settings() = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))

    private fun ask(ask: Ask) {
        if (ask in refused) open(settings())
        else requestPermissions(GROUPS.getValue(ask), ask.ordinal + 1)
    }

    /** Allow all: one request with every undecided group; Android shows its prompts in a row. */
    private fun askAll(asks: List<Ask>) {
        val wanted = asks.filter { it !in refused }
        if (wanted.isEmpty()) return
        requestPermissions(wanted.flatMap { GROUPS.getValue(it).toList() }.toTypedArray(), ALL)
    }

    private fun askCamera() {
        if (screen.wizard.cameraRefused) open(settings())
        else requestPermissions(arrayOf(Manifest.permission.CAMERA), CAMERA)
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        val denied = permissions.filterIndexed { i, _ -> results.getOrNull(i) != PackageManager.PERMISSION_GRANTED }.toSet()
        if (results.isNotEmpty()) {
            // Each group asked, alone or with Allow all. After a second refusal Android stops asking: offer its settings.
            for ((ask, group) in GROUPS) {
                if (group.none { it in permissions }) continue
                val no = group.filter { it in denied }
                if (no.isEmpty()) refused -= ask
                else if (no.any { !shouldShowRequestPermissionRationale(it) }) refused += ask
            }
            if (code == CAMERA) {
                screen.wizard.cameraRefused = Manifest.permission.CAMERA in denied &&
                    !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)
            }
        }
        if (active) refresh()
    }

    private fun open(vararg intents: Intent) {
        for (intent in intents) {
            try {
                startActivity(intent)
                return
            } catch (_: ActivityNotFoundException) {
                continue
            } catch (_: SecurityException) {
                // A settings page another app guards: try the next.
                continue
            }
        }
    }

    internal object Memory {
        var requested: Routes? = null
        var reported: Long? = null
        var note: SetupNote? = null
        /**
         * The number of the last note. It starts anywhere, so a screen restored after Android
         * restarted the app never mistakes a new note for one it has seen.
         */
        @Volatile var noteId = Random.nextLong()
        /** Link answered the pending claim in this process. */
        var answered = false
    }

    private companion object {
        const val SHIZUKU = "moe.shizuku.privileged.api"
        const val PLACE = "place"
        const val GUIDE = "guide"
        const val REFUSED = "refused"
        const val ALL = 20
        const val CAMERA = 21
        const val WHOMBAT_TICK_MILLIS = 2_000L
        val GROUPS = mapOf(
            Ask.phone to arrayOf(Manifest.permission.READ_PHONE_STATE),
            Ask.calls to arrayOf(Manifest.permission.CALL_PHONE, Manifest.permission.READ_PHONE_NUMBERS),
            Ask.texts to arrayOf(Manifest.permission.SEND_SMS, Manifest.permission.RECEIVE_SMS),
            Ask.notifications to arrayOf(Manifest.permission.POST_NOTIFICATIONS),
        )
    }
}
