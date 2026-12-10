import type { TelegramInfo } from '@opentune/shared/bridge';
import { NotFound, PLAYING } from '@opentune/shared/telegram/files';
import { contentTypeOf } from '@opentune/shared/telegram/formats';
import { TelegramService, type ReadyParts } from '@opentune/shared/telegram/service';
import type { ClientHandle, Device, KeySafe } from '@opentune/shared/telegram/session';
import type { LibraryStorage, TelegramStore } from '@opentune/shared/telegram/store';
import { validateTelegramParams } from '@opentune/shared/telegram/validate';
import { BrowserTelegramClient } from './client';
import { downloadWhole, type FetchProgress } from './download';
import { IdbFileCache, type FileStore, type UseLog } from './fileCache';
import type { ArtCache } from './storage';

/** A Telegram song ready to play: the whole file, and what it is. */
export interface TelegramBlob {
  blob: Blob;
  mime: string;
}

/**
 * Telegram in the web player: the shared service (@opentune/shared/telegram/service, the same
 * sign-in, library, syncing and cache rules as the desktop app) with TDLib as WebAssembly in a
 * worker (tdweb.ts). A song plays once all of it is here: TDLib fetches it at the playing
 * priority while the player shows how far it's got, then the page plays it from a Blob, so
 * seeking is the browser's own. The next song in the queue is fetched whole ahead of time.
 */
export class BrowserTelegram extends TelegramService {
  private readonly fileCache: () => IdbFileCache | null;
  private readonly suspendLibrary: () => void;
  private browserClient: BrowserTelegramClient | null = null;
  private idbCache: IdbFileCache | null = null;

  constructor(options: {
    store: TelegramStore;
    library: LibraryStorage & { suspend(): void };
    safe: KeySafe;
    create: (() => ClientHandle) | null;
    unavailableReason?: string;
    /** Deletes TDLib's databases (signing out). */
    wipe(): Promise<void>;
    device: Device;
    art: ArtCache;
    files: FileStore;
    used: UseLog;
    broadcast(info: TelegramInfo): void;
  }) {
    let made: IdbFileCache | null = null;
    super({
      store: options.store,
      safe: options.safe,
      create: options.create,
      unavailableReason: options.unavailableReason,
      // tdweb puts TDLib's database and files in IndexedDB itself, whatever directories are named.
      data: { databaseDirectory: 'db', filesDirectory: 'files', wipe: options.wipe },
      device: options.device,
      art: options.art,
      artUrl: options.art.url,
      readWhole: async (client, file) => (client instanceof BrowserTelegramClient ? client.readBlob(file.id) : null),
      cache: (_client, store, inUse) => (made = new IdbFileCache(options.files, options.used, store, inUse)),
      // Played whole: the next song is fetched all the way.
      aheadBytes: 0,
      broadcast: options.broadcast,
    });
    this.fileCache = () => made;
    this.suspendLibrary = options.library.suspend;
  }

  protected override onClientReady({ client }: ReadyParts): void {
    this.browserClient = client instanceof BrowserTelegramClient ? client : null;
    this.idbCache = this.fileCache();
  }

  protected override onClientStopped(): void {
    this.browserClient = null;
    this.idbCache = null;
  }

  protected override closedElsewhere(): void {
    this.suspendLibrary();
    super.closedElsewhere();
  }

  /** A `telegram.*` request from the page, checked as the desktop's bridge checks them. */
  async request(method: string, params: unknown): Promise<unknown> {
    validateTelegramParams(method, params ?? {});
    return this.call(method, (params ?? {}) as Record<string, unknown>);
  }

  /**
   * The whole of song [uniqueId], fetched from Telegram first if it isn't here (reporting
   * [onProgress]); kept out of cache clearing meanwhile.
   */
  async media(uniqueId: string, onProgress: (p: FetchProgress) => void, signal?: AbortSignal): Promise<TelegramBlob> {
    const client = this.browserClient;
    const files = this.files;
    if (!client || !files) throw Object.assign(new Error('Telegram isn’t signed in'), { code: 'unauthenticated' });
    const track = this.store.track(uniqueId);
    if (!track) throw new NotFound('This song isn’t in your Telegram library');
    const mime = contentTypeOf(track.fileName, track.mimeType);
    let { file } = await files.locate(track);
    this.inUse.opened(uniqueId);
    this.idbCache?.touch(uniqueId);
    try {
      if (file.complete) {
        try {
          return { blob: await client.readBlob(file.id), mime };
        } catch {
          // Its stored copy is gone (cleared from the cache): fetched again below.
        }
      }
      file = await downloadWhole(client, file, { priority: PLAYING, onProgress, signal, force: file.complete });
      return { blob: await client.readBlob(file.id), mime };
    } finally {
      this.inUse.closed(uniqueId);
      this.released(file.id, uniqueId);
    }
  }
}
