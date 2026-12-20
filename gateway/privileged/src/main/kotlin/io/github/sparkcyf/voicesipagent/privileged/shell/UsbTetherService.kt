package io.github.sparkcyf.voicesipagent.privileged.shell

import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import com.topjohnwu.superuser.ipc.RootService
import io.github.sparkcyf.voicesipagent.privileged.IUsbTetherService

/**
 * Root-only Binder service behind [UsbTetherRootService]. Checks that it runs as UID 0 and that every
 * call comes from the Gateway app's own UID, clears the Binder calling identity before it asks Android,
 * and offers only the engine's fixed operations. Never touches the call helper or call audio.
 */
internal class UsbTetherService internal constructor(
    private val appUid: Int,
    private val engine: UsbTetherEngine,
    private val myUid: () -> Int = Process::myUid,
    private val callingUid: () -> Int = Binder::getCallingUid,
    private val clearIdentity: () -> Long = Binder::clearCallingIdentity,
    private val restoreIdentity: (Long) -> Unit = Binder::restoreCallingIdentity,
) : IUsbTetherService.Stub() {
    constructor(context: Context) : this(context.applicationInfo.uid, UsbTetherEngine(usbTetherPlatform(context)))

    override fun getUid(): Int {
        enforceCaller()
        return myUid()
    }

    @Synchronized
    override fun tetherStatus(): Bundle {
        enforce()
        return asRoot { engine.status() }.toBundle()
    }

    @Synchronized
    override fun startUsbTether(): Int {
        enforce()
        return asRoot { engine.start() }
    }

    @Synchronized
    override fun stopUsbTether(): Int {
        enforce()
        return asRoot { engine.stop() }
    }

    @Synchronized
    override fun reboot(): Boolean {
        enforce()
        return asRoot { engine.reboot() }
    }

    private fun enforce() {
        enforceCaller()
        if (myUid() != ROOT_UID) throw SecurityException("root service requires uid 0")
    }

    private fun enforceCaller() {
        val caller = callingUid()
        if (appUid <= 0 || caller != appUid) throw SecurityException("caller not allowed")
    }

    private inline fun <T> asRoot(block: () -> T): T {
        val token = clearIdentity()
        return try {
            block()
        } finally {
            restoreIdentity(token)
        }
    }

    companion object {
        const val ROOT_UID: Int = 0
    }
}

/**
 * Hosts [UsbTetherService] in libsu's root process. Like [PixelSettingsRootService] it is not a
 * manifest component: only this app's own libsu client can bind it, and binding or unbinding it never
 * starts, stops or changes the call helper. libsu ends the root process with the app's.
 */
class UsbTetherRootService : RootService() {
    private var service: UsbTetherService? = null

    override fun onBind(intent: Intent): IBinder = service ?: UsbTetherService(this).also { service = it }

    override fun onDestroy() {
        service = null
    }
}
