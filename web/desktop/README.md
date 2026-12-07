# NepTune for desktop (Electron)

The web player (`web/app`) in its own window, for Windows, macOS and Linux. The Electron
main process does the work the browser extension does for the web player, over the same
bridge protocol (`web/shared/src/bridge`), so the player code is the same in both.

The Compose desktop app in `/desktop` is separate and unchanged.

## Running it

```sh
cd web
pnpm install
pnpm --filter @opentune/desktop start      # builds the player and the main process, then opens the window
pnpm --filter @opentune/desktop dev        # same, without rebuilding the player
pnpm --filter @opentune/desktop test       # unit tests (plain Node, no Electron needed)
pnpm --filter @opentune/desktop dist       # installers for this system, in web/desktop/release
```

Set `DISCORD_APP_ID` when building to give the Discord card an application of its own.
Without it, Settings › Discord asks for one.

## How it is put together

- `src/main/index.ts` opens the window and the tray. The page loads from `app://neptune/`,
  served from `dist/renderer` with a strict Content Security Policy (`serve.ts`).
- `src/preload/index.ts` exposes `window.neptuneDesktop`: the bridge's requests and events,
  and the tray's play/pause, next and previous. Nothing of Node or Electron reaches the page.
- `src/main/bridge.ts` answers the bridge's methods: YouTube Music requests, audio add-ons,
  lyrics, Discord, phone sign-in, and where sign-ins are kept.
- `src/main/netRules.ts` sets the headers the extension's network rules set: YouTube's
  Origin on InnerTube and googlevideo requests from the page, and the web player's origin
  on NepTune's own services.
- `src/main/youtube.ts` signs YouTube Music requests with the session the phone handed over.
  The account reading and request signing are the extension's own code (`extension/lib/ytAuthCore.ts`).

## Signing in

There is no Google sign-in page in the app. Settings › Sign in with your phone shows a QR
code; NepTune on the phone (Settings › Link a device › Computer) scans it and sends its
YouTube Music session over the home network, sealed with the key in the code
(`pairing.ts`, the same exchange as the TV and the Compose app). Nothing goes through a server.

The session is sealed with the system's keyring through Electron's `safeStorage`: Windows
data protection, the macOS Keychain, or the Secret Service on Linux. On a Linux desktop
without a keyring, nothing is written until the listener chooses between a file only their
user can read and signing in again after each start.

## Discord

The card goes through the Discord app on the same computer, over its local connection
(`discord-ipc-N`), as any Discord application does. No Discord account or token is involved.

## Differences from the web player with the extension

- No Spotify import.
- No lyrics from Genius, Musixmatch or PaxSenix's keyless route, and no Apple Music artist art:
  those read websites or Apple's web-player token.
- Requests made by the main process (sign-in, add-ons, lyrics) don't use the system proxy.
