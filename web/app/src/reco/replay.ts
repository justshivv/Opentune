import type { CountedPlay } from '@/connect/playsSync';
import { mainArtist } from './song';

/** How many entries each top list keeps. */
export const TOP_LIMIT = 25;

const DAY_MS = 86_400_000;

/** A song, artist or album in Replay's top lists. */
export interface TopEntry {
  key: string;
  title: string;
  subtitle: string;
  thumbnail: string | null;
  plays: number;
  listenedMs: number;
  /** The song's own id; for an artist or an album, its most recently played song's. */
  videoId: string;
}

/** What Replay shows for a period (History.replay / ReplaySummary on the phone). */
export interface ReplaySummary {
  totalPlays: number;
  listenedMs: number;
  /** How many different songs, artists and albums were played; the top lists stop at [TOP_LIMIT]. */
  songCount: number;
  artistCount: number;
  /** Among the plays that name an album. */
  albumCount: number;
  topSongs: TopEntry[];
  topArtists: TopEntry[];
  topAlbums: TopEntry[];
  /** Time listened in each hour of the day, midnight first, in local time. */
  byHour: number[];
  /** Time listened on each day of the week, Monday first. */
  byWeekday: number[];
  /** Days with any listening. */
  activeDays: number;
  /** The day with the most listening: its local midnight and how long it was. */
  biggestDay: { dayStart: number; listenedMs: number } | null;
  /** How many of the plays came from the person's other devices. */
  fromOtherDevices: number;
}

/** Local midnight of the day [at] falls on. */
const dayStart = (at: number): number => {
  const d = new Date(at);
  return new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime();
};

interface Group {
  plays: number;
  listenedMs: number;
  /** The most recent play in the group, which the entry is shown with. */
  newest: CountedPlay;
  /** The most recent play with a cover, in case the newest has none. */
  cover: string | null;
  coverAt: number;
}

function top(window: readonly CountedPlay[], keyOf: (p: CountedPlay) => string, show: (p: CountedPlay, key: string) => { title: string; subtitle: string }): TopEntry[] {
  const groups = new Map<string, Group>();
  for (const p of window) {
    const key = keyOf(p);
    if (!key.trim()) continue;
    const g = groups.get(key);
    if (!g) {
      groups.set(key, { plays: 1, listenedMs: p.listenedMs, newest: p, cover: p.thumbnail || null, coverAt: p.thumbnail ? p.playedAt : -Infinity });
      continue;
    }
    g.plays += 1;
    g.listenedMs += p.listenedMs;
    if (p.playedAt > g.newest.playedAt) g.newest = p;
    if (p.thumbnail && p.playedAt > g.coverAt) {
      g.cover = p.thumbnail;
      g.coverAt = p.playedAt;
    }
  }
  return [...groups]
    .map(([key, g]) => ({ key, ...show(g.newest, key), thumbnail: g.cover, plays: g.plays, listenedMs: g.listenedMs, videoId: g.newest.videoId }))
    .sort((a, b) => b.plays - a.plays || b.listenedMs - a.listenedMs)
    .slice(0, TOP_LIMIT);
}

/**
 * The listening since [sinceMs] (and up to [now]), summed up for Replay, as History.replay
 * does on the phone. [plays] are this browser's and the other devices' (countedPlays). A play
 * kept before titles were has none: it counts in the totals and for its artist, but isn't
 * listed among the top songs.
 */
export function replaySummary(plays: readonly CountedPlay[], sinceMs: number, now: number = Date.now()): ReplaySummary {
  const window = plays.filter((p) => p.playedAt >= sinceMs && p.playedAt <= now);
  const byHour: number[] = Array.from({ length: 24 }, () => 0);
  const byWeekday: number[] = Array.from({ length: 7 }, () => 0);
  const byDay = new Map<number, number>();
  const songs = new Set<string>();
  const artists = new Set<string>();
  const albums = new Set<string>();
  let listenedMs = 0;
  let fromOtherDevices = 0;
  for (const p of window) {
    listenedMs += p.listenedMs;
    if (p.device != null) fromOtherDevices += 1;
    songs.add(p.videoId);
    const artist = mainArtist(p.artist);
    if (artist) artists.add(artist);
    if (p.albumName?.trim()) albums.add(p.albumName);
    const at = new Date(p.playedAt);
    byHour[at.getHours()]! += p.listenedMs;
    // getDay counts Sunday as 0; Monday first here.
    byWeekday[(at.getDay() + 6) % 7]! += p.listenedMs;
    const day = dayStart(p.playedAt);
    byDay.set(day, (byDay.get(day) ?? 0) + p.listenedMs);
  }
  let biggestDay: ReplaySummary['biggestDay'] = null;
  for (const [day, ms] of byDay) if (!biggestDay || ms > biggestDay.listenedMs) biggestDay = { dayStart: day, listenedMs: ms };

  return {
    totalPlays: window.length,
    listenedMs,
    songCount: songs.size,
    artistCount: artists.size,
    albumCount: albums.size,
    topSongs: top(window, (p) => (p.title.trim() ? p.videoId : ''), (p) => ({ title: p.title, subtitle: p.artist })),
    topArtists: top(window, (p) => mainArtist(p.artist), (_, key) => ({ title: key, subtitle: '' })),
    // Each album is shown with its most recent song's artist and cover.
    topAlbums: top(window, (p) => p.albumName ?? '', (p, key) => ({ title: key, subtitle: p.artist })),
    byHour,
    byWeekday,
    activeDays: byDay.size,
    biggestDay,
    fromOtherDevices,
  };
}

/** The periods Replay can show. */
export type ReplayPeriod = '30d' | '90d' | 'year' | 'all';

/** Where [period] starts, as of [now]: 30 or 90 days back, 1 January local time, or the beginning. */
export function periodStart(period: ReplayPeriod, now: number = Date.now()): number {
  switch (period) {
    case '30d':
      return now - 30 * DAY_MS;
    case '90d':
      return now - 90 * DAY_MS;
    case 'year':
      return new Date(new Date(now).getFullYear(), 0, 1).getTime();
    case 'all':
      return -Infinity;
  }
}
