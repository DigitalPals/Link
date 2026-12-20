package io.github.sparkcyf.voicesipagent.privileged

import android.os.Bundle

/** What [IPrivilegedService.setUpCallAccess] found and changed. Package names stay out of it. */
data class CallAccessResult(
    /** MANAGE_ONGOING_CALLS is allowed for Link Gateway. */
    val appOp: Boolean,
    /** Link Gateway is in Telecom's call companion list. */
    val companion: Boolean,
    val appOpChanged: Boolean,
    val companionAdded: Boolean,
    /** The default dialer was readable and the same before and after, and isn't Link Gateway. */
    val dialerKept: Boolean,
    val detail: String = "",
) {
    val ready get() = appOp && companion && dialerKept

    fun toBundle() = Bundle().apply {
        putBoolean(APP_OP, appOp)
        putBoolean(COMPANION, companion)
        putBoolean(APP_OP_CHANGED, appOpChanged)
        putBoolean(COMPANION_ADDED, companionAdded)
        putBoolean(DIALER_KEPT, dialerKept)
        putString(DETAIL, detail)
    }

    /** One line for logs and the on-device probe. */
    fun summary() = "appOp=$appOp companion=$companion appOpChanged=$appOpChanged " +
        "companionAdded=$companionAdded dialerKept=$dialerKept" + if (detail.isEmpty()) "" else " detail=[$detail]"

    companion object {
        private const val APP_OP = "app_op"
        private const val COMPANION = "companion"
        private const val APP_OP_CHANGED = "app_op_changed"
        private const val COMPANION_ADDED = "companion_added"
        private const val DIALER_KEPT = "dialer_kept"
        private const val DETAIL = "detail"

        fun fromBundle(bundle: Bundle) = CallAccessResult(bundle.getBoolean(APP_OP), bundle.getBoolean(COMPANION),
            bundle.getBoolean(APP_OP_CHANGED), bundle.getBoolean(COMPANION_ADDED), bundle.getBoolean(DIALER_KEPT),
            bundle.getString(DETAIL).orEmpty())
    }
}
