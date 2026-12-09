import type { TelegramCacheSettings, TelegramChat, TelegramInfo, TelegramLibrary, TelegramProblem, TelegramSong } from '@opentune/shared/bridge';
import { useMutation, useQuery } from '@tanstack/react-query';
import { useEffect } from 'react';
import type { Track } from '@/data/music/types';
import { getBridge } from '@/extension/bridge';
import { useExtension } from '@/extension/useExtension';
import { queryClient } from '@/lib/queryClient';
import { usePlayer } from '@/state/player';
import { isTelegramSong, rememberTelegramSongs } from './telegramMedia';

/**
 * Telegram in the desktop app (web/desktop/src/main/telegram): the sign-in, the chats music is
 * read from, the library built from them, and the cache. TDLib runs in the main process; this
 * only shows its state and asks it to act. Never offered in the plain web player: there is no
 * bridge with the 'telegram' capability there.
 */

const telegramQueryKey = ['desktop', 'telegram'] as const;
const libraryQueryKey = ['desktop', 'telegram', 'library'] as const;

function useTelegramBridge() {
  const extension = useExtension();
  return extension.state === 'present' && extension.extension.info.capabilities.includes('telegram') ? extension.extension.bridge : null;
}

/** Whether this app has Telegram at all (the desktop app, with TDLib for this system). */
export function useHasTelegram(): boolean {
  return useTelegramBridge() !== null;
}

export function useTelegram(): TelegramInfo | null {
  const bridge = useTelegramBridge();
  const query = useQuery({
    queryKey: telegramQueryKey,
    queryFn: () => bridge!.call('telegram.state', {}),
    enabled: !!bridge,
    staleTime: Infinity,
  });
  useEffect(() => {
    if (!bridge) return;
    return bridge.subscribe((event) => {
      if (event.event === 'telegram.state') queryClient.setQueryData(telegramQueryKey, event.data);
    });
  }, [bridge]);
  return query.data ?? null;
}

/** The library, fetched again whenever the main process says it changed. */
export function useTelegramLibrary() {
  const bridge = useTelegramBridge();
  const info = useTelegram();
  const ready = info?.state.step === 'ready';
  return useQuery({
    queryKey: [...libraryQueryKey, info?.revision ?? 0],
    queryFn: async (): Promise<TelegramLibrary> => {
      const library = await bridge!.call('telegram.library', {});
      rememberTelegramSongs(library.songs);
      return library;
    },
    enabled: !!bridge && ready,
    staleTime: Infinity,
    placeholderData: (previous) => previous,
  });
}

/** The chats the account can pick from, asked for when the picker opens. */
export function useTelegramChats(open: boolean) {
  const bridge = useTelegramBridge();
  return useQuery({
    queryKey: [...telegramQueryKey, 'chats'],
    queryFn: (): Promise<TelegramChat[]> => bridge!.call('telegram.chats', {}),
    enabled: !!bridge && open,
    staleTime: 60_000,
  });
}

export function useTelegramCacheSize(enabled: boolean) {
  const bridge = useTelegramBridge();
  return useQuery({
    queryKey: [...telegramQueryKey, 'cache'],
    queryFn: () => bridge!.call('telegram.cacheSize', {}),
    enabled: !!bridge && enabled,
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
  return useMutation({
    mutationFn: async (call: TelegramCall): Promise<unknown> => {
      const bridge = getBridge();
      if (!bridge) throw new Error('The desktop app is not answering');
      switch (call.method) {
        case 'telegram.connect':
          return bridge.call(call.method, { apiId: call.apiId, apiHash: call.apiHash });
        case 'telegram.submitPhone':
          return bridge.call(call.method, { phone: call.phone });
        case 'telegram.submitCode':
          return bridge.call(call.method, { code: call.code });
        case 'telegram.submitPassword':
          return bridge.call(call.method, { password: call.password });
        case 'telegram.setSources':
          return bridge.call(call.method, { chatIds: call.chatIds });
        case 'telegram.sync':
          return bridge.call(call.method, { full: call.full });
        case 'telegram.setCache':
          return bridge.call(call.method, { limitMb: call.limitMb, clearAfterDays: call.clearAfterDays });
        default:
          return bridge.call(call.method, {});
      }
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
  return useMutation({
    mutationFn: async () => {
      const bridge = getBridge();
      if (!bridge) throw new Error('The desktop app is not answering');
      return bridge.call('telegram.clearCache', {});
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
      return 'Not available on this computer';
    case 'keys':
      return 'Not set up';
    case 'ready':
      return info.syncing ? 'Reading your chats…' : info.songs === 1 ? '1 song' : `${info.songs.toLocaleString()} songs`;
    case 'signing-out':
      return 'Signing out…';
    case 'starting':
      return 'Starting…';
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
  const bridge = useTelegramBridge();
  const info = useTelegram();
  const ready = info?.state.step === 'ready';
  useEffect(() => {
    if (!bridge || !ready) return;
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
      void bridge.call('telegram.queue', message).catch(() => undefined);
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
  }, [bridge, ready]);
}
