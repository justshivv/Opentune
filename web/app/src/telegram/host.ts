import type { TelegramInfo } from '@opentune/shared/bridge';
import { create } from 'zustand';
import { NEPTUNE_DB, SEALED_PREFIX, SECRETS_STORE } from './names';

/**
 * Telegram in the plain web player: the part that loads with the player, kept small. It reads
 * from IndexedDB whether Telegram was set up in this browser, carries Telegram's state to the
 * pages and the download progress to the player, and imports the rest when it's first needed:
 * ./browserHost.ts (the manifest, the state before loading, starting), which in turn loads
 * ./browser/runtime.ts (the Telegram client) and TDLib's WebAssembly only once Telegram starts.
 *
 * The page asks it the same `telegram.*` questions it asks the desktop app's bridge.
 */

const browserHost = () => import('./browserHost');

/**
 * Whether Telegram was set up in this browser (sealed keys are kept): read without creating
 * anything, and without loading Telegram.
 */
export async function hasBrowserSetup(): Promise<boolean> {
  try {
    const factory = globalThis.indexedDB;
    if (!factory) return false;
    if (typeof factory.databases === 'function' && !(await factory.databases()).some((d) => d.name === NEPTUNE_DB)) return false;
    const db = await new Promise<IDBDatabase | null>((resolve) => {
      const request = factory.open(NEPTUNE_DB);
      request.onupgradeneeded = () => request.transaction?.abort();
      request.onsuccess = () => resolve(request.result);
      request.onerror = () => resolve(null);
    });
    if (!db) return false;
    try {
      if (!db.objectStoreNames.contains(SECRETS_STORE)) return false;
      const keys = await new Promise<IDBValidKey[]>((resolve) => {
        const request = db.transaction(SECRETS_STORE, 'readonly').objectStore(SECRETS_STORE).getAllKeys();
        request.onsuccess = () => resolve(request.result);
        request.onerror = () => resolve([]);
      });
      return keys.some((k) => String(k).startsWith(SEALED_PREFIX));
    } finally {
      db.close();
    }
  } catch {
    return false;
  }
}

const listeners = new Set<(info: TelegramInfo) => void>();

/** Telegram's state, as it changes, once it runs; subscribing loads nothing. */
export function subscribeBrowserTelegram(listener: (info: TelegramInfo) => void): () => void {
  listeners.add(listener);
  return () => listeners.delete(listener);
}

export function publishBrowserTelegram(info: TelegramInfo): void {
  for (const listener of [...listeners]) listener(info);
}

/** Whether this copy of the player is served with a TDLib build (asks for its manifest). */
export const hasBrowserTdlib = async (): Promise<boolean> => (await (await browserHost()).tdlibManifest()) !== null;

/** Opening a Telegram page: Telegram starts if it was set up in this browser (nothing loads otherwise). */
export const resumeBrowserTelegram = async (): Promise<void> => (await browserHost()).resumeBrowserTelegram();

/** A `telegram.*` request, as the pages ask the desktop bridge. */
export const browserTelegramCall = async (method: string, params: unknown): Promise<unknown> => (await browserHost()).browserTelegramCall(method, params);

/** A whole Telegram song as an object URL, downloading it first (its progress in useTelegramFetch). */
export const browserTelegramMedia = async (videoId: string, uniqueId: string, signal?: AbortSignal): Promise<{ url: string; mime: string }> =>
  (await browserHost()).browserTelegramMedia(videoId, uniqueId, signal);

// ---- Playing ----

/** How far the song about to play has downloaded, for the player to show. */
export const useTelegramFetch = create<{ videoId: string | null; received: number; total: number }>(() => ({ videoId: null, received: 0, total: 0 }));

/** The player's words for a Telegram song still downloading. */
export function telegramFetchText(p: { received: number; total: number }): string {
  return p.total > 0 ? `Downloading from Telegram · ${Math.min(99, Math.floor((p.received * 100) / p.total))}%` : 'Downloading from Telegram…';
}
