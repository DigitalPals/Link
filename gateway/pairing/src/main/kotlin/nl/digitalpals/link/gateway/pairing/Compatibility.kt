package nl.digitalpals.link.gateway.pairing

import android.content.res.Resources
import nl.digitalpals.link.gateway.Saved
import nl.digitalpals.link.gateway.TestEvidence
import nl.digitalpals.link.gateway.TestEvidence.Result
import nl.digitalpals.link.gateway.contract.Care
import nl.digitalpals.link.gateway.contract.Selection
import nl.digitalpals.link.gateway.contract.Signal

/** A person's answer about one completed call. Audio counters advance even during digital silence. */
internal enum class Speech(val words: Int) {
    unconfirmed(R.string.compat_unconfirmed), clear(R.string.compat_clear), problem(R.string.compat_problem),
}

/** Fixed words only, so the very same findings can be previewed and copied without any private data. */
internal data class Finding(val title: Int, val detail: Int, val tone: Tone = Tone.neutral)

/**
 * Local observations. Never probe root, change settings, poll Link, place a call, send a text or
 * initiate a restart here. Readiness is the same decision as Status, separate from a real attempt.
 */
internal class Compatibility(d: Dashboard) {
    private val f = d.facts
    private val phone = f.phone

    val root = when (f.helper) {
        Helper.rootRunning -> Finding(R.string.px_root, R.string.px_root_running, Tone.ok)
        Helper.rootFailed -> Finding(R.string.px_root, R.string.px_root_failed, Tone.err)
        Helper.starting -> Finding(R.string.px_root, R.string.px_root_starting)
        Helper.running -> Finding(R.string.px_root, R.string.compat_shizuku)
        else -> Finding(R.string.px_root, if (f.rootOffered || f.helper == Helper.rootReady)
            R.string.compat_root_possible else R.string.compat_root_unknown)
    }

    val sim = when {
        !f.permissions.phone -> Finding(R.string.px_sim, R.string.d_phone, Tone.warn)
        f.saved == Saved.changed || f.evidence.selection == Selection.changed ->
            Finding(R.string.px_sim, R.string.d_sim_changed, Tone.err)
        f.evidence.selection == Selection.missing || f.choices?.isEmpty() == true ->
            Finding(R.string.px_sim, R.string.px_sim_missing, Tone.err)
        f.saved == Saved.none && f.choices != null -> Finding(R.string.px_sim, R.string.compat_sim_seen)
        f.evidence.selection != Selection.matched || f.slot == null -> Finding(R.string.px_sim, R.string.d_not_checked)
        f.evidence.network == Signal.unavailable -> Finding(R.string.px_sim, R.string.d_no_service_plain, Tone.warn)
        f.evidence.network != Signal.ready -> Finding(R.string.px_sim, R.string.compat_sim_matched)
        else -> Finding(R.string.px_sim, R.string.compat_sim_ready, Tone.ok)
    }

    private fun route(title: Int, enabled: Boolean?, ready: Boolean, permission: Boolean, declared: Boolean?,
                      reason: Int) = when {
        enabled == false -> Finding(title, R.string.wz_off_at_link)
        enabled == true && ready && f.slot != null && f.choices?.isNotEmpty() == true ->
            Finding(title, R.string.compat_ready, Tone.ok)
        f.saved == Saved.none && declared == false -> Finding(title, R.string.compat_absent, Tone.warn)
        f.saved == Saved.none && declared == true -> Finding(title,
            if (permission) R.string.compat_declared else R.string.compat_needs_permission)
        !permission -> Finding(title, R.string.chip_permission, Tone.warn)
        enabled == null -> Finding(title, R.string.d_not_checked)
        else -> Finding(title, reason, Tone.warn)
    }

    val calls = route(R.string.ar_calls, f.requested?.calls, d.callsReady, f.permissions.calls, f.declared.calls, when {
        f.control == false -> R.string.d_control
        f.evidence.audio == Signal.unavailable -> R.string.d_audio
        else -> R.string.compat_paused
    })
    val texts = route(R.string.ar_texts, f.requested?.sms, d.textsReady, f.permissions.texts, f.declared.texts,
        if (f.textAccess == Signal.unavailable) R.string.d_texts_unavailable else R.string.compat_paused)

    val background = if (f.power.unrestricted) Finding(R.string.wz_battery_background, R.string.wz_battery_background_ok, Tone.ok)
        else Finding(R.string.wz_battery_background, R.string.wz_battery_row_needs, Tone.warn)
    val charger = when {
        !phone.chargeLevels -> Finding(R.string.px_care, R.string.compat_no_controls)
        f.care.care == Care.on -> Finding(R.string.px_care, R.string.compat_levels, Tone.ok)
        f.care.care == Care.off -> Finding(R.string.px_care, R.string.compat_levels_off)
        else -> Finding(R.string.px_care, R.string.compat_no_levels)
    }
    val restart = when {
        !f.recovery.automatic -> Finding(R.string.wz_s_start, R.string.wz_row_off)
        !f.monitoring || f.boot?.fromBoot != true -> Finding(R.string.wz_s_start, R.string.compat_no_boot)
        f.boot.beforeUnlock -> Finding(R.string.wz_s_start, R.string.compat_locked_boot, Tone.ok)
        else -> Finding(R.string.wz_s_start, R.string.compat_boot, Tone.ok)
    }
    val automatic = listOf(root, sim, calls, texts, background, charger, restart)

    /**
     * A voluntary snapshot made only for the preview. Never reuse the detailed support report.
     * Only a catalog label, Android major, architecture and fixed results. No times or counts.
     */
    fun report(res: Resources, outgoing: Speech, incoming: Speech): String = buildString {
        fun words(id: Int) = res.getString(id)
        fun line(title: Int, result: Int) = appendLine("${words(title)} · ${words(result)}")
        fun call(title: Int, observed: TestEvidence.Call, answer: Speech) {
            line(title, when (observed.result) {
                Result.worked -> R.string.compat_flow
                Result.noAnswer -> R.string.wz_no_answer_call
                Result.oneWay -> R.string.wz_one_way
                else -> R.string.compat_unconfirmed
            })
            line(R.string.compat_speech, if (observed.result == Result.worked) answer.words else Speech.unconfirmed.words)
        }
        appendLine(res.getString(R.string.compat_phone, phone.reportName, phone.android.substringBefore('.')))
        val abi = words(if (phone.arm64) R.string.compat_arm64 else R.string.compat_no_arm64)
        appendLine("$abi · ${words(if (phone.reference) R.string.compat_reviewed else R.string.compat_unverified)}")
        appendLine()
        appendLine(words(R.string.compat_now))
        automatic.forEach { line(it.title, it.detail) }
        appendLine()
        appendLine(words(R.string.compat_observed))
        call(R.string.wz_call_out, f.test.callOut, outgoing)
        call(R.string.wz_call_in, f.test.callIn, incoming)
        line(R.string.wz_text_out, when (f.test.textOut.result) {
            Result.worked -> if (f.test.textOut.delivered) R.string.wz_sent_delivered else R.string.wz_sent
            Result.notSent -> R.string.wz_not_sent
            else -> R.string.compat_unconfirmed
        })
        line(R.string.wz_text_in, when (f.test.textIn.result) {
            Result.worked -> R.string.wz_passed
            Result.received -> R.string.compat_received
            Result.notPassed -> R.string.wz_not_passed
            else -> R.string.compat_unconfirmed
        })
    }.trimEnd()
}
