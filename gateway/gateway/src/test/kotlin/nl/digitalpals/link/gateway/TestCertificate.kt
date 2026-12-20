// Modified by DigitalPals for Link Gateway, 2026-12-15. See gateway/licenses/THIRD_PARTY_NOTICES.md.
package nl.digitalpals.link.gateway

import java.io.ByteArrayInputStream
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

/** A self-signed test certificate standing in for Link's pinned leaf in offline voice tests. */
internal object TestCertificate {
    val leaf: X509Certificate = CertificateFactory.getInstance("X.509").generateCertificate(
        ByteArrayInputStream(
            """
            -----BEGIN CERTIFICATE-----
            MIIBfDCCASOgAwIBAgIUMhyjGThRUk4ag2B0vzyBCZHvBogwCgYIKoZIzj0EAwIw
            EzERMA8GA1UEAwwIcGJ4LnRlc3QwIBcNMjYxMTA4MTgzMTM1WhgPMjEyNjEwMTUx
            ODMxMzVaMBMxETAPBgNVBAMMCHBieC50ZXN0MFkwEwYHKoZIzj0CAQYIKoZIzj0D
            AQcDQgAEKYedsZVM60WGGU4aTlMjiYSKca4EB3xIKzffbxrvS0LUSVUF422/8Gy8
            9Hi+KYb/VSAJrwaBkIeCu7XgsVXyhqNTMFEwHQYDVR0OBBYEFOHFKBspwYfS1663
            8Za3CY7d8dWwMB8GA1UdIwQYMBaAFOHFKBspwYfS16638Za3CY7d8dWwMA8GA1Ud
            EwEB/wQFMAMBAf8wCgYIKoZIzj0EAwIDRwAwRAIgEWTD4NNB2SK9VgmRI3I4J9BW
            mZ+yYRXd0n03YkDs7GYCIFF4BGNkjG5YddQgygXklSp/gTaRnnkI1D54PR9FJ4D1
            -----END CERTIFICATE-----
            """.trimIndent().encodeToByteArray(),
        ),
    ) as X509Certificate
}
