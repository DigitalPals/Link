package io.github.sparkcyf.voicesipagent.privileged.shell

import io.github.sparkcyf.voicesipagent.privileged.CallAccessResult

/**
 * Root-only call access: allow Link Gateway's MANAGE_ONGOING_CALLS app operation and add it to
 * Telecom's call companion list, the two steps the voice guide otherwise has someone type in a
 * private shell. It never changes the default dialer or any other role, and it checks that the
 * dialer is the same afterwards.
 */
internal class CallAccessSetup(private val platform: Platform) {
    interface Platform {
        /** Runs `appops get <packageName> MANAGE_ONGOING_CALLS`. */
        fun readAppOp(packageName: String): ShellEnv.Result
        fun allowAppOp(packageName: String): ShellEnv.Result
        /** Whether [packageName] is in Telecom's call companion list. */
        fun companion(packageName: String): Boolean
        fun addCompanion(packageName: String): ShellEnv.Result
        /** The default dialer's package, "" for none, or null when it can't be read. */
        fun dialer(): String?
    }

    @Synchronized
    fun ensure(packageName: String): CallAccessResult {
        require(packageName.isNotEmpty() && !packageName.startsWith('-')) { "invalid package" }
        val failures = mutableListOf<String>()
        val dialerBefore = platform.dialer()
        if (dialerBefore == packageName) failures += "Link Gateway is the default dialer"
        var appOp = appOpAllowed(platform.readAppOp(packageName))
        var appOpChanged = false
        if (!appOp) {
            val result = platform.allowAppOp(packageName)
            val after = platform.readAppOp(packageName)
            appOp = appOpAllowed(after)
            appOpChanged = appOp
            if (!appOp) failures += "call control: ${describeAppOpFailure(result, after, packageName)}"
        }
        var companion = platform.companion(packageName)
        var companionAdded = false
        if (!companion) {
            val result = platform.addCompanion(packageName)
            companion = platform.companion(packageName)
            companionAdded = companion
            if (!companion) failures += "call companion: ${describeNotApplied(result, packageName)}"
        }
        val dialerAfter = platform.dialer()
        val dialerKept = dialerBefore != null && dialerBefore == dialerAfter && dialerAfter != packageName
        if (dialerBefore == null || dialerAfter == null) failures += "default dialer unreadable"
        else if (dialerBefore != dialerAfter) failures += "default dialer changed during setup"
        return CallAccessResult(appOp, companion, appOpChanged, companionAdded, dialerKept, failures.joinToString("; "))
    }

    private fun appOpAllowed(result: ShellEnv.Result) = result.exit == 0 && CallAccessCommands.appOpAllowedIn(result.out)

    private fun describeAppOpFailure(setResult: ShellEnv.Result, after: ShellEnv.Result, pkg: String): String {
        if (setResult.exit != 0) return describe(setResult, pkg)
        val note = scrub(setResult.out, pkg).let { if (it.isEmpty()) "" else " ($it)" }
        val readback = if (after.exit == 0) {
            "appops get: ${scrub(CallAccessCommands.parseAppOp(after.out).describe(after.out), pkg)}"
        } else {
            "appops get failed: ${describe(after, pkg)}"
        }
        return "appops set exited 0$note but did not stick ($readback)"
    }

    private fun describeNotApplied(result: ShellEnv.Result, pkg: String): String {
        if (result.exit != 0) return describe(result, pkg)
        val note = scrub(result.out, pkg).let { if (it.isEmpty()) "" else " ($it)" }
        return "exited 0$note but did not stick"
    }

    private fun describe(result: ShellEnv.Result, pkg: String): String {
        val text = scrub(result.out, pkg)
        return if (text.isEmpty()) "exit=${result.exit}" else "exit=${result.exit}: $text"
    }

    private fun scrub(output: String, pkg: String): String =
        output.replace(pkg, "<pkg>").replace(Regex("\\s+"), " ").trim().take(160)
}
