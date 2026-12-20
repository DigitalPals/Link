package nl.digitalpals.link.api

import kotlinx.serialization.Serializable

/*
 * The phones (contract 4.13, docs/server-settings.md section B): list, rename, disable or
 * enable, remove, and a code to add one. Never a SIP username, token or key. Platforms
 * stay strings, so a newer server's value never breaks decoding.
 */

/** One enrolled phone in GET /v1/devices: the Status phone row plus its id, whether it is enabled and when it enrolled. */
@Serializable
data class PhoneView(
    val deviceId: String,
    val name: String,
    /** android or ios. */
    val platform: String,
    val enabled: Boolean,
    val appVersion: String,
    /** Link can ring it; false while disabled. */
    val pushReady: Boolean,
    /** The phone asking: the app offers no disable or remove for it. */
    val thisDevice: Boolean,
    val createdAt: String,
    val lastSeenAt: String? = null,
)

/** GET /v1/devices: every enrolled phone, enabled or disabled, oldest first. */
@Serializable
data class DevicesResponse(val devices: List<PhoneView>)

/** PATCH /v1/devices/{id}: a new name, enabled or disabled; only the fields set are sent. */
@Serializable
data class UpdateDeviceRequest(
    val name: String? = null,
    val enabled: Boolean? = null,
)

/** POST /v1/enrollment-codes: the suggested name of the phone to add. Home LAN only. */
@Serializable
data class AppEnrollmentCodeRequest(val deviceName: String)

/**
 * The one-time code to add a phone: [code] to type, [enrollUri] for the QR code, until
 * [expiresAt] (10 minutes). A secret: shown once, never stored or logged.
 */
@Serializable
data class EnrollmentCodeResponse(
    val code: String,
    val enrollUri: String,
    val expiresAt: String,
) {
    override fun toString() = "EnrollmentCodeResponse(expiresAt=$expiresAt)"
}
