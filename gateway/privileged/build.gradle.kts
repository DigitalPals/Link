// Modified by DigitalPals for Link Gateway, 2026-12-13. See gateway/licenses/THIRD_PARTY_NOTICES.md.
plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "io.github.sparkcyf.voicesipagent.privileged"
    compileSdk {
        version = release(37)
    }
    defaultConfig {
        minSdk = 30
        consumerProguardFiles("consumer-rules.pro")
    }
    buildFeatures {
        aidl = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions {
        unitTests.all { test ->
            // Robolectric downloads its Android SDK separately from Gradle.
            providers.gradleProperty("robolectricRepo").orNull?.let { repo ->
                test.systemProperty("robolectric.dependency.repo.url", repo)
            }
        }
    }
}

dependencies {
    api(project(":voice-api"))
    api(libs.shizuku.api)
    implementation(libs.libsu.core)
    implementation(libs.libsu.service)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
}
