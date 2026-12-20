package nl.digitalpals.link.ui

import android.app.Activity
import android.app.KeyguardManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The live view and the lock screen (contract 4.16; what is said is private). The view shows over
 * the lock screen only when the ring this phone just sent to the assistant opened it, as that ring
 * showed there, and only for that intent: a later one (Home's bar, a notification) never inherits
 * it. While the phone is locked, [locked] is true and the view shows who and where, never what is
 * said, until the person unlocks ([unlock] asks the system for the PIN or fingerprint).
 */
class LiveLockGate(private val activity: Activity) {
    private val keyguard: KeyguardManager? = activity.getSystemService(KeyguardManager::class.java)
    private val _locked = MutableStateFlow(keyguardLocked())
    val locked: StateFlow<Boolean> = _locked

    /** A new intent: over the lock screen only when [fromRing], never left over from an earlier one. */
    fun take(fromRing: Boolean) {
        activity.setShowWhenLocked(fromRing)
        refresh()
    }

    /** Checks the lock again: back in front, or focus back after the system's unlock screen. */
    fun refresh() {
        _locked.value = keyguardLocked()
    }

    /** Asks the system to unlock; what is said shows once it has. */
    fun unlock() {
        val k = keyguard ?: return refresh()
        k.requestDismissKeyguard(
            activity,
            object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() = refresh()
                override fun onDismissCancelled() = refresh()
                override fun onDismissError() = refresh()
            },
        )
    }

    private fun keyguardLocked(): Boolean = keyguard?.isKeyguardLocked == true
}
