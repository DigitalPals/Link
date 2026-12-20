package nl.digitalpals.link.gateway.pairing

import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.Switch

/** The owner's own actions for Whombat over USB, on this Pixel only. */
internal enum class WhombatAct { turnOn, turnOff, newCode, retryTether, cancelPairing }

/**
 * What Whombat over USB shows: the pairing as [WhombatUsb] holds it and USB tethering as [UsbControl] last
 * checked it. Never the secret or its code. Compared as a whole, so the screen redraws only on a change.
 */
internal data class WhombatUsbScreen(
    val pairing: WhombatUsbView,
    /** USB tethering's saved switch. */
    val tetherOn: Boolean,
    /** The last check was made with that switch, so [phase] is current. */
    val checked: Boolean,
    val phase: UsbPhase,
    val tethered: Boolean,
    val upstream: Upstream,
    val answer: TetherAnswer?,
    val adb: Boolean?,
) {
    companion object {
        fun of(pairing: WhombatUsbView, report: UsbReport, tetherOn: Boolean) = WhombatUsbScreen(
            pairing = pairing,
            tetherOn = tetherOn,
            checked = report.enabled == tetherOn,
            phase = report.phase,
            tethered = report.tethered,
            upstream = if (report.tethered) report.upstream else Upstream.none,
            answer = report.answer,
            adb = report.adb,
        )
    }
}

/**
 * Builds Recovery › Whombat over USB and its one line on Recovery and Status. Its code shows only on its
 * own card, only while no Whombat has used it, and only after the owner taps Show code: never selectable,
 * copied, saved with the screen or read by an app that isn't an accessibility tool.
 */
internal class WhombatPage(private val screen: GatewayScreen, private val k: Kit, private val p: Palette) {
    private val context = screen.context
    private fun s(id: Int, vararg args: Any): String = context.getString(id, *args)

    /** Recovery's and Status's line: where it stands, with a state. */
    fun line(w: WhombatUsbScreen?, d: Dashboard): Line {
        val v = w?.pairing
        val (detail, tone) = when (v?.state) {
            null, WhombatState.loading -> s(R.string.wb_checking) to Tone.neutral
            WhombatState.off -> s(R.string.wb_row_off) to Tone.neutral
            WhombatState.broken -> s(R.string.wb_row_broken) to Tone.err
            WhombatState.on -> when {
                !v.seen -> s(R.string.wb_row_code) to Tone.primary
                v.connected -> s(R.string.wb_row_connected, v.lastContact?.let(d::time) ?: "") to Tone.ok
                v.lastContact != null -> s(R.string.wb_row_lost, d.time(v.lastContact)) to Tone.warn
                else -> s(R.string.wb_row_lost_never) to Tone.warn
            }
        }
        return Line(R.drawable.ic_usb, s(R.string.wb_title), detail, chip(tone))
    }

    /**
     * The end of Recovery's row: the chevron every row that opens a page has, after the state's disc while
     * that says more than the words. Off has none, so nothing there looks like a Remove button.
     */
    fun opens(chip: Chip): View {
        val chevron = k.icon(R.drawable.ic_chev, p.onSurfaceVariant)
        if (chip.tone == Tone.neutral) return chevron
        return k.line(8).apply {
            addView(k.status(chip))
            addView(chevron)
        }
    }

    fun chip(tone: Tone) = Chip(tone, when (tone) {
        Tone.ok -> R.drawable.ic_tick
        Tone.warn -> R.drawable.ic_warn
        Tone.err -> R.drawable.ic_err
        Tone.primary -> R.drawable.ic_key
        Tone.neutral -> R.drawable.ic_remove
    }, "")

    /** The page. [code] is the code to show now, or null to keep it hidden. */
    fun page(d: Dashboard, w: WhombatUsbScreen?, code: String?): LinearLayout {
        val f = d.facts
        val page = k.column()
        page.put(k.text(s(R.string.wb_intro), 14f, p.onSurfaceVariant, spacing = 1.45f).apply {
            setPadding(k.dp(4), k.dp(4), k.dp(4), k.dp(8))
        })
        val v = w?.pairing ?: WhombatUsbView(WhombatState.loading, 0)
        val on = v.state == WhombatState.on || v.state == WhombatState.broken
        val root = f.recovery.rootAudio
        page.put(switchRow(v.state, enabled = v.state != WhombatState.loading && (on || root)), 4)
        v.failure?.let { failure ->
            page.put(screen.errLine(null, s(when (failure) {
                WhombatFailure.notSaved -> R.string.wb_failed_on
                WhombatFailure.notErased -> R.string.wb_failed_off
                WhombatFailure.newCodeFailed -> R.string.wb_failed_new
            })), 12)
            if (failure == WhombatFailure.notErased) page.put(buttons(s(R.string.act_turn_off) to { screen.actions.whombat(WhombatAct.turnOff) }), 4)
        }
        if (v.state == WhombatState.loading) return page
        if (!on) {
            if (!root) {
                page.put(card(Tone.warn, R.drawable.ic_shield, s(R.string.wb_root), s(R.string.wb_needs_root)) {
                    addView(buttons(s(R.string.act_use_root) to { screen.openWizard(Page.root, Origin.row) }, filled = true), k.lp(top = 8))
                }, 12)
            }
            page.put(k.section(s(R.string.wb_before)))
            listOf(R.drawable.ic_usb to R.string.wb_warn_any, R.drawable.ic_cell to R.string.wb_warn_data,
                R.drawable.ic_warn to R.string.wb_warn_adb).forEachIndexed { i, (icon, words) ->
                page.put(k.note(icon, s(words), 14f, p.onSurfaceVariant, 20).apply { setPadding(k.dp(4), 0, k.dp(4), 0) }, if (i == 0) 0 else 10)
            }
            if (!f.recovery.automatic) {
                page.put(k.note(R.drawable.ic_restart, s(R.string.wb_warn_start), 14f, p.onSurfaceVariant, 20).apply {
                    setPadding(k.dp(4), 0, k.dp(4), 0)
                }, 10)
            }
            page.put(k.note(R.drawable.ic_info, s(R.string.wb_link_note), 12.5f, glyph = 16).apply {
                setPadding(k.dp(4), k.dp(16), k.dp(4), 0)
            })
            return page
        }
        page.put(stateCard(d, v, code), 12)
        val usb = w
        if (usb != null) {
            page.put(k.section(s(R.string.wb_section_pixel)))
            val fixes = mutableListOf<Pair<String, () -> Unit>>()
            val (tetherDetail, tetherTone) = tether(usb)
            page.put(infoRow(R.drawable.ic_usb, s(R.string.wb_tether), tetherDetail, tetherTone))
            if (!usb.tetherOn && !usb.pairing.tetherChanging && v.state == WhombatState.on) {
                fixes += s(R.string.act_turn_on_again) to { screen.actions.whombat(WhombatAct.retryTether) }
            }
            val (upDetail, upTone) = when {
                !usb.tethered -> s(R.string.wb_up_not_shared) to Tone.neutral
                usb.upstream == Upstream.cellular -> s(R.string.wb_up_cell) to Tone.ok
                usb.upstream == Upstream.wifi -> s(R.string.wb_up_wifi) to Tone.warn
                usb.upstream == Upstream.none -> s(R.string.wb_up_none) to Tone.warn
                else -> s(R.string.wb_up_unknown) to Tone.neutral
            }
            page.put(infoRow(R.drawable.ic_cell, s(R.string.wb_upstream), upDetail, upTone))
            val (bgDetail, bgTone) = when {
                f.recovery.automatic && f.monitoring -> s(R.string.wb_bg_on) to Tone.ok
                f.recovery.automatic -> s(R.string.wb_bg_stopped) to Tone.warn
                else -> s(R.string.wb_bg_off) to Tone.warn
            }
            page.put(infoRow(R.drawable.ic_restart, s(R.string.wb_background), bgDetail, bgTone))
            if (!f.recovery.automatic) fixes += s(R.string.act_start_by_itself) to { screen.openWizard(Page.startByItself, Origin.row) }
            page.put(infoRow(R.drawable.ic_shield, s(R.string.wb_root), s(if (root) R.string.wb_on else R.string.wb_root_off),
                if (root) Tone.ok else Tone.warn))
            if (!root) fixes += s(R.string.act_use_root) to { screen.openWizard(Page.root, Origin.row) }
            if (fixes.isNotEmpty()) page.put(buttons(*fixes.toTypedArray()), 8)
            if (usb.adb == true && !usb.tethered) {
                page.put(k.note(R.drawable.ic_info, s(R.string.wb_adb), 14f, glyph = 20).apply { setPadding(k.dp(4), 0, k.dp(4), 0) }, 10)
            }
        }
        page.put(k.section(s(R.string.wb_section_code)))
        page.put(k.text(s(R.string.wb_new_line), 14f, p.onSurfaceVariant, spacing = 1.45f).apply {
            setPadding(k.dp(4), 0, k.dp(4), 0)
        })
        page.put(buttons(s(R.string.act_new_code) to { confirmNewCode() }), 8)
        page.put(k.note(R.drawable.ic_info, s(R.string.wb_link_note), 12.5f, glyph = 16).apply {
            setPadding(k.dp(4), k.dp(16), k.dp(4), 0)
        })
        return page
    }

    private fun tether(w: WhombatUsbScreen): Pair<String, Tone> = when {
        w.pairing.tetherChanging || w.tetherOn && !w.checked -> s(R.string.wb_checking) to Tone.neutral
        !w.tetherOn -> s(R.string.wb_tether_off) to Tone.warn
        else -> when (w.phase) {
            UsbPhase.on -> s(R.string.wb_tether_on) to Tone.ok
            UsbPhase.starting -> s(R.string.wb_tether_starting) to Tone.neutral
            UsbPhase.waitingForUsb -> s(R.string.wb_tether_unplugged) to Tone.neutral
            UsbPhase.needsRoot -> s(R.string.wb_tether_root) to Tone.warn
            UsbPhase.waiting -> s(R.string.wb_tether_waiting) to Tone.warn
            UsbPhase.lowBattery -> s(R.string.wb_tether_low) to Tone.warn
            UsbPhase.unsupported -> s(if (w.answer == TetherAnswer.provisioning) R.string.wb_tether_carrier
                else R.string.wb_tether_refused) to Tone.err
            UsbPhase.off -> s(R.string.wb_checking) to Tone.neutral
        }
    }

    /** The code while no Whombat used it; then whether Whombat is connected. */
    private fun stateCard(d: Dashboard, v: WhombatUsbView, code: String?): LinearLayout = when {
        v.state == WhombatState.broken -> card(Tone.err, R.drawable.ic_err, s(R.string.wb_broken_title), s(R.string.wb_broken_text))
        !v.seen && v.pairingAllowed -> card(Tone.primary, R.drawable.ic_usb, s(R.string.wb_wait_title), s(R.string.wb_wait_text)) {
            addView(buttons(s(R.string.wb_cancel) to { screen.actions.whombat(WhombatAct.cancelPairing) }), k.lp(top = 8))
        }
        !v.seen && code != null -> card(Tone.primary, R.drawable.ic_key, s(R.string.wb_code_title), s(R.string.wb_code_text)) {
            addView(codeView(code), k.lp(top = 12))
            addView(buttons(s(R.string.act_hide_code) to { screen.reveal(null) }), k.lp(top = 8))
        }
        !v.seen -> card(Tone.primary, R.drawable.ic_usb, s(R.string.wb_pair_title),
            s(if (v.attachment == null) R.string.wb_plug else R.string.wb_pair_text)) {
            addView(k.flow().apply {
                addView(k.button(s(R.string.wb_pair), Style.filled, small = true) {
                    screen.actions.pairUsb(v)
                }.apply {
                    isEnabled = v.attachment != null
                    if (!isEnabled) alpha = 0.4f
                    filterTouchesWhenObscured = true
                })
                addView(k.button(s(R.string.act_show_code), Style.tonal, small = true) { screen.actions.revealCode() })
            }, k.lp(top = 8))
        }
        v.connected -> card(Tone.ok, R.drawable.ic_check, s(R.string.wb_connected_title),
            v.lastContact?.let { s(R.string.wb_contact, d.time(it)) })
        else -> card(Tone.warn, R.drawable.ic_link_off, s(R.string.wb_lost_title),
            v.lastContact?.let { s(R.string.wb_lost_text, d.time(it)) } ?: s(R.string.wb_lost_never))
    }

    /**
     * The code in two lines of four groups, shown only on request. Read one character at a time, and only
     * by accessibility tools: other apps watching the screen get nothing.
     */
    private fun codeView(code: String): View = k.column().apply {
        background = k.shape(p.lowest, 14f)
        setPadding(k.dp(8), k.dp(14), k.dp(8), k.dp(14))
        gravity = Gravity.CENTER_HORIZONTAL
        val groups = code.split(' ')
        val lines = groups.chunked(4).map { it.joinToString(" ") }
        lines.forEach { words ->
            addView(k.text(words, 22f, p.primary, code = true, spacing = 1.3f).apply {
                typeface = Typeface.create(k.mono, Typeface.BOLD)
                gravity = Gravity.CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                setTextIsSelectable(false)
                isLongClickable = false
            }, k.lp(-1, -2))
        }
        contentDescription = s(R.string.wb_code_spoken, groups.joinToString(", ") { it.toList().joinToString(" ") })
        tag = CODE
        isFocusable = true
        isScreenReaderFocusable = true
        setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES)
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
    }

    /** The owner's switch. Turning on and off each ask first. */
    private fun switchRow(state: WhombatState, enabled: Boolean) = k.line(12).apply {
        val on = state == WhombatState.on || state == WhombatState.broken
        background = k.shape(p.low, 20f)
        setPadding(k.dp(16), k.dp(10), k.dp(12), k.dp(10))
        minimumHeight = k.dp(64)
        val title = s(R.string.wb_title)
        val detail = s(when (state) {
            WhombatState.loading -> R.string.wb_checking
            WhombatState.off -> R.string.wb_off
            else -> R.string.wb_on
        })
        val texts = k.column()
        texts.addView(k.text(title, 16f, p.onSurface, spacing = 1.3f))
        texts.addView(k.text(detail, 14f, p.onSurfaceVariant, spacing = 1.4f), k.lp(top = 2))
        addView(texts, k.lp(0, -2, weight = 1f))
        addView(toggle(on).apply { if (!enabled) alpha = 0.38f })
        contentDescription = "$title. $detail"
        isClickable = true
        isFocusable = true
        isEnabled = enabled
        filterTouchesWhenObscured = true
        accessibilityDelegate = k.role(Switch::class.java.name, on)
        k.ripple(this, 20f)
        setTag(R.id.gw_target, "whombat")
        tag = state
        setOnClickListener { if (it.isEnabled) if (on) confirmOff() else confirmOn() }
    }

    /** A switch drawn as in the wizard: the row around it is the control TalkBack reads. */
    private fun toggle(on: Boolean) = android.widget.FrameLayout(context).apply {
        background = if (on) k.shape(p.primary, 16f) else k.shape(p.highest, 16f, 2, p.outline)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        val size = if (on) 24 else 16
        addView(View(context).apply { background = k.circle(if (on) p.onPrimary else p.outline) },
            android.widget.FrameLayout.LayoutParams(k.dp(size), k.dp(size),
                Gravity.CENTER_VERTICAL or if (on) Gravity.END else Gravity.START).apply {
                marginStart = k.dp(if (on) 0 else 8)
                marginEnd = k.dp(if (on) 4 else 0)
            })
        layoutParams = LinearLayout.LayoutParams(k.dp(52), k.dp(32))
    }

    private fun confirmOn() = screen.confirm(R.string.wb_on_title, R.string.wb_on_text, R.string.act_turn_on, danger = false) {
        screen.actions.whombat(WhombatAct.turnOn)
    }

    private fun confirmOff() = screen.confirm(R.string.wb_off_title, R.string.wb_off_text, R.string.act_turn_off, danger = true) {
        screen.actions.whombat(WhombatAct.turnOff)
    }

    private fun confirmNewCode() = screen.confirm(R.string.wb_new_title, R.string.wb_new_text, R.string.act_new_code, danger = true,
        warning = R.string.wb_new_warn) {
        screen.actions.whombat(WhombatAct.newCode)
    }

    private fun card(tone: Tone, icon: Int, title: String, text: String?, content: LinearLayout.() -> Unit = {}) = k.column().apply {
        val ink = p.on(tone)
        background = k.shape(p.container(tone), 20f)
        setPadding(k.dp(16), k.dp(14), k.dp(16), k.dp(16))
        addView(k.line(10).apply {
            addView(k.icon(icon, ink))
            addView(k.heading(k.text(title, 16f, ink, strong = true, spacing = 1.3f)), k.lp(0, -2, weight = 1f))
        })
        text?.let { addView(k.text(it, 14f, ink, spacing = 1.45f), k.lp(top = 6)) }
        content()
    }

    /** A plain row: lead icon, two lines and a state disc, read as one item. */
    private fun infoRow(icon: Int, title: String, detail: String, tone: Tone) = k.line(16).apply {
        setPadding(k.dp(4), k.dp(4), k.dp(4), k.dp(4))
        minimumHeight = k.dp(52)
        addView(k.icon(icon, p.onSurfaceVariant))
        val texts = k.column()
        texts.addView(k.text(title, 16f, p.onSurface, spacing = 1.3f))
        texts.addView(k.text(detail, 14f, p.onSurfaceVariant, spacing = 1.4f), k.lp(top = 2))
        addView(texts, k.lp(0, -2, weight = 1f))
        addView(k.status(chip(tone)))
        k.single(this, "$title. ${detail.replace(" · ", ", ")}")
    }

    private fun buttons(vararg items: Pair<String, () -> Unit>, filled: Boolean = false) = k.flow().apply {
        items.forEachIndexed { i, (label, action) ->
            addView(k.button(label, if (i == 0 && filled) Style.filled else Style.tonal, small = true) { action() })
        }
    }

    private fun LinearLayout.put(view: View, top: Int = 0) = addView(view, k.lp(top = top)).let { view }

    companion object {
        /** Finds the code's view in tests. */
        const val CODE = "whombat-code"
    }
}
