import type { TelegramInfo } from '@opentune/shared/bridge';
import type { BrowserTelegramRuntime } from './browser/runtime';
import { hasBrowserSetup, publishBrowserTelegram, useTelegramFetch } from './host';
import { parseManifest, type TdwebManifest } from './manifest';
import { TDLIB_DIR } from './names';

/**
 * Telegram in the plain web player, once anything about it is asked (a Telegram page or
 * Settings opened, a Telegram song played, or a browser that set it up): the manifest of the
 * TDLib build, the state before Telegram is loaded, and starting it. It's a small chunk of its
 * own (./host.ts imports it when it's needed); the shared Telegram code, tdweb's wrapper and the
 * IndexedDB keyring are in another (./browser/runtime.ts), loaded only once Telegram starts, and
 * TDLib's WebAssembly comes after that, from <base>/tdlib/, once there are keys to start it.
 */

const baseUrl = () => new URL(`${import.meta.env.BASE_URL}${TDLIB_DIR}`, window.location.href).href;

let manifestPromise: Promise<TdwebManifest | null> | null = null;

/**
 * The TDLib build's manifest beside the player; null when this copy has none (a dev server, or a
 * deploy without it). A request that didn't get through says nothing about that: it throws, and
 * the next one asks again.
 */
export function tdlibManifest(): Promise<TdwebManifest | null> {
  if (manifestPromise) return manifestPromise;
  const asked = fetch(new URL('manifest.json', baseUrl()), { cache: 'no-cache' }).then(async (response) => {
    if (response.status >= 500) throw new Error('Telegram’s library can’t be reached. Check your connection.');
    return response.ok ? parseManifest(await response.json().catch(() => null)) : null;
  });
  manifestPromise = asked;
  asked.catch(() => { if (manifestPromise === asked) manifestPromise = null; });
  return asked;
}

let runtime: Promise<BrowserTelegramRuntime> | null = null;

/** Loads and starts the browser Telegram, once. */
export function startBrowserTelegram(): Promise<BrowserTelegramRuntime> {
  runtime ??= (async () => {
    const manifest = await tdlibManifest();
    const { startBrowserTelegram: start } = await import('./browser/runtime');
    const started = await start({ baseUrl: baseUrl(), manifest });
    started.subscribe(publishBrowserTelegram);
    return started;
  })();
  const starting = runtime;
  starting.catch((error: unknown) => {
    if (runtime !== starting) return;
    runtime = null;
    // Said on the page, which would show it starting for good; opened again, it's tried again.
    const reason = error instanceof Error && error.message ? error.message : 'Telegram’s library didn’t load. Check your connection.';
    publishBrowserTelegram({ ...notLoadedInfo(null, true), state: { step: 'unavailable', reason } });
  });
  return starting;
}

/**
 * What the page sees before Telegram is loaded: the keys step and what continuing downloads,
 * or, when it was set up here, starting (it starts once a Telegram page is opened).
 */
export function notLoadedInfo(manifest: TdwebManifest | null, setUp: boolean): TelegramInfo {
  return {
    state: !manifest ? { step: 'unavailable', reason: 'Telegram isn’t part of this copy of the web player.' } : setUp ? { step: 'starting' } : { step: 'keys' },
    problem: null,
    busy: false,
    connection: null,
    sources: [],
    songs: 0,
    syncing: null,
    lastSync: null,
    cache: { limitMb: 2048, clearAfterDays: 0 },
    revision: 0,
    download: manifest ? { bytes: manifest.bytes, loading: false } : null,
  };
}

/** Opening a Telegram page: Telegram starts if it was set up in this browser (nothing loads otherwise). */
export async function resumeBrowserTelegram(): Promise<void> {
  if (runtime || !(await tdlibManifest()) || !(await hasBrowserSetup())) return;
  const started = await startBrowserTelegram();
  publishBrowserTelegram(started.info());
}

/**
 * The browser's answer to a `telegram.*` request. Before Telegram is loaded, the state is
 * answered without loading it, and the queue is ignored; any other request loads it first.
 */
export async function browserTelegramCall(method: string, params: unknown): Promise<unknown> {
  if (!runtime) {
    if (method === 'telegram.state') return notLoadedInfo(await tdlibManifest(), await hasBrowserSetup());
    if (method === 'telegram.queue' || method === 'telegram.cacheSize') return method === 'telegram.queue' ? {} : { bytes: null };
  }
  return (await startBrowserTelegram()).request(method, params);
}

/** Object URLs handed to the player: the current song's and the one before, so neither is cut off mid-switch. */
const handedOut: { videoId: string; url: string; mime: string }[] = [];

/** A whole Telegram song as an object URL, downloading it first if it isn't here. */
export async function browserTelegramMedia(videoId: string, uniqueId: string, signal?: AbortSignal): Promise<{ url: string; mime: string }> {
  const kept = handedOut.find((h) => h.videoId === videoId);
  if (kept) return { url: kept.url, mime: kept.mime };
  const started = await startBrowserTelegram();
  useTelegramFetch.setState({ videoId, received: 0, total: 0 });
  try {
    const { blob, mime } = await started.media(uniqueId, (p) => useTelegramFetch.setState({ videoId, received: p.received, total: p.total }), signal);
    const url = URL.createObjectURL(blob);
    handedOut.push({ videoId, url, mime });
    while (handedOut.length > 2) URL.revokeObjectURL(handedOut.shift()!.url);
    return { url, mime };
  } finally {
    if (useTelegramFetch.getState().videoId === videoId) useTelegramFetch.setState({ videoId: null, received: 0, total: 0 });
  }
}
