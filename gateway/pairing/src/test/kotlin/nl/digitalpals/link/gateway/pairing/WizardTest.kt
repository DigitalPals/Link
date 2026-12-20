package nl.digitalpals.link.gateway.pairing

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Bundle
import android.os.Looper
import android.view.SurfaceHolder
import android.view.SurfaceView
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
import nl.digitalpals.link.gateway.RecoveryOptions
import nl.digitalpals.link.gateway.RecoverySetting
import nl.digitalpals.link.gateway.Saved
import nl.digitalpals.link.gateway.State
import nl.digitalpals.link.gateway.TestEvidence
import nl.digitalpals.link.gateway.TestEvidence.Result
import nl.digitalpals.link.gateway.contract.Routes
import nl.digitalpals.link.gateway.pairing.Fixtures.paired
import nl.digitalpals.link.gateway.pairing.Fixtures.setup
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

/**
 * The setup wizard (design section 2), its place in Setup (section 3) and Recovery's After a restart
 * (section 4): each step's rules, every page and state as pictures, light and dark, at the Pixel's size,
 * and how it moves.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class WizardTest {
    private lateinit var zone: TimeZone
    private lateinit var activity: Activity
    private lateinit var screen: GatewayScreen
    private val calls = mutableListOf<String>()
    private val submitted = mutableListOf<Pair<ByteArray, Int>>()
    private val lens = FakeLens()
    private var clipboard: String? = null

    @Before fun clock() { zone = Fixtures.clock() }
    @After fun restore() = TimeZone.setDefault(zone)

    private class FakeLens : Lens {
        val events = mutableListOf<String>()
        override fun start(holder: SurfaceHolder) { events += "start" }
        override fun torch(on: Boolean) { events += "torch:$on" }
        override fun stop() { events += "stop" }
    }

    // ---- Rules, from the facts only -----------------------------------------------------

    /** Steps 1 to 4 done: the wizard resumes at the SIM step. */
    private val early = setOf(Step.root, Step.permissions, Step.battery, Step.startByItself)
    private val unrestricted = Power()
    private val optimised = Power(optimised = true)

    @Test fun continueIsOnOnceEachStepIsDone() {
        val f = setup().copy(power = optimised)
        // Welcome, Start by itself (recommended, not required) and Done never wait.
        for (page in listOf(Page.welcome, Page.startByItself, Page.done)) assertTrue(page.name, Rules.ready(page, f, false))
        // 1 Root access: root running as root, Shizuku running and allowed, or texts only.
        assertFalse(Rules.ready(Page.root, f, false))
        assertFalse(Rules.ready(Page.root, f.copy(choice = CallsChoice.root, helper = Helper.starting), false))
        assertFalse(Rules.ready(Page.root, f.copy(choice = CallsChoice.root, helper = Helper.rootFailed), false))
        assertFalse(Rules.ready(Page.root, f.copy(choice = CallsChoice.root, helper = Helper.running), false))
        assertTrue(Rules.ready(Page.root, f.copy(choice = CallsChoice.root, helper = Helper.rootRunning), false))
        assertFalse(Rules.ready(Page.root, f.copy(choice = CallsChoice.shizuku, helper = Helper.needsOk), false))
        assertFalse(Rules.ready(Page.root, f.copy(choice = CallsChoice.shizuku, helper = Helper.rootRunning), false))
        assertTrue(Rules.ready(Page.root, f.copy(choice = CallsChoice.shizuku, helper = Helper.running), false))
        assertTrue(Rules.ready(Page.root, f.copy(choice = CallsChoice.textsOnly), false))
        // 2 Permissions: phone access only.
        assertFalse(Rules.ready(Page.permissions, f.copy(permissions = Permissions(calls = true, texts = true)), false))
        assertTrue(Rules.ready(Page.permissions, f.copy(permissions = Permissions(phone = true)), false))
        // 3 Battery: optimisation off and background use not restricted.
        assertFalse(Rules.ready(Page.battery, f, false))
        assertFalse(Rules.ready(Page.battery, f.copy(power = Power(restricted = true)), false))
        assertTrue(Rules.ready(Page.battery, f.copy(power = unrestricted), false))
        // 5 SIM and home Wi-Fi: chosen and ticked on home Wi-Fi, or kept from a pairing.
        assertFalse(Rules.ready(Page.sim, f, false))
        assertTrue(Rules.ready(Page.sim, f, true))
        assertTrue(Rules.ready(Page.sim, f.copy(saved = Saved.pending), false))
        assertTrue(Rules.simChosen(f, Fixtures.SUBSCRIPTION, true))
        assertFalse(Rules.simChosen(f, Fixtures.SUBSCRIPTION, false))
        assertFalse(Rules.simChosen(f, 40001, true))
        assertFalse(Rules.simChosen(f.copy(wifi = Wifi.notHome), Fixtures.SUBSCRIPTION, true))
        assertFalse(Rules.simChosen(f.copy(permissions = Permissions()), Fixtures.SUBSCRIPTION, true))
        // 6 Scan: paired. 7 Test: Finish once any check worked.
        assertFalse(Rules.ready(Page.scan, f.copy(saved = Saved.pending), false))
        assertTrue(Rules.ready(Page.scan, paired(), false))
        assertFalse(Rules.ready(Page.test, paired(), false))
        assertTrue(Rules.ready(Page.test, paired().copy(test = TestEvidence.Checks(textIn = TestEvidence.Text(Result.worked))), false))
    }

    @Test fun theWizardResumesAtTheFirstStepNotDone() {
        assertEquals(Page.welcome, Rules.resume(setup(), false))
        assertEquals(Page.permissions, Rules.resume(setup().copy(done = setOf(Step.root)), false))
        assertEquals(Page.sim, Rules.resume(setup().copy(done = early), false))
        // The SIM step counts once chosen on screen, or held by a pairing.
        assertEquals(Page.scan, Rules.resume(setup().copy(done = early), true))
        assertEquals(Page.scan, Rules.resume(setup().copy(done = early, saved = Saved.pending), false))
        // A pending claim before steps 1 to 4 (an update mid-pairing): those first.
        assertEquals(Page.root, Rules.resume(setup().copy(saved = Saved.pending), false))
        assertEquals(Page.test, Rules.resume(paired().copy(done = early), false))
        assertEquals(Page.done, Rules.resume(paired().copy(done = early, testEnd = TestEnd.skipped), false))
        // Only nothing paired, or a claim waiting, opens it by itself.
        assertTrue(Rules.opens(setup()))
        assertTrue(Rules.opens(setup().copy(saved = Saved.pending)))
        for (saved in listOf(Saved.paired, Saved.changed, Saved.unreadable, Saved.locked)) assertFalse(saved.name, Rules.opens(paired().copy(saved = saved)))
    }

    @Test fun setupMarksEachStepFromWhatIsTrueNow() {
        val good = paired().copy(choice = CallsChoice.root, helper = Helper.rootRunning, power = unrestricted,
            recovery = RecoveryOptions(automatic = true, rootAudio = true), testEnd = TestEnd.finished)
        assertTrue(Rules.needs(good).isEmpty())
        assertEquals(Mark.done, Rules.mark(Step.test, good))
        // A step that breaks later needs the owner again.
        assertEquals(listOf(Step.root), Rules.needs(good.copy(helper = Helper.rootFailed)))
        assertEquals(listOf(Step.permissions), Rules.needs(good.copy(permissions = Fixtures.all.copy(texts = false))))
        assertEquals(listOf(Step.battery), Rules.needs(good.copy(power = Power(restricted = true))))
        assertEquals(listOf(Step.startByItself), Rules.needs(good.copy(recovery = RecoveryOptions(rootAudio = true))))
        // Notifications are recommended; calls aren't needed with texts only.
        assertTrue(Rules.needs(good.copy(permissions = Fixtures.all.copy(notifications = false))).isEmpty())
        assertTrue(Rules.needs(good.copy(choice = CallsChoice.textsOnly, permissions = Fixtures.all.copy(calls = false))).isEmpty())
        assertEquals(listOf(Step.root), Rules.needs(good.copy(choice = CallsChoice.shizuku, helper = Helper.notRunning)))
        // A changed SIM or a damaged pairing: pair again in Recovery, never from Setup's rows.
        val changed = good.copy(saved = Saved.changed)
        assertEquals(listOf(Step.simAndWifi, Step.scan), Rules.needs(changed))
        assertFalse(Rules.opensAlone(Step.simAndWifi, changed) || Rules.opensAlone(Step.scan, changed))
        assertNull(Rules.nextFix(changed))
        // The test is optional: never Needs you.
        assertEquals(Mark.notTried, Rules.mark(Step.test, good.copy(testEnd = TestEnd.skipped)))
        assertEquals(Mark.notTried, Rules.mark(Step.test, good.copy(testEnd = TestEnd.none)))
    }

    /** Alex's Pixel today: 0.8.0, paired, both routes off, no choices yet (design section 3). */
    private fun upgraded() = paired(Routes.OFF).copy(choice = null, power = optimised, recovery = RecoveryOptions(),
        helper = Helper.running, done = emptySet())

    @Test fun anUpdatedPixelOpensOnStatusWithThreeStepsToFinish() {
        val f = upgraded()
        assertFalse(Rules.opens(f))
        assertEquals(listOf(Step.root, Step.battery, Step.startByItself), Rules.needs(f))
        assertEquals(Step.root, Rules.nextFix(f))
        assertEquals(Step.battery, Rules.nextFix(f, Step.root))
        assertEquals(Step.startByItself, Rules.nextFix(f, Step.battery))
        assertNull(Rules.nextFix(f, Step.startByItself))
        // A kept “root for calls” choice carries over as Use root: only battery and Start by itself remain.
        val kept = f.copy(choice = CallsChoice.root, helper = Helper.rootReady, recovery = RecoveryOptions(rootAudio = true))
        assertEquals(listOf(Step.battery, Step.startByItself), Rules.needs(kept))
        for (night in listOf(false, true)) {
            start(night)
            show(f)
            assertNull(screen.wizard.page)
            assertEquals(Place.status, screen.place)
            screen.open(Place.setup)
            assertTrue(shown(activity.resources.getQuantityString(R.plurals.wz_finish_text, 3, 3)))
            assertTrue(shown(s(R.string.wz_not_chosen)) && shown(s(R.string.wz_battery_row_needs)) && shown(s(R.string.wz_row_off)))
            assertTrue(shown(s(R.string.wz_sim_kept)))
            shoot("setup-upgrade")
            // Continue setup: the steps that need the owner, in order, then back to Setup.
            button(s(R.string.wz_continue_setup)).performClick()
            assertEquals(Page.root to Origin.fix, screen.wizard.page to screen.wizard.origin)
            show(f.copy(choice = CallsChoice.textsOnly))
            cont().performClick()
            assertEquals(Page.battery, screen.wizard.page)
            show(f.copy(choice = CallsChoice.textsOnly, power = unrestricted))
            cont().performClick()
            assertEquals(Page.startByItself, screen.wizard.page)
            cont().performClick()
            assertNull(screen.wizard.page)
            assertEquals(Place.setup, screen.place)
            assertEquals(listOf("mark:root", "mark:battery", "mark:startByItself"), calls.filter { it.startsWith("mark:") })
            // A row opens its step alone, and Back returns to Setup.
            row(s(R.string.wz_s_battery)).performClick()
            assertEquals(Page.battery to Origin.row, screen.wizard.page to screen.wizard.origin)
            assertTrue(screen.back())
            assertNull(screen.wizard.page)
            assertEquals(Place.setup, screen.place)
            // The pairing's own rows open nothing: changing the SIM or Link means pairing again in Recovery.
            assertFalse(row(s(R.string.wz_s_sim)).isClickable)
            assertFalse(row(s(R.string.wz_s_scan)).isClickable)
        }
    }

    // ---- The screen ------------------------------------------------------------------------

    private fun start(night: Boolean = false, scale: Float = 1f) {
        RuntimeEnvironment.setQualifiers(if (night) "+night" else "+notnight")
        RuntimeEnvironment.setFontScale(scale)
        calls.clear()
        clipboard = null
        submitted.clear()
        lens.events.clear()
        activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        screen = GatewayScreen(activity, object : Actions {
            override fun refresh() { calls += "refresh" }
            override fun submit(input: ByteArray, subscription: Int) { submitted += input to subscription }
            override fun startOver() { calls += "startOver" }
            override fun forget(shown: Boolean?) { calls += "forget:$shown" }
            override fun ask(ask: Ask) { calls += "ask:$ask" }
            override fun openWifi() { calls += "wifi" }
            override fun openShizuku() { calls += "shizuku" }
            override fun allowShizuku() { calls += "allowShizuku" }
            override fun copy(report: String) { clipboard = report; calls += "copy" }
            override fun dismiss() { calls += "dismiss" }
            override fun recovery(setting: RecoverySetting, enabled: Boolean) { calls += "recovery:$setting:$enabled" }
            override fun moved() { calls += "moved" }
            override fun look() { calls += "look" }
            override fun preparing(on: Boolean) { calls += "preparing:$on" }
            override fun choose(choice: CallsChoice) { calls += "choose:$choice" }
            override fun startByItself(on: Boolean) { calls += "start:$on" }
            override fun standby(on: Boolean) { calls += "standby:$on" }
            override fun askAll(asks: List<Ask>) { calls += "askAll:$asks" }
            override fun askCamera() { calls += "camera" }
            override fun openBattery() { calls += "battery" }
            override fun openSecurity() { calls += "security" }
            override fun mark(step: Step) { calls += "mark:$step" }
            override fun endTest(end: TestEnd) { calls += "test:$end" }
            override fun watchTest(on: Boolean) { calls += "watch:$on" }
            override fun pick(subscription: Int?) { calls += "pick:$subscription" }
            override fun spamLabels() { calls += "spamLabels" }
        })
        screen.wizard.lenses = { _, _, _ -> lens }
        activity.setContentView(screen)
    }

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
    private fun row(spoken: String) = screen.all().first { it.isShown && it.contentDescription?.contains(spoken) == true && it is ViewGroup }
    private fun cont() = screen.all().filterIsInstance<Button>().single { it.isShown && it.getTag(R.id.gw_target) == "continue" }
    private fun left() = screen.all().filterIsInstance<Button>().single { it.isShown && it.getTag(R.id.gw_target) == "left" }
    private fun target(tag: Any) = screen.all().first { it.isShown && it.getTag(R.id.gw_target) == tag }
    private fun surface() = screen.all().filterIsInstance<SurfaceView>().single()

    private fun layout() {
        screen.measure(View.MeasureSpec.makeMeasureSpec(W, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(H, View.MeasureSpec.EXACTLY))
        screen.layout(0, 0, W, H)
    }

    /** The page scrolled to its end, where the optional rows are. */
    private fun bottom() {
        layout()
        screen.all().filterIsInstance<ScrollView>().single { it.isShown }.let { it.scrollTo(0, it.getChildAt(0).height) }
    }

    /** Lays out at the Pixel's size, checks it, and saves a picture when asked. */
    private fun shoot(name: String) {
        layout()
        audit()
        val secrets = listOf(Fixtures.SUBSCRIPTION.toString(), Fixtures.NUMBER, Fixtures.MESSAGE, Fixtures.ADDRESS, Fixtures.INVITATION)
        texts().forEach { text -> secrets.forEach { assertFalse("$it on $name", text.contains(it)) } }
        val dir = System.getProperty("gateway.shots") ?: return
        val bitmap = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        screen.draw(Canvas(bitmap))
        val theme = if (Palette.of(activity).dark) "dark" else "light"
        File(dir, "wizard-$name-$theme.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    /** 48 dp targets, words or labels on every control, reachable with the keyboard, decorative icons, a heading. */
    private fun audit() {
        val dp = activity.resources.displayMetrics.density
        val views = screen.all().filter { it.isShown }
        for (view in views.filter { it.isClickable && !(it is TextView && it.isTextSelectable) }) {
            val name = view.contentDescription ?: (view as? TextView)?.text
            assertTrue("$name is ${view.height / dp} dp high", view.height >= (48 * dp).toInt())
            assertTrue("$name is ${view.width / dp} dp wide", view.width >= (48 * dp).toInt())
            assertTrue("$name can't be reached with the keyboard", view.isFocusable)
            val words = view.all().any { it is TextView && it.text.isNotBlank() }
            val labelled = view.id != View.NO_ID && views.any { it is TextView && it.labelFor == view.id && it.text.isNotBlank() }
            if (!words && !labelled) assertFalse("unlabelled ${view.javaClass.simpleName}", view.contentDescription.isNullOrBlank())
        }
        views.filterIsInstance<ImageView>().forEach {
            assertTrue(it.importantForAccessibility in setOf(View.IMPORTANT_FOR_ACCESSIBILITY_NO, View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS))
        }
        assertTrue(views.filterIsInstance<TextView>().any { it.isAccessibilityHeading })
    }

    @Test fun checkBeforePairingTakesNoActionAndReturnsToWelcome() {
        for (night in listOf(false, true)) {
            start(night)
            show(setup(phone = false).copy(phone = Fixtures.candidate, power = optimised, declared = DeclaredRoutes(true, true)))
            button(s(R.string.compat_open)).performClick()
            assertEquals(Page.phone, screen.wizard.page)
            assertFalse(screen.wizard.keepScreenOn)
            assertTrue(shown("Samsung SM-S928B") && shown(s(R.string.compat_candidate)))
            assertTrue(shown(s(R.string.d_phone)) && shown(s(R.string.compat_no_controls)))
            assertFalse(shown(s(R.string.wz_step_optional, 7)))
            shoot("compatibility-before-pairing")
            assertTrue(screen.back())
            assertEquals(Page.welcome, screen.wizard.page)
            assertTrue(calls.toString(), calls.all { it in setOf("moved", "preparing:false", "watch:false", "pick:null") })
            assertTrue(submitted.isEmpty())
            button(s(R.string.compat_open)).performClick()
            cont().performClick()
            assertEquals(Page.root, screen.wizard.page)
        }
    }

    @Test fun ownerConfirmsSpeechByDirectionAndCopiesOnlyThePreviewTheySaw() {
        for (night in listOf(false, true)) {
            start(night)
            val f = paired().copy(phone = Fixtures.candidate, choice = CallsChoice.root, helper = Helper.rootRunning,
                recovery = RecoveryOptions(automatic = true, rootAudio = true), monitoring = true,
                boot = BootLog.Start(BootLog.Trigger.locked_boot, Fixtures.wall, beforeUnlock = true))
            show(f)
            screen.open(Place.setup)
            row(s(R.string.wz_s_test)).performClick()
            assertEquals(Page.test, screen.wizard.page)
            assertTrue(screen.wizard.keepScreenOn)
            assertTrue(shown(s(R.string.compat_locked_boot)))
            assertFalse(shown(s(R.string.compat_heard_out)))
            assertFalse(cont().isEnabled)
            val observed = f.copy(test = TestEvidence.Checks(
                callOut = TestEvidence.Call(Result.worked, 5100, 5000, 8300),
                textIn = TestEvidence.Text(Result.worked)))
            show(observed)
            assertTrue(shown(s(R.string.compat_heard_out)))
            assertFalse(shown(s(R.string.compat_heard_in)))
            button(s(R.string.compat_clear)).performClick()
            bottom()
            shoot("compatibility-speech")
            button(s(R.string.compat_preview)).performClick()
            val preview = checkNotNull(screen.dialog)
            val report = checkNotNull(preview.findViewById<TextView>(android.R.id.message)).text.toString()
            assertTrue(report.startsWith("Samsung SM-S928B · Android 16"))
            assertTrue(report.contains("Speech heard by both people · Yes"))
            assertFalse(report.contains(Fixtures.SUBSCRIPTION.toString()))
            assertNull(clipboard)
            preview.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            idle()
            assertNull(clipboard)
            button(s(R.string.compat_preview)).performClick()
            val frozen = checkNotNull(screen.dialog)
            show(observed.copy(test = observed.test.copy(callIn = TestEvidence.Call(Result.worked, 5100, 5000, 8700))))
            assertTrue(shown(s(R.string.compat_heard_in)))
            frozen.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            idle()
            assertEquals(report, clipboard)
            assertEquals(1, calls.count { it == "copy" })
            assertTrue(screen.back())
            assertFalse(screen.wizard.keepScreenOn)
            assertEquals("watch:false", calls.last { it.startsWith("watch:") })
            row(s(R.string.wz_s_test)).performClick()
            assertFalse(shown(s(R.string.compat_heard_out)))
            show(observed)
            button(s(R.string.compat_preview)).performClick()
            val fresh = checkNotNull(screen.dialog).findViewById<TextView>(android.R.id.message)!!.text.toString()
            assertFalse(fresh.contains("Speech heard by both people · Yes"))
            screen.conceal()
            idle()
            assertFalse(screen.wizard.keepScreenOn)
            assertNull(screen.dialog)
        }
    }

    @Test fun everyPageLight() = pages(night = false)

    @Test fun everyPageDark() = pages(night = true)

    /** Each page and state on the design's boards, walked in order as the owner would. */
    private fun pages(night: Boolean) {
        start(night)
        val base = setup().copy(power = optimised, rootOffered = true, permissions = Permissions())
        show(base)
        // Welcome: the seven steps, and Start.
        assertEquals(Page.welcome, screen.wizard.page)
        WizardView.STEPS.forEach { (title, _) -> assertTrue(shown(s(title))) }
        assertTrue(shown(s(R.string.wz_welcome_note)))
        shoot("welcome")
        button(s(R.string.wz_start)).performClick()

        // 1 Root access: the three choices; nothing runs su until Use root is chosen.
        assertEquals(Page.root, screen.wizard.page)
        assertTrue(shown(s(R.string.wz_step_spoken, 1, s(R.string.wz_s_root))))
        assertFalse(cont().isEnabled)
        assertEquals("preparing:false", calls.last { it.startsWith("preparing:") })
        shoot("root")
        target(CallsChoice.root).performClick()
        assertEquals("choose:root", calls.last())
        show(base.copy(choice = CallsChoice.root, helper = Helper.starting, recovery = RecoveryOptions(rootAudio = true)))
        assertEquals("preparing:true", calls.last { it.startsWith("preparing:") })
        assertTrue(shown(s(R.string.wz_root_asking)))
        shoot("root-asking")
        show(base.copy(choice = CallsChoice.root, helper = Helper.rootRunning, recovery = RecoveryOptions(rootAudio = true),
            prepared = Prepared(control = true, dialerKept = true)))
        assertTrue(shown(s(R.string.wz_root_works)) && shown(s(R.string.wz_chip_set)) && shown(s(R.string.wz_chip_same)))
        assertTrue(cont().isEnabled)
        shoot("root-works")
        // No root: Shizuku, started by hand after every restart.
        show(base.copy(choice = CallsChoice.shizuku, helper = Helper.needsOk))
        assertTrue(shown(s(R.string.wz_shizuku_warn)) && shown(s(R.string.wz_shizuku_control)))
        assertFalse(cont().isEnabled)
        button(s(R.string.wz_allow)).performClick()
        assertEquals("allowShizuku", calls.last())
        shoot("root-shizuku")
        show(base.copy(choice = CallsChoice.shizuku, helper = Helper.notRunning))
        button(s(R.string.act_open_shizuku)).performClick()
        assertEquals("shizuku", calls.last())
        left().performClick()
        assertEquals("choose:textsOnly", calls.last())
        show(base.copy(choice = CallsChoice.textsOnly))
        assertTrue(shown(s(R.string.wz_texts_only_text)))
        assertTrue(cont().isEnabled)
        shoot("root-texts-only")
        cont().performClick()
        assertEquals("mark:root", calls.last { it.startsWith("mark:") })

        // 2 Permissions: Android's own prompts; Allow all while two or more are undecided.
        val chosen = base.copy(choice = CallsChoice.root, helper = Helper.rootRunning, recovery = RecoveryOptions(rootAudio = true),
            done = setOf(Step.root))
        show(chosen)
        assertEquals(Page.permissions, screen.wizard.page)
        assertFalse(cont().isEnabled)
        button(s(R.string.wz_allow_all)).performClick()
        assertEquals("askAll:${Ask.entries}", calls.last())
        show(chosen.copy(permissions = Permissions(phone = true, calls = true), refused = setOf(Ask.texts)))
        assertTrue(shown(s(R.string.wz_perm_refused)) && shown(s(R.string.wz_perm_texts_off)))
        assertFalse(shown(s(R.string.wz_allow_all)))
        assertTrue(cont().isEnabled)
        button(s(R.string.act_app_settings)).performClick()
        assertEquals("ask:texts", calls.last())
        // Spam labels: optional, with Android's notification access and its restricted-setting hint.
        assertTrue(shown(s(R.string.wz_perm_spam_line)) && shown(s(R.string.rec_spam_restricted)))
        screen.all().single { it.isShown && it.contentDescription == "Open settings, Spam labels" }.performClick()
        assertEquals("spamLabels", calls.last())
        shoot("permissions")
        bottom()
        shoot("permissions-spam-off")
        show(chosen.copy(permissions = Permissions(phone = true, calls = true), refused = setOf(Ask.texts), spamLabels = SpamAccess.on))
        assertTrue(shown(s(R.string.wz_perm_spam_line)) && !shown(s(R.string.rec_spam_restricted)))
        assertTrue(cont().isEnabled)
        bottom()
        shoot("permissions-spam-on")
        cont().performClick()

        // 3 Battery: Android's prompt, or its battery settings when background use is restricted.
        val permitted = chosen.copy(permissions = Fixtures.all, done = setOf(Step.root, Step.permissions))
        show(permitted)
        assertEquals(Page.battery, screen.wizard.page)
        assertFalse(cont().isEnabled)
        button(s(R.string.wz_battery_allow)).performClick()
        assertEquals("battery", calls.last())
        shoot("battery")
        show(permitted.copy(power = Power(restricted = true)))
        assertTrue(shown(s(R.string.wz_battery_settings)) && shown(s(R.string.wz_battery_background_restricted)))
        show(permitted.copy(power = unrestricted))
        assertTrue(cont().isEnabled)
        cont().performClick()

        // 4 Start by itself: one switch, and what comes back when with root.
        val powered = permitted.copy(power = unrestricted, done = setOf(Step.root, Step.permissions, Step.battery))
        show(powered)
        assertEquals(Page.startByItself, screen.wizard.page)
        assertTrue(cont().isEnabled)
        target("start").performClick()
        assertEquals("start:true", calls.last())
        show(powered.copy(recovery = RecoveryOptions(automatic = true, rootAudio = true)))
        assertTrue(shown(s(R.string.wz_root_boot)) && shown(s(R.string.wz_root_unlock)) && shown(s(R.string.wz_start_note)))
        assertTrue(target("start").contentDescription == s(R.string.wz_start_switch))
        // Stay awake while plugged in: off by default, and offered once Start by itself is on.
        assertTrue(shown(s(R.string.wz_standby_switch)) && shown(s(R.string.wz_standby_off)) && shown(s(R.string.wz_standby_note)))
        shoot("start")
        target("standby").performClick()
        assertEquals("standby:true", calls.last())
        val awake = powered.copy(recovery = RecoveryOptions(automatic = true, rootAudio = true, standby = true), standby = StandbyState.awake)
        show(awake)
        assertTrue(shown(s(R.string.wz_standby_awake)))
        shoot("start-standby")
        for ((state, text) in listOf(StandbyState.hot to R.string.wz_standby_hot, StandbyState.unplugged to R.string.wz_standby_unplugged,
            StandbyState.unknown to R.string.wz_standby_unknown, StandbyState.unavailable to R.string.wz_standby_unavailable)) {
            show(awake.copy(standby = state))
            assertTrue(shown(s(text)))
        }
        // It can always be turned off, even with Start by itself off; on only with it.
        show(awake.copy(recovery = RecoveryOptions(standby = true)))
        assertTrue(target("standby").isEnabled)
        target("standby").performClick()
        assertEquals("standby:false", calls.last())
        show(powered)
        assertTrue(shown(s(R.string.wz_standby_needs_start)))
        assertFalse(target("standby").isEnabled)
        show(powered.copy(recovery = RecoveryOptions(automatic = true, rootAudio = true)))
        cont().performClick()

        // 5 SIM and home Wi-Fi, with the SIM PIN read through root.
        val ready = powered.copy(recovery = RecoveryOptions(automatic = true, rootAudio = true), done = early,
            choices = listOf(Choice(Fixtures.SUBSCRIPTION, 0), Choice(40001, 1, embedded = true)))
        show(ready)
        assertEquals(Page.sim, screen.wizard.page)
        target(Fixtures.SUBSCRIPTION).performClick()
        assertEquals("pick:${Fixtures.SUBSCRIPTION}", calls.last { it.startsWith("pick:") })
        screen.all().filterIsInstance<CheckBox>().single { it.isShown }.performClick()
        show(ready.copy(simPin = SimPin.on))
        assertTrue(shown(s(R.string.wz_sim_pin_on)))
        button(s(R.string.wz_open_security)).performClick()
        assertEquals("security", calls.last())
        assertTrue(cont().isEnabled)
        shoot("sim-pin-on")
        show(ready.copy(simPin = SimPin.off))
        assertTrue(shown(s(R.string.wz_sim_pin_off)))
        shoot("sim")
        cont().performClick()

        // 6 Scan the code: the camera first, asked here.
        val scanning = ready.copy(simPin = SimPin.off)
        show(scanning)
        assertEquals(Page.scan, screen.wizard.page)
        assertTrue(shown(s(R.string.wz_camera_text)))
        button(s(R.string.wz_camera_allow)).performClick()
        assertEquals("camera", calls.last())
        shoot("scan-camera")
        screen.wizard.cameraRefused = true
        show(scanning.copy(noteId = 1))
        assertTrue(shown(s(R.string.wz_camera_refused)))
        shoot("scan-camera-refused")
        screen.wizard.cameraRefused = false
        // Looking: the viewfinder, the light and Type it instead.
        show(scanning.copy(camera = true))
        assertTrue(shown(s(R.string.wz_looking)) && shown(s(R.string.wz_scan_text)))
        assertTrue(screen.wizard.keepScreenOn)
        shoot("scan")
        val holder = surface().holder
        screen.wizard.surfaceCreated(holder)
        assertEquals(listOf("start"), lens.events)
        screen.all().first { it.isShown && it.contentDescription == s(R.string.wz_light_on) }.performClick()
        assertEquals("torch:true", lens.events.last())
        // Another code: the amber line in the viewfinder; it keeps looking.
        screen.wizard.scanned(Scan.Other)
        assertTrue(shown(s(R.string.wz_other_code)))
        assertTrue(submitted.isEmpty())
        shoot("scan-other")
        // Read: straight to Link with the chosen SIM, the camera closed.
        val bytes = Fixtures.INVITATION.encodeToByteArray()
        screen.wizard.scanned(Scan.Invitation(bytes))
        assertEquals(Fixtures.SUBSCRIPTION, submitted.single().second)
        assertEquals("stop", lens.events.last())
        assertTrue(screen.claiming)
        idle()
        assertTrue(shown(s(R.string.wz_scan_read)))
        shoot("scan-asking")
        screen.claiming = false
        show(scanning.copy(camera = true, saved = Saved.pending, state = State.pending, slot = 1, answered = true,
            comparison = Fixtures.CODE))
        assertTrue(shown(s(R.string.wz_confirm_banner)))
        // The screen stays on while the claim waits; there is no Continue until Link confirms.
        assertTrue(screen.wizard.keepScreenOn)
        assertTrue(screen.all().filterIsInstance<Button>().none { it.isShown && it.getTag(R.id.gw_target) == "continue" })
        // Confirmed in the Link app.
        val linked = scanning.copy(camera = true, saved = Saved.paired, state = State.paired, slot = 1, requested = Routes.OFF)
        show(linked)
        assertTrue(shown(s(R.string.wz_paired_title)) && shown(s(R.string.wz_paired_sim, 1)))
        assertTrue(cont().isEnabled)
        shoot("scan-paired")
        cont().performClick()

        // 7 Try a call and text: watched, never placed or sent.
        assertEquals(Page.test, screen.wizard.page)
        idle()
        assertEquals("watch:true", calls.last { it.startsWith("watch:") })
        assertTrue(shown(s(R.string.wz_step_optional, 7)))
        assertFalse(cont().isEnabled)
        assertEquals(s(R.string.wz_skip_now), left().text)
        shoot("test")
        // Back from here shows Paired, never the scanner again.
        assertTrue(screen.back())
        assertEquals(Page.scan, screen.wizard.page)
        assertTrue(shown(s(R.string.wz_paired_title)))
        assertEquals("watch:false", calls.last { it.startsWith("watch:") })
        cont().performClick()
        val under = TestEvidence.Checks(
            callOut = TestEvidence.Call(Result.worked, 42_000, 41_000, 42_000),
            callIn = TestEvidence.Call(Result.inCall, 6_000, 1_000, 7_000),
            textOut = TestEvidence.Text(Result.worked, delivered = true),
        )
        show(linked.copy(requested = Fixtures.both, test = under))
        assertTrue(shown(s(R.string.wz_worked_call, "0:42")) && shown(s(R.string.wz_in_call_from_phone)) && shown(s(R.string.wz_sent_delivered)))
        assertTrue(shown(s(R.string.wz_on_at_link)))
        assertEquals(s(R.string.wz_skip_rest), left().text)
        assertTrue(cont().isEnabled)
        shoot("test-under-way")
        cont().performClick()
        assertEquals("test:finished", calls.last { it.startsWith("test:") })

        // Done, then Status.
        assertEquals(Page.done, screen.wizard.page)
        show(linked.copy(requested = Fixtures.both, testEnd = TestEnd.finished, recovery = RecoveryOptions(true, true),
            choice = CallsChoice.root, helper = Helper.rootRunning, permissions = Fixtures.all, power = unrestricted))
        assertTrue(shown(s(R.string.wz_done_text)) && shown(activity.resources.getQuantityString(R.plurals.wz_done_test, 2, 2)))
        shoot("done")
        button(s(R.string.act_go_status)).performClick()
        assertNull(screen.wizard.page)
        assertEquals(Place.status, screen.place)
        assertEquals("watch:false", calls.last { it.startsWith("watch:") })
    }

    @Test fun scanFailuresAndTheCamera() {
        for (night in listOf(false, true)) {
            start(night)
            val f = setup().copy(done = early, camera = true)
            show(f)
            // One SIM: chosen for the owner, then confirmed with the tick.
            assertEquals(Page.sim, screen.wizard.page)
            screen.all().filterIsInstance<CheckBox>().single { it.isShown }.performClick()
            cont().performClick()
            assertEquals(Page.scan, screen.wizard.page)
            screen.wizard.surfaceCreated(surface().holder)
            assertEquals(listOf("start"), lens.events)
            // The code ran out before it was read: nothing goes to Link.
            screen.wizard.scanned(Scan.Expired)
            assertEquals("stop", lens.events.last())
            assertTrue(shown(s(R.string.wz_ran_out_title)) && shown(s(R.string.wz_once)))
            assertTrue(submitted.isEmpty())
            shoot("scan-ran-out")
            button(s(R.string.wz_scan_again)).performClick()
            assertEquals("start", lens.events.last())
            // The camera gave up after two minutes without a code.
            screen.wizard.cameraFailed(CodeCamera.Failure.timedOut)
            assertTrue(shown(s(R.string.wz_camera_timeout)))
            shoot("scan-timed-out")
            button(s(R.string.wz_scan_again)).performClick()
            // No camera on this Pixel: type it instead.
            screen.wizard.cameraFailed(CodeCamera.Failure.noCamera)
            assertTrue(shown(s(R.string.wz_camera_gone)))
            assertTrue(screen.all().filterIsInstance<Button>().none { it.isShown && it.text == s(R.string.wz_scan_again) })
            left().performClick()
            assertTrue(shown(s(R.string.link_hidden)))
            shoot("type")
            assertEquals(s(R.string.wz_scan_instead), left().text)
            left().performClick()
            // The page hides: the camera closes, and a late frame's code is wiped and dropped.
            screen.wizard.cameraFailed(CodeCamera.Failure.error)
            assertTrue(shown(s(R.string.wz_camera_stopped)))
            button(s(R.string.wz_scan_again)).performClick()
            assertEquals("start", lens.events.last())
            assertTrue(screen.back())
            assertEquals(Page.sim, screen.wizard.page)
            assertEquals("stop", lens.events.last())
            assertFalse(screen.wizard.keepScreenOn)
            val late = Fixtures.INVITATION.encodeToByteArray()
            screen.wizard.scanned(Scan.Invitation(late))
            assertTrue(submitted.isEmpty())
            assertTrue(late.all { it == 0.toByte() })
            // Leaving the app closes it too.
            cont().performClick()
            screen.wizard.surfaceCreated(surface().holder)
            screen.conceal()
            assertEquals("stop", lens.events.last())
        }
    }

    @Test fun rotationKeepsThePageAndNothingPrivate() {
        start()
        val f = setup().copy(done = early)
        show(f)
        screen.all().filterIsInstance<CheckBox>().single { it.isShown }.performClick()
        cont().performClick()
        left().performClick()
        screen.field.setText(Fixtures.INVITATION)
        val state = Bundle().also { screen.saveSetup(it) }
        val words = state.keySet().joinToString { "$it=${state.get(it)}" }
        assertFalse(words.contains(Fixtures.INVITATION))
        start()
        screen.restoreSetup(state)
        screen.restore(Place.status.name, null)
        show(f)
        assertEquals(Page.scan, screen.wizard.page)
        assertEquals(Fixtures.SUBSCRIPTION, screen.wizard.chosen)
        assertTrue(screen.field.isShown)
        assertTrue(screen.field.text.isEmpty())
        // A step opened alone keeps where it returns to.
        show(paired())
        screen.open(Place.recovery)
        screen.openGuide(Guide.restart)
        row(s(R.string.ar_calls_off)).performClick()
        val turned = Bundle().also { screen.saveSetup(it) }
        start()
        screen.restoreSetup(turned)
        screen.restore(Place.recovery.name, Guide.restart.name)
        show(paired())
        assertEquals(Page.root to Origin.row, screen.wizard.page to screen.wizard.origin)
        assertTrue(screen.back())
        assertEquals(Guide.restart, screen.guide)
    }

    @Test fun startByItselfWithShizukuAtLargeText() {
        start(scale = 1.3f)
        show(setup().copy(done = setOf(Step.root, Step.permissions, Step.battery), choice = CallsChoice.shizuku,
            helper = Helper.running, recovery = RecoveryOptions(automatic = true)))
        assertEquals(Page.startByItself, screen.wizard.page)
        assertTrue(shown(s(R.string.wz_shizuku_boot)) && shown(s(R.string.wz_shizuku_unlock)))
        shoot("start-shizuku-large-text")
        // Text wraps instead of cutting off, and Continue stays in reach.
        screen.all().filterIsInstance<TextView>().filter { it.isShown && it.layout != null }.forEach { view ->
            for (line in 0 until view.layout.lineCount) assertEquals(view.text.toString(), 0, view.layout.getEllipsisCount(line))
        }
        val place = android.graphics.Rect().also { cont().getDrawingRect(it) }
        screen.offsetDescendantRectToMyCoords(cont(), place)
        assertTrue(place.toString(), place.height() > 0 && place.bottom <= H)
    }

    @Test fun afterARestartRecordsTheLastStart() {
        for (night in listOf(false, true)) {
            start(night)
            val started = BootLog.Start(BootLog.Trigger.locked_boot, Fixtures.wall - 2 * 60_000, beforeUnlock = true,
                callsSince = Fixtures.wall - 60_000, callsBeforeUnlock = true)
            show(paired().copy(choice = CallsChoice.root, helper = Helper.rootRunning, control = true, monitoring = true,
                recovery = RecoveryOptions(true, true), boot = started, unlocked = false))
            screen.openGuide(Guide.restart)
            assertTrue(shown(s(R.string.ar_started_before, "21:02")) && shown(s(R.string.ar_texts_wait)))
            assertTrue(shown(s(R.string.ar_calls_since_before, "21:03")))
            assertTrue(shown(s(R.string.ar_if_off)) && shown(s(R.string.ar_nothing)))
            shoot("after-restart")
            // Status says it starts by itself, without the keep-open note.
            screen.open(Place.status)
            assertTrue(shown(s(R.string.px_start_on)))
            assertFalse(shown(s(R.string.note_keep_open_short)))
            show(paired())
            assertTrue(shown(s(R.string.px_start_off)) && shown(s(R.string.note_keep_open_short)))
        }
    }

    /** The Link app says: Setup › Confirm Link, type it in Invitation from Link, tap Pair with Link. */
    @Test fun theLinkAppsWordsLeadToTheTypedCode() {
        start()
        show(setup().copy(done = early, camera = true))
        screen.all().filterIsInstance<CheckBox>().single { it.isShown }.performClick()
        cont().performClick()
        assertEquals(Page.scan, screen.wizard.page)
        button(s(R.string.wz_type)).performClick()
        assertTrue(shown("Confirm Link") && shown("Invitation from Link"))
        assertTrue(screen.all().filterIsInstance<Button>().any { it.isShown && it.text == "Pair with Link" })
    }

    @Test fun theNoReplyCardNamesNoAddress() {
        start()
        show(setup().copy(done = early, saved = Saved.pending, state = State.retry, slot = 1, noReply = NoReply.notLink))
        assertEquals(Page.scan, screen.wizard.page)
        assertTrue(shown(s(R.string.wz_not_link)))
        assertFalse(texts().any { it.contains(Fixtures.ADDRESS) || it.contains("8443") })
    }

    private companion object {
        const val W = 1236
        const val H = 2676
    }
}
