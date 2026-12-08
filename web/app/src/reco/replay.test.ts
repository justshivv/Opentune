import { describe, expect, it } from 'vitest';
import type { CountedPlay } from '@/connect/playsSync';
import { periodStart, replaySummary, TOP_LIMIT } from './replay';

const min = 60_000;
const day = 86_400_000;
/** Local time, so the hour and weekday checks hold in any time zone. 2026-06-01 is a Monday. */
const at = (d: number, h = 12, m = 0) => new Date(2026, 5, d, h, m).getTime();
const now = at(30, 23);

function play(videoId: string, playedAt: number, more: Partial<CountedPlay> = {}): CountedPlay {
  return {
    videoId,
    title: `Song ${videoId}`,
    artist: 'Artist A',
    albumName: null,
    thumbnail: `https://img/${videoId}`,
    playedAt,
    listenedMs: 3 * min,
    device: null,
    ...more,
  };
}

describe('replaySummary', () => {
  it('counts nothing when nothing was played in the period', () => {
    const s = replaySummary([play('a', at(1))], at(10), now);
    expect(s.totalPlays).toBe(0);
    expect(s.listenedMs).toBe(0);
    expect(s.topSongs).toEqual([]);
    expect(s.byHour).toEqual(Array(24).fill(0));
    expect(s.byWeekday).toEqual(Array(7).fill(0));
    expect(s.activeDays).toBe(0);
    expect(s.biggestDay).toBeNull();
    expect(s.fromOtherDevices).toBe(0);
  });

  it('keeps only the plays from sinceMs up to now', () => {
    const plays = [play('late', now + 1), play('in', at(20)), play('edge', at(10)), play('before', at(10) - 1)];
    const s = replaySummary(plays, at(10), now);
    expect(s.totalPlays).toBe(2);
    expect(s.topSongs.map((e) => e.key).sort()).toEqual(['edge', 'in']);
  });

  it('sums plays, time and the different songs, artists and albums', () => {
    const plays = [
      play('a', at(3), { artist: 'Artist A, Guest', albumName: 'One', listenedMs: 2 * min }),
      play('a', at(2), { artist: 'Artist A & Other', albumName: 'One', listenedMs: 4 * min }),
      play('b', at(2), { artist: 'Artist B feat. Artist A', albumName: 'Two', listenedMs: min }),
      play('c', at(1), { artist: 'Artist C', albumName: null, listenedMs: min }),
      play('d', at(1), { artist: '', albumName: '  ', listenedMs: min }),
    ];
    const s = replaySummary(plays, 0, now);
    expect(s.totalPlays).toBe(5);
    expect(s.listenedMs).toBe(9 * min);
    expect(s.songCount).toBe(4);
    // By the artist each credit leads with; a blank credit isn't an artist.
    expect(s.artistCount).toBe(3);
    expect(s.albumCount).toBe(2);
  });

  it('counts the plays from other devices', () => {
    const plays = [play('a', at(1)), play('b', at(2), { device: 'Pixel' }), play('c', at(3), { device: 'Pixel' })];
    expect(replaySummary(plays, 0, now).fromOtherDevices).toBe(2);
    expect(replaySummary(plays, at(3), now).fromOtherDevices).toBe(1);
  });

  it('ranks top songs by plays, then by time listened', () => {
    const plays = [
      play('once-long', at(5), { listenedMs: 10 * min }),
      play('twice', at(4)),
      play('twice', at(3)),
      play('once-short', at(2), { listenedMs: min }),
    ];
    const songs = replaySummary(plays, 0, now).topSongs;
    expect(songs.map((e) => e.key)).toEqual(['twice', 'once-long', 'once-short']);
    expect(songs[0]).toMatchObject({ videoId: 'twice', plays: 2, listenedMs: 6 * min, title: 'Song twice', subtitle: 'Artist A' });
  });

  it('shows a song with its newest play, taking the newest cover there is', () => {
    const plays = [
      play('a', at(5), { title: 'New Title', artist: 'New Artist', thumbnail: null }),
      play('a', at(3), { title: 'Old Title', thumbnail: 'https://img/middle' }),
      play('a', at(1), { title: 'Oldest', thumbnail: 'https://img/oldest' }),
    ];
    // Given out of order: the summary doesn't lean on the newest-first order.
    const [entry] = replaySummary([plays[2]!, plays[0]!, plays[1]!], 0, now).topSongs;
    expect(entry).toMatchObject({ title: 'New Title', subtitle: 'New Artist', thumbnail: 'https://img/middle' });
  });

  it('leaves untitled old plays out of top songs but counts them everywhere else', () => {
    const plays = [
      play('old', at(2), { title: '', albumName: null, thumbnail: null }),
      play('old', at(3), { title: '', albumName: null, thumbnail: null }),
      play('new', at(4)),
    ];
    const s = replaySummary(plays, 0, now);
    expect(s.topSongs.map((e) => e.key)).toEqual(['new']);
    expect(s.totalPlays).toBe(3);
    expect(s.songCount).toBe(2);
    expect(s.listenedMs).toBe(9 * min);
    expect(s.topArtists[0]).toMatchObject({ key: 'Artist A', plays: 3 });
  });

  it('ranks top artists by main artist and albums by name', () => {
    const plays = [
      play('a', at(1), { artist: 'Zed, Guest', albumName: 'Alpha' }),
      play('b', at(2), { artist: 'Zed & Friend', albumName: 'Alpha' }),
      play('c', at(3), { artist: 'Zed ft. Someone', albumName: 'Beta' }),
      play('d', at(4), { artist: 'Yan', albumName: 'Gamma', listenedMs: 20 * min }),
    ];
    const s = replaySummary(plays, 0, now);
    expect(s.topArtists.map((e) => [e.key, e.title, e.subtitle, e.plays])).toEqual([
      ['Zed', 'Zed', '', 3],
      ['Yan', 'Yan', '', 1],
    ]);
    // An artist is shown with its most recent song's cover.
    expect(s.topArtists[0]).toMatchObject({ videoId: 'c', thumbnail: 'https://img/c' });
    expect(s.topAlbums.map((e) => [e.key, e.title, e.subtitle, e.plays])).toEqual([
      ['Alpha', 'Alpha', 'Zed & Friend', 2],
      ['Gamma', 'Gamma', 'Yan', 1],
      ['Beta', 'Beta', 'Zed ft. Someone', 1],
    ]);
  });

  it(`stops each top list at ${TOP_LIMIT}`, () => {
    const plays = Array.from({ length: 40 }, (_, i) => play(`s${i}`, at(1) + i * min, { artist: `Artist ${i}`, albumName: `Album ${i}` }));
    const s = replaySummary(plays, 0, now);
    expect(s.topSongs).toHaveLength(TOP_LIMIT);
    expect(s.topArtists).toHaveLength(TOP_LIMIT);
    expect(s.topAlbums).toHaveLength(TOP_LIMIT);
    expect(s.songCount).toBe(40);
    expect(s.artistCount).toBe(40);
    expect(s.albumCount).toBe(40);
  });

  it('spreads time listened over the hours of the day and the days of the week, Monday first', () => {
    const plays = [
      play('a', at(1, 0, 30), { listenedMs: min }), // Monday, just after midnight
      play('b', at(3, 23, 59), { listenedMs: 2 * min }), // Wednesday
      play('c', at(7, 9), { listenedMs: 4 * min }), // Sunday
      play('d', at(8, 9, 45), { listenedMs: 8 * min }), // Monday
    ];
    const s = replaySummary(plays, 0, now);
    const hours = Array(24).fill(0);
    hours[0] = min;
    hours[23] = 2 * min;
    hours[9] = 12 * min;
    expect(s.byHour).toEqual(hours);
    expect(s.byWeekday).toEqual([9 * min, 0, 2 * min, 0, 0, 0, 4 * min]);
  });

  it('finds the active days and the biggest one', () => {
    const plays = [
      play('a', at(2, 8), { listenedMs: 5 * min }),
      play('b', at(2, 22), { listenedMs: 5 * min }),
      play('c', at(4, 12), { listenedMs: 7 * min }),
      play('d', at(9, 1), { listenedMs: min }),
    ];
    const s = replaySummary(plays, 0, now);
    expect(s.activeDays).toBe(3);
    expect(s.biggestDay).toEqual({ dayStart: new Date(2026, 5, 2).getTime(), listenedMs: 10 * min });
  });
});

describe('periodStart', () => {
  const today = new Date(2026, 11, 8, 15, 30).getTime();

  it('goes back 30 or 90 days', () => {
    expect(periodStart('30d', today)).toBe(today - 30 * day);
    expect(periodStart('90d', today)).toBe(today - 90 * day);
  });

  it('starts this year on 1 January, local time', () => {
    expect(periodStart('year', today)).toBe(new Date(2026, 0, 1).getTime());
  });

  it('takes every play for all time', () => {
    expect(replaySummary([play('a', 0)], periodStart('all', today), today).totalPlays).toBe(1);
  });
});
