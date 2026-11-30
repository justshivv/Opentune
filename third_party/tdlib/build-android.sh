#!/usr/bin/env bash
#
# Builds TDLib's JSON JNI library (libtdjsonjava.so) for the phone app, from pinned sources:
# TDLib at one commit and OpenSSL at one tag, both fetched with git and checked by commit hash
# before anything is built. Nothing else is downloaded. Adapted from TDLib's own
# example/android/build-openssl.sh and build-tdlib.sh (see README.md for what differs and why).
#
#   third_party/tdlib/build-android.sh [--out DIR] [--work DIR] [--jobs N] [--sdk DIR] [ABI...]
#   third_party/tdlib/build-android.sh --key          # the cache key: sources, toolchain and this script
#   third_party/tdlib/build-android.sh --check-java   # the checked-in JsonClient.java is TDLib's at the pin
#
# ABIs default to arm64-v8a armeabi-v7a x86_64. The libraries land in
# <out>/jniLibs/<abi>/libtdjsonjava.so (default third_party/tdlib/out, which the app build reads),
# with SHA256SUMS next to them. Run again, it rebuilds only an ABI whose library is missing or was
# built from other sources; the sources are fetched once into <work> and reset to the pin each run.
#
# Needs: git, cmake (3.22+), make, perl, php, gperf, a host C/C++ compiler, and the Android NDK
# below in the SDK (ANDROID_SDK_ROOT, ANDROID_HOME, or --sdk). TDLib's biggest files are split
# first (its SplitSource.php) so a build fits in about 2 GB of memory per job.

set -euo pipefail

TDLIB_REPO=https://github.com/tdlib/td.git
TDLIB_COMMIT=23383aef218a3123f02b744bfa91bde21056a814   # TDLib 1.8.70
OPENSSL_REPO=https://github.com/openssl/openssl.git
OPENSSL_TAG=openssl-3.5.9
OPENSSL_COMMIT=45e844fa2a14ec92d146bd8f5778ac130b6625fb # the commit that tag names
NDK_VERSION=27.2.12479018
ANDROID_API=26                                          # the app's minSdk

HERE="$(cd "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
OUT="$HERE/out"
WORK="$HERE/.work"
JOBS=2
SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
ABIS=()
MODE=build

die() { echo "build-android.sh: $*" >&2; exit 1; }

while [ $# -gt 0 ]; do
  case "$1" in
    --out) OUT="$2"; shift 2 ;;
    --work) WORK="$2"; shift 2 ;;
    --jobs) JOBS="$2"; shift 2 ;;
    --sdk) SDK="$2"; shift 2 ;;
    --key) MODE=key; shift ;;
    --check-java) MODE=check-java; shift ;;
    -h|--help) sed -n '2,20p' "$0"; exit 0 ;;
    arm64-v8a|armeabi-v7a|x86_64) ABIS+=("$1"); shift ;;
    *) die "unknown argument: $1 (32-bit x86 isn't built: no phone runs on it)" ;;
  esac
done
[ ${#ABIS[@]} -gt 0 ] || ABIS=(arm64-v8a armeabi-v7a x86_64)

# What the output depends on: the pinned sources, the NDK and API level, and this script.
key() {
  local script
  script="$(sha256sum "$HERE/build-android.sh" | cut -c1-16)"
  echo "td-${TDLIB_COMMIT:0:12}-${OPENSSL_TAG}-${OPENSSL_COMMIT:0:12}-ndk${NDK_VERSION}-api${ANDROID_API}-${script}"
}

if [ "$MODE" = key ]; then key; exit 0; fi

export LC_ALL=C TZ=UTC SOURCE_DATE_EPOCH=1700000000
umask 022
mkdir -p "$WORK" "$OUT/jniLibs"
WORK="$(cd "$WORK" && pwd -P)"
OUT="$(cd "$OUT" && pwd -P)"

# Fetches [commit] of [repo] into [dir] by [ref], refuses anything else, and leaves the tree
# exactly as committed (generated files and split sources from an earlier run are cleared).
fetch() {
  local dir="$1" repo="$2" ref="$3" commit="$4" got
  if [ ! -d "$dir/.git" ]; then
    git init -q "$dir"
    git -C "$dir" remote add origin "$repo"
  fi
  if [ "$(git -C "$dir" rev-parse -q --verify 'HEAD^{commit}' 2>/dev/null || true)" != "$commit" ]; then
    echo "Fetching $repo $ref"
    git -C "$dir" fetch -q --depth 1 --no-tags origin "$ref"
    got="$(git -C "$dir" rev-parse 'FETCH_HEAD^{commit}')"
    [ "$got" = "$commit" ] || die "$repo $ref is commit $got, not the pinned $commit"
    git -C "$dir" -c advice.detachedHead=false checkout -q --force "$commit"
  fi
  [ "$(git -C "$dir" rev-parse 'HEAD^{commit}')" = "$commit" ] || die "$dir isn't at $commit"
  git -C "$dir" reset -q --hard "$commit"
  git -C "$dir" clean -q -f -d -x
}

TD="$WORK/td"
JAVA_REL=java/org/drinkless/tdlib/JsonClient.java

if [ "$MODE" = check-java ]; then
  fetch "$TD" "$TDLIB_REPO" "$TDLIB_COMMIT" "$TDLIB_COMMIT"
  cmp -s "$TD/example/$JAVA_REL" "$HERE/$JAVA_REL" || die "$HERE/$JAVA_REL differs from TDLib's at $TDLIB_COMMIT"
  echo "JsonClient.java matches TDLib at $TDLIB_COMMIT"
  exit 0
fi

[ -n "$SDK" ] || die "set ANDROID_SDK_ROOT or pass --sdk"
NDK="$SDK/ndk/$NDK_VERSION"
[ -d "$NDK" ] || die "NDK $NDK_VERSION isn't installed in $SDK"
case "$(uname -s)" in
  Linux) HOST_TAG=linux-x86_64 ;;
  Darwin) HOST_TAG=darwin-x86_64 ;;
  *) die "builds on Linux or macOS only" ;;
esac
TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/$HOST_TAG"
SYSROOT="$TOOLCHAIN/sysroot"
for tool in git cmake make perl php gperf cc c++; do
  command -v "$tool" >/dev/null || die "needs $tool"
done
NINJA="$(command -v ninja || true)"
[ -n "$NINJA" ] || NINJA="$SDK/cmake/3.22.1/bin/ninja"
[ -x "$NINJA" ] || die "needs ninja (or the SDK's cmake 3.22.1)"

KEY="$(key)"
todo=()
for abi in "${ABIS[@]}"; do
  if [ -f "$OUT/jniLibs/$abi/libtdjsonjava.so" ] && [ "$(cat "$OUT/jniLibs/$abi/.key" 2>/dev/null || true)" = "$KEY" ]; then
    echo "$abi: up to date ($KEY)"
  else
    todo+=("$abi")
  fi
done

if [ ${#todo[@]} -gt 0 ]; then
  fetch "$TD" "$TDLIB_REPO" "$TDLIB_COMMIT" "$TDLIB_COMMIT"
  fetch "$WORK/openssl" "$OPENSSL_REPO" "refs/tags/$OPENSSL_TAG" "$OPENSSL_COMMIT"

  # Build paths are kept out of the libraries, so where it was built doesn't change them.
  MAP="-ffile-prefix-map=$WORK=/tdlib -ffile-prefix-map=$NDK=/ndk"

  echo "Generating TDLib's sources (host tools)"
  rm -rf "$WORK/host"
  cmake -S "$TD" -B "$WORK/host" -DCMAKE_BUILD_TYPE=Release -DTD_GENERATE_SOURCE_FILES=ON >/dev/null
  cmake --build "$WORK/host" --parallel "$JOBS" >/dev/null
  # TDLib's own memory saver: its largest files compiled in parts.
  (cd "$TD" && php SplitSource.php >/dev/null)
fi

for abi in ${todo[@]+"${todo[@]}"}; do
  case "$abi" in
    arm64-v8a)   target=android-arm64 ;;
    armeabi-v7a) target=android-arm ;;
    x86_64)      target=android-x86_64 ;;
  esac

  echo "$abi: OpenSSL $OPENSSL_TAG"
  ossl_build="$WORK/openssl-build/$abi"
  ossl_root="$WORK/openssl-install/$abi"
  # OpenSSL keeps its install paths and compiler flags as strings in the library: a fixed prefix
  # (installed under DESTDIR) and a relative path to its sources keep the build machine's out.
  ossl="$ossl_root/opt/openssl"
  rm -rf "$ossl_build" "$ossl_root"
  mkdir -p "$ossl_build"
  (
    cd "$ossl_build"
    export ANDROID_NDK_ROOT="$NDK" PATH="$TOOLCHAIN/bin:$PATH"
    perl ../../openssl/Configure "$target" -U__ANDROID_API__ -D__ANDROID_API__=$ANDROID_API \
      no-shared no-tests no-apps no-docs no-module \
      --prefix=/opt/openssl --openssldir=/opt/openssl/ssl --libdir=lib \
      -ffunction-sections -fdata-sections >/dev/null
    make -s -j"$JOBS" build_libs >/dev/null
    make -s install_dev DESTDIR="$ossl_root" >/dev/null
  )

  echo "$abi: TDLib ${TDLIB_COMMIT:0:12}"
  # Android's own libz.so, named outright. Left to find_package, CMake 4 picks the NDK's static
  # libz.a, whose LTO objects clash with TDLib's ThinLTO at link time (CMake 3.28 picked the .so).
  case "$abi" in
    arm64-v8a) triple=aarch64-linux-android ;;
    armeabi-v7a) triple=arm-linux-androideabi ;;
    x86_64) triple=x86_64-linux-android ;;
  esac
  [ -f "$SYSROOT/usr/lib/$triple/$ANDROID_API/libz.so" ] || die "no libz.so for $abi in the NDK"
  build="$WORK/build-$abi"
  rm -rf "$build"
  cmake -S "$TD/example/android" -B "$build" -G Ninja -DCMAKE_MAKE_PROGRAM="$NINJA" \
    -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI="$abi" -DANDROID_PLATFORM="android-$ANDROID_API" -DANDROID_STL=c++_static \
    -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON \
    -DCMAKE_BUILD_TYPE=RelWithDebInfo \
    -DOPENSSL_ROOT_DIR="$ossl" -DOPENSSL_USE_STATIC_LIBS=TRUE \
    -DZLIB_INCLUDE_DIR="$SYSROOT/usr/include" -DZLIB_LIBRARY="$SYSROOT/usr/lib/$triple/$ANDROID_API/libz.so" \
    -DTD_ANDROID_JSON_JAVA=ON -DTD_ENABLE_PCH=ON \
    -DCMAKE_C_FLAGS="$MAP" -DCMAKE_CXX_FLAGS="$MAP" \
    -DCMAKE_SHARED_LINKER_FLAGS="-Wl,--thinlto-jobs=$JOBS -Wl,-z,max-page-size=16384" >/dev/null
  cmake --build "$build" --target tdjni --parallel "$JOBS"

  mkdir -p "$OUT/jniLibs/$abi"
  cp "$build/libtdjsonjava.so" "$OUT/jniLibs/$abi/libtdjsonjava.so"
  echo "$KEY" > "$OUT/jniLibs/$abi/.key"
  rm -rf "$ossl_build"
done

(cd "$OUT/jniLibs" && find . -name libtdjsonjava.so | sort | xargs sha256sum > "$OUT/SHA256SUMS")
{
  echo "TDLib $TDLIB_REPO $TDLIB_COMMIT"
  echo "OpenSSL $OPENSSL_REPO $OPENSSL_TAG $OPENSSL_COMMIT"
  echo "NDK $NDK_VERSION, android-$ANDROID_API, c++_static"
  echo "key $KEY"
} > "$OUT/BUILD-INFO"
cat "$OUT/SHA256SUMS"
