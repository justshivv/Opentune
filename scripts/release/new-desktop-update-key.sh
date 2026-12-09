#!/usr/bin/env bash
# Makes the Ed25519 key pair that signs the desktop apps' update checksum lists
# (see docs/desktop-updates.md). Run it on your own computer, not in CI.
set -euo pipefail
cd "$(dirname "$0")/../.."
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
umask 077
openssl genpkey -algorithm ed25519 -out "$work/private.pem"
mkdir -p keys
openssl pkey -in "$work/private.pem" -pubout -out keys/desktop-update-ed25519.pem
echo "Public key written to keys/desktop-update-ed25519.pem; commit it."
echo
echo "Paste everything below, BEGIN and END lines included, into the repository secret"
echo "DESKTOP_UPDATE_SIGNING_KEY (Settings > Secrets and variables > Actions). It isn't saved anywhere else."
echo
cat "$work/private.pem"
