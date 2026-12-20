package io.github.sparkcyf.voicesipagent.privileged.shell

import android.content.Intent
import android.os.IBinder
import com.topjohnwu.superuser.ipc.RootService

/**
 * Hosts the same [PrivilegedService] as the Shizuku helper, in a root process that libsu starts
 * with su and app_process. It is not a manifest component: only this app's own libsu client can
 * bind it, and libsu stops the process when the app process dies or the APK is replaced.
 */
class RootHelperService : RootService() {
    private var helper: PrivilegedService? = null

    override fun onBind(intent: Intent): IBinder = helper ?: PrivilegedService(this).also { helper = it }

    override fun onDestroy() {
        // Unbinding is a local call here, so the helper's own caller check passes.
        runCatching { helper?.closeCallAudio() }
        helper = null
    }
}
