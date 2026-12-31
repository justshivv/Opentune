/**
 * The little of IndexedDB the browser Telegram needs, as promises. Telegram keeps everything in
 * IndexedDB (never localStorage): TDLib's own database and files (tdweb's databases), and
 * NepTune's: the sealed keys, the library, the covers and when each file was last played.
 */

import { NEPTUNE_DB, SECRETS_STORE } from '../names';

export { NEPTUNE_DB };
const VERSION = 1;
/** Sealed secrets, and the key that seals them (secrets.ts). */
export const SECRETS = SECRETS_STORE;
/** The library document (one record). */
export const LIBRARY = 'library';
/** Covers, as Blobs by the file's unique id. */
export const ART = 'art';
/** When each fetched file was last played, ms since the epoch, by the file's unique id. */
export const USED = 'used';

export class StorageUnavailable extends Error {
  constructor(message = 'Telegram needs your browser’s normal storage (IndexedDB), which this window doesn’t offer. Private windows often don’t: open NepTune in a normal window to use Telegram.') {
    super(message);
    this.name = 'StorageUnavailable';
  }
}

export function requestToPromise<T>(request: IDBRequest<T>): Promise<T> {
  return new Promise((resolve, reject) => {
    request.onsuccess = () => resolve(request.result);
    request.onerror = () => reject(request.error ?? new Error('IndexedDB request failed'));
  });
}

/** Opens NepTune's Telegram database, creating its stores the first time; StorageUnavailable when the browser won't. */
export async function openNeptuneDb(factory: IDBFactory | undefined = globalThis.indexedDB): Promise<IDBDatabase> {
  if (!factory) throw new StorageUnavailable();
  let request: IDBOpenDBRequest;
  try {
    request = factory.open(NEPTUNE_DB, VERSION);
  } catch {
    throw new StorageUnavailable();
  }
  request.onupgradeneeded = () => {
    const db = request.result;
    for (const name of [SECRETS, LIBRARY, ART, USED]) if (!db.objectStoreNames.contains(name)) db.createObjectStore(name);
  };
  try {
    return await requestToPromise(request);
  } catch {
    throw new StorageUnavailable();
  }
}

/** One store of [db], as promises. */
export class KeyValue {
  private readonly db: IDBDatabase;
  private readonly store: string;

  constructor(db: IDBDatabase, store: string) {
    this.db = db;
    this.store = store;
  }

  private tx(mode: IDBTransactionMode): IDBObjectStore {
    return this.db.transaction(this.store, mode).objectStore(this.store);
  }

  get<T>(key: string): Promise<T | undefined> {
    return requestToPromise(this.tx('readonly').get(key) as IDBRequest<T | undefined>);
  }

  async put(key: string, value: unknown): Promise<void> {
    const store = this.tx('readwrite');
    const committed = done(store.transaction);
    await requestToPromise(store.put(value, key));
    await committed;
  }

  async delete(key: string): Promise<void> {
    const store = this.tx('readwrite');
    const committed = done(store.transaction);
    await requestToPromise(store.delete(key));
    await committed;
  }

  async clear(): Promise<void> {
    const store = this.tx('readwrite');
    const committed = done(store.transaction);
    await requestToPromise(store.clear());
    await committed;
  }

  async keys(): Promise<string[]> {
    return (await requestToPromise(this.tx('readonly').getAllKeys())).map(String);
  }

  async entries<T>(): Promise<[string, T][]> {
    const store = this.tx('readonly');
    const [keys, values] = await Promise.all([requestToPromise(store.getAllKeys()), requestToPromise(store.getAll() as IDBRequest<T[]>)]);
    return keys.map((k, i) => [String(k), values[i]!]);
  }
}

/** A readwrite transaction's commit: the write is on disk once this resolves. */
function done(tx: IDBTransaction): Promise<void> {
  return new Promise((resolve, reject) => {
    tx.oncomplete = () => resolve();
    tx.onerror = () => reject(tx.error ?? new Error('IndexedDB transaction failed'));
    tx.onabort = () => reject(tx.error ?? new Error('IndexedDB transaction aborted'));
  });
}

/** Deletes a whole database; resolves once it's gone (it waits for any open connection to close). */
export function deleteDatabase(name: string, factory: IDBFactory | undefined = globalThis.indexedDB): Promise<void> {
  if (!factory) return Promise.resolve();
  return new Promise((resolve, reject) => {
    const request = factory.deleteDatabase(name);
    request.onsuccess = () => resolve();
    request.onerror = () => reject(request.error ?? new Error(`couldn’t delete ${name}`));
  });
}
