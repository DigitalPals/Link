// Modified by DigitalPals for Link Gateway, 2026-12-13. See gateway/licenses/THIRD_PARTY_NOTICES.md.
pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        providers.gradleProperty("robolectricRepo").orNull?.let { repo ->
            maven(repo) { content { includeGroup("org.robolectric") } }
        }
        google()
        mavenCentral()
        // libsu is published only on JitPack. Nothing else may come from there, and
        // gradle/verification-metadata.xml pins the SHA-256 of every libsu file.
        exclusiveContent {
            forRepository { maven("https://jitpack.io") { name = "JitPack" } }
            filter { includeGroup("com.github.topjohnwu.libsu") }
        }
    }
}

rootProject.name = "LinkGateway"

// Pure JVM modules (no Android dependency; unit-testable on the host)
include(":voice-api")
include(":gateway")

// Android modules
include(":telephony")
include(":privileged")
include(":sip-pjsua2")
include(":app")
include(":pairing")
