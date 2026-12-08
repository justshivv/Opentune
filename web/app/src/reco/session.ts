import type { QueueTier } from '@/playback/queue/timeline';
import { ListeningHabits, MAX_DISCOVERY, MIN_DISCOVERY } from './habits';
import { artistKey, type RecoSong } from './song';
import { roughness, type SongTraits } from './traits';

export type Outcome = 'through' | 'skipped' | 'partial';

/**
 * One song's end. [familiar] when the listener had played its artist before
 * this session's listen of it, so the engine can tell how they take to artists
 * new to them.
 */
export interface ListenEvent {
  song: RecoSong;
  artist: string;
  tier: QueueTier;
  outcome: Outcome;
  familiar: boolean;
  at: number;
}

/** A break this long starts a new session. */
export const SESSION_GAP_MS = 30 * 60_000;
/** Under this, a song was skipped (the same line TasteModel learns from). */
export const SKIP_MS = 30_000;
const MAX_EVENTS = 200;
/** How many recent songs set the session's sound. */
const MOOD_SONGS = 3;

/** How a listen of [heardMs] went, for a song [lengthMs] long (null when unknown). */
export function outcomeOf(heardMs: number, lengthMs: number | null): Outcome {
  if (heardMs < SKIP_MS) return 'skipped';
  if (lengthMs != null && heardMs >= Math.min((lengthMs * 6) / 10, 120_000)) return 'through';
  return 'partial';
}

const distinctById = (songs: RecoSong[]) => {
  const seen = new Set<string>();
  return songs.filter((s) => !seen.has(s.videoId) && !!seen.add(s.videoId));
};

/** A session's events, oldest first, and what they add up to. */
export class SessionSnapshot {
  /** Skips per artist this session. */
  readonly artistSkips = new Map<string, number>();
  /** Artists played through this session. */
  readonly artistsThrough = new Set<string>();
  readonly skippedIds = new Set<string>();
  /** Songs played through, the latest first. */
  readonly playedThrough: RecoSong[];
  /** Songs skipped, the latest first. */
  readonly skipped: RecoSong[];
  /** AutoPlay's songs skipped in a row, counting back from the latest of its songs. */
  readonly autoplaySkipStreak: number;

  constructor(readonly events: readonly ListenEvent[]) {
    for (const e of events) {
      if (e.outcome === 'skipped') {
        this.artistSkips.set(e.artist, (this.artistSkips.get(e.artist) ?? 0) + 1);
        this.skippedIds.add(e.song.videoId);
      } else if (e.outcome === 'through') this.artistsThrough.add(e.artist);
    }
    const latestFirst = [...events].reverse();
    this.playedThrough = distinctById(latestFirst.filter((e) => e.outcome === 'through').map((e) => e.song));
    this.skipped = distinctById(latestFirst.filter((e) => e.outcome === 'skipped').map((e) => e.song));
    const auto = latestFirst.filter((e) => e.tier === 'autoplay');
    const streak = auto.findIndex((e) => e.outcome !== 'skipped');
    this.autoplaySkipStreak = streak < 0 ? auto.length : streak;
  }

  skipsOf = (artist: string): number => this.artistSkips.get(artistKey(artist)) ?? 0;
  playedThroughArtist = (artist: string): boolean => this.artistsThrough.has(artistKey(artist));

  /**
   * -1..1: how [t] fits the sound of this session: close to the last few songs
   * let play (tempo, key, energy; see roughness) and away from the last few
   * skipped. 0 when [t] or this session's songs haven't been read.
   */
  flow(t: SongTraits | null | undefined, traits: (videoId: string) => SongTraits | null): number {
    if (!t) return 0;
    const closeness = (songs: RecoSong[]): number | null => {
      const read: SongTraits[] = [];
      for (const s of songs) {
        const r = traits(s.videoId);
        if (r) read.push(r);
        if (read.length >= MOOD_SONGS) break;
      }
      if (!read.length) return null;
      let sum = 0;
      let weight = 0;
      read.forEach((r, i) => {
        const w = 1 / (i + 1);
        sum += (1 - roughness(r, t)) * w;
        weight += w;
      });
      return sum / weight;
    };
    const liked = closeness(this.playedThrough);
    const disliked = closeness(this.skipped);
    if (liked == null && disliked == null) return 0;
    const toward = liked == null ? 0 : liked * 2 - 1;
    const away = disliked == null ? 0 : Math.max(disliked * 2 - 1, 0);
    return Math.min(1, Math.max(-1, toward - 0.5 * away));
  }

  /**
   * The share of AutoPlay's songs that should be by artists new to the
   * listener: [base], what their habits over many sessions say (see
   * ListeningHabits.discovery), fewer when they skip new artists more than
   * familiar ones this session, more when they let new ones play. Needs a
   * couple of each before this session moves it.
   */
  discoveryShare(base: number = ListeningHabits.discovery()): number {
    const auto = this.events.filter((e) => e.tier === 'autoplay' && e.outcome !== 'partial');
    const fresh = auto.filter((e) => !e.familiar);
    const known = auto.filter((e) => e.familiar);
    if (fresh.length < 2) return base;
    const rate = (list: ListenEvent[], otherwise: number) =>
      list.length < 2 ? otherwise : list.filter((e) => e.outcome === 'through').length / list.length;
    const freshRate = rate(fresh, 0.5);
    const knownRate = rate(known, 0.7);
    // Against what's usual (half of new artists let play, seven in ten of known ones).
    const ratio = (freshRate + 0.1) / (knownRate + 0.1) / ((0.5 + 0.1) / (0.7 + 0.1));
    return Math.min(MAX_DISCOVERY, Math.max(MIN_DISCOVERY, base * ratio));
  }
}

const events: ListenEvent[] = [];

/**
 * What the listener did with each song since they sat down to listen: played
 * it through, skipped it, or stopped part way. A pause of more than
 * SESSION_GAP_MS starts a new session. It stays in memory only; the listen log
 * (see ListenerProfile) is the long view, this is the mood right now, so the
 * songs to come can follow it (see queueEngine.ts).
 */
export const ListeningSession = {
  /** A song ended after [heardMs] of listening. Songs barely started (under a second) don't count. */
  record(song: RecoSong, heardMs: number, lengthMs: number | null, familiar: boolean, now = Date.now()): void {
    if (heardMs < 1_000) return;
    const last = events.at(-1);
    if (last && now - last.at > SESSION_GAP_MS) events.length = 0;
    events.push({ song, artist: artistKey(song.artist), tier: song.tier, outcome: outcomeOf(heardMs, lengthMs), familiar, at: now });
    if (events.length > MAX_EVENTS) events.splice(0, events.length - MAX_EVENTS);
  },

  /** This session as it stands; empty after a long enough break. */
  snapshot(now = Date.now()): SessionSnapshot {
    const last = events.at(-1);
    return new SessionSnapshot(!last || now - last.at > SESSION_GAP_MS ? [] : [...events]);
  },

  clear(): void {
    events.length = 0;
  },
};
