package nl.digitalpals.link.gateway.pairing

import org.junit.Assert.*
import org.junit.Test

class PhoneProfileTest {
    private fun phone(make: String = "Google", model: String = "Pixel 9 Pro XL", brand: String = make,
                      release: String = "17", sdk: Int = 37, abi: String = "arm64-v8a") =
        PhoneProfile.identify(make, brand, model, release, sdk, listOf(abi))

    @Test fun onlyTheReviewedCombinationGetsPixelControls() {
        val pixel = phone()
        assertTrue(pixel.meetsMinimum && pixel.reference && pixel.chargeLevels && pixel.soundAndScreen)
        assertEquals("Google Pixel 9 Pro XL", pixel.reportName)
        for (candidate in listOf(phone(make = "Unknown"), phone(brand = "other"), phone(model = "Pixel 9 Pro"),
            phone(model = "Pixel 9 Pro XL "), phone(model = "Pixel 9 Pro XL\n"),
            phone(release = "17-preview"), phone(release = "17.1"), phone(release = "16", sdk = 36),
            phone(sdk = 36), phone(abi = "x86_64"), phone(sdk = 33))) {
            assertFalse(candidate.reference || candidate.chargeLevels || candidate.soundAndScreen)
        }
        assertFalse(phone(abi = "x86_64").meetsMinimum)
        assertFalse(phone(sdk = 33).meetsMinimum)
        assertTrue(phone(sdk = 34, release = "14").meetsMinimum)
    }

    @Test fun onlyThisExactPixelOnAnUnverifiedAndroidVersionNeedsTheWarning() {
        for (profile in listOf(Fixtures.upgradedPixel, phone(release = "18"), phone(sdk = 38),
            phone(release = "17.1"), phone(release = "17-preview"), phone(release = "16", sdk = 36))) {
            assertTrue(profile.unverifiedPixelAndroid)
            assertFalse(profile.reference || profile.soundAndScreen || profile.chargeLevels)
        }
        for (profile in listOf(Fixtures.reference, Fixtures.candidate, phone(model = "Pixel 9 Pro", sdk = 38),
            phone(make = "google", sdk = 38), phone(brand = "other", sdk = 38),
            phone(model = "Pixel 9 Pro XL ", sdk = 38), phone(abi = "x86_64", sdk = 38))) {
            assertFalse(profile.unverifiedPixelAndroid)
        }
    }

    @Test fun candidatesHaveAdviceAndOnlyCatalogNamesCanLeaveTheScreen() {
        for (model in PhoneFamily.pixel.models) assertEquals(PhoneFamily.pixel, phone(model = model).family)
        assertEquals(PhoneFamily.generic, phone(model = "Pixel 60").family)
        assertEquals(PhoneFamily.onePlus, phone("OnePlus", "CPH2581").family)
        assertEquals(PhoneFamily.xiaomi, phone("Xiaomi", "23127PN0CG").family)
        assertEquals(PhoneFamily.poco, phone("Xiaomi", "23113RKC6G", "POCO").family)
        assertEquals(PhoneFamily.poco, phone("POCO", "another model").family)
        assertEquals(PhoneFamily.samsung, phone("samsung", "SM-S928B").family)
        assertEquals(PhoneFamily.nothing, phone("Nothing", "A065").family)
        assertEquals("Samsung SM-S928B", phone("samsung", "SM-S928B").reportName)
        assertEquals("Samsung", phone("samsung", "SM-S928B\nprivate").reportName)
        assertEquals("Other", phone("unlisted", "personal name").reportName)
        for (family in PhoneFamily.entries) {
            assertEquals(family.models.size, family.models.distinct().size)
            for (model in family.models) assertEquals(family, phone(family.label, model).family)
        }
    }
}
