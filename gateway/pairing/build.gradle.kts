plugins { alias(libs.plugins.android.library) }

android {
    namespace = "nl.digitalpals.link.gateway.pairing"
    compileSdk { version = release(37) }
    defaultConfig { minSdk = 34 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    sourceSets {
        getByName("test") {
            // The shared contract fixtures, as :gateway's tests read them.
            resources.directories.add(rootProject.file("contract/fixtures").path)
            // The Link app's QR code for Add gateway (only InvitationQr.kt, Kotlin and ZXing
            // core): LinkAppCodeTest reads its codes with this Pixel's scanner.
            kotlin.directories.add(rootProject.file("../android/app/src/main/java/nl/digitalpals/link/qr").path)
        }
    }
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all { test ->
                // Robolectric downloads its Android SDK separately from Gradle.
                providers.gradleProperty("robolectricRepo").orNull?.let { repo ->
                    test.systemProperty("robolectric.dependency.repo.url", repo)
                }
                System.getProperty("gateway.shots")?.let { test.systemProperty("gateway.shots", it) }
            }
        }
    }
}

dependencies {
    implementation(project(":gateway"))
    implementation(libs.zxing.core)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
}
