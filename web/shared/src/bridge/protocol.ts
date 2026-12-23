/**
 * The page ↔ extension contract (build prompt §4.2).
 *
 * Every call is a typed request/response pair inside a versioned envelope.
 * Credentials never cross this boundary: the extension sends results only,
 * never cookies or tokens.
 */

/** Bumped on any breaking change to an envelope or a method's shape. */
export const BRIDGE_PROTOCOL = 1;

/** Tags every window message so the relay ignores everything else on the page. */
export const BRIDGE_CHANNEL = 'opentune-bridge';

/** The long-lived port the extension pushes `BridgeEvent`s on. */
export const EVENTS_PORT = 'opentune-events';

/** What the installed extension can do; `ping` reports it. */
export type Capability =
  | 'yt'
  | 'yt.auth'
  | 'yt.stats'
  | 'addon'
  | 'lyrics'
  | 'spotify'
  | 'discord'
  | 'discord.phone'
  /** The desktop app: YouTube Music sign-in by scanning a code with the phone (`desktop.phoneSignIn`). */
  | 'desktop.phone'
  /** The desktop app: where sign-ins are kept (`desktop.vault`). */
  | 'desktop.vault'
  /** Discord presence through the Discord app on this computer, with no account token. */
  | 'discord.local'
  /** The desktop app: Last.fm scrobbling (`lastfm.*`). */
  | 'lastfm'
  /** The desktop app: finds, checks and installs its own updates (`desktop.update*`). */
  | 'desktop.update'
  /** The desktop app: music from the listener's Telegram chats, read-only (`telegram.*`). */
  | 'telegram'
  /** The desktop app: opt-in loopback-only HTTP control API (`desktop.localApi*`). */
  | 'desktop.localApi';

export type BrowserFamily = 'chromium' | 'firefox';

/** A plain HTTP exchange, serialisable across the message channel. */
export interface HttpRequest {
  url: string;
  method?: 'GET' | 'POST' | 'HEAD';
  headers?: Record<string, string>;
  /** Text bodies as-is; binary bodies base64-encoded with `bodyEncoding: 'base64'`. */
  body?: string;
  bodyEncoding?: 'text' | 'base64';
}

export interface HttpResponse {
  status: number;
  headers: Record<string, string>;
  /** UTF-8 text, or base64 when `bodyEncoding` is `'base64'`. */
  body: string;
  bodyEncoding: 'text' | 'base64';
  /** The final URL after redirects. */
  url: string;
}

/** One identity requests can act as: a Google login's own channel, or one of its brand channels. */
export interface YtChannel {
  /** Opaque and stable: what `yt.selectChannel` takes. */
  id: string;
  name: string;
  /** The @handle or byline YouTube shows under the name. */
  handle: string | null;
  avatarUrl: string | null;
  /** A brand channel (sent as `X-Goog-PageId`) rather than the login's own. */
  brand: boolean;
}

/** A Google login in the browser's cookie jar, as `X-Goog-AuthUser` addresses it. */
export interface YtAccount {
  authUser: string;
  name: string;
  email: string | null;
  avatarUrl: string | null;
  channels: YtChannel[];
}

/**
 * Who signed-in YouTube requests act as. Names and pictures only: the
 * cookies and the signature never leave the extension.
 */
export interface YtAuthState {
  /** The browser holds a YouTube session (a SAPISID cookie). */
  browserSignedIn: boolean;
  /** The user lets OpenTune use it; "Disconnect" turns this off without signing out of Google. */
  connected: boolean;
  /** True when signed-in requests will be made: signed in, connected, and a channel chosen. */
  signedIn: boolean;
  accounts: YtAccount[];
  /** The channel in use, from `accounts`; null when not signed in. */
  active: (YtChannel & { authUser: string }) | null;
  /** Signed in to the browser but no account could be read: what YouTube answered, for display. */
  problem: string | null;
  /**
   * Set with `problem` when the failure looks passing (YouTube was slow, busy
   * or unreachable), so asking again soon may work; false when YouTube's
   * answer was clear. Extensions before 0.2.1 leave it out.
   */
  retryable?: boolean;
  /** How long YouTube asked to wait (Retry-After), when it said, in ms. */
  retryAfterMs?: number | null;
}

/** The browser's open.spotify.com session, as OpenTune may use it (prompt §7.1). Names only, never tokens. */
export interface SpotifyAuthState {
  /** The browser holds a Spotify session (an `sp_dc` cookie). */
  browserSignedIn: boolean;
  /** "Disconnect" turns this off without signing out of Spotify. */
  connected: boolean;
  /** A token was minted for the account: library, playlists and canvas will work. */
  signedIn: boolean;
  user: { name: string; avatarUrl: string | null } | null;
  /** Signed in to the browser but no token came back: what went wrong, for display. */
  problem: string | null;
}

/** A playlist in the Spotify library; `id` is `liked` for Liked Songs. */
export interface SpotifyPlaylist {
  id: string;
  name: string;
  owner: string | null;
  imageUrl: string | null;
}

export interface SpotifyTrack {
  /** The Spotify track id (base-62). */
  id: string;
  title: string;
  /** Credited artists, comma-separated. */
  artist: string;
  album: string | null;
  durationMs: number;
  imageUrl: string | null;
}

/** One page of a Spotify list: `raw` counts the entries before filtering, which is what advances the offset. */
export interface SpotifyPage<T> {
  items: T[];
  total: number;
  raw: number;
}

/** Discord rich presence (prompt §7.2), when the build includes it. */
export interface DiscordState {
  /** This build can publish a presence at all (the DISCORD_PRESENCE flag). */
  available: boolean;
  /** An account is connected (its token is held by the extension). */
  connected: boolean;
  /** The user turned presence on. */
  enabled: boolean;
  user: { name: string; username: string; avatarUrl: string | null } | null;
  gateway: 'off' | 'connecting' | 'ready' | 'error';
  problem: string | null;
}

/** What the card shows, and how (DiscordRPC.updateSong's options). */
export interface DiscordPresenceOptions {
  activityType: 'listening' | 'playing' | 'watching' | 'competing';
  /** Discord status while listening. */
  status: 'online' | 'idle' | 'dnd' | 'invisible';
  /** Lead with the song title rather than the artist in member lists. */
  useDetails: boolean;
  /** Replaces "OpenTune" after "Listening to"; empty keeps it. */
  activityName: string;
  button1Text: string;
  button1Visible: boolean;
  button2Text: string;
  button2Visible: boolean;
}

/** The track being played, as the page reports it. */
export interface DiscordNowPlaying {
  videoId: string;
  title: string;
  artist: string;
  album: string | null;
  artworkUrl: string | null;
  positionMs: number;
  durationMs: number;
  playbackRate: number;
}

/** "Sign in with your phone" in the desktop app, as the page shows it. */
export type PhoneSignInState =
  | { step: 'idle' }
  /** Showing [link] as a QR code until the phone connects; [host] is this computer's address, for the words under it. */
  | { step: 'code'; link: string; host: string; expiresInMs: number }
  /** Signed in; [lastfm] when the phone also handed over its Last.fm sign-in and it was kept. */
  | { step: 'done'; lastfm?: boolean }
  | { step: 'failed'; reason: 'no-network' | 'expired' | 'wrong-code' | 'bad-session' | 'too-many-tries' | 'stopped' | 'internal' };

/** Where the desktop app keeps sign-ins (vault.ts in web/desktop). */
export interface VaultInfo {
  /** `keystore`: sealed by the system's keyring. Without one: `plain` or `session` as the listener chose, `undecided` until then. */
  mode: 'keystore' | 'plain' | 'session' | 'undecided';
  backend: string;
}

/** Last.fm in the desktop app, as the page shows it. Names only: the session key and secret stay in the app. */
export interface LastFmState {
  /** Whether there's a Last.fm application to sign in with: this build's own, or the listener's key and secret. */
  canSignIn: boolean;
  /** Whether this build carries NepTune's own Last.fm application. */
  buildHasKeys: boolean;
  /** The listener's own application's API key (not its secret), or empty. */
  ownKey: string;
  signedIn: boolean;
  user: string | null;
  scrobbling: boolean;
  /** Waiting for the listener to allow NepTune on last.fm, in their browser. */
  waiting: boolean;
  /** Scrobbles kept until Last.fm takes them. */
  queued: number;
  problem: string | null;
}

/** A song as Last.fm takes it. [artist] as the player shows it; the app keeps the main artist alone. */
export interface LastFmTrack {
  artist: string;
  track: string;
  album: string | null;
  durationS: number | null;
}

/**
 * The desktop app's own updates (docs/desktop-updates.md). `installable` is true only once the
 * release's checksum list has passed the signature check with the key built into the app and
 * lists a file for this system; otherwise the app offers the release page.
 */
export interface DesktopUpdateState {
  /** The app's own version. */
  current: string;
  /** Looks for a new version when the app starts and every few hours. */
  auto: boolean;
  step: 'idle' | 'checking' | 'current' | 'available' | 'downloading' | 'opened' | 'failed';
  /** The newest release's version, once known. */
  latest?: string;
  /** Its release page. */
  page?: string;
  installable?: boolean;
  /** The file it would download, and its size in bytes. */
  file?: string;
  size?: number;
  /** While downloading. */
  received?: number;
  /** Why it can't install by itself, what went wrong, or (step 'opened') what's left to do. */
  note?: string;
  /** When it last looked, in ms since the epoch. */
  checkedAt?: number;
}

// ---- Telegram (desktop app, and the web player) ----------------------------------------
//
// The desktop app signs in to Telegram with the listener's own API ID and hash and reads the
// music in the chats they pick (web/desktop/src/main/telegram). Read-only: it never sends,
// marks read or joins anything. Names and progress only cross the bridge: the keys, the
// database key and TDLib itself stay in the main process. The web player answers the same
// `telegram.*` calls in the page itself, with TDLib built to WebAssembly (web/app/src/telegram).

/** Where signing in to Telegram is. */
export type TelegramStep =
  /** This system has no TDLib build (Windows on Arm), or it didn't load. */
  | { step: 'unavailable'; reason: string }
  /** No API ID and hash yet. */
  | { step: 'keys' }
  /** TDLib is opening its database or reaching Telegram. */
  | { step: 'starting' }
  | { step: 'phone' }
  /** A code was sent; [viaTelegram] when it went to the listener's other Telegram apps. */
  | { step: 'code'; viaTelegram: boolean; length: number; nextInSeconds: number; canResend: boolean }
  | { step: 'password'; hint: string }
  /** Scan [link] (tg://login?token=…) as a QR code in Telegram on a phone that's signed in. */
  | { step: 'qr'; link: string }
  /** The number has no Telegram account; NepTune doesn't make one. */
  | { step: 'no-account' }
  /** Telegram wants a step only its own apps can take (an email address, a purchase). */
  | { step: 'finish-in-telegram' }
  | { step: 'ready'; name: string }
  | { step: 'signing-out' };

/** What went wrong with the last step, for the page to say plainly. */
export type TelegramProblem =
  | { kind: 'wrong-code' }
  | { kind: 'code-expired' }
  | { kind: 'wrong-password' }
  | { kind: 'bad-phone' }
  | { kind: 'bad-keys' }
  | { kind: 'flood-wait'; seconds: number }
  | { kind: 'network' }
  /** The keyring didn't keep the keys, so they weren't kept at all. */
  | { kind: 'cant-store-keys' }
  /** No keyring on this computer, and the listener hasn't chosen where sign-ins go (`desktop.chooseVault`). */
  | { kind: 'choose-storage' }
  | { kind: 'other'; message: string };

export type TelegramChatKind = 'saved' | 'private' | 'group' | 'channel';

export interface TelegramChat {
  /** TDLib's chat id (a whole number within 2^53). */
  id: number;
  title: string;
  kind: TelegramChatKind;
  /** A music source now. */
  picked: boolean;
}

/** A chat picked as a source, and how far it's been read. */
export interface TelegramSource {
  chatId: number;
  title: string;
  kind: TelegramChatKind;
  /** Read to the end at least once. */
  scanned: boolean;
  /** When it was last read to the end, ms since the epoch; 0 before that. */
  syncedAt: number;
  /** Audio files the player can't play, by extension. */
  skipped: Record<string, number>;
}

export interface TelegramSyncProgress {
  chat: string;
  chatsDone: number;
  chats: number;
  newSongs: number;
  read: number;
}

export interface TelegramSyncOutcome {
  newSongs: number;
  copies: number;
  skipped: number;
  removed: number;
  failed: number;
}

/** The cache's limits: [limitMb] 0 is no limit; [clearAfterDays] 0 is never. */
export interface TelegramCacheSettings {
  limitMb: number;
  clearAfterDays: number;
}

export interface TelegramInfo {
  state: TelegramStep;
  problem: TelegramProblem | null;
  /** A sign-in step is under way. */
  busy: boolean;
  connection: 'waiting-for-network' | 'connecting' | 'updating' | 'ready' | null;
  sources: TelegramSource[];
  songs: number;
  syncing: TelegramSyncProgress | null;
  lastSync: TelegramSyncOutcome | null;
  cache: TelegramCacheSettings;
  /** Goes up whenever the library changes, so the page knows to read it again. */
  revision: number;
  /**
   * The web player only (web/app/src/telegram): Telegram's library (TDLib as WebAssembly) isn't
   * loaded in this browser yet, and continuing downloads [bytes] once (0 when unknown);
   * [loading] while it downloads.
   */
  download?: { bytes: number; loading: boolean } | null;
}

/** A Telegram song as the page plays it: [id] is `tg:` and the file's unique id. */
export interface TelegramSong {
  id: string;
  title: string;
  artist: string;
  album: string | null;
  durationSec: number | null;
  /** neptune-tg://art/… when Telegram has a cover for it. */
  artworkUrl: string | null;
  /** When the first copy was posted, in Unix seconds. */
  addedAt: number;
  trackNumber: number | null;
  /** The file's type, e.g. audio/flac: how the player loads it. */
  mimeType: string;
  /** For Now Playing's stream line, e.g. "FLAC". */
  format: string;
}

export interface TelegramAlbum {
  id: string;
  title: string;
  artist: string;
  year: number | null;
  artworkUrl: string | null;
  /** In disc and track order. */
  songIds: string[];
}

export interface TelegramArtist {
  id: string;
  name: string;
  artworkUrl: string | null;
  albumIds: string[];
  songIds: string[];
}

export interface TelegramLibrary {
  /** Newest posted first. */
  songs: TelegramSong[];
  albums: TelegramAlbum[];
  artists: TelegramArtist[];
  revision: number;
}

/** Opt-in loopback-only Local API state in the desktop app; the raw Bearer token never crosses into the page. */
export interface LocalApiState {
  enabled: boolean;
  port: number;
  boundPort: number | null;
  tokenPreview: string | null;
  error: string | null;
}

/** Pushed by the extension over the event channel (`Bridge.subscribe`). */
export type BridgeEvent =
  | { event: 'yt.authState'; data: YtAuthState }
  | { event: 'spotify.authState'; data: SpotifyAuthState }
  | { event: 'discord.state'; data: DiscordState }
  | { event: 'desktop.phoneSignIn'; data: PhoneSignInState }
  | { event: 'desktop.vault'; data: VaultInfo }
  | { event: 'lastfm.state'; data: LastFmState }
  | { event: 'desktop.update'; data: DesktopUpdateState }
  | { event: 'telegram.state'; data: TelegramInfo }
  | { event: 'desktop.localApi'; data: LocalApiState };

/** A signed-in request is the same exchange with `auth` set; the extension adds the session. */
export interface YtFetchParams extends HttpRequest {
  /** Send it as the chosen channel (cookies, SAPISIDHASH, X-Goog-AuthUser/PageId). */
  auth?: boolean;
}

/**
 * Method name → params and result. `ping` and the `yt.*` methods are served
 * (phase 5); the rest are declared so both sides type-check against one
 * contract as they land.
 */
export interface BridgeMethods {
  ping: {
    params: Record<string, never>;
    result: {
      /** The extension's own version, from its manifest. */
      version: string;
      protocol: number;
      browser: BrowserFamily;
      capabilities: Capability[];
    };
  };
  'yt.fetch': { params: YtFetchParams; result: HttpResponse };
  /** `refresh` re-reads the accounts from YouTube instead of the extension's short cache. */
  'yt.authState': { params: { refresh?: boolean }; result: YtAuthState };
  'yt.selectChannel': { params: { channelId: string }; result: YtAuthState };
  'yt.setConnected': { params: { connected: boolean }; result: YtAuthState };
  /** [urls]: every host to ask for on the one page; an older extension only reads [url]. */
  'addon.requestPermission': { params: { url: string; urls?: string[] }; result: Record<string, never> };
  'addon.fetch': { params: HttpRequest; result: HttpResponse };
  /** A lyric provider the page can't reach itself; refused with `permission` until its host is granted. */
  'lyrics.fetch': { params: HttpRequest; result: HttpResponse };
  /** Which of these lyric origins the user has granted. */
  'lyrics.permissions': { params: { origins: string[] }; result: { granted: string[] } };
  /** Opens the extension's page that asks for them (a browser prompt needs a click there). */
  'lyrics.requestPermissions': { params: { origins: string[] }; result: Record<string, never> };
  /** `refresh` drops the cached tokens and asks Spotify again. */
  'spotify.authState': { params: { refresh?: boolean }; result: SpotifyAuthState };
  'spotify.setConnected': { params: { connected: boolean }; result: SpotifyAuthState };
  /** Opens Spotify's sign-in in a tab; the state event follows once `sp_dc` arrives. */
  'spotify.signIn': { params: Record<string, never>; result: Record<string, never> };
  /** The library's playlists, 50 at a time; Liked Songs leads the first page. */
  'spotify.playlists': { params: { offset: number }; result: SpotifyPage<SpotifyPlaylist> };
  /** A playlist's (or Liked Songs') tracks, 100 at a time. */
  'spotify.tracks': { params: { playlistId: string; offset: number }; result: SpotifyPage<SpotifyTrack> };
  'spotify.playlist': {
    params: { playlistId: string };
    result: { name: string; owner: string | null; imageUrl: string | null; total: number };
  };
  'spotify.searchTracks': { params: { query: string }; result: SpotifyTrack[] };
  /** The track's looping canvas video, or null when it has none. */
  'spotify.canvas': { params: { trackId: string }; result: { url: string | null } };
  'discord.state': { params: Record<string, never>; result: DiscordState };
  /** Opens the extension's page that connects an account (asks for discord.com, reads the token there). */
  'discord.connect': { params: Record<string, never>; result: Record<string, never> };
  /** Forgets the account and closes the gateway. */
  'discord.disconnect': { params: Record<string, never>; result: DiscordState };
  'discord.setEnabled': { params: { enabled: boolean }; result: DiscordState };
  /**
   * "Sign in with your phone" (`discord.phone`): a one-use public key for the code the phone
   * scans, its private half kept in the extension. `access` false: discord.com isn't allowed yet.
   */
  'discord.phoneOffer': {
    params: Record<string, never>;
    /** `secret`: 32 bytes for the code to carry beside the key (absent from an older extension). */
    result: { publicKey: string; expires: number; access: boolean; secret?: string };
  };
  /**
   * What the phone sent, passed on unopened: its public key and the sealed sign-in. The
   * extension opens it, keeps the account, and seals `answer` for the phone (`took` says what
   * it kept). Refused with `forbidden` when it wasn't sealed for this code.
   */
  'discord.phoneAccept': {
    params: { phoneKey: string; sealed: string };
    result: { state: DiscordState; answer: string; took: string[] };
  };
  /** Opens the extension's page that allows discord.com (a browser prompt needs a click there). */
  'discord.allowAccess': { params: Record<string, never>; result: Record<string, never> };
  /** Publishes the playing track; null clears the card (a pause, or the player emptied). */
  'discord.presence': {
    params: { track: DiscordNowPlaying | null; options: DiscordPresenceOptions };
    result: Record<string, never>;
  };
  /** Desktop app: starts a code for the phone to scan; its progress follows as `desktop.phoneSignIn` events. */
  'desktop.phoneSignIn': { params: Record<string, never>; result: PhoneSignInState };
  'desktop.cancelPhoneSignIn': { params: Record<string, never>; result: PhoneSignInState };
  /** Desktop app: forgets the YouTube Music session on this computer. */
  'desktop.signOut': { params: Record<string, never>; result: YtAuthState };
  'desktop.vault': { params: Record<string, never>; result: VaultInfo };
  /** Desktop app with no keyring: keep sign-ins in a plain file only this user can read, or only until the app quits. */
  'desktop.chooseVault': { params: { choice: 'plain' | 'session' }; result: VaultInfo };
  /** Desktop app: a Discord application id for the presence, for a build without one of its own. */
  'discord.setAppId': { params: { appId: string }; result: DiscordState };
  /** Desktop app: Last.fm. Sign-in opens last.fm in the browser; its progress follows as `lastfm.state` events. */
  'lastfm.state': { params: Record<string, never>; result: LastFmState };
  'lastfm.signIn': { params: Record<string, never>; result: LastFmState };
  'lastfm.cancelSignIn': { params: Record<string, never>; result: LastFmState };
  'lastfm.signOut': { params: Record<string, never>; result: LastFmState };
  'lastfm.setScrobbling': { params: { enabled: boolean }; result: LastFmState };
  /** The listener's own Last.fm application, for a build without NepTune's; empty strings forget it. */
  'lastfm.setKeys': { params: { apiKey: string; secret: string }; result: LastFmState };
  /** A song started playing. */
  'lastfm.nowPlaying': { params: { track: LastFmTrack }; result: Record<string, never> };
  /** A song was listened to (half of it, or four minutes); [timestamp] is when it started, in Unix seconds. */
  'lastfm.scrobble': { params: { track: LastFmTrack; timestamp: number }; result: Record<string, never> };
  /** Desktop app: where its own update stands; progress follows as `desktop.update` events. */
  'desktop.update': { params: Record<string, never>; result: DesktopUpdateState };
  'desktop.checkUpdate': { params: Record<string, never>; result: DesktopUpdateState };
  /** Downloads the update, checks it against the signed list, and runs or opens its installer. */
  'desktop.installUpdate': { params: Record<string, never>; result: DesktopUpdateState };
  'desktop.setAutoUpdate': { params: { enabled: boolean }; result: DesktopUpdateState };
  /** Desktop app: Telegram. Each sign-in step answers at once; its outcome follows as `telegram.state` events. */
  'telegram.state': { params: Record<string, never>; result: TelegramInfo };
  /** The listener's own API ID and hash from my.telegram.org. */
  'telegram.connect': { params: { apiId: string; apiHash: string }; result: TelegramInfo };
  'telegram.submitPhone': { params: { phone: string }; result: TelegramInfo };
  'telegram.submitCode': { params: { code: string }; result: TelegramInfo };
  'telegram.submitPassword': { params: { password: string }; result: TelegramInfo };
  'telegram.resendCode': { params: Record<string, never>; result: TelegramInfo };
  /** Sign in by scanning a QR code with Telegram on a phone, instead of a code. */
  'telegram.useQr': { params: Record<string, never>; result: TelegramInfo };
  /** Leaves the QR code for the phone number steps. */
  'telegram.usePhone': { params: Record<string, never>; result: TelegramInfo };
  'telegram.dismissProblem': { params: Record<string, never>; result: TelegramInfo };
  /** Logs this computer out of Telegram and deletes its Telegram data and library; the API keys stay. */
  'telegram.signOut': { params: Record<string, never>; result: TelegramInfo };
  /** Signs out as above, and forgets the API ID and hash too. */
  'telegram.forgetKeys': { params: Record<string, never>; result: TelegramInfo };
  /** The listener's chats, for picking sources: Saved Messages first. */
  'telegram.chats': { params: Record<string, never>; result: TelegramChat[] };
  /** Makes these chats (ids from `telegram.chats`) the sources, and reads the new ones. */
  'telegram.setSources': { params: { chatIds: number[] }; result: TelegramInfo };
  /** Reads what's new in the sources; [full] reads every chat to the end again. */
  'telegram.sync': { params: { full: boolean }; result: TelegramInfo };
  'telegram.library': { params: Record<string, never>; result: TelegramLibrary };
  'telegram.setCache': { params: TelegramCacheSettings; result: TelegramInfo };
  /** Bytes of Telegram files kept on this computer; null when Telegram isn't signed in. */
  'telegram.cacheSize': { params: Record<string, never>; result: { bytes: number | null } };
  /** Deletes every fetched file not playing or queued; answers the size kept. */
  'telegram.clearCache': { params: Record<string, never>; result: { bytes: number | null } };
  /** The queue's Telegram songs (`tg:` ids), kept out of cache clearing; [next]'s start is fetched ahead. */
  'telegram.queue': { params: { ids: string[]; playing: string | null; next: string | null }; result: Record<string, never> };
  /** Desktop app: opt-in loopback-only HTTP Local API (`127.0.0.1` + Bearer token). */
  'desktop.localApiState': { params: Record<string, never>; result: LocalApiState };
  'desktop.localApiSetEnabled': { params: { enabled: boolean }; result: LocalApiState };
  'desktop.localApiSetPort': { params: { port: number }; result: LocalApiState };
  'desktop.localApiRegenerateToken': { params: Record<string, never>; result: LocalApiState };
  /** Copies the Bearer token to the system clipboard inside main, keeping it out of the renderer. */
  'desktop.localApiCopyToken': { params: Record<string, never>; result: { copied: boolean } };
}

export type BridgeMethod = keyof BridgeMethods;
export type ParamsOf<M extends BridgeMethod> = BridgeMethods[M]['params'];
export type ResultOf<M extends BridgeMethod> = BridgeMethods[M]['result'];

export interface BridgeRequest<M extends BridgeMethod = BridgeMethod> {
  channel: typeof BRIDGE_CHANNEL;
  protocol: number;
  direction: 'to-extension';
  id: string;
  method: M;
  params: ParamsOf<M>;
}

export type BridgeErrorCode =
  | 'unsupported' // the method exists in the contract but this extension can't serve it
  | 'forbidden' // the caller's origin isn't allowed, or a host permission is missing
  | 'protocol' // envelope version mismatch
  | 'network'
  | 'unauthenticated' // a signed-in call while not signed in (or disconnected)
  | 'permission' // a lyric host the user hasn't granted yet
  | 'internal';

export interface BridgeError {
  code: BridgeErrorCode;
  message: string;
}

export type BridgeResponse<M extends BridgeMethod = BridgeMethod> = {
  channel: typeof BRIDGE_CHANNEL;
  protocol: number;
  direction: 'to-page';
  id: string;
} & ({ ok: true; result: ResultOf<M> } | { ok: false; error: BridgeError });

export function isBridgeRequest(value: unknown): value is BridgeRequest {
  const v = value as Partial<BridgeRequest> | null;
  return (
    typeof v === 'object' &&
    v !== null &&
    v.channel === BRIDGE_CHANNEL &&
    v.direction === 'to-extension' &&
    typeof v.id === 'string' &&
    typeof v.method === 'string'
  );
}

/** An event as the Firefox relay forwards it to the page. */
export interface BridgeEventMessage {
  channel: typeof BRIDGE_CHANNEL;
  direction: 'event';
  payload: BridgeEvent;
}

export function isBridgeEventMessage(value: unknown): value is BridgeEventMessage {
  const v = value as Partial<BridgeEventMessage> | null;
  return typeof v === 'object' && v !== null && v.channel === BRIDGE_CHANNEL && v.direction === 'event' && !!v.payload;
}

export function isBridgeResponse(value: unknown): value is BridgeResponse {
  const v = value as Partial<BridgeResponse> | null;
  return (
    typeof v === 'object' &&
    v !== null &&
    v.channel === BRIDGE_CHANNEL &&
    v.direction === 'to-page' &&
    typeof v.id === 'string' &&
    typeof v.ok === 'boolean'
  );
}

export function okResponse<M extends BridgeMethod>(id: string, result: ResultOf<M>): BridgeResponse<M> {
  return { channel: BRIDGE_CHANNEL, protocol: BRIDGE_PROTOCOL, direction: 'to-page', id, ok: true, result };
}

export function errorResponse(id: string, code: BridgeErrorCode, message: string): BridgeResponse {
  return { channel: BRIDGE_CHANNEL, protocol: BRIDGE_PROTOCOL, direction: 'to-page', id, ok: false, error: { code, message } };
}

