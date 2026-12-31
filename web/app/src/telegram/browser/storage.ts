import { imageType } from '@opentune/shared/telegram/range';
import type { ArtStore } from '@opentune/shared/telegram/service';
import type { LibraryStorage, TgTrack } from '@opentune/shared/telegram/store';
import { ART, KeyValue, LIBRARY } from './idb';

/**
 * The library and the covers in the browser, in NepTune's IndexedDB database (idb.ts). Neither
 * signs in to anything: chat names, song names and pictures, as the desktop keeps them in files.
 */

const DOC = 'doc';

/** The library document: read once before the service starts, written whole on each save. */
export async function libraryStorage(kv: KeyValue): Promise<LibraryStorage & { suspend(): void }> {
  const initial = await kv.get<string>(DOC).catch(() => undefined);
  let suspended = false;
  return {
    read: () => (typeof initial === 'string' ? initial : null),
    write(text) {
      // Another tab has Telegram now: its library is the one kept.
      if (suspended) return;
      void kv.put(DOC, text).catch(() => console.warn('[telegram] couldn’t save the library'));
    },
    suspend() {
      suspended = true;
    },
  };
}

/** Covers as Blobs, shown from object URLs made once per page. */
export class ArtCache implements ArtStore {
  private readonly kv: KeyValue;
  private readonly urls = new Map<string, string>();

  private constructor(kv: KeyValue) {
    this.kv = kv;
  }

  static async open(kv: KeyValue): Promise<ArtCache> {
    const art = new ArtCache(kv);
    for (const [id, blob] of await kv.entries<Blob>().catch(() => [] as [string, Blob][])) {
      if (blob instanceof Blob) art.urls.set(id, URL.createObjectURL(blob));
    }
    return art;
  }

  /** Where [t]'s cover shows from, once saved. */
  readonly url = (t: TgTrack): string | null => (t.thumbArt ? (this.urls.get(t.uniqueId) ?? null) : null);

  async save(uniqueId: string, bytes: Uint8Array | Blob): Promise<string> {
    const head = new Uint8Array(await (bytes instanceof Blob ? bytes.slice(0, 12).arrayBuffer() : Promise.resolve(bytes.slice(0, 12).buffer)));
    const blob = new Blob([bytes as BlobPart], { type: imageType(head) });
    await this.kv.put(uniqueId, blob);
    const before = this.urls.get(uniqueId);
    if (before) URL.revokeObjectURL(before);
    this.urls.set(uniqueId, URL.createObjectURL(blob));
    return uniqueId;
  }

  async remove(uniqueIds: readonly string[]): Promise<void> {
    for (const id of uniqueIds) {
      const url = this.urls.get(id);
      if (url) URL.revokeObjectURL(url);
      this.urls.delete(id);
      await this.kv.delete(id).catch(() => undefined);
    }
  }

  async clear(): Promise<void> {
    for (const url of this.urls.values()) URL.revokeObjectURL(url);
    this.urls.clear();
    await this.kv.clear();
  }
}

export const artKv = (db: IDBDatabase) => new KeyValue(db, ART);
export const libraryKv = (db: IDBDatabase) => new KeyValue(db, LIBRARY);
