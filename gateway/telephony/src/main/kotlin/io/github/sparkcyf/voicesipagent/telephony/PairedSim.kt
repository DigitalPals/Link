package io.github.sparkcyf.voicesipagent.telephony

import android.content.Context
import android.telecom.Call
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import nl.digitalpals.link.gateway.IncomingCalls

/**
 * The paired SIM, set by the app ([CellularEndpoint.paired]) while a confirmed, unchanged pairing exists,
 * whatever the call side does: running, restarting or stopped. An incoming call no endpoint verified (it
 * rang while none ran, was found too late to adopt, or came to a service that took over) is checked
 * against it when it ends, and told through [calls]: only an incoming SIM call on this SIM's account with
 * no emergency number. Fails closed.
 */
class PairedSim(context: Context, val subscription: Int, private val sims: SimSlots, val calls: IncomingCalls) {
    private val telecom: TelecomManager? = context.applicationContext.getSystemService(TelecomManager::class.java)
    private val telephony: TelephonyManager? = context.applicationContext.getSystemService(TelephonyManager::class.java)

    /** Main thread: an incoming SIM call on this SIM's account, from no emergency number. */
    internal fun verifies(call: Call): Boolean = try {
        val details = call.details
        val account = details?.accountHandle
        details != null && details.callDirection == Call.Details.DIRECTION_INCOMING && account != null &&
            ours(account) && simCall(telecom, call) &&
            !emergencyNumber(telephony, details.handle?.schemeSpecificPart.orEmpty())
    } catch (_: Exception) { false }

    /**
     * [account] is this SIM's: the account Android lists for it, or, while Android lists no account for it
     * (no SIM at all for a moment, as in a radio restart, or this one without its account yet), the
     * subscription Telephony gives the call's own account. Never while only other SIMs are listed. Fails
     * closed: an exception is no.
     */
    private fun ours(account: PhoneAccountHandle): Boolean {
        val active = sims.active()
        val listed = active.singleOrNull { it.subId == subscription }
        listed?.account?.let { return it == account }
        if (listed == null && active.isNotEmpty()) return false
        return try {
            telephony?.getSubscriptionId(account) == subscription
        } catch (_: SecurityException) {
            false
        }
    }

    internal companion object {
        /** A SIM call: never a self-managed or external one, and on a SIM subscription's account. */
        fun simCall(telecom: TelecomManager?, call: Call): Boolean {
            val details = call.details
            if (details.hasProperty(Call.Details.PROPERTY_SELF_MANAGED) ||
                details.hasProperty(Call.Details.PROPERTY_IS_EXTERNAL_CALL)) return false
            val account = details.accountHandle ?: return false
            // A managed VoIP ConnectionService can also appear in InCallService. Only SIM accounts count,
            // even if their handle uses the tel scheme.
            return runCatching {
                telecom?.getPhoneAccount(account)?.hasCapabilities(PhoneAccount.CAPABILITY_SIM_SUBSCRIPTION) == true
            }.getOrDefault(false)
        }

        /** Fails closed: a number that can't be checked counts as an emergency number. None is none. */
        fun emergencyNumber(telephony: TelephonyManager?, number: String): Boolean =
            number.isNotEmpty() && try { telephony?.isEmergencyNumber(number) ?: true } catch (_: Exception) { true }
    }
}
