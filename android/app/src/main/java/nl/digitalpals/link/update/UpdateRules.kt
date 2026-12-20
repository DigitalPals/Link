package nl.digitalpals.link.update

import java.io.File
import java.security.MessageDigest
import nl.digitalpals.link.api.AndroidAppRelease
import nl.digitalpals.link.domain.CallPhase
import nl.digitalpals.link.domain.CallUi

/** The updater's rules, free of Android so they are unit tested (docs/android-app.md, "Updates"). */
object UpdateRules {
    /** Checks while the app runs: at most every 6 hours. */
    const val CHECK_INTERVAL_MS = 6 * 60 * 60 * 1000L

    /** A new process checks unless it checked this recently (a crash loop or quick restarts). */
    const val START_GAP_MS = 15 * 60 * 1000L

    /** An update is available when the published version code is higher than the installed one. */
    fun isNewer(release: AndroidAppRelease?, installedCode: Long): Boolean =
        release != null && release.versionCode > installedCode

    /** A check is due when there was none, [gapMs] have passed, or the clock went back. */
    fun checkDue(lastCheckMs: Long?, nowMs: Long, gapMs: Long = CHECK_INTERVAL_MS): Boolean =
        lastCheckMs == null || nowMs < lastCheckMs || nowMs - lastCheckMs >= gapMs

    /** Any call the call manager holds: ringing, connecting or connected. */
    fun callActive(call: CallUi?): Boolean = call != null && call.phase != CallPhase.ENDED

    /**
     * The updater may show itself (banner, dialog) or start the installer only
     * with no call and the app in front.
     */
    fun mayInterrupt(callActive: Boolean, foreground: Boolean): Boolean = !callActive && foreground

    /** The home banner: an update not dismissed for this version, and no call. */
    fun bannerVisible(state: UpdateState): Boolean {
        val r = state.available ?: return false
        return !state.callActive && r.versionCode != state.dismissedCode
    }

    /**
     * The downloaded APK against the manifest: its exact size and SHA-256.
     * Null when it matches, else what is wrong.
     */
    fun verifyDownload(file: File, release: AndroidAppRelease): String? {
        if (!file.isFile) return "The download is missing."
        if (file.length() != release.sizeBytes) return SIZE_MISMATCH
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        val hex = digest.digest().joinToString("") { "%02x".format(it) }
        return if (hex == release.sha256.lowercase()) null else HASH_MISMATCH
    }

    /**
     * The APK may replace the installed app only when signed like it: the same
     * signer set, or (key rotation) the installed signer in the APK's signing
     * history. Values are SHA-256 digests of the certificates.
     */
    fun signersMatch(installed: Set<String>, apkCurrent: Set<String>, apkHistory: Set<String>): Boolean {
        if (installed.isEmpty() || apkCurrent.isEmpty()) return false
        if (installed == apkCurrent) return true
        return installed.size == 1 && apkCurrent.size == 1 && installed.first() in apkHistory
    }

    /** "48 MB" / "900 KB". */
    fun sizeText(bytes: Long): String = when {
        bytes >= 1_000_000 -> "${(bytes + 500_000) / 1_000_000} MB"
        else -> "${(bytes + 500) / 1_000} KB"
    }

    const val SIZE_MISMATCH = "The download isn't the size the server published. It was deleted."
    const val HASH_MISMATCH = "The download doesn't match the server's checksum. It was deleted."
    const val SIGNER_MISMATCH = "This update isn't signed with the same key as the installed Link, so Android can't install it over this app. It was deleted."
}
