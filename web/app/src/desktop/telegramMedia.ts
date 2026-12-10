import type { TelegramSong } from '@opentune/shared/bridge';
import { browserTelegramMedia } from '@/telegram/host';
import { isDesktop } from './desktop';

/**
 * Songs from the listener's Telegram chats. In the desktop app the main process serves each file
 * over its own neptune-tg: scheme (web/desktop/src/main/telegram/stream.ts), answering Range
 * requests while the file downloads. In the browser the web player's own Telegram fetches the
 * whole file (web/app/src/telegram), then hands it over as an object URL, so seeking works on a
 * file the browser has whole. Either way the player loads it like any other single audio file.
 * No React here: the player engine reads it.
 */

export const TELEGRAM_PREFIX = 'tg:';

export const isTelegramSong = (videoId: string): boolean => videoId.startsWith(TELEGRAM_PREFIX);

const known = new Map<string, { mime: string; format: string }>();

/** Kept from the library as it loads, so the player knows each file's type. */
export function rememberTelegramSongs(songs: readonly TelegramSong[]): void {
  for (const song of songs) known.set(song.id, { mime: song.mimeType, format: song.format });
}

/**
 * Where the player loads [videoId] from, and as what. A song not seen yet plays as MP3: the
 * browser reads the real type from the file. In the browser this waits for the download
 * (its progress is in useTelegramFetch, @/telegram/host).
 */
export async function telegramMedia(videoId: string, signal?: AbortSignal): Promise<{ url: string; mime: string; format: string }> {
  const unique = videoId.slice(TELEGRAM_PREFIX.length);
  const info = known.get(videoId);
  const format = info?.format ?? 'Audio';
  if (isDesktop) return { url: `neptune-tg://media/${encodeURIComponent(unique)}`, mime: info?.mime ?? 'audio/mpeg', format };
  const media = await browserTelegramMedia(videoId, unique, signal);
  return { url: media.url, mime: info?.mime ?? (media.mime || 'audio/mpeg'), format };
}
