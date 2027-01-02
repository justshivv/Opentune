import { useQuery } from '@tanstack/react-query';
import { useShownNowPlaying } from '@/connect/shown';
import { create } from 'zustand';
import { usePlayer } from '@/state/player';
import { queryClient } from '@/lib/queryClient';
import { onGranted } from './http';
import { forgetLyrics, lookupLyrics, NONE_TTL_MS, type LyricsResult, type SourceState } from './repository';
import { useLyricsSettings } from './settings';
import type { LyricsSourceId } from './sources';

/** Per track: the provider the user picked in the panel, and how each provider's search went. */
interface LyricsUi {
  picked: Record<string, LyricsSourceId>;
  states: Record<string, Partial<Record<LyricsSourceId, SourceState>>>;
  pick: (videoId: string, source: LyricsSourceId | null) => void;
}

export const useLyricsUi = create<LyricsUi>()((set) => ({
  picked: {},
  states: {},
  pick: (videoId, source) =>
    set((s) => {
      const picked = { ...s.picked };
      if (source) picked[videoId] = source;
      else delete picked[videoId];
      return { picked };
    }),
}));

// A host the extension was refused for has been allowed: ask again.
onGranted(() => {
  forgetLyrics();
  void queryClient.invalidateQueries({ queryKey: ['lyrics'] });
});

function reportState(videoId: string, source: LyricsSourceId, state: SourceState) {
  useLyricsUi.setState((s) => ({ states: { ...s.states, [videoId]: { ...s.states[videoId], [source]: state } } }));
}

/** The playing track's lyrics, from the provider chain or the provider picked for it. */
export function useLyrics() {
  // The song shown, which may be playing on the person's other device (Connect).
  const shown = useShownNowPlaying();
  const videoId = shown?.videoId || null;
  const title = shown?.title ?? '';
  const artist = shown?.artist ?? '';
  const shownDuration = shown?.durationSec ?? 0;
  const only = useLyricsUi((s) => (videoId ? s.picked[videoId] : undefined));
  const order = useLyricsSettings((s) => s.order.filter((id) => !s.disabled.includes(id)).join(','));
  const preferSyllables = useLyricsSettings((s) => s.preferSyllables);
  const paxsenixKey = useLyricsSettings((s) => s.paxsenixKey);

  return useQuery<LyricsResult | null>({
    queryKey: ['lyrics', videoId, title, artist, only ?? null, order, preferSyllables, paxsenixKey],
    enabled: !!videoId && !!title,
    staleTime: (query) => (query.state.data ? Infinity : NONE_TTL_MS),
    gcTime: 30 * 60_000,
    retry: false,
    queryFn: () => {
      const player = usePlayer.getState();
      const entry = player.queue[player.index];
      const here = entry?.track.videoId === videoId;
      const durationSec = (here ? entry?.track.durationSec : 0) || shownDuration;
      return lookupLyrics(
        {
          videoId: videoId!,
          title,
          artist,
          durationMs: Math.round(durationSec * 1000),
          album: here ? entry?.track.album?.name ?? null : null,
        },
        { ...(only && { only }), onSource: (source, state) => reportState(videoId!, source, state) },
      );
    },
  });
}
