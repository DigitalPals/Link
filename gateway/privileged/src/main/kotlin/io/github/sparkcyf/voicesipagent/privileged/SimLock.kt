package io.github.sparkcyf.voicesipagent.privileged

import android.content.Context
import android.telephony.TelephonyManager

/**
 * Whether a SIM asks for its PIN when the Pixel starts: a SIM that does stays locked after a restart
 * until someone types the PIN, so neither calls nor texts come back by themselves. Read only, through
 * Android's own privileged query; never changes the PIN or its setting, never reads the SIM's number.
 */
object SimLock {
    const val OFF = 0
    const val ON = 1
    const val UNKNOWN = -1

    /** In the root helper only. Any failure, or a subscription that isn't valid, is [UNKNOWN]. */
    fun read(context: Context, subscription: Int): Int = from(subscription) {
        val phone = checkNotNull(context.getSystemService(TelephonyManager::class.java)).createForSubscriptionId(subscription)
        // A system API since Android 11 (READ_PRIVILEGED_PHONE_STATE), not in the public SDK.
        TelephonyManager::class.java.getMethod("isIccLockEnabled").invoke(phone) as Boolean
    }

    fun from(subscription: Int, enabled: () -> Boolean): Int {
        if (subscription !in 0 until Int.MAX_VALUE) return UNKNOWN
        return try {
            if (enabled()) ON else OFF
        } catch (_: Throwable) {
            UNKNOWN
        }
    }
}
