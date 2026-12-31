import type { TelegramAlbum, TelegramArtist, TelegramLibrary, TelegramSong } from '../bridge/protocol.ts';
import { contentTypeOf, extensionOf } from './formats.ts';
import { UNKNOWN_ARTIST } from './metadata.ts';
import { infoOf, SONG_PREFIX, type TgTrack } from './store.ts';

/**
 * Songs, albums and artists from the Telegram library (the phone app's TelegramLibraryView.kt):
 * an album is its title with its album artist (or the artist when there's none), in disc and
 * track order; an artist is everyone credited as album artist or artist.
 */

/** Where a song's saved cover is shown from; null when it has none. */
export type ArtUrl = (t: TgTrack) => string | null;

/** The desktop app's: covers served by its own neptune-tg: scheme (web/desktop/src/main/telegram/stream.ts). */
export const artUrlOf: ArtUrl = (t) => (t.thumbArt ? `neptune-tg://art/${encodeURIComponent(t.uniqueId)}` : null);

export function songOf(t: TgTrack, artUrl: ArtUrl = artUrlOf): TelegramSong {
  const info = infoOf(t);
  return {
    id: SONG_PREFIX + t.uniqueId,
    title: info.title ?? t.fileName,
    artist: info.artist ?? UNKNOWN_ARTIST,
    album: info.album ?? null,
    durationSec: info.durationMs > 0 ? Math.round(info.durationMs / 1000) : null,
    artworkUrl: artUrl(t),
    addedAt: t.addedAt,
    trackNumber: info.trackNumber ?? null,
    mimeType: contentTypeOf(t.fileName, t.mimeType),
    format: (extensionOf(t.fileName) || contentTypeOf(t.fileName, t.mimeType).replace(/^audio\/(x-)?/, '')).toUpperCase(),
  };
}

const lower = (s: string | null | undefined) => (s ?? '').trim().toLowerCase();
const albumArtistOf = (t: TgTrack): string => {
  const info = infoOf(t);
  return info.albumArtist?.trim() || info.artist || UNKNOWN_ARTIST;
};
const artistKey = (name: string) => lower(name);
const albumKey = (t: TgTrack) => `${artistKey(albumArtistOf(t))}\u0001${lower(infoOf(t).album)}`;
const byText = (a: string, b: string) => a.localeCompare(b, undefined, { sensitivity: 'base' });

/** Every song, newest posted first. */
export function songs(tracks: readonly TgTrack[], artUrl: ArtUrl = artUrlOf): TelegramSong[] {
  return [...tracks].sort((a, b) => b.addedAt - a.addedAt).map((t) => songOf(t, artUrl));
}

export function albums(tracks: readonly TgTrack[], artUrl: ArtUrl = artUrlOf): TelegramAlbum[] {
  const groups = new Map<string, TgTrack[]>();
  for (const t of tracks) {
    if (!infoOf(t).album?.trim()) continue;
    const key = albumKey(t);
    groups.set(key, [...(groups.get(key) ?? []), t]);
  }
  return [...groups.entries()]
    .map(([key, list]): TelegramAlbum => {
      const sorted = [...list].sort((a, b) => {
        const x = infoOf(a);
        const y = infoOf(b);
        return (x.discNumber ?? 1) - (y.discNumber ?? 1) || (x.trackNumber ?? Infinity) - (y.trackNumber ?? Infinity) || byText(x.title ?? '', y.title ?? '');
      });
      const first = sorted[0]!;
      return {
        id: key,
        title: infoOf(first).album ?? '',
        artist: albumArtistOf(first),
        year: sorted.map((t) => infoOf(t).year).find((y) => y != null) ?? null,
        artworkUrl: sorted.map(artUrl).find((u) => u !== null) ?? null,
        songIds: sorted.map((t) => SONG_PREFIX + t.uniqueId),
      };
    })
    .sort((a, b) => byText(a.title, b.title));
}

export function artists(tracks: readonly TgTrack[], albumList: readonly TelegramAlbum[] = albums(tracks), artUrl: ArtUrl = artUrlOf): TelegramArtist[] {
  const groups = new Map<string, TgTrack[]>();
  for (const t of tracks) {
    const key = artistKey(albumArtistOf(t));
    groups.set(key, [...(groups.get(key) ?? []), t]);
  }
  return [...groups.entries()]
    .map(([key, list]): TelegramArtist => {
      // The spelling most of their songs use.
      const counts = new Map<string, number>();
      for (const t of list) counts.set(albumArtistOf(t), (counts.get(albumArtistOf(t)) ?? 0) + 1);
      const name = [...counts.entries()].sort((a, b) => b[1] - a[1])[0]![0];
      const theirs = albumList.filter((a) => artistKey(a.artist) === key);
      return {
        id: key,
        name,
        artworkUrl: theirs.map((a) => a.artworkUrl).find((u) => u !== null) ?? list.map(artUrl).find((u) => u !== null) ?? null,
        albumIds: theirs.map((a) => a.id),
        songIds: [...list].sort((a, b) => byText(infoOf(a).title ?? '', infoOf(b).title ?? '')).map((t) => SONG_PREFIX + t.uniqueId),
      };
    })
    .sort((a, b) => byText(a.name, b.name));
}

export function libraryOf(tracks: readonly TgTrack[], revision: number, artUrl: ArtUrl = artUrlOf): TelegramLibrary {
  const albumList = albums(tracks, artUrl);
  return { songs: songs(tracks, artUrl), albums: albumList, artists: artists(tracks, albumList, artUrl), revision };
}
