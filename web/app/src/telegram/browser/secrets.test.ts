import { describe, expect, it } from 'vitest';
import { indexedDbBackend, BrowserSecrets, type SecretBackend } from './secrets';
import { openNeptuneDb, StorageUnavailable } from './idb';

/** IndexedDB as the store sees it, in memory: values are kept as given (structured clone keeps a CryptoKey a CryptoKey). */
function memoryBackend(): SecretBackend & { data: Map<string, unknown> } {
  const data = new Map<string, unknown>();
  return {
    data,
    get: async (key) => data.get(key),
    put: async (key, value) => void data.set(key, value),
    delete: async (key) => void data.delete(key),
    keys: async () => [...data.keys()],
  };
}

const KEYS = JSON.stringify({ apiId: 1234567, apiHash: '0123456789abcdef0123456789abcdef', databaseKey: 'AAAA' });

describe('BrowserSecrets', () => {
  it('round-trips a value through AES-GCM under a non-extractable key, never keeping it readable', async () => {
    const backend = memoryBackend();
    const first = await BrowserSecrets.open({ backend: async () => backend });
    await first.set('telegram', KEYS);
    expect(first.get('telegram')).toBe(KEYS);
    expect(first.mode()).toBe('keystore');

    const key = backend.data.get('wrapping-key') as CryptoKey;
    expect(key).toBeInstanceOf(CryptoKey);
    expect(key.extractable).toBe(false);
    expect(key.algorithm).toMatchObject({ name: 'AES-GCM', length: 256 });
    await expect(crypto.subtle.exportKey('raw', key)).rejects.toThrow();

    // What's stored is ciphertext: neither the hash nor the id is in it.
    const sealed = backend.data.get('entry:telegram') as { iv: Uint8Array; data: ArrayBuffer };
    expect(sealed.iv.byteLength).toBe(12);
    const stored = new TextDecoder().decode(sealed.data);
    expect(stored).not.toContain('0123456789abcdef');
    expect(stored).not.toContain('1234567');

    // A new page reads it back with the kept key.
    const again = await BrowserSecrets.open({ backend: async () => backend });
    expect(again.get('telegram')).toBe(KEYS);

    await again.set('telegram', null);
    expect(again.get('telegram')).toBeNull();
    expect(backend.data.has('entry:telegram')).toBe(false);
  });

  it('seals each value with a fresh IV and its name as additional data', async () => {
    const backend = memoryBackend();
    const secrets = await BrowserSecrets.open({ backend: async () => backend });
    await secrets.set('a', 'same');
    await secrets.set('b', 'same');
    const a = backend.data.get('entry:a') as { iv: Uint8Array };
    const b = backend.data.get('entry:b') as { iv: Uint8Array };
    expect([...a.iv]).not.toEqual([...b.iv]);
    // Moved to another name, the value can't be opened: it's dropped rather than misread.
    backend.data.set('entry:c', backend.data.get('entry:a'));
    const reopened = await BrowserSecrets.open({ backend: async () => backend });
    expect(reopened.get('a')).toBe('same');
    expect(reopened.get('c')).toBeNull();
    expect(backend.data.has('entry:c')).toBe(false);
  });

  it('drops values sealed under a key that is gone', async () => {
    const backend = memoryBackend();
    const secrets = await BrowserSecrets.open({ backend: async () => backend });
    await secrets.set('telegram', KEYS);
    backend.data.delete('wrapping-key');
    const fresh = await BrowserSecrets.open({ backend: async () => backend });
    expect(fresh.get('telegram')).toBeNull();
    expect(backend.data.has('entry:telegram')).toBe(false);
  });

  it('refuses, keeping nothing, without WebCrypto', async () => {
    const backend = memoryBackend();
    await expect(BrowserSecrets.open({ backend: async () => backend, subtle: undefined })).rejects.toBeInstanceOf(StorageUnavailable);
    expect(backend.data.size).toBe(0);
  });

  it('refuses without IndexedDB, or when it fails to open', async () => {
    await expect(BrowserSecrets.open({ backend: () => indexedDbBackend(undefined as unknown as IDBFactory) })).rejects.toBeInstanceOf(StorageUnavailable);
    // Node has no indexedDB at all: the default backend refuses as a private window does.
    expect(globalThis.indexedDB).toBeUndefined();
    await expect(BrowserSecrets.open()).rejects.toBeInstanceOf(StorageUnavailable);
    const throwing = { open: () => { throw new DOMException('denied', 'SecurityError'); } } as unknown as IDBFactory;
    await expect(openNeptuneDb(throwing)).rejects.toBeInstanceOf(StorageUnavailable);
    await expect(BrowserSecrets.open({ backend: async () => { throw new Error('no'); } })).rejects.toBeInstanceOf(StorageUnavailable);
  });

  it('refuses when the browser cannot keep the sealing key', async () => {
    const backend = memoryBackend();
    // A store that drops what it's given (as one that can't clone a CryptoKey would).
    const forgetful: SecretBackend = { ...backend, put: async () => undefined };
    await expect(BrowserSecrets.open({ backend: async () => forgetful })).rejects.toBeInstanceOf(StorageUnavailable);
  });

  it('refuses a sealing key that could be exported', async () => {
    const backend = memoryBackend();
    backend.data.set('wrapping-key', await crypto.subtle.generateKey({ name: 'AES-GCM', length: 256 }, true, ['encrypt', 'decrypt']));
    await expect(BrowserSecrets.open({ backend: async () => backend })).rejects.toBeInstanceOf(StorageUnavailable);
  });
});
