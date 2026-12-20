package nl.digitalpals.link.gateway.pairing

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings

/**
 * Step 3, Battery. Android's “Unrestricted” is both: battery optimisation off and background use
 * not restricted. Read only: root never changes power settings, and only the owner's tap on
 * Android's own prompt does.
 */
internal data class Power(val optimised: Boolean = false, val restricted: Boolean = false) {
    val unrestricted get() = !optimised && !restricted

    companion object {
        fun read(context: Context): Power {
            val app = context.applicationContext
            val power = app.getSystemService(PowerManager::class.java)
            val activity = app.getSystemService(ActivityManager::class.java)
            return Power(
                optimised = power?.isIgnoringBatteryOptimizations(app.packageName) != true,
                restricted = activity?.isBackgroundRestricted == true,
            )
        }

        /**
         * Android's “Let app always run in background?” prompt. When background use is restricted
         * that prompt can't lift it, so the app's own settings page instead (App battery usage).
         */
        fun prompt(context: Context, power: Power): Intent {
            val app = Uri.fromParts("package", context.packageName, null)
            return if (power.restricted) Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app)
                else Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, app)
        }
    }
}

/**
 * Step 5: whether the SIM asks for its PIN when the Pixel starts. A SIM that does stays locked after a
 * restart until someone types the PIN. Read through the root helper only; never changed.
 */
enum class SimPin { off, on, notChecked }
