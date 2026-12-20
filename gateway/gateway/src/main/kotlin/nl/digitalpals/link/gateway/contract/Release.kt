package nl.digitalpals.link.gateway.contract

import kotlinx.serialization.Serializable

/** Gateway updates (contract README, "Updates"): the published release and its APK. */
const val RELEASE_PATH = "/gateway/v1/release"
const val RELEASE_APK_PATH = "/gateway/v1/release/apk"
const val APK_CONTENT_TYPE = "application/vnd.android.package-archive"
/** The largest APK Link publishes. */
const val MAX_APK_BYTES = 200L shl 20
/** Android's highest versionCode. */
const val MAX_VERSION_CODE = 2_100_000_000L

/** A SHA-256 as 64 lowercase hex digits, as Link writes it. */
fun sha256Hex(value: String) = value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }

/**
 * Link's published Gateway build. Nothing in it is secret. Gateway installs it only when
 * [versionCode] is above its own and the download has exactly [sizeBytes] bytes and this
 * [sha256], its own package, this version and its own signer.
 */
@Serializable
data class Release(val versionCode: Long, val versionName: String, val sizeBytes: Long, val sha256: String) : Message {
    init {
        require(versionCode in 1..MAX_VERSION_CODE && gatewayVersion(versionName) == versionName)
        require(sizeBytes in 1..MAX_APK_BYTES && sha256Hex(sha256))
    }
}

/** The download's body: the pairing's binding and the release this Pixel checked. Link answers 409 for another. */
@Serializable
class Download(val binding: String, val sha256: String) : Message {
    init { require(token(binding) && sha256Hex(sha256)) }
}
