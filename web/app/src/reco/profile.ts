import type { PlayRecord } from './listenLog';
import { SKIP_MS } from './session';
import { artistKey } from './song';
import { SongTraitStore, SoundTaste, type SongTraits } from './traits';

/** A listen counts half as much after this long. */
export const PROFILE_HALF_LIFE_MS = 45 * 24 * 60 * 60_000;
/** How fast a song played recently becomes fresh again. */
const FATIGUE_MS = 8 * 60 * 60_000;
/** Played again within this long counts as a repeat. */
export const REPEAT_WITHIN_MS = 6 * 60 * 60_000;
/** The most listens read for the sound of the listener's taste. */
const MAX_HEARD = 3_000;
const PARTS = 4;
/** Weighted listens of an artist needed before the time of day says anything. */
const MIN_FOR_TIME = 4;

const clamp = (x: number, lo: number, hi: number) => Math.min(hi, Math.max(lo, x));
const add = <K>(map: Map<K, number>, key: K, by: number) => map.set(key, (map.get(key) ?? 0) + by);

export interface ProfileOptions {
  now?: number;
  /** The hour (0..23) at a time; the browser's local time unless given. */
  hourOf?: (at: number) => number;
  /** The artists of the listener's liked songs, one entry a song. */
  liked?: readonly string[];
  /** How a song sounds, where known (see SongTraitStore). */
  traits?: (videoId: string) => SongTraits | null;
}

/**
 * The listener's long-run taste, read from their listening history in this browser:
 *  - how much each artist is played, counting recent months more than old ones
 *    (a listen loses half its weight every PROFILE_HALF_LIFE_MS) and a song let
 *    play more than one skipped;
 *  - which artists they play at this time of day more than at others;
 *  - when each song was last played, so what was heard an hour ago can wait;
 *  - each song's own record: let play or skipped, and played again soon after
 *    (a repeat says more than any single listen);
 *  - which artists their liked songs are by;
 *  - how the songs they let play sound (see SoundTaste), where that's been read.
 *
 * Built from a snapshot and never changed. [ListenerProfile.current] keeps the
 * last one while the history, the likes, the songs read and the hour stay the same.
 */
export class ListenerProfile {
  readonly now: number;
  readonly traits: (videoId: string) => SongTraits | null;
  /** How the songs they let play sound. */
  readonly sound: SoundTaste;
  private readonly hourOf: (at: number) => number;
  private readonly artistScore = new Map<string, number>();
  private readonly artistByPart = new Map<string, number[]>();
  private readonly partTotals: number[] = Array<number>(PARTS).fill(0);
  private readonly lastPlayed = new Map<string, number>();
  private readonly songScore = new Map<string, number>();
  private readonly songRepeats = new Map<string, number>();
  private readonly likedArtists = new Map<string, number>();
  private readonly maxLiked: number;
  private readonly maxScore: number;

  /** [records] newest first, as the listen log keeps them. */
  constructor(records: readonly PlayRecord[], options: ProfileOptions = {}) {
    this.now = options.now ?? Date.now();
    this.hourOf = options.hourOf ?? ((at) => new Date(at).getHours());
    this.traits = options.traits ?? (() => null);
    const heard: [SongTraits, number][] = [];
    // Records come newest first: the play after each one (in time) is the one seen just before it.
    const nextPlay = new Map<string, number>();
    for (const r of records) {
      const artist = artistKey(r.artist);
      if (!artist) continue;
      const age = Math.max(0, this.now - r.playedAt);
      const decay = 0.5 ** (age / PROFILE_HALF_LIFE_MS);
      const length = r.durationSec != null && r.durationSec > 0 ? r.durationSec * 1000 : null;
      const engaged =
        r.listenedMs <= 0 ? 0.6 : r.listenedMs < SKIP_MS ? -0.5 : length != null ? 0.25 + clamp(r.listenedMs / length, 0, 1) : 0.85;
      add(this.artistScore, artist, decay * engaged);
      if (engaged > 0) {
        const part = this.partOf(r.playedAt);
        let parts = this.artistByPart.get(artist);
        if (!parts) this.artistByPart.set(artist, (parts = Array<number>(PARTS).fill(0)));
        parts[part]! += decay;
        this.partTotals[part]! += decay;
      }
      if (r.playedAt > (this.lastPlayed.get(r.videoId) ?? -Infinity)) this.lastPlayed.set(r.videoId, r.playedAt);
      add(this.songScore, r.videoId, decay * engaged);
      // Played again within a few hours of this listen, and this one wasn't a skip: a repeat.
      const later = nextPlay.get(r.videoId);
      if (later != null && engaged > 0) {
        const gap = later - r.playedAt;
        if (gap >= 1 && gap <= REPEAT_WITHIN_MS) add(this.songRepeats, r.videoId, decay);
      }
      nextPlay.set(r.videoId, r.playedAt);
      if (engaged > 0 && heard.length < MAX_HEARD) {
        const t = this.traits(r.videoId);
        if (t) heard.push([t, decay * engaged]);
      }
    }
    this.maxScore = Math.max(0, ...this.artistScore.values());
    for (const artist of options.liked ?? []) {
      const a = artistKey(artist);
      if (a) add(this.likedArtists, a, 1);
    }
    this.maxLiked = Math.max(0, ...this.likedArtists.values());
    this.sound = new SoundTaste(heard);
  }

  /**
   * -1..1: how this song itself has gone, recent listens counting most: towards
   * 1 for one played through again and again, towards -1 for one skipped each
   * time. 0 when never played.
   */
  songAffinity(videoId: string): number {
    const s = this.songScore.get(videoId);
    return s == null ? 0 : Math.tanh(s / 2.5);
  }

  /** 0..1: how often the listener has played this song again soon after hearing it. */
  repeats(videoId: string): number {
    const r = this.songRepeats.get(videoId);
    return r == null ? 0 : 1 - Math.exp(-r / 1.5);
  }

  /** 0..1: how many of the listener's liked songs are by this artist, the most at 1. */
  likedArtist(artist: string): number {
    const n = this.likedArtists.get(artistKey(artist));
    if (n == null || this.maxLiked <= 0) return 0;
    return Math.log(1 + n) / Math.log(1 + this.maxLiked);
  }

  /** 0..1: how much this artist is played lately, the most played at 1. */
  artistAffinity(artist: string): number {
    const raw = this.artistScore.get(artistKey(artist));
    if (raw == null) return 0;
    const s = Math.max(0, raw);
    // Listens from long ago decay to almost nothing; log1p keeps tiny weights apart.
    return this.maxScore <= 1e-12 ? 0 : clamp(Math.log1p(s) / Math.log1p(this.maxScore), 0, 1);
  }

  /** Whether the listener has played this artist before. */
  knows = (artist: string): boolean => this.artistScore.has(artistKey(artist));

  /**
   * -1..1: how much more of this artist's listening falls in this part of the
   * day (night, morning, afternoon, evening) than the listener's listening as a
   * whole does. 0 with too little to tell.
   */
  timeOfDayLift(artist: string, at: number = this.now): number {
    const parts = this.artistByPart.get(artistKey(artist));
    if (!parts) return 0;
    const total = parts.reduce((s, x) => s + x, 0);
    const all = this.partTotals.reduce((s, x) => s + x, 0);
    if (total < MIN_FOR_TIME || all <= 0) return 0;
    const part = this.partOf(at);
    return clamp((parts[part]! / total - this.partTotals[part]! / all) * 2, -1, 1);
  }

  /** 0..1: 1 for a song played just now, falling away over the next day or so. */
  fatigue(videoId: string, at: number = this.now): number {
    const last = this.lastPlayed.get(videoId);
    if (last == null) return 0;
    return Math.exp(-Math.max(0, at - last) / FATIGUE_MS);
  }

  private partOf(at: number): number {
    return Math.floor(this.hourOf(at) / (24 / PARTS)) % PARTS;
  }

  private static cached: { records: unknown; liked: unknown; hour: number; traits: number; profile: ListenerProfile } | null = null;

  /**
   * The profile for [records] and [liked] now, with the songs read so far (see
   * SongTraitStore), reused while none of them nor the hour has changed.
   */
  static current(records: readonly PlayRecord[], liked: readonly string[], now = Date.now()): ListenerProfile {
    const hour = Math.floor(now / (60 * 60_000));
    const traits = SongTraitStore.version;
    const c = ListenerProfile.cached;
    if (c && c.records === records && c.liked === liked && c.hour === hour && c.traits === traits) return c.profile;
    const profile = new ListenerProfile(records, { now, liked, traits: (id) => SongTraitStore.get(id) });
    ListenerProfile.cached = { records, liked, hour, traits, profile };
    return profile;
  }
}
