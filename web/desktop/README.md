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
Without it, Settings › Discord asks for one. Set `LASTFM_API_KEY` and `LASTFM_API_SECRET`
to give Last.fm sign-in NepTune's own application; without them, Settings asks for the
listener's own key and secret.

## How it is put together

- `src/main/index.ts` opens the window and the tray. The page loads from `app://neptune/`,
  served from `dist/renderer` with a strict Content Security Policy (`serve.ts`).
- `src/preload/index.ts` exposes `window.neptuneDesktop`: the bridge's requests and events,
  and the tray's play/pause, next and previous. Nothing of Node or Electron reaches the page.
- `src/main/bridge.ts` answers the bridge's methods: YouTube Music requests, audio add-ons,
  lyrics, Spotify, Last.fm, Discord, phone sign-in, and where sign-ins are kept.
- `src/main/proxy.ts` sends the main process's own requests the way the system's proxy
  settings say (asking the session, so PAC scripts count), as Chromium does for the page.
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

## Spotify

Settings › Spotify › Sign In opens Spotify's own sign-in page in a separate window, on a
throwaway session. Once Spotify signs you in there, NepTune keeps the `sp_dc` session cookie
sealed in the vault, closes the window and wipes its storage. Import then works as it does with
the extension (`extension/lib/spotifyCore.ts`). Google's sign-in may refuse an embedded
window; Spotify's own email and password work. Sign Out forgets the session on this computer.

## Last.fm

Sign in on last.fm in your browser (Last.fm's desktop flow: NepTune never sees the password),
or tick Last.fm on the phone when it signs this computer in, and the phone hands over its own
Last.fm sign-in. The page counts what's heard (half the song or four minutes, never under 30
seconds); the main process signs and sends, keeping a queue of up to 500 until Last.fm takes it.

## Discord

The card goes through the Discord app on the same computer, over its local connection
(`discord-ipc-N`), as any Discord application does. No Discord account or token is involved.

## Differences from the web player with the extension

- Lyric sites and Apple Music's pages are reached without asking, as the phone app reaches them.
- Discord presence goes through the Discord app on this computer, with no account token.
- Spotify signs in in its own window rather than using the browser's session.
- Last.fm is only in the desktop app.
