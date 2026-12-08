import type { LastFmState } from '@opentune/shared/bridge';
import { useMutation, useQuery } from '@tanstack/react-query';
import { useEffect } from 'react';
import { getBridge } from '@/extension/bridge';
import { useExtension } from '@/extension/useExtension';
import { queryClient } from '@/lib/queryClient';
import { getAudio, usePlayer } from '@/state/player';
import { ListenTracker } from './lastfmListen';

/**
 * Last.fm in the desktop app (web/desktop, lastfm.ts holds the session and sends): its state
 * for Settings, and the listen tracker that tells it what's playing and what was heard.
 */

const lastFmQueryKey = ['desktop', 'lastfm'] as const;

function useLastFmBridge() {
  const extension = useExtension();
  return extension.state === 'present' && extension.extension.info.capabilities.includes('lastfm') ? extension.extension.bridge : null;
}

export function useLastFm(): LastFmState | null {
  const bridge = useLastFmBridge();
  const query = useQuery({
    queryKey: lastFmQueryKey,
    queryFn: () => bridge!.call('lastfm.state', {}),
    enabled: !!bridge,
    staleTime: 30_000,
  });
  useEffect(() => {
    if (!bridge) return;
    return bridge.subscribe((event) => {
      if (event.event === 'lastfm.state') queryClient.setQueryData(lastFmQueryKey, event.data);
    });
  }, [bridge]);
  return query.data ?? null;
}

type LastFmCall =
  | { method: 'lastfm.signIn' }
  | { method: 'lastfm.cancelSignIn' }
  | { method: 'lastfm.signOut' }
  | { method: 'lastfm.setScrobbling'; enabled: boolean }
  | { method: 'lastfm.setKeys'; apiKey: string; secret: string };

export function useLastFmAction() {
  return useMutation({
    mutationFn: async (call: LastFmCall): Promise<LastFmState> => {
      const bridge = getBridge();
      if (!bridge) throw new Error('The desktop app is not answering');
      switch (call.method) {
        case 'lastfm.setScrobbling':
          return bridge.call(call.method, { enabled: call.enabled });
        case 'lastfm.setKeys':
          return bridge.call(call.method, { apiKey: call.apiKey, secret: call.secret });
        default:
          return bridge.call(call.method, {});
      }
    },
    onSuccess: (state) => queryClient.setQueryData(lastFmQueryKey, state),
  });
}

/** One line for Settings. */
export function lastFmText(state: LastFmState | null): string {
  if (!state) return 'Checking…';
  if (state.waiting) return 'Waiting for you to allow NepTune on last.fm…';
  if (state.signedIn) return state.scrobbling ? `Scrobbling as ${state.user}` : `${state.user} · scrobbling off`;
  if (!state.canSignIn) return 'Needs a Last.fm API key';
  return 'Not signed in';
}

function startScrobbler(): () => void {
  const tracker = new ListenTracker();
  const timer = setInterval(() => {
    const bridge = getBridge();
    if (!bridge) return;
    const { nowPlaying: np, queue, index, status } = usePlayer.getState();
    const audio = getAudio();
    const durationS = audio && Number.isFinite(audio.duration) && audio.duration > 0 ? audio.duration : (np?.durationSec ?? 0);
    const actions = tracker.step({
      id: np?.videoId ?? null,
      track: np
        ? { artist: np.artist, track: np.title, album: queue[index]?.track.album?.name ?? null, durationS: durationS > 0 ? Math.round(durationS) : null }
        : null,
      positionS: audio?.currentTime ?? 0,
      playing: status === 'playing',
      nowS: Date.now() / 1000,
    });
    for (const action of actions) {
      if (action.kind === 'nowPlaying') void bridge.call('lastfm.nowPlaying', { track: action.track }).catch(() => undefined);
      else void bridge.call('lastfm.scrobble', { track: action.track, timestamp: action.timestamp }).catch(() => undefined);
    }
  }, 1_000);
  return () => clearInterval(timer);
}

/** Mounted once in the shell: follows the player while signed in to Last.fm with scrobbling on. */
export function useLastFmScrobbler(): void {
  const state = useLastFm();
  const active = !!state?.signedIn && state.scrobbling;
  useEffect(() => (active ? startScrobbler() : undefined), [active]);
}
