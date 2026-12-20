// Test certificates made with openssl (keys thrown away), and their SubjectPublicKeyInfo
// as `openssl x509 -pubkey | openssl pkey -pubin -outform DER` prints it. The pin of each
// is base64url(SHA-256(spki)), as the call service's tlsutil.SPKIPin computes it.
enum CertificateSamples {
    static let all: [(name: String, certificate: String, spki: String, pin: String)] = [
        (
            name: "ECDSA P-256",
            certificate: "MIIBuTCCAWCgAwIBAgIUQtU+OZ16M0pnCN14tsiIEsnJMKQwCgYIKoZIzj0EAwIwHzEdMBsGA1UEAwwUbGluay5leGFtcGxlLmludmFsaWQwHhcNMjYxMjIwMjAwMTU3WhcNMzYxMjE3MjAwMTU3WjAfMR0wGwYDVQQDDBRsaW5rLmV4YW1wbGUuaW52YWxpZDBZMBMGByqGSM49AgEGCCqGSM49AwEHA0IABJmbJUG6xrYriWpMnlkSPXel5geJgAwCPv5Z9RmHMy2MGGWGnFadJuM1g+6PEbcH3YN9iPc6PR6G85oCN//lw9SjejB4MB0GA1UdDgQWBBSQRXOCeXWFAUCqSsOmEhz/sG5HHzAfBgNVHSMEGDAWgBSQRXOCeXWFAUCqSsOmEhz/sG5HHzAPBgNVHRMBAf8EBTADAQH/MCUGA1UdEQQeMByCFGxpbmsuZXhhbXBsZS5pbnZhbGlkhwTAAAIoMAoGCCqGSM49BAMCA0cAMEQCIHKPOoYbg1rLz2lcPH2TLm6sSlyikWuXXMlCC22/kCVkAiBr6wLGHhi1XJFhk5EVoJB2FO0fqQx34O5zbNY2adlUrg==",
            spki: "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEmZslQbrGtiuJakyeWRI9d6XmB4mADAI+/ln1GYczLYwYZYacVp0m4zWD7o8Rtwfdg32I9zo9HobzmgI3/+XD1A==",
            pin: "tBeuYDF_aJObXEZ4My2bGXLYjeR-JLsre5ngZDFPHuA"
        ),
        (
            name: "RSA 2048",
            certificate: "MIIDLzCCAhegAwIBAgIUGbbq9imfVr8g3++OJ0hayqumcKgwDQYJKoZIhvcNAQELBQAwJzESMBAGA1UECgwJTGluayB0ZXN0MREwDwYDVQQDDAhsaW5rLXJzYTAeFw0yNjEyMTEwMTA2NDZaFw0zNjEyMDgwMTA2NDZaMCcxEjAQBgNVBAoMCUxpbmsgdGVzdDERMA8GA1UEAwwIbGluay1yc2EwggEiMA0GCSqGSIb3DQEBAQUAA4IBDwAwggEKAoIBAQCbJ8U8cN8yLuVRSBd5UFSg5/lIqpu7DzAKbOHIG6OX46YHzup2y+P33Ym86rN6vNKhzmUMqSIHrbl3JZUlyUVZ7AVzbvwlTWLYWz+qHK90Rm7pKaSZ2FWm1fUogVQKoGfz1qWbWoH4Nr1ffh7WVJwv7EB47+WCP2KKzXGJNh73vYEs+imF6SJgJb+udwrGGGbk7gwUK65IDuHBsrVjlnyaA+3wF/lxo5NdCuXOHjh6GqmvXLXB8xk0is5+XvUKZivHNLNqxs1VH6rWMWMYm2p4vN7tD85ny91M6XaTaoP76TRb+mDWWoTN4CJThJdCKOT5zp2TjLH+vGsd6ndi9W7PAgMBAAGjUzBRMB0GA1UdDgQWBBTEVqDrY7OiLrZKlpmmr+rXPveUhTAfBgNVHSMEGDAWgBTEVqDrY7OiLrZKlpmmr+rXPveUhTAPBgNVHRMBAf8EBTADAQH/MA0GCSqGSIb3DQEBCwUAA4IBAQAh66PlxD7TqyjYe4+yMIH7y7dTjUV9G3JK/ldJCQse+vTfcXww6P9R6BNxjppAMKjjna1Vir6FXnenBwDgYURwLSNsftrVpk5psH2dtiSbj6JlPSDBrksUML80twPXjhP+RJ1ZOmaYsh5fe+v/EhOVddBCGYhHaKtTLJidLoUTapMJPq6RCev1h2xtCcCZzsQoENfHV+CB6kj+PZuXtP/deIxeh22h8starEHNQXHZXhOxjUj8CFXDD0uu5mbxJQWFaMlol8P6dcjyjKFCSxyLPz7fED21KpxwIPrTC5qAOvjsVL79j83tU05RAS1XBZboAOOYJhJm3aTrLrBlM1ui",
            spki: "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAmyfFPHDfMi7lUUgXeVBUoOf5SKqbuw8wCmzhyBujl+OmB87qdsvj992JvOqzerzSoc5lDKkiB625dyWVJclFWewFc278JU1i2Fs/qhyvdEZu6SmkmdhVptX1KIFUCqBn89alm1qB+Da9X34e1lScL+xAeO/lgj9iis1xiTYe972BLPophekiYCW/rncKxhhm5O4MFCuuSA7hwbK1Y5Z8mgPt8Bf5caOTXQrlzh44ehqpr1y1wfMZNIrOfl71CmYrxzSzasbNVR+q1jFjGJtqeLze7Q/OZ8vdTOl2k2qD++k0W/pg1lqEzeAiU4SXQijk+c6dk4yx/rxrHep3YvVuzwIDAQAB",
            pin: "uMk5sUeoA4wn9cXPG2NmRJORxI6VM5U_pCoU8uMs-mk"
        ),
    ]
}
