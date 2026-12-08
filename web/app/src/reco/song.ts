import type { Track } from '@/data/music/types';
import type { QueueEntry, QueueSource, QueueTier } from '@/playback/queue/timeline';

/**
 * A song as the recommendation engine sees it: what it is, who it's by, which
 * album, which part of the queue it sits in and where it was queued from.
 * The port of the phone's on-device engine (core/…/data/reco and
 * playback/QueueEngine.kt) works on these, so it stays free of the player.
 */
export interface RecoSong {
  videoId: string;
  title: string;
  /** The credit line, "A, B & C". */
  artist: string;
  /** The album's id, or its name; null when it has none. */
  album: string | null;
  durationSec: number | null;
  tier: QueueTier;
  /** A music video rather than the catalogue cut. */
  isVideo: boolean;
  /** Where it was queued from (see PlaylistListens.keyOf). */
  source: QueueSource | null;
}

export function songOfTrack(track: Track, tier: QueueTier = 'context', source: QueueSource | null = null, isVideo = false): RecoSong {
  return {
    videoId: track.videoId,
    title: track.title,
    artist: track.artists.map((a) => a.name).join(', '),
    album: track.album?.id || track.album?.name.toLowerCase() || null,
    durationSec: track.durationSec,
    tier,
    isVideo,
    source,
  };
}

export const songOfEntry = (entry: QueueEntry): RecoSong => songOfTrack(entry.track, entry.tier, entry.source);

/** The artist a credit line leads with (Hidden.kt mainArtist). */
export function mainArtist(line: string): string {
  const cut = (s: string, sep: string) => {
    const i = s.indexOf(sep);
    return i < 0 ? s : s.slice(0, i);
  };
  return [',', ' & ', ' feat', ' ft.', ' x '].reduce(cut, line).trim();
}

/** Case, spacing and a leading "The" don't make a different artist. */
export function normalizeArtist(name: string): string {
  const n = name.trim().toLowerCase().replace(/\s+/g, ' ');
  return n.startsWith('the ') ? n.slice(4) : n;
}

/** One artist, however the credit line is written: the key every signal is kept under. */
export const artistKey = (artist: string): string => normalizeArtist(mainArtist(artist));

/** The artist key, or the song's own id when it's credited to nobody, so those aren't all one artist. */
export const artistOf = (song: RecoSong): string => artistKey(song.artist) || `#${song.videoId}`;

export const albumOf = (song: RecoSong): string | null => (song.album?.trim() ? song.album : null);

const DRESSING = /\s*[([【]([^)\]】]*)[)\]】]/g;
const DASH = /\s+[-–—|]\s+/;
const VERSION =
  /\b(live|remix|mix|edit|cover|acoustic|unplugged|slowed|reverb|sped\s*up|speed\s*up|nightcore|lofi|lo-fi|karaoke|instrumental|8d|bass\s*boosted|mashup|reprise|demo|version|rendition|tribute|piano|orchestral)\b/i;

/**
 * Whether the title says it's a version of a song (live, slowed, a cover...): a
 * version word in brackets or after a dash, not one that's part of the name
 * (SongIdentity.isVersion).
 */
export function isVersion(song: Pick<RecoSong, 'title'>): boolean {
  const asides = [...song.title.matchAll(DRESSING)].map((m) => m[1] ?? '');
  const dashed = song.title.split(DASH).slice(1);
  return [...asides, ...dashed].some((a) => VERSION.test(a));
}
