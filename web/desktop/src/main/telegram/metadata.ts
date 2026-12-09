import type { TgMedia } from './types.ts';

/** What one source says about a song. Blank text counts as nothing said. */
export interface TrackInfo {
  title?: string | null;
  artist?: string | null;
  album?: string | null;
  albumArtist?: string | null;
  trackNumber?: number | null;
  discNumber?: number | null;
  year?: number | null;
  genre?: string | null;
  durationMs?: number;
}

/**
 * How a Telegram song is named (the phone app's TelegramMetadata.kt). What Telegram says comes
 * first (the performer, title and length a music message carries); the file's own tags fill in
 * what it doesn't say; a file with neither is named after its file ("01 - Artist - Title.flac").
 */
export const UNKNOWN_ARTIST = 'Unknown artist';

const clean = (s: string | null | undefined): string | null => {
  const t = s?.trim();
  return t && t !== '<unknown>' ? t : null;
};

export function fromTelegram(media: TgMedia): TrackInfo {
  return { title: clean(media.title), artist: clean(media.performer), durationMs: Math.max(0, media.durationSeconds) * 1000 };
}

const LEADING_NUMBER = /^\s*(\d{1,3})(?:\s*[-._)]\s*|\s+)(?=\S)/;

/** "01 - Artist - Title.flac", "Artist - Title.mp3", "03. Title.m4a". */
export function fromFileName(fileName: string): TrackInfo {
  const dot = fileName.lastIndexOf('.');
  let base = (dot > 0 ? fileName.slice(0, dot) : fileName).replaceAll('_', ' ').trim();
  if (!base) return {};
  let number: number | null = null;
  const lead = LEADING_NUMBER.exec(base);
  if (lead) {
    const rest = base.slice(lead[0].length);
    if (rest.trim()) {
      number = Number(lead[1]);
      base = rest.trim();
    }
  }
  const parts = base
    .split(/ - | – | — /)
    .map((p) => p.trim())
    .filter(Boolean);
  if (parts.length >= 2) return { title: parts.slice(1).join(' - '), artist: parts[0]!, trackNumber: number };
  return { title: base, trackNumber: number };
}

/** The name a song shows with, from Telegram's word, its tags, and its file name, in that order. */
export function merge(telegram: TrackInfo, tags: TrackInfo | null, fileName: string): Required<TrackInfo> {
  const named = fromFileName(fileName);
  const positive = (n: number | null | undefined) => (n && n > 0 ? n : null);
  return {
    title: clean(telegram.title) ?? clean(tags?.title) ?? named.title ?? (fileName.trim() || 'Untitled'),
    artist: clean(telegram.artist) ?? clean(tags?.artist) ?? clean(tags?.albumArtist) ?? named.artist ?? UNKNOWN_ARTIST,
    album: clean(tags?.album),
    albumArtist: clean(tags?.albumArtist),
    trackNumber: positive(tags?.trackNumber) ?? named.trackNumber ?? null,
    discNumber: positive(tags?.discNumber),
    year: tags?.year && tags.year >= 1000 && tags.year <= 9999 ? tags.year : null,
    genre: clean(tags?.genre),
    durationMs: positive(telegram.durationMs) ?? positive(tags?.durationMs) ?? 0,
  };
}
