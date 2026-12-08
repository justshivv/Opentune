import type { InfiniteData } from '@tanstack/react-query';
import type { LikeStatus } from '@/data/music/api';
import type { Track } from '@/data/music/types';
import { queryClient } from '@/lib/queryClient';
import type { QueueEntry } from '@/playback/queue/timeline';
import { LikedSongs, ListenLog, type PlayRecord } from '@/reco/listenLog';
import { learnFromListen } from '@/reco/signals';
import { songOfEntry, type RecoSong } from '@/reco/song';
import { inParty, steerAfterSkip, usePlayer } from '@/state/player';
import { trackLog } from './trackLog';

/** A listen that ended: what was heard of which song, for learnFromListen. */
export interface FinishedListen {
  song: RecoSong;
  heardMs: number;
  lengthMs: number | null;
  startedAt: number;
  albumName: string | null;
  thumbnail: string | null;
}

interface Listen {
  entryId: string;
  song: RecoSong;
  albumName: string | null;
  thumbnail: string | null;
  lengthSec: number | null;
  /** When it first played; null until then. */
  startedAt: number | null;
  heardMs: number;
  /** Playing since then; null while not playing. */
  since: number | null;
}

/**
 * How long each queue entry is heard: only the time it's actually playing
 * counts (not loading, buffering or paused). A listen ends when another entry
 * takes its place: a skip, the song ending, a crossfade into the next.
 */
export class ListenClock {
  private listen: Listen | null = null;

  /** The player as it is now; the listen that just ended, if it moved on from one. */
  observe(entry: QueueEntry | undefined, playing: boolean, durationSec: number | null, now = Date.now()): FinishedListen | null {
    const finished = this.listen && this.listen.entryId !== entry?.entryId ? this.finish(now) : null;
    if (!this.listen && entry) {
      this.listen = {
        entryId: entry.entryId, song: songOfEntry(entry), albumName: entry.track.album?.name || null, thumbnail: entry.track.thumbnail,
        lengthSec: entry.track.durationSec, startedAt: null, heardMs: 0, since: null,
      };
    }
    const l = this.listen;
    if (l) {
      if (durationSec != null && durationSec > 0) l.lengthSec = durationSec;
      if (playing && l.since == null) {
        l.since = now;
        l.startedAt ??= now;
      } else if (!playing && l.since != null) {
        l.heardMs += now - l.since;
        l.since = null;
      }
    }
    return finished;
  }

  /** Ends the listen under way, if any, without starting another. */
  finish(now = Date.now()): FinishedListen | null {
    const done = this.peek(now);
    this.listen = null;
    return done;
  }

  /** The listen under way as it would end now, left going; null before it first plays. */
  peek(now = Date.now()): FinishedListen | null {
    const l = this.listen;
    if (!l || l.startedAt == null) return null;
    const heardMs = l.heardMs + (l.since != null ? now - l.since : 0);
    return {
      song: l.song, heardMs, lengthMs: l.lengthSec != null && l.lengthSec > 0 ? l.lengthSec * 1000 : null, startedAt: l.startedAt,
      albumName: l.albumName, thumbnail: l.thumbnail,
    };
  }
}

/** A listen as the history keeps it (the same fields learnFromListen writes). */
export const recordOf = (l: FinishedListen): PlayRecord => ({
  videoId: l.song.videoId, artist: l.song.artist, durationSec: l.song.durationSec, playedAt: l.startedAt, listenedMs: l.heardMs,
  title: l.song.title, albumName: l.albumName, thumbnail: l.thumbnail,
});

let running: ListenClock | null = null;

/** The song playing now, as heard so far, so Replay counts it before it ends; null when none has played or in a room. */
export function listenUnderWay(now = Date.now()): FinishedListen | null {
  return inParty() ? null : (running?.peek(now) ?? null);
}

/** Where a song ended goes to the engine; a skip then turns AutoPlay's songs still to come. */
function learn(listen: FinishedListen): void {
  try {
    const outcome = learnFromListen(listen.song, listen.heardMs, listen.lengthMs, listen.startedAt, Date.now(), { albumName: listen.albumName, thumbnail: listen.thumbnail });
    if (outcome === 'skipped') steerAfterSkip();
  } catch (error) {
    // What the engine learns is never worth stopping the music for.
    trackLog.w(`listen not learned: ${String(error)}`, listen.song.videoId);
  }
}

const artistOfQueued = (videoId: string): string | null => {
  const entry = usePlayer.getState().queue.find((e) => e.track.videoId === videoId);
  return entry ? entry.track.artists.map((a) => a.name).join(', ') : null;
};

/** Likes as the app reads and sets them (queries.ts), and Liked Music when it's loaded, noted for the engine. */
function noteLikes(queryKey: readonly unknown[], data: unknown): void {
  if (queryKey[0] !== 'music') return;
  if (queryKey[1] === 'like' && typeof queryKey[2] === 'string' && queryKey[2]) {
    const status = data as LikeStatus | undefined;
    if (status) LikedSongs.note(queryKey[2], status === 'LIKE', artistOfQueued(queryKey[2]));
  } else if (queryKey[1] === 'playlist' && (queryKey[2] === 'LM' || queryKey[2] === 'VLLM')) {
    const pages = (data as InfiniteData<{ tracks: Track[] }> | undefined)?.pages ?? [];
    for (const page of pages) for (const t of page.tracks ?? []) LikedSongs.note(t.videoId, true, t.artists.map((a) => a.name).join(', '));
  }
}

/**
 * Runs for the app's lifetime (AppShell): every song this browser plays is
 * timed, and how it ended (let play, skipped under 30 s, stopped part way)
 * feeds the engine (reco/signals.ts). Songs played in someone else's room
 * aren't this listener's choices and teach nothing. A tab or app closed
 * mid-song teaches nothing either (leaving says nothing about the song), but
 * the time heard still goes into the history Replay counts.
 */
export function startListenLearning(): () => void {
  const clock = new ListenClock();
  running = clock;
  const observe = () => {
    const { queue, index, status, nowPlaying } = usePlayer.getState();
    const entry = queue[index];
    const duration = nowPlaying && entry && nowPlaying.videoId === entry.track.videoId ? nowPlaying.durationSec : null;
    const finished = clock.observe(entry, status === 'playing', duration);
    // Out of the store's update: learning may reorder the queue.
    if (finished && !inParty()) setTimeout(() => learn(finished), 0);
  };
  const leave = () => {
    const heard = clock.finish();
    if (heard && heard.heardMs >= 1_000 && !inParty()) ListenLog.add(recordOf(heard));
    ListenLog.flush();
  };
  // Back from the browser's page cache: the song playing is timed again from here.
  const back = (e: PageTransitionEvent) => {
    if (e.persisted) observe();
  };
  window.addEventListener('pagehide', leave);
  window.addEventListener('pageshow', back);
  observe();
  const offPlayer = usePlayer.subscribe((state, before) => {
    if (state.queue !== before.queue || state.index !== before.index || state.status !== before.status || state.nowPlaying !== before.nowPlaying) observe();
  });
  const offLikes = queryClient.getQueryCache().subscribe((event) => {
    if (event.type === 'updated' || event.type === 'added') noteLikes(event.query.queryKey, event.query.state.data);
  });
  return () => {
    offPlayer();
    offLikes();
    window.removeEventListener('pagehide', leave);
    window.removeEventListener('pageshow', back);
    if (running === clock) running = null;
  };
}
