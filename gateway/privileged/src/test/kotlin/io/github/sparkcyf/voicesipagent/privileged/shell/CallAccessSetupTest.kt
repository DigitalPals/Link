package io.github.sparkcyf.voicesipagent.privileged.shell

import org.junit.Assert.*
import org.junit.Test

class CallAccessSetupTest {
    private class FakePlatform : CallAccessSetup.Platform {
        var appOp = false
        var appOpReadback: ShellEnv.Result? = null
        var appOpSetResult: ShellEnv.Result? = null
        var companion = false
        var companionSetResult: ShellEnv.Result? = null
        var dialer: String? = "com.example.dialer"
        var appOpSticks = true
        var companionSticks = true
        /** Something else changes the dialer while setup runs. */
        var dialerAfterCompanion: String? = null
        val commands = mutableListOf<String>()

        override fun readAppOp(packageName: String): ShellEnv.Result =
            appOpReadback ?: ShellEnv.Result(0, if (appOp) "MANAGE_ONGOING_CALLS: allow\n" else "MANAGE_ONGOING_CALLS: default\n")

        override fun allowAppOp(packageName: String): ShellEnv.Result {
            commands += "appops set $packageName"
            if (appOpSticks) appOp = true
            return appOpSetResult ?: if (appOpSticks) ShellEnv.Result(0, "") else ShellEnv.Result(1, "Security exception")
        }
        override fun companion(packageName: String) = companion
        override fun addCompanion(packageName: String): ShellEnv.Result {
            commands += "telecom companion $packageName"
            if (companionSticks) companion = true
            dialerAfterCompanion?.let { dialer = it }
            return companionSetResult ?: if (companionSticks) ShellEnv.Result(0, "") else ShellEnv.Result(255, "Unknown command")
        }
        override fun dialer() = dialer
    }

    private val platform = FakePlatform()
    private val setup = CallAccessSetup(platform)

    @Test fun setsUpBothStepsAndKeepsTheDialer() {
        val result = setup.ensure(PKG)
        assertTrue(result.ready)
        assertTrue(result.appOp && result.companion && result.appOpChanged && result.companionAdded && result.dialerKept)
        assertEquals("", result.detail)
        assertEquals(listOf("appops set $PKG", "telecom companion $PKG"), platform.commands)
        assertEquals("com.example.dialer", platform.dialer)
    }

    @Test fun alreadySetUpRunsNothing() {
        platform.appOp = true
        platform.companion = true
        val result = setup.ensure(PKG)
        assertTrue(result.ready)
        assertFalse(result.appOpChanged || result.companionAdded)
        assertTrue(platform.commands.isEmpty())
    }

    @Test fun onlyTheMissingStepRuns() {
        platform.appOp = true
        val result = setup.ensure(PKG)
        assertEquals(listOf("telecom companion $PKG"), platform.commands)
        assertFalse(result.appOpChanged)
        assertTrue(result.companionAdded && result.ready)
    }

    @Test fun failuresAreReportedWithoutPretending() {
        platform.appOpSticks = false
        platform.companionSticks = false
        val result = setup.ensure(PKG)
        assertFalse(result.appOp || result.companion || result.ready)
        assertFalse(result.appOpChanged || result.companionAdded)
        assertTrue(result.dialerKept)
        assertTrue(result.detail.contains("call control: exit=1: Security exception"))
        assertTrue(result.detail.contains("call companion: exit=255: Unknown command"))
    }

    @Test fun silentNonStickReportsObservedReadbackWithoutLeakingPackage() {
        platform.appOpSticks = false
        platform.appOpSetResult = ShellEnv.Result(0, "")
        platform.appOpReadback = ShellEnv.Result(0, "MANAGE_ONGOING_CALLS: default\n")
        val stuckDefault = setup.ensure(PKG)
        assertFalse(stuckDefault.appOp || stuckDefault.appOpChanged || stuckDefault.ready)
        assertTrue(stuckDefault.companion && stuckDefault.companionAdded && stuckDefault.dialerKept)
        assertEquals("call control: appops set exited 0 but did not stick (appops get: default)", stuckDefault.detail)
        assertFalse(stuckDefault.summary().contains(PKG))

        val uidOverride = CallAccessSetup(FakePlatform().apply {
            appOpSticks = false
            appOpSetResult = ShellEnv.Result(0, "")
            appOpReadback = ShellEnv.Result(0, "Uid mode: MANAGE_ONGOING_CALLS: ignore\nMANAGE_ONGOING_CALLS: allow\n")
        }).ensure(PKG)
        assertFalse(uidOverride.appOp || uidOverride.ready)
        assertEquals("call control: appops set exited 0 but did not stick (appops get: uid=ignore, pkg=allow)",
            uidOverride.detail)

        val readbackFailed = CallAccessSetup(FakePlatform().apply {
            appOpSticks = false
            appOpSetResult = ShellEnv.Result(0, "")
            appOpReadback = ShellEnv.Result(-1, "timeout")
        }).ensure(PKG)
        assertEquals("call control: appops set exited 0 but did not stick (appops get failed: exit=-1: timeout)",
            readbackFailed.detail)

        val silentCompanion = CallAccessSetup(FakePlatform().apply {
            appOp = true
            companionSticks = false
            companionSetResult = ShellEnv.Result(0, "")
        }).ensure(PKG)
        assertFalse(silentCompanion.companion || silentCompanion.ready)
        assertEquals("call companion: exited 0 but did not stick", silentCompanion.detail)

        val scrubbed = CallAccessSetup(FakePlatform().apply {
            appOpSticks = false
            appOpSetResult = ShellEnv.Result(1, "No package $PKG")
        }).ensure(PKG)
        assertEquals("call control: exit=1: No package <pkg>", scrubbed.detail)
        assertFalse(scrubbed.summary().contains(PKG))
    }

    @Test fun aDialerChangeOrAnUnreadableDialerIsNeverReportedAsKept() {
        platform.dialerAfterCompanion = "com.example.other"
        val changed = setup.ensure(PKG)
        assertFalse(changed.dialerKept)
        assertFalse(changed.ready)
        assertTrue(changed.detail.contains("default dialer changed"))

        val unreadable = CallAccessSetup(FakePlatform().apply { dialer = null }).ensure(PKG)
        assertFalse(unreadable.dialerKept)
        assertTrue(unreadable.appOp && unreadable.companion)
        assertTrue(unreadable.detail.contains("default dialer unreadable"))

        val gatewayIsDialer = CallAccessSetup(FakePlatform().apply { dialer = PKG }).ensure(PKG)
        assertFalse(gatewayIsDialer.dialerKept)
        assertTrue(gatewayIsDialer.detail.contains("Link Gateway is the default dialer"))
    }

    @Test fun refusesOptionLikePackages() {
        assertThrows(IllegalArgumentException::class.java) { setup.ensure("--user") }
        assertThrows(IllegalArgumentException::class.java) { setup.ensure("") }
        assertTrue(platform.commands.isEmpty())
    }

    @Test fun readsAndroidOutput() {
        assertTrue(CallAccessCommands.appOpAllowedIn("MANAGE_ONGOING_CALLS: allow; time=+1h2m ago\n"))
        assertTrue(CallAccessCommands.appOpAllowedIn("MANAGE_ONGOING_CALLS: allow (running)\n"))
        assertTrue(CallAccessCommands.appOpAllowedIn("Uid mode: MANAGE_ONGOING_CALLS: allow\n"))
        assertTrue(CallAccessCommands.appOpAllowedIn("Uid mode: MANAGE_ONGOING_CALLS: default\nMANAGE_ONGOING_CALLS: allow\n"))
        assertFalse(CallAccessCommands.appOpAllowedIn("Uid mode: MANAGE_ONGOING_CALLS: ignore\nMANAGE_ONGOING_CALLS: allow\n"))
        assertFalse(CallAccessCommands.appOpAllowedIn("MANAGE_ONGOING_CALLS: default\n"))
        assertFalse(CallAccessCommands.appOpAllowedIn("No operations.\nDefault mode: default\n"))
        assertFalse(CallAccessCommands.appOpAllowedIn("No operations.\n"))

        val telecom = "  DefaultCallCompanionApps: (override $PKG, com.example.watch)\n"
        assertEquals(1, CallAccessCommands.companionCountIn(telecom, PKG))
        assertEquals(0, CallAccessCommands.companionCountIn(telecom, "$PKG.debug"))
        assertEquals(0, CallAccessCommands.companionCountIn("  DefaultCallCompanionApps: ()\n", PKG))
        assertEquals(0, CallAccessCommands.companionCountIn("", PKG))

        assertEquals("com.google.android.dialer", CallAccessCommands.firstHolder("com.google.android.dialer\n"))
        assertEquals("com.example.a", CallAccessCommands.firstHolder("com.example.a;com.example.b\n"))
        assertEquals("", CallAccessCommands.firstHolder("\n"))
        assertEquals(0, UserHandleCompat.userId(10_123))
        assertEquals(10, UserHandleCompat.userId(1_010_123))
    }

    private companion object {
        const val PKG = "nl.digitalpals.link.gateway"
    }
}
