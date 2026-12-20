package nl.digitalpals.link.gateway.pairing

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.SystemClock
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import nl.digitalpals.link.gateway.NoReply
import nl.digitalpals.link.gateway.Saved
import nl.digitalpals.link.gateway.TestEvidence
import nl.digitalpals.link.gateway.contract.typedInvitation

/** The wizard's pages: Welcome, the seven steps in order, and Done (design section 2). */
internal enum class Page(val step: Step?) {
    welcome(null), root(Step.root), permissions(Step.permissions), battery(Step.battery),
    startByItself(Step.startByItself), sim(Step.simAndWifi), scan(Step.scan), test(Step.test), done(null),
    /** Optional side trip from Welcome, outside the sequence of seven steps. */
    phone(null);

    /** 1 to 7 for a step, 0 for Welcome and Done. */
    val number get() = step?.let { it.ordinal + 1 } ?: 0

    companion object {
        fun of(step: Step) = entries.first { it.step == step }
    }
}

/**
 * How a page opened: the whole wizard in order, one step from Setup's list (Continue and Back return
 * to where it opened), or Setup's Continue setup (Continue goes to the next step that needs the owner).
 */
internal enum class Origin { flow, row, fix }

/** A step's state in Setup's list (design section 3). */
internal enum class Mark { done, needsYou, notTried }

/** The wizard's rules, from the gathered facts only. Pure, so the JVM tests check each table. */
internal object Rules {
    /** The wizard opens by itself while nothing is paired or a claim waits for the owner. */
    fun opens(f: Facts) = f.saved == Saved.none || f.saved == Saved.pending

    /** Step 5 as chosen on screen: home Wi-Fi, an active SIM chosen and the only-SIM tick. */
    fun simChosen(f: Facts, chosen: Int?, only: Boolean) = f.wifi == Wifi.connected && f.permissions.phone &&
        only && chosen != null && f.choices.orEmpty().any { it.subscription == chosen }

    /** Whether Continue (Finish on step 7) is on. */
    fun ready(page: Page, f: Facts, simChosen: Boolean): Boolean = when (page) {
        Page.welcome, Page.phone, Page.startByItself, Page.done -> true
        Page.root -> when (f.choice) {
            CallsChoice.root -> f.helper == Helper.rootRunning
            CallsChoice.shizuku -> f.helper == Helper.running
            CallsChoice.textsOnly -> true
            null -> false
        }
        Page.permissions -> f.permissions.phone
        Page.battery -> f.power.unrestricted
        Page.sim -> f.holds || simChosen
        Page.scan -> f.saved == Saved.paired
        Page.test -> f.test.anyWorked
    }

    /** Whether the wizard counts a step as done when it resumes. */
    fun finished(step: Step, f: Facts, simDone: Boolean) = when (step) {
        Step.simAndWifi -> f.holds || simDone
        Step.scan -> f.saved == Saved.paired
        Step.test -> f.testEnd != TestEnd.none
        else -> step in f.done
    }

    /** Where the wizard resumes: Welcome before anything, else the first step that isn't done. */
    fun resume(f: Facts, simDone: Boolean): Page {
        if (f.done.isEmpty() && !f.holds && !simDone) return Page.welcome
        return Step.entries.firstOrNull { !finished(it, f, simDone) }?.let(Page::of) ?: Page.done
    }

    fun mark(step: Step, f: Facts): Mark = when (step) {
        Step.root -> when (f.choice) {
            null -> Mark.needsYou
            CallsChoice.root -> if (f.helper.isRoot && f.helper != Helper.rootFailed) Mark.done else Mark.needsYou
            CallsChoice.shizuku -> if (f.helper == Helper.running) Mark.done else Mark.needsYou
            CallsChoice.textsOnly -> Mark.done
        }
        Step.permissions -> if (permitted(f)) Mark.done else Mark.needsYou
        Step.battery -> if (f.power.unrestricted) Mark.done else Mark.needsYou
        Step.startByItself -> if (f.recovery.automatic) Mark.done else Mark.needsYou
        Step.simAndWifi -> if (f.holds && !f.broken) Mark.done else Mark.needsYou
        Step.scan -> if (f.saved == Saved.paired) Mark.done else Mark.needsYou
        Step.test -> if (f.testEnd == TestEnd.finished) Mark.done else Mark.notTried
    }

    /** Phone access and texts, and calls unless step 1 chose texts only. Notifications are recommended. */
    fun permitted(f: Facts) = f.permissions.phone && f.permissions.texts &&
        (f.permissions.calls || f.choice == CallsChoice.textsOnly)

    fun needs(f: Facts) = Step.entries.filter { mark(it, f) == Mark.needsYou }

    /** Setup's rows open their step alone, except the pairing's own steps once a pairing exists. */
    fun opensAlone(step: Step, f: Facts) = !(f.holds && (step == Step.simAndWifi || step == Step.scan))

    /** Continue setup: the first step after [after] that needs the owner and opens alone. */
    fun nextFix(f: Facts, after: Step? = null) =
        needs(f).firstOrNull { (after == null || it > after) && opensAlone(it, f) }
}

/** The camera behind the scan step, so tests can stand in for it. */
internal interface Lens {
    fun start(holder: SurfaceHolder)
    fun torch(on: Boolean)
    fun stop()
}

private class CameraLens(context: Context, onScan: (Scan) -> Unit, onFailure: (CodeCamera.Failure) -> Unit) : Lens {
    private val camera = CodeCamera(context, onScan = onScan, onFailure = onFailure)
    override fun start(holder: SurfaceHolder) = camera.start(holder.surface)
    override fun torch(on: Boolean) = camera.torch(on)
    override fun stop() = camera.stop()
}

/** The viewfinder's frame: four white corners. Decorative. */
private class Corners(context: Context, private val stroke: Float, private val length: Float) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = stroke
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val s = stroke / 2
        val r = length / 3
        path.reset()
        path.moveTo(s, length); path.lineTo(s, s + r); path.quadTo(s, s, s + r, s); path.lineTo(length, s)
        path.moveTo(w - length, s); path.lineTo(w - s - r, s); path.quadTo(w - s, s, w - s, s + r); path.lineTo(w - s, length)
        path.moveTo(w - s, h - length); path.lineTo(w - s, h - s - r); path.quadTo(w - s, h - s, w - s - r, h - s); path.lineTo(w - length, h - s)
        path.moveTo(length, h - s); path.lineTo(s + r, h - s); path.quadTo(s, h - s, s, h - s - r); path.lineTo(s, h - length)
        canvas.drawPath(path, paint)
    }
}

/**
 * The setup wizard, full screen over Link Gateway's places: a top bar with Back and “Step n of 7”, a
 * seven-part progress bar, the page, and an action bar. It holds only what the owner chose on screen
 * (the SIM, the tick, typing instead of scanning). The invitation stays in its field and in a scanned
 * code's bytes until they go to Link; neither, nor a camera frame or the code, ever becomes saved state.
 */
internal class WizardView(context: Context, private val k: Kit, private val p: Palette, private val screen: GatewayScreen) :
    LinearLayout(context), SurfaceHolder.Callback {
    private fun s(id: Int, vararg args: Any): String = context.getString(id, *args)
    private val actions get() = screen.actions

    var page: Page? = null
        private set
    var origin = Origin.flow
        private set
    /** Where a step opened alone returns to. */
    private var from: Pair<Place, Guide?> = Place.setup to null

    // The SIM step and the scan step as the owner left them. Plain choices, never the invitation.
    var chosen: Int? = null
    var only = false
    var simDone = false
    var typing = false
    /** Android stopped asking for the camera. */
    var cameraRefused = false
    private var expired = false
    private var otherUntil = 0L
    private var failure: CodeCamera.Failure? = null
    /** The note “Scan again” put away. */
    private var cleared = Long.MIN_VALUE
    /** Checks that worked when the test finished, for Done's summary only. */
    private var worked: Int? = null
    private var outgoing = Speech.unconfirmed
    private var incoming = Speech.unconfirmed

    private fun clearAnswers() {
        outgoing = Speech.unconfirmed
        incoming = Speech.unconfirmed
    }
    private var torch = false
    private var lens: Lens? = null
    private var holder: SurfaceHolder? = null
    private var wantCamera = false
    /** The screen left view: no camera until it shows again, even while the surface lingers. */
    private var concealed = false
    internal var lenses: (Context, (Scan) -> Unit, (CodeCamera.Failure) -> Unit) -> Lens = ::CameraLens

    private val back = k.iconButton(R.drawable.ic_back, s(R.string.back)) { screen.back() }
    private val label = k.text("", 14f, p.onSurface, strong = true, spacing = 1.2f)
    private val bar = k.line(4)
    private val progress = k.line(4)
    private val scroll = ScrollView(context)
    private val column = k.column()
    private val actionBar = k.line(8)

    // The viewfinder stays one view across checks so the camera keeps running.
    private val preview = SurfaceView(context).apply {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        holder.addCallback(this@WizardView)
    }
    private val finderNote = FrameLayout(context).apply { accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE }
    private val light = k.iconButton(R.drawable.ic_light, s(R.string.wz_light_on)) { light() }.apply {
        background = android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), k.circle(0xCC000000.toInt()), null)
        (getChildAt(0) as android.widget.ImageView).setColorFilter(Color.WHITE)
    }
    private val finder = FrameLayout(context).apply {
        background = k.shape(0xFF101114.toInt(), 16f)
        clipToOutline = true
        addView(preview, FrameLayout.LayoutParams(-1, -1))
        addView(Corners(context, k.dp(3).toFloat(), k.dp(28).toFloat()), FrameLayout.LayoutParams(k.dp(200), k.dp(200), Gravity.CENTER))
        addView(light, FrameLayout.LayoutParams(k.dp(48), k.dp(48), Gravity.TOP or Gravity.END).apply {
            topMargin = k.dp(8)
            marginEnd = k.dp(8)
        })
        addView(finderNote, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
            setMargins(k.dp(12), 0, k.dp(12), k.dp(12))
        })
    }

    init {
        orientation = VERTICAL
        setBackgroundColor(p.surface)
        visibility = GONE
        bar.setPadding(k.dp(4), 0, k.dp(16), 0)
        bar.addView(back)
        bar.addView(k.heading(label), k.lp(0, -2, weight = 1f).apply { marginStart = k.dp(4) })
        addView(bar, k.lp(-1, k.dp(64)))
        progress.setPadding(k.dp(16), 0, k.dp(16), 0)
        repeat(7) { progress.addView(View(context), k.lp(0, k.dp(4), weight = 1f)) }
        progress.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        addView(progress, k.lp(-1, k.dp(4)))
        column.setPadding(k.dp(16), k.dp(16), k.dp(16), k.dp(24))
        scroll.isFillViewport = true
        scroll.addView(column, FrameLayout.LayoutParams(-1, -2))
        addView(scroll, k.lp(-1, 0, weight = 1f))
        actionBar.setPadding(k.dp(16), k.dp(8), k.dp(16), k.dp(16))
        addView(actionBar, k.lp(-1, -2))
    }

    fun insets(top: Int, bottom: Int, typingOpen: Boolean) {
        bar.setPadding(k.dp(4), top, k.dp(16), 0)
        bar.layoutParams.height = k.dp(64) + top
        actionBar.visibility = if (typingOpen) GONE else VISIBLE
        actionBar.setPadding(k.dp(16), k.dp(8), k.dp(16), k.dp(16) + bottom)
    }

    // ---- Navigation -------------------------------------------------------------

    /** Opens [target]; [how] decides where Continue and Back go. */
    fun open(target: Page, how: Origin, returnTo: Pair<Place, Guide?> = Place.setup to null) {
        leave(target)
        page = target
        origin = how
        if (how != Origin.flow) from = returnTo
        scroll.scrollTo(0, 0)
    }

    /** Closes the wizard; the caller shows a place. */
    fun close() {
        leave(null)
        page = null
    }

    val returnTo get() = from

    private fun leave(next: Page?) {
        if (page == Page.test && next != Page.test) {
            clearAnswers()
            screen.dropChecks()
        }
        if (page == Page.scan && next != Page.scan) {
            typing = false
            expired = false
            failure = null
            otherUntil = 0
        }
    }

    /** Back: one page back in the wizard, or where a single step came from. False: Android leaves. */
    fun back(): Boolean {
        val current = page ?: return false
        if (origin != Origin.flow) {
            screen.closeWizard(from.first, from.second)
            return true
        }
        if (current == Page.scan && typing && !screen.facts().holds) {
            typing = false
            screen.redraw()
            return true
        }
        if (current == Page.welcome) return false
        open(if (current == Page.phone) Page.welcome else Page.entries[current.ordinal - 1], Origin.flow)
        screen.redraw()
        return true
    }

    val canGoBack get() = page != null && !(origin == Origin.flow && page == Page.welcome)

    private fun next(current: Page) {
        val f = screen.facts()
        current.step?.let { step ->
            when (step) {
                Step.test -> {
                    worked = f.test.let { c -> listOf(c.callOut.result, c.callIn.result, c.textOut.result, c.textIn.result) }
                        .count { it == TestEvidence.Result.worked }
                    actions.endTest(TestEnd.finished)
                }
                Step.simAndWifi -> {
                    if (!f.holds) simDone = true
                    actions.mark(step)
                }
                else -> actions.mark(step)
            }
        }
        when (origin) {
            Origin.flow -> if (current == Page.done) screen.closeWizard(Place.status, null)
                else open(Page.entries[current.ordinal + 1], Origin.flow)
            Origin.row -> screen.closeWizard(from.first, from.second)
            Origin.fix -> Rules.nextFix(f, current.step)?.let { open(Page.of(it), Origin.fix, from) }
                ?: screen.closeWizard(from.first, from.second)
        }
        screen.redraw()
    }

    private fun skipTest(f: Facts) {
        worked = null
        actions.endTest(TestEnd.skipped)
        if (origin == Origin.flow) open(Page.done, Origin.flow)
        else screen.closeWizard(from.first, from.second)
        screen.redraw()
    }

    fun save(state: android.os.Bundle) {
        page?.let { state.putString(PAGE, it.name) }
        state.putString(ORIGIN, origin.name)
        state.putString(FROM, from.first.name)
        from.second?.let { state.putString(FROM_GUIDE, it.name) }
        state.putBoolean(TYPING, typing)
        state.putBoolean(CAMERA_REFUSED, cameraRefused)
    }

    fun restore(state: android.os.Bundle) {
        page = Page.entries.firstOrNull { it.name == state.getString(PAGE) }
        origin = Origin.entries.firstOrNull { it.name == state.getString(ORIGIN) } ?: Origin.flow
        from = (Place.entries.firstOrNull { it.name == state.getString(FROM) } ?: Place.setup) to
            Guide.entries.firstOrNull { it.name == state.getString(FROM_GUIDE) }
        typing = state.getBoolean(TYPING)
        cameraRefused = state.getBoolean(CAMERA_REFUSED)
    }

    /** The SIM step starts again: a new pairing chooses and confirms its SIM. */
    fun resetSim() {
        chosen = null
        only = false
        simDone = false
    }

    /** The screen left view: the camera closes and the light goes off. */
    fun conceal() {
        concealed = true
        clearAnswers()
        stopCamera()
        actions.preparing(false)
    }

    /** A fresh check arrived for a visible screen. */
    fun reveal() {
        concealed = false
    }

    // ---- Rendering ---------------------------------------------------------------

    fun render(d: Dashboard?) {
        val current = page
        visibility = if (current == null) GONE else VISIBLE
        if (current == null || d == null) {
            keepScreenOn = false
            stopCamera()
            if (current == null) {
                actions.preparing(false)
                actions.watchTest(false)
            }
            return
        }
        val f = d.facts
        val n = current.number
        back.visibility = if (current == Page.welcome || current == Page.done) GONE else VISIBLE
        label.text = when {
            n == 0 -> s(R.string.title)
            current == Page.test -> s(R.string.wz_step_optional, n)
            else -> s(R.string.wz_step, n)
        }
        label.textSize = if (n == 0) 22f else 14f
        (label.layoutParams as LayoutParams).marginStart = k.dp(if (n == 0) 12 else 4)
        progress.visibility = if (n == 0) INVISIBLE else VISIBLE
        for (i in 0 until progress.childCount) {
            progress.getChildAt(i).background = k.shape(if (i < n) p.primary else p.outlineVariant, 2f)
        }
        screen.swap(column, page(current, d))
        screen.swap(actionBar, actionRow(current, d))
        placeFinder()
        actions.preparing(current == Page.root && (f.choice == CallsChoice.root || f.choice == CallsChoice.shizuku))
        if (!concealed) actions.watchTest(current == Page.test)
        actions.pick(if (current == Page.sim && !f.holds) chosen else null)
        val state = if (current == Page.scan) scanState(f) else null
        wantCamera = state == Scanning.looking && !concealed
        // The owner handles another phone during scanning, confirmation and the live checks.
        keepScreenOn = !concealed && (current == Page.test || state == Scanning.looking ||
            state == Scanning.asking || state == Scanning.confirm)
        syncCamera()
    }

    private fun page(current: Page, d: Dashboard): LinearLayout {
        val f = d.facts
        val out = k.column()
        // After unpairing the wizard covers the tabs. Keep manual recovery reachable without pairing again.
        if (Rules.opens(f) && f.management.restoreBlocked) {
            d.pixelWarning?.let { out.addView(screen.box(it), k.lp(bottom = 16)) }
        }
        when (current) {
            Page.welcome -> welcome(out)
            Page.phone -> compatibility(out, d, beforeSetup = true)
            Page.root -> root(out, f)
            Page.permissions -> permissions(out, f)
            Page.battery -> battery(out, f)
            Page.startByItself -> startByItself(out, f)
            Page.sim -> sim(out, f)
            Page.scan -> scan(out, d)
            Page.test -> compatibility(out, d, beforeSetup = false)
            Page.done -> done(out, f)
        }
        return out
    }

    private fun actionRow(current: Page, d: Dashboard): LinearLayout {
        val f = d.facts
        // The page's name keeps an unchanged-looking bar from keeping the last page's buttons.
        val row = k.line(8).apply { tag = current.name }
        fun left(label: String, icon: Int? = null, action: () -> Unit) =
            row.addView(k.button(label, Style.text, icon = icon, action = action).apply { setTag(R.id.gw_target, "left") })
        fun right(label: String, on: Boolean, action: () -> Unit) {
            row.addView(View(context), k.lp(0, 1, weight = 1f))
            row.addView(k.button(label, Style.filled) { if (Rules.ready(current, screen.facts(), simChosen(screen.facts()))) action() }.apply {
                isEnabled = on
                alpha = if (on) 1f else 0.38f
                setTag(R.id.gw_target, "continue")
            })
        }
        val ready = Rules.ready(current, f, simChosen(f))
        when (current) {
            Page.welcome, Page.phone -> {
                if (current == Page.welcome) left(s(R.string.compat_open)) { open(Page.phone, Origin.flow); screen.redraw() }
                right(s(R.string.wz_start), true) { open(Page.root, Origin.flow); screen.redraw() }
            }
            Page.root -> {
                if (f.choice != CallsChoice.textsOnly && !f.inCall) left(s(R.string.wz_texts_only)) { actions.choose(CallsChoice.textsOnly) }
                right(s(R.string.act_continue), ready) { next(current) }
            }
            Page.scan -> {
                when (scanState(f)) {
                    Scanning.asking, Scanning.confirm -> left(s(R.string.act_start_over)) { screen.startOver(keepSim = false) }
                    Scanning.paired -> Unit
                    Scanning.typing -> if (!f.holds) left(s(R.string.wz_scan_instead), R.drawable.ic_scan) {
                        typing = false
                        screen.redraw()
                    }
                    else -> left(s(R.string.wz_type), R.drawable.ic_keyboard) {
                        typing = true
                        stopCamera()
                        screen.redraw()
                    }
                }
                if (f.saved == Saved.paired) right(s(R.string.act_continue), ready) { next(current) }
            }
            Page.test -> {
                val started = f.test != TestEvidence.Checks()
                left(s(if (started) R.string.wz_skip_rest else R.string.wz_skip_now)) { skipTest(f) }
                right(s(R.string.wz_finish), ready) { next(current) }
            }
            Page.done -> right(s(R.string.act_go_status), true) { next(current) }
            else -> right(s(R.string.act_continue), ready) { next(current) }
        }
        return row
    }

    private fun simChosen(f: Facts) = Rules.simChosen(f, chosen, only)

    // ---- Shared pieces ---------------------------------------------------------------

    private fun LinearLayout.put(view: View, top: Int = 12) = addView(view, k.lp(top = if (childCount == 0) 0 else top)).let { view }

    private fun head(out: LinearLayout, title: String, intro: String?, n: Int, hero: View? = null) {
        hero?.let { out.addView(it, k.lp(k.dp(56), k.dp(56), bottom = 16)) }
        out.addView(k.heading(k.text(title, 28f, p.onSurface, spacing = 1.2f)).apply {
            if (n > 0) contentDescription = s(R.string.wz_step_spoken, n, title)
        }, k.lp())
        intro?.let { out.addView(k.text(it, 14f, p.onSurfaceVariant, spacing = 1.45f), k.lp(top = 8)) }
    }

    private fun hero(icon: Int, fill: Int, ink: Int) = FrameLayout(context).apply {
        background = k.shape(fill, 16f)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(k.icon(icon, ink, 28), FrameLayout.LayoutParams(k.dp(28), k.dp(28), Gravity.CENTER))
        layoutParams = LayoutParams(k.dp(56), k.dp(56))
    }

    private fun chip(tone: Tone, word: Int, icon: Int = when (tone) {
        Tone.ok -> R.drawable.ic_tick
        Tone.warn -> R.drawable.ic_warn
        Tone.err -> R.drawable.ic_err
        else -> R.drawable.ic_remove
    }) = Chip(tone, icon, s(word))

    /** A grouped card of rows, each read as one item unless it holds a control. */
    private fun group(rows: List<View>) = k.column().apply {
        background = k.shape(p.low, 20f)
        setPadding(0, k.dp(2), 0, k.dp(2))
        clipToOutline = true
        rows.forEachIndexed { i, row ->
            if (i > 0) row.background = screen.topRule()
            addView(row, k.lp())
        }
    }

    private fun row(icon: Int, title: String, detail: String?, chip: Chip? = null, control: View? = null,
                    below: List<View> = emptyList()): LinearLayout = k.line(14).apply {
        setPadding(k.dp(14), k.dp(10), k.dp(14), k.dp(10))
        minimumHeight = k.dp(64)
        addView(k.disc(icon, p.secondaryContainer, p.onSecondaryContainer))
        val texts = k.column()
        texts.addView(k.text(title, 16f, p.onSurface, spacing = 1.3f))
        detail?.let { texts.addView(k.text(it, 14f, p.onSurfaceVariant, spacing = 1.4f), k.lp(top = 2)) }
        below.forEach { texts.addView(it, k.lp(top = 8)) }
        addView(texts, k.lp(0, -2, weight = 1f))
        chip?.let { addView(k.chip(it), k.lp(-2, -2)) }
        control?.let { addView(it) }
        if (control == null && below.none { v -> v.isClickable || v is ViewGroup && v.childCount > 0 && v.getChildAt(0).isClickable }) {
            k.single(this, listOfNotNull(title, chip?.word?.lowercase(), detail?.replace(" · ", ", ")).joinToString(". "))
        }
    }

    /** A choice drawn as a radio row. */
    private fun radio(on: Boolean, title: String, detail: String?, enabled: Boolean, target: Any, action: () -> Unit) =
        k.line(14).apply {
            minimumHeight = k.dp(56)
            setPadding(k.dp(12), k.dp(8), k.dp(12), k.dp(8))
            background = if (on) k.shape(p.secondaryContainer, 14f) else k.shape(0, 14f, 1, p.outlineVariant)
            addView(View(context).apply {
                background = if (on) android.graphics.drawable.LayerDrawable(arrayOf(
                    k.circle(0).apply { setStroke(k.dp(2), p.primary) },
                    k.circle(p.primary),
                )).apply { setLayerInset(1, k.dp(5), k.dp(5), k.dp(5), k.dp(5)) }
                else k.circle(0).apply { setStroke(k.dp(2), p.onSurfaceVariant) }
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LayoutParams(k.dp(20), k.dp(20)))
            val texts = k.column()
            val ink = if (on) p.onSecondaryContainer else p.onSurface
            texts.addView(k.text(title, 16f, ink, strong = on, spacing = 1.3f))
            detail?.let { texts.addView(k.text(it, 14f, if (on) p.onSecondaryContainer else p.onSurfaceVariant), k.lp(top = 2)) }
            addView(texts, k.lp(0, -2, weight = 1f))
            contentDescription = listOfNotNull(title, detail).joinToString(", ")
            isFocusable = true
            isClickable = true
            isEnabled = enabled
            alpha = if (enabled) 1f else 0.38f
            filterTouchesWhenObscured = true
            for (c in 0 until childCount) getChildAt(c).importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            accessibilityDelegate = k.role(RadioButton::class.java.name, on)
            k.ripple(this, 14f)
            setTag(R.id.gw_target, target)
            setOnClickListener { if (!on && it.isEnabled) action() }
        }

    private fun note(value: String) = k.note(R.drawable.ic_info, value, 12.5f, glyph = 16).apply {
        setPadding(k.dp(4), 0, k.dp(4), 0)
    }

    private fun small(label: String, style: Style = Style.tonal, icon: Int? = null, action: () -> Unit) =
        k.button(label, style, small = true, icon = icon, action = action)

    private fun buttons(vararg views: View) = k.flow().apply { views.forEach { addView(it) } }

    // ---- Welcome ---------------------------------------------------------------------

    private fun welcome(out: LinearLayout) {
        head(out, s(R.string.wz_welcome_title), s(R.string.wz_welcome_text), 0,
            hero(R.drawable.ic_link, p.secondaryContainer, p.onSecondaryContainer))
        val list = k.column()
        STEPS.forEachIndexed { i, (title, line) ->
            list.addView(k.line(14).apply {
                setPadding(k.dp(4), k.dp(6), k.dp(4), k.dp(6))
                minimumHeight = k.dp(48)
                addView(screen.number(i + 1, p.highest, p.onSurfaceVariant))
                val texts = k.column()
                texts.addView(k.text(s(title), 16f, p.onSurface, spacing = 1.3f))
                texts.addView(k.text(s(line), 14f, p.onSurfaceVariant), k.lp(top = 2))
                addView(texts, k.lp(0, -2, weight = 1f))
                k.single(this, s(R.string.step_spoken, i + 1, s(title), s(line)))
            }, k.lp())
        }
        out.put(list, 16)
        out.put(note(s(R.string.wz_welcome_note)))
    }

    // ---- 1 Root access -----------------------------------------------------------------

    private fun root(out: LinearLayout, f: Facts) {
        val choice = f.choice
        val works = choice == CallsChoice.root && f.helper == Helper.rootRunning
        head(out, s(R.string.wz_s_root), s(if (works) R.string.wz_root_works else R.string.wz_root_text), 1)
        if (f.optionError) out.put(screen.warnLine(s(R.string.rs_error)), 16)
        if (f.inCall) out.put(screen.warnLine(s(R.string.rs_busy)), 16)
        val choose = !f.inCall
        when {
            works -> {
                out.put(group(listOf(
                    row(R.drawable.ic_shield, s(R.string.wz_helper), s(R.string.wz_helper_root), chip(Tone.ok, R.string.chip_ready)),
                    row(R.drawable.ic_call, s(R.string.wz_control), s(R.string.wz_control_text), when (f.prepared.control ?: f.control) {
                        true -> chip(Tone.ok, R.string.wz_chip_set)
                        false -> chip(Tone.warn, R.string.wz_chip_not_checked)
                        null -> chip(Tone.neutral, R.string.wz_chip_not_checked)
                    }),
                    row(R.drawable.ic_phone, s(R.string.wz_phone_app), s(when (f.prepared.dialerKept) {
                        false -> R.string.wz_phone_app_changed
                        true -> R.string.wz_phone_app_same
                        null -> R.string.wz_phone_app_kept
                    }), when (f.prepared.dialerKept) {
                        true -> chip(Tone.ok, R.string.wz_chip_same)
                        false -> chip(Tone.warn, R.string.wz_chip_changed)
                        null -> null
                    }),
                )), 16)
                out.put(note(s(R.string.wz_root_later)))
                if (choose && origin != Origin.flow) {
                    out.put(buttons(small(s(R.string.wz_root_shizuku), Style.outlined) { actions.choose(CallsChoice.shizuku) }))
                }
            }
            choice == CallsChoice.root && f.helper == Helper.rootFailed -> {
                // Root refused, or never answered. Asking again is the owner's choice, and so is moving to
                // Shizuku: the root consent never changes by itself.
                out.put(screen.errLine(null, s(R.string.wz_root_failed)), 16)
                out.put(note(s(R.string.wz_root_restart)), 8)
                if (choose) out.put(buttons(
                    small(s(R.string.wz_root_again), Style.filled, R.drawable.ic_refresh) { actions.allowShizuku() },
                    small(s(R.string.wz_root_shizuku), Style.outlined) { actions.choose(CallsChoice.shizuku) },
                ))
            }
            choice == CallsChoice.shizuku -> {
                out.put(k.line(8).apply {
                    addView(k.text(s(R.string.wz_using_shizuku), 14f, p.onSurface, strong = true), k.lp(0, -2, weight = 1f))
                    if (choose && f.rootOffered) addView(small(s(R.string.wz_root_use), Style.text) { actions.choose(CallsChoice.root) })
                }, 16)
                out.put(shizukuRows(f), 4)
                out.put(screen.warnLine(s(R.string.wz_shizuku_warn)))
            }
            else -> {
                val options = k.column()
                listOf(
                    Triple(CallsChoice.root, R.string.wz_root_use,
                        if (f.rootOffered) R.string.wz_root_use_line else R.string.wz_root_use_none),
                    Triple(CallsChoice.shizuku, R.string.wz_root_shizuku, R.string.wz_root_shizuku_line),
                    Triple(CallsChoice.textsOnly, R.string.wz_texts_only, R.string.wz_root_texts_line),
                ).forEachIndexed { i, (option, title, line) ->
                    options.addView(radio(choice == option, s(title), s(line), choose, option) { actions.choose(option) }, k.lp(top = if (i == 0) 0 else 8))
                }
                out.put(options, 16)
                when (choice) {
                    CallsChoice.root -> out.put(waiting(s(R.string.wz_root_asking_title), s(R.string.wz_root_asking)))
                    CallsChoice.textsOnly -> out.put(k.note(R.drawable.ic_info, s(R.string.wz_texts_only_text), 14f, glyph = 20)
                        .apply { setPadding(k.dp(4), 0, k.dp(4), 0) })
                    else -> Unit
                }
            }
        }
    }

    private fun waiting(title: String, text: String) = k.column().apply {
        background = k.shape(p.high, 16f)
        setPadding(k.dp(16), k.dp(12), k.dp(16), k.dp(12))
        addView(k.line(10).apply {
            addView(spinner(p.primary), LayoutParams(k.dp(20), k.dp(20)))
            addView(k.text(title, 15f, p.onSurface, strong = true), k.lp(0, -2, weight = 1f))
        })
        addView(k.text(text, 14f, p.onSurfaceVariant, spacing = 1.45f), k.lp(top = 6))
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
    }

    private fun spinner(color: Int) = ProgressBar(context).apply {
        isIndeterminate = true
        indeterminateTintList = ColorStateList.valueOf(color)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /** A switch drawn as in the design: the row around it is the control TalkBack reads. */
    private fun toggle(on: Boolean) = FrameLayout(context).apply {
        background = if (on) k.shape(p.primary, 16f) else k.shape(p.highest, 16f, 2, p.outline)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        val size = if (on) 24 else 16
        addView(View(context).apply { background = k.circle(if (on) p.onPrimary else p.outline) },
            FrameLayout.LayoutParams(k.dp(size), k.dp(size), Gravity.CENTER_VERTICAL or if (on) Gravity.END else Gravity.START).apply {
                marginStart = k.dp(if (on) 0 else 8)
                marginEnd = k.dp(if (on) 4 else 0)
            })
        layoutParams = LayoutParams(k.dp(52), k.dp(32))
    }

    private fun shizukuRows(f: Facts): LinearLayout {
        val running = f.helper == Helper.running || f.helper == Helper.needsOk || f.helper == Helper.refused
        val rows = mutableListOf<View>()
        rows += row(R.drawable.ic_ext, s(R.string.wz_shizuku), s(if (running) R.string.wz_chip_running else R.string.wz_chip_not_running),
            if (running) chip(Tone.ok, R.string.wz_chip_running) else null,
            control = if (running) null else small(s(R.string.act_open_shizuku), icon = R.drawable.ic_open) { actions.openShizuku() })
        if (running) {
            rows += row(R.drawable.ic_key, s(R.string.wz_shizuku_allow), s(R.string.wz_shizuku_allow_line),
                if (f.helper == Helper.running) chip(Tone.ok, R.string.wz_chip_allowed) else null,
                control = if (f.helper == Helper.running) null else small(s(R.string.wz_allow)) { actions.allowShizuku() })
        }
        // The command is wide: it runs under the whole row, lined up with the row's words.
        rows += k.column().apply {
            addView(row(R.drawable.ic_call, s(R.string.wz_control), s(R.string.wz_shizuku_control),
                when (f.control) {
                    true -> chip(Tone.ok, R.string.wz_chip_set)
                    else -> chip(Tone.neutral, R.string.wz_chip_not_checked)
                }), k.lp())
            addView(k.code(s(R.string.cmd_control, context.packageName)), k.lp(bottom = 12).apply {
                marginStart = k.dp(68)
                marginEnd = k.dp(14)
            })
        }
        return group(rows)
    }

    // ---- 2 Permissions -----------------------------------------------------------------

    private fun permissions(out: LinearLayout, f: Facts) {
        head(out, s(R.string.wz_s_permissions), s(R.string.wz_perm_text), 2)
        val rows = PERMISSIONS.map { (ask, icon, title, line) ->
            when {
                f.permissions.allowed(ask) -> row(icon, s(title), s(line), chip(Tone.ok, R.string.wz_chip_allowed))
                ask in f.refused -> row(icon, s(title), s(line), chip(Tone.warn, R.string.wz_chip_refused), below = listOf(
                    k.text(s(R.string.wz_perm_refused), 12.5f, p.onSurfaceVariant, spacing = 1.4f),
                    buttons(small(s(R.string.act_app_settings)) { actions.ask(ask) }),
                ))
                else -> row(icon, s(title), s(line), control = small(s(R.string.wz_allow)) { actions.ask(ask) }.apply {
                    contentDescription = "${s(R.string.wz_allow)}, ${s(title)}"
                })
            }
        }
        out.put(group(rows), 16)
        val undecided = Ask.entries.filter { !f.permissions.allowed(it) && it !in f.refused }
        if (undecided.size >= 2) out.put(buttons(small(s(R.string.wz_allow_all), Style.filled) { actions.askAll(undecided) }))
        if (!f.permissions.phone) out.put(note(s(R.string.wz_perm_phone_needed)))
        if (!f.permissions.calls && f.choice != CallsChoice.textsOnly) out.put(screen.warnLine(s(R.string.wz_perm_calls_off)))
        if (!f.permissions.texts) out.put(screen.warnLine(s(R.string.wz_perm_texts_off)))
        // Optional, apart from the rest: calls work the same without it, and Continue never waits for it.
        val spam = s(R.string.wz_perm_spam)
        out.put(group(listOf(
            if (f.spamLabels != SpamAccess.off) row(R.drawable.ic_shield, spam, s(R.string.wz_perm_spam_line), chip(Tone.ok, R.string.wz_chip_allowed))
            else row(R.drawable.ic_shield, spam, s(R.string.wz_perm_spam_line), below = listOf(
                k.text(s(R.string.rec_spam_restricted), 12.5f, p.onSurfaceVariant, spacing = 1.4f),
                buttons(small(s(R.string.act_spam_settings), icon = R.drawable.ic_open) { actions.spamLabels() }.apply {
                    contentDescription = "${s(R.string.act_spam_settings)}, $spam"
                }),
            )),
        )), 16)
    }

    // ---- 3 Battery -----------------------------------------------------------------------

    private fun battery(out: LinearLayout, f: Facts) {
        head(out, s(R.string.wz_s_battery), s(R.string.wz_battery_text), 3)
        out.put(group(listOf(
            row(R.drawable.ic_battery, s(R.string.wz_battery_optimisation),
                s(if (f.power.optimised) R.string.wz_battery_optimisation_on else R.string.wz_battery_optimisation_off),
                if (f.power.optimised) chip(Tone.warn, R.string.wz_chip_on) else chip(Tone.ok, R.string.wz_chip_off)),
            row(R.drawable.ic_power, s(R.string.wz_battery_background),
                s(if (f.power.restricted) R.string.wz_battery_background_restricted else R.string.wz_battery_background_ok),
                if (f.power.restricted) chip(Tone.warn, R.string.wz_chip_restricted) else chip(Tone.ok, R.string.wz_chip_allowed)),
        )), 16)
        out.put(note(s(when (f.phone.family) {
            PhoneFamily.samsung -> R.string.compat_samsung
            PhoneFamily.onePlus, PhoneFamily.xiaomi, PhoneFamily.poco -> R.string.compat_autostart
            else -> R.string.compat_background
        })))
        if (!f.power.unrestricted) {
            out.put(buttons(small(s(if (f.power.restricted) R.string.wz_battery_settings else R.string.wz_battery_allow), Style.filled) {
                actions.openBattery()
            }))
        }
    }

    // ---- 4 Start by itself -------------------------------------------------------------

    private fun startByItself(out: LinearLayout, f: Facts) {
        head(out, s(R.string.wz_s_start), s(R.string.wz_start_text), 4)
        if (f.optionError) out.put(screen.warnLine(s(R.string.rs_error)), 16)
        if (f.inCall) out.put(screen.warnLine(s(R.string.rs_busy)), 16)
        val on = f.recovery.automatic
        val title = s(R.string.wz_start_switch)
        out.put(k.line(12).apply {
            background = k.shape(p.low, 20f)
            setPadding(k.dp(16), k.dp(10), k.dp(12), k.dp(10))
            minimumHeight = k.dp(64)
            addView(k.text(title, 16f, p.onSurface, spacing = 1.3f), k.lp(0, -2, weight = 1f))
            addView(toggle(on).apply { if (f.inCall) alpha = 0.38f })
            contentDescription = title
            isClickable = true
            isFocusable = true
            isEnabled = !f.inCall
            filterTouchesWhenObscured = true
            accessibilityDelegate = k.role(Switch::class.java.name, on)
            k.ripple(this, 20f)
            setTag(R.id.gw_target, "start")
            // Its state, so a redraw never keeps the switch as it was.
            tag = on
            setOnClickListener { if (it.isEnabled) actions.startByItself(!on) }
        }, 16)
        out.put(k.section(s(R.string.wz_start_when), 8), 12)
        val table = when (f.choice) {
            CallsChoice.root -> listOf(R.string.wz_root_boot to chip(Tone.ok, R.string.wz_chip_calls, R.drawable.ic_call),
                R.string.wz_root_unlock to chip(Tone.ok, R.string.wz_chip_texts, R.drawable.ic_sms),
                R.string.wz_both_locked to chip(Tone.ok, R.string.wz_chip_both))
            CallsChoice.shizuku -> listOf(R.string.wz_shizuku_boot to chip(Tone.neutral, R.string.wz_chip_none),
                R.string.wz_shizuku_unlock to chip(Tone.warn, R.string.wz_chip_texts, R.drawable.ic_sms),
                R.string.wz_both_locked to chip(Tone.ok, R.string.wz_chip_both))
            else -> listOf(R.string.wz_texts_boot to chip(Tone.neutral, R.string.wz_chip_none),
                R.string.wz_texts_unlock to chip(Tone.ok, R.string.wz_chip_texts, R.drawable.ic_sms),
                R.string.wz_texts_locked to chip(Tone.ok, R.string.wz_chip_texts, R.drawable.ic_sms))
        }
        val moments = listOf(R.drawable.ic_power to R.string.wz_when_boot, R.drawable.ic_lock to R.string.wz_when_unlock,
            R.drawable.ic_lock to R.string.wz_when_locked)
        out.put(group(moments.zip(table).map { (moment, what) ->
            row(moment.first, s(moment.second), s(what.first), what.second)
        }), 0)
        out.put(note(s(R.string.wz_start_note)))
        standby(out, f)
    }

    /** Stay awake while plugged in: off by default, only with Start by itself, never during a call. */
    private fun standby(out: LinearLayout, f: Facts) {
        out.put(k.section(s(R.string.wz_standby_section), 8), 20)
        val on = f.recovery.standby
        // Off works without Start by itself; on only with it, where it can work in the background. Like every
        // choice here, not during a call: it lets go by itself on heat or unplugging.
        val enabled = !f.inCall && (on || f.recovery.automatic)
        val title = s(R.string.wz_standby_switch)
        val state = when {
            !on && !f.recovery.automatic -> s(R.string.wz_standby_needs_start)
            !on -> s(R.string.wz_standby_off)
            else -> s(when (f.standby) {
                StandbyState.awake -> R.string.wz_standby_awake
                StandbyState.notPaired -> R.string.wz_standby_not_paired
                StandbyState.unplugged -> R.string.wz_standby_unplugged
                StandbyState.hot -> R.string.wz_standby_hot
                StandbyState.unknown -> R.string.wz_standby_unknown
                StandbyState.unavailable -> R.string.wz_standby_unavailable
                StandbyState.off -> R.string.wz_standby_on
            })
        }
        out.put(k.line(12).apply {
            background = k.shape(p.low, 20f)
            setPadding(k.dp(16), k.dp(10), k.dp(12), k.dp(10))
            minimumHeight = k.dp(64)
            val texts = k.column()
            texts.addView(k.text(title, 16f, p.onSurface, spacing = 1.3f))
            texts.addView(k.text(state, 14f, p.onSurfaceVariant, spacing = 1.4f), k.lp(top = 2))
            addView(texts, k.lp(0, -2, weight = 1f))
            addView(toggle(on).apply { if (!enabled) alpha = 0.38f })
            contentDescription = "$title. $state"
            isClickable = true
            isFocusable = true
            isEnabled = enabled
            filterTouchesWhenObscured = true
            accessibilityDelegate = k.role(Switch::class.java.name, on)
            k.ripple(this, 20f)
            setTag(R.id.gw_target, "standby")
            tag = on
            setOnClickListener { if (it.isEnabled) actions.standby(!on) }
        }, 12)
        out.put(note(s(R.string.wz_standby_note)))
    }

    // ---- 5 SIM and home Wi-Fi ----------------------------------------------------------

    private fun sim(out: LinearLayout, f: Facts) {
        head(out, s(R.string.wz_s_sim), null, 5)
        when (f.note) {
            SetupNote.ended -> if (!f.holds) out.put(screen.errLine(null, s(R.string.banner_ended)), 16)
            SetupNote.simChanged -> if (!f.holds) out.put(screen.errLine(null, s(R.string.banner_sim)), 16)
            else -> Unit
        }
        val wifi = when (f.wifi) {
            Wifi.connected -> row(R.drawable.ic_wifi, s(R.string.wz_wifi), s(R.string.wz_wifi_ok), chip(Tone.ok, R.string.chip_ready))
            Wifi.off -> row(R.drawable.ic_wifi, s(R.string.wz_wifi), s(R.string.wz_wifi_off),
                below = listOf(buttons(small(s(R.string.act_open_wifi), icon = R.drawable.ic_wifi) { actions.openWifi() })))
            Wifi.notHome -> row(R.drawable.ic_wifi, s(R.string.wz_wifi), s(R.string.wz_wifi_vpn),
                below = listOf(buttons(small(s(R.string.act_open_wifi), icon = R.drawable.ic_wifi) { actions.openWifi() })))
        }
        out.put(group(listOf(wifi)), 16)
        out.put(k.section(s(R.string.wz_sim_section), 8), 12)
        if (f.holds) {
            // After pairing the step is locked: changing the SIM means pairing again.
            out.put(group(listOf(row(R.drawable.ic_sim, s(R.string.wz_sim_section),
                f.slot?.let { s(R.string.wz_sim_paired, it) } ?: s(R.string.wz_l_sim), chip(Tone.ok, R.string.chip_ready)))), 0)
            out.put(note(s(R.string.wz_sim_kept)))
            return
        }
        if (f.note == SetupNote.sim && !simDone) out.put(screen.errLine(null, s(R.string.sim_gone)), 0)
        if (!f.permissions.phone) {
            out.put(k.text(s(R.string.wz_sim_phone), 14f, p.onSurfaceVariant, spacing = 1.45f), 0)
            out.put(buttons(small(s(if (Ask.phone in f.refused) R.string.act_app_settings else R.string.act_allow_phone), Style.filled) {
                actions.ask(Ask.phone)
            }))
            return
        }
        val choices = f.choices.orEmpty()
        if (choices.isEmpty()) {
            out.put(k.text(s(R.string.sim_none), 14f, p.onSurfaceVariant, spacing = 1.45f), 0)
            out.put(buttons(small(s(R.string.act_check_again), icon = R.drawable.ic_refresh) { actions.refresh() }))
            return
        }
        if (choices.size == 1 && chosen == null) chosen = choices.single().subscription
        if (choices.none { it.subscription == chosen }) {
            chosen = null
            simDone = false
        }
        val options = k.column()
        choices.sortedBy { it.slot }.forEachIndexed { i, choice ->
            val name = s(R.string.sim_name, choice.slot + 1)
            val kind = s(if (choice.embedded) R.string.sim_esim else R.string.sim_physical)
            options.addView(radio(choice.subscription == chosen, name, kind, true, choice.subscription) {
                chosen = choice.subscription
                screen.redraw()
            }, k.lp(top = if (i == 0) 0 else 8))
        }
        out.put(options, 0)
        out.put(CheckBox(context).apply {
            text = s(R.string.sim_only)
            textSize = 15f
            setTextColor(p.onSurface)
            buttonTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(p.primary, p.onSurfaceVariant))
            isChecked = only
            minHeight = k.dp(48)
            isSaveEnabled = false
            filterTouchesWhenObscured = true
            setOnCheckedChangeListener { _, checked ->
                only = checked
                if (!checked) simDone = false
                screen.redraw()
            }
        }, 4)
        if (chosen != null) {
            val pin = when (f.simPin) {
                SimPin.off -> row(R.drawable.ic_sim, s(R.string.wz_sim_pin), s(R.string.wz_sim_pin_off), chip(Tone.ok, R.string.wz_chip_off))
                SimPin.on -> row(R.drawable.ic_sim, s(R.string.wz_sim_pin), s(R.string.wz_sim_pin_on), chip(Tone.warn, R.string.wz_chip_on),
                    below = listOf(buttons(small(s(R.string.wz_open_security)) { actions.openSecurity() })))
                SimPin.notChecked -> row(R.drawable.ic_sim, s(R.string.wz_sim_pin), s(R.string.wz_sim_pin_unknown),
                    chip(Tone.neutral, R.string.wz_chip_not_checked))
            }
            out.put(group(listOf(pin)), 8)
        }
        out.put(k.note(R.drawable.ic_lock, s(R.string.sim_private), 12.5f, glyph = 16).apply { setPadding(k.dp(4), 0, k.dp(4), 0) })
    }

    // ---- 6 Scan the code ---------------------------------------------------------------

    private enum class Scanning { paired, confirm, asking, noReply, failed, ranOut, typing, camera, cameraRefused, cameraFailed, looking }

    private fun scanState(f: Facts): Scanning {
        val failedNote = f.note in setOf(SetupNote.declined, SetupNote.storage, SetupNote.invalid) && f.noteId != cleared
        return when {
            f.saved == Saved.paired -> Scanning.paired
            f.saved == Saved.pending && f.answered -> Scanning.confirm
            f.saved == Saved.pending && f.offline && f.noReply != null -> Scanning.noReply
            f.saved == Saved.pending || screen.claiming -> Scanning.asking
            typing -> Scanning.typing
            failedNote || f.saved == Saved.unreadable -> Scanning.failed
            expired -> Scanning.ranOut
            !f.camera && cameraRefused -> Scanning.cameraRefused
            !f.camera -> Scanning.camera
            failure != null -> Scanning.cameraFailed
            else -> Scanning.looking
        }
    }

    private fun scan(out: LinearLayout, d: Dashboard) {
        val f = d.facts
        when (scanState(f)) {
            Scanning.paired -> {
                head(out, s(R.string.wz_paired_title), s(R.string.wz_paired_text), 6, hero(R.drawable.ic_check, p.okContainer, p.onOkContainer))
                out.put(group(listOf(
                    row(R.drawable.ic_dns, s(R.string.wz_done_link),
                        s(if (f.reachable) R.string.wz_paired_link else R.string.wz_paired_link_waiting),
                        if (f.reachable) chip(Tone.ok, R.string.chip_ready) else null),
                    row(R.drawable.ic_sim, s(R.string.px_sim), f.slot?.let { s(R.string.wz_paired_sim, it) } ?: s(R.string.wz_l_sim),
                        chip(Tone.ok, R.string.chip_ready)),
                )), 16)
            }
            Scanning.confirm -> {
                head(out, s(R.string.wz_confirm_title), null, 6)
                out.put(k.line(10).apply {
                    background = k.shape(p.okContainer, 12f)
                    setPadding(k.dp(14), k.dp(12), k.dp(14), k.dp(12))
                    addView(k.icon(R.drawable.ic_check, p.onOkContainer, 20))
                    addView(k.text(s(R.string.wz_confirm_banner), 15f, p.onOkContainer, strong = true), k.lp(0, -2, weight = 1f))
                }, 16)
                out.put(k.section(s(R.string.wz_confirm_code), 4), 12)
                f.comparison?.let { code -> out.put(screen.codeView(code), 0) }
                out.put(k.text(s(R.string.wz_confirm_text), 14f, p.onSurfaceVariant, spacing = 1.45f))
                out.put(progressLine(d, s(R.string.compare_wait)))
            }
            Scanning.asking -> {
                head(out, s(R.string.wz_s_scan), null, 6)
                out.put(if (f.offline) k.note(R.drawable.ic_sync, s(R.string.compare_offline, d.span(f.nextCheck)), 14f, glyph = 20)
                    else waiting(s(R.string.wz_scan_read), s(R.string.link_asking_wait)), 16)
            }
            Scanning.noReply -> {
                head(out, s(R.string.wz_s_scan), null, 6)
                val notLink = f.noReply == NoReply.notLink
                out.put(failureCard(s(if (notLink) R.string.wz_not_link_title else R.string.wz_no_answer_title),
                    s(if (notLink) R.string.wz_not_link else R.string.wz_no_answer)), 16)
                out.put(note(s(R.string.wz_once)))
                out.put(scanAgain { screen.startOver(keepSim = true) })
            }
            Scanning.failed -> {
                head(out, s(R.string.wz_s_scan), null, 6)
                val (title, text) = when {
                    f.note == SetupNote.declined -> R.string.link_declined_lead to R.string.link_declined
                    f.note == SetupNote.invalid -> R.string.link_invalid_lead to R.string.link_invalid
                    else -> R.string.link_storage_lead to R.string.link_storage
                }
                out.put(failureCard(s(title).trimEnd('.'), s(text)), 16)
                if (f.saved == Saved.unreadable) {
                    // Part of it was saved: clear that first, then choose the SIM and pair again.
                    out.put(k.text(s(R.string.link_storage_half), 14f, p.onSurfaceVariant, spacing = 1.45f))
                    out.put(buttons(small(s(R.string.act_start_over), icon = R.drawable.ic_restart) { screen.startOver(keepSim = false) }))
                } else out.put(scanAgain { cleared = screen.facts().noteId })
            }
            Scanning.ranOut -> {
                head(out, s(R.string.wz_s_scan), null, 6)
                out.put(failureCard(s(R.string.wz_ran_out_title), s(R.string.wz_ran_out)), 16)
                out.put(note(s(R.string.wz_once)))
                out.put(scanAgain { expired = false })
            }
            Scanning.typing -> typed(out, f)
            Scanning.camera -> {
                head(out, s(R.string.wz_s_scan), null, 6)
                out.put(k.column().apply {
                    background = k.shape(p.high, 16f)
                    setPadding(k.dp(16), k.dp(14), k.dp(16), k.dp(14))
                    addView(k.line(10).apply {
                        addView(k.icon(R.drawable.ic_camera, p.onSurface))
                        addView(k.text(s(R.string.wz_camera_title), 16f, p.onSurface, strong = true), k.lp(0, -2, weight = 1f))
                    })
                    addView(k.text(s(R.string.wz_camera_text), 14f, p.onSurfaceVariant, spacing = 1.45f), k.lp(top = 6))
                    addView(buttons(small(s(R.string.wz_camera_allow), Style.filled) { actions.askCamera() }), k.lp(top = 10))
                }, 16)
            }
            Scanning.cameraRefused -> {
                head(out, s(R.string.wz_s_scan), null, 6)
                out.put(k.column().apply {
                    background = k.shape(0, 16f, 1, p.outlineVariant)
                    setPadding(k.dp(16), k.dp(14), k.dp(16), k.dp(14))
                    addView(k.line(10).apply {
                        addView(k.icon(R.drawable.ic_warn, p.onSurface))
                        addView(k.text(s(R.string.wz_camera_refused_title), 16f, p.onSurface, strong = true), k.lp(0, -2, weight = 1f))
                    })
                    addView(k.text(s(R.string.wz_camera_refused), 14f, p.onSurfaceVariant, spacing = 1.45f), k.lp(top = 6))
                    addView(buttons(small(s(R.string.act_app_settings)) { actions.askCamera() }), k.lp(top = 10))
                }, 16)
            }
            Scanning.cameraFailed -> {
                head(out, s(R.string.wz_s_scan), null, 6)
                val why = when (failure) {
                    CodeCamera.Failure.noCamera -> s(R.string.wz_camera_gone)
                    CodeCamera.Failure.timedOut -> "${s(R.string.wz_camera_timeout)} ${s(R.string.wz_camera_stopped)}"
                    else -> s(R.string.wz_camera_stopped)
                }
                out.put(screen.warnLine(why), 16)
                if (failure != CodeCamera.Failure.noCamera) out.put(scanAgain { failure = null })
            }
            Scanning.looking -> {
                head(out, s(R.string.wz_s_scan), s(R.string.wz_scan_text), 6)
                out.put(FrameLayout(context).apply { tag = FINDER }, 16)
                out.put(note(s(R.string.wz_camera_note)), 8)
                updateFinder()
            }
        }
    }

    private fun failureCard(title: String, text: String) = k.column().apply {
        background = k.shape(p.errorContainer, 16f)
        setPadding(k.dp(16), k.dp(14), k.dp(16), k.dp(14))
        addView(k.line(10).apply {
            addView(k.icon(R.drawable.ic_err, p.onErrorContainer))
            addView(k.heading(k.text(title, 16f, p.onErrorContainer, strong = true, spacing = 1.3f)), k.lp(0, -2, weight = 1f))
        })
        addView(k.text(text, 14f, p.onErrorContainer, spacing = 1.45f), k.lp(top = 6))
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
    }

    private fun scanAgain(reset: () -> Unit) = k.button(s(R.string.wz_scan_again), Style.filled) {
        reset()
        failure = null
        expired = false
        screen.redraw()
    }

    private fun progressLine(d: Dashboard, waitingText: String) = if (d.facts.offline) {
        k.note(R.drawable.ic_sync, s(R.string.compare_offline, d.span(d.facts.nextCheck)), 14f, glyph = 20)
    } else k.line(10).apply {
        addView(spinner(p.primary), LayoutParams(k.dp(20), k.dp(20)))
        addView(k.text(waitingText, 14f, p.onSurfaceVariant), k.lp(0, -2, weight = 1f))
    }

    /** Today's typed path, unchanged: the hidden field, Pair with Link, and its errors. */
    private fun typed(out: LinearLayout, f: Facts) {
        head(out, s(R.string.step_link), s(R.string.wz_type_text), 6)
        when (f.note) {
            SetupNote.invalid -> out.put(screen.errLine(s(R.string.link_invalid_lead), s(R.string.link_invalid)), 16)
            SetupNote.declined -> out.put(screen.errLine(s(R.string.link_declined_lead), s(R.string.link_declined)), 16)
            SetupNote.storage -> out.put(screen.errLine(s(R.string.link_storage_lead), s(R.string.link_storage)), 16)
            else -> Unit
        }
        val card = k.column().apply {
            background = k.shape(p.low, 20f)
            setPadding(k.dp(16), k.dp(14), k.dp(16), k.dp(16))
            addView(k.text(s(R.string.link_field), 12f, p.primary, spacing = 1.3f).apply {
                labelFor = screen.field.id
                setPadding(k.dp(4), 0, 0, 0)
            }, k.lp())
            addView(FrameLayout(context).apply { tag = FIELD }, k.lp(top = 4))
            addView(k.text(s(R.string.link_hidden), 12f, p.onSurfaceVariant, spacing = 1.35f).apply {
                setPadding(k.dp(16), k.dp(4), 0, 0)
            }, k.lp())
            addView(k.button(s(if (screen.claiming) R.string.act_pairing else R.string.act_pair), Style.filled, icon = R.drawable.ic_link) {
                val subscription = chosen ?: return@button back(Page.sim)
                val bytes = typedInvitation(screen.field.text)
                screen.field.text.clear()
                screen.claiming = true
                actions.submit(bytes, subscription)
                screen.redraw()
            }.apply { isEnabled = !screen.claiming }, k.lp(top = 12))
        }
        out.put(card, 16)
    }

    /** The SIM was lost on the way (a new pairing chooses it again): back to its step. */
    private fun back(target: Page) {
        open(target, origin, from)
        screen.redraw()
    }

    private fun placeFinder() {
        val slot = column.findViewWithTag<FrameLayout>(FINDER)
        val parent = finder.parent as? ViewGroup
        if (slot == null) {
            parent?.removeView(finder)
            return
        }
        if (parent !== slot) {
            parent?.removeView(finder)
            slot.addView(finder, FrameLayout.LayoutParams(-1, k.dp(300)))
        }
    }

    /** The viewfinder's own lines, changed in place so the camera keeps running. */
    private fun updateFinder() {
        val other = SystemClock.uptimeMillis() < otherUntil
        val key = if (other) "other" else "looking"
        if (finderNote.tag == key) return
        finderNote.tag = key
        finderNote.removeAllViews()
        if (other) {
            finderNote.addView(k.line(8).apply {
                background = k.shape(AMBER, 12f)
                setPadding(k.dp(12), k.dp(10), k.dp(12), k.dp(10))
                addView(k.icon(R.drawable.ic_warn, ON_AMBER, 20))
                addView(k.text(s(R.string.wz_other_code), 14f, ON_AMBER), k.lp(0, -2, weight = 1f))
            }, FrameLayout.LayoutParams(-1, -2))
        } else {
            finderNote.addView(k.line(10).apply {
                gravity = Gravity.CENTER
                addView(spinner(Color.WHITE), LayoutParams(k.dp(18), k.dp(18)))
                addView(k.text(s(R.string.wz_looking), 14f, Color.WHITE).apply {
                    setShadowLayer(k.dp(4).toFloat(), 0f, 0f, 0xCC000000.toInt())
                })
            }, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
        }
        light.contentDescription = s(if (torch) R.string.wz_light_off else R.string.wz_light_on)
    }

    private fun light() {
        torch = !torch
        lens?.torch(torch)
        light.contentDescription = s(if (torch) R.string.wz_light_off else R.string.wz_light_on)
    }

    /** A frame's result, on the main thread. Only an invitation's bytes leave, straight to Link. */
    internal fun scanned(scan: Scan) {
        if (page != Page.scan || !wantCamera) {
            if (scan is Scan.Invitation) scan.bytes.fill(0)
            return
        }
        when (scan) {
            is Scan.Invitation -> {
                stopCamera()
                val subscription = chosen
                if (subscription == null) {
                    scan.bytes.fill(0)
                    back(Page.sim)
                    return
                }
                cleared = screen.facts().noteId
                screen.claiming = true
                actions.submit(scan.bytes, subscription)
                screen.redraw()
            }
            Scan.Expired -> {
                stopCamera()
                expired = true
                screen.redraw()
            }
            Scan.Other -> {
                otherUntil = SystemClock.uptimeMillis() + OTHER_MILLIS
                updateFinder()
                postDelayed({ updateFinder() }, OTHER_MILLIS + 50)
            }
            Scan.Nothing -> Unit
        }
    }

    internal fun cameraFailed(why: CodeCamera.Failure) {
        lens = null
        torch = false
        if (page != Page.scan) return
        failure = why
        screen.redraw()
    }

    private fun syncCamera() {
        if (!wantCamera) return stopCamera()
        val surface = holder ?: return
        if (lens == null) lens = lenses(context, ::scanned, ::cameraFailed).also { it.start(surface) }
    }

    private fun stopCamera() {
        lens?.stop()
        lens = null
        torch = false
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        this.holder = holder
        syncCamera()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        this.holder = null
        stopCamera()
    }

    // ---- 7 Test call and text ----------------------------------------------------------

    private fun compatibility(out: LinearLayout, d: Dashboard, beforeSetup: Boolean) {
        val f = d.facts
        val check = Compatibility(d)
        val phone = f.phone
        head(out, s(R.string.wz_s_test), s(if (beforeSetup) R.string.compat_before else R.string.wz_test_text),
            if (beforeSetup) 0 else 7)
        val abi = s(if (phone.arm64) R.string.compat_arm64 else R.string.compat_no_arm64)
        val model = s(R.string.compat_device, phone.displayName, phone.android, abi)
        val advice = when {
            !phone.meetsMinimum -> R.string.compat_minimum
            phone.reference -> R.string.compat_reference
            else -> R.string.compat_candidate
        }
        out.put(row(R.drawable.ic_phone, model, s(advice)).apply { background = k.shape(p.high, 16f) })
        out.put(k.section(s(R.string.compat_now), 4))
        out.put(group(check.automatic.map { finding ->
            val toggle = when (finding) {
                check.calls -> f.requested?.calls
                check.texts -> f.requested?.sms
                else -> null
            }
            resultRow(finding.tone, s(finding.title), s(finding.detail),
                if (toggle == true) chip(Tone.primary, R.string.wz_on_at_link, R.drawable.ic_link) else null)
        }), 0)
        if (!beforeSetup) {
            attempts(out, f)
            out.put(note(s(R.string.compat_restart)))
        }
        out.put(note(s(R.string.compat_private)))
        out.put(buttons(small(s(R.string.compat_preview), Style.tonal, R.drawable.ic_report) {
            // The currently visible facts, even if a refresh kept these same-looking views.
            val current = screen.board ?: return@small
            screen.previewReport(Compatibility(current).report(resources, outgoing, incoming))
        }), 4)
    }

    private fun attempts(out: LinearLayout, f: Facts) {
        out.put(k.section(s(R.string.wz_try_each), 8), 12)
        out.put(note(s(R.string.compat_listen)), 0)
        val c = f.test
        val list = k.column()
        listOf(
            Triple(R.drawable.ic_out, R.string.wz_call_out to R.string.wz_call_out_line, callLine(c.callOut)),
            Triple(R.drawable.ic_in, R.string.wz_call_in to R.string.wz_call_in_line, callLine(c.callIn)),
            Triple(R.drawable.ic_out, R.string.wz_text_out to R.string.wz_text_out_line, textLine(c.textOut, out = true)),
            Triple(R.drawable.ic_in, R.string.wz_text_in to R.string.wz_text_in_line, textLine(c.textIn, out = false)),
        ).forEach { (icon, words, state) ->
            val (result, detail) = state
            val (fill, ink, glyph) = when (result) {
                TestEvidence.Result.worked -> Triple(p.okContainer, p.onOkContainer, R.drawable.ic_tick)
                TestEvidence.Result.inCall, TestEvidence.Result.sent, TestEvidence.Result.received ->
                    Triple(p.secondaryContainer, p.onSecondaryContainer, R.drawable.ic_sound)
                TestEvidence.Result.waiting -> Triple(p.highest, p.onSurfaceVariant, icon)
                else -> Triple(p.errorContainer, p.onErrorContainer, R.drawable.ic_err)
            }
            val line = detail ?: s(words.second)
            list.addView(k.line(14).apply {
                setPadding(k.dp(4), k.dp(6), k.dp(4), k.dp(6))
                minimumHeight = k.dp(56)
                addView(k.disc(glyph, fill, ink, 32, 18))
                val texts = k.column()
                texts.addView(k.text(s(words.first), 16f, p.onSurface, spacing = 1.3f))
                texts.addView(k.text(line, 14f, p.onSurfaceVariant, spacing = 1.4f), k.lp(top = 2))
                addView(texts, k.lp(0, -2, weight = 1f))
                k.single(this, "${s(words.first)}. ${line.replace(" · ", ", ")}")
            }, k.lp())
        }
        out.put(list, 0)
        if (c.callOut.result == TestEvidence.Result.worked) {
            out.put(question(R.string.compat_heard_out, outgoing) { outgoing = it })
        } else outgoing = Speech.unconfirmed
        if (c.callIn.result == TestEvidence.Result.worked) {
            out.put(question(R.string.compat_heard_in, incoming) { incoming = it })
        } else incoming = Speech.unconfirmed
    }

    private fun question(title: Int, answer: Speech, choose: (Speech) -> Unit) = k.column().apply {
        addView(k.heading(k.text(s(title), 15f, p.onSurface, strong = true)), k.lp())
        val choices = k.flow()
        for (option in Speech.entries) {
            val selected = option == answer
            choices.addView(small(s(option.words), if (selected) Style.filled else Style.outlined) {
                choose(option)
                screen.redraw()
            }.apply {
                setTag(R.id.gw_target, "$title:$option:$selected")
                accessibilityDelegate = k.role(RadioButton::class.java.name, selected)
            })
        }
        addView(choices, k.lp(top = 4))
    }

    private fun minutes(ms: Long) = (ms / 1000).let { "%d:%02d".format(it / 60, it % 60) }

    private fun callLine(call: TestEvidence.Call): Pair<TestEvidence.Result, String?> = call.result to when (call.result) {
        TestEvidence.Result.waiting -> null
        TestEvidence.Result.worked -> s(R.string.wz_worked_call, minutes(call.lengthMs))
        TestEvidence.Result.inCall -> s(when {
            call.toLinkMs >= TestEvidence.SOUND_MILLIS -> R.string.wz_in_call_from_phone
            call.toPhoneMs >= TestEvidence.SOUND_MILLIS -> R.string.wz_in_call_from_link
            else -> R.string.wz_in_call
        })
        TestEvidence.Result.noAnswer -> s(R.string.wz_no_answer_call)
        TestEvidence.Result.oneWay -> s(R.string.wz_one_way)
        else -> s(R.string.wz_not_passed)
    }

    private fun textLine(text: TestEvidence.Text, out: Boolean): Pair<TestEvidence.Result, String?> = text.result to when (text.result) {
        TestEvidence.Result.waiting -> null
        TestEvidence.Result.worked -> if (out) s(if (text.delivered) R.string.wz_sent_delivered else R.string.wz_sent) else s(R.string.wz_passed)
        TestEvidence.Result.sent -> s(R.string.wz_sent)
        TestEvidence.Result.received -> s(R.string.compat_received)
        TestEvidence.Result.notSent -> s(R.string.wz_not_sent)
        else -> s(R.string.wz_not_passed)
    }

    // ---- Done ------------------------------------------------------------------------

    private fun done(out: LinearLayout, f: Facts) {
        head(out, s(R.string.wz_done_title), s(if (f.recovery.automatic) R.string.wz_done_text else R.string.wz_done_text_open), 0,
            hero(R.drawable.ic_check, p.okContainer, p.onOkContainer))
        val access = Rules.permitted(f) && f.power.unrestricted
        out.put(group(listOf(
            summaryRow(Rules.mark(Step.root, f) == Mark.done, s(R.string.wz_s_root), rootDetail(f)),
            summaryRow(access, s(R.string.wz_done_access), s(if (access) R.string.wz_done_access_ok else R.string.wz_done_access_needs)),
            summaryRow(f.recovery.automatic, s(R.string.wz_s_start), s(if (f.recovery.automatic) R.string.wz_row_on else R.string.wz_row_off)),
            summaryRow(f.saved == Saved.paired, s(R.string.wz_done_link),
                f.slot?.let { s(R.string.wz_done_link_sim, it) } ?: s(R.string.wz_scan_row)),
            summaryRow(worked != null, s(R.string.wz_s_test),
                worked?.let { resources.getQuantityString(R.plurals.wz_done_test, it, it) } ?: s(R.string.wz_test_row_not)),
        )), 16)
    }

    private fun summaryRow(ok: Boolean, title: String, detail: String) =
        resultRow(if (ok) Tone.ok else Tone.warn, title, detail)

    private fun resultRow(tone: Tone, title: String, detail: String, toggle: Chip? = null) = k.line(14).apply {
        setPadding(k.dp(14), k.dp(10), k.dp(14), k.dp(10))
        minimumHeight = k.dp(56)
        addView(k.status(chip(tone, R.string.chip_ready)))
        val texts = k.column()
        texts.addView(k.text(title, 16f, p.onSurface, spacing = 1.3f))
        texts.addView(k.text(detail, 14f, p.onSurfaceVariant, spacing = 1.4f), k.lp(top = 2))
        addView(texts, k.lp(0, -2, weight = 1f))
        toggle?.let { addView(k.chip(it), k.lp(-2, -2)) }
        k.single(this, listOfNotNull(title, toggle?.word, detail.replace(" · ", ", ")).joinToString(". "))
    }

    fun rootDetail(f: Facts) = s(when (f.choice) {
        null -> R.string.wz_not_chosen
        CallsChoice.root -> if (f.helper == Helper.rootFailed) R.string.wz_root_row_failed else R.string.wz_root_row_root
        CallsChoice.shizuku -> if (f.helper == Helper.running) R.string.wz_root_row_shizuku else R.string.wz_root_row_no_shizuku
        CallsChoice.textsOnly -> R.string.wz_root_row_texts
    })

    internal companion object {
        const val FIELD = "invitation"
        const val FINDER = "viewfinder"
        const val PAGE = "wizard_page"
        const val ORIGIN = "wizard_origin"
        const val FROM = "wizard_from"
        const val FROM_GUIDE = "wizard_from_guide"
        const val TYPING = "wizard_typing"
        const val CAMERA_REFUSED = "wizard_camera_refused"
        const val OTHER_MILLIS = 4_000L
        /** Link's amber, the same in both themes: the viewfinder is a camera picture. */
        const val AMBER = 0xFFFFDDB3.toInt()
        const val ON_AMBER = 0xFF2A1800.toInt()
        val STEPS = listOf(
            R.string.wz_s_root to R.string.wz_l_root,
            R.string.wz_s_permissions to R.string.wz_l_permissions,
            R.string.wz_s_battery to R.string.wz_l_battery,
            R.string.wz_s_start to R.string.wz_l_start,
            R.string.wz_s_sim to R.string.wz_l_sim,
            R.string.wz_s_scan to R.string.wz_l_scan,
            R.string.wz_s_test to R.string.wz_l_test,
        )
        data class Permission(val ask: Ask, val icon: Int, val title: Int, val line: Int)
        val PERMISSIONS = listOf(
            Permission(Ask.phone, R.drawable.ic_phone, R.string.wz_perm_phone, R.string.wz_perm_phone_line),
            Permission(Ask.calls, R.drawable.ic_call, R.string.wz_perm_calls, R.string.wz_perm_calls_line),
            Permission(Ask.texts, R.drawable.ic_sms, R.string.wz_perm_texts, R.string.wz_perm_texts_line),
            Permission(Ask.notifications, R.drawable.ic_bell, R.string.wz_perm_notifications, R.string.wz_perm_notifications_line),
        )
    }
}
