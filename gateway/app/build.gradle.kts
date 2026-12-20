// Modified by DigitalPals for Link Gateway, 2026-12-20. See gateway/licenses/THIRD_PARTY_NOTICES.md.
plugins {
    alias(libs.plugins.android.application)
}

// selfhost.py sets this explicitly. No network or pairing data selects a profile.
val buildProfile = providers.environmentVariable("LINK_BUILD_DIALING_PROFILE").orNull
val gradleProfile = providers.gradleProperty("linkDialingProfile").orNull
require(buildProfile == null || gradleProfile == null || buildProfile == gradleProfile) { "Conflicting dialing profiles" }
val dialingProfile = buildProfile ?: gradleProfile ?: "nl-odido"
require(dialingProfile in setOf("nl-odido", "nl-generic", "be-generic")) { "Invalid dialing profile" }

android {
    namespace = "nl.digitalpals.link.gateway"
    compileSdk = 37
    ndkVersion = "28.2.13676358"

    defaultConfig {
        buildConfigField("String", "DIALING_PROFILE", "\"$dialingProfile\"")
        applicationId = "nl.digitalpals.link.gateway"
        minSdk = 34
        targetSdk = 36
        versionCode = 34
        versionName = "0.21.0"
        ndk { abiFilters += "arm64-v8a" }
    }
    buildFeatures { buildConfig = true }
    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-dev"
        }
        // Only the offline Gateway signer may turn this into a private update.
        release { signingConfig = null }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    sourceSets.getByName("main").assets.directories.add(rootProject.file("licenses").path)
}

dependencies {
    implementation(project(":voice-api"))
    implementation(project(":gateway"))
    implementation(project(":pairing"))
    implementation(project(":sip-pjsua2"))
    implementation(project(":telephony"))
    implementation(project(":privileged"))
    implementation(libs.shizuku.provider)
    testImplementation(libs.junit)
}
