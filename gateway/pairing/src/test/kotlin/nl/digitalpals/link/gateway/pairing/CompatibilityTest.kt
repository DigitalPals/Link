package nl.digitalpals.link.gateway.pairing

import android.content.pm.PackageManager
import nl.digitalpals.link.gateway.RecoveryOptions
import nl.digitalpals.link.gateway.TestEvidence
import nl.digitalpals.link.gateway.TestEvidence.Result
import nl.digitalpals.link.gateway.contract.Care
import nl.digitalpals.link.gateway.contract.Routes
import nl.digitalpals.link.gateway.contract.Selection
import nl.digitalpals.link.gateway.contract.Signal
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CompatibilityTest {
    private val res get() = RuntimeEnvironment.getApplication().resources
    private fun check(f: Facts) = Compatibility(Dashboard(f, res))
    private fun report(f: Facts, out: Speech = Speech.unconfirmed, incoming: Speech = Speech.unconfirmed) =
        check(f).report(res, out, incoming)

    @Test fun beforePairingReadTheTwoAndroidDeclarationsWithoutClaimingReadiness() {
        val pm = RuntimeEnvironment.getApplication().packageManager
        for (calling in listOf(true, false)) {
            shadowOf(pm).setSystemFeature(PackageManager.FEATURE_TELEPHONY_CALLING, calling)
            shadowOf(pm).setSystemFeature(PackageManager.FEATURE_TELEPHONY_MESSAGING, !calling)
            val features = DeclaredRoutes.read(pm)
            val c = check(Fixtures.setup(phone = false).copy(declared = features))
            assertEquals(if (calling) R.string.compat_needs_permission else R.string.compat_absent, c.calls.detail)
            assertEquals(if (calling) R.string.compat_absent else R.string.compat_needs_permission, c.texts.detail)
            assertFalse(c.calls.tone == Tone.ok || c.texts.tone == Tone.ok)
            assertEquals(Tone.ok, check(Fixtures.paired().copy(declared = features)).texts.tone)
        }
    }

    @Test fun simAndRootMustBeObservedHere() {
        val early = Fixtures.setup()
        assertEquals(R.string.compat_sim_seen, check(early).sim.detail)
        assertEquals(R.string.d_phone, check(Fixtures.setup(phone = false)).sim.detail)
        assertEquals(R.string.px_sim_missing, check(early.copy(choices = emptyList())).sim.detail)
        for (helper in Helper.entries) {
            assertEquals(helper.name, helper == Helper.rootRunning, check(early.copy(helper = helper)).root.tone == Tone.ok)
        }
        assertEquals(R.string.compat_root_possible, check(early.copy(rootOffered = true)).root.detail)
        val ready = Fixtures.paired()
        for (selection in Selection.entries) {
            val result = check(ready.copy(evidence = ready.evidence.copy(selection = selection)))
            assertEquals(selection == Selection.matched, result.sim.tone == Tone.ok)
            assertEquals(selection == Selection.matched, result.calls.tone == Tone.ok)
            assertEquals(selection == Selection.matched, result.texts.tone == Tone.ok)
        }
        assertEquals(R.string.d_no_service_plain,
            check(ready.copy(evidence = ready.evidence.copy(network = Signal.unavailable))).sim.detail)
        assertFalse(check(ready.copy(slot = null)).calls.tone == Tone.ok)
    }

    @Test fun readinessIsIndependentOfTheProfileAndNeverPassesLiveChecks() {
        val f = Fixtures.paired().copy(phone = Fixtures.candidate, helper = Helper.rootRunning)
        val ready = check(f)
        assertEquals(Tone.ok, ready.calls.tone)
        assertEquals(Tone.ok, ready.texts.tone)
        assertEquals(R.string.compat_no_controls, ready.charger.detail)
        assertFalse(report(f).contains("Audio data both ways"))
        assertFalse(report(f, Speech.clear).contains("Speech heard by both people · Yes"))
        val noAudio = check(f.copy(evidence = f.evidence.copy(audio = Signal.unavailable)))
        assertEquals(Tone.warn, noAudio.calls.tone)
        assertEquals(R.string.d_audio, noAudio.calls.detail)
        assertEquals(Tone.ok, noAudio.texts.tone)
        val noTexts = check(f.copy(permissions = Fixtures.all.copy(texts = false)))
        assertEquals(Tone.ok, noTexts.calls.tone)
        assertEquals(Tone.warn, noTexts.texts.tone)
        assertEquals(R.string.wz_off_at_link, check(f.copy(requested = Routes(false, true))).calls.detail)
        assertEquals(R.string.d_not_checked, check(f.copy(requested = null)).texts.detail)
        val onlyTexts = check(f.copy(helper = Helper.rootFailed, choice = CallsChoice.textsOnly))
        assertEquals(Tone.err, onlyTexts.root.tone)
        assertEquals(Tone.ok, onlyTexts.texts.tone)
    }

    @Test fun automaticStartAndBatterySettingsAreSeparateFromAnObservedBootAndReadBack() {
        val f = Fixtures.paired().copy(recovery = RecoveryOptions(automatic = true), monitoring = true)
        assertEquals(R.string.compat_no_boot, check(f).restart.detail)
        for (trigger in BootLog.Trigger.entries) {
            val start = BootLog.Start(trigger, Fixtures.wall, beforeUnlock = true)
            val actualBoot = trigger == BootLog.Trigger.locked_boot || trigger == BootLog.Trigger.boot
            assertEquals(trigger.name, actualBoot, check(f.copy(boot = start)).restart.tone == Tone.ok)
            assertEquals(trigger.name, actualBoot, check(f.copy(boot = start.copy(beforeUnlock = false))).restart.detail == R.string.compat_boot)
            assertEquals(R.string.compat_no_boot, check(f.copy(boot = start, monitoring = false)).restart.detail)
        }
        assertEquals(R.string.compat_no_levels, check(f).charger.detail)
        assertEquals(R.string.compat_levels_off, check(f.copy(care = CareState(Care.off))).charger.detail)
        val limited = check(f.copy(care = CareState(Care.on, 75), power = Power(restricted = true)))
        assertEquals(Tone.warn, limited.background.tone)
        assertEquals(R.string.compat_levels, limited.charger.detail)
    }

    @Test fun reportContainsOnlyCatalogFieldsAndFixedOutcomesAndNoFreeTextOrTiming() {
        val f = Fixtures.paired().copy(
            phone = PhoneProfile.identify("other", "private", "owner-555-5555", "16.2-private", 36, listOf("arm64-v8a")),
            version = Fixtures.NUMBER, comparison = Fixtures.CODE,
            test = TestEvidence.Checks(
                callOut = TestEvidence.Call(Result.worked, 90123, 87234, 91876),
                callIn = TestEvidence.Call(Result.oneWay, 77456, 0, 78456),
                textOut = TestEvidence.Text(Result.worked), textIn = TestEvidence.Text(Result.received)))
        val out = report(f, Speech.problem, Speech.clear)
        assertEquals("""
            Other · Android 16
            ARM64 · Unverified profile

            Automatic checks
            Root · Shizuku running · root unverified
            SIM · Selected SIM in service
            Calls · Ready to try
            Texts · Ready to try
            Background use · Allowed
            Battery care · Charge limits disabled on this phone
            Start by itself · Off

            Live checks
            Call out · Audio data both ways
            Speech heard by both people · No
            Call in · Audio data one way only
            Speech heard by both people · Unconfirmed
            Text out · Sent
            Text in · Received here · waiting for Link
        """.trimIndent(), out)
        for (secret in listOf(Fixtures.NUMBER, Fixtures.ADDRESS, Fixtures.CODE, Fixtures.INVITATION,
            Fixtures.MESSAGE, Fixtures.SUBSCRIPTION.toString(), "owner", "private", "555", "90123", "87234", "91876",
            "16.2", "delivered", "21:04")) assertFalse(secret, out.contains(secret))
        val received = report(f.copy(test = TestEvidence.Checks(
            textOut = TestEvidence.Text(Result.worked, delivered = true), textIn = TestEvidence.Text(Result.worked))))
        assertTrue(received.contains("Text out · Sent and delivered\nText in · Passed to Link"))
        val failed = report(f.copy(test = TestEvidence.Checks(
            textOut = TestEvidence.Text(Result.notSent), textIn = TestEvidence.Text(Result.notPassed))))
        assertTrue(failed.contains("not sent") && failed.contains("not passed to Link"))
    }
}
