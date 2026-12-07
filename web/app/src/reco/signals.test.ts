import { afterEach, describe, expect, it } from 'vitest';
import type { QueueTier } from '@/playback/queue/timeline';
import { DISCOVERY, ListeningHabits } from './habits';
import { decodeRecords, encodeRecords, LikedSongs, ListenLog, type PlayRecord } from './listenLog';
import { decodePlaylists, encodePlaylists, liftIn, PLAYLIST_HALF_LIFE_MS, PlaylistListens } from './playlistListens';
import { ListenerProfile } from './profile';
import { ListeningSession, outcomeOf, SESSION_GAP_MS, SessionSnapshot } from './session';
import { learnFromListen, tasteNow } from './signals';
import { artistKey, isVersion, type RecoSong } from './song';
import { FEATURES, migrateWeights, Taste, TasteModel } from './tasteModel';
import { decodeTraits, encodeTraits, keySteps, mergeTraits, roughness, SongTraitStore, tempoGap, TRAITS_KEEP_MS, traitsOf } from './traits';

const hour = 60 * 60_000;
const day = 24 * hour;
const now = 400 * day;
const utc = (at: number) => new Date(at).getUTCHours();

function song(id: string, artist: string, tier: QueueTier = 'autoplay', source: string | null = null): RecoSong {
  return { videoId: id, title: id, artist, album: null, durationSec: 180, tier, isVideo: false, source: source ? { title: source, type: 'playlist' } : null };
}
const heard = (id: string, artist: string, ms: number, at: number): PlayRecord => ({ videoId: id, artist, durationSec: 180, playedAt: at, listenedMs: ms });
const newestFirst = (records: PlayRecord[]) => [...records].sort((a, b) => b.playedAt - a.playedAt);

afterEach(() => {
  ListeningSession.clear();
  PlaylistListens.clear();
  SongTraitStore.clear();
  ListeningHabits.reset();
  TasteModel.reset();
  ListenLog.clear();
  LikedSongs.clear();
});

describe('a listening session', () => {
  it('reads a listen as through, skipped or partial', () => {
    expect(outcomeOf(10_000, 180_000)).toBe('skipped');
    expect(outcomeOf(120_000, 180_000)).toBe('through');
    expect(outcomeOf(60_000, 180_000)).toBe('partial');
    // A long song counts as heard after two minutes.
    expect(outcomeOf(125_000, 600_000)).toBe('through');
    expect(outcomeOf(60_000, null)).toBe('partial');
  });

  it('starts again after a long break', () => {
    ListeningSession.record(song('a', 'A'), 5_000, 180_000, true, now);
    expect(ListeningSession.snapshot(now).events).toHaveLength(1);
    expect(ListeningSession.snapshot(now + SESSION_GAP_MS + 1).events).toHaveLength(0);
    ListeningSession.record(song('b', 'B'), 170_000, 180_000, true, now + SESSION_GAP_MS + 1);
    expect(ListeningSession.snapshot(now + SESSION_GAP_MS + 2).events.map((e) => e.song.videoId)).toEqual(['b']);
  });

  it('counts skips and streaks', () => {
    let t = now;
    ListeningSession.record(song('a', 'Liked'), 170_000, 180_000, true, t);
    for (const id of ['x', 'y']) ListeningSession.record(song(id, 'Skipped'), 4_000, 180_000, false, ++t);
    const s = ListeningSession.snapshot(t);
    expect(s.skipsOf('Skipped')).toBe(2);
    expect(s.playedThroughArtist('Liked')).toBe(true);
    expect(s.autoplaySkipStreak).toBe(2);
    expect(s.playedThrough.map((x) => x.videoId)).toEqual(['a']);
    expect(s.skipped.map((x) => x.videoId)).toEqual(['y', 'x']);
  });

  it('brings fewer new artists when they are skipped, more when they are let play', () => {
    let t = now;
    for (let i = 0; i < 4; i++) ListeningSession.record(song(`n${i}`, `New ${i}`), 4_000, 180_000, false, ++t);
    for (let i = 0; i < 4; i++) ListeningSession.record(song(`k${i}`, `Known ${i}`), 170_000, 180_000, true, ++t);
    expect(ListeningSession.snapshot(t).discoveryShare()).toBeLessThan(DISCOVERY);
    ListeningSession.clear();
    for (let i = 0; i < 4; i++) ListeningSession.record(song(`n${i}`, `New ${i}`), 170_000, 180_000, false, ++t);
    for (let i = 0; i < 4; i++) ListeningSession.record(song(`k${i}`, `Known ${i}`), 4_000, 180_000, true, ++t);
    expect(ListeningSession.snapshot(t).discoveryShare()).toBeGreaterThan(DISCOVERY);
  });

  it('flows towards what was let play', () => {
    const calm = traitsOf({ bpm: 80, energy: 0.2 });
    const loud = traitsOf({ bpm: 128, energy: 0.9 });
    const traits = new Map([
      ['c1', calm],
      ['c2', calm],
      ['l1', loud],
    ]);
    let t = now;
    ListeningSession.record(song('c1', 'A'), 170_000, 180_000, true, ++t);
    ListeningSession.record(song('c2', 'B'), 170_000, 180_000, true, ++t);
    ListeningSession.record(song('l1', 'C'), 3_000, 180_000, true, ++t);
    const s = ListeningSession.snapshot(t);
    const of = (id: string) => traits.get(id) ?? null;
    expect(s.flow(traitsOf({ bpm: 82, energy: 0.25 }), of)).toBeGreaterThan(0.5);
    expect(s.flow(traitsOf({ bpm: 130, energy: 0.85 }), of)).toBeLessThan(0);
    expect(s.flow(null, of)).toBe(0);
  });
});

describe('the listener profile', () => {
  it('knows songs repeated and skipped', () => {
    const records: PlayRecord[] = [];
    // Played through, and again an hour later, several days running.
    for (let d = 1; d <= 4; d++) records.push(heard('loved', 'A', 175_000, now - d * day), heard('loved', 'A', 175_000, now - d * day + hour));
    for (let i = 0; i < 3; i++) records.push(heard('skipped', 'B', 4_000, now - (i + 1) * day));
    const p = new ListenerProfile(newestFirst(records), { now, hourOf: utc });
    expect(p.songAffinity('loved')).toBeGreaterThan(0.8);
    expect(p.songAffinity('skipped')).toBeLessThan(-0.3);
    expect(p.songAffinity('never')).toBe(0);
    expect(p.repeats('loved')).toBeGreaterThan(0.8);
    expect(p.repeats('skipped')).toBe(0);
    expect(p.artistAffinity('A')).toBeGreaterThan(p.artistAffinity('B'));
    expect(p.knows('B')).toBe(true);
  });

  it('weighs recent listens more, and tires of them soon', () => {
    const p = new ListenerProfile([heard('new', 'Recent', 175_000, now - hour), heard('old', 'Old', 175_000, now - 200 * day)], { now, hourOf: utc });
    expect(p.artistAffinity('Recent')).toBeGreaterThan(p.artistAffinity('Old'));
    expect(p.fatigue('new')).toBeGreaterThan(0.8);
    expect(p.fatigue('old')).toBeLessThan(0.01);
  });

  it('knows liked artists and the time of day', () => {
    const mornings = Array.from({ length: 10 }, (_, i) => heard(`m${i}`, 'Morning', 175_000, now - (i + 1) * day + 8 * hour));
    const evenings = Array.from({ length: 10 }, (_, i) => heard(`e${i}`, 'Evening', 175_000, now - (i + 1) * day + 20 * hour));
    const p = new ListenerProfile(newestFirst([...mornings, ...evenings]), { now, hourOf: utc, liked: ['Morning', 'Morning', 'Morning', 'Evening'] });
    expect(p.likedArtist('Morning')).toBeCloseTo(1, 9);
    expect(p.likedArtist('Evening')).toBeGreaterThan(0.1);
    expect(p.likedArtist('Evening')).toBeLessThan(0.9);
    expect(p.likedArtist('Nobody')).toBe(0);
    expect(p.timeOfDayLift('Morning', now + 8 * hour)).toBeGreaterThan(0.3);
    expect(p.timeOfDayLift('Morning', now + 20 * hour)).toBeLessThan(-0.3);
  });

  it('learns how the listener likes it to sound', () => {
    const calm = traitsOf({ bpm: 78, camelot: 5, minor: true, energy: 0.25 });
    const records = Array.from({ length: 12 }, (_, i) => heard(`c${i}`, `Artist ${i}`, 175_000, now - i * day));
    const p = new ListenerProfile(records, { now, hourOf: utc, traits: (id) => (id.startsWith('c') ? calm : null) });
    expect(p.sound.fit(traitsOf({ bpm: 80, minor: true, energy: 0.3 }))).toBeGreaterThan(0.5);
    expect(p.sound.fit(traitsOf({ bpm: 128, minor: false, energy: 0.95 }))).toBeLessThan(0);
    expect(p.sound.fit(null)).toBe(0);
    // Too little heard says nothing.
    expect(new ListenerProfile(records.slice(0, 2), { now, traits: () => calm }).sound.fit(calm)).toBe(0);
  });
});

describe('song traits', () => {
  it('make a smooth or rough step from tempo, key and energy', () => {
    expect(tempoGap(70, 140)).toBeCloseTo(0, 9);
    expect(tempoGap(120, 120)).toBeCloseTo(0, 9);
    expect(tempoGap(90, 128)).toBeCloseTo(1, 9);
    expect(keySteps(8, false, 8, true)).toBe(0);
    expect(keySteps(8, false, 9, false)).toBe(1);
    expect(keySteps(12, true, 1, true)).toBe(1);
    const a = traitsOf({ bpm: 120, camelot: 8, minor: false, energy: 0.6 });
    expect(roughness(a, a)).toBeCloseTo(0, 9);
    expect(roughness(a, traitsOf({ bpm: 85, camelot: 2, minor: true, energy: 0.1 }))).toBeGreaterThan(0.8);
    expect(roughness(a, null)).toBe(0);
  });

  it('add up over readings', () => {
    const m = mergeTraits(traitsOf({ bpm: 120, energy: 0.4 }), traitsOf({ bpm: 124, camelot: 3, minor: false, energy: 0.8 }));
    expect(m.bpm).toBeCloseTo(122, 2);
    expect(m.energy).toBeCloseTo(0.6, 3);
    expect(m.camelot).toBe(3);
    expect(m.reads).toBe(2);
  });

  it('are read back as written, and what ran out is left behind', () => {
    const t = traitsOf({ bpm: 121.5, camelot: 11, minor: true, energy: 0.734, reads: 3 });
    const kept = new Map([
      ['abc', { traits: t, seenAt: now }],
      ['bare', { traits: traitsOf({ energy: 0.5 }), seenAt: now }],
      ['old', { traits: t, seenAt: now - TRAITS_KEEP_MS }],
    ]);
    const back = decodeTraits(JSON.parse(JSON.stringify(encodeTraits(kept))), now);
    expect(back.get('abc')).toEqual({ traits: t, seenAt: now });
    expect(back.get('bare')?.traits.bpm).toBeNull();
    expect(back.get('bare')?.traits.minor).toBeNull();
    expect(back.has('old')).toBe(false);
    expect(decodeTraits('junk', now).size).toBe(0);
  });

  it('are kept for a while only', () => {
    const t = traitsOf({ bpm: 100, energy: 0.5 });
    SongTraitStore.add('a', t, now);
    expect(SongTraitStore.get('a', now + TRAITS_KEEP_MS - 1)).toEqual(t);
    expect(SongTraitStore.get('a', now + TRAITS_KEEP_MS)).toBeNull();
    // Played again, it's kept longer.
    SongTraitStore.add('b', t, now);
    SongTraitStore.touch('b', now + TRAITS_KEEP_MS / 2);
    expect(SongTraitStore.get('b', now + TRAITS_KEEP_MS + 1)).toEqual(t);
    // A run-out reading isn't merged into a new one.
    SongTraitStore.add('c', traitsOf({ bpm: 80, energy: 0.1 }), now);
    SongTraitStore.add('c', t, now + TRAITS_KEEP_MS);
    expect(SongTraitStore.get('c', now + TRAITS_KEEP_MS)).toEqual(t);
  });
});

describe('what the engine learns', () => {
  it('moves how much new music comes with the listener’s habits', () => {
    const start = ListeningHabits.discovery();
    expect(start).toBeCloseTo(DISCOVERY, 9);
    for (let i = 0; i < 100; i++) {
      ListeningHabits.observe(false, false);
      ListeningHabits.observe(true, true);
    }
    expect(ListeningHabits.discovery()).toBeLessThan(start);
    ListeningHabits.reset();
    for (let i = 0; i < 100; i++) ListeningHabits.observe(false, true);
    expect(ListeningHabits.discovery()).toBeGreaterThan(start);
    // The session starts from the habit.
    expect(new SessionSnapshot([]).discoveryShare()).toBeCloseTo(ListeningHabits.discovery(), 9);
  });

  it('learns how much flowing matters', () => {
    expect(TasteModel.smoothness()).toBeCloseTo(1, 9);
    const calm = traitsOf({ bpm: 80, energy: 0.2 });
    const loud = traitsOf({ bpm: 140, energy: 0.95 });
    const traits = new Map([
      ['c', calm],
      ['c2', calm],
      ['l', loud],
    ]);
    ListeningSession.record(song('c', 'A'), 170_000, 180_000, true, now + 1);
    const profile = new ListenerProfile([], { now, hourOf: utc, traits: (id) => traits.get(id) ?? null });
    const taste = new Taste([], { session: ListeningSession.snapshot(now + 1), now, profile });
    // Songs that flowed are let play, songs that jarred are skipped: flowing counts for more.
    for (let i = 0; i < 60; i++) {
      TasteModel.learn(song('c2', 'B'), true, taste);
      TasteModel.learn(song('l', 'C'), false, taste);
    }
    expect(TasteModel.smoothness()).toBeGreaterThan(1);
  });

  it('lifts the artists of the playlists played most', () => {
    for (let i = 0; i < 10; i++) PlaylistListens.record(song(`g${i}`, 'Gym Artist', 'context', 'Gym'), 'through', now);
    PlaylistListens.record(song('o', 'Once', 'context', 'Rare'), 'through', now);
    for (let i = 0; i < 3; i++) PlaylistListens.record(song(`s${i}`, 'Skipped Artist', 'context', 'Gym'), 'skipped', now);
    // AutoPlay's songs aren't a playlist the listener chose.
    PlaylistListens.record(song('a', 'Auto', 'autoplay', 'Gym'), 'through', now);
    expect(PlaylistListens.lift('Gym Artist', now)).toBeGreaterThan(0.9);
    expect(PlaylistListens.lift('Once', now)).toBeLessThan(0.3);
    expect(PlaylistListens.lift('Skipped Artist', now)).toBe(0);
    expect(PlaylistListens.lift('Auto', now)).toBe(0);
    // Months later it has faded against a playlist played since.
    const later = now + 4 * PLAYLIST_HALF_LIFE_MS;
    PlaylistListens.record(song('n', 'New Love', 'context', 'Fresh'), 'through', later);
    expect(PlaylistListens.lift('New Love', later)).toBeGreaterThan(PlaylistListens.lift('Gym Artist', later));
    const copy = decodePlaylists(JSON.parse(JSON.stringify(encodePlaylists(PlaylistListens.snapshot()))));
    expect(liftIn(copy, 'Gym Artist', later)).toBeCloseTo(PlaylistListens.lift('Gym Artist', later), 3);
  });

  it('knows a playlist by its id or its name', () => {
    expect(PlaylistListens.keyOf({ source: { title: 'Mine', type: 'playlist', id: 'PL1' } })).toBe('id:PL1');
    expect(PlaylistListens.keyOf({ source: { title: ' Mine ', type: 'playlist' } })).toBe('name:mine');
    expect(PlaylistListens.keyOf({ source: null })).toBeNull();
  });

  it('carries saved weights over to more features', () => {
    const nine = Array.from({ length: 9 }, (_, i) => i);
    const fourteen = Array.from({ length: 14 }, (_, i) => i);
    expect(migrateWeights(nine)).toHaveLength(FEATURES);
    expect(migrateWeights(nine)![8]).toBe(8);
    expect(migrateWeights(fourteen)![13]).toBe(13);
    expect(migrateWeights(Array<number>(FEATURES).fill(0))).not.toBeNull();
    expect(migrateWeights([0, 0, 0, 0, 0])).toBeNull();
    expect(migrateWeights(null)).toBeNull();
    expect(migrateWeights(['x'])).toBeNull();
  });

  it('gives repeats, likes and playlists a better chance of being played through', () => {
    const records: PlayRecord[] = [];
    for (let d = 1; d <= 3; d++) records.push(heard('loved', 'A', 175_000, now - d * day), heard('loved', 'A', 175_000, now - d * day + hour));
    records.push(heard('meh', 'A', 175_000, now - 10 * day));
    const sorted = newestFirst(records);
    const taste = new Taste(sorted, { now, profile: new ListenerProfile(sorted, { now, hourOf: utc }) });
    expect(TasteModel.score(song('loved', 'A'), 0.5, taste)).toBeGreaterThan(TasteModel.score(song('meh', 'A'), 0.5, taste));
    const lifted = new Taste(sorted, { now, profile: new ListenerProfile(sorted, { now, hourOf: utc }), playlistLift: () => 1 });
    expect(TasteModel.score(song('n', 'Z'), 0.5, lifted)).toBeGreaterThan(TasteModel.score(song('n', 'Z'), 0.5, taste));
    const liked = new Taste(sorted, { now, liked: new Set(['n']) });
    expect(TasteModel.score(song('n', 'Z'), 0.5, liked)).toBeGreaterThan(TasteModel.score(song('n', 'Z'), 0.5, taste));
  });
});

describe('a listen as the player reports it', () => {
  it('feeds the session, the playlists, the habits, the model and the log', () => {
    const before = TasteModel.current();
    // A song from a playlist played through, then an AutoPlay song by a new artist skipped.
    expect(learnFromListen(song('p1', 'Mine', 'context', 'Gym'), 170_000, 180_000, now, now + 170_000)).toBe('through');
    expect(learnFromListen(song('a1', 'Stranger'), 5_000, 180_000, now + 200_000, now + 205_000)).toBe('skipped');
    expect(TasteModel.current()).not.toEqual(before);
    const session = ListeningSession.snapshot(now + 205_000);
    expect(session.events.map((e) => [e.song.videoId, e.outcome, e.familiar])).toEqual([
      ['p1', 'through', false],
      ['a1', 'skipped', false],
    ]);
    expect(PlaylistListens.lift('Mine', now + 205_000)).toBeGreaterThan(0.9);
    expect(ListeningHabits.discovery()).toBeLessThan(DISCOVERY);
    expect(ListenLog.records().map((r) => r.videoId)).toEqual(['a1', 'p1']);
    // Played again later, the artist is one they know.
    learnFromListen(song('p2', 'Mine', 'context', 'Gym'), 170_000, 180_000, now + 300_000, now + 470_000);
    expect(ListeningSession.snapshot(now + 470_000).events.at(-1)?.familiar).toBe(true);
    expect(tasteNow(now + 470_000).profile.knows('Mine')).toBe(true);
    // Nothing heard, nothing learned.
    expect(learnFromListen(song('z', 'Z'), 0, 180_000, now)).toBeNull();
  });

  it('keeps the log and the likes as they were written', () => {
    const records = [heard('a', 'A', 100_000, now), heard('b', 'B', 0, now - day)];
    expect(decodeRecords(JSON.parse(JSON.stringify(encodeRecords(records))))).toEqual(records);
    expect(decodeRecords({})).toEqual([]);
    ListenLog.add(heard('x', 'Known Artist', 100_000, now));
    LikedSongs.note('x', true);
    LikedSongs.note('y', true, 'Other');
    expect(LikedSongs.current().artists.sort()).toEqual(['Known Artist', 'Other']);
    LikedSongs.note('y', false);
    expect([...LikedSongs.current().ids]).toEqual(['x']);
  });
});

describe('songs', () => {
  it('are by the artist their credit leads with', () => {
    expect(artistKey('The Weeknd, Daft Punk')).toBe('weeknd');
    expect(artistKey('Arijit Singh & Shreya Ghoshal')).toBe('arijit singh');
    expect(artistKey('  Dua  Lipa feat. DaBaby')).toBe('dua lipa');
  });

  it('are a version when the title says so', () => {
    expect(isVersion({ title: 'Song (Live)' })).toBe(true);
    expect(isVersion({ title: 'Song - Slowed + Reverb' })).toBe(true);
    expect(isVersion({ title: 'Live Forever' })).toBe(false);
  });
});
