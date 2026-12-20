package nl.digitalpals.link.gateway.pairing

import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.TimeZone
import nl.digitalpals.link.gateway.Readiness
import nl.digitalpals.link.gateway.Saved
import nl.digitalpals.link.gateway.State
import nl.digitalpals.link.gateway.UpdatePhase
import nl.digitalpals.link.gateway.UpdateState
import nl.digitalpals.link.gateway.contract.Release
import nl.digitalpals.link.gateway.contract.ProtectedTexts
import nl.digitalpals.link.gateway.contract.Routes
import nl.digitalpals.link.gateway.contract.Selection
import nl.digitalpals.link.gateway.contract.Signal

/** Made-up values only. None of them may ever reach a screen, notice or report. */
internal object Fixtures {
    const val SUBSCRIPTION = 93481
    const val NUMBER = "+31612345678"
    const val MESSAGE = "made-up text for the privacy test"
    const val ADDRESS = "192.168.10.2"
    const val INVITATION = "lgi1.made-up-invitation-for-tests"
    const val CODE = "3f9a0c1e77b2d4e8"
    /** A made-up Whombat over USB code, as this Pixel shows it. */
    const val WHOMBAT_CODE = "5be1 07c2 9d44 a8f3 1e6b c590 72da 0f38"
    val zone: ZoneId = ZoneId.of("Europe/Amsterdam")
    /** 2026-12-12 21:04 on this Pixel's clock. */
    val wall = ZonedDateTime.of(2026, 12, 12, 21, 4, 0, 0, zone).toInstant().toEpochMilli()
    const val ELAPSED = 50_000_000L

    fun clock() = TimeZone.getDefault().also { TimeZone.setDefault(TimeZone.getTimeZone(zone)) }

    private fun token(value: Int) = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { value.toByte() })

    /** A confirmed pairing with made-up values. */
    fun pairing(pending: Boolean = false, changed: Boolean = false) =
        nl.digitalpals.link.gateway.Pairing(ADDRESS, 8443, token(1), nl.digitalpals.link.gateway.contract.Claim(token(2), token(3)),
            7, pending, changed)

    /** The same pairing as a record saved for the retired supervised trial, with its mark. */
    fun trialPairing(): nl.digitalpals.link.gateway.Pairing {
        val json = kotlinx.serialization.json.Json.encodeToString(pairing())
        return kotlinx.serialization.json.Json.decodeFromString(json.dropLast(1) + ",\"supervised\":true}")
    }

    val reference = PhoneProfile.identify("Google", "google", "Pixel 9 Pro XL", "17", 37, listOf("arm64-v8a"))
    val upgradedPixel = PhoneProfile.identify("Google", "google", "Pixel 9 Pro XL", "18", 38, listOf("arm64-v8a"))
    val candidate = PhoneProfile.identify("samsung", "samsung", "SM-S928B", "16", 36, listOf("arm64-v8a"))

    val ready = Readiness(Selection.matched, Signal.ready, Signal.ready, Signal.ready, Signal.ready, ProtectedTexts.unknown)
    val all = Permissions(phone = true, calls = true, texts = true, notifications = true)
    val both = Routes(calls = true, sms = true)

    fun paired(requested: Routes = both, eligible: Routes = requested) = Facts(
        state = State.paired,
        saved = Saved.paired,
        evidence = ready,
        requested = requested,
        eligible = eligible,
        permissions = all,
        wifi = Wifi.connected,
        choices = listOf(Choice(SUBSCRIPTION, 0)),
        slot = 1,
        textAccess = Signal.ready,
        helper = Helper.running,
        control = true,
        reported = wall,
        nextCheck = 10_000,
        text = TextLog(lastExchanged = ELAPSED - 2_000),
        waiting = false,
        elapsed = ELAPSED,
        now = wall,
        version = "0.5.0 (5)",
        phone = reference,
        spamLabels = SpamAccess.on,
    )

    /** A made-up Gateway build on Link (gateway/contract/fixtures/release.json). */
    val release = Release(16, "0.12.0", 31_457_280, "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f")

    /** The updater after a check at 21:00 that reached Link. */
    fun updates(phase: UpdatePhase = UpdatePhase.Idle) =
        UpdateState("0.11.0", 15, checkedMs = wall - 4 * 60_000, reached = true, phase = phase)

    /** Link unreachable since 20:51, the next try in 40 s. */
    fun offline() = paired().copy(state = State.retry, eligible = Routes.OFF, reported = wall - 13 * 60_000,
        nextCheck = 40_000)

    fun setup(phone: Boolean = true, wifi: Wifi = Wifi.connected, choices: List<Choice> = listOf(Choice(SUBSCRIPTION, 0))) = Facts(
        state = State.empty,
        saved = Saved.none,
        permissions = Permissions(phone = phone),
        wifi = wifi,
        choices = if (phone) choices else null,
        helper = Helper.notRunning,
        elapsed = ELAPSED,
        now = wall,
        version = "0.5.0 (5)",
        phone = reference,
    )
}
