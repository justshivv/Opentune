import { mkdir, readFile, rm, writeFile } from 'node:fs/promises';
import { join } from 'node:path';
import type { TelegramCacheSettings, TelegramChat, TelegramInfo, TelegramLibrary, TelegramSyncOutcome, TelegramSyncProgress } from '@opentune/shared/bridge';
import { InUse, MB, TelegramCache } from './cache.ts';
import { BACKGROUND, TelegramFileReader, TelegramFiles } from './files.ts';
import { libraryOf } from './libraryView.ts';
import { TelegramSession, type ClientHandle, type Device, type KeySafe } from './session.ts';
import { isScanned, isTelegramSong, TelegramStore, uniqueIdOf, type TgTrack } from './store.ts';
import { TelegramStreamer } from './stream.ts';
import { TelegramSync } from './sync.ts';
import type { TelegramClient, TgChat } from './types.ts';

/** How often the cache is brought within its limits while the app is open. */
const CACHE_EVERY_MS = 6 * 60 * 60 * 1000;
/** A file the player let go of is fetched no further after this, unless it's opened again. */
const RELEASE_GRACE_MS = 15_000;
/** The start of the next song fetched ahead. */
const AHEAD_BYTES = 1024 * 1024;
const CHAT_LIMIT = 500;

/**
 * Telegram as a music source in the desktop app (the phone app's Telegram.kt): the listener
 * signs in with their own API ID and hash, picks chats, and the music in them becomes a library
 * that streams from Telegram as it plays, within a cache of the size they choose. Read-only:
 * see READ_ONLY_METHODS (tdjson.ts) for everything ever asked of Telegram.
 */
export class Telegram {
  readonly store: TelegramStore;
  readonly session: TelegramSession;
  private readonly root: string;
  private readonly origin: string;
  private readonly broadcast: (info: TelegramInfo) => void;
  readonly inUse = new InUse();

  private client: TelegramClient | null = null;
  private files: TelegramFiles | null = null;
  private reader: TelegramFileReader | null = null;
  private syncer: TelegramSync | null = null;
  private cache: TelegramCache | null = null;
  private streamer: TelegramStreamer | null = null;
  private stopUpdates: (() => void) | null = null;
  private cacheTimer: ReturnType<typeof setInterval> | null = null;
  private syncing: TelegramSyncProgress | null = null;
  private lastSync: TelegramSyncOutcome | null = null;
  /** The chats last listed, for picking sources by id. */
  private listed = new Map<number, TgChat>();
  private pushTimer: ReturnType<typeof setTimeout> | null = null;
  private fetchingArt = false;

  constructor(options: {
    /** userData/telegram: TDLib's database and files, the library file and the covers. */
    root: string;
    safe: KeySafe;
    create: (() => ClientHandle) | null;
    unavailableReason?: string;
    device: Device;
    /** The app page's origin, the only one allowed to read the streams. */
    origin: string;
    broadcast(info: TelegramInfo): void;
  }) {
    this.root = options.root;
    this.origin = options.origin;
    this.broadcast = options.broadcast;
    this.store = new TelegramStore(join(options.root, 'library.json'));
    this.store.onChange(() => this.changed());
    this.session = new TelegramSession({
      safe: options.safe,
      create: options.create,
      unavailableReason: options.unavailableReason,
      root: join(options.root, 'tdlib'),
      device: options.device,
      onReady: (client) => this.ready(client),
      onSignedOut: () => this.signedOut(),
      changed: () => this.changed(),
    });
  }

  private get artDir(): string {
    return join(this.root, 'art');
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

  private changed(): void {
    if (this.pushTimer) return;
    this.pushTimer = setTimeout(() => {
      this.pushTimer = null;
      this.broadcast(this.info());
    }, 150);
  }

  // ---- Signed in, signed out ----

  /** Signed in: wire up syncing, streaming and the cache, then catch up on what's new. */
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
    this.cache = new TelegramCache(client, this.store, this.inUse);
    this.streamer = new TelegramStreamer({
      store: this.store,
      files: this.files,
      reader: this.reader,
      inUse: this.inUse,
      artDir: this.artDir,
      origin: this.origin,
      released: (fileId, uniqueId) => this.released(fileId, uniqueId),
    });
    const syncer = this.syncer;
    this.stopUpdates = client.onUpdate((u) => {
      if (syncer.apply(u) && u.type === 'new-message') void this.fetchArt();
    });
    void this.cache.enforce();
    this.cacheTimer = setInterval(() => void this.cache?.enforce(), CACHE_EVERY_MS);
    this.cacheTimer.unref?.();
    void this.syncNow(false);
  }

  private stop(): void {
    this.stopUpdates?.();
    this.stopUpdates = null;
    if (this.cacheTimer) clearInterval(this.cacheTimer);
    this.cacheTimer = null;
    this.client = this.files = this.reader = this.syncer = this.cache = this.streamer = null;
  }

  private signedOut(): void {
    this.stop();
    this.store.clear();
    this.store.flush();
    this.listed.clear();
    this.syncing = null;
    this.lastSync = null;
    void rm(this.artDir, { recursive: true, force: true }).catch(() => undefined);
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

  private artFile(uniqueId: string): string {
    return `${uniqueId.replace(/[^A-Za-z0-9_-]/g, '_')}-t.img`;
  }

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
            const length = got.size || got.expectedSize;
            const bytes = got.complete && got.localPath ? await readFile(got.localPath) : length > 0 ? await client.readPart(got.id, 0, length) : null;
            if (bytes?.length) {
              await mkdir(this.artDir, { recursive: true });
              name = this.artFile(t.uniqueId);
              await writeFile(join(this.artDir, name), bytes);
            }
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
    for (const t of gone) await rm(join(this.artDir, this.artFile(t.uniqueId)), { force: true }).catch(() => undefined);
  }

  // ---- The library ----

  library(): TelegramLibrary {
    return libraryOf(this.store.tracks, this.store.revision);
  }

  // ---- Playback ----

  /** The neptune-tg: scheme's answers (stream.ts); 503 while Telegram isn't signed in. */
  handle(request: Request): Promise<Response> {
    if (!this.streamer) return Promise.resolve(new Response('Telegram isn’t signed in', { status: 503, headers: { 'access-control-allow-origin': this.origin } }));
    return this.streamer.handle(request);
  }

  /** The player let go of a file: unless it opens it again soon, TDLib stops fetching the rest. */
  private released(fileId: number, uniqueId: string): void {
    const client = this.client;
    if (!client) return;
    setTimeout(() => {
      if (!this.inUse.isOpen(uniqueId) && this.client === client) void client.cancelDownload(fileId).catch(() => undefined);
    }, RELEASE_GRACE_MS).unref?.();
  }

  /**
   * The queue changed: its Telegram songs' files are kept out of cache clearing, the cache is
   * trimmed if it's over its limit, and the start of the next Telegram song is fetched ahead.
   */
  onQueue(ids: readonly string[], playing: string | null, next: string | null): void {
    const tg = ids.filter(isTelegramSong).map(uniqueIdOf);
    const before = this.inUse.all();
    this.inUse.queue(tg);
    const cache = this.cache;
    const files = this.files;
    const client = this.client;
    if (!cache || !files || !client || (!tg.length && !before.size)) return;
    void (async () => {
      if (await cache.overLimit().catch(() => false)) await cache.enforce();
      if (!next || !isTelegramSong(next) || next === playing) return;
      const track = this.store.track(uniqueIdOf(next));
      if (!track) return;
      const { file } = await files.locate(track);
      if (!file.complete && file.downloadedPrefix < AHEAD_BYTES) await client.download(file.id, 0, AHEAD_BYTES, BACKGROUND, false);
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

  async shutdown(): Promise<void> {
    this.store.flush();
    await this.session.shutdown();
  }
}

export { MB };
