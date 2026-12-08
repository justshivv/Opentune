import type { Outcome } from './session';
import { artistKey, type RecoSong } from './song';
import { numberOr, readStored, writeStored } from './storage';

/** One playlist: its weight as of [at], and its artists' weights as of the same time. */
export interface PlaylistEntry {
  weight: number;
  at: number;
  artists: Map<string, number>;
}

export const PLAYLIST_HALF_LIFE_MS = 30 * 24 * 60 * 60_000;
const MAX_LISTS = 60;
const MAX_ARTISTS = 40;
const KEY = 'playlists';

const decay = (ms: number) => 0.5 ** (Math.max(0, ms) / PLAYLIST_HALF_LIFE_MS);

let lists: Map<string, PlaylistEntry> | null = null;
function all(): Map<string, PlaylistEntry> {
  lists ??= decodePlaylists(readStored(KEY));
  return lists;
}

/**
 * Which playlists and albums the listener plays from, and which artists they
 * let play in each: a playlist they come back to says what they like as
 * plainly as the songs do. Kept in this browser (a few kilobytes), each listen
 * losing half its weight every PLAYLIST_HALF_LIFE_MS.
 *
 * [lift] is how much a song's artist belongs to the playlists the listener plays most.
 */
export const PlaylistListens = {
  /** Where [song] was queued from, as a key: a playlist or album by its id, anything else by its name. */
  keyOf(song: Pick<RecoSong, 'source'>): string | null {
    const id = song.source?.id?.trim();
    if (id) return `id:${id}`;
    const name = song.source?.title?.trim();
    return name ? `name:${name.toLowerCase()}` : null;
  },

  /**
   * A song from a playlist ended. A song let play adds to the playlist and its
   * artist there; a skip adds a little to the playlist (they did choose it) and
   * takes from the artist.
   */
  record(song: RecoSong, outcome: Outcome, now = Date.now()): void {
    if (song.tier !== 'context') return;
    const key = PlaylistListens.keyOf(song);
    const artist = artistKey(song.artist);
    if (!key || !artist) return;
    const map = all();
    const e = map.get(key) ?? { weight: 0, at: now, artists: new Map<string, number>() };
    map.set(key, e);
    const keep = decay(now - e.at);
    e.weight *= keep;
    for (const [a, w] of e.artists) e.artists.set(a, w * keep);
    e.at = now;
    const add = (a: number, w: number) => {
      e.weight += a;
      e.artists.set(artist, (e.artists.get(artist) ?? 0) + w);
    };
    if (outcome === 'through') add(1, 1);
    else if (outcome === 'partial') add(0.5, 0.4);
    else add(0.15, -0.5);
    if (e.artists.size > MAX_ARTISTS) {
      const lowest = [...e.artists].sort((x, y) => x[1] - y[1]).slice(0, e.artists.size - MAX_ARTISTS);
      for (const [a] of lowest) e.artists.delete(a);
    }
    if (map.size > MAX_LISTS) {
      let weakest: string | null = null;
      let least = Infinity;
      for (const [k, v] of map) {
        const w = v.weight * decay(now - v.at);
        if (w < least) {
          least = w;
          weakest = k;
        }
      }
      if (weakest != null) map.delete(weakest);
    }
    writeStored(KEY, encodePlaylists(map));
  },

  /**
   * 0..1: how much [artist] belongs to the playlists the listener plays most,
   * each playlist counting by how much it's played lately, the artist by its
   * share of what's let play there.
   */
  lift: (artist: string, now = Date.now()): number => liftIn(all(), artist, now),

  /** A copy for reading many songs at once. */
  snapshot(): Map<string, PlaylistEntry> {
    return new Map([...all()].map(([k, e]) => [k, { weight: e.weight, at: e.at, artists: new Map(e.artists) }]));
  },

  clear(): void {
    lists = new Map();
  },
};

export function liftIn(lists: ReadonlyMap<string, PlaylistEntry>, artist: string, now: number): number {
  const a = artistKey(artist);
  if (!a || !lists.size) return 0;
  const weights = new Map([...lists].map(([k, e]) => [k, e.weight * decay(now - e.at)]));
  const top = Math.max(...weights.values());
  if (!(top > 0)) return 0;
  let best = 0;
  for (const [key, e] of lists) {
    const share = e.artists.get(a);
    if (share == null || share <= 0) continue;
    const total = [...e.artists.values()].filter((w) => w > 0).reduce((s, w) => s + w, 0);
    if (total <= 0) continue;
    // An artist that is the whole of a playlist counts fully; one of many, a little.
    const within = Math.min((share / total) * 3, 1);
    best = Math.max(best, (weights.get(key)! / top) * within);
  }
  return Math.min(1, Math.max(0, best));
}

/** As saved: playlist key → [weight, at, {artist: weight}]. */
export function encodePlaylists(lists: ReadonlyMap<string, PlaylistEntry>): Record<string, [number, number, Record<string, number>]> {
  const out: Record<string, [number, number, Record<string, number>]> = {};
  for (const [k, e] of lists) out[k] = [e.weight, e.at, Object.fromEntries(e.artists)];
  return out;
}

export function decodePlaylists(saved: unknown): Map<string, PlaylistEntry> {
  const out = new Map<string, PlaylistEntry>();
  if (!saved || typeof saved !== 'object') return out;
  for (const [k, row] of Object.entries(saved as Record<string, unknown>)) {
    if (!Array.isArray(row)) continue;
    const weight = numberOr(row[0], null);
    const at = numberOr(row[1], null);
    if (weight == null || at == null) continue;
    const artists = new Map<string, number>();
    if (row[2] && typeof row[2] === 'object') {
      for (const [a, w] of Object.entries(row[2] as Record<string, unknown>)) {
        const n = numberOr(w, null);
        if (n != null) artists.set(a, n);
      }
    }
    out.set(k, { weight, at, artists });
  }
  return out;
}
