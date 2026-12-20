package io.github.sparkcyf.voicesipagent.privileged.shell

import android.content.Intent
import android.os.IBinder
import com.topjohnwu.superuser.ipc.RootService

/**
 * Lightweight root-only service hosted inside libsu's shared root process for Pixel device
 * settings. Completely separate from [RootHelperService]: binding or unbinding this service
 * never binds, starts, stops, or alters the call helper or call audio. When Calls is on, libsu
 * hosts this alongside [RootHelperService] in the same root process; when Calls is off, libsu
 * starts the root process for the batch and exits it once this service unbinds.
 */
class PixelSettingsRootService : RootService() {
    private var service: PixelSettingsService? = null

    override fun onBind(intent: Intent): IBinder =
        service ?: PixelSettingsService(this).also { service = it }

    override fun onDestroy() {
        service = null
    }
}
