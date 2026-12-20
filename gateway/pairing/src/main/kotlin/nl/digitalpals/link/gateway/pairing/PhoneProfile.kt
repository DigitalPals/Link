package nl.digitalpals.link.gateway.pairing

import android.content.pm.PackageManager
import android.os.Build
import nl.digitalpals.link.gateway.whombat.Clamp

/**
 * The candidate list is also the allowlist of public model names in voluntary reports. A family
 * selects setup advice only. Neither a name nor a report about another phone proves a feature works.
 * See COMPATIBILITY.md for the evidence and the exact combinations tested on hardware.
 */
internal enum class PhoneFamily(val label: String, vararg val models: String) {
    pixel("Google", "Pixel 6", "Pixel 6 Pro", "Pixel 6a", "Pixel 7", "Pixel 7 Pro", "Pixel 7a",
        "Pixel Fold", "Pixel 8", "Pixel 8 Pro", "Pixel 8a", "Pixel 9", "Pixel 9 Pro", "Pixel 9 Pro XL",
        "Pixel 9 Pro Fold", "Pixel 9a"),
    onePlus("OnePlus", "CPH2449", "CPH2581", "CPH2653"),
    xiaomi("Xiaomi", "23127PN0CG"),
    poco("POCO", "23113RKC6G"),
    samsung("Samsung", "SM-S918B", "SM-S928B"),
    nothing("Nothing", "A065", "A142"),
    generic("Other"),
}

internal class PhoneProfile private constructor(
    val family: PhoneFamily,
    /** Local display only. Never include a raw or cleaned Android model in a report. */
    val displayName: String,
    /** Only static catalog entries. An unlisted phone contributes just its family. */
    val reportName: String,
    val android: String,
    val arm64: Boolean,
    val meetsMinimum: Boolean,
    val reference: Boolean,
    /** The exact reference hardware, but with a different Android release or API level. */
    val unverifiedPixelAndroid: Boolean,
) {
    // Separate gates: testing another charger must never enable that phone's settings controls.
    val chargeLevels get() = reference
    val soundAndScreen get() = reference

    companion object {
        val current by lazy {
            identify(Build.MANUFACTURER, Build.BRAND, Build.MODEL, Build.VERSION.RELEASE,
                Build.VERSION.SDK_INT, Build.SUPPORTED_ABIS.toList())
        }

        fun identify(make: String, brand: String, model: String, release: String, sdk: Int, abis: List<String>): PhoneProfile {
            val family = when (make.trim().lowercase()) {
                "google" -> if (model in PhoneFamily.pixel.models) PhoneFamily.pixel else PhoneFamily.generic
                "oneplus" -> PhoneFamily.onePlus
                "xiaomi" -> if (brand.equals("poco", true)) PhoneFamily.poco else PhoneFamily.xiaomi
                "poco" -> PhoneFamily.poco
                "samsung" -> PhoneFamily.samsung
                "nothing" -> PhoneFamily.nothing
                else -> PhoneFamily.generic
            }
            val catalog = family.models.firstOrNull { it == model }
            val name = catalog?.let { "${family.label} $it" } ?: family.label
            val local = if (catalog != null) name else {
                val modelOnly = Clamp.model(model)
                when {
                    modelOnly == null -> family.label
                    family == PhoneFamily.generic || modelOnly.startsWith(family.label, true) -> modelOnly
                    else -> "${family.label} $modelOnly"
                }
            }
            val arm64 = "arm64-v8a" in abis
            // Match the exact build fields, never a shortened display string, family or user-set device name.
            val referenceModel = arm64 && make == "Google" && brand.equals("google", true) && catalog == "Pixel 9 Pro XL"
            val reference = referenceModel && sdk == 37 && release == "17"
            return PhoneProfile(family, local, name, Clamp.android(release) ?: "?", arm64, sdk >= 34 && arm64,
                reference, unverifiedPixelAndroid = referenceModel && !reference)
        }
    }
}

/** Optional, independent hints for an unpaired phone. Never grant a route from the manifest alone. */
internal data class DeclaredRoutes(val calls: Boolean? = null, val texts: Boolean? = null) {
    companion object {
        fun read(pm: PackageManager): DeclaredRoutes {
            fun declared(name: String) = try { pm.hasSystemFeature(name) } catch (_: RuntimeException) { null }
            return DeclaredRoutes(declared(PackageManager.FEATURE_TELEPHONY_CALLING),
                declared(PackageManager.FEATURE_TELEPHONY_MESSAGING))
        }
    }
}
