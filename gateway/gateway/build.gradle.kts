// Modified by DigitalPals for Link Gateway, 2026-12-20. See gateway/licenses/THIRD_PARTY_NOTICES.md.
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(17)
}

dependencies {
    api(project(":voice-api"))
    api(libs.kotlinx.json)
    testImplementation(libs.junit)
}

sourceSets.test { resources.srcDir("../contract/fixtures") }

// In the Link checkout, exercise both real implementations through a loopback
// TLS socket. A standalone Gateway source tree still builds without Go.
val link = rootProject.file("../server/callsvc")
if (link.resolve("internal/gateway/slot_test.go").isFile) {
    val executable = layout.buildDirectory.file("interop/link-peer.test")
    val peer = tasks.register<Exec>("buildLinkPeer") {
        workingDir(link)
        inputs.files(fileTree(link) { include("internal/gateway/**/*.go", "internal/apprelease/**/*.go", "contract/**/*.go") },
            link.resolve("go.mod"))
        outputs.file(executable)
        commandLine("go", "test", "-c", "-o", executable.get().asFile.absolutePath, "./internal/gateway")
    }
    tasks.test {
        dependsOn(peer)
        inputs.file(executable)
        systemProperty("link.peer", executable.get().asFile.absolutePath)
        val vectors = link.resolve("contract/testdata/dialing_profiles.json")
        inputs.file(vectors)
        systemProperty("link.dialingVectors", vectors.absolutePath)
    }
}
