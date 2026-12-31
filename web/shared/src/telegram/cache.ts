import type { TelegramCacheSettings } from '../bridge/protocol.ts';
import type { TelegramStore } from './store.ts';
import type { TelegramClient, TgStorageRequest } from './types.ts';

/**
 * The songs the player has open (streaming now) or queued, by file. Their files are never
 * deleted from the cache while that lasts.
 */
export class InUse {
  private readonly open = new Map<string, number>();
  private queued = new Set<string>();

  opened(uniqueId: string): void {
    this.open.set(uniqueId, (this.open.get(uniqueId) ?? 0) + 1);
  }
  closed(uniqueId: string): void {
    const n = (this.open.get(uniqueId) ?? 0) - 1;
    if (n <= 0) this.open.delete(uniqueId);
    else this.open.set(uniqueId, n);
  }
  isOpen(uniqueId: string): boolean {
    return (this.open.get(uniqueId) ?? 0) > 0;
  }
  queue(uniqueIds: Iterable<string>): void {
    this.queued = new Set(uniqueIds);
  }
  all(): Set<string> {
    return new Set([...this.open.keys(), ...this.queued]);
  }
}

export const MB = 1024 * 1024;
/** The limits offered, in MB; 0 is no limit. */
export const LIMITS_MB = [512, 1024, 2048, 5120, 10240, 20480, 0];
/** Auto-clear after this many days unplayed; 0 is never. */
export const CLEAR_AFTER_DAYS = [0, 1, 7, 30, 90];
/** Bigger than any disk: no size limit. TDLib takes up to 2^53. */
const UNLIMITED = 2 ** 50;
const NEVER = 2_147_483_647;
/** Files fetched within the last hour are left by the scheduled runs. */
const IMMUNITY_SECONDS = 3600;

/**
 * The optimizeStorage request for [settings] (TelegramCache.request on the phone): audio,
 * documents (music sent as files) and their thumbnails, leaving out [excludeChats]. [now] is
 * Clear now: everything else goes.
 */
export function storageRequest(settings: TelegramCacheSettings, excludeChats: Iterable<number>, now: boolean): TgStorageRequest {
  return {
    sizeBytes: now ? 0 : settings.limitMb > 0 ? settings.limitMb * MB : UNLIMITED,
    ttlSeconds: now ? 0 : settings.clearAfterDays > 0 ? settings.clearAfterDays * 86_400 : NEVER,
    count: NEVER,
    immunitySeconds: now ? 0 : IMMUNITY_SECONDS,
    fileTypes: ['audio', 'document', 'thumbnail'],
    excludeChatIds: [...excludeChats].sort((a, b) => a - b),
  };
}

/**
 * What keeps fetched files within the listener's limits: TelegramCache below (TDLib's own
 * optimizeStorage, in the desktop app), or the web player's, over tdweb's IndexedDB file store
 * (web/app/src/telegram/browser/fileCache.ts), where TDLib can't see its files.
 */
export interface TelegramCacheLike {
  size(): Promise<number>;
  overLimit(settings?: TelegramCacheSettings): Promise<boolean>;
  /** One run within the limits set; answers the size kept, or null when there are no limits or it couldn't run. */
  enforce(settings?: TelegramCacheSettings): Promise<number | null>;
  /** Deletes every fetched file not in use; answers the size kept. */
  clearNow(): Promise<number>;
}

/**
 * Keeps what TDLib fetched for streaming within the listener's limits, with TDLib's own storage
 * management (optimizeStorage), as the phone does: songs not played for the days chosen go,
 * then the least recently used until the total fits the size chosen. It runs at sign-in, every
 * few hours, and when the queue changes while the total is over the limit. Chats holding a
 * song open or queued are left out of a run; files newer than an hour are left too.
 */
export class TelegramCache implements TelegramCacheLike {
  private readonly client: TelegramClient;
  private readonly store: TelegramStore;
  private readonly inUse: InUse;

  constructor(client: TelegramClient, store: TelegramStore, inUse: InUse) {
    this.client = client;
    this.store = store;
    this.inUse = inUse;
  }

  chatsInUse(): Set<number> {
    const chats = new Set<number>();
    for (const id of this.inUse.all()) for (const r of this.store.track(id)?.refs ?? []) chats.add(r.chatId);
    return chats;
  }

  size(): Promise<number> {
    return this.client.storageSize();
  }

  async overLimit(settings = this.store.library.cache): Promise<boolean> {
    return settings.limitMb > 0 && (await this.size()) > settings.limitMb * MB;
  }

  /** One run within the limits set; answers the size kept, or null when there are no limits or it couldn't run. */
  async enforce(settings = this.store.library.cache): Promise<number | null> {
    if (settings.limitMb === 0 && settings.clearAfterDays === 0) return null;
    try {
      const kept = await this.client.optimizeStorage(storageRequest(settings, this.chatsInUse(), false));
      console.info(`[telegram] cache kept within its limits: ${Math.round(kept / MB)} MB`);
      return kept;
    } catch {
      console.warn('[telegram] couldn’t trim the cache');
      return null;
    }
  }

  /** Deletes every fetched file not in use; answers the size kept. */
  async clearNow(): Promise<number> {
    const busy = this.chatsInUse();
    const using = this.inUse.all();
    let kept = await this.client.optimizeStorage(storageRequest(this.store.library.cache, busy, true));
    if (busy.size) {
      // The chats left out above: their files not in use go one by one.
      for (const t of this.store.tracks) {
        if (using.has(t.uniqueId) || !t.refs.some((r) => busy.has(r.chatId))) continue;
        const ref = t.refs[0]!;
        const f = (await this.client.message(ref.chatId, ref.messageId).catch(() => null))?.media?.file;
        if (f && f.downloadedSize > 0 && f.canBeDeleted && f.uniqueId === t.uniqueId) await this.client.deleteFile(f.id).catch(() => undefined);
      }
      kept = await this.size();
    }
    return kept;
  }
}
