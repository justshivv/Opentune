import type { TelegramInfo } from '@opentune/shared/bridge';
import { DEFAULT_CACHE, TelegramStore } from '@opentune/shared/telegram/store';
import { TDWEB_INSTANCE } from '../names';
import { BrowserTelegramClient } from './client';
import type { FetchProgress } from './download';
import { tdwebFileStore } from './fileCache';
import { deleteDatabase, KeyValue, openNeptuneDb, StorageUnavailable, USED } from './idb';
import { BrowserSecrets } from './secrets';
import { BrowserTelegram, type TelegramBlob } from './service';
import { ArtCache, artKv, libraryKv, libraryStorage } from './storage';
import { createTdwebTransport, loadTdweb, tdwebDatabases, type TdwebConstructor, type TdwebManifest, type TdwebTransport } from './tdweb';

/**
 * The web player's Telegram, put together: loaded (as its own chunk) only when the listener
 * opens Telegram or plays a song from it, never with the player. TDLib itself (tdweb.js, its
 * worker and its .wasm) is downloaded only once there are keys to start it with.
 */

export interface BrowserTelegramRuntime {
  info(): TelegramInfo;
  subscribe(listener: (info: TelegramInfo) => void): () => void;
  request(method: string, params: unknown): Promise<unknown>;
  /** The whole of a Telegram song (`tg:` id), once the account is signed in. */
  media(uniqueId: string, onProgress: (p: FetchProgress) => void, signal?: AbortSignal): Promise<TelegramBlob>;
}

const READY_WAIT_MS = 60_000;

function device() {
  const ua = navigator.userAgent;
  const browser = /Edg\//.test(ua) ? 'Edge' : /Firefox\//.test(ua) ? 'Firefox' : /Chrome\//.test(ua) ? 'Chrome' : /Safari\//.test(ua) ? 'Safari' : 'Web browser';
  const system = /Windows/.test(ua) ? 'Windows' : /Mac OS X/.test(ua) ? 'macOS' : /Android/.test(ua) ? 'Android' : /iPhone|iPad/.test(ua) ? 'iOS' : /Linux/.test(ua) ? 'Linux' : 'Web';
  return { model: browser, system, appVersion: 'NepTune Web', language: (navigator.language || 'en').split('-')[0] || 'en' };
}

/** Telegram where the browser won't keep anything (StorageUnavailable): it says so, and does nothing else. */
function unavailable(reason: string): BrowserTelegramRuntime {
  const info: TelegramInfo = {
    state: { step: 'unavailable', reason },
    problem: null,
    busy: false,
    connection: null,
    sources: [],
    songs: 0,
    syncing: null,
    lastSync: null,
    cache: DEFAULT_CACHE,
    revision: 0,
  };
  return {
    info: () => info,
    subscribe: () => () => undefined,
    request: async (method) => {
      if (method === 'telegram.state' || method === 'telegram.dismissProblem') return info;
      if (method === 'telegram.queue') return {};
      throw Object.assign(new Error(reason), { code: 'unsupported' });
    },
    media: async () => {
      throw new Error(reason);
    },
  };
}

export async function startBrowserTelegram(options: { baseUrl: string; manifest: TdwebManifest | null }): Promise<BrowserTelegramRuntime> {
  let db: IDBDatabase;
  let secrets: BrowserSecrets;
  try {
    db = await openNeptuneDb();
    secrets = await BrowserSecrets.open({ backend: async () => new KeyValue(db, 'secrets') });
  } catch (error) {
    return unavailable(error instanceof StorageUnavailable ? error.message : new StorageUnavailable().message);
  }
  const { manifest, baseUrl } = options;
  const listeners = new Set<(info: TelegramInfo) => void>();
  let Ctor: TdwebConstructor | null = null;
  let loading = false;
  let current: TdwebTransport | null = null;

  const library = await libraryStorage(libraryKv(db));
  const art = await ArtCache.open(artKv(db));
  const used = new KeyValue(db, USED);
  const store = new TelegramStore(library);

  const decorate = (info: TelegramInfo): TelegramInfo => ({ ...info, download: Ctor || !manifest ? null : { bytes: manifest.bytes, loading } });
  const service = new BrowserTelegram({
    store,
    library,
    safe: secrets,
    create: manifest
      ? () => {
          if (!Ctor) throw new Error('Telegram’s library isn’t loaded yet.');
          const transport = createTdwebTransport(Ctor, TDWEB_INSTANCE);
          current = transport;
          return { client: new BrowserTelegramClient(transport), closed: transport.closed, closedElsewhere: transport.closedElsewhere };
        }
      : null,
    unavailableReason: 'Telegram isn’t part of this copy of the web player.',
    async wipe() {
      current?.terminate();
      current = null;
      await Promise.all(tdwebDatabases(TDWEB_INSTANCE).map((name) => deleteDatabase(name)));
      await used.clear().catch(() => undefined);
    },
    device: device(),
    art,
    files: tdwebFileStore(TDWEB_INSTANCE),
    used,
    broadcast: (info) => {
      const shown = decorate(info);
      for (const listener of [...listeners]) listener(shown);
    },
  });
  const push = () => {
    const shown = decorate(service.info());
    for (const listener of [...listeners]) listener(shown);
  };

  /** Downloads TDLib (the first time; the browser keeps it after) before anything starts it. */
  const ensureTdlib = async (): Promise<void> => {
    if (Ctor || !manifest) return;
    loading = true;
    push();
    try {
      Ctor = await loadTdweb(baseUrl, manifest);
    } finally {
      loading = false;
      push();
    }
  };

  // Signed in before: TDLib is loaded and the session opened again. Otherwise TDLib waits for keys.
  if (secrets.get('telegram.keys') !== null) {
    // Not loaded: said so, and started over the next time it's asked. Started without it, it stayed broken until a reload.
    await ensureTdlib().catch((error: unknown) => {
      db.close();
      throw error;
    });
    // Keep what's stored from being evicted under storage pressure, where the browser allows it.
    void navigator.storage?.persist?.().catch(() => false);
  }
  service.start();

  const waitReady = () =>
    new Promise<void>((resolve, reject) => {
      const check = (info: TelegramInfo) => {
        const step = info.state.step;
        if (step === 'ready') return true;
        if (step !== 'starting') {
          reject(Object.assign(new Error(step === 'unavailable' ? info.state.reason : 'Sign in to Telegram again in Settings › Telegram to play this song.'), { code: 'unauthenticated' }));
          return true;
        }
        return false;
      };
      if (check(decorate(service.info()))) return resolve();
      const timer = setTimeout(() => {
        off();
        reject(new Error('Telegram didn’t start in time'));
      }, READY_WAIT_MS);
      listeners.add(listener);
      const off = () => listeners.delete(listener);
      function listener(info: TelegramInfo) {
        if (!check(info)) return;
        clearTimeout(timer);
        off();
        resolve();
      }
    });

  return {
    info: () => decorate(service.info()),
    subscribe(listener) {
      listeners.add(listener);
      return () => listeners.delete(listener);
    },
    async request(method, params) {
      if (method === 'telegram.connect') {
        await ensureTdlib().catch((error: unknown) => {
          throw Object.assign(new Error(error instanceof Error ? error.message : 'Telegram’s library didn’t load'), { code: 'unavailable' });
        });
        void navigator.storage?.persist?.().catch(() => false);
      }
      const answer = await service.request(method, params);
      return answer && typeof answer === 'object' && 'state' in answer && 'revision' in answer ? decorate(answer as TelegramInfo) : answer;
    },
    async media(uniqueId, onProgress, signal) {
      await waitReady();
      return service.media(uniqueId, onProgress, signal);
    },
  };
}
