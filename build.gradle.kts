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
// Which jar a test needs depends on its SDK: most tests pin
// @Config(sdk = [35]), but unpinned ones follow the module targetSdk
// (core compiles against 37 and declares no target, so its unpinned
// tests ask for the newest runtime). Robolectric looks every jar up
// by name in one dependency directory, and Gradle keeps each resolved
// jar in its own cache directory, so the three runtimes are gathered
// into one shared directory every module's tests point at. Update the
// jar versions together with the Robolectric version.
val robolectricRuntimes =
    listOf(
        "15-robolectric-13954326-i7",
        "16-robolectric-13921718-i7",
        "17-robolectric-15733970-i7",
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
