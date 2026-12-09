import type { TelegramCacheSettings } from '@opentune/shared/bridge';
import { MB, storageRequest, type InUse, type TelegramCacheLike } from '@opentune/shared/telegram/cache';
import type { TelegramStore } from '@opentune/shared/telegram/store';
import type { TgStorageRequest } from '@opentune/shared/telegram/types';
import { requestToPromise } from './idb';

/**
 * The download cache in the browser. tdweb keeps every file TDLib fetched as a Blob in its own
 * IndexedDB store ("keyvaluepairs" in the database named after the instance, keyed by the file's
 * unique id) and takes it out of TDLib's view, so TDLib's optimizeStorage can't see them (tdweb
 * refuses it, and getStorageStatisticsFast). The same policy as the desktop's (storageRequest in
 * cache.ts: files unplayed for the days chosen go, then the least recently played until the
 * total fits; none played within the hour; none open or queued) is applied to that store here.
 * TDLib fetches a file again if it's asked for after its copy went.
 */

export interface StoredFile {
  /** The file's unique id (tdweb's key). */
  key: string;
  bytes: number;
  /** When it was last played, ms since the epoch; 0 when it never was here (covers, fetches ahead). */
  usedAt: number;
}

/**
 * Which files to delete for [request]: none in [keep] (open or queued), none used within the
 * immunity time; first those unused for longer than the TTL, then the least recently used until
 * the rest fit the size and the count.
 */
export function planEviction(files: readonly StoredFile[], request: TgStorageRequest, keep: ReadonlySet<string>, nowMs: number): string[] {
  const immuneAfter = nowMs - request.immunitySeconds * 1000;
  const deletable = (f: StoredFile) => !keep.has(f.key) && !(request.immunitySeconds > 0 && f.usedAt > immuneAfter);
  const gone = new Set<string>();
  // TDLib's int32 maximum is "never" (storageRequest), not a date.
  if (request.ttlSeconds < 2_147_483_647) {
    for (const f of files) if (deletable(f) && nowMs - f.usedAt > request.ttlSeconds * 1000) gone.add(f.key);
  }
  const left = files.filter((f) => !gone.has(f.key));
  let total = left.reduce((n, f) => n + f.bytes, 0);
  let count = left.length;
  // Least recently used first; a file never played counts as the oldest.
  for (const f of [...left].sort((a, b) => a.usedAt - b.usedAt)) {
    if (total <= request.sizeBytes && count <= request.count) break;
    if (!deletable(f)) continue;
    gone.add(f.key);
    total -= f.bytes;
    count--;
  }
  return files.filter((f) => gone.has(f.key)).map((f) => f.key);
}

/** tdweb's file store, as the cache reads it. */
export interface FileStore {
  list(): Promise<{ key: string; bytes: number }[]>;
  delete(keys: readonly string[]): Promise<void>;
}

/** When files were last played (NepTune's own store). */
export interface UseLog {
  entries<T>(): Promise<[string, T][]>;
  put(key: string, value: unknown): Promise<void>;
  delete(key: string): Promise<void>;
}

const TDWEB_STORE = 'keyvaluepairs';

/**
 * tdweb's IndexedDB file store for [instanceName]. Opened per use and closed again, so it never
 * holds up deleting the database (signing out); never created here: a database that isn't there
 * yet is left for tdweb's worker to make, with its store.
 */
export function tdwebFileStore(instanceName: string, factory: IDBFactory = globalThis.indexedDB): FileStore {
  const open = async (): Promise<IDBDatabase | null> => {
    const request = factory.open(instanceName);
    let created = false;
    request.onupgradeneeded = () => {
      created = true;
      request.transaction?.abort();
    };
    try {
      const db = await requestToPromise(request);
      if (!db.objectStoreNames.contains(TDWEB_STORE)) {
        db.close();
        return null;
      }
      return db;
    } catch {
      if (!created) throw new Error('tdweb’s file store didn’t open');
      return null;
    }
  };
  return {
    async list() {
      const db = await open();
      if (!db) return [];
      try {
        const store = db.transaction(TDWEB_STORE, 'readonly').objectStore(TDWEB_STORE);
        const [keys, values] = await Promise.all([requestToPromise(store.getAllKeys()), requestToPromise(store.getAll() as IDBRequest<unknown[]>)]);
        return keys.map((k, i) => {
          const v = values[i];
          return { key: String(k), bytes: v instanceof Blob ? v.size : 0 };
        });
      } finally {
        db.close();
      }
    },
    async delete(keys) {
      if (!keys.length) return;
      const db = await open();
      if (!db) return;
      try {
        const tx = db.transaction(TDWEB_STORE, 'readwrite');
        const store = tx.objectStore(TDWEB_STORE);
        for (const key of keys) store.delete(key);
        await new Promise<void>((resolve, reject) => {
          tx.oncomplete = () => resolve();
          tx.onerror = () => reject(tx.error ?? new Error('delete failed'));
          tx.onabort = () => reject(tx.error ?? new Error('delete aborted'));
        });
      } finally {
        db.close();
      }
    },
  };
}

export class IdbFileCache implements TelegramCacheLike {
  private readonly files: FileStore;
  private readonly used: UseLog;
  private readonly store: TelegramStore;
  private readonly inUse: InUse;
  private readonly now: () => number;

  constructor(files: FileStore, used: UseLog, store: TelegramStore, inUse: InUse, now: () => number = Date.now) {
    this.files = files;
    this.used = used;
    this.store = store;
    this.inUse = inUse;
    this.now = now;
  }

  /** [uniqueId] was played now: the last to go. */
  touch(uniqueId: string): void {
    void this.used.put(uniqueId, this.now()).catch(() => undefined);
  }

  private async stored(): Promise<StoredFile[]> {
    const [files, used] = await Promise.all([this.files.list(), this.used.entries<number>()]);
    const at = new Map(used);
    return files.map((f) => ({ ...f, usedAt: at.get(f.key) ?? 0 }));
  }

  async size(): Promise<number> {
    return (await this.files.list()).reduce((n, f) => n + f.bytes, 0);
  }

  async overLimit(settings: TelegramCacheSettings = this.store.library.cache): Promise<boolean> {
    return settings.limitMb > 0 && (await this.size()) > settings.limitMb * MB;
  }

  private async run(request: TgStorageRequest): Promise<number> {
    const files = await this.stored();
    const gone = planEviction(files, request, this.inUse.all(), this.now());
    await this.files.delete(gone);
    for (const key of gone) await this.used.delete(key).catch(() => undefined);
    const goneSet = new Set(gone);
    return files.filter((f) => !goneSet.has(f.key)).reduce((n, f) => n + f.bytes, 0);
  }

  async enforce(settings: TelegramCacheSettings = this.store.library.cache): Promise<number | null> {
    if (settings.limitMb === 0 && settings.clearAfterDays === 0) return null;
    try {
      const kept = await this.run(storageRequest(settings, [], false));
      console.info(`[telegram] cache kept within its limits: ${Math.round(kept / MB)} MB`);
      return kept;
    } catch {
      console.warn('[telegram] couldn’t trim the cache');
      return null;
    }
  }

  clearNow(): Promise<number> {
    return this.run(storageRequest(this.store.library.cache, [], true));
  }
}
