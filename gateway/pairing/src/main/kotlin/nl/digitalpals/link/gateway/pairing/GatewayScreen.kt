package nl.digitalpals.link.gateway.pairing

import android.app.AlertDialog
import android.content.Context
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.TypefaceSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import nl.digitalpals.link.gateway.Saved
import nl.digitalpals.link.gateway.RecoverySetting

internal enum class Place { status, setup, recovery }
internal enum class Guide { offline, restart, pairAgain, report, whombat }

internal interface Actions {
    fun refresh()
    fun submit(input: ByteArray, subscription: Int)
    fun startOver()
    /** [shown]: what the dialog said was waiting when the person confirmed. */
    fun forget(shown: Boolean?)
    fun ask(ask: Ask)
    fun openWifi()
    fun openShizuku()
    fun allowShizuku()
    /** Android's “Install unknown apps” page for Link Gateway, so it can install its updates. */
    fun allowUpdates() = Unit
    /** Android's notification access page for spam labels. */
    fun spamLabels() = Unit
    fun managePixel(on: Boolean) = Unit
    fun copy(report: String)
    fun dismiss()
    fun recovery(setting: RecoverySetting, enabled: Boolean)
    /** The place or guide changed, so Back may now mean something else. */
    fun moved()
    /** The wizard's own check of this Pixel, every two seconds, without asking Link. */
    fun look() = Unit
    /** Step 1 shows: start the call helper for its check, with the choice made there. */
    fun preparing(on: Boolean) = Unit
    /** Step 1's choice; Use root is also the root consent. */
    fun choose(choice: CallsChoice) = Unit
    fun startByItself(on: Boolean) = Unit
    /** Stay awake while plugged in, this Pixel's choice. */
    fun standby(on: Boolean) = Unit
    /** Allow all: Android's prompts for each group, in a row. */
    fun askAll(asks: List<Ask>) = Unit
    fun askCamera() = Unit
    fun openBattery() = Unit
    fun openAndroidSettings() = Unit
    fun openSecurity() = Unit
    fun mark(step: Step) = Unit
    fun endTest(end: TestEnd) = Unit
    /** Step 7 shows: watch real calls and texts, in memory only. */
    fun watchTest(on: Boolean) = Unit
    /** Step 5's chosen SIM, so the root helper can read its PIN state before pairing. */
    fun pick(subscription: Int?) = Unit
    /** Whombat over USB: only the owner's own action on this Pixel. Runs off the main thread. */
    fun pairUsb(shown: WhombatUsbView) = Unit
    fun whombat(act: WhombatAct) = Unit
    /** Show code: fetches the code off the main thread and hands it to [GatewayScreen.reveal]. */
    fun revealCode() = Unit
}

/**
 * Link Gateway's three places: Status, Setup and Recovery, with Recovery's
 * guides. Private setup values never become saved state, status text or
 * diagnostics: the invitation lives only in its field, the code only on the
 * open confirmation step.
 */
internal class GatewayScreen(context: Context, internal val actions: Actions) : LinearLayout(context) {
    private val p = Palette.of(context)
    private val k = Kit(context, p)
    private fun s(id: Int, vararg args: Any): String = context.getString(id, *args)

    var place = Place.status
        private set
    var guide: Guide? = null
        private set
    /** The Recovery item the last Fix action landed on. */
    var landed: Focus? = null
        private set
    var board: Dashboard? = null
        private set
    var dialog: AlertDialog? = null
        private set
    private var placed = false
    // The Forget dialog's waiting line, kept current while the dialog is open.
    private var forgetLine: FrameLayout? = null
    private var forgetShown: Boolean? = null

    /** Whombat over USB as last pushed; never its secret. */
    var whombat: WhombatUsbScreen? = null
        private set
    /** Whombat over USB's code while the owner chose to show it. Memory only: never saved with the screen. */
    private var code: String? = null
    private val whombatPage by lazy { WhombatPage(this, k, p) }

    /** The setup wizard, full screen over the places while it shows. */
    val wizard = WizardView(context, k, p, this)
    /** The number of the last note this screen acted on. */
    internal var noteSeen = 0L
    var claiming = false

    private val bar = k.line(4)
    private val back = k.iconButton(R.drawable.ic_back, s(R.string.back)) { back() }
    private val heading = k.heading(k.text("", 22f, p.onSurface, spacing = 1.2f).apply {
        maxLines = 2
        ellipsize = android.text.TextUtils.TruncateAt.END
    })
    private val check = k.iconButton(R.drawable.ic_refresh, s(R.string.check_now)) { actions.refresh() }
    private val frame = FrameLayout(context)
    private val scrolls = (Place.entries.map { it as Any } + GUIDE).associateWith { ScrollView(context) }
    private val columns = scrolls.mapValues { (_, scroll) ->
        k.column().also {
            it.setPadding(k.dp(16), 0, k.dp(16), k.dp(24))
            scroll.addView(it, FrameLayout.LayoutParams(-1, -2))
        }
    }
    private val summary = k.column().apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
    private val statusBody = k.column()
    private val nav = LinearLayout(context)
    private var top = 0

    /** The one place the invitation is ever held, as typed. */
    val field = EditText(context).apply {
        id = generateViewId()
        isSaveEnabled = false
        isSingleLine = true
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        filters = arrayOf(InputFilter.LengthFilter(1025))
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        setTextColor(p.onSurface)
        textSize = 16f
        minHeight = k.dp(56)
        background = k.shape(p.low, 4f, 2, p.primary)
        setPadding(k.dp(15), 0, k.dp(15), 0)
        setCompoundDrawablesRelative(null, null, k.drawable(R.drawable.ic_vis_off, p.onSurfaceVariant), null)
        compoundDrawablePadding = k.dp(10)
    }

    init {
        orientation = VERTICAL
        setBackgroundColor(p.surface)
        importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        importantForContentCapture = IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        isSaveFromParentEnabled = false

        bar.setPadding(k.dp(4), 0, k.dp(4), 0)
        bar.addView(back)
        bar.addView(heading, k.lp(0, -2, weight = 1f).apply { marginStart = k.dp(12) })
        bar.addView(check)
        addView(bar, k.lp(-1, k.dp(64)))
        scrolls.values.forEach {
            it.isFillViewport = true
            it.visibility = GONE
            frame.addView(it, FrameLayout.LayoutParams(-1, -1))
        }
        addView(frame, k.lp(-1, 0, weight = 1f))
        nav.setBackgroundColor(p.container)
        addView(nav, k.lp(-1, -2))
        addView(wizard, k.lp(-1, 0, weight = 1f))
        columns.getValue(Place.status).apply {
            addView(summary, k.lp())
            addView(statusBody, k.lp())
        }
        setOnApplyWindowInsetsListener { _, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val ime = insets.getInsets(WindowInsets.Type.ime()).bottom
            top = bars.top
            setPadding(bars.left, 0, bars.right, 0)
            bar.setPadding(k.dp(4), bars.top, k.dp(4), 0)
            bar.layoutParams.height = k.dp(64) + bars.top
            // The wizard covers the bar and the tabs; the keyboard covers the tabs.
            nav.visibility = if (ime > bars.bottom || wizard.page != null) GONE else VISIBLE
            nav.setPadding(0, k.dp(12), 0, k.dp(16) + bars.bottom)
            frame.setPadding(0, 0, 0, if (ime > bars.bottom) ime else 0)
            wizard.insets(bars.top, if (ime > bars.bottom) ime else bars.bottom, ime > bars.bottom)
            requestLayout()
            insets
        }
        nav.setPadding(0, k.dp(12), 0, k.dp(16))
        render()
    }

    // ---- Navigation -------------------------------------------------------------

    fun open(target: Place, focus: Focus? = null) {
        wizard.close()
        place = target
        placed = true
        guide = null
        landed = focus
        render()
        if (focus != null) post { land(focus) }
        actions.moved()
    }

    fun openGuide(target: Guide) {
        wizard.close()
        place = Place.recovery
        placed = true
        guide = target
        landed = null
        scrolls.getValue(GUIDE).scrollTo(0, 0)
        render()
        actions.moved()
    }

    /** The wizard's own Back, then Guide → Recovery, Setup or Recovery → Status. False: Android leaves. */
    fun back(): Boolean {
        if (wizard.page != null) {
            val handled = wizard.back()
            actions.moved()
            return handled
        }
        when {
            guide != null -> guide = null
            place != Place.status -> place = Place.status
            else -> return false
        }
        render()
        actions.moved()
        return true
    }

    val canGoBack get() = if (wizard.page != null) wizard.canGoBack else guide != null || place != Place.status

    /** Opens the wizard where it resumes, or Setup's list once a pairing exists. */
    fun openSetup() {
        val f = board?.facts
        if (f == null || Rules.opens(f)) openWizard(f?.let { Rules.resume(it, wizard.simDone) } ?: Page.welcome)
        else open(Place.setup)
    }

    fun openWizard(target: Page, how: Origin = Origin.flow) {
        guide = guide.takeIf { how != Origin.flow }
        wizard.open(target, how, place to guide)
        placed = true
        render()
        actions.moved()
    }

    /** A step opened alone, or the whole wizard, is done: back to [target]. */
    fun closeWizard(target: Place, targetGuide: Guide?) {
        wizard.close()
        place = target
        guide = targetGuide
        placed = true
        render()
        actions.moved()
    }

    fun redraw() {
        render()
        actions.moved()
    }

    fun facts() = board?.facts ?: Facts()

    /** The next visit must not briefly show or export the previous check while waiting for a refresh. */
    fun dropChecks() {
        dialog?.dismiss()
        board = board?.without()
    }

    fun restore(savedPlace: String?, savedGuide: String?) {
        Place.entries.firstOrNull { it.name == savedPlace }?.let {
            place = it
            placed = true
        }
        if (wizard.page != null) placed = true
        guide = Guide.entries.firstOrNull { it.name == savedGuide }
        render()
    }

    private fun land(focus: Focus) {
        val column = columns.getValue(Place.recovery)
        for (i in 0 until column.childCount) {
            val child = column.getChildAt(i)
            if (child.tag == focus) {
                scrolls.getValue(Place.recovery).scrollTo(0, (child.top - k.dp(8)).coerceAtLeast(0))
                child.sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_FOCUSED)
                return
            }
        }
    }

    // ---- Rendering ---------------------------------------------------------------

    fun show(dashboard: Dashboard) {
        val held = board?.facts?.holds
        board = dashboard
        wizard.reveal()
        val f = dashboard.facts
        if (!placed) {
            // Not paired: the wizard, where it resumes. Paired: Status.
            if (wizard.page == null && Rules.opens(f)) wizard.open(Rules.resume(f, wizard.simDone), Origin.flow)
            placed = true
            actions.moved()
        }
        // Each note once, by its number: the first check after rotation may bring it.
        if (f.noteId != noteSeen) {
            noteSeen = f.noteId
            when (f.note) {
                // Link ended the pairing: the wizard says why, and pairing again starts at the SIM.
                SetupNote.ended, SetupNote.simChanged -> if (!f.holds) {
                    guide = null
                    resetSetup()
                    wizard.open(Page.sim, Origin.flow)
                    actions.moved()
                }
                // The chosen SIM wasn't active: choose and confirm it again.
                SetupNote.sim -> {
                    resetSetup()
                    if (wizard.page == Page.scan) {
                        wizard.open(Page.sim, wizard.origin, wizard.returnTo)
                        actions.moved()
                    }
                }
                else -> Unit
            }
        }
        // The pairing was forgotten here: the wizard shows again, where it resumes.
        if (held == true && !f.holds && wizard.page == null) {
            guide = null
            wizard.open(Rules.resume(f, wizard.simDone), Origin.flow)
            actions.moved()
        }
        // A confirmed pairing ends this setup: nothing of it carries into the next.
        if (f.saved == Saved.paired) resetSetup()
        render()
        updateForget(f)
    }

    /** The SIM step as the person left it, across rotation and window changes. */
    fun saveSetup(state: Bundle) {
        wizard.chosen?.let { state.putInt(SIM, it) }
        state.putBoolean(ONLY, wizard.only)
        state.putBoolean(SIM_DONE, wizard.simDone)
        state.putLong(NOTE_SEEN, noteSeen)
        wizard.save(state)
    }

    fun restoreSetup(state: Bundle) {
        wizard.chosen = if (state.containsKey(SIM)) state.getInt(SIM) else null
        wizard.only = state.getBoolean(ONLY)
        wizard.simDone = state.getBoolean(SIM_DONE)
        noteSeen = state.getLong(NOTE_SEEN)
        wizard.restore(state)
    }

    /** Every new pairing chooses and confirms its SIM again: nothing carries over. */
    private fun resetSetup() = wizard.resetSim()

    /**
     * Ends the claim on this Pixel. [keepSim]: a claim Link never answered is tried again with the same
     * SIM; otherwise the next pairing chooses and confirms its SIM again.
     */
    fun startOver(keepSim: Boolean) {
        if (!keepSim) {
            resetSetup()
            if (wizard.page == Page.scan) wizard.open(Page.sim, wizard.origin, wizard.returnTo)
        }
        actions.startOver()
        redraw()
    }

    /** Whombat over USB changed. A new code, or one a Whombat used, hides the code shown. */
    fun showWhombat(state: WhombatUsbScreen) {
        val before = whombat
        if (before?.pairing?.generation != state.pairing.generation || !state.pairing.on || state.pairing.seen) code = null
        if (before == state) return
        whombat = state
        if (wizard.page == null) render()
    }

    /** The code to show, or null to hide it. Kept only while no Whombat has used it, until [conceal]. */
    fun reveal(value: String?) {
        val pairing = whombat?.pairing
        code = value?.takeIf { pairing != null && pairing.on && !pairing.seen }
        if (wizard.page == null) render()
    }

    /** A text can arrive while the Forget dialog is open: say so before anything is deleted. */
    private fun updateForget(f: Facts) {
        val line = forgetLine ?: return
        if (!f.holds) {
            dialog?.dismiss()
            return
        }
        if (f.waiting == forgetShown) return
        forgetShown = f.waiting
        line.removeAllViews()
        line.addView(waitingNote(f.waiting))
        // A moment to read the new line before Forget and delete works again.
        dialog?.getButton(AlertDialog.BUTTON_POSITIVE)?.let { confirm ->
            confirm.isEnabled = false
            confirm.postDelayed({ confirm.isEnabled = true }, REREAD_MILLIS)
        }
    }

    /** Called when the screen leaves view: drop the typed invitation and the code. */
    fun conceal() {
        removeCallbacks(tick)
        wizard.conceal()
        field.text.clear()
        code = null
        board = board?.without()
        dialog?.dismiss()
        render()
    }

    /** While the wizard shows, its page checks itself every two seconds. */
    private val tick = Runnable { if (wizard.page != null && isAttachedToWindow) actions.look() }

    private fun render() {
        val d = board
        val wizardShown = wizard.page != null
        // The code shows only on its own page: leaving it hides the code until the owner asks again.
        if (wizardShown || guide != Guide.whombat) code = null
        listOf(bar, frame, nav).forEach { it.visibility = if (wizardShown) GONE else VISIBLE }
        removeCallbacks(tick)
        if (wizardShown) {
            wizard.render(d)
            placeField()
            if (d != null) postDelayed(tick, LOOK_MILLIS)
            return
        }
        wizard.render(d)
        back.visibility = if (guide != null) VISIBLE else GONE
        check.visibility = if (guide == null && place == Place.status && d != null) VISIBLE else GONE
        heading.text = when (guide) {
            Guide.offline -> s(R.string.g_offline)
            Guide.restart -> s(R.string.g_restart)
            Guide.pairAgain -> s(R.string.g_again)
            Guide.report -> s(R.string.g_report)
            Guide.whombat -> s(R.string.wb_title)
            null -> when (place) {
                Place.status -> s(R.string.title)
                Place.setup -> s(R.string.place_setup)
                Place.recovery -> s(R.string.place_recovery)
            }
        }
        (heading.layoutParams as LayoutParams).marginStart = k.dp(if (guide != null) 4 else 12)
        val key: Any = guide?.let { GUIDE } ?: place
        scrolls.forEach { (id, scroll) -> scroll.visibility = if (id == key) VISIBLE else GONE }
        renderNav(d)
        if (d == null) return
        when {
            guide != null -> swap(columns.getValue(GUIDE), guidePage(d, guide!!))
            place == Place.status -> {
                swap(summary, summaryCard(d))
                swap(statusBody, statusPage(d))
            }
            place == Place.setup -> swap(columns.getValue(Place.setup), setupPage(d))
            place == Place.recovery -> swap(columns.getValue(Place.recovery), recoveryPage(d))
        }
        placeField()
    }

    /** Replace a group's contents only when what it shows changed, so TalkBack keeps its place. */
    internal fun swap(target: ViewGroup, fresh: ViewGroup) {
        if (target.childCount > 0 && dump(target) == dump(fresh)) return
        target.removeAllViews()
        while (fresh.childCount > 0) {
            val child = fresh.getChildAt(0)
            fresh.removeViewAt(0)
            target.addView(child, child.layoutParams)
        }
    }

    /** What a group shows and what each control in it does. */
    private fun dump(view: View): String = buildString {
        append(view.javaClass.simpleName).append(view.visibility).append(view.isEnabled).append(view.tag)
        append(view.isClickable).append(view.getTag(R.id.gw_target))
        append(view.contentDescription)
        if (view is TextView && view !is EditText) append(view.text).append(view.currentTextColor)
        // The invitation's field and the viewfinder move between pages: their slots count as empty.
        if (view is ViewGroup && view.tag != WizardView.FIELD && view.tag != WizardView.FINDER) {
            for (i in 0 until view.childCount) append('[').append(dump(view.getChildAt(i))).append(']')
        }
    }

    /** Keep the typed invitation across checks: move its field into the newest form. */
    private fun placeField() {
        val slot = wizard.findViewWithTag<FrameLayout>(WizardView.FIELD)
        val parent = field.parent as? ViewGroup
        if (slot == null || wizard.page != Page.scan) {
            if (slot == null) {
                parent?.removeView(field)
                field.text.clear()
            }
            return
        }
        if (parent !== slot) {
            parent?.removeView(field)
            slot.addView(field, FrameLayout.LayoutParams(-1, -2))
        }
    }

    private fun renderNav(d: Dashboard?) {
        nav.removeAllViews()
        val badge = d?.badge ?: 0
        listOf(
            Triple(Place.status, R.drawable.ic_dashboard, R.string.place_status),
            Triple(Place.setup, R.drawable.ic_checklist, R.string.place_setup),
            Triple(Place.recovery, R.drawable.ic_build, R.string.place_recovery),
        ).forEach { (target, icon, label) ->
            val on = place == target
            val item = k.column().apply {
                gravity = Gravity.CENTER_HORIZONTAL
                minimumHeight = k.dp(56)
                isClickable = true
                isFocusable = true
                isSelected = on
                filterTouchesWhenObscured = true
                setOnClickListener { if (guide != null || place != target) open(target) }
                accessibilityDelegate = k.role(Button::class.java.name)
            }
            val pill = FrameLayout(context).apply {
                if (on) background = k.shape(p.secondaryContainer, 16f)
                addView(k.icon(icon, if (on) p.onSecondaryContainer else p.onSurfaceVariant),
                    FrameLayout.LayoutParams(k.dp(24), k.dp(24), Gravity.CENTER))
            }
            item.addView(pill, k.lp(k.dp(64), k.dp(32)))
            val word = s(label)
            item.addView(k.text(word, 12f, if (on) p.onSurface else p.onSurfaceVariant, strong = true, spacing = 1.2f).apply {
                letterSpacing = 0.03f
                gravity = Gravity.CENTER
            }, k.lp(-2, -2, top = 4))
            item.contentDescription = if (target == Place.recovery && badge > 0) {
                resources.getQuantityString(R.plurals.recovery_badge, badge, badge)
            } else word
            if (target == Place.recovery && badge > 0) {
                pill.addView(k.text(badge.toString(), 11f, p.onError, strong = true, spacing = 1f).apply {
                    gravity = Gravity.CENTER
                    minWidth = k.dp(16)
                    minHeight = k.dp(16)
                    setPadding(k.dp(4), 0, k.dp(4), 0)
                    background = k.shape(p.error, 8f)
                    importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                }, FrameLayout.LayoutParams(-2, k.dp(16), Gravity.TOP or Gravity.START).apply { marginStart = k.dp(36) })
            }
            nav.addView(item, k.lp(0, -2, weight = 1f))
        }
    }

    // ---- Shared pieces ---------------------------------------------------------------

    /** A button for a dashboard action, marked with where it leads. */
    private fun actButton(action: Action, style: Style, small: Boolean) =
        k.button(action.label, style, small, action.icon) { act(action) }.apply {
            setTag(R.id.gw_target, "${action.act}/${action.focus}/${action.ask}")
        }

    private fun act(action: Action) {
        when (action.act) {
            Act.startSetup -> openSetup()
            Act.rootAccess -> openWizard(Page.root, Origin.row)
            Act.recovery -> open(Place.recovery, action.focus)
            Act.tryNow -> actions.refresh()
            Act.offlineGuide -> openGuide(Guide.offline)
            Act.pairAgainGuide -> openGuide(Guide.pairAgain)
            Act.openShizuku -> actions.openShizuku()
            Act.allowShizuku -> actions.allowShizuku()
            Act.openWifi -> actions.openWifi()
            Act.androidSettings -> actions.openAndroidSettings()
            Act.ask -> actions.ask(checkNotNull(action.ask))
            Act.dismiss -> actions.dismiss()
            Act.allowUpdates -> actions.allowUpdates()
            Act.spamLabels -> actions.spamLabels()
        }
    }

    private fun LinearLayout.put(view: View, top: Int = 0) = addView(view, k.lp(top = top)).let { view }

    private fun intro(column: LinearLayout, value: String, top: Int = 0) =
        column.put(k.text(value, 14f, p.onSurfaceVariant, spacing = 1.45f).apply { setPadding(k.dp(4), k.dp(top), k.dp(4), k.dp(8)) })

    private fun body(value: CharSequence) = k.text(value, 14f, p.onSurfaceVariant, spacing = 1.45f)

    /** Where the Link app keeps the Gateway, and the root command for when it can't reach Link. */
    private fun removeOnLink() = k.column().apply {
        addView(k.note(R.drawable.ic_info, s(R.string.pa_s2_where), 14f, glyph = 20))
        addView(k.code(s(R.string.cmd_revoke)), k.lp(top = 6).apply { marginStart = k.dp(20 + 10) })
    }

    internal fun box(item: Item): LinearLayout {
        val neutral = item.tone == Tone.neutral
        val ink = if (neutral) p.onSurfaceVariant else p.on(item.tone)
        val head = if (neutral) p.onSurface else ink
        return k.column().apply {
            tag = item.focus
            background = k.shape(if (neutral) p.high else p.container(item.tone), 16f)
            setPadding(k.dp(16), k.dp(14), k.dp(16), k.dp(14))
            addView(k.line(10).apply {
                addView(k.icon(item.icon, head))
                addView(k.text(item.title, 16f, head, strong = true, spacing = 1.3f), k.lp(0, -2, weight = 1f))
            })
            addView(k.text(item.text, 14f, ink, spacing = 1.45f), k.lp(top = 6))
            item.code?.let { addView(k.code(it), k.lp(top = 8)) }
            if (item.actions.isNotEmpty()) {
                val row = k.flow()
                item.actions.forEachIndexed { i, action ->
                    val style = when {
                        i > 0 -> Style.quiet
                        neutral -> Style.tonal
                        else -> Style.filled
                    }
                    row.addView(actButton(action, style, small = true))
                }
                addView(row, k.lp(top = 8))
            }
        }
    }

    /** A grouped readiness row, read as one item. */
    private fun readiness(line: Line, first: Boolean): LinearLayout = k.line(14).apply {
        setPadding(k.dp(14), k.dp(10), k.dp(14), k.dp(10))
        minimumHeight = k.dp(68)
        if (!first) background = topRule()
        addView(k.disc(line.icon, p.secondaryContainer, p.onSecondaryContainer))
        val texts = k.column()
        texts.addView(k.text(line.title, 16f, p.onSurface, spacing = 1.3f))
        texts.addView(k.text(line.detail, 14f, p.onSurfaceVariant, spacing = 1.4f), k.lp(top = 2))
        line.note?.let { texts.addView(k.note(R.drawable.ic_info, it, 12.5f, glyph = 16), k.lp(top = 6)) }
        addView(texts, k.lp(0, -2, weight = 1f))
        addView(k.chip(line.chip), k.lp(-2, -2))
        val spoken = s(R.string.row_spoken, line.title, line.chip.word.lowercase(), spoken(line.detail)) +
            (line.note?.let { " $it" } ?: "")
        k.single(this, spoken)
        line.focus?.let { focus -> clickable(focus) { open(Place.recovery, focus) } }
    }

    private fun spoken(value: String) = value.replace(" · ", ", ")

    private fun View.clickable(target: Any, action: () -> Unit) {
        setTag(R.id.gw_target, target)
        isClickable = true
        filterTouchesWhenObscured = true
        accessibilityDelegate = k.role(Button::class.java.name)
        k.ripple(this)
        setOnClickListener { action() }
    }

    internal fun topRule() = android.graphics.drawable.LayerDrawable(arrayOf(
        k.shape(p.outlineVariant, 0f),
        k.shape(p.low, 0f),
    )).apply { setLayerInset(1, 0, k.dp(1), 0, 0) }

    /** A plain list row: lead icon, two lines, a status circle or a chevron. */
    private fun listRow(icon: Int, title: String, detail: String, trailing: View?, spokenState: String?,
                        target: Any?, action: () -> Unit = {}) =
        k.line(16).apply {
            setPadding(k.dp(4), k.dp(4), k.dp(4), k.dp(4))
            minimumHeight = k.dp(52)
            addView(k.icon(icon, p.onSurfaceVariant))
            val texts = k.column()
            texts.addView(k.text(title, 16f, p.onSurface, spacing = 1.3f))
            texts.addView(k.text(detail, 14f, p.onSurfaceVariant, spacing = 1.4f), k.lp(top = 2))
            addView(texts, k.lp(0, -2, weight = 1f))
            trailing?.let { addView(it) }
            k.single(this, listOfNotNull(title, spokenState, spoken(detail)).joinToString(". "))
            target?.let { clickable(it, action) }
        }

    // ---- Status ---------------------------------------------------------------------

    private fun summaryCard(d: Dashboard): LinearLayout {
        val card = d.summary()
        val holder = k.column()
        val ink = if (card.tone == Tone.neutral) p.onSurface else p.on(card.tone)
        val view = k.column().apply {
            background = k.shape(if (card.tone == Tone.neutral) p.high else p.container(card.tone), 24f)
            setPadding(k.dp(20), k.dp(18), k.dp(20), k.dp(18))
            addView(k.line(12).apply {
                addView(k.icon(card.icon, if (card.tone == Tone.neutral) p.primary else ink, 28))
                addView(k.heading(k.text(card.title, 22f, ink, spacing = 1.25f)), k.lp(0, -2, weight = 1f))
            })
            card.text?.let { addView(k.text(it, 14f, ink, spacing = 1.45f), k.lp(top = 8)) }
            card.meta?.let { meta ->
                val line = if (card.metaIcon != null) k.note(card.metaIcon, meta, 12.5f, ink, 16) else k.text(meta, 12.5f, ink)
                line.alpha = 0.85f
                addView(line, k.lp(top = 8))
            }
            if (card.actions.isNotEmpty()) {
                val row = k.flow()
                card.actions.forEachIndexed { i, action ->
                    row.addView(actButton(action, if (i == 0) Style.filled else Style.quiet, small = true).apply {
                        if (i > 0) setTextColor(ink)
                    })
                }
                addView(row, k.lp(top = 10))
            }
        }
        holder.addView(view, k.lp())
        return holder
    }

    private fun statusPage(d: Dashboard): LinearLayout {
        val f = d.facts
        val page = k.column()
        d.pixelWarning?.let { page.put(box(it), 12) }
        if (d.showsReadiness) {
            page.put(k.section(s(R.string.section_readiness)))
            val group = k.column().apply {
                background = k.shape(p.low, 20f)
                setPadding(0, k.dp(2), 0, k.dp(2))
                clipToOutline = true
            }
            listOf(d.networkLine(), d.callingLine(), d.textsLine()).forEachIndexed { i, line ->
                group.addView(readiness(line, i == 0), k.lp())
            }
            page.put(group)
        }
        page.put(k.section(s(R.string.section_pixel)))
        d.pixelLines().forEach { line ->
            val target = line.focus
            page.put(listRow(line.icon, line.title, line.detail, k.status(line.chip), null, target) {
                target?.let { open(Place.recovery, it) }
            })
        }
        // Whombat over USB, only once the owner turned it on: off, Status stays as it was.
        whombat?.takeIf { it.pairing.state == WhombatState.on || it.pairing.state == WhombatState.broken }?.let { w ->
            val line = whombatPage.line(w, d)
            page.put(listRow(line.icon, line.title, line.detail, k.status(line.chip), null, Guide.whombat) { openGuide(Guide.whombat) })
        }
        // Only while Start by itself is off, or on but not started: keep the app open.
        if (f.holds && !f.broken && !(f.recovery.automatic && f.monitoring)) {
            val note = if (f.recovery.automatic) R.string.rs_auto_stopped else R.string.note_keep_open_short
            page.put(k.note(R.drawable.ic_info, s(note)).apply {
                setPadding(k.dp(4), k.dp(8), k.dp(4), 0)
            })
        }
        return page
    }

    // ---- Setup ---------------------------------------------------------------------

    internal fun number(n: Int?, background: Int, color: Int, icon: Int? = null) = FrameLayout(context).apply {
        this.background = k.circle(background)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        if (icon != null) addView(k.icon(icon, color, 18), FrameLayout.LayoutParams(k.dp(18), k.dp(18), Gravity.CENTER))
        else addView(k.text(n.toString(), 14f, color, strong = true, spacing = 1f).apply { gravity = Gravity.CENTER },
            FrameLayout.LayoutParams(-1, -1))
        layoutParams = LayoutParams(k.dp(28), k.dp(28))
    }

    private fun doneStep(n: Int, title: String, detail: String?) = k.line(14).apply {
        setPadding(k.dp(4), k.dp(6), k.dp(4), k.dp(6))
        minimumHeight = k.dp(56)
        addView(number(n, p.okContainer, p.onOkContainer, R.drawable.ic_tick))
        val texts = k.column()
        texts.addView(k.text(title, 16f, p.onSurface, spacing = 1.3f))
        detail?.let { texts.addView(k.text(it, 14f, p.onSurfaceVariant), k.lp(top = 2)) }
        addView(texts, k.lp(0, -2, weight = 1f))
        k.single(this, s(R.string.step_spoken, n, title, listOfNotNull(s(R.string.step_done), detail?.let(::spoken)).joinToString(". ")))
    }

    internal fun warnLine(value: String) = k.line(8).apply {
        background = k.shape(p.warnContainer, 12f)
        setPadding(k.dp(12), k.dp(8), k.dp(12), k.dp(8))
        addView(k.icon(R.drawable.ic_warn, p.onWarnContainer, 20))
        addView(k.text(value, 14f, p.onWarnContainer, strong = true), k.lp(0, -2, weight = 1f))
    }

    internal fun errLine(lead: String?, value: String) = k.line(10).apply {
        gravity = Gravity.TOP
        background = k.shape(p.errorContainer, 12f)
        setPadding(k.dp(12), k.dp(10), k.dp(12), k.dp(10))
        addView(k.icon(R.drawable.ic_err, p.onErrorContainer, 20))
        val text = SpannableStringBuilder()
        if (lead != null) {
            text.append(lead)
            text.setSpan(TypefaceSpan(k.medium), 0, lead.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            text.append(' ')
        }
        text.append(value)
        addView(k.text(text, 14f, p.onErrorContainer), k.lp(0, -2, weight = 1f))
    }

    /** Setup after the wizard: the seven steps with their state; each opens its step alone (design 3). */
    private fun setupPage(d: Dashboard): LinearLayout {
        val f = d.facts
        val page = k.column()
        if (f.saved == Saved.locked) {
            page.put(box(Item(Focus.phone, Tone.warn, R.drawable.ic_lock, s(R.string.sum_locked_title), s(R.string.sum_locked_text))))
            return page
        }
        val needs = Rules.needs(f)
        if (needs.isNotEmpty()) {
            page.put(k.column().apply {
                background = k.shape(p.warnContainer, 24f)
                setPadding(k.dp(20), k.dp(16), k.dp(20), k.dp(16))
                addView(k.line(12).apply {
                    addView(k.icon(R.drawable.ic_warn, p.onWarnContainer, 28))
                    addView(k.heading(k.text(s(R.string.wz_finish_title), 22f, p.onWarnContainer, spacing = 1.25f)), k.lp(0, -2, weight = 1f))
                })
                addView(k.text(resources.getQuantityString(R.plurals.wz_finish_text, needs.size, needs.size), 14f,
                    p.onWarnContainer, spacing = 1.45f), k.lp(top = 8))
                addView(k.line().apply {
                    addView(k.button(s(R.string.wz_continue_setup), Style.filled, small = true) { continueSetup() })
                }, k.lp(top = 10))
            }, 4)
        }
        val list = k.column().apply {
            background = k.shape(p.low, 20f)
            setPadding(0, k.dp(2), 0, k.dp(2))
            clipToOutline = true
        }
        Step.entries.forEachIndexed { i, step ->
            list.addView(stepRow(step, i + 1, f).apply { if (i > 0) background = topRule() }, k.lp())
        }
        page.put(list, if (needs.isEmpty()) 4 else 12)
        if (f.holds) page.put(k.note(R.drawable.ic_info, s(R.string.wz_sim_kept), 12.5f, glyph = 16).apply {
            setPadding(k.dp(4), k.dp(8), k.dp(4), 0)
        })
        return page
    }

    /** Continue setup: the wizard where it resumes, or the first step that needs the owner. */
    private fun continueSetup() {
        val f = board?.facts ?: return
        if (Rules.opens(f)) return openSetup()
        Rules.nextFix(f)?.let { openWizard(Page.of(it), Origin.fix) }
    }

    private fun stepRow(step: Step, n: Int, f: Facts): LinearLayout {
        val mark = Rules.mark(step, f)
        val title = s(WizardView.STEPS[step.ordinal].first)
        val detail = when (step) {
            Step.root -> wizard.rootDetail(f)
            Step.permissions -> s(if (Rules.permitted(f)) R.string.wz_perm_row_ok else R.string.wz_perm_row_missing)
            Step.battery -> s(if (f.power.unrestricted) R.string.wz_battery_row_ok else R.string.wz_battery_row_needs)
            Step.startByItself -> s(if (f.recovery.automatic) R.string.wz_row_on else R.string.wz_row_off)
            Step.simAndWifi -> when {
                f.broken -> s(R.string.wz_scan_row_again)
                f.holds -> f.slot?.let { s(R.string.wz_sim_paired, it) } ?: s(R.string.wz_l_sim)
                else -> s(R.string.wz_l_sim)
            }
            Step.scan -> s(when {
                f.broken -> R.string.wz_scan_row_again
                f.saved == Saved.paired -> R.string.wz_scan_row
                f.saved == Saved.pending -> R.string.wz_scan_row_waiting
                else -> R.string.wz_l_scan
            })
            Step.test -> s(if (f.testEnd == TestEnd.finished) R.string.wz_test_row_done else R.string.wz_test_row_not)
        }
        val alone = Rules.opensAlone(step, f)
        return k.line(14).apply {
            setPadding(k.dp(14), k.dp(8), k.dp(14), k.dp(8))
            minimumHeight = k.dp(64)
            addView(if (mark == Mark.done) number(null, p.okContainer, p.onOkContainer, R.drawable.ic_tick)
                else number(n, p.highest, p.onSurfaceVariant))
            val texts = k.column()
            texts.addView(k.text(title, 16f, p.onSurface, spacing = 1.3f))
            texts.addView(k.text(detail, 14f, p.onSurfaceVariant, spacing = 1.4f), k.lp(top = 2))
            addView(texts, k.lp(0, -2, weight = 1f))
            when {
                mark == Mark.needsYou -> addView(k.chip(Chip(Tone.warn, R.drawable.ic_warn, s(R.string.wz_needs_you))), k.lp(-2, -2))
                alone && mark != Mark.done -> addView(k.icon(R.drawable.ic_chev, p.onSurfaceVariant))
            }
            val state = when (mark) {
                Mark.done -> s(R.string.step_done)
                Mark.needsYou -> s(R.string.wz_needs_you)
                Mark.notTried -> null
            }
            k.single(this, s(R.string.step_spoken, n, title, listOfNotNull(state, spoken(detail)).joinToString(". ")))
            if (alone) clickable(step) {
                if (Rules.opens(f)) openWizard(Page.of(step)) else openWizard(Page.of(step), Origin.row)
            }
        }
    }

    /** The 16-character code in four groups, kept in pairs when large text needs two lines. Read one character at a time. */
    internal fun codeView(code: String): View {
        val groups = code.chunked(4)
        return Pairs(context, k.dp(14)).apply {
            background = k.shape(p.lowest, 14f)
            setPadding(k.dp(8), k.dp(14), k.dp(8), k.dp(14))
            groups.chunked(2).forEach { half ->
                addView(k.text(half.joinToString(" "), 24f, p.primary, code = true, spacing = 1.25f).apply {
                    typeface = android.graphics.Typeface.create(k.mono, android.graphics.Typeface.BOLD)
                    gravity = Gravity.CENTER
                    importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LinearLayout.LayoutParams(-2, -2))
            }
            contentDescription = s(R.string.compare_spoken, groups.joinToString(", ") { it.toList().joinToString(" ") })
            isFocusable = true
            isScreenReaderFocusable = true
        }
    }

    // ---- Recovery ---------------------------------------------------------------------

    private fun recoveryPage(d: Dashboard): LinearLayout {
        val page = k.column()
        page.put(k.section(s(R.string.sec_needs), 4))
        if (d.needs.isEmpty()) {
            page.put(k.note(R.drawable.ic_check, s(R.string.nothing_needs), 14f, p.ok, 20).apply {
                setPadding(k.dp(4), k.dp(4), k.dp(4), k.dp(4))
            })
        }
        d.needs.forEachIndexed { i, item -> page.put(box(item), if (i == 0) 0 else 8) }
        if (d.recommended.isNotEmpty()) {
            page.put(k.section(s(R.string.sec_recommended)))
            d.recommended.forEachIndexed { i, item -> page.put(box(item), if (i == 0) 0 else 8) }
        }
        val f = d.facts
        val control = f.management
        if (f.phone.soundAndScreen && (f.saved == Saved.paired || control.restoring || control.allowed || control.failed)) {
            page.put(k.section(s(R.string.manage_title)))
            val message = when {
                !f.recovery.rootAudio -> R.string.manage_root
                control.restoring -> R.string.manage_restoring
                control.allowed -> R.string.manage_on
                else -> R.string.manage_detail
            }
            intro(page, s(message))
            if (control.failed || control.changed) {
                val note = if (control.failed) R.string.manage_failed else R.string.manage_changed
                page.put(k.note(R.drawable.ic_warn, s(note), 14f, p.onWarnContainer, 20), 8)
            }
            if (f.recovery.rootAudio) {
                val label = when {
                    control.restoring -> R.string.manage_retry
                    control.allowed -> R.string.manage_restore
                    else -> R.string.manage_allow
                }
                page.put(k.line().apply {
                    addView(k.button(s(label), Style.tonal, true) {
                        actions.managePixel(label == R.string.manage_allow)
                    })
                }, 8)
            }
        }
        page.put(k.section(s(R.string.wb_section)))
        whombatPage.line(whombat, d).let { line ->
            page.put(listRow(line.icon, line.title, line.detail, whombatPage.opens(line.chip), null, Guide.whombat) { openGuide(Guide.whombat) })
        }
        page.put(k.section(s(R.string.sec_guides)))
        listOf(
            Triple(Guide.offline, R.drawable.ic_cloud_off, R.string.g_offline to R.string.g_offline_text),
            Triple(Guide.restart, R.drawable.ic_restart, R.string.g_restart to R.string.g_restart_text),
            Triple(Guide.pairAgain, R.drawable.ic_link_off, R.string.g_again to R.string.g_again_text),
            Triple(Guide.report, R.drawable.ic_report, R.string.g_report to R.string.g_report_text),
        ).forEach { (target, icon, words) ->
            page.put(listRow(icon, s(words.first), s(words.second), k.icon(R.drawable.ic_chev, p.onSurfaceVariant), null, target) {
                openGuide(target)
            })
        }
        return page
    }

    private fun guideStep(n: Int, title: String, content: LinearLayout.() -> Unit) = k.line(14).apply {
        gravity = Gravity.TOP
        setPadding(k.dp(4), k.dp(6), k.dp(4), k.dp(6))
        minimumHeight = k.dp(56)
        addView(number(n, p.primary, p.onPrimary))
        val texts = k.column()
        texts.addView(k.text(title, 16f, p.onSurface, spacing = 1.3f).apply {
            contentDescription = s(R.string.step_spoken, n, title, s(R.string.step_open))
        })
        texts.content()
        addView(texts, k.lp(0, -2, weight = 1f))
    }

    private fun guidePage(d: Dashboard, which: Guide): LinearLayout {
        if (which == Guide.whombat) return whombatPage.page(d, whombat, code)
        val f = d.facts
        val page = k.column()
        when (which) {
            Guide.offline -> {
                val reached = f.reported?.let { s(R.string.off_since, d.time(it)) } ?: s(R.string.off_never)
                page.put(if (f.offline || !f.reachable) box(Item(Focus.offline, Tone.err, R.drawable.ic_cloud_off,
                    reached, s(R.string.off_retry, d.span(f.nextCheck)),
                    actions = listOf(Action(s(R.string.act_try_now), Act.tryNow, R.drawable.ic_refresh))))
                else box(Item(Focus.offline, Tone.ok, R.drawable.ic_check, s(R.string.off_ok_title),
                    s(R.string.off_ok_text, f.reported?.let(d::time) ?: ""))))
                page.put(k.section(s(R.string.off_order)))
                if (d.wifiDone) page.put(doneStep(1, s(R.string.off_s1), s(R.string.off_s1_done)))
                else page.put(guideStep(1, s(R.string.off_s1)) {
                    addView(body(s(if (f.wifi == Wifi.notHome) R.string.wifi_home_text else R.string.wifi_text)), k.lp(top = 2))
                    addView(k.line().apply { addView(k.button(s(R.string.act_open_wifi), Style.tonal, true, R.drawable.ic_wifi) { actions.openWifi() }) }, k.lp(top = 4))
                })
                page.put(guideStep(2, s(R.string.off_s2)) { addView(body(s(R.string.off_s2_text)), k.lp(top = 2)) })
                page.put(guideStep(3, s(R.string.off_s3)) { addView(body(s(R.string.off_s3_text)), k.lp(top = 2)) })
                page.put(k.section(s(R.string.off_meanwhile)))
                page.put(k.note(R.drawable.ic_sync, s(R.string.off_note)).apply { setPadding(k.dp(4), 0, k.dp(4), 0) })
            }
            Guide.restart -> afterRestart(d, page)
            Guide.pairAgain -> {
                intro(page, s(R.string.pa_intro), 4)
                val waiting = f.waiting
                if (waiting == false) page.put(doneStep(1, s(R.string.pa_s1), s(R.string.pa_nothing)))
                else page.put(guideStep(1, s(R.string.pa_s1)) {
                    addView(k.note(R.drawable.ic_warn, s(if (waiting == true) R.string.pa_some else R.string.pa_unknown),
                        14f, p.onWarnContainer, 20).apply {
                        background = k.shape(p.warnContainer, 12f)
                        setPadding(k.dp(12), k.dp(8), k.dp(12), k.dp(8))
                    }, k.lp(top = 6))
                    addView(body(s(R.string.pa_explain)), k.lp(top = 8))
                })
                page.put(guideStep(2, s(R.string.pa_s2)) {
                    addView(removeOnLink(), k.lp(top = 6))
                    addView(body(s(R.string.pa_s2_after)), k.lp(top = 8))
                })
                page.put(guideStep(3, s(R.string.pa_s3)) {
                    if (f.holds) {
                        addView(k.line().apply {
                            addView(k.button(s(R.string.act_forget), Style.danger, true, R.drawable.ic_link_off) { confirmForget() })
                        }, k.lp(top = 4))
                    } else addView(body(s(R.string.pa_s3_none)), k.lp(top = 2))
                })
                page.put(guideStep(4, s(R.string.pa_s4)) { addView(body(s(R.string.pa_s4_text)), k.lp(top = 2)) })
            }
            Guide.whombat -> Unit
            Guide.report -> {
                intro(page, s(R.string.rp_intro), 4)
                val report = d.report()
                page.put(k.text(report, 12.5f, p.onSurface, code = true, spacing = 1.55f).apply {
                    background = k.shape(p.low, 12f, 1, p.outlineVariant)
                    setPadding(k.dp(14), k.dp(12), k.dp(14), k.dp(12))
                    setTextIsSelectable(true)
                })
                page.put(k.button(s(R.string.act_copy), Style.filled, icon = R.drawable.ic_copy) { actions.copy(report) }, 14)
            }
        }
        return page
    }

    /**
     * Recovery › After a restart: a record of the last start that ticks itself (design section 4), then
     * where to look when something stays off. The switches that lived here are Setup's steps 1 and 4.
     */
    private fun afterRestart(d: Dashboard, page: LinearLayout) {
        val f = d.facts
        intro(page, s(R.string.ar_intro), 4)
        if (f.locked) {
            page.put(warnLine(s(R.string.rs_s1)))
            return
        }
        fun state(ok: Boolean?) = when (ok) {
            true -> k.status(Chip(Tone.ok, R.drawable.ic_tick, ""))
            false -> k.status(Chip(Tone.warn, R.drawable.ic_warn, ""))
            null -> k.status(Chip(Tone.neutral, R.drawable.ic_remove, ""))
        }
        fun record(ok: Boolean?, title: String, detail: String) = k.line(14).apply {
            setPadding(k.dp(4), k.dp(6), k.dp(4), k.dp(6))
            minimumHeight = k.dp(56)
            addView(state(ok))
            val texts = k.column()
            texts.addView(k.text(title, 16f, p.onSurface, spacing = 1.3f))
            texts.addView(k.text(detail, 14f, p.onSurfaceVariant, spacing = 1.4f), k.lp(top = 2))
            addView(texts, k.lp(0, -2, weight = 1f))
            k.single(this, "$title. ${spoken(detail)}")
        }
        val start = f.boot?.takeIf { it.fromBoot && f.monitoring }
        page.put(if (start == null) record(false, s(R.string.ar_started), s(R.string.ar_not_started))
            else record(true, s(R.string.ar_started), s(if (start.beforeUnlock) R.string.ar_started_before else R.string.ar_started_after,
                d.time(start.at))))
        page.put(when (f.choice) {
            CallsChoice.root -> when (f.helper) {
                Helper.rootRunning -> record(true, s(R.string.ar_helper_root),
                    s(if (f.control == true) R.string.ar_helper_root_ok else R.string.ar_helper_root_running))
                Helper.starting, Helper.rootReady -> record(null, s(R.string.ar_helper_root), s(R.string.ar_helper_starting))
                Helper.rootFailed -> record(false, s(R.string.ar_helper_root), s(R.string.ar_helper_root_failed))
                // Root failed earlier and Shizuku carries calls instead.
                Helper.running -> record(true, s(R.string.ar_helper_root), s(R.string.ar_helper_root_shizuku))
                else -> record(false, s(R.string.ar_helper_root), s(R.string.ar_helper_off))
            }
            CallsChoice.shizuku -> record(f.helper == Helper.running, s(R.string.ar_helper_shizuku),
                s(if (f.helper == Helper.running) R.string.ar_helper_shizuku_ok else R.string.ar_helper_off))
            CallsChoice.textsOnly -> record(null, s(R.string.wz_helper), s(R.string.ar_helper_texts))
            null -> record(null, s(R.string.wz_helper), s(R.string.wz_not_chosen))
        })
        // A service started by the screen or an update can be ready now without proving boot recovery.
        val calls = start?.callsSince
        page.put(when {
            !f.calls -> record(null, s(R.string.ar_calls), s(R.string.wz_off_at_link))
            calls != null -> record(true, s(R.string.ar_calls), s(if (start?.callsBeforeUnlock == true) R.string.ar_calls_since_before
                else R.string.ar_calls_since, d.time(calls)))
            d.callsReady -> record(true, s(R.string.ar_calls), s(R.string.compat_ready))
            else -> record(false, s(R.string.ar_calls), s(R.string.ar_off))
        })
        val texts = start?.textsSince
        page.put(when {
            !f.texts -> record(null, s(R.string.ar_texts), s(R.string.wz_off_at_link))
            // “Since the first unlock” only when texts came back at that unlock and stayed since.
            texts != null -> record(true, s(R.string.ar_texts), s(if (start?.beforeUnlock == true && texts == start.unlockedAt)
                R.string.ar_texts_since else R.string.ar_texts_since_plain, d.time(texts)))
            f.beforeUnlock -> record(null, s(R.string.ar_texts), s(R.string.ar_texts_wait))
            d.textsReady -> record(true, s(R.string.ar_texts), s(R.string.compat_ready))
            else -> record(false, s(R.string.ar_texts), s(R.string.ar_off))
        })
        page.put(k.section(s(R.string.ar_if_off)))
        val chevron = { k.icon(R.drawable.ic_chev, p.onSurfaceVariant) }
        page.put(listRow(R.drawable.ic_sim, s(R.string.ar_pin), s(R.string.ar_pin_line), chevron(), null, "pin") { actions.openSecurity() })
        page.put(listRow(R.drawable.ic_shield, s(R.string.ar_calls_off), s(R.string.ar_calls_off_line), chevron(), null, Step.root) {
            openWizard(Page.root, Origin.row)
        })
        page.put(listRow(R.drawable.ic_restart, s(R.string.ar_nothing), s(R.string.ar_nothing_line), chevron(), null, Step.startByItself) {
            openWizard(Page.startByItself, Origin.row)
        })
    }

    private fun waitingNote(waiting: Boolean?): View {
        val (ok, line) = when (waiting) {
            false -> true to R.string.fg_nothing
            true -> false to R.string.fg_some
            null -> false to R.string.fg_unknown
        }
        return dialogNote(ok, s(line))
    }

    /** A frozen, scrollable preview. Only an explicit second tap copies exactly what was shown. */
    fun previewReport(report: String) {
        dialog?.dismiss()
        dialog = question(R.string.compat_report, R.string.compat_copy, danger = false,
            content = { setMessage(report) }) { actions.copy(report) }.also { preview ->
            preview.setOnDismissListener { if (dialog === preview) dialog = null }
        }
    }

    /** A dialog's line under its text: a tick when all is well, otherwise what the owner must know first. */
    private fun dialogNote(ok: Boolean, words: String): View =
        k.note(if (ok) R.drawable.ic_check else R.drawable.ic_warn, words, 14f, if (ok) p.ok else p.onWarnContainer, 20).apply {
            (getChildAt(1) as TextView).typeface = k.medium
        }

    /**
     * A question before an owner's action, styled as Forget's. [danger]: the action ends something.
     * [warning]: what it means beyond this Pixel, under the text as Forget's waiting line.
     */
    fun confirm(title: Int, text: Int, positive: Int, danger: Boolean, warning: Int? = null, then: () -> Unit) {
        dialog?.dismiss()
        val content = k.column().apply {
            setPadding(k.dp(24), k.dp(8), k.dp(24), 0)
            addView(k.text(s(text), 14f, p.onSurfaceVariant, spacing = 1.45f))
            warning?.let { addView(dialogNote(false, s(it)), k.lp(top = 14)) }
        }
        dialog = question(title, positive, danger, content = { setView(content) }, then = then)
    }

    private fun question(title: Int, positive: Int, danger: Boolean, content: AlertDialog.Builder.() -> Unit,
                         then: () -> Unit): AlertDialog {
        val theme = if (p.dark) android.R.style.Theme_Material_Dialog_Alert else android.R.style.Theme_Material_Light_Dialog_Alert
        return AlertDialog.Builder(context, theme)
            .setTitle(title)
            .apply(content)
            .setNegativeButton(R.string.act_cancel, null)
            .setPositiveButton(positive) { _, _ -> then() }
            .create().also {
                it.window?.setBackgroundDrawable(android.graphics.drawable.InsetDrawable(k.shape(p.high, 28f), k.dp(16)))
                it.show()
                it.findViewById<TextView>(android.R.id.message)?.apply {
                    setTextColor(p.onSurfaceVariant)
                    textSize = 14f
                    setLineSpacing(0f, 1.15f)
                }
                it.findViewById<TextView>(android.R.id.title)?.apply {
                    setTextColor(p.onSurface)
                    textSize = 24f
                }
                listOf(AlertDialog.BUTTON_NEGATIVE to p.primary, AlertDialog.BUTTON_POSITIVE to if (danger) p.error else p.primary)
                    .forEach { (which, color) ->
                        it.getButton(which)?.apply {
                            setTextColor(color)
                            isAllCaps = false
                            filterTouchesWhenObscured = true
                        }
                    }
            }
    }

    /**
     * Forget deletes the key and whatever still waits for Link, so the dialog says what
     * that is and keeps saying it as checks come in. Confirming passes on what it said:
     * after “nothing is waiting”, the Pixel checks again as it deletes.
     */
    fun confirmForget() {
        val f = board?.facts ?: return
        dialog?.dismiss()
        forgetShown = f.waiting
        val line = FrameLayout(context).apply {
            accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
            addView(waitingNote(f.waiting))
        }
        forgetLine = line
        val content = k.column().apply {
            setPadding(k.dp(24), k.dp(8), k.dp(24), 0)
            addView(k.text(s(R.string.fg_text), 14f, p.onSurfaceVariant, spacing = 1.45f))
            addView(line, k.lp(top = 14))
        }
        val theme = if (p.dark) android.R.style.Theme_Material_Dialog_Alert else android.R.style.Theme_Material_Light_Dialog_Alert
        dialog = AlertDialog.Builder(context, theme)
            .setTitle(R.string.fg_title)
            .setView(content)
            .setNegativeButton(R.string.act_cancel, null)
            .setPositiveButton(R.string.act_forget_delete) { _, _ ->
                resetSetup()
                actions.forget(forgetShown)
            }
            .setOnDismissListener { if (forgetLine === line) forgetLine = null }
            .create().also {
                it.window?.setBackgroundDrawable(android.graphics.drawable.InsetDrawable(k.shape(p.high, 28f), k.dp(16)))
                it.show()
                it.findViewById<TextView>(android.R.id.title)?.apply {
                    setTextColor(p.onSurface)
                    textSize = 24f
                }
                listOf(AlertDialog.BUTTON_NEGATIVE to p.primary, AlertDialog.BUTTON_POSITIVE to p.error).forEach { (which, color) ->
                    it.getButton(which)?.apply {
                        setTextColor(color)
                        isAllCaps = false
                        filterTouchesWhenObscured = true
                    }
                }
            }
    }

    private companion object {
        const val GUIDE = "guide"
        const val REREAD_MILLIS = 1_000L
        const val LOOK_MILLIS = 2_000L
        const val SIM = "setup_sim"
        const val ONLY = "setup_only"
        const val SIM_DONE = "setup_sim_done"
        const val NOTE_SEEN = "setup_note_seen"
    }
}
