package nl.digitalpals.link.gateway.contract

import org.junit.Assert.*
import org.junit.Test

/** Gateway updates: the same fixtures Link's Go decoder reads (contract README, "Updates"). */
class ReleaseTest {
    private fun fixture(name: String) = checkNotNull(javaClass.getResource("/$name")).readText().removeSuffix("\n")

    @Test fun sharedFixtures() {
        val raw = fixture("release.json")
        val release = checkNotNull(decode<Release>(raw.toByteArray()))
        assertEquals(Release(16, "0.12.0", 31457280, "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"), release)
        assertEquals(raw, encode(release).decodeToString())
        val download = checkNotNull(decode<Download>(fixture("download.json").toByteArray()))
        assertEquals(checkNotNull(decode<Poll>(fixture("poll.json").toByteArray())).binding, download.binding)
        assertEquals(release.sha256, download.sha256)
        assertEquals(fixture("download.json"), encode(download).decodeToString())
        // No generated text carries the binding.
        assertFalse(download.toString().contains(download.binding))
    }

    @Test fun strictRelease() {
        val raw = fixture("release.json")
        val sha = "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f"
        for (bad in listOf(
            raw.replace("\"versionCode\":16", "\"versionCode\":0"),
            raw.replace("\"versionCode\":16", "\"versionCode\":2100000001"),
            raw.replace("\"versionCode\":16", "\"versionCode\":16.0"),
            raw.replace("\"versionCode\":16", "\"versionCode\":\"16\""),
            raw.replace("\"0.12.0\"", "\"0.12\""),
            raw.replace("\"0.12.0\"", "\"\""),
            raw.replace("\"sizeBytes\":31457280", "\"sizeBytes\":0"),
            raw.replace("\"sizeBytes\":31457280", "\"sizeBytes\":209715201"),
            raw.replace(sha, sha.uppercase()),
            raw.replace(sha, sha.dropLast(1)),
            raw.replace(",\"sha256\"", ",\"notes\":\"\",\"sha256\""),
            raw.replace("\"versionCode\":16,\"versionName\":\"0.12.0\"", "\"versionName\":\"0.12.0\",\"versionCode\":16"),
            raw.replace("\"sizeBytes\"", "\"size\""),
            "$raw ",
        )) assertNull(bad, decode<Release>(bad.toByteArray()))
        val download = fixture("download.json")
        for (bad in listOf(
            download.replace(sha, sha.uppercase()),
            download.replace("\"binding\":\"", "\"binding\":\"x"),
            download.replace(",\"sha256\":\"$sha\"", ""),
        )) assertNull(bad, decode<Download>(bad.toByteArray()))
        // The largest release still fits one bounded answer.
        assertTrue(encode(Release(MAX_VERSION_CODE, "999.999.999-abcdefgh", MAX_APK_BYTES, sha)).size <= MAX_BYTES)
    }
}
