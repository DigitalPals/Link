package nl.digitalpals.link.gateway.pairing

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.util.TimeZone
import nl.digitalpals.link.gateway.NoReply
import nl.digitalpals.link.gateway.Saved
import nl.digitalpals.link.gateway.RecoveryOptions
import nl.digitalpals.link.gateway.RecoverySetting
import nl.digitalpals.link.gateway.State
import nl.digitalpals.link.gateway.UpdatePhase
import nl.digitalpals.link.gateway.contract.Routes
import nl.digitalpals.link.gateway.contract.Selection
import nl.digitalpals.link.gateway.contract.Signal
import nl.digitalpals.link.gateway.pairing.Fixtures.both
import nl.digitalpals.link.gateway.pairing.Fixtures.offline
import nl.digitalpals.link.gateway.pairing.Fixtures.paired
import nl.digitalpals.link.gateway.pairing.Fixtures.release
import nl.digitalpals.link.gateway.pairing.Fixtures.setup
import nl.digitalpals.link.gateway.pairing.Fixtures.updates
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
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class GatewayScreenTest {
    private lateinit var zone: TimeZone
    private lateinit var activity: Activity
    private lateinit var screen: GatewayScreen
    private val calls = mutableListOf<String>()
    private var submitted: Int? = null
    private var savedOptions = RecoveryOptions()

    @Before fun clock() { zone = Fixtures.clock() }
    @After fun restore() = TimeZone.setDefault(zone)

    @Test fun managePixelLocally() {
        start()
        show(paired().copy(helper = Helper.rootRunning, monitoring = true, recovery = RecoveryOptions(automatic = true, rootAudio = true)))
        assertFalse(shown(s(R.string.pixel_paused)))
        screen.open(Place.recovery)
        shoot("management-after")
        button(s(R.string.manage_allow)).performClick()
        assertTrue("manage:true" in calls)
        show(offline().copy(recovery = RecoveryOptions(rootAudio = true), management = ManagementView(allowed = true)))
        shoot("management-allowed")
        button(s(R.string.manage_restore)).performClick()
        assertTrue("manage:false" in calls)
        show(setup().copy(recovery = RecoveryOptions(rootAudio = true), management = ManagementView(restoring = true)))
        screen.open(Place.recovery)
        assertTrue(shown(s(R.string.manage_retry)))
    }

    @Test fun candidatesNeverOfferPixelControlsOrTreatAnUpdateAsAReboot() {
        start()
        show(paired().copy(phone = Fixtures.candidate, helper = Helper.rootRunning, monitoring = true,
            recovery = RecoveryOptions(automatic = true, rootAudio = true),
            boot = BootLog.Start(BootLog.Trigger.replaced, Fixtures.wall, beforeUnlock = true)))
        assertTrue(shown(s(R.string.compat_no_controls)))
        assertFalse(shown(s(R.string.pixel_paused)))
        screen.open(Place.recovery)
        assertFalse(shown(s(R.string.pixel_manual)))
        assertFalse(shown(s(R.string.manage_allow)))
        screen.openGuide(Guide.restart)
        assertTrue(shown(s(R.string.ar_not_started)))
        assertFalse(shown(s(R.string.ar_off)))
        assertTrue(shown(s(R.string.compat_ready)))
        screen.openWizard(Page.test, Origin.row)
        button(s(R.string.compat_preview)).performClick()
        shoot("compatibility-preview", checkNotNull(screen.dialog))
    }

    @Test fun pixelControlsAfterAnAndroidUpgrade() {
        start()
        AndroidBackups(activity).save(Profile.media, Backup(mapOf("media" to 12), complete = true))
        val control = PixelManagement(activity, SmsRuntime.pairing(activity), null, { false }, phone = Fixtures.upgradedPixel) {}
        val upgraded = paired().copy(phone = Fixtures.upgradedPixel, helper = Helper.rootRunning, monitoring = true,
            recovery = RecoveryOptions(automatic = true, rootAudio = true), management = control.view())
        show(upgraded)
        assertTrue(shown(s(R.string.sum_ready_both)))
        assertTrue(shown(s(R.string.pixel_unverified)))
        assertEquals(1, screen.board?.badge)
        shoot("upgrade-status")
        button(s(R.string.pixel_review)).performClick()
        idle()
        assertEquals(Place.recovery, screen.place)
        assertEquals(Focus.pixelControls, screen.landed)
        assertTrue(shown(s(R.string.pixel_checks)))
        assertTrue(shown(s(R.string.pixel_backup)))
        assertFalse(shown(s(R.string.nothing_needs)))
        assertFalse(shown(s(R.string.manage_allow)) || shown(s(R.string.manage_retry)) || shown(s(R.string.manage_restore)))
        shoot("upgrade-recovery")
        button(s(R.string.pixel_open_settings)).performClick()
        assertEquals("settings", calls.last())
        assertTrue(screen.back())
        show(offline().copy(phone = Fixtures.upgradedPixel, management = control.view()))
        assertTrue(shown(s(R.string.pixel_paused)) && shown(s(R.string.sum_offline_title)))
        show(early(setup()).copy(phone = Fixtures.upgradedPixel, management = control.view(),
            note = SetupNote.ended, noteId = 1))
        assertEquals(Page.sim, screen.wizard.page)
        shoot("upgrade-unpaired")
        button(s(R.string.pixel_review)).performClick()
        assertTrue(shown(s(R.string.pixel_backup)))
        assertFalse(calls.any { it.startsWith("manage:") })
    }

    @Test fun unverifiedAndroidStillWarnsWithoutClaimingABackup() {
        start(night = true, scale = 1.3f)
        show(paired().copy(phone = Fixtures.upgradedPixel))
        layout()
        audit()
        assertTrue(shown(s(R.string.pixel_paused)))
        button(s(R.string.pixel_review)).performClick()
        layout()
        audit()
        assertTrue(shown(s(R.string.pixel_checks)))
        assertFalse(shown(s(R.string.pixel_backup)))
        assertTrue(screen.back())
        assertTrue(shown(s(R.string.pixel_paused)))
    }

    @Test fun simIdentitySurvivesSlotMovement() {
        assertEquals(Selection.matched, selection(7, listOf(Choice(9, 0), Choice(7, 1))))
        assertEquals(Selection.changed, selection(7, listOf(Choice(9, 0))))
        assertEquals(Selection.missing, selection(7, emptyList()))
        assertEquals(Selection.unverified, selection(7, null))
        assertEquals(Selection.unverified, selection(7, listOf(Choice(7, 0), Choice(7, 1))))
    }

    private fun start(night: Boolean = false, scale: Float = 1f) {
        if (night) RuntimeEnvironment.setQualifiers("+night")
        if (scale != 1f) RuntimeEnvironment.setFontScale(scale)
        activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        screen = GatewayScreen(activity, object : Actions {
            override fun refresh() { calls += "refresh" }
            override fun submit(input: ByteArray, subscription: Int) {
                assertEquals(Fixtures.INVITATION, input.decodeToString())
                submitted = subscription
            }
            override fun startOver() { calls += "startOver" }
            override fun forget(shown: Boolean?) { calls += "forget:$shown" }
            override fun ask(ask: Ask) { calls += "ask:$ask" }
            override fun openWifi() { calls += "wifi" }
            override fun openShizuku() { calls += "shizuku" }
            override fun allowShizuku() { calls += "allowShizuku" }
            override fun copy(report: String) { calls += "copy" }
            override fun recovery(setting: RecoverySetting, enabled: Boolean) {
                savedOptions = savedOptions.with(setting, enabled)
            }
            override fun dismiss() { calls += "dismiss" }
            override fun moved() { calls += "moved" }
            override fun choose(choice: CallsChoice) { calls += "choose:$choice" }
            override fun startByItself(on: Boolean) { calls += "start:$on" }
            override fun askAll(asks: List<Ask>) { calls += "askAll:$asks" }
            override fun askCamera() { calls += "camera" }
            override fun openBattery() { calls += "battery" }
            override fun openAndroidSettings() { calls += "settings" }
            override fun openSecurity() { calls += "security" }
            override fun mark(step: Step) { calls += "mark:$step" }
            override fun endTest(end: TestEnd) { calls += "test:$end" }
            override fun allowUpdates() { calls += "allowUpdates" }
            override fun managePixel(on: Boolean) { calls += "manage:$on" }
            override fun spamLabels() { calls += "spamLabels" }
            override fun pairUsb(shown: WhombatUsbView) { calls += "usb:${shown.attachment}" }
            override fun whombat(act: WhombatAct) { calls += "whombat:$act" }
            override fun revealCode() { calls += "reveal" }
        })
        activity.setContentView(screen)
        // As the Pixel starts: Whombat over USB off.
        screen.showWhombat(whombat(WhombatState.off))
    }

    /** Whombat over USB and USB tethering as the activity pushes them. */
    private fun whombat(state: WhombatState, generation: Long = 1, seen: Boolean = false, connected: Boolean = false,
        contact: Long? = null, tetherOn: Boolean = state == WhombatState.on, phase: UsbPhase = UsbPhase.waitingForUsb,
        upstream: Upstream? = null, adb: Boolean? = false, failure: WhombatFailure? = null) =
        WhombatUsbScreen(WhombatUsbView(state, generation, seen, contact, connected, failure), tetherOn, checked = true,
            phase = if (tetherOn) phase else UsbPhase.off, tethered = upstream != null, upstream = upstream ?: Upstream.none,
            answer = null, adb = adb)

    private fun whombatSwitch() = screen.all().single { it.isShown && it.getTag(R.id.gw_target) == "whombat" }

    /** What ends Recovery's Whombat over USB row: a chevron alone, or the state's disc and then the chevron. */
    private fun whombatRowEnd(): List<View> {
        val row = screen.all().single { it.isShown && it.getTag(R.id.gw_target) == Guide.whombat } as ViewGroup
        val end = row.getChildAt(row.childCount - 1)
        return if (end is ViewGroup) (0 until end.childCount).map { end.getChildAt(it) } else listOf(end)
    }

    private fun dialogText(dialog: AlertDialog) = checkNotNull(dialog.window).decorView.all()
        .filterIsInstance<TextView>().map { it.text.toString() }

    /** Steps 1 to 4 done with root, so the wizard resumes at the SIM step. */
    private fun early(f: Facts) = f.copy(done = setOf(Step.root, Step.permissions, Step.battery, Step.startByItself),
        choice = CallsChoice.root)

    /** The wizard's Continue (Finish on step 7): the right-hand button of its action bar. */
    private fun cont() = screen.all().filterIsInstance<Button>().single { it.isShown && it.getTag(R.id.gw_target) == "continue" }

    private fun simOption(n: Int = 1, kind: Int = R.string.sim_physical) =
        screen.all().first { it.isShown && it.contentDescription == "${s(R.string.sim_name, n)}, ${s(kind)}" }

    private fun tick() = screen.all().filterIsInstance<CheckBox>().single { it.isShown }

    private fun show(facts: Facts) {
        screen.show(Dashboard(facts, activity.resources, "nl.digitalpals.link.gateway"))
        idle()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun View.all(): List<View> = listOf(this) + if (this is ViewGroup)
        (0 until childCount).flatMap { getChildAt(it).all() } else emptyList()

    private fun texts(view: View = screen) = view.all().filter { it.isShown }.flatMap {
        listOfNotNull((it as? TextView)?.takeIf { v -> v !is EditText }?.text?.toString(), it.contentDescription?.toString())
    }

    private fun shown(text: String) = texts().any { it.contains(text) }
    private fun s(id: Int, vararg args: Any) = activity.getString(id, *args)
    private fun button(text: String) = screen.all().filterIsInstance<Button>().single { it.isShown && it.text == text }
    private fun row(spoken: String) = screen.all().first { it.isShown && it.contentDescription?.startsWith(spoken) == true }

    private fun layout() {
        screen.measure(View.MeasureSpec.makeMeasureSpec(W, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(H, View.MeasureSpec.EXACTLY))
        screen.layout(0, 0, W, H)
    }

    /** Lays out at the Pixel size the tests use, checks it, and saves a picture when asked. */
    private fun shoot(name: String, dialog: AlertDialog? = null) {
        layout()
        audit()
        val secrets = listOf(Fixtures.SUBSCRIPTION.toString(), Fixtures.NUMBER, Fixtures.MESSAGE, Fixtures.ADDRESS, Fixtures.INVITATION)
        texts().forEach { text -> secrets.forEach { assertFalse("$it on $name", text.contains(it)) } }
        if (!name.startsWith("setup-compare")) assertFalse(texts().any { it.contains(Fixtures.CODE.take(4)) })
        // Whombat over USB's code: only on its own card, once the owner chose to show it.
        if (name != "whombat-code") assertFalse(name, texts().any { it.contains(Fixtures.WHOMBAT_CODE.take(4)) })
        dialog?.let { assertFalse(dialogText(it).any { text -> text.contains(Fixtures.WHOMBAT_CODE.take(4)) }) }
        val dir = System.getProperty("gateway.shots") ?: return
        val bitmap = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        screen.draw(canvas)
        if (dialog != null) {
            canvas.drawColor(if (Palette.of(activity).dark) 0x8C000000.toInt() else 0x52000000)
            val decor = checkNotNull(dialog.window).decorView
            val margin = 72
            decor.measure(View.MeasureSpec.makeMeasureSpec(W - 2 * margin, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(H, View.MeasureSpec.AT_MOST))
            decor.layout(0, 0, decor.measuredWidth, decor.measuredHeight)
            canvas.save()
            canvas.translate(margin.toFloat(), (H - decor.measuredHeight) / 2f)
            decor.draw(canvas)
            canvas.restore()
        }
        val theme = if (Palette.of(activity).dark) "dark" else "light"
        File(dir, "$name-$theme.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    /** Touch targets of 48 dp, labels on icon-only controls, decorative icons, headings. */
    private fun audit() {
        val dp = activity.resources.displayMetrics.density
        val views = screen.all().filter { it.isShown }
        for (view in views.filter { it.isClickable && !(it is TextView && it.isTextSelectable) }) {
            val name = view.contentDescription ?: (view as? TextView)?.text
            assertTrue("$name is ${view.height / dp} dp high", view.height >= (48 * dp).toInt())
            assertTrue("$name is ${view.width / dp} dp wide", view.width >= (48 * dp).toInt())
            val words = view.all().any { it is TextView && it.text.isNotBlank() }
            // A visible label tied with labelFor names a field, as TalkBack reads it.
            val labelled = view.id != View.NO_ID && views.any { it is TextView && it.labelFor == view.id && it.text.isNotBlank() }
            if (!words && !labelled) assertFalse("unlabelled ${view.javaClass.simpleName}", view.contentDescription.isNullOrBlank())
        }
        // Icons are decorative: the row, button or chip around them carries the words.
        views.filterIsInstance<ImageView>().forEach {
            assertTrue(it.importantForAccessibility in setOf(View.IMPORTANT_FOR_ACCESSIBILITY_NO,
                View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS))
        }
        assertTrue(views.filterIsInstance<TextView>().any { it.isAccessibilityHeading })
    }

    private fun scenes(night: Boolean) {
        start(night)
        // The wizard's SIM step: phone access first.
        show(early(setup(phone = false)))
        assertEquals(Page.sim, screen.wizard.page)
        assertTrue(shown(s(R.string.wz_sim_phone)))
        button(s(R.string.act_allow_phone)).performClick()
        assertEquals("ask:phone", calls.last())
        assertFalse(cont().isEnabled)
        shoot("setup-phone-access")
        // Wi-Fi off, and then on a network without a home address.
        show(early(setup(wifi = Wifi.off)))
        assertTrue(shown(s(R.string.wz_wifi_off)))
        button(s(R.string.act_open_wifi)).performClick()
        assertEquals("wifi", calls.last())
        shoot("setup-wifi-off")
        show(early(setup(wifi = Wifi.notHome)))
        assertTrue(shown(s(R.string.wz_wifi_vpn)))
        shoot("setup-wifi-not-home")
        // The one active SIM, then the invitation, typed instead of scanned.
        show(early(setup(choices = listOf(Choice(Fixtures.SUBSCRIPTION, 0), Choice(40001, 1, embedded = true)))))
        assertTrue(shown(s(R.string.sim_esim)))
        assertFalse(cont().isEnabled)
        simOption().performClick()
        shoot("setup-sim")
        tick().performClick()
        cont().performClick()
        assertEquals(Page.scan, screen.wizard.page)
        assertEquals("mark:simAndWifi", calls.last { it.startsWith("mark:") })
        button(s(R.string.wz_type)).performClick()
        assertTrue(shown(s(R.string.link_hidden)))
        val field = screen.all().filterIsInstance<EditText>().single()
        assertFalse(field.isSaveEnabled)
        assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS, field.importantForAutofill)
        // Typed in the short groups the Link app shows: the spaces are dropped on submit.
        val typed = Fixtures.INVITATION.chunked(4).joinToString(" ")
        field.setText(typed)
        // A check while typing keeps what was typed.
        show(early(setup(choices = listOf(Choice(Fixtures.SUBSCRIPTION, 0), Choice(40001, 1, embedded = true)))))
        assertSame(field, screen.all().filterIsInstance<EditText>().single())
        assertEquals(typed, field.text.toString())
        // The invitation comes from the Link app, typed on this Pixel's own keyboard. The root command
        // belongs only in the pair-again guide.
        assertTrue(shown(s(R.string.wz_type_text)) && !shown(s(R.string.cmd_revoke)))
        shoot("setup-invitation")
        button(s(R.string.act_pair)).performClick()
        assertEquals(Fixtures.SUBSCRIPTION, submitted)
        assertTrue(field.text.isEmpty())
        assertTrue(screen.claiming)
        screen.claiming = false
        show(early(setup()).copy(note = SetupNote.invalid))
        assertTrue(shown(s(R.string.link_invalid_lead)))
        // Confirm in the Link app.
        show(early(setup()).copy(saved = Saved.pending, state = State.pending, slot = 1, answered = true, comparison = Fixtures.CODE))
        assertTrue(shown(s(R.string.wz_confirm_title)) && shown(s(R.string.wz_confirm_text)) && shown(s(R.string.compare_wait)))
        assertTrue(shown("3f9a 0c1e") && shown("77b2 d4e8"))
        assertTrue(shown("3 f 9 a, 0 c 1 e, 7 7 b 2, d 4 e 8"))
        shoot("setup-compare")
        button(s(R.string.act_start_over)).performClick()
        assertEquals("startOver", calls.last { it != "moved" })
        // A new pairing chooses and confirms its SIM again.
        assertEquals(Page.sim, screen.wizard.page)
        screen.conceal()
        assertFalse(texts().any { it.contains("3f9a") })
        // Status: just paired, both off at Link.
        show(paired(Routes.OFF).copy(permissions = Fixtures.all.copy(texts = false), helper = Helper.running))
        screen.open(Place.status)
        assertTrue(shown(s(R.string.sum_paired_title)))
        assertTrue(shown(s(R.string.d_text_permission_first)))
        shoot("status-just-paired")
        // Status: ready, then partly working, then offline.
        show(paired())
        assertTrue(row(s(R.string.row_calling)).contentDescription.contains(s(R.string.chip_ready).lowercase()))
        shoot("status-ready")
        show(paired(eligible = Routes(false, true)).copy(helper = Helper.notRunning, control = null))
        assertTrue(shown(s(R.string.sum_calls_paused)))
        assertEquals(activity.resources.getQuantityString(R.plurals.recovery_badge, 1, 1),
            screen.all().first { it.contentDescription?.startsWith(s(R.string.place_recovery)) == true }.contentDescription)
        shoot("status-partly")
        show(offline())
        assertTrue(shown(s(R.string.sum_retry, "40 s")))
        shoot("status-offline")
        // Setup after pairing: the seven steps, with what needs the owner on top.
        show(paired().copy(permissions = Permissions(phone = true), helper = Helper.notRunning, control = null))
        screen.open(Place.setup)
        assertTrue(shown(s(R.string.wz_finish_title)))
        assertTrue(shown(activity.resources.getQuantityString(R.plurals.wz_finish_text, 3, 3)))
        shoot("setup-access")
        show(paired().copy(choice = CallsChoice.shizuku, power = Power(), recovery = RecoveryOptions(automatic = true),
            testEnd = TestEnd.finished))
        assertFalse(shown(s(R.string.wz_finish_title)))
        assertTrue(shown(s(R.string.wz_root_row_shizuku)) && shown(s(R.string.wz_sim_paired, 1)) && shown(s(R.string.wz_test_row_done)))
        shoot("setup-complete")
        // Recovery, its guides and the report.
        show(paired(eligible = Routes(false, true)).copy(helper = Helper.notRunning, control = null,
            permissions = Fixtures.all.copy(notifications = false)))
        screen.open(Place.recovery)
        assertTrue(shown(s(R.string.rec_shizuku_title)))
        assertTrue(shown(s(R.string.rec_notify_title)))
        shoot("recovery")
        screen.openGuide(Guide.offline)
        show(offline())
        assertTrue(shown(s(R.string.off_since, "20:51")))
        // Offline: no removal here, since removing deletes texts still waiting for Link.
        assertTrue(shown(s(R.string.off_s2_text)) && !shown(s(R.string.pa_s2_where)) && !shown(s(R.string.cmd_revoke)))
        shoot("recovery-offline")
        // After a restart: the record of the last start, and where to look when something stays off.
        screen.openGuide(Guide.restart)
        show(paired().copy(helper = Helper.notRunning, control = null))
        assertTrue(shown(s(R.string.ar_not_started)))
        shoot("recovery-restart")
        val restarted = BootLog.Start(BootLog.Trigger.locked_boot, Fixtures.wall - 2 * 60_000, beforeUnlock = true,
            callsSince = Fixtures.wall - 60_000, textsSince = Fixtures.wall, callsBeforeUnlock = true, unlockedAt = Fixtures.wall)
        show(paired().copy(helper = Helper.rootRunning, choice = CallsChoice.root, recovery = RecoveryOptions(true, true),
            monitoring = true, boot = restarted))
        assertTrue(shown(s(R.string.ar_started_before, "21:02")))
        assertTrue(shown(s(R.string.ar_helper_root_ok)))
        // Calls came back before the first unlock, texts at it.
        assertTrue(shown(s(R.string.ar_calls_since_before, "21:03")))
        assertTrue(shown(s(R.string.ar_texts_since, "21:04")))
        shoot("recovery-options")
        // Texts that dropped after the unlock and came back later: since then, never “since the first unlock”.
        show(paired().copy(helper = Helper.rootRunning, choice = CallsChoice.root, recovery = RecoveryOptions(true, true),
            monitoring = true, boot = restarted.copy(textsSince = Fixtures.wall + 60 * 60_000)))
        assertTrue(shown(s(R.string.ar_texts_since_plain, "22:04")))
        assertFalse(shown(s(R.string.ar_texts_since, "22:04")))
        show(paired().copy(helper = Helper.rootRunning, choice = CallsChoice.root, recovery = RecoveryOptions(true, true),
            monitoring = true, boot = restarted))
        // Its switches moved to Setup: Nothing started opens Start by itself alone, and Back returns here.
        row(s(R.string.ar_nothing)).performClick()
        assertEquals(Page.startByItself, screen.wizard.page)
        screen.all().first { it.isShown && it.getTag(R.id.gw_target) == "start" }.performClick()
        assertEquals("start:false", calls.last())
        assertTrue(screen.back())
        assertNull(screen.wizard.page)
        assertEquals(Guide.restart, screen.guide)
        row(s(R.string.ar_pin)).performClick()
        assertEquals("security", calls.last())
        screen.openGuide(Guide.report)
        show(paired(eligible = Routes(false, true)).copy(helper = Helper.notRunning, control = null,
            permissions = Fixtures.all.copy(notifications = false)))
        assertTrue(shown("Calls: on at Link, paused"))
        button(s(R.string.act_copy)).performClick()
        assertEquals("copy", calls.last())
        shoot("recovery-report")
        screen.openGuide(Guide.pairAgain)
        show(paired())
        // Removal in the Link app's Settings › Gateway; as root on Link when the app can't reach it.
        assertTrue(shown(s(R.string.pa_s2)) && shown(s(R.string.pa_s2_where)) && shown(s(R.string.cmd_revoke)))
        shoot("recovery-pair-again")
        button(s(R.string.act_forget)).performClick()
        val dialog = checkNotNull(screen.dialog)
        assertTrue(dialog.isShowing)
        assertTrue(texts(dialog.window!!.decorView).contains(s(R.string.fg_nothing)))
        shoot("recovery-forget", dialog)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertEquals("forget:false", calls.last())
    }

    /** Each way pairing can fail or end, in both themes: typed and scanned. */
    private fun failures(night: Boolean) {
        start(night)
        val two = listOf(Choice(Fixtures.SUBSCRIPTION, 0), Choice(40001, 1, embedded = true))
        val base = early(setup(choices = two))
        show(base)
        chooseSim()
        button(s(R.string.wz_type)).performClick()
        // Typed: each as the claim returns it, with the field and Pair with Link still there.
        for ((answer, lead, name) in listOf(
            Triple(base.copy(state = State.invalidInvite, note = SetupNote.invalid, noteId = 1), R.string.link_invalid_lead, "setup-invalid"),
            Triple(base.copy(state = State.rejected, note = SetupNote.declined, noteId = 2), R.string.link_declined_lead, "setup-declined"),
            Triple(base.copy(state = State.storageError, note = SetupNote.storage, noteId = 3), R.string.link_storage_lead, "setup-storage"),
        )) {
            show(answer)
            assertEquals(name, Page.scan, screen.wizard.page)
            assertTrue(name, shown(s(lead)))
            val next = mapOf(R.string.link_invalid_lead to R.string.link_invalid, R.string.link_declined_lead to R.string.link_declined,
                R.string.link_storage_lead to R.string.link_storage).getValue(lead)
            assertTrue(name, shown(s(next)))
            assertTrue(name, button(s(R.string.act_pair)).isEnabled)
            assertEquals(name, 1, screen.all().filterIsInstance<EditText>().count { it.isShown })
            shoot(name)
        }
        // Scanned: one card per cause, with Scan again and Type it instead.
        button(s(R.string.wz_scan_instead)).performClick()
        show(base.copy(state = State.rejected, note = SetupNote.declined, noteId = 4, camera = true))
        assertTrue(shown(s(R.string.link_declined)))
        shoot("scan-declined")
        button(s(R.string.wz_scan_again)).performClick()
        assertTrue(shown(s(R.string.wz_looking)))
        // Link never answered the claim: the connection timed out, or the server wasn't Link.
        for ((why, title, name) in listOf(NoReply.noAnswer to R.string.wz_no_answer_title to "scan-no-answer",
            NoReply.notLink to R.string.wz_not_link_title to "scan-not-link").map { Triple(it.first.first, it.first.second, it.second) }) {
            show(base.copy(saved = Saved.pending, state = State.retry, slot = 1, noReply = why, camera = true))
            assertTrue(name, shown(s(title)) && shown(s(R.string.wz_once)))
            assertFalse(name, texts().any { it.contains(Fixtures.ADDRESS) })
            shoot(name)
        }
        calls.clear()
        button(s(R.string.wz_scan_again)).performClick()
        // That claim ends here; the SIM stays chosen for the next scan.
        assertEquals(listOf("startOver"), calls.filter { it == "startOver" })
        show(base.copy(camera = true))
        assertEquals(Page.scan, screen.wizard.page)
        assertTrue(shown(s(R.string.wz_looking)))
        // Part of the pairing was saved: clear it first, then choose the SIM again.
        show(base.copy(state = State.storageError, saved = Saved.unreadable, note = SetupNote.storage, noteId = 5))
        assertTrue(shown(s(R.string.link_storage_lead).trimEnd('.')))
        assertTrue(shown(s(R.string.link_storage_half)))
        shoot("setup-storage-half")
        button(s(R.string.act_start_over)).performClick()
        assertEquals("startOver", calls.last { it != "moved" })
        show(base)
        assertEquals(Page.sim, screen.wizard.page)
        assertFalse(cont().isEnabled)
        assertFalse(tick().isChecked)
        // The chosen SIM wasn't active when Link was asked: back to the SIM step.
        chooseSim()
        show(base.copy(note = SetupNote.sim, noteId = 6))
        assertEquals(Page.sim, screen.wizard.page)
        assertTrue(shown(s(R.string.sim_gone)))
        shoot("setup-sim-gone")
        // Link ended the pairing, or the SIM changed: the SIM step says why at the top.
        for ((note, banner, name) in listOf(
            Triple(SetupNote.ended, R.string.banner_ended, "setup-ended"),
            Triple(SetupNote.simChanged, R.string.banner_sim, "setup-sim-changed"),
        )) {
            start(night)
            show(paired())
            show(early(setup()).copy(note = note, noteId = 7))
            assertEquals(Page.sim, screen.wizard.page)
            assertTrue(name, shown(s(banner)))
            shoot(name)
        }
    }

    @Test fun aNewPairingChoosesAndConfirmsTheSimAgain() {
        start()
        val two = listOf(Choice(Fixtures.SUBSCRIPTION, 0), Choice(40001, 1, embedded = true))
        fun simStepOpen() {
            assertEquals(Page.sim, screen.wizard.page)
            assertFalse(cont().isEnabled)
            assertFalse(tick().isChecked)
        }
        show(early(setup(choices = two)))
        chooseSim()
        // Start over while comparing.
        show(early(setup(choices = two)).copy(saved = Saved.pending, state = State.pending, slot = 1, answered = true,
            comparison = Fixtures.CODE))
        button(s(R.string.act_start_over)).performClick()
        show(early(setup(choices = two)))
        simStepOpen()
        // Forget a working pairing: the wizard opens again, and even with one SIM the next pairing confirms it.
        chooseSim()
        show(paired())
        screen.openGuide(Guide.pairAgain)
        screen.confirmForget()
        checkNotNull(screen.dialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        show(early(setup()))
        simStepOpen()
        // Link ends a pairing: the same.
        chooseSim()
        show(paired())
        show(early(setup()).copy(note = SetupNote.ended, noteId = 1))
        simStepOpen()
    }

    private fun chooseSim() {
        simOption().performClick()
        tick().performClick()
        cont().performClick()
        assertEquals(Page.scan, screen.wizard.page)
        assertTrue(screen.all().filterIsInstance<CheckBox>().none { it.isShown })
    }

    @Test fun linkEndingOnTheFirstCheckAfterRotationStillAsksForTheSimAgain() {
        val two = listOf(Choice(Fixtures.SUBSCRIPTION, 0), Choice(40001, 1, embedded = true))
        start()
        show(early(setup(choices = two)))
        chooseSim()
        val turned = android.os.Bundle().also { screen.saveSetup(it) }
        // A new screen, as after rotation, whose first check finds the pairing ended.
        start()
        screen.restoreSetup(turned)
        screen.restore(Place.status.name, null)
        assertEquals(Page.scan, screen.wizard.page)
        show(early(setup(choices = two)).copy(note = SetupNote.ended, noteId = 4))
        assertEquals(Page.sim, screen.wizard.page)
        assertTrue(shown(s(R.string.banner_ended)))
        assertFalse(cont().isEnabled)
        assertFalse(tick().isChecked)
        // Choose again and turn once more: the same ending isn't acted on twice.
        chooseSim()
        val again = android.os.Bundle().also { screen.saveSetup(it) }
        start()
        screen.restoreSetup(again)
        screen.restore(Place.status.name, null)
        show(early(setup(choices = two)).copy(note = SetupNote.ended, noteId = 4))
        assertEquals(Page.scan, screen.wizard.page)
        assertTrue(screen.all().filterIsInstance<CheckBox>().none { it.isShown })
        // The chosen SIM wasn't active, found on the first check after a turn: choose again.
        start()
        screen.restoreSetup(again)
        screen.restore(Place.status.name, null)
        show(early(setup(choices = two)).copy(state = State.missingSim, note = SetupNote.sim, noteId = 5))
        assertEquals(Page.sim, screen.wizard.page)
        assertTrue(shown(s(R.string.sim_gone)))
        assertFalse(cont().isEnabled)
    }

    @Test fun noCodeUntilLinkAnswers() {
        val two = listOf(Choice(Fixtures.SUBSCRIPTION, 0), Choice(40001, 1, embedded = true))
        start()
        show(early(setup(choices = two)))
        chooseSim()
        // The claim was sent and saved, but its answer never arrived.
        show(early(setup(choices = two)).copy(saved = Saved.pending, state = State.retry, slot = 1, nextCheck = 40_000))
        assertTrue(shown(s(R.string.compare_offline, "40 s")))
        assertFalse(shown(s(R.string.wz_confirm_title)))
        assertTrue(button(s(R.string.act_start_over)).isEnabled)
        shoot("setup-asking")
        show(early(setup(choices = two)).copy(saved = Saved.pending, state = State.pending, slot = 1))
        assertTrue(shown(s(R.string.wz_scan_read)))
        screen.open(Place.status)
        assertTrue(shown(s(R.string.px_link_asking)))
        // Link answers on a later check: now the code.
        show(early(setup(choices = two)).copy(saved = Saved.pending, state = State.pending, slot = 1, answered = true,
            comparison = Fixtures.CODE))
        assertTrue(shown(s(R.string.sum_pending_text)))
        screen.openSetup()
        assertEquals(Page.scan, screen.wizard.page)
        assertTrue(shown(s(R.string.wz_confirm_title)))
        assertTrue(shown("3f9a"))
    }

    @Test fun setupFailuresLight() = failures(night = false)

    @Test fun setupFailuresDark() = failures(night = true)

    @Test fun tapsBeforeTheNextCheckSendTheLastChoice() {
        start()
        show(paired().copy(choice = CallsChoice.root, helper = Helper.rootRunning, recovery = RecoveryOptions(true, true)))
        screen.openWizard(Page.startByItself, Origin.row)
        // The switch shows what is saved: two taps before the next check both ask for the same thing.
        val switch = screen.all().first { it.isShown && it.getTag(R.id.gw_target) == "start" }
        switch.performClick()
        switch.performClick()
        assertEquals(listOf("start:false", "start:false"), calls.filter { it.startsWith("start:") })
        // Step 1: another choice, then another, before any check: each goes out in order, the last one wins.
        screen.openWizard(Page.root, Origin.row)
        show(paired().copy(choice = CallsChoice.textsOnly, recovery = RecoveryOptions(true, false)))
        calls.clear()
        screen.all().first { it.isShown && it.getTag(R.id.gw_target) == CallsChoice.shizuku }.performClick()
        screen.all().first { it.isShown && it.getTag(R.id.gw_target) == CallsChoice.root }.performClick()
        assertEquals(listOf("choose:shizuku", "choose:root"), calls)
        // Continue twice in a row moves one step only.
        show(early(setup()))
        screen.openWizard(Page.permissions)
        show(early(setup()))
        val next = cont()
        next.performClick()
        next.performClick()
        assertEquals(Page.battery, screen.wizard.page)
    }

    @Test fun rootIsOfferedWheneverItIsAvailableEvenWhenShizukuRuns() {
        start()
        show(paired().copy(rootOffered = false, choice = null))
        screen.openWizard(Page.root, Origin.row)
        assertTrue(shown(s(R.string.wz_root_use_none)))
        // A rooted Pixel with unrooted Shizuku running: calls work, and root is on offer.
        show(paired().copy(rootOffered = true, rootBlocked = false, choice = CallsChoice.shizuku))
        assertTrue(shown(s(R.string.wz_using_shizuku)))
        button(s(R.string.wz_root_use)).performClick()
        assertEquals("choose:root", calls.last())
        show(paired().copy(rootOffered = true, choice = null))
        assertTrue(shown(s(R.string.wz_root_use_line)))
        screen.all().first { it.isShown && it.getTag(R.id.gw_target) == CallsChoice.root }.performClick()
        assertEquals("choose:root", calls.last())
        // Never during a call.
        calls.clear()
        show(paired().copy(rootOffered = true, choice = null, inCall = true))
        assertTrue(shown(s(R.string.rs_busy)))
        screen.all().first { it.isShown && it.getTag(R.id.gw_target) == CallsChoice.root }.performClick()
        assertTrue(screen.all().filterIsInstance<Button>().none { it.isShown && it.text == s(R.string.wz_texts_only) })
        assertTrue(calls.none { it.startsWith("choose:") })
    }

    /** Root is chosen in Setup, so turning it off points there, and Back returns to where it was. */
    @Test fun rootTurnedOffOpensRootAccessAndBackReturns() {
        start()
        show(paired().copy(rootBlocked = true, rootOffered = true, choice = CallsChoice.shizuku))
        screen.open(Place.recovery)
        assertTrue(shown(s(R.string.rs_root_action)))
        button(s(R.string.act_root_access)).performClick()
        assertEquals(Page.root, screen.wizard.page)
        assertTrue(shown(s(R.string.wz_using_shizuku)))
        assertTrue(screen.back())
        assertNull(screen.wizard.page)
        assertEquals(Place.recovery, screen.place)
    }

    @Test fun rootThatDidNotStartOffersAskingAgainNotShizuku() {
        for (night in listOf(false, true)) {
            start(night)
            val root = paired().copy(helper = Helper.rootFailed, rootOffered = true, control = null,
                recovery = RecoveryOptions(automatic = true, rootAudio = true), monitoring = true)
            show(root)
            screen.open(Place.status)
            assertTrue(shown(s(R.string.d_root)))
            shoot("root-status")
            screen.open(Place.recovery)
            assertTrue(shown(s(R.string.rec_root_title)))
            assertFalse(shown(s(R.string.act_open_shizuku)))
            calls.clear()
            button(s(R.string.act_ask_again)).performClick()
            assertEquals(listOf("allowShizuku"), calls)
            shoot("root-recovery")
            screen.openGuide(Guide.restart)
            show(root.copy(choice = CallsChoice.root))
            assertTrue(shown(s(R.string.ar_helper_root)) && shown(s(R.string.ar_helper_root_failed)))
            assertFalse(shown(s(R.string.act_open_shizuku)))
            shoot("root-restart")
            // Starting is not a failure, and Shizuku carrying calls instead is said as such.
            show(root.copy(choice = CallsChoice.root, helper = Helper.starting))
            assertTrue(shown(s(R.string.ar_helper_starting)) && !shown(s(R.string.ar_helper_root_failed)))
            show(root.copy(choice = CallsChoice.root, helper = Helper.running, control = true))
            assertTrue(shown(s(R.string.ar_helper_root_shizuku)))
            show(root.copy(choice = CallsChoice.root))
            // Calls stay off: Setup › Root access says why. Asking again, or Shizuku, is the owner's choice.
            row(s(R.string.ar_calls_off)).performClick()
            assertEquals(Page.root, screen.wizard.page)
            assertTrue(shown(s(R.string.wz_root_failed)) && shown(s(R.string.wz_root_restart)))
            assertTrue(calls.none { it.startsWith("choose:") })
            button(s(R.string.wz_root_again)).performClick()
            assertEquals(2, calls.count { it == "allowShizuku" })
            shoot("wizard-root-failed")
            // While root starts there is nothing to tap: the root manager shows its own prompt.
            show(root.copy(choice = CallsChoice.root, helper = Helper.starting))
            assertTrue(shown(s(R.string.wz_root_asking_title)))
            assertTrue(screen.all().filterIsInstance<Button>().none { it.isShown && it.text == s(R.string.wz_root_again) })
            assertFalse(cont().isEnabled)
            assertTrue(screen.back())
            assertEquals(Guide.restart, screen.guide)
        }
    }

    @Test fun rootRunningShowsRootAcrossStatusSetupRestartGuideAndReport() {
        for (night in listOf(false, true)) {
            start(night)
            val root = paired().copy(helper = Helper.rootRunning, rootOffered = true,
                recovery = RecoveryOptions(automatic = true, rootAudio = true), monitoring = true)
            show(root)
            screen.open(Place.status)
            assertTrue(shown(s(R.string.px_root)))
            assertTrue(shown(s(R.string.px_root_running)))
            assertFalse(shown("Shizuku"))
            shoot("root-running-status")

            screen.open(Place.setup)
            show(root.copy(choice = CallsChoice.root))
            assertTrue(shown(s(R.string.wz_root_row_root)))
            assertFalse(shown("Shizuku"))
            // Step 1 alone: the helper as root, call control set, the phone app unchanged.
            screen.openWizard(Page.root, Origin.row)
            show(root.copy(choice = CallsChoice.root, prepared = Prepared(control = true, dialerKept = true)))
            assertTrue(shown(s(R.string.wz_root_works)) && shown(s(R.string.wz_helper_root)) && shown(s(R.string.wz_phone_app_same)))
            // Opened alone, it offers the move away from root; nothing else mentions Shizuku.
            assertTrue(button(s(R.string.wz_root_shizuku)).isShown)
            assertFalse(shown(s(R.string.wz_using_shizuku)) || shown(s(R.string.wz_shizuku_warn)))
            assertTrue(cont().isEnabled)
            shoot("wizard-root-works")
            cont().performClick()
            assertEquals("mark:root", calls.last { it.startsWith("mark:") })
            assertNull(screen.wizard.page)
            assertEquals(Place.setup, screen.place)

            screen.openGuide(Guide.restart)
            show(root.copy(choice = CallsChoice.root, control = null))
            assertTrue(shown(s(R.string.ar_helper_root)) && shown(s(R.string.ar_helper_root_running)))
            assertFalse(shown("Shizuku"))

            screen.openGuide(Guide.report)
            show(root)
            assertTrue(shown("Root: running"))
            assertFalse(shown("Shizuku"))
        }
    }

    /** The states the retired supervised trial changed now look like any other pairing's. */
    @Test fun noTrialScreens() {
        start()
        val trial = listOf("Supervised trial", "Keep Gateway open and the Pixel unlocked", "stop the trial")
        fun noTrial() = trial.forEach { words -> assertFalse(words, texts().any { it.contains(words) }) }
        show(paired(Routes.OFF).copy(rootBlocked = true))
        screen.open(Place.status)
        noTrial()
        assertTrue(shown(s(R.string.sum_paired_title)))
        assertTrue(shown(s(R.string.note_keep_open_short)))
        shoot("status-trial-pairing")
        screen.open(Place.recovery)
        screen.openGuide(Guide.restart)
        noTrial()
        assertTrue(shown(s(R.string.ar_if_off)))
        shoot("recovery-trial-pairing")
        show(offline())
        screen.open(Place.status)
        noTrial()
        assertTrue(shown(s(R.string.sum_offline_text)))
        shoot("status-trial-offline")
        screen.open(Place.recovery)
        screen.openGuide(Guide.offline)
        noTrial()
        assertTrue(shown(s(R.string.off_note)))
        shoot("recovery-trial-offline")
    }

    /** The page scrolled to its end, where This Pixel and the report's last lines are. */
    private fun bottom() {
        layout()
        screen.all().filterIsInstance<ScrollView>().single { it.isShown }.let { it.scrollTo(0, it.getChildAt(0).height) }
    }

    /**
     * The updater on Status › This Pixel, Recovery's Allow updates and the report. Each “-before” picture
     * has no updater state, which draws exactly what Gateway 0.11.0 drew.
     */
    @Test fun updatesOnStatusRecoveryAndReport() {
        for (night in listOf(false, true)) {
            start(night)
            show(paired())
            screen.open(Place.status)
            bottom()
            assertFalse(shown(s(R.string.px_updates)))
            shoot("status-this-pixel-before")
            show(paired().copy(update = updates(UpdatePhase.Ready(release))))
            bottom()
            assertTrue(shown(s(R.string.px_upd_ready, "0.12.0")))
            shoot("status-this-pixel")
            // Waiting for Android's “Install unknown apps”: a warning that leads to Recovery's Allow updates.
            val waiting = paired().copy(update = updates(UpdatePhase.NeedsPermission(release)), updatesAllowed = false)
            show(waiting)
            bottom()
            assertTrue(shown(s(R.string.px_upd_allow, "0.12.0")))
            shoot("status-update-allow")
            row(s(R.string.px_updates)).performClick()
            assertEquals(Place.recovery, screen.place)
            assertTrue(shown(s(R.string.rec_updates_title)) && shown(s(R.string.rec_updates_text)))
            shoot("recovery-allow-updates")
            button(s(R.string.act_allow)).performClick()
            assertEquals("allowUpdates", calls.last())
            show(paired())
            assertFalse(shown(s(R.string.rec_updates_title)))
            shoot("recovery-allow-updates-before")
            screen.openGuide(Guide.report)
            show(paired())
            bottom()
            assertFalse(shown("Updates:"))
            shoot("recovery-report-updates-before")
            show(waiting)
            bottom()
            assertTrue(shown("Updates: 0.12.0 ready · allow updates in Recovery"))
            shoot("recovery-report-updates")
        }
    }

    /**
     * Spam labels on Status › This Pixel, Recovery's recommendation and the report. Gateway 0.14 drew
     * none of them: see the “-before” pictures of the updater and power tests.
     */
    @Test fun spamLabelsOnStatusRecoveryAndReport() {
        for (night in listOf(false, true)) {
            start(night)
            val off = paired().copy(spamLabels = SpamAccess.off)
            show(off)
            screen.open(Place.status)
            bottom()
            assertTrue(shown(s(R.string.px_spam_off)))
            shoot("status-spam-off")
            // Optional: the line leads to a recommendation, never to something that needs the owner now.
            row(s(R.string.px_spam)).performClick()
            assertEquals(Place.recovery, screen.place)
            assertTrue(shown(s(R.string.rec_spam_title)) && shown(s(R.string.rec_spam_restricted)))
            assertTrue(shown(s(R.string.nothing_needs)) && shown(s(R.string.sec_recommended)))
            shoot("recovery-spam")
            button(s(R.string.act_spam_settings)).performClick()
            assertEquals("spamLabels", calls.last())
            show(paired())
            assertFalse(shown(s(R.string.rec_spam_title)))
            screen.open(Place.status)
            bottom()
            assertTrue(shown(s(R.string.px_spam_on)))
            shoot("status-spam-on")
            // Allowed, but Android hasn't started the listener, or Link is older: never “on”.
            for ((access, line, name) in listOf(Triple(SpamAccess.waiting, R.string.px_spam_waiting, "status-spam-waiting"),
                Triple(SpamAccess.linkOlder, R.string.px_spam_link, "status-spam-link"))) {
                show(paired().copy(spamLabels = access))
                bottom()
                assertTrue(shown(s(line)))
                assertFalse(shown(s(R.string.px_spam_on)))
                shoot(name)
            }
            screen.open(Place.recovery)
            screen.openGuide(Guide.report)
            show(off)
            bottom()
            assertTrue(shown("Spam labels: needs notification access"))
            shoot("recovery-report-spam")
        }
    }

    /**
     * Stay awake while plugged in and the power warnings on Status › This Pixel, Recovery and the report.
     * Each “-before” picture has neither, which draws what Gateway drew before them.
     */
    @Test fun standbyAndPowerOnStatusRecoveryAndReport() {
        val hot = BatteryReading(plugged = true, status = ChargeStatus.charging, percent = 64, deciC = 462)
        for (night in listOf(false, true)) {
            start(night)
            show(paired())
            screen.open(Place.status)
            bottom()
            assertFalse(shown(s(R.string.px_power)) || shown(s(R.string.wz_standby_switch)))
            shoot("status-power-before")
            // Standby on and holding; then too hot, which pauses it and warns.
            val awake = paired().copy(recovery = RecoveryOptions(automatic = true, standby = true), standby = StandbyState.awake)
            show(awake)
            bottom()
            assertTrue(shown(s(R.string.wz_standby_awake)))
            shoot("status-standby")
            val warned = awake.copy(standby = StandbyState.hot,
                battery = PowerWatch(hot, alerts = setOf(PowerAlert.hot, PowerAlert.draining)))
            show(warned)
            bottom()
            assertTrue(shown(s(R.string.px_power_hot, 46)) && shown(s(R.string.wz_standby_hot)))
            shoot("status-power")
            // The Power row leads to Recovery, which says what to check and offers nothing that changes charging.
            row(s(R.string.px_power)).performClick()
            assertEquals(Place.recovery, screen.place)
            assertTrue(shown(s(R.string.rec_hot_title)) && shown(s(R.string.rec_draining_title)))
            shoot("recovery-power")
            show(paired())
            assertFalse(shown(s(R.string.rec_hot_title)))
            shoot("recovery-power-before")
            // No reading: said, never shown as fine.
            show(paired().copy(battery = PowerWatch(missing = true)))
            screen.open(Place.status)
            bottom()
            assertTrue(shown(s(R.string.px_power_none)))
            shoot("status-power-missing")
            screen.open(Place.recovery)
            screen.openGuide(Guide.report)
            show(warned)
            bottom()
            assertTrue(shown("Power: plugged in, charging, 64%, 46 °C; warnings: too hot, losing charge while plugged in"))
            assertTrue(shown("Stay awake while plugged in: on, paused while hot"))
            shoot("recovery-report-power")
        }
    }

    /**
     * Recovery › Whombat over USB: off by default with its warning, Use root first, a question before it
     * turns on or off, the code only on its card and only until a Whombat uses it, then what this Pixel
     * does for the box. Each “recovery-whombat” picture is Recovery with the new row; the Recovery
     * pictures before it had none.
     */
    @Test fun whombatOverUsb() {
        for (night in listOf(false, true)) {
            start(night)
            calls.clear()
            show(paired())
            screen.open(Place.recovery)
            bottom()
            assertTrue(shown(s(R.string.wb_row_off)))
            // It opens a page as the guides do: a chevron, and no grey disc that could read as Remove.
            assertTrue(whombatRowEnd().single() is ImageView)
            shoot("recovery-whombat")
            row(s(R.string.wb_title)).performClick()
            assertEquals(Guide.whombat, screen.guide)
            assertEquals(Place.recovery, screen.place)
            // Off, without Use root: it waits for it, and says what turning it on does.
            assertFalse(whombatSwitch().isEnabled)
            for (line in listOf(R.string.wb_needs_root, R.string.wb_warn_any, R.string.wb_warn_data, R.string.wb_warn_adb,
                R.string.wb_warn_start, R.string.wb_link_note)) assertTrue(s(line), shown(s(line)))
            shoot("whombat-off-no-root")
            whombatSwitch().performClick()
            assertNull(screen.dialog)
            button(s(R.string.act_use_root)).performClick()
            assertEquals(Page.root, screen.wizard.page)
            // With Use root and Start by itself: one question first, then the owner's own action.
            val ready = paired().copy(recovery = RecoveryOptions(automatic = true, rootAudio = true), monitoring = true)
            show(ready)
            screen.openGuide(Guide.whombat)
            assertFalse(shown(s(R.string.wb_needs_root)) || shown(s(R.string.wb_warn_start)))
            assertTrue(shown(s(R.string.wb_warn_any)))
            shoot("whombat-off")
            whombatSwitch().performClick()
            var dialog = checkNotNull(screen.dialog)
            assertTrue(dialogText(dialog).contains(s(R.string.wb_on_text)))
            assertFalse(calls.any { it.startsWith("whombat:") })
            shoot("whombat-turn-on", dialog)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            idle()
            assertEquals("whombat:turnOn", calls.last())
            // On, before a Whombat used the code: hidden until the owner asks.
            screen.showWhombat(whombat(WhombatState.on, generation = 2))
            idle()
            assertTrue(shown(s(R.string.wb_plug)))
            assertFalse(button(s(R.string.wb_pair)).isEnabled)
            assertNull(screen.findViewWithTag<View>(WhombatPage.CODE))
            assertTrue(shown(s(R.string.wb_tether_unplugged)) && shown(s(R.string.wb_up_not_shared)) && shown(s(R.string.wb_bg_on)))
            shoot("whombat-code-hidden")
            val usbReady = whombat(WhombatState.on, generation = 2, phase = UsbPhase.on, upstream = Upstream.wifi)
            val attached = usbReady.pairing.copy(attachment = 17)
            screen.showWhombat(usbReady.copy(pairing = attached))
            idle()
            assertTrue(button(s(R.string.wb_pair)).isEnabled)
            shoot("whombat-pair")
            button(s(R.string.wb_pair)).performClick()
            assertEquals("usb:17", calls.last())
            screen.showWhombat(usbReady.copy(pairing = attached.copy(pairingAllowed = true)))
            idle()
            assertFalse(shown(s(R.string.act_show_code)) || shown(s(R.string.wb_pair)))
            shoot("whombat-wait")
            button(s(R.string.wb_cancel)).performClick()
            assertEquals("whombat:cancelPairing", calls.last())
            screen.showWhombat(usbReady.copy(pairing = attached))
            idle()
            button(s(R.string.act_show_code)).performClick()
            assertEquals("reveal", calls.last())
            screen.reveal(Fixtures.WHOMBAT_CODE)
            idle()
            val code = screen.findViewWithTag<View>(WhombatPage.CODE)
            assertTrue(code.isAccessibilityDataSensitive)
            assertEquals(View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS, code.importantForContentCapture)
            code.all().filterIsInstance<TextView>().forEach {
                assertFalse(it.isTextSelectable)
                assertFalse(it.isSaveEnabled)
                assertFalse(it.isLongClickable)
            }
            assertTrue(texts().contains("5be1 07c2 9d44 a8f3"))
            assertTrue(code.contentDescription.startsWith("Code: 5 b e 1, 0 7 c 2"))
            shoot("whombat-code")
            button(s(R.string.act_hide_code)).performClick()
            assertFalse(shown("5be1"))
            // Hidden again when the screen leaves view, and after a new code.
            screen.reveal(Fixtures.WHOMBAT_CODE)
            screen.conceal()
            assertFalse(shown("5be1"))
            // … and after leaving its page within the app.
            screen.openGuide(Guide.whombat)
            screen.reveal(Fixtures.WHOMBAT_CODE)
            assertTrue(shown("5be1 07c2 9d44 a8f3"))
            screen.open(Place.status)
            screen.open(Place.recovery)
            screen.openGuide(Guide.whombat)
            assertFalse(shown("5be1"))
            assertNull(screen.findViewWithTag<View>(WhombatPage.CODE))
            screen.reveal(Fixtures.WHOMBAT_CODE)
            screen.showWhombat(whombat(WhombatState.on, generation = 3))
            assertFalse(shown("5be1"))
            // A Whombat connected: the code is gone for good, and what the box gets shows.
            screen.showWhombat(whombat(WhombatState.on, generation = 3, seen = true, connected = true,
                contact = Fixtures.wall - 60_000, phase = UsbPhase.on, upstream = Upstream.cellular))
            screen.reveal(Fixtures.WHOMBAT_CODE)
            assertFalse(shown("5be1") || shown(s(R.string.wb_code_title)))
            assertTrue(shown(s(R.string.wb_connected_title)) && shown(s(R.string.wb_contact, "21:03")))
            assertTrue(shown(s(R.string.wb_tether_on)) && shown(s(R.string.wb_up_cell)))
            assertFalse(shown(s(R.string.wb_pair)))
            shoot("whombat-connected")
            // On Recovery, the row keeps the state's disc before its chevron.
            screen.open(Place.recovery)
            bottom()
            assertTrue(shown(s(R.string.wb_row_connected, "21:03")))
            whombatRowEnd().let { assertTrue(it.size == 2 && it[0] !is ImageView && it[1] is ImageView) }
            shoot("recovery-whombat-connected")
            screen.openGuide(Guide.whombat)
            // Not heard from: when it was, Wi-Fi isn't a backup, and Start by itself is offered.
            show(paired().copy(recovery = RecoveryOptions(rootAudio = true)))
            screen.showWhombat(whombat(WhombatState.on, generation = 3, seen = true, contact = Fixtures.wall - 13 * 60_000,
                phase = UsbPhase.on, upstream = Upstream.wifi, adb = true))
            assertTrue(shown(s(R.string.wb_lost_text, "20:51")) && shown(s(R.string.wb_up_wifi)) && shown(s(R.string.wb_bg_off)))
            shoot("whombat-not-connected")
            button(s(R.string.act_start_by_itself)).performClick()
            assertEquals(Page.startByItself, screen.wizard.page)
            screen.openGuide(Guide.whombat)
            // Tethering's switch didn't save: turn it on again. Not plugged in for debugging: no note.
            screen.showWhombat(whombat(WhombatState.on, generation = 3, seen = true, tetherOn = false))
            assertTrue(shown(s(R.string.wb_tether_off)))
            button(s(R.string.act_turn_on_again)).performClick()
            assertEquals("whombat:retryTether", calls.last())
            // A new code and turning off each ask first.
            button(s(R.string.act_new_code)).performClick()
            dialog = checkNotNull(screen.dialog)
            assertTrue(dialogText(dialog).contains(s(R.string.wb_new_text)))
            // Whombat must pair again, and its backup internet is off until turned on there.
            assertTrue(dialogText(dialog).contains(s(R.string.wb_new_warn)))
            shoot("whombat-new-code", dialog)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            idle()
            assertEquals("whombat:newCode", calls.last())
            whombatSwitch().performClick()
            dialog = checkNotNull(screen.dialog)
            assertTrue(dialogText(dialog).contains(s(R.string.wb_off_text)))
            shoot("whombat-turn-off", dialog)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            idle()
            assertEquals("whombat:turnOff", calls.last())
            // A code that can't be read, and an erase that didn't finish.
            screen.showWhombat(whombat(WhombatState.broken, generation = 4))
            assertTrue(shown(s(R.string.wb_broken_title)) && shown(s(R.string.act_new_code)))
            shoot("whombat-broken")
            screen.showWhombat(whombat(WhombatState.off, generation = 5, failure = WhombatFailure.notErased))
            assertTrue(shown(s(R.string.wb_failed_off)))
            button(s(R.string.act_turn_off)).performClick()
            assertEquals("whombat:turnOff", calls.last())
            // Status shows it only while it is on.
            screen.showWhombat(whombat(WhombatState.on, generation = 6, seen = true, connected = true,
                contact = Fixtures.wall - 60_000, phase = UsbPhase.on, upstream = Upstream.cellular))
            screen.open(Place.status)
            bottom()
            assertTrue(shown(s(R.string.wb_row_connected, "21:03")))
            shoot("status-whombat")
            row(s(R.string.wb_title)).performClick()
            assertEquals(Guide.whombat, screen.guide)
            screen.showWhombat(whombat(WhombatState.off, generation = 7))
            screen.open(Place.status)
            bottom()
            assertFalse(shown(s(R.string.wb_title)))
        }
    }

    @Test fun lightScreens() = scenes(night = false)

    @Test fun darkScreens() = scenes(night = true)

    @Test fun statusAtLargeText() {
        start(scale = 1.3f)
        show(paired())
        shoot("status-large-text")
        // Text wraps instead of cutting off: no line is ellipsized.
        screen.all().filterIsInstance<TextView>().filter { it.isShown && it.layout != null }.forEach { view ->
            val layout = view.layout
            for (line in 0 until layout.lineCount) assertEquals(view.text.toString(), 0, layout.getEllipsisCount(line))
        }
    }

    @Test fun eachRowIsOneTalkBackItemInOrder() {
        start()
        show(paired())
        layout()
        val readiness = listOf(R.string.row_network, R.string.row_calling, R.string.row_texts).map { row(s(it)) }
        readiness.forEach { view ->
            assertTrue(view.isFocusable)
            (view as ViewGroup).let { group ->
                (0 until group.childCount).forEach {
                    assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS, group.getChildAt(it).importantForAccessibility)
                }
            }
        }
        assertEquals("Calling, ready. On at Link, call audio ready", readiness[1].contentDescription)
        // Top bar, summary, readiness, this Pixel and Link, then the navigation bar.
        val order = screen.all().filter { it.isShown && (it.isFocusable || it is TextView && it.isAccessibilityHeading) }
        val title = order.indexOfFirst { it is TextView && it.text == s(R.string.title) }
        val summary = order.indexOfFirst { it is TextView && it.text == s(R.string.sum_ready_both) }
        val network = order.indexOf(readiness[0])
        val wifi = order.indexOfFirst { it.contentDescription?.startsWith(s(R.string.px_wifi)) == true }
        val nav = order.indexOfFirst { it.contentDescription == s(R.string.place_status) }
        assertTrue(listOf(title, summary, network, wifi, nav).toString(), title in 0 until summary && summary < network && network < wifi && wifi < nav)
        assertTrue(order.first { it.contentDescription == s(R.string.check_now) }.isClickable)
    }

    @Test fun navigationFirstScreenBackAndFixes() {
        start()
        show(setup())
        // Not paired: the wizard, from Welcome. Back there leaves, as Android's Back does.
        assertEquals(Page.welcome, screen.wizard.page)
        assertTrue(calls.contains("moved"))
        assertFalse(screen.canGoBack)
        assertFalse(screen.back())
        button(s(R.string.wz_start)).performClick()
        assertEquals(Page.root, screen.wizard.page)
        assertTrue(screen.canGoBack)
        assertTrue(screen.back())
        assertEquals(Page.welcome, screen.wizard.page)
        start()
        show(paired(eligible = Routes(false, true)).copy(helper = Helper.notRunning))
        assertEquals(Place.status, screen.place)
        // “Fix calls” lands on the Shizuku card.
        button(s(R.string.act_fix_calls)).performClick()
        idle()
        assertEquals(Place.recovery, screen.place)
        assertEquals(Focus.shizuku, screen.landed)
        // A row that isn't ready leads to its card too.
        screen.open(Place.status)
        row(s(R.string.px_shizuku)).performClick()
        assertEquals(Focus.shizuku, screen.landed)
        // Guides: back returns to Recovery, then Status.
        screen.openGuide(Guide.restart)
        assertTrue(screen.canGoBack)
        assertTrue(screen.back())
        assertEquals(Place.recovery, screen.place)
        assertNull(screen.guide)
        assertTrue(screen.back())
        assertEquals(Place.status, screen.place)
        assertFalse(screen.canGoBack)
        // Offline: “What to check” opens the offline guide.
        show(offline())
        button(s(R.string.act_what_to_check)).performClick()
        assertEquals(Guide.offline, screen.guide)
        button(s(R.string.act_try_now)).performClick()
        assertEquals("refresh", calls.last())
        // The bottom bar.
        screen.all().first { it.contentDescription == s(R.string.place_setup) }.performClick()
        assertEquals(Place.setup, screen.place)
        assertNull(screen.guide)
        // A place chosen before the first check stays chosen.
        start()
        screen.open(Place.status)
        show(setup())
        assertEquals(Place.status, screen.place)
        assertNull(screen.wizard.page)
        // Recreation keeps the place and the guide.
        start()
        screen.restore(Place.recovery.name, Guide.report.name)
        show(paired())
        assertEquals(Guide.report, screen.guide)
    }

    @Test fun linkEndingThePairingReturnsToSetupWithItsReason() {
        start()
        show(paired())
        show(early(setup()).copy(note = SetupNote.ended, noteId = 1))
        assertEquals(Page.sim, screen.wizard.page)
        assertTrue(shown(s(R.string.banner_ended)))
        start()
        show(paired())
        show(early(setup()).copy(note = SetupNote.simChanged, noteId = 2))
        assertTrue(shown(s(R.string.banner_sim)))
        // Declined at pairing: the wizard where it resumes, without the ending's banner.
        start()
        show(early(setup()).copy(note = SetupNote.declined))
        assertEquals(Page.sim, screen.wizard.page)
        assertFalse(shown(s(R.string.banner_ended)))
    }

    @Test fun forgetAndPairAgainShowEachWaitingState() {
        listOf(false to R.string.fg_nothing, true to R.string.fg_some, null to R.string.fg_unknown).forEach { (waiting, line) ->
            start()
            show(paired().copy(waiting = waiting))
            screen.openGuide(Guide.pairAgain)
            when (waiting) {
                false -> assertTrue(shown(s(R.string.pa_nothing)))
                true -> assertTrue(shown(s(R.string.pa_some)) && shown(s(R.string.pa_explain)))
                null -> assertTrue(shown(s(R.string.pa_unknown)) && shown(s(R.string.pa_explain)))
            }
            screen.confirmForget()
            val dialog = checkNotNull(screen.dialog)
            val words = texts(dialog.window!!.decorView)
            assertTrue(words.contains(s(R.string.fg_text)))
            assertTrue(words.contains(s(line)))
            dialog.dismiss()
        }
        // Without a pairing there is nothing to forget.
        calls.clear()
        start()
        show(setup())
        screen.openGuide(Guide.pairAgain)
        assertTrue(shown(s(R.string.pa_s3_none)))
    }

    @Test fun aTextArrivingWhileForgetIsOpenChangesWhatItSays() {
        start()
        show(paired().copy(waiting = false))
        screen.openGuide(Guide.pairAgain)
        screen.confirmForget()
        val dialog = checkNotNull(screen.dialog)
        val words = { texts(dialog.window!!.decorView) }
        assertTrue(words().contains(s(R.string.fg_nothing)))
        // The next check finds a text waiting: the line changes, and Forget waits a moment.
        show(paired().copy(waiting = true))
        assertTrue(words().contains(s(R.string.fg_some)))
        assertFalse(words().contains(s(R.string.fg_nothing)))
        val confirm = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        assertFalse(confirm.isEnabled)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1))
        assertTrue(confirm.isEnabled)
        confirm.performClick()
        idle()
        assertEquals("forget:true", calls.last())
        // Link ended the pairing meanwhile: nothing left to forget, so the dialog closes.
        show(paired().copy(waiting = null))
        screen.confirmForget()
        assertTrue(texts(screen.dialog!!.window!!.decorView).contains(s(R.string.fg_unknown)))
        show(setup())
        assertFalse(screen.dialog!!.isShowing)
    }

    @Test fun twoMinutesOfFailingTextsLeadToTheirRecoveryItem() {
        start()
        show(paired().copy(text = TextLog(failingSince = Fixtures.ELAPSED - 60_000)))
        val early = row(s(R.string.row_texts))
        assertFalse(early.isClickable)
        // Two minutes in, the same words: the row and Fix texts now lead to the item.
        show(paired().copy(text = TextLog(failingSince = Fixtures.ELAPSED - FAILING)))
        assertEquals(early.contentDescription, row(s(R.string.row_texts)).contentDescription)
        row(s(R.string.row_texts)).let {
            assertTrue(it.isClickable)
            it.performClick()
        }
        idle()
        assertEquals(Place.recovery, screen.place)
        assertEquals(Focus.failing, screen.landed)
        assertTrue(shown(s(R.string.rec_failing_title)))
        screen.open(Place.status)
        button(s(R.string.act_fix_texts)).performClick()
        idle()
        assertEquals(Focus.failing, screen.landed)
    }

    @Test fun aFailingExchangeNeverShowsACause() {
        start()
        show(paired().copy(text = TextLog(failingSince = Fixtures.ELAPSED - 3 * 60_000)))
        assertTrue(shown(s(R.string.d_on_at_link, s(R.string.d_texts_failing))))
        screen.open(Place.recovery)
        assertTrue(shown(s(R.string.rec_failing_text)))
        assertFalse(texts().any { it.contains("Exception") || it.contains("IOException") || it.contains(Fixtures.NUMBER) })
    }

    private companion object {
        const val FAILING = Dashboard.FAILING_MILLIS
        const val W = 1236
        const val H = 2676
    }
}
