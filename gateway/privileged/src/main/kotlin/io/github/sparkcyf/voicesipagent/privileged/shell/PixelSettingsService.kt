package io.github.sparkcyf.voicesipagent.privileged.shell

import android.content.Context
import android.os.Binder
import android.os.Process
import io.github.sparkcyf.voicesipagent.privileged.IPixelSettingsService
import io.github.sparkcyf.voicesipagent.privileged.PixelSettingsField

/**
 * Root-only Binder service backing [PixelSettingsRootService]. Verifies both that the helper runs
 * as UID 0 and that every IPC call originates from the owning Gateway app UID, clears the Binder
 * calling identity before invoking Android services, and exposes only fixed allowlisted operations.
 */
internal class PixelSettingsService internal constructor(
    private val appUid: Int,
    private val engine: PixelSettingsEngine,
    private val myUid: () -> Int = Process::myUid,
    private val callingUid: () -> Int = Binder::getCallingUid,
    private val clearIdentity: () -> Long = Binder::clearCallingIdentity,
    private val restoreIdentity: (Long) -> Unit = Binder::restoreCallingIdentity,
) : IPixelSettingsService.Stub() {
    constructor(context: Context) : this(
        appUid = context.applicationInfo.uid,
        engine = PixelSettingsEngine(
            audio = AndroidAudioControl(context),
            settings = CmdSettingsStore(UserHandleCompat.userId(context.applicationInfo.uid)),
        ),
    )

    override fun getUid(): Int {
        enforceCaller()
        return myUid()
    }

    @Synchronized
    override fun readField(fieldId: Int): Long {
        enforceCaller()
        enforceRoot()
        val field = PixelSettingsField.byId(fieldId) ?: return PixelSettingsField.READ_FAILED
        return asRoot {
            runCatching { engine.read(field)?.toLong() ?: PixelSettingsField.READ_FAILED }
                .getOrDefault(PixelSettingsField.READ_FAILED)
        }
    }

    @Synchronized
    override fun writeField(fieldId: Int, value: Int): Boolean {
        enforceCaller()
        enforceRoot()
        val field = PixelSettingsField.byId(fieldId) ?: return false
        if (!field.isValidWriteValue(value)) return false
        return asRoot {
            runCatching { engine.write(field, value) }.getOrDefault(false)
        }
    }

    private fun enforceCaller() {
        val caller = callingUid()
        if (appUid <= 0 || caller != appUid) throw SecurityException("caller not allowed")
    }

    private fun enforceRoot() {
        if (myUid() != ROOT_UID) throw SecurityException("root service requires uid 0")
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
