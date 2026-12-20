package nl.digitalpals.link.gateway.pairing

import android.app.Application
import android.content.Context
import nl.digitalpals.link.gateway.CommandMark
import nl.digitalpals.link.gateway.DiagnosticLog
import nl.digitalpals.link.gateway.UpdatePhase
import nl.digitalpals.link.gateway.UpdateProblem
import nl.digitalpals.link.gateway.contract.CommandOutcome
import nl.digitalpals.link.gateway.contract.Release
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Remote control's memory on the Pixel, and the fixed words it sends Link. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RemoteTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()

    @After fun forget() = DiagnosticLog.clear()

    /** Device-protected, so a restart before the first unlock still knows the last command. */
    @Test fun theLastCommandOutlivesTheProcess() {
        val marks = AndroidCommandMarks(app)
        assertNull(marks.read())
        for (mark in listOf(CommandMark("0f1e2d3c4b5a6978", null), CommandMark("0f1e2d3c4b5a6978", CommandOutcome.done),
            CommandMark("1a2b3c4d5e6f7081", CommandOutcome.no_root, reported = true))) {
            marks.write(mark)
            assertEquals(mark, AndroidCommandMarks(app).read())
        }
        assertTrue(app.createDeviceProtectedStorageContext().getSharedPreferences("command", Context.MODE_PRIVATE).contains("id"))
        // Anything else saved there reads as nothing, or as no outcome.
        val prefs = Device.prefs(app, "command")
        prefs.edit().putString("outcome", "exploded").commit()
        assertEquals(CommandMark("1a2b3c4d5e6f7081", null, reported = true), marks.read())
        prefs.edit().putString("id", "not an id").commit()
        assertNull(marks.read())
    }

    @Test fun updatePhasesAreFixedWords() {
        val release = Release(17, "0.15.0", 300_000, "a".repeat(64))
        val lines = listOf(UpdatePhase.Idle, UpdatePhase.Downloading(release, 12_345),
            UpdatePhase.Failed(release, UpdateProblem.signer)).map(Updates::line)
        assertEquals(listOf("update idle", "update downloading", "update failed problem=signer"), lines)
    }
}
