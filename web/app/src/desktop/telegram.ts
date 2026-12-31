import type { TelegramCacheSettings, TelegramChat, TelegramInfo, TelegramLibrary, TelegramProblem, TelegramSong } from '@opentune/shared/bridge';
import { useMutation, useQuery } from '@tanstack/react-query';
import { useEffect, useMemo } from 'react';
import type { Track } from '@/data/music/types';
import { useExtension } from '@/extension/useExtension';
import { queryClient } from '@/lib/queryClient';
import { usePlayer } from '@/state/player';
import { browserTelegramCall, hasBrowserSetup, hasBrowserTdlib, resumeBrowserTelegram, subscribeBrowserTelegram } from '@/telegram/host';
import { isDesktop } from './desktop';
import { isTelegramSong, rememberTelegramSongs } from './telegramMedia';

/**
 * Telegram's pages and Settings, over whichever Telegram this player has: the desktop app's
 * (web/desktop/src/main/telegram, TDLib in its main process, asked over the bridge), or, in a
 * plain browser, the web player's own (web/app/src/telegram, TDLib as WebAssembly in the page,
 * loaded only once Telegram is used). Both answer the same `telegram.*` requests, so the pages
 * are the same; this only shows the state and asks for changes.
 */

const telegramQueryKey = ['telegram'] as const;
const libraryQueryKey = ['telegram', 'library'] as const;
const setupQueryKey = ['telegram', 'browser-setup'] as const;
const manifestQueryKey = ['telegram', 'browser-manifest'] as const;

/** One Telegram, as the pages ask it. */
interface TelegramHost {
  readonly kind: 'desktop' | 'browser';
  call(method: string, params: Record<string, unknown>): Promise<unknown>;
  subscribe(listener: (info: TelegramInfo) => void): () => void;
}

const browserHost: TelegramHost = {
  kind: 'browser',
  call: (method, params) => browserTelegramCall(method, params),
  subscribe: (listener) => subscribeBrowserTelegram(listener),
};

/** The desktop app's Telegram, when its main process has one; the browser's elsewhere. */
function useTelegramHost(): TelegramHost | null {
  const extension = useExtension();
  const bridge = isDesktop && extension.state === 'present' && extension.extension.info.capabilities.includes('telegram') ? extension.extension.bridge : null;
  return useMemo((): TelegramHost | null => {
    if (!isDesktop) return browserHost;
    if (!bridge) return null;
    return {
      kind: 'desktop',
      call: (method, params) => bridge.call(method as never, params as never) as Promise<unknown>,
      subscribe: (listener) =>
        bridge.subscribe((event) => {
          if (event.event === 'telegram.state') listener(event.data);
        }),
    };
  }, [bridge]);
}

/** Whether the browser has a TDLib build to load (served beside the player); asked only where Telegram is offered. */
function useBrowserTdlib(enabled: boolean): boolean | undefined {
  const query = useQuery({
    queryKey: manifestQueryKey,
    queryFn: hasBrowserTdlib,
    enabled: enabled && !isDesktop,
    staleTime: Infinity,
  });
  // Not reached after a few tries: not offered, until the next time it's asked.
  return query.data ?? (query.isError ? false : undefined);
}

/**
 * Whether this app has Telegram at all: the desktop app with TDLib for this system, or a web
 * player deployed with its TDLib build; null while the browser is still finding out.
 */
export function useHasTelegram(): boolean | null {
  const host = useTelegramHost();
  const browser = useBrowserTdlib(true);
  return isDesktop ? host !== null : (browser ?? null);
}

/**
 * Telegram's state, kept current. [start]: a Telegram page is open, so in the browser Telegram
 * starts if it was set up here (elsewhere, the state is read without loading anything).
 */
export function useTelegram(options: { start?: boolean } = {}): TelegramInfo | null {
  const host = useTelegramHost();
  const browserReady = useBrowserTdlib(!!options.start);
  const query = useQuery({
    queryKey: telegramQueryKey,
    queryFn: () => host!.call('telegram.state', {}) as Promise<TelegramInfo>,
    enabled: !!host,
    staleTime: Infinity,
  });
  useEffect(() => {
    if (!host) return;
    return host.subscribe((info) => {
      const before = queryClient.getQueryData<TelegramInfo>(telegramQueryKey);
      queryClient.setQueryData(telegramQueryKey, info);
      // Signed in or out here: whether the browser has Telegram set up may have changed.
      if (host.kind === 'browser' && before?.state.step !== info.state.step) void queryClient.invalidateQueries({ queryKey: setupQueryKey });
    });
  }, [host]);
  useEffect(() => {
    if (options.start && host?.kind === 'browser' && browserReady) void resumeBrowserTelegram().catch(() => undefined);
  }, [options.start, host, browserReady]);
  return query.data ?? null;
}

/**
 * Whether Library › Telegram is shown: in the desktop app once signed in; in the browser once
 * Telegram was set up here (read from IndexedDB, without loading Telegram), until it's signed out.
 */
export function useTelegramInLibrary(): boolean {
  const host = useTelegramHost();
  const setUp = useQuery({
    queryKey: setupQueryKey,
    queryFn: hasBrowserSetup,
    enabled: host?.kind === 'browser',
    staleTime: Infinity,
  });
  // Only a browser that set Telegram up asks whether the TDLib build is still served.
  const served = useBrowserTdlib(host?.kind === 'browser' && setUp.data === true);
  const info = useTelegramInfoOnly(host?.kind === 'desktop' || setUp.data === true);
  if (!host) return false;
  if (host.kind === 'desktop') return info?.state.step === 'ready';
  return setUp.data === true && served === true && info?.state.step !== 'keys' && info?.state.step !== 'unavailable';
}

/** The state without starting anything, once [enabled]. */
function useTelegramInfoOnly(enabled: boolean): TelegramInfo | null {
  const host = useTelegramHost();
  const query = useQuery({
    queryKey: telegramQueryKey,
    queryFn: () => host!.call('telegram.state', {}) as Promise<TelegramInfo>,
    enabled: !!host && enabled,
    staleTime: Infinity,
  });
  useEffect(() => {
    if (!host || !enabled) return;
    return host.subscribe((info) => queryClient.setQueryData(telegramQueryKey, info));
  }, [host, enabled]);
  return query.data ?? null;
}

/** The library, fetched again whenever Telegram says it changed. */
export function useTelegramLibrary() {
  const host = useTelegramHost();
  const info = useTelegram();
  const ready = info?.state.step === 'ready';
  return useQuery({
    queryKey: [...libraryQueryKey, info?.revision ?? 0],
    queryFn: async (): Promise<TelegramLibrary> => {
      const library = (await host!.call('telegram.library', {})) as TelegramLibrary;
      rememberTelegramSongs(library.songs);
      return library;
    },
    enabled: !!host && ready,
    staleTime: Infinity,
    placeholderData: (previous) => previous,
  });
}

/** The chats the account can pick from, asked for when the picker opens. */
export function useTelegramChats(open: boolean) {
  const host = useTelegramHost();
  return useQuery({
    queryKey: [...telegramQueryKey, 'chats'],
    queryFn: () => host!.call('telegram.chats', {}) as Promise<TelegramChat[]>,
    enabled: !!host && open,
    staleTime: 60_000,
  });
}

export function useTelegramCacheSize(enabled: boolean) {
  const host = useTelegramHost();
  return useQuery({
    queryKey: [...telegramQueryKey, 'cache'],
    queryFn: () => host!.call('telegram.cacheSize', {}) as Promise<{ bytes: number | null }>,
    enabled: !!host && enabled,
    staleTime: 10_000,
  });
}

export type TelegramCall =
  | { method: 'telegram.connect'; apiId: string; apiHash: string }
  | { method: 'telegram.submitPhone'; phone: string }
  | { method: 'telegram.submitCode'; code: string }
  | { method: 'telegram.submitPassword'; password: string }
  | { method: 'telegram.resendCode' | 'telegram.useQr' | 'telegram.usePhone' | 'telegram.dismissProblem' | 'telegram.signOut' | 'telegram.forgetKeys' }
  | { method: 'telegram.setSources'; chatIds: number[] }
  | { method: 'telegram.sync'; full: boolean }
  | ({ method: 'telegram.setCache' } & TelegramCacheSettings);

export function useTelegramAction() {
  const host = useTelegramHost();
  return useMutation({
    mutationFn: async (call: TelegramCall): Promise<unknown> => {
      if (!host) throw new Error('Telegram isn’t available here');
      const { method, ...params } = call;
      return host.call(method, params);
    },
    onSuccess: (result, call) => {
      if (result && typeof result === 'object' && 'state' in result && 'revision' in result) {
        queryClient.setQueryData(telegramQueryKey, result as TelegramInfo);
      }
      if (call.method === 'telegram.setSources') void queryClient.invalidateQueries({ queryKey: [...telegramQueryKey, 'chats'] });
    },
  });
}

export function useClearTelegramCache() {
  const host = useTelegramHost();
  return useMutation({
    mutationFn: async () => {
      if (!host) throw new Error('Telegram isn’t available here');
      return host.call('telegram.clearCache', {}) as Promise<{ bytes: number | null }>;
    },
    onSuccess: (size) => queryClient.setQueryData([...telegramQueryKey, 'cache'], size),
  });
}

/** One line for Settings. */
export function telegramText(info: TelegramInfo | null): string {
  if (!info) return 'Checking…';
  const state = info.state;
  switch (state.step) {
    case 'unavailable':
      return isDesktop ? 'Not available on this computer' : 'Not available in this window';
    case 'keys':
      return 'Not set up';
    case 'ready':
      return info.syncing ? 'Reading your chats…' : info.songs === 1 ? '1 song' : `${info.songs.toLocaleString()} songs`;
    case 'signing-out':
      return 'Signing out…';
    case 'starting':
      // The browser, before Telegram is loaded in this page: it starts when Telegram is opened.
      return info.download?.loading ? 'Downloading…' : info.download ? 'Set up' : 'Starting…';
    default:
      return 'Signing in…';
  }
}

/** What went wrong, in words. */
export function telegramProblemText(problem: TelegramProblem): string {
  switch (problem.kind) {
    case 'wrong-code':
      return 'That code isn’t right. Check it and try again.';
    case 'code-expired':
      return 'That code has expired. Ask for a new one.';
    case 'wrong-password':
      return 'That password isn’t right.';
    case 'bad-phone':
      return 'Telegram doesn’t recognise that phone number. Include the country code, like +44.';
    case 'bad-keys':
      return 'Telegram didn’t accept that api_id and api_hash. Copy them again from my.telegram.org.';
    case 'flood-wait': {
      const minutes = Math.ceil(problem.seconds / 60);
      return `Telegram asks you to wait ${minutes <= 1 ? 'a minute' : minutes < 120 ? `${minutes} minutes` : `${Math.ceil(minutes / 60)} hours`} before trying again.`;
    }
    case 'network':
      return 'Can’t reach Telegram. Check your connection.';
    case 'cant-store-keys':
      return 'Your keys couldn’t be saved securely on this computer, so nothing was kept.';
    case 'choose-storage':
      return 'This computer has no keyring to seal your keys with. Choose below how NepTune keeps sign-ins, then try again.';
    case 'other':
      return problem.message || 'Something went wrong.';
  }
}

/** A Telegram song as the player's track: its id is the file's, so the queue, history and Now Playing treat it like any other. */
export function trackOfSong(song: TelegramSong): Track {
  return {
    videoId: song.id,
    title: song.title,
    artists: [{ name: song.artist, id: null }],
    album: song.album ? { name: song.album, id: null } : null,
    durationSec: song.durationSec,
    explicit: false,
    thumbnail: song.artworkUrl,
    index: song.trackNumber,
    plays: null,
  };
}

const MAX_REPORTED = 2000;

/**
 * Mounted once in the shell: tells the main process which Telegram songs are queued, so the
 * cache keeps them, and which plays next, so its start is fetched ahead.
 */
export function useTelegramQueueReporter(): void {
  const host = useTelegramHost();
  const info = useTelegramInfoOnly(host?.kind === 'desktop');
  // In the browser, only once Telegram runs (it isn't started for this).
  const browserInfo = useBrowserRunningInfo(host?.kind === 'browser');
  const ready = (info ?? browserInfo)?.state.step === 'ready';
  useEffect(() => {
    if (!host || !ready) return;
    let last = '';
    let timer: ReturnType<typeof setTimeout> | null = null;
    const report = () => {
      timer = null;
      const { queue, index } = usePlayer.getState();
      const ids = [...new Set(queue.map((e) => e.track.videoId).filter(isTelegramSong))].slice(0, MAX_REPORTED);
      const at = (i: number) => {
        const id = queue[i]?.track.videoId;
        return id && isTelegramSong(id) ? id : null;
      };
      const message = { ids, playing: at(index), next: at(index + 1) };
      const key = JSON.stringify(message);
      if (key === last) return;
      last = key;
      void host.call('telegram.queue', message).catch(() => undefined);
    };
    report();
    const unsubscribe = usePlayer.subscribe((state, previous) => {
      if (state.queue === previous.queue && state.index === previous.index) return;
      if (!timer) timer = setTimeout(report, 400);
    });
    return () => {
      unsubscribe();
      if (timer) clearTimeout(timer);
    };
  }, [host, ready]);
}

/** The browser Telegram's state as it pushes it, without asking (so without loading anything). */
function useBrowserRunningInfo(enabled: boolean): TelegramInfo | null {
  const query = useQuery({ queryKey: telegramQueryKey, queryFn: () => null as TelegramInfo | null, enabled: false, staleTime: Infinity });
  useEffect(() => {
    if (!enabled) return;
    return subscribeBrowserTelegram((info) => queryClient.setQueryData(telegramQueryKey, info));
  }, [enabled]);
  return enabled ? (query.data ?? null) : null;
}
