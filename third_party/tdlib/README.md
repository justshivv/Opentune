# TDLib (Telegram Database Library)

The phone app's Telegram music source signs in to Telegram, reads the chats the listener picks
and streams their audio files through [TDLib](https://core.telegram.org/tdlib), Telegram's own
client library. Only the phone app carries it; the TV, watch and desktop apps don't.

## Where it comes from

A prebuilt artifact from Maven Central, pinned by exact version and checked by SHA-256 on every
build:

| | |
|---|---|
| Artifact | `dev.g000sha256:tdl-coroutines:18.0.0` (Android variant `tdl-coroutines-android-18.0.0.aar`) |
| What's in it | TDLib 1.8.70, commit [`23383aef218a3123f02b744bfa91bde21056a814`](https://github.com/tdlib/td/commit/23383aef218a3123f02b744bfa91bde21056a814), built with TDLib's own `TD_JSON_JAVA` JNI interface as `libtdjsonjava.so` for arm64-v8a, armeabi-v7a, x86 and x86_64; and the [tdl-coroutines](https://github.com/g000sha256/tdl-coroutines) Kotlin bindings over it (TDLib's JSON API as Kotlin classes) |
| Licences | TDLib: Boost Software License 1.0. tdl-coroutines: Apache License 2.0. TDLib links OpenSSL 1.1.1w statically (OpenSSL and SSLeay licences) and carries SQLite with SQLCipher's encryption (public domain; BSD-style) |
| AAR SHA-256 | `ccc89420c0c803a87e807b031ac8488066ce7c12f088f4c44926aa3fd80df211` |
| Signed by | Georgii Ippolitov, PGP key `59EE D3BB 0080 1E2B 8EE4 564B 792A DCB4 5B15 13AA` |

`gradle/verification-metadata.xml` holds the SHA-256 of the AAR and of its `.pom` and `.module`
files; Gradle refuses to build with any other bytes, and `app/build.gradle.kts` asks for
`strictly("18.0.0")`, so nothing can move it to another version unseen. Every other dependency is
left unverified, as before.

The sums were taken when the dependency was added and checked three ways: against the `.sha256`
files Maven Central publishes next to each file, against the same files on Google's mirror of
Maven Central, and against the publisher's detached PGP signatures (`.asc`), which verify with the
key above (published on keyserver.ubuntu.com).

The native library loads only when Telegram is first used, so a listener who never connects it
never runs TDLib.

## Why this and not a build from source

The most trustworthy option would be building TDLib from a pinned commit in CI. TDLib's Android
build (`example/android/build.sh`) compiles OpenSSL and TDLib for each processor, which takes well
over an hour on a CI runner, and its sources come from GitHub. The build machine this was set up on
can't reach GitHub's source archives, so a from-source build couldn't be run and checked here, and
an unchecked CI recipe would be worse than a checked artifact.

The artifact used is the next best thing: built from a named TDLib commit by a public, open-source
project, published to Maven Central with signatures, and pinned here by hash. The native library
it ships is TDLib's own JSON JNI interface (`org.drinkless.tdlib.JsonClient`), not a fork.

To move to a from-source build later: build TDLib at the commit above with
`example/android/build.sh` (or `-DTD_JSON_JAVA=ON` per ABI with the NDK), check the commit hash,
and put `libtdjsonjava.so` under `app/src/main/jniLibs/<abi>/`; the bindings can stay.

## Updating

1. Pick the new `tdl-coroutines` version and note the TDLib version and commit it states
   (`TdlClient.TDL_VERSION`, `TdlClient.TDL_GIT_COMMIT_HASH`).
2. Download the `.aar`, `.pom` and `.module` (and the root `tdl-coroutines` `.pom` and `.module`)
   with their `.asc` and `.sha256` from Maven Central; check `sha256sum` against the published sums
   and `gpg --verify` against the key above.
3. Put the new sums in `gradle/verification-metadata.xml` and the version in
   `app/build.gradle.kts` and here.

## Size

`libtdjsonjava.so` is 18.8 MB on arm64-v8a, 15.4 MB on armeabi-v7a and 22.0 MB on x86_64, stored
uncompressed in the APK like the app's other native libraries. The 32-bit x86 copy (23.9 MB) is
left out of the universal APK (`packaging.jniLibs.excludes` in `app/build.gradle.kts`): no phone
runs on it, and there Telegram says it isn't available.
