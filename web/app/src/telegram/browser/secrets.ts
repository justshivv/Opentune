import type { KeySafe } from '@opentune/shared/telegram/session';
import { SEALED_PREFIX } from '../names';
import { KeyValue, openNeptuneDb, SECRETS, StorageUnavailable } from './idb';

/**
 * The browser's keyring for Telegram: the listener's api_id and api_hash and TDLib's database
 * key (session.ts keeps the three as one entry), sealed with AES-GCM under a key WebCrypto made
 * NON-EXTRACTABLE and that IndexedDB keeps as a CryptoKey: script on this page can use it, but
 * no script can read its bytes out, and it never appears in storage as anything but that
 * handle. Nothing here is ever written to localStorage or the console.
 *
 * Where there's no IndexedDB or WebCrypto (some private windows), it refuses outright
 * (StorageUnavailable) rather than keeping anything in plain text, and Telegram says it needs
 * the browser's normal storage.
 *
 * The page's origin is justshivv.github.io, which every GitHub Pages site of that account shares:
 * their pages could open this same IndexedDB. The sealing key can't be exported, but a page on
 * the same origin could still ask WebCrypto to use it; keeping secrets here is as safe as that
 * origin, as everything a web page keeps is.
 */

const WRAPPING_KEY = 'wrapping-key';
const ENTRY = SEALED_PREFIX;

/** One sealed value: AES-GCM with a fresh 96-bit IV, the entry's name as additional data. */
export interface Sealed {
  iv: Uint8Array<ArrayBuffer>;
  data: ArrayBuffer;
}

/** Where sealed values and the sealing key are kept: IndexedDB in the page, a Map in tests. */
export interface SecretBackend {
  get(key: string): Promise<unknown>;
  put(key: string, value: unknown): Promise<void>;
  delete(key: string): Promise<void>;
  keys(): Promise<string[]>;
}

export async function indexedDbBackend(factory?: IDBFactory): Promise<SecretBackend> {
  const db = await openNeptuneDb(factory);
  return new KeyValue(db, SECRETS);
}

const encoder = new TextEncoder();
const decoder = new TextDecoder();

export class BrowserSecrets implements KeySafe {
  private readonly backend: SecretBackend;
  private readonly key: CryptoKey;
  private readonly subtle: SubtleCrypto;
  private readonly values: Map<string, string>;

  private constructor(backend: SecretBackend, key: CryptoKey, subtle: SubtleCrypto, values: Map<string, string>) {
    this.backend = backend;
    this.key = key;
    this.subtle = subtle;
    this.values = values;
  }

  /**
   * Opens the store and unseals what's in it. Throws StorageUnavailable when the browser has no
   * IndexedDB or WebCrypto here, or won't keep the sealing key.
   */
  static async open(options: { backend?: () => Promise<SecretBackend>; subtle?: SubtleCrypto | undefined } = {}): Promise<BrowserSecrets> {
    const subtle = 'subtle' in options ? options.subtle : globalThis.crypto?.subtle;
    if (!subtle) throw new StorageUnavailable();
    let backend: SecretBackend;
    try {
      backend = await (options.backend ?? (() => indexedDbBackend()))();
    } catch {
      throw new StorageUnavailable();
    }
    let key: CryptoKey;
    try {
      const stored = await backend.get(WRAPPING_KEY);
      if (isCryptoKey(stored)) key = stored;
      else {
        key = await subtle.generateKey({ name: 'AES-GCM', length: 256 }, false, ['encrypt', 'decrypt']);
        await backend.put(WRAPPING_KEY, key);
        // Read back: a browser that can't keep a CryptoKey can't unseal anything later.
        if (!isCryptoKey(await backend.get(WRAPPING_KEY))) throw new Error('not kept');
      }
    } catch {
      throw new StorageUnavailable();
    }
    if (key.extractable) throw new StorageUnavailable('The key that seals your Telegram keys could be read out of the browser; nothing was kept.');
    const values = new Map<string, string>();
    for (const name of await backend.keys()) {
      if (!name.startsWith(ENTRY)) continue;
      const entry = name.slice(ENTRY.length);
      const sealed = (await backend.get(name)) as Sealed | undefined;
      try {
        if (!sealed) continue;
        values.set(entry, await unseal(subtle, key, entry, sealed));
      } catch {
        // Sealed under a key that's gone, or damaged: it can never be read, so it goes.
        await backend.delete(name).catch(() => undefined);
      }
    }
    return new BrowserSecrets(backend, key, subtle, values);
  }

  get(name: string): string | null {
    return this.values.get(name) ?? null;
  }

  /** Seals and keeps [value] (null deletes it); resolves once it's in IndexedDB. */
  async set(name: string, value: string | null): Promise<void> {
    if (value === null) {
      await this.backend.delete(ENTRY + name);
      this.values.delete(name);
      return;
    }
    await this.backend.put(ENTRY + name, await seal(this.subtle, this.key, name, value));
    this.values.set(name, value);
  }

  mode(): 'keystore' {
    return 'keystore';
  }
}

function isCryptoKey(value: unknown): value is CryptoKey {
  return typeof CryptoKey !== 'undefined' ? value instanceof CryptoKey : !!value && typeof value === 'object' && 'algorithm' in value && 'usages' in value;
}

export async function seal(subtle: SubtleCrypto, key: CryptoKey, name: string, value: string): Promise<Sealed> {
  const iv = globalThis.crypto.getRandomValues(new Uint8Array(12));
  const data = await subtle.encrypt({ name: 'AES-GCM', iv, additionalData: encoder.encode(name) }, key, encoder.encode(value));
  return { iv, data };
}

export async function unseal(subtle: SubtleCrypto, key: CryptoKey, name: string, sealed: Sealed): Promise<string> {
  const plain = await subtle.decrypt({ name: 'AES-GCM', iv: sealed.iv, additionalData: encoder.encode(name) }, key, sealed.data);
  return decoder.decode(plain);
}
