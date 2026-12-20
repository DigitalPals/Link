package io.github.sparkcyf.voicesipagent.privileged.shell

import android.app.AppOpsManager
import android.content.Context
import android.os.Build

/** Reads call access via direct Binder queries with fixed shell commands as fallback. The parsers are separate so tests can feed them output. */
internal object CallAccessCommands {
    internal const val OPSTR_MANAGE_ONGOING_CALLS = "android:manage_ongoing_calls"
    private const val COMPANION_KEY = "DefaultCallCompanionApps"
    private val APP_OP_LINE = Regex("^(Uid mode:\\s*)?MANAGE_ONGOING_CALLS:\\s*([A-Za-z0-9_]+)(?:[;(\\s].*)?$")
    private val DEFAULT_MODE_LINE = Regex("^Default mode:\\s*([A-Za-z0-9_]+)\\s*$")

    /** Effective MANAGE_ONGOING_CALLS state from `appops get`. A non-default UID mode overrides package mode. */
    internal data class AppOpState(
        val uidMode: String?,
        val packageMode: String?,
        val defaultMode: String? = null,
    ) {
        val effectiveMode: String?
            get() = uidMode?.takeIf { it != "default" } ?: packageMode

        val allowed: Boolean get() = effectiveMode == "allow"

        fun describe(rawOutput: String = ""): String = when {
            uidMode != null && packageMode != null -> "uid=$uidMode, pkg=$packageMode"
            uidMode != null -> "uid=$uidMode"
            packageMode != null -> packageMode
            defaultMode != null -> "no operations (default=$defaultMode)"
            rawOutput.contains("No operations.") -> "no operations"
            else -> rawOutput.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: "empty output"
        }
    }

    fun readAppOp(pkg: String) = ShellEnv.run("appops", "get", pkg, "MANAGE_ONGOING_CALLS", timeoutSec = 2)

    fun appOpAllowed(pkg: String) = readAppOp(pkg).let { it.exit == 0 && appOpAllowedIn(it.out) }

    /**
     * Queries `MANAGE_ONGOING_CALLS` directly through [AppOpsManager] over Binder without forking
     * `appops`, falling back to [appOpAllowed] if Binder lookup is unavailable or fails.
     */
    fun appOpAllowed(
        context: Context,
        uid: Int,
        pkg: String,
        fallback: (String) -> Boolean = ::appOpAllowed,
    ): Boolean = appOpAllowedDirect(context, uid, pkg) ?: fallback(pkg)

    @Suppress("DEPRECATION") // unsafeCheckOpRawNoThrow works across API 31-37; checkOpRawNoThrow was deprecated on 29-35.
    internal fun appOpAllowedDirect(
        context: Context,
        uid: Int,
        pkg: String,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): Boolean? {
        if (sdkInt < 31) return null
        return try {
            val appOps = context.getSystemService(AppOpsManager::class.java) ?: return null
            when (appOps.unsafeCheckOpRawNoThrow(OPSTR_MANAGE_ONGOING_CALLS, uid, pkg)) {
                AppOpsManager.MODE_ALLOWED -> true
                AppOpsManager.MODE_IGNORED,
                AppOpsManager.MODE_ERRORED,
                AppOpsManager.MODE_DEFAULT,
                AppOpsManager.MODE_FOREGROUND -> false
                else -> null
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun parseAppOp(output: String): AppOpState {
        var uidMode: String? = null
        var packageMode: String? = null
        var defaultMode: String? = null
        for (raw in output.lineSequence()) {
            val line = raw.trim()
            val op = APP_OP_LINE.matchEntire(line)
            if (op != null) {
                if (op.groupValues[1].isNotEmpty()) uidMode = op.groupValues[2]
                else packageMode = op.groupValues[2]
                continue
            }
            DEFAULT_MODE_LINE.matchEntire(line)?.let { defaultMode = it.groupValues[1] }
        }
        return AppOpState(uidMode, packageMode, defaultMode)
    }

    fun appOpAllowedIn(output: String) = parseAppOp(output).allowed

    /**
     * How many times [pkg] appears in Telecom's companion override list, read from `dumpsys telecom`
     * (about 0.15 s on the Pixel). Not by dumping Telecom's Binder inside this process, as 0.13.3 to
     * 0.14.2 did: on the Pixel that dump never returned, so every check waited out its 2 s timeout
     * and left a thread behind, until the helper ran out of threads and crashed.
     */
    fun companionCount(
        pkg: String,
        dumpsys: () -> ShellEnv.Result = { ShellEnv.run("dumpsys", "telecom", timeoutSec = 2) },
    ): Int {
        val result = dumpsys()
        return if (result.exit != 0) 0 else companionCountIn(result.out, pkg)
    }

    fun companionCountIn(output: String, pkg: String): Int {
        // Printed as "DefaultCallCompanionApps: (override <pkg>, <pkg>, ...)".
        val line = output.lineSequence().firstOrNull { it.contains(COMPANION_KEY) } ?: return 0
        return Regex("[\\s(,]${Regex.escape(pkg)}(?=[,)\\s])").findAll(line).count()
    }

    /** `cmd role get-role-holders` prints the holders joined by semicolons; "" when there is none. */
    fun firstHolder(output: String): String =
        output.trim().split(';', '\n').map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
}

internal object UserHandleCompat {
    /** Android's UserHandle.getUserId: each user has a range of 100000 UIDs. */
    fun userId(uid: Int) = uid / 100_000
}
