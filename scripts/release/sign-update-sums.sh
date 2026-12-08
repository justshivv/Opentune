#!/usr/bin/env bash
# Signs a desktop release's checksum list for the apps' in-app updates (docs/desktop-updates.md):
# writes <list>.sig, the list's Ed25519 signature in base64, and checks it against the public
# key committed in keys/. Does nothing when DESKTOP_UPDATE_SIGNING_KEY isn't set.
# Usage: sign-update-sums.sh <SHA256SUMS file> <repository root>
set -euo pipefail
sums="$1"
root="$2"
if [ -z "${DESKTOP_UPDATE_SIGNING_KEY:-}" ]; then
  echo "No DESKTOP_UPDATE_SIGNING_KEY: $sums goes up unsigned, and the apps will only point to the release page."
  exit 0
fi
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
umask 077
printf '%s\n' "$DESKTOP_UPDATE_SIGNING_KEY" > "$work/key.pem"
openssl pkeyutl -sign -rawin -inkey "$work/key.pem" -in "$sums" -out "$work/sig.bin"
public="$root/keys/desktop-update-ed25519.pem"
if [ -f "$public" ]; then
  # A secret that doesn't match the key the apps carry would make every update fail.
  openssl pkeyutl -verify -pubin -inkey "$public" -rawin -in "$sums" -sigfile "$work/sig.bin"
else
  echo "keys/desktop-update-ed25519.pem isn't committed: apps built from this commit can't check the signature."
fi
base64 -w0 "$work/sig.bin" > "$sums.sig"
echo "Signed $sums"
