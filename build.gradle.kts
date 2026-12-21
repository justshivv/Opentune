// Top-level build file where you can add configuration options common to all sub-projects/modules.
plugins {
    id("com.android.application") version "8.10.1" apply false
    id("com.android.library") version "8.10.1" apply false
    id("org.jetbrains.kotlin.android") version "2.4.10" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.10" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.4.10" apply false
    id("org.jetbrains.kotlin.jvm") version "2.4.10" apply false
    id("org.jetbrains.kotlin.multiplatform") version "2.4.10" apply false
    id("org.jetbrains.compose") version "1.12.2" apply false
}

// Robolectric tests are pinned to SDK 35 (@Config(sdk = [35])). Left to
// itself, Robolectric downloads that Android runtime jar from Maven
// Central while the tests run, outside Gradle: no Google mirror (which
// settings.gradle.kts already prefers because Maven Central turns busy
// CI machines away with 429s), no retries, and no cache, since the jar
// lands in ~/.m2 which CI does not keep. One refused connection then
// fails every Robolectric test in the job at classMethod. So Gradle
// resolves the same jar as an ordinary dependency, through the mirror
// and the cache CI already restores, and the tests run offline from it.
// Update the jar version together with the Robolectric version and the
// @Config SDK pin.
subprojects {
    val robolectricSdk =
        configurations.create("robolectricSdk") {
            isTransitive = false
        }
    dependencies {
        add(
            "robolectricSdk",
            "org.robolectric:android-all-instrumented:15-robolectric-13954326-i7",
        )
    }
    tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
        inputs.files(robolectricSdk)
        systemProperty("robolectric.offline", "true")
        doFirst {
            systemProperty(
                "robolectric.dependency.dir",
                robolectricSdk.singleFile.parent,
            )
        }
    }
}
