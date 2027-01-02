// @vitest-environment happy-dom
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { line, type LyricLine } from './model';
import { confirmed, mistimed, timedAlike } from './timing';
import type { LyricsSourceId } from './sources';

const VERSE = [
  'paper boats along the river', 'a lantern hums above the door', 'we count the trains that never stop',
  'the kettle sings a quiet tune', 'windows fog with morning breath', 'our shadows lean against the wall',
  'a radio plays somewhere far', 'the garden waits for summer rain',
];
const lines = (shift = 0, each = (_: number) => 0) => VERSE.map((text, i) => line(10_000 + i * 4_000 + shift + each(i), text));
const worded = (shift = 0): LyricLine[] => lines(shift).map((l) => ({ ...l, words: [{ startMs: l.timeMs, endMs: l.timeMs + 900, text: l.text, syllables: [] }] as LyricLine['words'] }));

describe('timing', () => {
  it('tells sources that time the song alike from ones that do not', () => {
    expect(timedAlike(lines(), lines(200))).toBe(true);
    expect(timedAlike(lines(), lines(2_000))).toBe(false);
    expect(timedAlike(lines(), lines(0, (i) => (i % 2 ? 1_500 : 0)))).toBe(false);
    expect(timedAlike(lines(), [line(0, 'something else entirely')])).toBeNull();
  });

  it('needs two against one', () => {
    expect(mistimed(lines(2_000), [lines()])).toBe(false);
    expect(mistimed(lines(2_000), [lines(), lines(100)])).toBe(true);
    expect(mistimed(lines(), [lines(100), lines(2_000), lines(2_100)])).toBe(false);
    expect(confirmed(lines(), [lines(2_000)])).toBe(false);
    expect(confirmed(lines(), [lines(2_000), lines(100)])).toBe(true);
  });
});

const answers = vi.hoisted(() => ({ current: {} as Record<string, () => Promise<unknown>> }));
vi.mock('./providers', async (original) => {
  const real = await original<typeof import('./providers')>();
  const answer = (name: string) => () => (answers.current[name] ?? (async () => null))();
  return {
    ...real,
    ...Object.fromEntries(['lrcRed', 'bini', 'betterLyrics', 'betterLyricsPortato', 'paxSenix', 'paxSenixSpotify', 'paxSenixMusixmatch', 'lyricsPlus', 'unison', 'youtubeCaptions', 'youtubeMusicLyrics', 'kugou', 'lrclib', 'musixmatch', 'genius', 'biniIdentify'].map((n) => [n, vi.fn(answer(n))])),
  };
});

describe('lookupLyrics', () => {
  const track = { videoId: 'v', title: 'Boats', artist: 'Nobody', durationMs: 200_000, album: null };
  const parsed = (l: LyricLine[], after = 0) => () => new Promise((r) => setTimeout(() => r({ lines: l, ttml: null }), after));
  const look = async (preferSyllables = true, order: LyricsSourceId[] = ['lrc-red', 'better-lyrics', 'lyrics-plus', 'lrclib']) => {
    const { useLyricsSettings } = await import('./settings');
    useLyricsSettings.setState({ order, disabled: [], preferSyllables });
    const { forgetLyrics, lookupLyrics } = await import('./repository');
    forgetLyrics();
    return (await lookupLyrics(track))?.source;
  };
  beforeEach(() => {
    answers.current = {};
  });

  it('passes over the first in the order when two others agree it is off', async () => {
    answers.current = { lrcRed: parsed(worded(2_000)), betterLyrics: parsed(worded(), 300), lrclib: parsed(lines(100), 200) };
    expect(await look()).toBe('better-lyrics');
  });

  it('takes lines in time over words that are not', async () => {
    answers.current = { lrcRed: parsed(worded(2_000)), lyricsPlus: parsed(lines(), 100), lrclib: parsed(lines(100), 100) };
    expect(await look()).toBe('lyrics-plus');
  });

  it('keeps the order between sources that agree, and shows what there is', async () => {
    answers.current = { lrcRed: parsed(worded(150)), betterLyrics: parsed(worded()), lrclib: parsed(lines()) };
    expect(await look()).toBe('lrc-red');
    answers.current = { lrcRed: parsed(worded(2_000)) };
    expect(await look()).toBe('lrc-red');
  });

  it('asks again soon when nothing was found', async () => {
    expect(await look()).toBeUndefined();
    const { lookupLyrics, NONE_TTL_MS } = await import('./repository');
    answers.current = { lrclib: parsed(lines()) };
    expect(await lookupLyrics(track)).toBeNull();
    const now = vi.spyOn(Date, 'now').mockReturnValue(Date.now() + NONE_TTL_MS + 1_000);
    const again = await lookupLyrics(track).finally(() => now.mockRestore());
    expect(again?.source).toBe('lrclib');
  });
});

describe('sameSong', async () => {
  const { sameSong } = await vi.importActual<typeof import('./providers')>('./providers');
  const q = { title: 'Yellow', artist: 'Coldplay', durationMs: 269_000 };
  it('wants both the title and the artist', () => {
    expect(sameSong('Yellow', 'Coldplay', 267_000, q)).toBe(true);
    expect(sameSong('Yellow (Remastered)', 'Coldplay, Someone', 0, q)).toBe(true);
    expect(sameSong('Fix You', 'Coldplay', 268_000, q)).toBe(false);
    expect(sameSong('Yellow', 'Another Band', 269_000, q)).toBe(false);
    expect(sameSong('Yellow', 'Coldplay', 540_000, q)).toBe(false);
  });
  it('lets one of them be in another script', () => {
    const jp = { title: '夜に駆ける', artist: 'YOASOBI', durationMs: 261_000 };
    expect(sameSong('Yoru ni Kakeru', 'YOASOBI', 261_500, jp)).toBe(true);
    expect(sameSong('Gunjou', 'YOASOBI', 248_000, jp)).toBe(false);
    expect(sameSong('夜に駆ける', 'ヨアソビ', 261_500, jp)).toBe(true);
    expect(sameSong('Yellow', 'Coldplay', 261_500, jp)).toBe(false);
  });
});

describe('bestBiniHit', async () => {
  const { bestBiniHit } = await vi.importActual<typeof import('./providers')>('./providers');
  const hit = (isrc: string, track_name: string, duration: number, artist_name = 'Eminem') => ({ isrc, track_name, artist_name, duration });
  // As the search answers for the 5:28 video, in its order.
  const hits = [
    hit('US23A8556202', 'Lose Yourself (Mixed)', 97),
    hit('US23A9016684', 'Lose Yourself (Remix) [Mixed]', 93),
    hit('USIR10211559', 'Lose Yourself', 320),
    hit('USIR10211570', 'Lose Yourself', 321),
    hit('QT6EE2525874', 'Lose Yourself', 309, 'Happy Dasher'),
  ];
  const q = (durationMs: number, title = 'Lose Yourself') => ({ title, artist: 'Eminem', durationMs });
  it('takes the song over a piece of a DJ mix ahead of it, or a cover', () => {
    expect(bestBiniHit(hits, q(328_000))?.isrc).toBe('USIR10211570');
    expect(bestBiniHit(hits, q(320_000))?.isrc).toBe('USIR10211559');
    expect(bestBiniHit(hits, q(309_000))?.isrc).toBe('USIR10211559');
  });
  it('takes the mix when that is what plays, and nothing over a wrong one', () => {
    expect(bestBiniHit(hits, q(97_000, 'Lose Yourself (Mixed)'))?.isrc).toBe('US23A8556202');
    expect(bestBiniHit(hits.slice(0, 2), q(328_000))).toBeNull();
    expect(bestBiniHit([], q(328_000))).toBeNull();
  });
  it('does without a length', () => {
    expect(bestBiniHit(hits, q(0))?.isrc).toBe('USIR10211559');
  });
});
