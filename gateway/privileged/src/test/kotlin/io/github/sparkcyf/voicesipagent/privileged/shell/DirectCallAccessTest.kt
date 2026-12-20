package io.github.sparkcyf.voicesipagent.privileged.shell

import android.app.AppOpsManager
import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DirectCallAccessTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val uid = 10_234
    private val pkg = "nl.digitalpals.link.gateway"

    @Test fun appOpDirectUsesAppOpsManagerWithoutShellFallback() {
        val appOps = checkNotNull(app.getSystemService(AppOpsManager::class.java))
        var fallbacks = 0
        val fallback: (String) -> Boolean = { fallbacks++; true }

        shadowOf(appOps).setMode(CallAccessCommands.OPSTR_MANAGE_ONGOING_CALLS, uid, pkg, AppOpsManager.MODE_ALLOWED)
        assertTrue(CallAccessCommands.appOpAllowed(app, uid, pkg, fallback))
        assertEquals(0, fallbacks)

        for (denied in listOf(
            AppOpsManager.MODE_IGNORED,
            AppOpsManager.MODE_ERRORED,
            AppOpsManager.MODE_DEFAULT,
            AppOpsManager.MODE_FOREGROUND,
        )) {
            shadowOf(appOps).setMode(CallAccessCommands.OPSTR_MANAGE_ONGOING_CALLS, uid, pkg, denied)
            assertFalse("mode $denied should not allow", CallAccessCommands.appOpAllowed(app, uid, pkg, fallback))
            assertEquals(0, fallbacks)
        }

        // Pre-API 31 falls back to shell cleanly.
        assertNull(CallAccessCommands.appOpAllowedDirect(app, uid, pkg, sdkInt = 30))
    }

    @Test fun companionCountReadsDumpsysTelecomOnce() {
        var runs = 0
        fun dumpsys(result: ShellEnv.Result): () -> ShellEnv.Result = { runs++; result }

        val telecom = "mCallsManager:\n  DefaultCallCompanionApps: (override $pkg, com.example.watch)\nend\n"
        assertEquals(1, CallAccessCommands.companionCount(pkg, dumpsys(ShellEnv.Result(0, telecom))))
        assertEquals(1, runs)

        // No override line, a failed dumpsys and a timed-out one all read as not overridden.
        assertEquals(0, CallAccessCommands.companionCount(pkg, dumpsys(ShellEnv.Result(0, "no companion section\n"))))
        assertEquals(0, CallAccessCommands.companionCount(pkg, dumpsys(ShellEnv.Result(1, telecom))))
        assertEquals(0, CallAccessCommands.companionCount(pkg, dumpsys(ShellEnv.Result(-1, "timeout"))))
        assertEquals(4, runs)
    }
}
