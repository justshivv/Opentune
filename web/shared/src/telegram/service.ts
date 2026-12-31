import type { TelegramCacheSettings, TelegramChat, TelegramInfo, TelegramLibrary, TelegramSyncOutcome, TelegramSyncProgress } from '../bridge/protocol.ts';
import { InUse, type TelegramCacheLike } from './cache.ts';
import { BACKGROUND, TelegramFileReader, TelegramFiles } from './files.ts';
import { artUrlOf, libraryOf, type ArtUrl } from './libraryView.ts';
import { TelegramSession, type ClientHandle, type Device, type KeySafe, type TdlibData } from './session.ts';
import { isScanned, isTelegramSong, uniqueIdOf, type TelegramStore, type TgTrack } from './store.ts';
import { TelegramSync } from './sync.ts';
import type { TelegramClient, TgChat, TgFile } from './types.ts';

/** How often the cache is brought within its limits while the app is open. */
const CACHE_EVERY_MS = 6 * 60 * 60 * 1000;
/** A file the player let go of is fetched no further after this, unless it's opened again. */
const RELEASE_GRACE_MS = 15_000;
const CHAT_LIMIT = 500;

/** Where covers are kept: files in the desktop app's data folder, IndexedDB in the web player. */
export interface ArtStore {
  /** Keeps [bytes] as [uniqueId]'s cover; answers the name the track records it under. */
  save(uniqueId: string, bytes: Uint8Array | Blob): Promise<string>;
  remove(uniqueIds: readonly string[]): Promise<void>;
  clear(): Promise<void>;
}

/** What differs between the desktop app and the web player around the same Telegram library. */
export interface TelegramPlatform {
  store: TelegramStore;
  safe: KeySafe;
  /** Null where TDLib can't run: the state stays unavailable. */
  create: (() => ClientHandle) | null;
  unavailableReason?: string;
  data: TdlibData;
  device: Device;
  art: ArtStore;
  artUrl?: ArtUrl;
  /** The bytes of a file TDLib has whole (a cover, after a synchronous download). */
  readWhole(client: TelegramClient, file: TgFile): Promise<Uint8Array | Blob | null>;
  /** The cache's keeper for a signed-in client. */
  cache(client: TelegramClient, store: TelegramStore, inUse: InUse): TelegramCacheLike;
  /** How much of the next queued song is fetched ahead; 0 is all of it. */
  aheadBytes: number;
  broadcast(info: TelegramInfo): void;
}

/** What a signed-in client is wired to, for the platform's own playback. */
export interface ReadyParts {
  client: TelegramClient;
  files: TelegramFiles;
  reader: TelegramFileReader;
}

/**
 * Telegram as a music source (the phone app's Telegram.kt): the listener signs in with their own
 * API ID and hash, picks chats, and the music in them becomes a library that plays from Telegram,
 * within a cache of the size they choose. Read-only: see READ_ONLY_METHODS (tdjson.ts) for
 * everything ever asked of Telegram. The desktop app (web/desktop/src/main/telegram/telegram.ts)
 * and the web player (web/app/src/telegram/browser/service.ts) each add how songs reach the
 * player.
 */
export class TelegramService {
  readonly store: TelegramStore;
  readonly session: TelegramSession;
  readonly inUse = new InUse();
  protected readonly platform: TelegramPlatform;

  protected client: TelegramClient | null = null;
  protected files: TelegramFiles | null = null;
  protected reader: TelegramFileReader | null = null;
  protected cache: TelegramCacheLike | null = null;
  private syncer: TelegramSync | null = null;
  private stopUpdates: (() => void) | null = null;
  private cacheTimer: ReturnType<typeof setInterval> | null = null;
  private syncing: TelegramSyncProgress | null = null;
  private lastSync: TelegramSyncOutcome | null = null;
  /** The chats last listed, for picking sources by id. */
  private listed = new Map<number, TgChat>();
  private pushTimer: ReturnType<typeof setTimeout> | null = null;
  private fetchingArt = false;

  constructor(platform: TelegramPlatform) {
    this.platform = platform;
    this.store = platform.store;
    this.store.onChange(() => this.changed());
    this.session = new TelegramSession({
      safe: platform.safe,
      create: platform.create,
      unavailableReason: platform.unavailableReason,
      data: platform.data,
      device: platform.device,
      onReady: (client) => this.ready(client),
      onSignedOut: () => this.signedOut(),
      changed: () => this.changed(),
      onClosedElsewhere: () => this.closedElsewhere(),
    });
  }

  start(): void {
    this.session.start();
  }

  /** The state the page shows, pushed (at most every 150 ms) as it changes. */
  info(): TelegramInfo {
    const s = this.session;
    const lib = this.store.library;
    return {
      state: s.state,
      problem: s.problem,
      busy: s.busy,
      connection: s.connection,
      sources: lib.sources.map((src) => ({ chatId: src.chatId, title: src.title, kind: src.kind, scanned: isScanned(src), syncedAt: src.syncedAt, skipped: src.skipped })),
      songs: lib.tracks.length,
      syncing: this.syncing,
      lastSync: this.lastSync,
      cache: lib.cache,
      revision: this.store.revision,
    };
  }

  protected changed(): void {
    if (this.pushTimer) return;
    this.pushTimer = setTimeout(() => {
      this.pushTimer = null;
      this.platform.broadcast(this.info());
    }, 150);
  }

  // ---- Signed in, signed out ----

  /** Signed in: wire up syncing, playback and the cache, then catch up on what's new. */
  private ready(client: TelegramClient): void {
    this.stop();
    const gone = (tracks: TgTrack[]) => void this.forgetArt(tracks);
    this.client = client;
    this.files = new TelegramFiles(client, this.store, gone);
    this.reader = new TelegramFileReader(client);
    this.syncer = new TelegramSync({
      client,
      store: this.store,
      onGone: gone,
      onProgress: (p) => {
        this.syncing = p;
        this.changed();
      },
    });
    this.cache = this.platform.cache(client, this.store, this.inUse);
    this.onClientReady({ client, files: this.files, reader: this.reader });
    const syncer = this.syncer;
    this.stopUpdates = client.onUpdate((u) => {
      if (syncer.apply(u) && u.type === 'new-message') void this.fetchArt();
    });
    void this.cache.enforce();
    const cache = this.cache;
    this.cacheTimer = setInterval(() => void cache.enforce(), CACHE_EVERY_MS);
    (this.cacheTimer as { unref?: () => void }).unref?.();
    void this.syncNow(false);
  }

  /** The platform's playback, wired to a signed-in client. */
  protected onClientReady(_parts: ReadyParts): void {}

  /** Signed out, or stopped: the platform's playback lets go of the client. */
  protected onClientStopped(): void {}

  private stop(): void {
    this.stopUpdates?.();
    this.stopUpdates = null;
    if (this.cacheTimer) clearInterval(this.cacheTimer);
    this.cacheTimer = null;
    this.client = this.files = this.reader = this.syncer = this.cache = null;
    this.onClientStopped();
  }

  private signedOut(): void {
    this.stop();
    this.store.clear();
    this.store.flush();
    this.listed.clear();
    this.syncing = null;
    this.lastSync = null;
    void this.platform.art.clear().catch(() => undefined);
    this.changed();
  }

  /** Another copy of NepTune took TDLib's database over: this one stops, keeping everything for it. */
  protected closedElsewhere(): void {
    this.stop();
    this.syncing = null;
    this.changed();
  }

  // ---- Sources and syncing ----

  /** The listener's chats, for picking sources: Saved Messages first. */
  async chats(): Promise<TelegramChat[]> {
    const client = this.client;
    if (!client) throw Object.assign(new Error('Sign in to Telegram first'), { code: 'unauthenticated' });
    const chats = await client.chats(CHAT_LIMIT);
    this.listed = new Map(chats.map((c) => [c.id, c]));
    const picked = new Set(this.store.sources.map((s) => s.chatId));
    return chats.map((c) => ({ ...c, picked: picked.has(c.id) }));
  }

  /** Makes these chats the sources (in the order given) and reads the new ones. */
  setSources(chatIds: readonly number[]): void {
    if (!this.client) throw Object.assign(new Error('Sign in to Telegram first'), { code: 'unauthenticated' });
    const known = new Map(this.store.sources.map((s) => [s.chatId, { id: s.chatId, title: s.title, kind: s.kind }]));
    // Only chats listed to the listener (or already picked) can become sources.
    const chats = [...new Set(chatIds)].map((id) => this.listed.get(id) ?? known.get(id)).filter((c): c is TgChat => !!c);
    const gone = this.store.setSources(chats);
    if (gone.length) void this.forgetArt(gone);
    console.info(`[telegram] sources set: ${chats.length} chats`);
    void this.syncNow(false);
  }

  /** Reads what's new in the sources ([full]: everything again), then the covers still to fetch. */
  async syncNow(full: boolean): Promise<void> {
    const syncer = this.syncer;
    if (!syncer) return;
    this.lastSync = await syncer.sync(full).catch(() => this.lastSync);
    this.changed();
    await this.fetchArt();
  }

  // ---- Covers ----

  /** Saves Telegram's album cover thumbnails for the songs that have one and haven't got it yet. */
  private async fetchArt(): Promise<void> {
    if (this.fetchingArt) return;
    this.fetchingArt = true;
    try {
      for (const t of this.store.tracks.filter((x) => x.thumbnailPending)) {
        const client = this.client;
        const files = this.files;
        if (!client || !files) return;
        let name: string | null = null;
        try {
          // The copy played first, then any other copy that carries a cover.
          const { ref } = await files.locate(t);
          let thumb = (await client.message(ref.chatId, ref.messageId))?.media?.thumbnail ?? null;
          for (const other of t.refs) {
            if (thumb) break;
            if (other.chatId === ref.chatId && other.messageId === ref.messageId) continue;
            thumb = (await client.message(other.chatId, other.messageId).catch(() => null))?.media?.thumbnail ?? null;
          }
          if (thumb) {
            const got = await client.download(thumb.id, 0, 0, BACKGROUND, true);
            const bytes = await this.platform.readWhole(client, got);
            const size = bytes ? (bytes instanceof Uint8Array ? bytes.length : bytes.size) : 0;
            if (bytes && size > 0) name = await this.platform.art.save(t.uniqueId, bytes);
          }
        } catch {
          // Tried again at the next sync only if the song is still there; a missing cover isn't worth more.
        }
        this.store.updateTrack(t.uniqueId, (x) => ({ ...x, thumbnailPending: false, thumbArt: name ?? x.thumbArt ?? null }));
      }
    } finally {
      this.fetchingArt = false;
    }
  }

  private async forgetArt(gone: readonly TgTrack[]): Promise<void> {
    await this.platform.art.remove(gone.map((t) => t.uniqueId)).catch(() => undefined);
  }

  // ---- The library ----

  library(): TelegramLibrary {
    return libraryOf(this.store.tracks, this.store.revision, this.platform.artUrl ?? artUrlOf);
  }

  // ---- Playback ----

  /** The player let go of a file: unless it opens it again soon, TDLib stops fetching the rest. */
  protected released(fileId: number, uniqueId: string): void {
    const client = this.client;
    if (!client) return;
    const timer = setTimeout(() => {
      if (!this.inUse.isOpen(uniqueId) && this.client === client) void client.cancelDownload(fileId).catch(() => undefined);
    }, RELEASE_GRACE_MS);
    (timer as { unref?: () => void }).unref?.();
  }

  /**
   * The queue changed: its Telegram songs' files are kept out of cache clearing, the cache is
   * trimmed if it's over its limit, and the next Telegram song is fetched ahead (its start, or
   * all of it where the platform plays whole files).
   */
  onQueue(ids: readonly string[], playing: string | null, next: string | null): void {
    const tg = ids.filter(isTelegramSong).map(uniqueIdOf);
    const before = this.inUse.all();
    this.inUse.queue(tg);
    const cache = this.cache;
    const files = this.files;
    const client = this.client;
    if (!cache || !files || !client || (!tg.length && !before.size)) return;
    const ahead = this.platform.aheadBytes;
    void (async () => {
      if (await cache.overLimit().catch(() => false)) await cache.enforce();
      if (!next || !isTelegramSong(next) || next === playing) return;
      const track = this.store.track(uniqueIdOf(next));
      if (!track) return;
      const { file } = await files.locate(track);
      if (file.complete) return;
      if (ahead === 0) await client.download(file.id, 0, 0, BACKGROUND, false);
      else if (file.downloadedPrefix < ahead) await client.download(file.id, 0, ahead, BACKGROUND, false);
    })().catch(() => undefined);
  }

  // ---- The cache ----

  setCache(settings: TelegramCacheSettings): void {
    this.store.setCache(settings);
    void this.cache?.enforce(settings);
  }

  async cacheSize(): Promise<number | null> {
    return this.cache ? this.cache.size().catch(() => null) : null;
  }

  async clearCache(): Promise<number | null> {
    return this.cache ? this.cache.clearNow().catch(() => null) : null;
  }

  // ---- The page's requests ----

  /**
   * One `telegram.*` request from the page, its params already checked (validateTelegramParams):
   * the desktop app's bridge and the web player both answer through here. Sign-in steps answer
   * at once with the state; their outcome follows as it changes.
   */
  async call(method: string, params: Record<string, unknown>): Promise<unknown> {
    const session = this.session;
    switch (method) {
      case 'telegram.state':
        return this.info();
      case 'telegram.connect':
        await session.connect(params.apiId as string, params.apiHash as string);
        return this.info();
      case 'telegram.submitPhone':
        session.submitPhone(params.phone as string);
        return this.info();
      case 'telegram.submitCode':
        session.submitCode(params.code as string);
        return this.info();
      case 'telegram.submitPassword':
        session.submitPassword(params.password as string);
        return this.info();
      case 'telegram.resendCode':
        session.resendCode();
        return this.info();
      case 'telegram.useQr':
        session.useQr();
        return this.info();
      case 'telegram.usePhone':
        session.usePhone();
        return this.info();
      case 'telegram.dismissProblem':
        session.dismissProblem();
        return this.info();
      case 'telegram.signOut':
        session.signOut(false);
        return this.info();
      case 'telegram.forgetKeys':
        session.signOut(true);
        return this.info();
      case 'telegram.chats':
        return this.chats();
      case 'telegram.setSources':
        this.setSources(params.chatIds as number[]);
        return this.info();
      case 'telegram.sync':
        void this.syncNow(params.full === true);
        return this.info();
      case 'telegram.library':
        return this.library();
      case 'telegram.setCache':
        this.setCache({ limitMb: params.limitMb as number, clearAfterDays: params.clearAfterDays as number });
        return this.info();
      case 'telegram.cacheSize':
        return { bytes: await this.cacheSize() };
      case 'telegram.clearCache':
        return { bytes: await this.clearCache() };
      case 'telegram.queue':
        this.onQueue(params.ids as string[], params.playing as string | null, params.next as string | null);
        return {};
      default:
        throw Object.assign(new Error(`${method} isn't a Telegram request`), { code: 'unsupported' });
    }
  }

  async shutdown(): Promise<void> {
    this.store.flush();
    await this.session.shutdown();
  }
}
