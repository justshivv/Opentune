import type { LocalApiState } from '@opentune/shared/bridge';
import { useMutation, useQuery } from '@tanstack/react-query';
import { useEffect } from 'react';
import { useConnect } from '@/connect/connect';
import type { CTrack } from '@/connect/messages';
import { controllingOf, meant, positionAt, type Device } from '@/connect/session';
import { lengthSec } from '@/connect/shown';
import { searchSongs } from '@/data/music/api';
import type { Track } from '@/data/music/types';
import { getBridge } from '@/extension/bridge';
import { useExtension } from '@/extension/useExtension';
import { queryClient } from '@/lib/queryClient';
import { lookupLyrics, type LyricsResult } from '@/lyrics/repository';
import { getAudio, usePlayer, type RepeatMode } from '@/state/player';
import { useRoom } from '@/together/room';
import { onLocalApiRequest, respondLocalApi } from './desktop';

const localApiQueryKey = ['desktop', 'localApi'] as const;
const SOURCE = { title: 'Local API', type: 'search' as const };
const lyricsCache = new Map<string, LyricsResult | null>();

function useLocalApiBridge() {
  const extension = useExtension();
  return extension.state === 'present' && extension.extension.info.capabilities.includes('desktop.localApi')
    ? extension.extension.bridge
    : null;
}

export function useLocalApi(): LocalApiState | null {
  const bridge = useLocalApiBridge();
  const query = useQuery({
    queryKey: localApiQueryKey,
    queryFn: () => bridge!.call('desktop.localApiState', {}),
    enabled: !!bridge,
    staleTime: 30_000,
  });
  useEffect(() => {
    if (!bridge) return;
    return bridge.subscribe((event) => {
      if (event.event === 'desktop.localApi') queryClient.setQueryData(localApiQueryKey, event.data);
    });
  }, [bridge]);
  return query.data ?? null;
}

type LocalApiCall =
  | { method: 'desktop.localApiSetEnabled'; enabled: boolean }
  | { method: 'desktop.localApiSetPort'; port: number }
  | { method: 'desktop.localApiRegenerateToken' };

export function useLocalApiAction() {
  return useMutation({
    mutationFn: async (call: LocalApiCall): Promise<LocalApiState> => {
      const bridge = getBridge();
      if (!bridge) throw new Error('The desktop app is not answering');
      switch (call.method) {
        case 'desktop.localApiSetEnabled':
          return bridge.call(call.method, { enabled: call.enabled });
        case 'desktop.localApiSetPort':
          return bridge.call(call.method, { port: call.port });
        case 'desktop.localApiRegenerateToken':
          return bridge.call(call.method, {});
      }
    },
    onSuccess: (state) => queryClient.setQueryData(localApiQueryKey, state),
  });
}

export async function copyLocalApiToken(): Promise<boolean> {
  const bridge = getBridge();
  if (!bridge) return false;
  const res = await bridge.call('desktop.localApiCopyToken', {});
  return res.copied;
}

function controlledDevice(): Device | null {
  return controllingOf(useConnect.getState().view);
}

function isRoomGuest(): boolean {
  const view = useRoom.getState().view;
  return !!view && !view.hosting && view.phase !== 'ended';
}

function isShownPlaying(): boolean {
  const remote = controlledDevice();
  if (remote?.state) return meant(remote.state);
  const audio = getAudio();
  return audio ? !audio.paused : usePlayer.getState().status === 'playing';
}

function shownShuffle(): boolean {
  const remote = controlledDevice();
  if (remote?.state) return !!remote.state.shuffle;
  return usePlayer.getState().shuffle;
}

function shownRepeat(): RepeatMode {
  const remote = controlledDevice();
  if (remote?.state) {
    const r = remote.state.repeat;
    return r === 'all' || r === 'one' ? r : 'off';
  }
  return usePlayer.getState().repeat;
}

function formatDuration(sec: number | null | undefined): string | null {
  if (typeof sec !== 'number' || !Number.isFinite(sec) || sec <= 0) return null;
  const total = Math.floor(sec);
  const h = Math.floor(total / 3600);
  const m = Math.floor((total % 3600) / 60);
  const s = total % 60;
  return h > 0 ? `${h}:${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}` : `${m}:${String(s).padStart(2, '0')}`;
}

function serializeTrack(track: Track) {
  return {
    videoId: track.videoId,
    title: track.title,
    artist: track.artists.map((a) => a.name).join(', '),
    album: track.album?.name ?? null,
    duration: formatDuration(track.durationSec),
    thumbnailUrl: track.thumbnail ?? null,
  };
}

function serializeCTrack(track: CTrack) {
  return {
    videoId: track.id,
    title: track.title,
    artist: track.artist ?? '',
    album: track.album ?? null,
    duration: track.length ?? null,
    thumbnailUrl: track.thumb ?? null,
  };
}

function buildStatus() {
  const remote = controlledDevice();
  if (remote?.state) {
    const s = remote.state;
    const durationMs = Math.round(lengthSec(s.track?.length) * 1000);
    const rawPos = Math.round(positionAt(remote, Date.now()));
    const positionMs = durationMs > 0 ? Math.min(durationMs, Math.max(0, rawPos)) : Math.max(0, rawPos);
    const wantsPlay = meant(s);
    const repeat: RepeatMode = s.repeat === 'all' || s.repeat === 'one' ? s.repeat : 'off';
    return {
      app: 'neptune',
      playing: !!s.playing,
      wantsPlay,
      loading: wantsPlay && !s.playing,
      positionMs,
      durationMs,
      volume: typeof s.volume === 'number' ? s.volume : 1,
      shuffle: !!s.shuffle,
      repeat,
      track: s.track ? serializeCTrack(s.track) : null,
      queue: (s.queue ?? []).slice(0, 50).map(serializeCTrack),
    };
  }

  const state = usePlayer.getState();
  const audio = getAudio();
  const entry = state.queue[state.index];
  const np = state.nowPlaying;
  const track = entry
    ? serializeTrack(entry.track)
    : np
      ? {
          videoId: np.videoId,
          title: np.title,
          artist: np.artist,
          album: null,
          duration: formatDuration(np.durationSec),
          thumbnailUrl: np.artworkUrl,
        }
      : null;
  const durationSec = audio && Number.isFinite(audio.duration) && audio.duration > 0 ? audio.duration : (np?.durationSec ?? 0);
  const positionSec = audio && Number.isFinite(audio.currentTime) && audio.currentTime > 0 ? audio.currentTime : 0;
  return {
    app: 'neptune',
    playing: state.status === 'playing',
    wantsPlay: state.status === 'playing' || state.status === 'loading' || state.status === 'buffering',
    loading: state.status === 'loading' || state.status === 'buffering',
    positionMs: Math.round(positionSec * 1000),
    durationMs: Math.round(durationSec * 1000),
    volume: state.muted ? 0 : state.volume,
    shuffle: state.shuffle,
    repeat: state.repeat,
    track,
    queue: state.queue.slice(state.index + 1, state.index + 51).map((e) => serializeTrack(e.track)),
  };
}

function parseDurationSec(raw: unknown): number | null {
  if (typeof raw !== 'string' || !raw.trim()) return null;
  const parts = raw.trim().split(':').map(Number);
  if (!parts.length || parts.some((n) => !Number.isFinite(n) || n < 0)) return null;
  return parts.reduce((a, b) => a * 60 + b, 0);
}

function safeHttpsUrl(raw: unknown): string | null {
  if (typeof raw !== 'string' || !raw.trim()) return null;
  try {
    const parsed = new URL(raw.trim());
    return parsed.protocol === 'https:' && !parsed.username && !parsed.password ? parsed.href : null;
  } catch {
    return null;
  }
}

async function resolveTrack(op: Record<string, unknown>): Promise<Track | null> {
  const videoId = typeof op.videoId === 'string' ? op.videoId.trim() : '';
  const query = typeof op.query === 'string' ? op.query.trim() : '';

  if (videoId) {
    const title = typeof op.title === 'string' && op.title.trim() ? op.title.trim() : '';
    if (title) {
      const artist = typeof op.artist === 'string' ? op.artist.trim() : '';
      const album = typeof op.album === 'string' ? op.album.trim() : '';
      return {
        videoId,
        title,
        artists: artist ? [{ name: artist, id: null }] : [],
        album: album ? { name: album, id: null } : null,
        durationSec: parseDurationSec(op.duration),
        explicit: false,
        thumbnail: safeHttpsUrl(op.thumbnailUrl),
        index: null,
        plays: null,
      };
    }
    const found = await searchSongs(videoId).catch(() => []);
    const exact = found.find((t) => t.videoId === videoId);
    if (exact) return exact;
    return {
      videoId,
      title: 'Song',
      artists: [],
      album: null,
      durationSec: null,
      explicit: false,
      thumbnail: null,
      index: null,
      plays: null,
    };
  }

  if (query) {
    const found = await searchSongs(query);
    return found[0] ?? null;
  }

  return null;
}

function playResolvedTrack(track: Track, radio: boolean, replaceQueue: boolean): void {
  const player = usePlayer.getState();
  // Route Connect targets and Listen Together guests through playTrack so Connect sends a single
  // play command and room guests suggest the track without also skipping the host.
  if (radio || replaceQueue || isRoomGuest() || !!controlledDevice() || player.queue.length === 0 || player.index < 0) {
    player.playTrack(track, SOURCE);
    return;
  }
  player.playNext([track], SOURCE);
  player.next();
}

function applyControl(action: string, value: unknown): boolean {
  const player = usePlayer.getState();
  switch (action) {
    case 'play':
      if (!isShownPlaying()) player.togglePlay();
      return true;
    case 'pause':
      if (isShownPlaying()) player.togglePlay();
      return true;
    case 'toggle':
    case 'play_pause':
      player.togglePlay();
      return true;
    case 'next':
      player.next();
      return true;
    case 'previous':
    case 'prev':
      player.previous();
      return true;
    case 'mute':
      player.toggleMute();
      return true;
    case 'clear_queue':
      player.clearUpNext();
      return true;
    case 'seek':
      if (typeof value !== 'number' || !Number.isFinite(value) || value < 0) return false;
      player.seek(value / 1000);
      return true;
    case 'volume':
      if (typeof value !== 'number' || !Number.isFinite(value) || value < 0 || value > 1) return false;
      player.setVolume(value);
      return true;
    case 'shuffle':
      if (value === undefined || value === null) {
        player.toggleShuffle();
        return true;
      }
      if (typeof value !== 'boolean') return false;
      if (shownShuffle() !== value) player.toggleShuffle();
      return true;
    case 'repeat': {
      if (value === undefined || value === null) {
        player.cycleRepeat();
        return true;
      }
      if (typeof value !== 'string') return false;
      const mode = value.trim().toLowerCase() as RepeatMode;
      if (mode !== 'off' && mode !== 'all' && mode !== 'one') return false;
      for (let i = 0; i < 3 && shownRepeat() !== mode; i++) usePlayer.getState().cycleRepeat();
      return true;
    }
    default:
      return false;
  }
}

async function executeOp(op: Record<string, unknown>): Promise<{ status: number; body: Record<string, unknown> }> {
  const kind = op.op;
  if (kind === 'status') {
    return { status: 200, body: buildStatus() };
  }
  if (kind === 'lyrics') {
    const remote = controlledDevice();
    const remoteTrack = remote?.state?.track ?? null;
    const state = usePlayer.getState();
    const entry = state.queue[state.index];
    const np = state.nowPlaying;
    const videoId = remote ? (remoteTrack?.id ?? null) : (entry?.track.videoId ?? np?.videoId ?? null);
    const title = remote ? (remoteTrack?.title ?? '') : (entry?.track.title ?? np?.title ?? '');
    const artist = remote
      ? (remoteTrack?.artist ?? '')
      : entry
        ? entry.track.artists.map((a) => a.name).join(', ')
        : (np?.artist ?? '');
    const album = remote ? (remoteTrack?.album ?? null) : (entry?.track.album?.name ?? null);
    if (!videoId || !title) {
      return { status: 200, body: { videoId: null, synced: false, wordSynced: false, source: null, label: null, lines: [] } };
    }
    const audio = getAudio();
    const durationSec = remote
      ? lengthSec(remoteTrack?.length)
      : (audio && Number.isFinite(audio.duration) && audio.duration > 0 ? audio.duration : 0) ||
        entry?.track.durationSec ||
        np?.durationSec ||
        0;
    let res = lyricsCache.get(videoId);
    if (res === undefined) {
      res = await lookupLyrics({
        videoId,
        title,
        artist,
        durationMs: Math.round(durationSec * 1000),
        album,
      }).catch(() => null);
      if (lyricsCache.size > 30) {
        const firstKey = lyricsCache.keys().next().value;
        if (firstKey !== undefined) lyricsCache.delete(firstKey);
      }
      lyricsCache.set(videoId, res);
    }
    if (!res) {
      return { status: 200, body: { videoId, synced: false, wordSynced: false, source: null, label: null, lines: [] } };
    }
    return {
      status: 200,
      body: {
        videoId,
        source: res.source,
        label: res.label,
        synced: res.synced,
        wordSynced: res.wordSynced,
        lines: res.lines.map((l) => ({
          timeMs: l.timeMs,
          text: l.text,
          sungUntilMs: l.sungUntilMs,
          words: l.words.map((w) => ({ startMs: w.startMs, endMs: w.endMs, text: w.text })),
          background: l.background ? { timeMs: l.background.timeMs, text: l.background.text } : null,
        })),
      },
    };
  }
  if (kind === 'search') {
    const query = String(op.query ?? '');
    const limit = typeof op.limit === 'number' ? Math.min(25, Math.max(1, op.limit)) : 10;
    try {
      const tracks = (await searchSongs(query)).slice(0, limit);
      return {
        status: 200,
        body: {
          query,
          results: tracks.map(serializeTrack),
        },
      };
    } catch {
      return { status: 502, body: { error: 'search_failed' } };
    }
  }
  if (kind === 'play') {
    try {
      const track = await resolveTrack(op);
      if (!track) return { status: 404, body: { error: 'no_results' } };
      playResolvedTrack(track, op.radio === true, op.replaceQueue === true);
      return { status: 200, body: { ok: true, track: serializeTrack(track) } };
    } catch {
      return { status: 502, body: { error: 'search_failed' } };
    }
  }
  if (kind === 'queue') {
    const mode = op.mode === 'next' ? 'next' : 'end';
    try {
      const track = await resolveTrack(op);
      if (!track) return { status: 404, body: { error: 'no_results' } };
      const player = usePlayer.getState();
      if (mode === 'next') player.playNext([track], SOURCE);
      else player.addToQueue([track], SOURCE);
      return { status: 200, body: { ok: true, mode, track: serializeTrack(track) } };
    } catch {
      return { status: 502, body: { error: 'search_failed' } };
    }
  }
  if (kind === 'control') {
    const action = String(op.action ?? '').trim().toLowerCase();
    if (!applyControl(action, op.value)) {
      return { status: 400, body: { error: 'invalid_control' } };
    }
    return { status: 200, body: { ok: true, action, status: buildStatus() } };
  }
  return { status: 400, body: { error: 'unknown_op' } };
}

/** Mounted once in AppShell: serves main-process Local API calls against the active player. */
export function useLocalApiBridgeHandler(): void {
  useEffect(() => {
    return onLocalApiRequest(({ id, op }) => {
      void executeOp(op)
        .then((res) => respondLocalApi(id, res.status, res.body))
        .catch(() => respondLocalApi(id, 500, { error: 'internal_error' }));
    });
  }, []);
}
