package nl.digitalpals.link.gateway

import nl.digitalpals.link.gateway.contract.SmsDelivery
import nl.digitalpals.link.gateway.contract.SmsSend

/**
 * The wizard's optional test (design 2.8): a real call and a real text each way, ticked off as they
 * happen. Memory only, never saved, reported to Link or logged. If the phone app covers the
 * page during a call we can still finish that check, without watching new calls or texts.
 * Fixed results, durations and counts only: no number, text or call identity.
 */
object TestEvidence {
    enum class Result { waiting, inCall, sent, received, worked, noAnswer, oneWay, notSent, notPassed }

    /** [toLinkMs] and [toPhoneMs]: how long sound flowed each way; [lengthMs] the connected call's length. */
    data class Call(val result: Result = Result.waiting, val toLinkMs: Long = 0, val toPhoneMs: Long = 0, val lengthMs: Long = 0)

    data class Text(val result: Result = Result.waiting, val delivered: Boolean = false)

    data class Checks(
        /** From the Link app through this Pixel to another phone. */
        val callOut: Call = Call(),
        /** From another phone through this Pixel to Link. */
        val callIn: Call = Call(),
        val textOut: Text = Text(),
        val textIn: Text = Text(),
    ) {
        val anyWorked get() = listOf(callOut.result, callIn.result, textOut.result, textIn.result).any { it == Result.worked }
    }

    /** Sound for this long in each direction makes a call count (design 2.8). */
    const val SOUND_MILLIS = 5_000L

    private enum class Watch { closed, visible, covered }
    private var watch = Watch.closed
    private var inCall = false
    private var checks = Checks()

    /** The test page opened: start from nothing. */
    @Synchronized fun watch() {
        watch = Watch.visible
        inCall = false
        checks = Checks()
    }

    /** Android can put its dialer in front of Setup as soon as the bridge starts dialing. */
    @Synchronized fun coverCall(): Boolean {
        if (watch != Watch.visible || !inCall) return false
        watch = Watch.covered
        return true
    }

    @Synchronized fun uncover() {
        if (watch == Watch.covered) watch = Watch.visible
    }

    /** The test page closed: forget everything. */
    @Synchronized fun stop() {
        watch = Watch.closed
        inCall = false
        checks = Checks()
    }

    @Synchronized fun snapshot() = checks

    /** A worked check stays ticked; a later failure never unticks it. */
    private fun keep(old: Result, new: Result) = if (old == Result.worked) old else new

    /** From the bridge at dialing, while connected and once at the end. [outgoing]: Link placed it. */
    @Synchronized internal fun call(outgoing: Boolean, connected: Boolean, toLinkMs: Long, toPhoneMs: Long,
        lengthMs: Long, ended: Boolean) {
        if (watch != Watch.visible && !(watch == Watch.covered && inCall && ended)) return
        inCall = !ended
        val old = if (outgoing) checks.callOut else checks.callIn
        if (old.result == Result.worked) return
        val toLink = toLinkMs >= SOUND_MILLIS
        val toPhone = toPhoneMs >= SOUND_MILLIS
        val result = when {
            !connected -> if (ended) Result.noAnswer else return
            !ended -> Result.inCall
            toLink && toPhone -> Result.worked
            toLink || toPhone -> Result.oneWay
            // Too short to tell: the row shows what it showed before this call.
            else -> if (old.result == Result.inCall) Result.waiting else old.result
        }
        val call = if (result == Result.waiting) Call() else Call(result, toLinkMs, toPhoneMs, lengthMs)
        checks = if (outgoing) checks.copy(callOut = call) else checks.copy(callIn = call)
    }

    /** From the text journal: Android's result for a text Link asked this Pixel to send. */
    @Synchronized internal fun textOut(send: SmsSend, delivery: SmsDelivery) {
        if (watch != Watch.visible) return
        val old = checks.textOut
        val result = when (send) {
            SmsSend.sent -> Result.worked
            SmsSend.failed -> Result.notSent
            SmsSend.uncertain -> return
        }
        checks = checks.copy(textOut = Text(keep(old.result, result), old.delivered || delivery == SmsDelivery.delivered))
    }

    /** A received text was saved for Link ([acknowledged] false), then Link stored it (true). */
    @Synchronized internal fun textIn(acknowledged: Boolean) {
        if (watch != Watch.visible) return
        checks = checks.copy(textIn = Text(keep(checks.textIn.result, if (acknowledged) Result.worked else Result.received)))
    }

    /** A received text this Pixel couldn't save, so it never reached Link. */
    @Synchronized fun textInFailed() {
        if (watch != Watch.visible) return
        checks = checks.copy(textIn = Text(keep(checks.textIn.result, Result.notPassed)))
    }
}
