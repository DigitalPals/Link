// Modified by DigitalPals for Link Gateway, 2026-12-15. See gateway/licenses/THIRD_PARTY_NOTICES.md.
package io.github.sparkcyf.voicesipagent.telephony

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import java.util.concurrent.atomic.AtomicLong

/** One active SIM subscription. [slot] is the logical modem slot ([android.telephony.SubscriptionInfo.getSimSlotIndex]). */
data class SimSlot(val slot: Int, val subId: Int, val carrier: String, val account: PhoneAccountHandle?) {
    override fun toString() = "[SIM]"
}

/** Outbound SIM when a call requests no slot: [SYSTEM], [REFUSE] or a logical slot index (>= 0). */
object DefaultSim {
    /** Android's default SIM for calls; refused when Android asks per call. */
    const val SYSTEM = -1
    const val REFUSE = -2

    fun isValid(value: Int) = value >= REFUSE

    fun id(value: Int) = when (value) {
        SYSTEM -> "system"
        REFUSE -> "refuse"
        else -> value.toString()
    }

    fun of(id: String?): Int? = when (id) {
        "system" -> SYSTEM
        "refuse" -> REFUSE
        else -> id?.toIntOrNull()?.takeIf { it >= 0 }
    }
}

/**
 * Maps logical SIM slots to Telecom phone accounts. Slots are logical modem slots, so two eSIM
 * profiles active on one eUICC (MEP) are distinct slots. Every lookup fails closed (empty/null).
 */
interface SimSlots {
    fun active(): List<SimSlot>

    fun accountFor(slot: Int): PhoneAccountHandle? = active().firstOrNull { it.slot == slot }?.account

    /** The slot of a SIM phone account, or null for other accounts. */
    fun slotOf(account: PhoneAccountHandle?): Int?

    /** The system default calling SIM, or null when the user chooses per call ("ask every time"). */
    fun defaultAccount(): PhoneAccountHandle?
}

/**
 * [SimSlots] from SubscriptionManager/Telecom. Resolving a handle to a slot only needs
 * READ_PHONE_STATE. Outside the dialer role, getPhoneAccount also needs READ_PHONE_NUMBERS
 * to check the SIM capability, even though we never read the account's number.
 *
 * Resolved active [SimSlot] entries (subscriptions joined with Telecom SIM phone accounts) are
 * cached and invalidated from [SubscriptionManager.OnSubscriptionsChangedListener] (plus
 * [refresh] / [REFRESH_MILLIS]) to avoid repeating SubscriptionManager and Telecom Binder IPCs
 * on every call setup and poll evaluation.
 */
class SystemSimSlots internal constructor(
    private val context: Context,
    private val clock: () -> Long,
    private val watchSubscriptions: (SubscriptionManager, onChanged: () -> Unit, onRegistered: (Boolean) -> Unit) -> Unit,
) : SimSlots {
    constructor(context: Context) : this(context, ::safeElapsedRealtime, ::registerSubscriptionListener)

    private enum class ListenerState { UNREGISTERED, PENDING, REGISTERED, UNAVAILABLE }

    private val subs: SubscriptionManager? = context.getSystemService(SubscriptionManager::class.java)
    private val telecom: TelecomManager? = context.getSystemService(TelecomManager::class.java)
    private val telephony: TelephonyManager? = context.getSystemService(TelephonyManager::class.java)
    private val cacheLock = Any()
    private val version = AtomicLong(0L)
    private var cachedSlots: List<SimSlot>? = null
    private var cachedVersion = -1L
    private var fetchedAt = 0L
    private var listenerState = ListenerState.UNREGISTERED

    /** Forces the next [active] lookup to re-read active subscriptions and Telecom accounts from Android. */
    fun refresh() {
        version.incrementAndGet()
    }

    private fun clearCache() {
        version.incrementAndGet()
        synchronized(cacheLock) {
            cachedSlots = null
            cachedVersion = -1L
        }
    }

    private fun canReadAccounts() =
        context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED &&
            context.checkSelfPermission(Manifest.permission.READ_PHONE_NUMBERS) == PackageManager.PERMISSION_GRANTED

    override fun active(): List<SimSlot> {
        if (!canReadAccounts() || telecom == null || subs == null || telephony == null) {
            clearCache()
            return emptyList()
        }
        ensureListener(subs)
        val now = clock()
        val currentVersion = version.get()
        synchronized(cacheLock) {
            val current = cachedSlots
            if (current != null && cachedVersion == currentVersion) {
                // Use the short burst window if Telecom hasn't registered a SIM's PhoneAccount yet,
                // or Android listed no SIM at all: that is usually a moment between two states (a
                // radio restart, the modem coming up), and kept for minutes it refuses every call.
                val resolved = current.isNotEmpty() && current.none { it.account == null }
                val maxAge = if (listenerState == ListenerState.REGISTERED && resolved) REFRESH_MILLIS else FALLBACK_BURST_MILLIS
                if (now - fetchedAt in 0 until maxAge) return current
            }
        }
        val queryVersion = version.get()
        val fresh = try {
            val accounts = telecom.callCapablePhoneAccounts.orEmpty().filter(::isSim)
                .groupBy { telephony.getSubscriptionId(it) }
            subs.activeSubscriptionInfoList.orEmpty().filter { it.simSlotIndex >= 0 }.map {
                SimSlot(
                    it.simSlotIndex,
                    it.subscriptionId,
                    (it.displayName ?: it.carrierName ?: "").toString(),
                    accounts[it.subscriptionId]?.singleOrNull(),
                )
            }.sortedBy { it.slot }
        } catch (_: SecurityException) {
            // Access may be revoked between checking permission and the Binder call.
            clearCache()
            return emptyList()
        }
        synchronized(cacheLock) {
            cachedSlots = fresh
            cachedVersion = queryVersion
            fetchedAt = clock()
        }
        return fresh
    }

    private fun ensureListener(manager: SubscriptionManager) {
        synchronized(cacheLock) {
            if (listenerState != ListenerState.UNREGISTERED) return
            listenerState = ListenerState.PENDING
        }
        watchSubscriptions(manager, { version.incrementAndGet() }) { ok ->
            synchronized(cacheLock) {
                listenerState = if (ok) ListenerState.REGISTERED else ListenerState.UNAVAILABLE
            }
        }
    }

    internal companion object {
        const val REFRESH_MILLIS = 5 * 60_000L
        const val FALLBACK_BURST_MILLIS = 2_000L

        private fun safeElapsedRealtime(): Long =
            try { SystemClock.elapsedRealtime() } catch (_: RuntimeException) { System.nanoTime() / 1_000_000L }

        private fun registerSubscriptionListener(
            subs: SubscriptionManager,
            onChanged: () -> Unit,
            onRegistered: (Boolean) -> Unit,
        ) {
            val register = {
                val ok = try {
                    val listener = object : SubscriptionManager.OnSubscriptionsChangedListener() {
                        override fun onSubscriptionsChanged() = onChanged()
                    }
                    subs.addOnSubscriptionsChangedListener(Runnable::run, listener)
                    true
                } catch (_: SecurityException) {
                    false
                } catch (_: RuntimeException) {
                    false
                }
                onRegistered(ok)
            }
            val hasLooper = try { Looper.myLooper() != null } catch (_: RuntimeException) { false }
            if (hasLooper) {
                register()
                return
            }
            val main = try { Looper.getMainLooper() } catch (_: RuntimeException) { null }
            if (main == null) {
                onRegistered(false)
                return
            }
            try {
                Handler(main).post(register)
            } catch (_: RuntimeException) {
                onRegistered(false)
            }
        }
    }

    override fun slotOf(account: PhoneAccountHandle?): Int? {
        if (account == null || telephony == null ||
            context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) return null
        return try {
            val subId = telephony.getSubscriptionId(account)
            if (subId == SubscriptionManager.INVALID_SUBSCRIPTION_ID) null
            else SubscriptionManager.getSlotIndex(subId).takeIf { it >= 0 }
        } catch (_: SecurityException) {
            null
        }
    }

    override fun defaultAccount(): PhoneAccountHandle? {
        if (!canReadAccounts()) return null
        return try {
            telecom?.getDefaultOutgoingPhoneAccount(PhoneAccount.SCHEME_TEL)?.takeIf(::isSim)
        } catch (_: SecurityException) {
            null
        }
    }

    private fun isSim(handle: PhoneAccountHandle) =
        telecom?.getPhoneAccount(handle)?.hasCapabilities(PhoneAccount.CAPABILITY_SIM_SUBSCRIPTION) == true
}
