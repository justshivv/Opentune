import { debounced, numberOr, readStored, writeStored } from './storage';

/** One listen: a song, when it started and how long it was heard. */
export interface PlayRecord {
  videoId: string;
  artist: string;
  durationSec: number | null;
  playedAt: number;
  /** How long it was heard; 0 when not known. */
  listenedMs: number;
  /** What Replay shows of it; missing on listens kept before these were. */
  title?: string;
  albumName?: string | null;
  thumbnail?: string | null;
}

/**
 * The listening history the engine learns from, kept in this browser. The
 * phone has its own history database; the web only has the account's
 * YouTube Music history, which says nothing of skips, so every listen the web
 * player finishes is kept here, newest first, the oldest dropped past MAX.
 */
const MAX_RECORDS = 3_000;
const LOG_KEY = 'listens';
const LIKED_KEY = 'liked';
const MAX_LIKED = 5_000;

/** A saved row: [videoId, artist, durationSec, playedAt, listenedMs, title?, albumName?, thumbnail?]. */
type Row = [string, string, number | null, number, number, string?, (string | null)?, (string | null)?];

const textOr = (x: unknown): string | null => (typeof x === 'string' && x ? x : null);

export function decodeRecords(saved: unknown): PlayRecord[] {
  if (!Array.isArray(saved)) return [];
  const out: PlayRecord[] = [];
  for (const row of saved as unknown[]) {
    if (!Array.isArray(row) || typeof row[0] !== 'string' || typeof row[1] !== 'string') continue;
    const playedAt = numberOr(row[3], null);
    if (playedAt == null) continue;
    const record: PlayRecord = { videoId: row[0], artist: row[1], durationSec: numberOr(row[2], null), playedAt, listenedMs: Math.max(0, numberOr(row[4], 0)) };
    const title = textOr(row[5]);
    if (title) Object.assign(record, { title, albumName: textOr(row[6]), thumbnail: textOr(row[7]) });
    out.push(record);
  }
  return out.sort((a, b) => b.playedAt - a.playedAt).slice(0, MAX_RECORDS);
}

export const encodeRecords = (records: readonly PlayRecord[]): Row[] =>
  records.map((r) => {
    const row: Row = [r.videoId, r.artist, r.durationSec, r.playedAt, Math.round(r.listenedMs)];
    if (r.title) row.push(r.title, r.albumName ?? null, r.thumbnail ?? null);
    return row;
  });

const added = new Set<(record: PlayRecord) => void>();

let records: PlayRecord[] | null = null;
/**
 * Writes the log with what other tabs wrote meanwhile taken in: each holds the whole of it, and
 * one that closed later wiped out what the others had heard.
 */
function writeRecords(): void {
  const mine = ListenLog.records();
  const key = (r: PlayRecord) => `${r.playedAt}|${r.videoId}`;
  const known = new Set(mine.map(key));
  const others = decodeRecords(readStored(LOG_KEY)).filter((r) => !known.has(key(r)));
  if (others.length) records = [...mine, ...others].sort((a, b) => b.playedAt - a.playedAt).slice(0, MAX_RECORDS);
  writeStored(LOG_KEY, encodeRecords(ListenLog.records()));
}
const saveRecords = debounced(writeRecords, 1_000);

export const ListenLog = {
  /** Every listen kept, newest first. The same array until a listen is added, so what's built from it can be reused. */
  records(): PlayRecord[] {
    records ??= decodeRecords(readStored(LOG_KEY));
    return records;
  },

  add(record: PlayRecord): void {
    records = [record, ...ListenLog.records()].slice(0, MAX_RECORDS);
    // A liked song's artist may be known now.
    likedView = null;
    saveRecords();
    for (const listener of added) listener(record);
  },

  /** Writes the log now rather than a moment later: the app is closing. */
  flush(): void {
    if (records) writeRecords();
  },

  /** Hears each listen added; returns how to stop. */
  onAdd(listener: (record: PlayRecord) => void): () => void {
    added.add(listener);
    return () => added.delete(listener);
  },

  clear(): void {
    records = [];
    writeStored(LOG_KEY, []);
  },
};

// ---- Liked songs ---------------------------------------------------------------------

/**
 * The songs the listener likes, as far as this browser has seen: liked or
 * unliked here, or listed in Liked Music when that page was loaded. The
 * account's likes are read song by song on the web, so this fills in as they
 * listen; artist is '' where it wasn't known when the like was seen.
 */
let liked: Map<string, string> | null = null;
let likedView: { ids: Set<string>; artists: string[] } | null = null;

function likedMap(): Map<string, string> {
  if (!liked) {
    liked = new Map();
    const saved = readStored(LIKED_KEY);
    if (saved && typeof saved === 'object') {
      for (const [id, artist] of Object.entries(saved as Record<string, unknown>)) if (typeof artist === 'string') liked.set(id, artist);
    }
  }
  return liked;
}

/** Changes not written yet; null is a like taken back. Written onto what's stored, which another tab may have added to. */
const likedChanges = new Map<string, string | null>();
const saveLiked = debounced(() => {
  const mine = likedMap();
  liked = null;
  const all = readStored(LIKED_KEY) ? likedMap() : mine;
  liked = all;
  for (const [id, artist] of likedChanges) {
    all.delete(id);
    if (artist !== null) all.set(id, artist);
  }
  while (all.size > MAX_LIKED) all.delete(all.keys().next().value!);
  likedChanges.clear();
  likedView = null;
  writeStored(LIKED_KEY, Object.fromEntries(all));
}, 1_000);

export const LikedSongs = {
  /** [videoId] is liked (or not any more). [artist] when known; one known before is kept. */
  note(videoId: string, isLiked: boolean, artist?: string | null): void {
    const map = likedMap();
    const before = map.get(videoId);
    if (!isLiked) {
      if (before === undefined) return;
      map.delete(videoId);
      likedChanges.set(videoId, null);
    } else {
      const next = artist || before || '';
      if (before === next) return;
      map.set(videoId, next);
      likedChanges.set(videoId, next);
      while (map.size > MAX_LIKED) map.delete(map.keys().next().value!);
    }
    likedView = null;
    saveLiked();
  },

  /**
   * The liked songs' ids, and their artists, one entry a song: those whose
   * artist wasn't known are looked up in the listen log. The same object until
   * a like changes.
   */
  current(log: readonly PlayRecord[] = ListenLog.records()): { ids: Set<string>; artists: string[] } {
    if (likedView) return likedView;
    const map = likedMap();
    const artistById = new Map<string, string>();
    for (const r of log) if (map.get(r.videoId) === '' && !artistById.has(r.videoId)) artistById.set(r.videoId, r.artist);
    const artists: string[] = [];
    for (const [id, artist] of map) {
      const a = artist || artistById.get(id);
      if (a) artists.push(a);
    }
    likedView = { ids: new Set(map.keys()), artists };
    return likedView;
  },

  clear(): void {
    liked = new Map();
    likedChanges.clear();
    likedView = null;
  },
};
