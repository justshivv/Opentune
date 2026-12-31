# Desktop updates

> **Retired.** NepTune Classic, the Compose app in `desktop/`, is no longer built, released or given new features. The desktop app is the Electron one in `web/desktop`. The code stays here for reference.

Both desktop apps (NepTune Classic, the Kotlin app in `desktop/`, and NepTune, the Electron app
in `web/desktop/`) look for a newer GitHub release and can download and start its installer
from inside the app. Nothing downloaded runs unless it passes two checks.

## How an update is checked

1. The app reads the newest release from the GitHub API and compares its tag (`v1.2.0`) with
   its own version.
2. It downloads the release's checksum list and the list's signature:
   - NepTune Classic: `NepTune-Classic-<tag>-desktop-SHA256SUMS.txt` and `…-desktop-SHA256SUMS.txt.sig`
   - NepTune: `NepTune-desktop-<tag>-SHA256SUMS.txt` and `…-SHA256SUMS.txt.sig`
3. The signature is an Ed25519 signature over the list's exact bytes, base64 on one line. The
   app checks it with the public key built into it, `keys/desktop-update-ed25519.pem`.
4. It downloads the installer for this system and checks its SHA-256 against the signed list.

If the key isn't built in, the list has no signature, the signature is wrong, or the file's
SHA-256 doesn't match, the app doesn't run anything. It offers the release page instead.

## The signing key

The release workflows sign the checksum lists with the private key in the repository secret
`DESKTOP_UPDATE_SIGNING_KEY` (PEM). Without that secret the lists go up unsigned, and the
apps only point to the release page.

To make the key, on your own computer:

    scripts/release/new-desktop-update-key.sh

It writes `keys/desktop-update-ed25519.pem` (the public key, to commit) and prints the private
key once, to paste into the secret. Keep no other copy of the private key in the repository.
Builds made before the public key is committed can't install updates themselves.

To change the key, run the script again, commit the new public key and replace the secret.
Apps built with the old key then stop installing updates and point to the release page.

## What "install" does on each system

| | NepTune Classic | NepTune |
|---|---|---|
| Windows | runs `…-windows-x64-setup.exe`, then quits | runs `NepTune-<v>-win-<arch>.exe`, then quits |
| macOS | opens the `.dmg` for the person to drag in | opens the `.dmg` |
| Linux AppImage | replaces the AppImage it runs from, then restarts | the same |
| Linux .deb / .rpm | opens the `.deb` (or `.rpm` without dpkg) with the system's installer | opens the `.deb` (installed under `/opt` only) |

If the AppImage's folder can't be written to, the app shows the checked file in its folder
instead. A copy that wasn't installed from a release (NepTune Classic run from the source, NepTune run from an
unpacked folder) only offers the release page. Linux builds are x86_64 only, so other Linux
machines get the release page too.

## When it looks

NepTune Classic looks when it starts, at most every six hours, and from Settings → About. If
GitHub's API refuses (it allows 60 requests an hour from one address), it reads the version
from the release page's redirect and builds the file addresses from the names every release
uses. NepTune looks 15 seconds after it starts and then every six hours, unless "Check for
updates automatically" is off in Settings → About. A development run (`pnpm start`) never
looks by itself. Each look is one request to the GitHub API for the newest release. The
checksum list and its signature are fetched only when that release is newer.

## Names before 1.2.0

The Kotlin app was called OpenTune before 1.2.0, and its files were `OpenTune-<tag>-…`. From
1.2.0 they are `NepTune-Classic-<tag>-…`. Its installers keep OpenTune's ids (the Windows
upgrade code, the macOS bundle id, the `opentune` deb and rpm package), so installing 1.2.0
over an OpenTune install upgrades it and keeps its settings. On macOS the new app is
`NepTune Classic.app`; the old `OpenTune.app` stays in Applications until it's deleted.
