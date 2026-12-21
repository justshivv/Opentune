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

// Robolectric downloads its Android runtime jar from Maven Central while
// the tests run, outside Gradle: no Google mirror (which
// settings.gradle.kts already prefers because Maven Central turns busy
// CI machines away with 429s), no retries, and no cache, since the jar
// lands in ~/.m2 which CI does not keep. One refused connection then
// fails every Robolectric test in the job at classMethod. So Gradle
// resolves the jars as ordinary dependencies, through the mirror and
// the cache CI already restores, and the tests run offline from them.
//
// Which jar a test needs depends on its SDK. The suite's SDK is 35:
// most tests pin @Config(sdk = [35]), a few pin 30, and every module
// carries src/test/resources/robolectric.properties with sdk=35 so an
// unpinned test defaults to 35 too. That file matters: without it an
// unpinned test follows the manifest targetSdk, and core declares no
// target, so AGP 8 defaults it to minSdk 26 and Robolectric asks for
// the SDK 26 runtime nobody carried. Robolectric looks every jar up
// by name in one dependency directory, and Gradle keeps each resolved
// jar in its own cache directory, so the two runtimes the suite can
// ask for are gathered into one shared directory every module's
// tests point at. A test pinning another SDK must add its jar here.
// Update the jar versions together with the Robolectric version.
val robolectricRuntimes =
    listOf(
        // SDK 30, pinned by the widget and output-route tests.
        "11-robolectric-6757853-i7",
        // SDK 35, the suite default.
        "15-robolectric-13954326-i7",
    ).mapIndexed { index, version ->
        configurations
            .create("robolectricSdk$index") {
                isTransitive = false
            }.also { configuration ->
                dependencies.add(
                    configuration.name,
                    "org.robolectric:android-all-instrumented:$version",
                )
            }
    }
val robolectricSdkDir =
    tasks.register<org.gradle.api.tasks.Sync>("robolectricSdkDir") {
        from(robolectricRuntimes)
        into(layout.buildDirectory.dir("robolectric-sdk"))
    }
subprojects {
    tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
        dependsOn(robolectricSdkDir)
        systemProperty("robolectric.offline", "true")
        systemProperty(
            "robolectric.dependency.dir",
            rootProject.layout.buildDirectory
                .dir("robolectric-sdk")
                .get()
                .asFile.absolutePath,
        )
    }
}
