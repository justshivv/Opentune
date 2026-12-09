import type { TelegramSong } from '@opentune/shared/bridge';

/**
 * Songs from the listener's Telegram chats, in the desktop app only. The main process serves each
 * file over its own neptune-tg: scheme (web/desktop/src/main/telegram/stream.ts), answering Range
 * requests while the file downloads, so the player loads it like any other single audio file.
 * No React here: the player engine reads it.
 */

export const TELEGRAM_PREFIX = 'tg:';

export const isTelegramSong = (videoId: string): boolean => videoId.startsWith(TELEGRAM_PREFIX);

const known = new Map<string, { mime: string; format: string }>();

/** Kept from the library as it loads, so the player knows each file's type. */
export function rememberTelegramSongs(songs: readonly TelegramSong[]): void {
  for (const song of songs) known.set(song.id, { mime: song.mimeType, format: song.format });
}

/** Where the player loads [videoId] from, and as what. A song not seen yet plays as MP3: Chromium reads the real type from the file. */
export function telegramMedia(videoId: string): { url: string; mime: string; format: string } {
  const unique = videoId.slice(TELEGRAM_PREFIX.length);
  const info = known.get(videoId);
  return {
    url: `neptune-tg://media/${encodeURIComponent(unique)}`,
    mime: info?.mime ?? 'audio/mpeg',
    format: info?.format ?? 'Audio',
  };
}
