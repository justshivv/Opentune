import type { PlayRecord } from './listenLog';
import { liftIn, PlaylistListens } from './playlistListens';
import { ListenerProfile } from './profile';
import { ListeningSession, SessionSnapshot, SKIP_MS } from './session';
import { artistKey, isVersion, type RecoSong } from './song';
import { readStored, writeStored } from './storage';
import type { SongTraits } from './traits';

export interface TasteOptions {
  /** The ids of the listener's liked songs. */
  liked?: ReadonlySet<string>;
  /** This session so far (see ListeningSession); none by default. */
  session?: SessionSnapshot;
  now?: number;
  /** The long view of the same history (see ListenerProfile). */
  profile?: ListenerProfile;
  /** 0..1 for an artist: how much they belong to the playlists played most (see PlaylistListens.lift). */
  playlistLift?: (artist: string) => number;
}

/** What's known about the listener's history, gathered once per ranking. */
export class Taste {
  readonly liked: ReadonlySet<string>;
  readonly session: SessionSnapshot;
  readonly profile: ListenerProfile;
  readonly artistPlays = new Map<string, number>();
  readonly artistFinished = new Map<string, number>();
  readonly songSkips = new Map<string, number>();
  readonly songPlays = new Map<string, number>();
  readonly maxArtistPlays: number;
  private readonly lifts = new Map<string, number>();
  private readonly lift: (artist: string) => number;

  constructor(records: readonly PlayRecord[], options: TasteOptions = {}) {
    const now = options.now ?? Date.now();
    this.liked = options.liked ?? new Set();
    this.session = options.session ?? new SessionSnapshot([]);
    this.profile = options.profile ?? new ListenerProfile(records, { now });
    this.lift = options.playlistLift ?? (() => 0);
    for (const r of records) {
      const a = artistKey(r.artist);
      this.artistPlays.set(a, (this.artistPlays.get(a) ?? 0) + 1);
      const length = r.durationSec != null && r.durationSec > 0 ? r.durationSec * 1000 : null;
      const done = length != null ? Math.min(1, Math.max(0, r.listenedMs / length)) : 0.6;
      this.artistFinished.set(a, (this.artistFinished.get(a) ?? 0) + done);
      this.songPlays.set(r.videoId, (this.songPlays.get(r.videoId) ?? 0) + 1);
      if (r.listenedMs >= 1 && r.listenedMs < SKIP_MS) this.songSkips.set(r.videoId, (this.songSkips.get(r.videoId) ?? 0) + 1);
    }
    this.maxArtistPlays = Math.max(0, ...this.artistPlays.values());
  }

  playlistLift(artist: string): number {
    let v = this.lifts.get(artist);
    if (v === undefined) this.lifts.set(artist, (v = this.lift(artist)));
    return v;
  }

  traits = (song: RecoSong): SongTraits | null => this.profile.traits(song.videoId);

  /** Everything known now: the history, the likes, this session, the playlists played and the songs read. */
  static now(records: readonly PlayRecord[], liked: { ids: ReadonlySet<string>; artists: readonly string[] }, now = Date.now()): Taste {
    const lists = PlaylistListens.snapshot();
    return new Taste(records, {
      liked: liked.ids,
      session: ListeningSession.snapshot(now),
      now,
      profile: ListenerProfile.current(records, liked.artists, now),
      playlistLift: (a) => liftIn(lists, a, now),
    });
  }
}

export const FEATURES = 20;
/** How many features earlier versions had; weights saved by them keep what they learned. */
const EARLIER_FEATURES = new Set([9, 14]);
const START: readonly number[] = [
  0.2, // bias
  1.6, // the radio's own rank, 1 at the top
  0.9, // how much of this artist is played (log, scaled)
  1.2, // how much of this artist's songs are finished
  -2.2, // skipped this song before
  1.0, // liked
  -0.5, // a music video
  -0.6, // a version (live, slowed, cover...)
  0.3, // never played: something new
  0.8, // how much of this artist is played lately (recent months count more)
  -1.6, // this artist skipped earlier this session (twice counts fully)
  0.5, // this artist played through earlier this session
  0.4, // this artist is played at this time of day more than at others
  -0.8, // this song heard in the last few hours
  1.2, // this song's own record: let play again and again (1) or skipped each time (-1)
  0.8, // played again soon after hearing it, more than once
  0.7, // the artist of many liked songs
  0.5, // the artist of playlists played most lately
  0.6, // sounds like the songs the listener lets play (tempo, energy, key)
  0.7, // sounds like this session's songs let play, and unlike those skipped
];
const RATE = 0.05;
/** Where the session-flow feature is in [features]. */
const FLOW = 19;
const L2 = 0.001;
const KEY = 'taste';

/**
 * Saved weights as this version reads them: as they are, or, from an earlier
 * version, what it learned with the newer features' starting weights after;
 * null for anything else.
 */
export function migrateWeights(saved: unknown): number[] | null {
  if (!Array.isArray(saved) || !saved.every((x) => typeof x === 'number' && Number.isFinite(x))) return null;
  const list = saved as number[];
  if (list.length === FEATURES) return [...list];
  if (EARLIER_FEATURES.has(list.length)) return [...list, ...START.slice(list.length)];
  return null;
}

let weights: number[] | null = null;
const current = (): number[] => (weights ??= migrateWeights(readStored(KEY)) ?? [...START]);

/**
 * What the listener keeps listening to, learned in this browser from what they
 * let play and what they skip, and used to put the radio's picks in order.
 *
 * Each pick is described by a few numbers (how high the radio placed it, how
 * much of this artist they play and how much of it they finish, whether
 * they've skipped this song before, liked it, whether it's a video or a
 * version; how much of the artist they play lately and at this time of day,
 * whether they skipped or let the artist play earlier this session, and
 * whether they heard the song in the last few hours; how that song itself has
 * gone, and whether they play it again soon after; how many liked songs and
 * how much of their most played playlists are by the artist; and how it sounds
 * against what they let play, over months and this session), and a logistic
 * model turns those into the chance it gets played through. Every song played
 * through or skipped moves the model's weights a little towards the right
 * answer (online gradient descent), so the order improves as they listen. It
 * starts from weights that already lean the sensible way, so it's useful from
 * the first song. Nothing leaves the browser.
 */
export const TasteModel = {
  features(song: RecoSong, radioRank: number, taste: Taste): number[] {
    const a = artistKey(song.artist);
    const plays = taste.artistPlays.get(a) ?? 0;
    const finished = plays > 0 ? (taste.artistFinished.get(a) ?? 0) / plays : 0.5;
    const traits = taste.traits(song);
    return [
      1,
      radioRank,
      taste.maxArtistPlays > 0 ? Math.log(1 + plays) / Math.log(1 + taste.maxArtistPlays) : 0,
      finished - 0.5,
      (taste.songSkips.get(song.videoId) ?? 0) > 0 ? 1 : 0,
      taste.liked.has(song.videoId) ? 1 : 0,
      song.isVideo ? 1 : 0,
      isVersion(song) ? 1 : 0,
      (taste.songPlays.get(song.videoId) ?? 0) === 0 ? 1 : 0,
      taste.profile.artistAffinity(song.artist),
      Math.min(taste.session.skipsOf(song.artist), 2) / 2,
      taste.session.playedThroughArtist(song.artist) ? 1 : 0,
      taste.profile.timeOfDayLift(song.artist),
      taste.profile.fatigue(song.videoId),
      taste.profile.songAffinity(song.videoId),
      taste.profile.repeats(song.videoId),
      taste.profile.likedArtist(song.artist),
      taste.playlistLift(song.artist),
      taste.profile.sound.fit(traits),
      taste.session.flow(traits, taste.profile.traits),
    ];
  },

  /** The chance [song] is played through, 0..1. */
  score(song: RecoSong, radioRank: number, taste: Taste, w: readonly number[] = current()): number {
    const x = TasteModel.features(song, radioRank, taste);
    let z = 0;
    for (let i = 0; i < FEATURES; i++) z += w[i]! * x[i]!;
    return 1 / (1 + Math.exp(-z));
  },

  /** [picks] (the radio's order) put in the order they're most likely to be played through. */
  rank(picks: readonly RecoSong[], taste: Taste): RecoSong[] {
    if (picks.length <= 1) return [...picks];
    const w = current();
    return picks
      .map((s, i) => [s, TasteModel.score(s, 1 - i / picks.length, taste, w)] as const)
      .sort((a, b) => b[1] - a[1])
      .map(([s]) => s);
  },

  /**
   * A song finished: [playedThrough] when it was listened to, false when it was
   * skipped early. The weights take one small step towards that, [weight] of a
   * full step: a full one for a song the queue chose (AutoPlay), less for one
   * the listener chose, which says less about the queue's choices but still
   * says what they like now. So the model keeps following their habits.
   */
  learn(song: RecoSong, playedThrough: boolean, taste: Taste, radioRank = 0.5, weight = 1): void {
    const w = [...current()];
    const x = TasteModel.features(song, radioRank, taste);
    const p = TasteModel.score(song, radioRank, taste, w);
    const err = (playedThrough ? 1 : 0) - p;
    for (let i = 0; i < FEATURES; i++) w[i] = w[i]! + RATE * weight * (err * x[i]! - L2 * w[i]!);
    weights = w;
    writeStored(KEY, w);
  },

  /**
   * How much this listener cares that each song flows from the last (tempo,
   * key, energy), as the model has learned it: 1 to start, more as songs that
   * flowed were let play and ones that jarred were skipped, less if it made no
   * difference. 0.25..2.
   */
  smoothness: (): number => smoothnessOf(current()),

  /** The weights now, for tests. */
  current: (): number[] => [...current()],

  reset(): void {
    weights = [...START];
  },
};

export const smoothnessOf = (w: readonly number[]): number => Math.min(2, Math.max(0.25, w[FLOW]! / START[FLOW]!));
