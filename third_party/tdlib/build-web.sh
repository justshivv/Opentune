#!/usr/bin/env bash
#
# Builds TDLib for the browser web player: TDLib compiled to WebAssembly and TDLib's own
# JavaScript wrapper around it (tdweb, td/example/web/tdweb), from pinned sources. TDLib and
# OpenSSL are fetched with git and checked by commit hash; then TDLib's own web scripts do the
# build (example/web/build-openssl.sh, build-tdlib.sh, copy-tdlib.sh) with the Emscripten they
# require (emsdk 3.1.1), and tdweb is bundled with the npm lockfile at that same TDLib commit.
# See README.md ("The web player") for what differs from TDLib's scripts and why.
#
#   third_party/tdlib/build-web.sh [--out DIR] [--work DIR] [--jobs N] [--docker]
#   third_party/tdlib/build-web.sh --key          # the cache key: sources, toolchain and this script
#
# The files land in <out> (default third_party/tdlib/out-web): tdweb.js, its worker scripts and
# TDLib's .wasm, with manifest.json (each file's name, size and SHA-256, which the player reads),
# SHA256SUMS and BUILD-INFO. Run again, it does nothing when <out> was built from the same key.
#
# --docker runs the Emscripten part in the emsdk 3.1.1 image, pulled by digest (needs docker);
# without it, emcc 3.1.1 must be on PATH (emsdk activated), with cmake, make, gperf and a host
# C/C++ compiler. Either way the tdweb bundle is made here, with node 18+ and npm 7+.

set -euo pipefail

TDLIB_REPO=https://github.com/tdlib/td.git
TDLIB_COMMIT=23383aef218a3123f02b744bfa91bde21056a814   # TDLib 1.8.70
TDLIB_VERSION=1.8.70
# The OpenSSL TDLib's example/web/build-openssl.sh builds (OPENSSL=OpenSSL_1_1_0l there): the
# version its build-tdlib.sh declares (-DOPENSSL_VERSION="1.1.0l"). It's compiled into the
# sandboxed WebAssembly module, where TDLib uses it only for its own MTProto cryptography.
OPENSSL_REPO=https://github.com/openssl/openssl.git
OPENSSL_TAG=OpenSSL_1_1_0l
OPENSSL_COMMIT=7ea5bd2b52d0e81eaef3d109b3b12545306f201c # the commit that tag names (tag object 76ad5a6b6e65)
EMSDK_VERSION=3.1.1                                     # what TDLib's web scripts check for (emcc --check)
EMSDK_IMAGE=docker.io/emscripten/emsdk:3.1.1@sha256:9f13ed96cdc3ac4395aa0145187ca80f9d52976fe18207293e31f79e1d16a7b5

HERE="$(cd "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
PATCH="$HERE/web/no-secret-chats.patch"
OUT="$HERE/out-web"
WORK="$HERE/.work-web"
JOBS=2
DOCKER=0
MODE=build

die() { echo "build-web.sh: $*" >&2; exit 1; }

while [ $# -gt 0 ]; do
  case "$1" in
    --out) OUT="$2"; shift 2 ;;
    --work) WORK="$2"; shift 2 ;;
    --jobs) JOBS="$2"; shift 2 ;;
    --docker) DOCKER=1; shift ;;
    --key) MODE=key; shift ;;
    -h|--help) sed -n '2,20p' "$0"; exit 0 ;;
    *) die "unknown argument: $1" ;;
  esac
done
case "$JOBS" in ''|*[!0-9]*) die "--jobs takes a number" ;; esac

# What the output depends on: the pinned sources, the toolchain image, the patch and this script.
key() {
  local script patch
  script="$(sha256sum "$HERE/build-web.sh" | cut -c1-16)"
  patch="$(sha256sum "$PATCH" | cut -c1-12)"
  echo "td-${TDLIB_COMMIT:0:12}-${OPENSSL_TAG}-${OPENSSL_COMMIT:0:12}-emsdk${EMSDK_VERSION}-${EMSDK_IMAGE##*sha256:}-p${patch}-${script}" | cut -c1-200
}

if [ "$MODE" = key ]; then key; exit 0; fi

export LC_ALL=C TZ=UTC SOURCE_DATE_EPOCH=1700000000
umask 022
mkdir -p "$WORK" "$OUT"
WORK="$(cd "$WORK" && pwd -P)"
OUT="$(cd "$OUT" && pwd -P)"
KEY="$(key)"

if [ -s "$OUT/manifest.json" ] && [ "$(cat "$OUT/.key" 2>/dev/null || true)" = "$KEY" ]; then
  echo "up to date ($KEY)"
  exit 0
fi

for tool in git node npm sha256sum tar gzip; do
  command -v "$tool" >/dev/null || die "needs $tool"
done
node_major="$(node -p 'process.versions.node.split(".")[0]')"
npm_major="$(npm --version | cut -d. -f1)"
[ "$node_major" -ge 18 ] || die "needs node 18 or later for the tdweb bundle (found $(node --version))"
[ "$npm_major" -ge 7 ] || die "needs npm 7 or later (TDLib's tdweb lockfile is version 3)"
if [ "$DOCKER" = 1 ]; then
  command -v docker >/dev/null || die "--docker needs docker"
else
  for tool in emcc emcmake emconfigure cmake make gperf cc c++; do
    command -v "$tool" >/dev/null || die "needs $tool (or pass --docker)"
  done
  emcc --check 2>&1 | grep -q " $EMSDK_VERSION " || die "needs emcc $EMSDK_VERSION (emsdk install $EMSDK_VERSION && emsdk activate $EMSDK_VERSION), or pass --docker"
fi

# Fetches [commit] of [repo] into [dir] by [ref], refuses anything else, and leaves the tree
# exactly as committed (what an earlier run built or patched is cleared).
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
WEB="$TD/example/web"
fetch "$TD" "$TDLIB_REPO" "$TDLIB_COMMIT" "$TDLIB_COMMIT"
fetch "$WORK/openssl" "$OPENSSL_REPO" "refs/tags/$OPENSSL_TAG" "$OPENSSL_COMMIT"

# TDLib's build-openssl.sh downloads $OPENSSL.tar.gz from GitHub, unchecked, unless it's already
# there: it's made here from the commit just verified, with the same top folder as GitHub's archive
# of that tag (openssl-OpenSSL_1_1_0l/), so the script unpacks the checked tree instead.
git -C "$WORK/openssl" archive --format=tar --prefix="openssl-$OPENSSL_TAG/" "$OPENSSL_COMMIT" | gzip -n > "$WEB/$OPENSSL_TAG.tar.gz"

# NepTune only reads: tdweb turns secret chats on with its database, and TDLib then accepts new
# secret chats by itself. The patch keeps them off; it must apply exactly, or nothing is built.
git -C "$TD" apply --check "$PATCH" || die "$PATCH doesn't apply to TDLib $TDLIB_COMMIT"
git -C "$TD" apply "$PATCH"
grep -q 'query.use_secret_chats = false;' "$WEB/tdweb/src/worker.js" || die "secret chats are still on in tdweb's worker"

echo "TDLib ${TDLIB_COMMIT:0:12} to WebAssembly (emsdk $EMSDK_VERSION), OpenSSL $OPENSSL_TAG"
# TDLib's own scripts, unchanged: OpenSSL, then TDLib's td_wasm, then both copied into tdweb.
WASM_STEPS='sh ./build-openssl.sh && sh ./build-tdlib.sh && sh ./copy-tdlib.sh'
if [ "$DOCKER" = 1 ]; then
  docker pull -q "$EMSDK_IMAGE" >/dev/null
  # Same paths inside as out, so TDLib's realpath-based script finds everything; files are handed
  # back to this user at the end. gperf is the one tool TDLib's generators need that the image lacks.
  docker run --rm --user 0:0 \
    -v "$WORK:$WORK" -w "$WEB" \
    -e CMAKE_BUILD_PARALLEL_LEVEL="$JOBS" -e LC_ALL=C -e TZ=UTC -e SOURCE_DATE_EPOCH \
    -e HOST_IDS="$(id -u):$(id -g)" -e WASM_STEPS="$WASM_STEPS" \
    "$EMSDK_IMAGE" bash -euo pipefail -c '
      trap "chown -R \"\$HOST_IDS\" \"$PWD\"" EXIT
      apt-get -qq update >/dev/null
      DEBIAN_FRONTEND=noninteractive apt-get -qq install -y --no-install-recommends gperf >/dev/null
      git config --global --add safe.directory "*"
      eval "$WASM_STEPS"'
else
  (cd "$WEB" && export CMAKE_BUILD_PARALLEL_LEVEL="$JOBS" && eval "$WASM_STEPS")
fi
for f in td_wasm.js td_wasm.wasm; do
  [ -s "$WEB/tdweb/src/prebuilt/release/$f" ] || die "TDLib's build left no $f"
done

echo "tdweb (TDLib's JavaScript wrapper)"
# TDLib's build-tdweb.sh runs `npm install --no-save`, which resolves versions anew. Here it's
# `npm ci` with TDLib's own package-lock.json at the pinned commit: every package exactly as
# locked and checked against its integrity hash, and no install scripts run.
(
  cd "$WEB/tdweb"
  [ -f package-lock.json ] || die "TDLib's tdweb has no package-lock.json at $TDLIB_COMMIT"
  npm ci --ignore-scripts --no-audit --no-fund --loglevel=error
  # webpack 4 hashes with md4, which OpenSSL 3 (node 17+) has only in its legacy provider.
  if [ "$node_major" -ge 17 ]; then export NODE_OPTIONS="${NODE_OPTIONS:+$NODE_OPTIONS }--openssl-legacy-provider"; fi
  npm run build --silent
)
DIST="$WEB/tdweb/dist"
[ -s "$DIST/tdweb.js" ] || die "tdweb's build left no tdweb.js"
[ -z "$(find "$DIST" -mindepth 1 -type d)" ] || die "tdweb's build has folders; the player expects its files side by side"

find "$OUT" -mindepth 1 -delete
cp "$DIST"/* "$OUT"/

# What the player reads before loading anything (web/app/src/telegram/manifest.ts): the entry
# script, and every file's size and hash (their total is what a first visit downloads).
node - "$OUT" "$TDLIB_VERSION" "$TDLIB_COMMIT" <<'JS'
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const [dir, tdlib, commit] = process.argv.slice(2);
const files = fs
  .readdirSync(dir)
  .sort()
  .map((name) => {
    const bytes = fs.readFileSync(path.join(dir, name));
    return { name, bytes: bytes.length, sha256: crypto.createHash('sha256').update(bytes).digest('hex') };
  });
if (!files.some((f) => f.name === 'tdweb.js')) throw new Error('no tdweb.js');
if (!files.some((f) => f.name.endsWith('.wasm'))) throw new Error('no TDLib .wasm');
if (!files.some((f) => f.name.endsWith('.worker.js'))) throw new Error("no tdweb worker");
const bytes = files.reduce((n, f) => n + f.bytes, 0);
fs.writeFileSync(path.join(dir, 'manifest.json'), JSON.stringify({ tdlib, commit, entry: 'tdweb.js', bytes, files }, null, 2) + '\n');
JS

sums="$(cd "$OUT" && find . -maxdepth 1 -type f ! -name SHA256SUMS ! -name BUILD-INFO ! -name .key | sed 's|^\./||' | sort | xargs sha256sum)"
printf '%s\n' "$sums" > "$OUT/SHA256SUMS"
{
  echo "TDLib $TDLIB_VERSION $TDLIB_REPO $TDLIB_COMMIT (patched: $(basename "$PATCH"))"
  echo "OpenSSL $OPENSSL_REPO $OPENSSL_TAG $OPENSSL_COMMIT"
  echo "Emscripten $EMSDK_VERSION $( [ "$DOCKER" = 1 ] && echo "$EMSDK_IMAGE" || echo "(local emsdk)")"
  echo "tdweb bundled with node $(node --version), npm $(npm --version), TDLib's package-lock.json"
  echo "key $KEY"
} > "$OUT/BUILD-INFO"
echo "$KEY" > "$OUT/.key"
cat "$OUT/SHA256SUMS"
