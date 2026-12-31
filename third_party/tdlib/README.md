# TDLib (Telegram Database Library)

The phone app's Telegram music source signs in to Telegram, reads the chats the listener picks
and streams their audio files through [TDLib](https://core.telegram.org/tdlib), Telegram's own
client library. The phone app carries it as a native library; the browser web player loads it as
WebAssembly (see "The web player" below); the desktop app uses the prebuilt TDLib npm package
(`web/desktop`). The TV and watch apps don't have Telegram.

Everything here is built from pinned sources. No prebuilt native code from a third party ships.

## What's built from where

| | Source | Pinned at | Licence |
|---|---|---|---|
| TDLib 1.8.70 | `https://github.com/tdlib/td` | commit `23383aef218a3123f02b744bfa91bde21056a814` | Boost Software License 1.0 |
| OpenSSL 3.5.9 (LTS) | `https://github.com/openssl/openssl` | tag `openssl-3.5.9`, commit `45e844fa2a14ec92d146bd8f5778ac130b6625fb` | Apache License 2.0 |
| SQLite with SQLCipher's encryption | inside TDLib's tree (`sqlite/`) | with TDLib | public domain; BSD-3-Clause (Zetetic) |
| Android NDK | Google's Android SDK | `27.2.12479018` | — |

`build-android.sh` fetches each repository with git (`git fetch --depth 1` of the commit, or of
the tag), and refuses to go on unless what arrived is exactly the pinned commit; git checks every
object it fetches against its hash, so the tree built is the tree committed. Nothing else is
downloaded. Each run resets both trees to the pin before building.

It then builds, per ABI (arm64-v8a, armeabi-v7a, x86_64; 32-bit x86 is left out, as no phone runs
on it):

1. TDLib's generated sources, with host tools from TDLib's own tree (`TD_GENERATE_SOURCE_FILES`,
   needs `gperf` and `php`), then TDLib's `SplitSource.php` so the biggest files compile in parts
   (about 2 GB of memory per job).
2. OpenSSL as static libraries (`no-shared no-tests no-apps no-docs no-module`) for Android API 26,
   the app's minSdk.
3. TDLib's `example/android` CMake project with `TD_ANDROID_JSON_JAVA=ON`: `libtdjsonjava.so`,
   TDLib's JSON interface over JNI (`example/java/td_jni.cpp`), OpenSSL and the C++ library linked
   in statically, thin LTO, stripped, 16 KB pages.

The libraries land in `third_party/tdlib/out/jniLibs/<abi>/` (not checked in) with `SHA256SUMS` and
`BUILD-INFO`; `app/build.gradle.kts` packages them from there. Build paths are mapped out of the
binaries (`-ffile-prefix-map`, and OpenSSL configured with a fixed `/opt/openssl` prefix and a
relative path to its sources), so the output doesn't depend on where it was built.

`java/org/drinkless/tdlib/JsonClient.java` is TDLib's own class that the library registers its
native methods on (`example/java/org/drinkless/tdlib/JsonClient.java` at the commit above,
unchanged). `build-android.sh --check-java` fetches TDLib at the pin and compares it, and CI runs
that check. The app speaks TDLib's JSON API through it with a small hand-written mapping
(`app/src/main/java/com/opentune/telegram/TdJson.kt`) of the few calls and types it uses; there
are no other bindings.

### How this differs from TDLib's example scripts

TDLib's `example/android/build-openssl.sh` downloads an OpenSSL release archive from GitHub
unchecked, and defaults to OpenSSL 1.1.1w. Here OpenSSL comes by git at a pinned commit, and it is
3.5.9 from the 3.5 long-term-support line: 1.1.1 has had no public security fixes since September
2023, and TDLib builds and links against OpenSSL 3 as is (its own script names 3.x as the
alternative). TDLib's `build-tdlib.sh` builds every host tool and all of TDLib for the host first;
here only the source generators are built for the host. The app's minSdk (26) is the API level, not
TDLib's default 16.

## Building

```
third_party/tdlib/build-android.sh                 # all three ABIs, 2 jobs
third_party/tdlib/build-android.sh --jobs 4 arm64-v8a
third_party/tdlib/build-android.sh --key           # what the output depends on (the CI cache key)
```

Needs git, cmake 3.22+, make, perl, php, gperf, a host C/C++ compiler and the NDK above (found
through `ANDROID_SDK_ROOT`, `ANDROID_HOME`, or `--sdk`). Sources and objects go to
`third_party/tdlib/.work` (or `--work`); an ABI whose library was built from the same key is skipped.
A first build of one ABI took 26 minutes with two jobs (arm64-v8a, OpenSSL included), peaking near 3 GB of memory while linking.

Without the libraries the app still compiles, its unit tests and lint run, and a local debug APK
builds, with Telegram shown as unavailable. A release APK or bundle (and, on CI or with
`-PrequireTdlib=true`, any APK) fails to build until all three are there, so nothing ships without
Telegram unnoticed.

## CI

`.github/workflows/tdlib.yml` runs the script and caches `third_party/tdlib/out` under the key
`--key` prints: the TDLib commit, the OpenSSL tag and commit, the NDK, the API level and the
script's own hash. A change to any of them builds again; otherwise the cached libraries are used. It
also runs `--check-java`, then hands the libraries on as the `tdlib-android` artifact. Every
workflow that builds the phone APK (CI, Test APK, Release, Prepare store package, Verified add-on
clients) calls it first and downloads the artifact into `third_party/tdlib/out`.

## The web player

The browser web player (`web/app`, served at `/Opentune/player/`) runs TDLib in the page:
TDLib compiled to WebAssembly with Emscripten, inside TDLib's own JavaScript wrapper, tdweb
(`example/web/tdweb`). The npm `tdweb` package isn't used; `build-web.sh` builds it all from the
same pinned TDLib commit.

| | Source | Pinned at |
|---|---|---|
| TDLib 1.8.70 and tdweb | `https://github.com/tdlib/td` | commit `23383aef218a3123f02b744bfa91bde21056a814` |
| OpenSSL 1.1.0l (inside the WebAssembly module) | `https://github.com/openssl/openssl` | tag `OpenSSL_1_1_0l` (tag object `76ad5a6b6e65ecda9b9002a0caeb8a776e4fb44c`), commit `7ea5bd2b52d0e81eaef3d109b3b12545306f201c` |
| Emscripten (emsdk) 3.1.1 | `docker.io/emscripten/emsdk:3.1.1` | image digest `sha256:9f13ed96cdc3ac4395aa0145187ca80f9d52976fe18207293e31f79e1d16a7b5` |
| tdweb's npm packages (webpack 4, babel, …) | the npm registry | TDLib's `example/web/tdweb/package-lock.json` at the commit above (integrity hashes) |

`build-web.sh` fetches TDLib and OpenSSL with git as `build-android.sh` does (refusing anything but
the pinned commits), then runs TDLib's own web scripts in `example/web`, unchanged:
`build-openssl.sh` (OpenSSL for `linux-generic32` with `emconfigure`), `build-tdlib.sh` (TDLib's
`td_wasm` target, `MinSizeRel`) and `copy-tdlib.sh` (into tdweb's `src/prebuilt/release`). Those
scripts refuse any Emscripten but 3.1.1 and the OpenSSL they build is the 1.1.0l they name; with
`--docker` (what CI uses) they run in the emsdk 3.1.1 image pulled by digest, with `gperf` added
from Ubuntu's signed archive. Emscripten's own ports (zlib) are checked by Emscripten against their
SHA-512.

What differs from TDLib's scripts:

- `build-openssl.sh` downloads `OpenSSL_1_1_0l.tar.gz` from GitHub unchecked unless the file is
  already there. `build-web.sh` puts it there first, made with `git archive` from the verified
  commit with the same top folder as GitHub's archive, so the script unpacks the checked tree.
- `build-tdweb.sh` runs `npm install --no-save`, which resolves versions anew. It isn't run:
  `build-web.sh` runs `npm ci --ignore-scripts` with TDLib's lockfile (every package as locked and
  checked by hash, no install scripts) and then `npm run build`, with
  `--openssl-legacy-provider` on node 17+ for webpack 4.
- `web/no-secret-chats.patch` changes one line of tdweb's worker: tdweb turns TDLib's secret chats
  on together with its database, and TDLib then accepts new secret chats by itself. NepTune only
  reads, so they stay off. The build stops if the patch doesn't apply.

The result goes to `third_party/tdlib/out-web` (not checked in): `tdweb.js`, its worker scripts and
TDLib's `.wasm` (named by content hash), with `manifest.json` (each file's name, size and SHA-256;
the player shows the total before anything is downloaded, and loads `tdweb.js` with that hash as
its Subresource Integrity), `SHA256SUMS` and `BUILD-INFO`.

```
third_party/tdlib/build-web.sh --docker --jobs 4   # needs docker, git, node 18+ and npm 7+
third_party/tdlib/build-web.sh                     # with emsdk 3.1.1 activated, cmake, make, gperf
third_party/tdlib/build-web.sh --key               # the CI cache key
```

In CI, `tdlib.yml` with `web: true` runs it (the `web` job), caches `out-web` under
`tdlib-web-<--key>` (the TDLib commit, the OpenSSL tag and commit, the emsdk version and image
digest, the patch's and the script's hashes) and hands the files on as the `tdlib-web` artifact. The
Website workflow (`pages.yml`) calls it, waits for it, and copies the artifact to
`site/player/tdlib/`, so the files are served at `https://justshivv.github.io/Opentune/player/tdlib/`.
The player fetches `tdlib/manifest.json` only when Telegram is opened, and `tdweb.js` (then the
worker and the `.wasm`) only once there are keys to start it; without the manifest, Telegram isn't
offered. A first build takes long and Pages runs cancel each other, so after changing a pin, run
"TDLib" by hand (Actions › TDLib › Run workflow, with `web` checked) on `main` to fill the cache.

## Updating

1. Pick the TDLib commit (a "Update version to …" commit on `master`) and, if needed, the next
   OpenSSL 3.5 tag; get the tag's commit with `git ls-remote --tags https://github.com/openssl/openssl`.
2. Change `TDLIB_COMMIT`, `OPENSSL_TAG` and `OPENSSL_COMMIT` in `build-android.sh`.
3. Copy `example/java/org/drinkless/tdlib/JsonClient.java` from the new TDLib commit into `java/`,
   and run `build-android.sh --check-java`.
4. Check td_api.tl at the new commit for changes to the calls and types `TdJson.kt` maps, and
   update the versions named here and in THIRD_PARTY_NOTICES.md.
5. For the web player, change `TDLIB_COMMIT` and `TDLIB_VERSION` in `build-web.sh` too, and
   `OPENSSL_TAG`, `OPENSSL_COMMIT` and `EMSDK_VERSION`/`EMSDK_IMAGE` to what the new commit's
   `example/web` scripts name (`emcc --check` and `OPENSSL=` there; the image digest from
   `docker buildx imagetools inspect emscripten/emsdk:<version>`). Remake
   `web/no-secret-chats.patch` if it no longer applies.
