import { afterEach, describe, expect, it } from 'vitest';
import type { QueueTier } from '@/playback/queue/timeline';
import type { PlayRecord } from './listenLog';
import { ListenerProfile } from './profile';
import { MAX_SEEDS, queueSeeds, seeds, sequence, shuffle, steer, upNext } from './queueEngine';
import { ListeningSession } from './session';
import type { RecoSong } from './song';
import { Taste, TasteModel } from './tasteModel';
import { traitsOf, type SongTraits } from './traits';

const song = (id: string, artist: string, album: string | null = null, tier: QueueTier = 'autoplay'): RecoSong => ({
  videoId: id,
  title: id,
  artist,
  album,
  durationSec: 180,
  tier,
  isVideo: false,
  source: null,
});
const record = (id: string, artist: string, ms: number, at: number): PlayRecord => ({ videoId: id, artist, durationSec: 180, playedAt: at, listenedMs: ms });
const ids = (list: readonly RecoSong[]) => list.map((s) => s.videoId);
const noAdjacentArtists = (list: readonly RecoSong[]) => list.every((s, i) => i === 0 || list[i - 1]!.artist !== s.artist);

/** A seeded random (mulberry32), so a shuffle can be told apart from another. */
function seeded(seed: number): () => number {
  let a = seed >>> 0;
  return () => {
    a = (a + 0x6d2b79f5) >>> 0;
    let t = a;
    t = Math.imul(t ^ (t >>> 15), t | 1);
    t ^= t + Math.imul(t ^ (t >>> 7), t | 61);
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

afterEach(() => {
  ListeningSession.clear();
  TasteModel.reset();
});

describe('the songs to come', () => {
  it('put the likeliest first but spread the artists', () => {
    const scored = [
      [song('a1', 'A'), 0.9],
      [song('a2', 'A'), 0.85],
      [song('a3', 'A'), 0.8],
      [song('b1', 'B'), 0.5],
      [song('c1', 'C'), 0.4],
      [song('d1', 'D'), 0.3],
    ] as const;
    // Not the same artist within three songs while others are there.
    expect(ids(sequence(scored, [], () => true, 0))).toEqual(['a1', 'b1', 'c1', 'a2', 'd1', 'a3']);
  });

  it('count the queue before for the spacing and the albums', () => {
    const before = [song('x', 'A', 'Album')];
    const scored = [
      [song('a2', 'A'), 0.9],
      [song('b2', 'B', 'Album'), 0.8],
      [song('c', 'C'), 0.5],
    ] as const;
    expect(sequence(scored, before, () => true, 0)[0]!.videoId).toBe('c');
  });

  it('lead with a familiar artist and bring new ones in at the share asked', () => {
    const scored = [
      [song('n1', 'New1'), 0.9],
      [song('n2', 'New2'), 0.88],
      [song('k1', 'Known1'), 0.85],
      [song('k2', 'Known2'), 0.84],
      [song('n3', 'New3'), 0.83],
      [song('k3', 'Known3'), 0.82],
    ] as const;
    const known = (a: string) => a.startsWith('Known');
    const out = sequence(scored, [], known, 0.5);
    expect(out[0]!.videoId).toBe('k1');
    expect(out.slice(0, 6).filter((s) => s.artist.startsWith('New'))).toHaveLength(3);
    // A song far below the best isn't brought up for being new.
    const far = [
      [song('k', 'Known'), 0.9],
      [song('n', 'New'), 0.2],
      [song('k2', 'Known2'), 0.85],
    ] as const;
    expect(ids(sequence(far, [], known, 0.9))).toEqual(['k', 'k2', 'n']);
  });

  it('take a smoother next song when the scores are close', () => {
    const calm = traitsOf({ bpm: 80, camelot: 5, minor: true, energy: 0.2 });
    const loud = traitsOf({ bpm: 140, camelot: 11, minor: false, energy: 0.95 });
    const traits = new Map<string, SongTraits>([
      ['prev', calm],
      ['loud', loud],
      ['calm', { ...calm, bpm: 82 }],
    ]);
    const of = (s: RecoSong) => traits.get(s.videoId) ?? null;
    const prev = [song('prev', 'P')];
    const close = [
      [song('loud', 'L'), 0.8],
      [song('calm', 'C'), 0.75],
    ] as const;
    expect(sequence(close, prev, () => true, 0, of)[0]!.videoId).toBe('calm');
    // Without knowing how they sound, the score decides.
    expect(sequence(close, prev, () => true, 0)[0]!.videoId).toBe('loud');
    // A much likelier song still wins over a smoother one.
    const apart = [
      [song('loud', 'L'), 0.95],
      [song('calm', 'C'), 0.5],
    ] as const;
    expect(sequence(apart, prev, () => true, 0, of)[0]!.videoId).toBe('loud');
  });

  it('rank the radio by what the listener lets play', () => {
    const records = [
      ...Array.from({ length: 10 }, (_, i) => record(`f${i}`, 'Fav', 175_000, 1_000 * i)),
      ...Array.from({ length: 5 }, (_, i) => record(`x${i}`, 'Skipper', 3_000, 1_000 * i)),
    ].sort((a, b) => b.playedAt - a.playedAt);
    const taste = new Taste(records, { now: 100_000, profile: new ListenerProfile(records, { now: 100_000 }) });
    // The radio put the skipped artist first; the listener's favourite comes first instead.
    const out = upNext([song('u1', 'Skipper'), song('u2', 'Other'), song('u3', 'Fav')], taste);
    expect(out[0]!.videoId).toBe('u3');
    expect(out.at(-1)!.videoId).toBe('u1');
  });
});

describe('radio after skips', () => {
  it('follows what was let play', () => {
    const liked = song('liked', 'Liked', null, 'context');
    let t = 1_000_000;
    ListeningSession.record(liked, 170_000, 180_000, true, ++t);
    const s1 = song('s1', 'S1');
    const s2 = song('s2', 'S2');
    ListeningSession.record(s1, 3_000, 180_000, false, ++t);
    ListeningSession.record(s2, 3_000, 180_000, false, ++t);
    const queue = [liked, s1, s2, song('last', 'Last')];
    const picked = seeds(queue, ListeningSession.snapshot(t), () => true);
    expect(picked[0]!.videoId).toBe('liked');
    expect(picked.some((s) => s.videoId === 'last')).toBe(true);
    expect(picked.some((s) => s.videoId === 's1' || s.videoId === 's2')).toBe(false);
    expect(picked.length).toBeLessThanOrEqual(MAX_SEEDS);
    ListeningSession.clear();
    // With nothing this session, the queue's own seeds.
    expect(seeds(queue, ListeningSession.snapshot(t), () => true)).toEqual(queueSeeds(queue, () => true));
  });
});

describe('steering after a skip', () => {
  it('moves only AutoPlay’s songs', () => {
    const records = [
      ...Array.from({ length: 10 }, (_, i) => record(`f${i}`, 'Fav', 175_000, 1_000 * i)),
      ...Array.from({ length: 5 }, (_, i) => record(`x${i}`, 'Skipper', 3_000, 1_000 * i)),
    ].sort((a, b) => b.playedAt - a.playedAt);
    const taste = new Taste(records, { now: 100_000, profile: new ListenerProfile(records, { now: 100_000 }) });
    const upcoming = [song('u1', 'Skipper'), song('mine', 'Mine', null, 'user'), song('u2', 'Fav'), song('u3', 'Other')];
    const out = steer(upcoming, taste, [])!;
    expect(out[1]!.videoId).toBe('mine');
    expect(new Set(ids(out))).toEqual(new Set(ids(upcoming)));
    expect(ids(out).indexOf('u2')).toBeLessThan(ids(out).indexOf('u1'));
    // Nothing to move.
    expect(steer([song('only', 'A'), song('mine', 'M', null, 'user')], taste, [])).toBeNull();
  });
});

describe('shuffle', () => {
  it('spreads artists and is different each time', () => {
    const songs = Array.from({ length: 30 }, (_, i) => song(`s${i}`, `Artist ${i % 5}`));
    const a = shuffle(songs, seeded(1), null, (s) => s);
    const b = shuffle(songs, seeded(2), null, (s) => s);
    expect(new Set(a)).toEqual(new Set(songs));
    expect(ids(a)).not.toEqual(ids(b));
    expect(noAdjacentArtists(a)).toBe(true);
    expect(noAdjacentArtists(b)).toBe(true);
    // One artist with most of the list still never bunches more than it must.
    const lopsided = [...Array.from({ length: 8 }, (_, i) => song(`m${i}`, 'Main')), ...Array.from({ length: 4 }, (_, i) => song(`o${i}`, `Other ${i}`))];
    const c = shuffle(lopsided, seeded(3), null, (s) => s);
    expect(c).toHaveLength(12);
    expect(c.filter((s, i) => i > 0 && c[i - 1]!.artist === s.artist).length).toBeLessThanOrEqual(4);
  });

  it('sends back what was just heard and what is always skipped', () => {
    const now = 100 * 24 * 60 * 60_000;
    const records = [
      record('heard', 'A0', 175_000, now - 60_000),
      ...Array.from({ length: 4 }, (_, i) => record('skip', 'A1', 3_000, now - (i + 2) * 86_400_000)),
    ];
    const profile = new ListenerProfile(records, { now });
    const songs = Array.from({ length: 20 }, (_, i) => song(i === 0 ? 'heard' : i === 1 ? 'skip' : `s${i}`, `A${i}`));
    let heardPlace = 0;
    let skipPlace = 0;
    for (let seed = 0; seed < 40; seed++) {
      const out = ids(shuffle(songs, seeded(seed), profile, (s) => s));
      heardPlace += out.indexOf('heard');
      skipPlace += out.indexOf('skip');
    }
    // On average in the back half of the list.
    expect(heardPlace / 40).toBeGreaterThan(11);
    expect(skipPlace / 40).toBeGreaterThan(10);
  });

  it('gives a favourite no better place than any other song', () => {
    const now = 100 * 24 * 60 * 60_000;
    const songs = Array.from({ length: 200 }, (_, i) => song(`s${i}`, `A${i}`));
    // Twenty songs played to the end on each of ten days, none of them today.
    const records = Array.from({ length: 200 }, (_, i) => record(`s${i % 20}`, `A${i % 20}`, 178_000, now - (2 + Math.floor(i / 20)) * 86_400_000));
    const profile = new ListenerProfile(records, { now });
    expect(profile.songAffinity('s0')).toBeGreaterThan(0);
    let early = 0;
    const runs = 400;
    for (let seed = 0; seed < runs; seed++) early += ids(shuffle(songs, seeded(seed), profile, (s) => s)).slice(0, 20).filter((id) => Number(id.slice(1)) < 20).length;
    // Two of the first twenty by chance alone.
    expect(early / runs).toBeGreaterThan(1.7);
    expect(early / runs).toBeLessThan(2.3);
  });
});
