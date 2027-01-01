import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("org.jetbrains.compose")
}

/*
 * OpenTune for Windows, macOS and Linux. It compiles the parts of :core
 * that are plain Kotlin as they are: the YouTube Music client and parser,
 * the song models, the HTTP client, settings, lyrics and Subsonic.
 * The few Android classes those touch (Context, SharedPreferences, Log)
 * have desktop stand-ins in src/shim. Everything else, the player
 * included, is its own. Of the phone's lossless code it takes only the
 * add-on protocol; JioSaavn, the add-on catalog and FLAC playback are its own.
 */
// core makes the NewPipe jar used below.
evaluationDependsOn(":core")

val appBuild = rootProject.file("app/build.gradle.kts").readText()
val appVersionName = Regex("""versionName = "([^"]+)"""").find(appBuild)!!.groupValues[1]
val appVersionCode = Regex("""versionCode = (\d+)""").find(appBuild)!!.groupValues[1]

val coreSources = rootProject.file("core/src/main/java")
val sharedFromCore = listOf(
    "com/opentune/data/innertube/Innertube.kt",
    "com/opentune/data/innertube/InnertubeParser.kt",
    "com/opentune/data/innertube/PlayerClient.kt",
    "com/opentune/data/innertube/SupportedLocales.kt",
    "com/opentune/data/podcasts/PodcastParser.kt",
    "com/opentune/data/podcasts/PodcastModels.kt",
    "com/opentune/data/Http.kt",
    "com/opentune/data/DebugLog.kt",
    "com/opentune/data/AppLog.kt",
    "com/opentune/data/TrackIds.kt",
    "com/opentune/data/UnmeteredNetwork.kt",
    "com/opentune/data/Seasons.kt",
    "com/opentune/data/settings/AppSettings.kt",
    // Output kinds, for the setting that keeps FLAC off a phone's speaker (never true on a desktop).
    "com/opentune/playback/AudioOutputs.kt",
    "com/opentune/data/history/ListeningHistoryTarget.kt",
    // The phone's listening stats, daily mixes and speed dial, fed from the desktop's own plays.
    "com/opentune/data/history/History.kt",
    "com/opentune/data/history/Wrapped.kt",
    "com/opentune/data/history/DailyMixes.kt",
    "com/opentune/data/history/SpeedDial.kt",
    "com/opentune/data/history/ListenedCollections.kt",
    "com/opentune/data/library/Hidden.kt",
    // YouTube's own "made with AI" mark, which Innertube records while a song plays.
    "com/opentune/data/library/AiMark.kt",
    "com/opentune/data/library/AiShieldStore.kt",
    // The one reading of a song's and an act's name, which a play's key is built from.
    "com/opentune/data/library/SongNames.kt",
    "com/opentune/data/SavedFile.kt",
    // Artist pages: Apple Music's header photo and the artist's signature.
    "com/opentune/data/covers/AppleArtistArt.kt",
    "com/opentune/data/covers/ArtistSignatures.kt",
    // Lyrics from every source the phone asks, without the romanizer (Android's ICU).
    "com/opentune/data/lyrics/LyricsRepository.kt",
    "com/opentune/data/lyrics/LyricsFile.kt",
    "com/opentune/data/lyrics/LyricsMemoryCache.kt",
    // Lyrics kept between launches, and the one-time tips (the dock's Search orb points one out).
    "com/opentune/data/lyrics/LyricsDisk.kt",
    "com/opentune/data/tips/Tips.kt",
    "com/opentune/data/lyrics/PodcastTranscripts.kt",
    "com/opentune/data/lyrics/LyricsTranslator.kt",
    "com/opentune/data/lyrics/LyricsQuality.kt",
    "com/opentune/data/lyrics/BetterLyrics.kt",
    "com/opentune/data/lyrics/KuGou.kt",
    "com/opentune/data/lyrics/LyricsPlus.kt",
    "com/opentune/data/lyrics/LrcRed.kt",
    "com/opentune/data/lyrics/Paxsenix.kt",
    "com/opentune/data/metadata/Deezer.kt",
    "com/opentune/data/metadata/AppleWebToken.kt",
    "com/opentune/data/lyrics/NetEase.kt",
    "com/opentune/data/lyrics/SimpMusic.kt",
    "com/opentune/data/lyrics/YouTubeCaptions.kt",
    "com/opentune/data/subsonic/Subsonic.kt",
    // The add-on wire protocol, as the phone reads it.
    "com/opentune/data/addons/AddonModels.kt",
    // What an add-on's Dolby audio is, which the models above read.
    "com/opentune/data/addons/DolbyAudio.kt",
    // The owner's signed app configuration from the VPS, which carries the published add-ons.
    "com/opentune/data/config/RemoteConfig.kt",
    // Banners and featured playlists from the dashboard that the listener closed.
    "com/opentune/data/config/HomeDismissals.kt",
    // The YouTube Music account, signed in from the phone over the home Wi-Fi as the TV is.
    "com/opentune/data/account/AccountStore.kt",
    "com/opentune/data/SecretSealer.kt",
    "com/opentune/data/account/SessionPairing.kt",
    // Which of this computer's addresses the code shows, and reaching a phone on the home network.
    "com/opentune/data/account/Lan.kt",
    // Listen together: the room protocol as the phone and the web player speak it.
    "com/opentune/data/together/Nostr.kt",
    "com/opentune/data/together/Messages.kt",
    "com/opentune/data/together/RoomSession.kt",
    "com/opentune/data/together/VoiceFrames.kt",
    // Connect: encrypted device-to-device control and playback handoff over Nostr relays.
    "com/opentune/data/connect/ConnectGroup.kt",
    // Invite links: the door a new device knocks at, and the keys it's let in with.
    "com/opentune/data/connect/ConnectInvite.kt",
    "com/opentune/data/account/WebShare.kt",
    "com/opentune/data/connect/ConnectMessages.kt",
    "com/opentune/data/connect/ConnectSession.kt",
    "com/opentune/data/connect/LeftGroups.kt",
	"com/opentune/data/connect/SharedSettings.kt",
    // The audio add-on list the person's devices share, sealed with the group's key.
    "com/opentune/data/connect/AddonMail.kt",
    "com/opentune/data/connect/AddonsSync.kt",
    "com/opentune/data/radio/Radio.kt",
    // A song's comments from YouTube, read as the phone reads them.
    "com/opentune/data/comments/SongComments.kt",
    // NewPipe's patched helper, see that file.
    "org/schabi/newpipe/extractor/utils/Utils.java",
)

/*
 * The phone's own interface pieces, compiled as they are so the desktop looks
 * and moves the same: the dock and its lens, the side rail and the docked
 * player's frame, how pages and the player come and go, the player's buttons
 * and icons, and the press and focus effects. Glass, haptics and translated
 * labels, which reach into Android, have desktop stand-ins in src/shim.
 */
val appSources = rootProject.file("app/src/main/java")
val sharedFromApp = listOf(
    "com/opentune/ui/BottomChrome.kt",
    "com/opentune/ui/SideChrome.kt",
    "com/opentune/ui/PageMotion.kt",
    "com/opentune/ui/WindowLayout.kt",
    "com/opentune/ui/player/PlayerButtons.kt",
    "com/opentune/ui/player/PlayerIcons.kt",
    "com/opentune/ui/components/FocusRing.kt",
    "com/opentune/ui/components/Motion.kt",
    "com/opentune/ui/components/SeenMotion.kt",
    "com/opentune/ui/components/Tips.kt",
    // Text and Icon as the shared files call them, translated through Tr (a desktop stand-in in src/shim).
    "com/opentune/ui/theme/AppText.kt",
)

/** core's BuildConfig, for the shared files that read it, with this build's version. */
val generateBuildConfig = tasks.register("generateBuildConfig") {
    val out = layout.buildDirectory.dir("generated/buildconfig")
    outputs.dir(out)
    inputs.property("version", appVersionName)
    // OpenTune's Last.fm application, as the phone builds take it (core/build.gradle.kts); empty
    // in a local build, where Settings asks for the listener's own key instead.
    val lastFmKey = providers.environmentVariable("LASTFM_API_KEY").orElse("").map { it.trim() }
    val lastFmSecret = providers.environmentVariable("LASTFM_API_SECRET").orElse("").map { it.trim() }
    inputs.property("lastFmKey", lastFmKey)
    inputs.property("lastFmSecret", lastFmSecret)
    // OpenTune's own Discord application (discord.com/developers, named "OpenTune"): Discord titles
    // the card with the application's name. Empty in a local build, where Settings takes one.
    val discordAppId = providers.environmentVariable("DISCORD_APP_ID").orElse("").map { it.trim() }
    inputs.property("discordAppId", discordAppId)
    doLast {
        require(discordAppId.get().isEmpty() || discordAppId.get().matches(Regex("[0-9]{17,20}"))) { "DISCORD_APP_ID must be a Discord application id" }
        listOf(lastFmKey.get(), lastFmSecret.get()).forEach {
            require(it.isEmpty() || it.matches(Regex("[a-fA-F0-9]{32}"))) { "Last.fm credentials must be 32 hex characters" }
        }
        val file = out.get().file("com/opentune/core/BuildConfig.kt").asFile
        file.parentFile.mkdirs()
        file.writeText(
            """
            |package com.opentune.core
            |
            |object BuildConfig {
            |    const val DEBUG = false
            |    const val VERSION_NAME = "$appVersionName"
            |    const val VERSION_CODE = $appVersionCode
            |    const val LASTFM_API_KEY = "${lastFmKey.get()}"
            |    const val LASTFM_API_SECRET = "${lastFmSecret.get()}"
            |    const val DISCORD_APP_ID = "${discordAppId.get()}"
            |}
            |""".trimMargin(),
        )
    }
}

/*
 * otaudio, the desktop's sound output (native/otaudio.c on miniaudio), and otmedia, the
 * system's media controls (native/otmedia_win.c, otmedia_mac.m), built with this system's C
 * compiler: cc on Linux and macOS, MinGW's gcc on Windows. They go in the resources under
 * JNA's name for the system (linux-x86-64/libotaudio.so and so on), where
 * JNA finds it at run time. Without a compiler the app still builds and plays through Java
 * Sound; on CI a missing compiler fails the build, so no release ships without it.
 */
val nativeAudio = tasks.register("nativeAudio") {
    val audio = file("native/otaudio.c")
    val mediaWin = file("native/otmedia_win.c")
    val mediaMac = file("native/otmedia_mac.m")
    val header = rootProject.file("third_party/miniaudio/miniaudio.h")
    val out = layout.buildDirectory.dir("native-audio")
    inputs.files(audio, mediaWin, mediaMac, header)
    outputs.dir(out)
    // A build without a compiler leaves nothing here: tried again next time, not taken as done.
    outputs.upToDateWhen { out.get().asFile.walk().any { it.isFile } }
    doLast {
        val os = System.getProperty("os.name").lowercase()
        val arm = System.getProperty("os.arch").let { it == "aarch64" || it == "arm64" }
        val arch = if (arm) "aarch64" else "x86-64"
        val win = os.contains("win")
        val mac = os.contains("mac")
        val prefix = when { win -> "win32-$arch"; mac -> "darwin-$arch"; else -> "linux-$arch" }
        val dir = out.get().asFile.resolve(prefix).apply { deleteRecursively(); mkdirs() }
        fun lib(name: String) = dir.resolve(when { win -> "$name.dll"; mac -> "lib$name.dylib"; else -> "lib$name.so" }).absolutePath
        val compiler = if (win) "gcc" else "cc"
        val found = runCatching { ProcessBuilder(compiler, "--version").redirectErrorStream(true).start().apply { inputStream.readBytes() }.waitFor() == 0 }.getOrDefault(false)
        if (!found) {
            check(System.getenv("CI") == null) { "No C compiler ($compiler) to build the sound output" }
            logger.warn("No C compiler ($compiler): the desktop app plays through Java Sound only")
            return@doLast
        }
        val shared = when { win -> listOf("-shared", "-static-libgcc"); mac -> listOf("-dynamiclib"); else -> listOf("-shared", "-fPIC") }
        // The sound output, on miniaudio, everywhere.
        val builds = mutableListOf(
            listOf(compiler) + shared + listOf("-O2", "-fvisibility=hidden", "-I", header.parentFile.absolutePath, audio.absolutePath, "-o", lib("otaudio")) + when {
                win -> listOf("-lole32")
                mac -> listOf("-framework", "CoreFoundation", "-framework", "CoreAudio", "-framework", "AudioToolbox", "-lpthread", "-lm")
                else -> listOf("-ldl", "-lpthread", "-lm")
            },
        )
        // The system's media controls: SMTC on Windows, Now Playing on macOS. Linux's MPRIS is D-Bus, from Kotlin.
        if (win) builds += listOf(compiler) + shared + listOf("-O2", mediaWin.absolutePath, "-o", lib("otmedia"), "-lruntimeobject", "-lole32")
        if (mac) builds += listOf(compiler) + shared + listOf("-O2", "-fobjc-arc", "-fvisibility=hidden", mediaMac.absolutePath, "-o", lib("otmedia"),
            "-framework", "Foundation", "-framework", "AppKit", "-framework", "MediaPlayer")
        for (command in builds) {
            val process = ProcessBuilder(command).redirectErrorStream(true).start()
            val log = process.inputStream.bufferedReader().readText()
            check(process.waitFor() == 0) { "Building ${command.last { it.contains("otaudio") || it.contains("otmedia") }} failed:\n$log" }
            if (log.isNotBlank()) logger.info(log)
        }
    }
}

sourceSets {
    main {
        kotlin {
            srcDir(coreSources)
            srcDir(appSources)
            srcDir(generateBuildConfig)
            srcDir("src/shim/kotlin")
            include("com/opentune/desktop/**", "com/opentune/core/**", "shim/**")
            include(sharedFromCore.filter { it.endsWith(".kt") || it.endsWith("**") })
            include(sharedFromApp)
        }
        java {
            srcDir(coreSources)
            srcDir("src/shim/java")
            include("android/**", "org/schabi/newpipe/extractor/utils/JavaScript.java")
            include(sharedFromCore.filter { it.endsWith(".java") })
        }
        // The sound output library built for this system (nativeAudio, below), where JNA looks for it.
        resources.srcDir(nativeAudio)
    }
}

tasks.named<ProcessResources>("processResources") {
    from(rootProject.file("core/src/main/assets")) {
        include("i18n/*.json")
    }
    // The public key update checksum lists are signed with (docs/desktop-updates.md), when the
    // repository has it. Without it the app builds the same and only points to the release page.
    from(rootProject.file("keys")) {
        include("desktop-update-ed25519.pem")
        into("update")
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

// The system and processor, for FFmpeg's natives.
val nativePlatform = run {
    val os = System.getProperty("os.name").lowercase()
    val arm = System.getProperty("os.arch").let { it == "aarch64" || it == "arm64" }
    when {
        os.contains("win") -> "win"
        os.contains("mac") -> if (arm) "mac-aarch64" else "mac"
        else -> if (arm) "linux-aarch64" else "linux"
    }
}

/*
 * NewPipe as core strips it, less its JavaScript runner too: the desktop runs
 * YouTube's player code with its own, on GraalJS (src/shim/java).
 */
val newPipeForDesktop = tasks.register<Jar>("newPipeForDesktop") {
    archiveFileName.set("NewPipeExtractor-desktop.jar")
    destinationDirectory.set(layout.buildDirectory.dir("stripped-libs"))
    val stripped = rootProject.project(":core").tasks.named("stripNewPipeExtractorUtils")
    dependsOn(stripped)
    from(stripped.map { zipTree(it.outputs.files.singleFile) }) {
        exclude("org/schabi/newpipe/extractor/utils/JavaScript.class")
    }
}

// FFmpeg's natives, for this system.
val bytedecoPlatform = when (nativePlatform) {
    "win" -> "windows-x86_64"
    "mac" -> "macosx-x86_64"
    "mac-aarch64" -> "macosx-arm64"
    "linux-aarch64" -> "linux-arm64"
    else -> "linux-x86_64"
}

dependencies {
    // Models, lyrics parsing, album matching and room crypto, shared with the phone.
    implementation(project(":shared"))
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.11.0")

    implementation("io.ktor:ktor-client-core:3.5.2")
    implementation("io.ktor:ktor-client-okhttp:3.5.2")
    implementation("io.ktor:ktor-client-content-negotiation:3.5.2")
    implementation("io.ktor:ktor-serialization-kotlinx-json:3.5.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")

    // Stream addresses, as on the phone: NewPipe, with core's patched helper.
    implementation(files(newPipeForDesktop))
    implementation("com.github.TeamNewPipe:nanojson:e9d656ddb49a412a5a0a5d5ef20ca7ef09549996")
    implementation("org.jsoup:jsoup:1.22.2")
    implementation("com.google.code.findbugs:jsr305:3.0.2")
    implementation("com.google.protobuf:protobuf-javalite:4.35.0")
    // YouTube's player code runs on GraalJS, with Rhino as the fallback (see JavaScript.java).
    implementation("org.graalvm.polyglot:polyglot:24.1.2")
    implementation("org.graalvm.polyglot:js-community:24.1.2")
    implementation("org.mozilla:rhino:1.8.1")
    implementation("org.mozilla:rhino-engine:1.8.1")

    // Add-on responses (the shared protocol reads them with org.json, as on the phone),
    // FLAC decoding for lossless sources, and the QR code a phone scans to verify this computer.
    // The library (liked songs, playlists, every play) in SQLite.
    implementation("org.xerial:sqlite-jdbc:3.47.1.0")
    implementation("org.json:json:20240303")
    // Where the libraries' SLF4J logging goes: standard error, which desktop.log copies (Logging).
    implementation("org.slf4j:slf4j-simple:2.0.18")
    implementation("org.jflac:jflac-codec:1.5.2")
    implementation("com.google.zxing:core:3.5.4")
    // Windows' own frame and materials under the title bar the app draws: user32 and dwmapi, from Kotlin.
    implementation("net.java.dev.jna:jna:5.17.0")
    // Linux's media controls: MPRIS on the session bus (Mpris.kt), over the JDK's own Unix sockets.
    implementation("com.github.hypfvieh:dbus-java-core:5.2.2")
    implementation("com.github.hypfvieh:dbus-java-transport-native-unixsocket:5.2.2")
    // Windows data protection (DPAPI) for the vault key.
    implementation("net.java.dev.jna:jna-platform:5.17.0")

    // The phone's colour engine (schemes from a seed or the cover) and the blur behind its glass.
    implementation("com.materialkolor:material-kolor:4.0.0")
    implementation("dev.chrisbanes.haze:haze:1.7.1")

    implementation("io.coil-kt.coil3:coil-compose:3.0.4")
    implementation("io.coil-kt.coil3:coil-network-okhttp:3.0.4")

    // FFmpeg (through JavaCV) plays YouTube's Opus stream and any format a source gives,
    // with this system's natives only. JavaCV's other libraries (OpenCV and the rest) aren't needed.
    implementation("org.bytedeco:javacv:1.5.12") {
        listOf("opencv", "openblas", "flycapture", "libdc1394", "libfreenect", "libfreenect2", "librealsense", "librealsense2",
            "videoinput", "artoolkitplus", "flandmark", "leptonica", "tesseract").forEach { exclude(group = "org.bytedeco", module = it) }
    }
    implementation("org.bytedeco:ffmpeg:7.1.1-1.5.12")
    implementation("org.bytedeco:ffmpeg:7.1.1-1.5.12:$bytedecoPlatform")
    implementation("org.bytedeco:javacpp:1.5.12:$bytedecoPlatform")


    testImplementation("junit:junit:4.13.2")
}

tasks.test {
    // The live check runs only when asked: -Dopentune.live=true
    systemProperty("opentune.live", System.getProperty("opentune.live") ?: "false")
    // A key in memory, never this computer's keyring (see SecretVault).
    systemProperty("opentune.vault", "memory")
    // miniaudio's silent backend: the tests never open this computer's sound card.
    systemProperty("opentune.audio", "null")
    // What's learned from listens stays in memory: the tests never change this computer's taste model.
    systemProperty("opentune.learn", "memory")
    System.getProperty("opentune.video")?.let { systemProperty("opentune.video", it) }
    // Pictures of the window, drawn offscreen: -Dopentune.shots=/some/folder
    System.getProperty("opentune.shots")?.let { systemProperty("opentune.shots", it) }
    testLogging { showStandardStreams = true }
}

compose.desktop {
    application {
        mainClass = "com.opentune.desktop.MainKt"
        // A native crash's report beside the app (the portable folder), as hs_err_pid….log, rather
        // than wherever it happened to be started from; Java falls back to the temp folder if that can't be written.
        jvmArgs += listOf("-XX:ErrorFile=\$APPDIR/../hs_err_pid%p.log")
        nativeDistributions {
            // What each system's own installer tools make; the AppImage and the portable zip are wrapped
            // around createDistributable's app image by CI (see packaging/appimage.sh).
            targetFormats(TargetFormat.Msi, TargetFormat.Exe, TargetFormat.Dmg, TargetFormat.Deb, TargetFormat.Rpm)
            // The name people see: Start menu, Applications, the Linux menu. Called NepTune Classic so it
            // doesn't clash with the Electron app (web/desktop), which is plain NepTune. The ids below stay
            // OpenTune's, so installs over an OpenTune one upgrade it and keep its settings.
            packageName = "NepTune Classic"
            // Installers need MAJOR.MINOR.BUILD with MAJOR above 0; the app's own version shows inside.
            packageVersion = "1.0.$appVersionCode"
            description = "A music player for YouTube Music"
            vendor = "NepTune"
            // What jlink's scan suggests, plus scripting for Rhino, java.sql for the library, EC ciphers for HTTPS,
            // and jdk.security.auth, which D-Bus's sign-in (MPRIS on Linux) reads the user's id with.
            modules("java.instrument", "java.management", "java.net.http", "java.scripting", "java.sql", "jdk.crypto.ec", "jdk.dynalink", "jdk.httpserver", "jdk.jfr", "jdk.security.auth", "jdk.unsupported")
            macOS {
                iconFile.set(project.file("packaging/icons/AppIcon.icns"))
                bundleID = "com.opentune.desktop"
                // opentune:// links open in the app; macOS hands them over as Apple Events (DeepLinks).
                infoPlist {
                    extraKeysRawXml = """
                        <key>CFBundleURLTypes</key>
                        <array>
                            <dict>
                                <key>CFBundleURLName</key>
                                <string>com.opentune.desktop</string>
                                <key>CFBundleURLSchemes</key>
                                <array><string>opentune</string></array>
                            </dict>
                        </array>
                    """.trimIndent()
                }
            }
            windows {
                iconFile.set(project.file("packaging/icons/AppIcon.ico"))
                menuGroup = "NepTune"
                upgradeUuid = "6c1f6c2e-5a3b-4d34-9a51-0e9c1d8f2a71"
            }
            linux {
                iconFile.set(project.file("packaging/icons/AppIcon.png"))
                // The deb and rpm keep the old package name, so they upgrade an OpenTune install in place.
                packageName = "opentune"
                debMaintainer = "78946189+justshivv@users.noreply.github.com"
                rpmLicenseType = "GPL-3.0"
            }
        }
    }
}
