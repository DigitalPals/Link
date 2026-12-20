import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.io.FileInputStream
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

// An ordinary build has no release key or Firebase project. Only a build
// script explicitly selecting a file may opt in, never a home-directory lookup.
fun loadProps(variable: String, vararg keys: String): Properties = Properties().apply {
    val path = System.getenv(variable) ?: return@apply
    require(path.isNotBlank() && file(path).isFile) { "Missing file for $variable" }
    FileInputStream(file(path)).use(::load)
    require(keys.all { !getProperty(it).isNullOrBlank() }) { "Incomplete file for $variable" }
}

val signingProps = loadProps("LINK_ANDROID_SIGNING_FILE", "storeFile", "storePassword", "keyAlias", "keyPassword")
val firebaseProps = loadProps("LINK_ANDROID_FIREBASE_FILE", "appId", "apiKey", "projectId", "senderId")

fun firebaseValue(key: String): String = firebaseProps.getProperty(key)?.trim().orEmpty().also {
    require(it.matches(Regex("[A-Za-z0-9_:-]*"))) { "Invalid Firebase client value for $key" }
}

// versionCode: the number of commits, so every release build installs over the last one.
val commitCount: Int = providers.exec {
    commandLine("git", "rev-list", "--count", "HEAD")
    isIgnoreExitValue = true
}.standardOutput.asText.map { it.trim().toIntOrNull() ?: 1 }.getOrElse(1)

// selfhost.py sets this explicitly. No network or pairing data selects a profile.
val buildProfile = providers.environmentVariable("LINK_BUILD_DIALING_PROFILE").orNull
val gradleProfile = providers.gradleProperty("linkDialingProfile").orNull
require(buildProfile == null || gradleProfile == null || buildProfile == gradleProfile) { "Conflicting dialing profiles" }
val dialingProfile = buildProfile ?: gradleProfile ?: "nl-odido"
require(dialingProfile in setOf("nl-odido", "nl-generic", "be-generic")) { "Invalid dialing profile" }

android {
    namespace = "nl.digitalpals.link"
    compileSdk = 36

    defaultConfig {
        buildConfigField("String", "DIALING_PROFILE", "\"$dialingProfile\"")
        applicationId = "nl.digitalpals.link"
        minSdk = 34
        targetSdk = 36
        versionCode = (project.findProperty("linkVersionCode") as String?)?.toIntOrNull() ?: commitCount
        versionName = (project.findProperty("linkVersionName") as String?) ?: "1.12.0"

        buildConfigField("String", "FIREBASE_APP_ID", "\"${firebaseValue("appId")}\"")
        buildConfigField("String", "FIREBASE_API_KEY", "\"${firebaseValue("apiKey")}\"")
        buildConfigField("String", "FIREBASE_PROJECT_ID", "\"${firebaseValue("projectId")}\"")
        buildConfigField("String", "FIREBASE_SENDER_ID", "\"${firebaseValue("senderId")}\"")

        ndk { abiFilters += "arm64-v8a" }
    }

    val hasReleaseSigning = signingProps.isNotEmpty()

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(signingProps.getProperty("storeFile"))
                storePassword = signingProps.getProperty("storePassword")
                keyAlias = signingProps.getProperty("keyAlias")
                keyPassword = signingProps.getProperty("keyPassword")
                enableV1Signing = false
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (hasReleaseSigning) signingConfig = signingConfigs.getByName("release")
        }
        debug {
            // Same application id as release: Firebase registers exactly nl.digitalpals.link.
            versionNameSuffix = "-debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" }
        // Native libraries stay uncompressed and page-aligned in the APK.
        jniLibs { useLegacyPackaging = false }
    }

    lint {
        abortOnError = true
        warningsAsErrors = false
        checkReleaseBuilds = false
        // The Linphone SDK is a fixed choice (design README section 4); newer-version nags are noise.
        disable += setOf("GradleDependency", "NewerVersionAvailable", "AndroidGradlePluginVersion", "OldTargetApi")
    }

    testOptions {
        unitTests {
            isReturnDefaultValues = true
            isIncludeAndroidResources = true
            all { test ->
                // Shared fixtures and number vectors live with the Go call service.
                test.systemProperty("link.repoRoot", rootProject.projectDir.parentFile.absolutePath)
                System.getProperty("link.screenshots.dir")?.takeIf { it.isNotBlank() }?.let {
                    test.systemProperty("link.screenshots.dir", it)
                }
            }
        }
    }
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.05.01")
    implementation(composeBom)
    testImplementation(composeBom)

    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.core:core-telecom:1.1.0")
    implementation("androidx.activity:activity-compose:1.12.4")
    // Play services brings fragment 1.1.0; activity-result APIs need 1.3 or later.
    implementation("androidx.fragment:fragment:1.8.9")
    implementation("androidx.window:window:1.4.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.10.0")
    implementation("androidx.lifecycle:lifecycle-process:2.10.0")

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    // Design B's frosted glass (tab bar, keypad orb, round buttons): real backdrop blur, Apache-2.0.
    // 1.7.2 is built with Kotlin 2.2.21 and Compose 1.10, under this BOM's 1.11; Haze 2.x needs Kotlin 2.4.
    implementation("dev.chrisbanes.haze:haze:1.7.2")

    implementation("com.squareup.okhttp3:okhttp:5.1.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    implementation("com.google.firebase:firebase-messaging:25.0.1")
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
    // Draws the Add gateway QR code on the phone, offline: the same ZXing core Link Gateway reads it with.
    implementation("com.google.zxing:core:3.5.3")

    // Audio-only SDK. See docs/license-inventory.md for upstream terms and binary release checks.
    implementation("org.linphone.no-video:linphone-sdk-android:5.5.47")

    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    testImplementation("com.squareup.okhttp3:mockwebserver3:5.1.0")
    testImplementation("com.squareup.okhttp3:okhttp-tls:5.1.0")
    testImplementation("org.robolectric:robolectric:4.16.1")
    testImplementation("androidx.compose.ui:ui-test-junit4")
}
