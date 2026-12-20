package nl.digitalpals.link.api

import kotlinx.serialization.Serializable

/**
 * GET /v1/app/android (contract 4.9): the Android release published last on
 * the call service, for the in-app updater (nl.digitalpals.link.update).
 */
@Serializable
data class AndroidAppRelease(
    val versionCode: Long,
    val versionName: String,
    val sizeBytes: Long,
    /** SHA-256 of the APK, 64 lowercase hex digits. */
    val sha256: String,
    /** Plain text, may contain newlines, may be empty. */
    val releaseNotes: String = "",
    val publishedAt: String? = null,
    val downloadPath: String = "/v1/app/android/apk",
)
