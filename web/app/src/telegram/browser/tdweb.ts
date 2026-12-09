import type { TdTransport } from '@opentune/shared/telegram/client';
import { assertReadOnly, typeOf, type TdObject } from '@opentune/shared/telegram/tdjson';
import type { TdwebManifest } from '../manifest';

export type { TdwebManifest };

/**
 * TDLib in the browser: tdweb, TDLib's own JavaScript wrapper (td/example/web/tdweb) around TDLib
 * 1.8.70 built to WebAssembly from pinned sources (third_party/tdlib/build-web.sh). The build
 * is served beside the player at <base>/tdlib/ and loaded only when Telegram is used: tdweb.js
 * (the wrapper, a UMD script), which starts a Web Worker that loads TDLib's .wasm.
 *
 * Every request passes assertReadOnly here as well as in the client above it, so nothing but
 * the read-only calls in READ_ONLY_METHODS can reach TDLib through this transport.
 */

/** tdweb's TdClient, as far as NepTune uses it. */
export interface TdwebClient {
  send(query: TdObject): Promise<TdObject>;
  /** tdweb calls this itself when another tab's TdClient takes the same database over. */
  close?: () => void;
  worker?: Worker;
}

export interface TdwebOptions {
  instanceName: string;
  isBackground: boolean;
  jsLogVerbosityLevel: 'error' | 'warning' | 'info' | 'log' | 'debug';
  logVerbosityLevel: number;
  useDatabase: boolean;
  readOnly: boolean;
  onUpdate(update: TdObject): void;
}

export type TdwebConstructor = new (options: TdwebOptions) => TdwebClient;

/** The IndexedDB databases tdweb keeps for [instanceName]: its files, and TDLib's database (IDBFS mounted at /<name>/dbfs). */
export const tdwebDatabases = (instanceName: string): string[] => [instanceName, `/${instanceName}/dbfs`];

let loading: Promise<TdwebConstructor> | null = null;

/** Loads tdweb.js once (a classic script: it's a UMD bundle that sets window.tdweb). */
export function loadTdweb(baseUrl: string, manifest: TdwebManifest): Promise<TdwebConstructor> {
  loading ??= new Promise<TdwebConstructor>((resolve, reject) => {
    const script = document.createElement('script');
    // The commit busts an old copy of the wrapper's fixed name; its worker and .wasm are named by content.
    script.src = new URL(`${manifest.entry}?v=${encodeURIComponent(manifest.commit.slice(0, 12))}`, baseUrl).href;
    script.async = true;
    // The wrapper's hash from the manifest: the browser runs it only if it's the file that was built.
    const sum = manifest.files.find((f) => f.name === manifest.entry)?.sha256;
    if (sum && /^[0-9a-f]{64}$/.test(sum)) script.integrity = `sha256-${btoa(String.fromCharCode(...(sum.match(/../g) ?? []).map((h) => parseInt(h, 16))))}`;
    script.onload = () => {
      const lib = (window as { tdweb?: { default?: unknown } | unknown }).tdweb as { default?: unknown } | undefined;
      const ctor = (lib && typeof lib === 'object' && 'default' in lib ? lib.default : lib) as TdwebConstructor | undefined;
      if (typeof ctor === 'function') resolve(withWorkerBase(ctor, baseUrl));
      else reject(new Error('Telegram’s library loaded, but not as expected'));
    };
    script.onerror = () => reject(new Error('Telegram’s library didn’t download'));
    document.head.append(script);
  }).catch((error: unknown) => {
    loading = null;
    throw error;
  });
  return loading;
}

/**
 * tdweb's constructor starts its worker at a URL relative to the page (webpack's public path is
 * empty), not to tdweb.js. While it's constructed, Worker resolves relative URLs against
 * [baseUrl] instead; it's put back at once, as the worker starts synchronously.
 */
export function withWorkerBase(ctor: TdwebConstructor, baseUrl: string): TdwebConstructor {
  return class extends (ctor as unknown as new (options: TdwebOptions) => object) {
    constructor(options: TdwebOptions) {
      const Native = globalThis.Worker;
      const Rebased = class extends Native {
        constructor(url: string | URL, workerOptions?: WorkerOptions) {
          super(new URL(String(url), baseUrl), workerOptions);
        }
      };
      globalThis.Worker = Rebased;
      try {
        super(options);
      } finally {
        globalThis.Worker = Native;
      }
    }
  } as unknown as TdwebConstructor;
}

/** A transport over one tdweb client, as TdlTelegramClient takes it. */
export interface TdwebTransport extends TdTransport {
  /** TDLib closed (authorizationStateClosed). */
  closed: Promise<void>;
  /** TDLib was closed because another tab's NepTune took its database over. */
  closedElsewhere(): boolean;
  /** The worker, stopped outright (after a close that didn't finish). */
  terminate(): void;
}

export function createTdwebTransport(Ctor: TdwebConstructor, instanceName: string): TdwebTransport {
  const listeners = new Set<(update: TdObject) => void>();
  let resolveClosed!: () => void;
  const closed = new Promise<void>((resolve) => (resolveClosed = resolve));
  let elsewhere = false;
  const client = new Ctor({
    instanceName,
    isBackground: false,
    // Neither tdweb's own log nor TDLib's: they'd name requests, and so what was typed at sign-in.
    jsLogVerbosityLevel: 'error',
    logVerbosityLevel: 0,
    useDatabase: true,
    readOnly: false,
    onUpdate(update) {
      const type = typeOf(update);
      if (type === 'updateFatalError') console.warn('[telegram] TDLib stopped with an error');
      for (const listener of [...listeners]) listener(update);
      if (type === 'updateAuthorizationState' && typeOf((update as { authorization_state?: unknown }).authorization_state) === 'authorizationStateClosed') resolveClosed();
    },
  });
  // tdweb closes a client itself only when another tab's starts on the same database.
  const close = client.close?.bind(client);
  if (close) {
    client.close = () => {
      elsewhere = true;
      close();
    };
  }
  return {
    invoke(request) {
      assertReadOnly(request);
      // tdweb writes its own '@extra' into the query: it gets a copy.
      return client.send({ ...request });
    },
    onUpdate(listener) {
      listeners.add(listener);
      return () => listeners.delete(listener);
    },
    closed,
    closedElsewhere: () => elsewhere,
    terminate() {
      client.worker?.terminate();
      resolveClosed();
    },
  };
}
