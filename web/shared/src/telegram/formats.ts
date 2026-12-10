import type { TgMedia } from './types.ts';

/**
 * Which files in a chat are music, and which of those the desktop app can play (the phone
 * app's TelegramFormats.kt, for Chromium's decoders rather than Android's).
 *
 * Music is a message sent as audio, or a document whose MIME type is audio or whose name ends
 * in an audio extension. Playable is what Electron's Chromium plays from a URL: MP3, FLAC, AAC
 * in M4A/MP4, Ogg Vorbis and Opus, WAV and WebM audio. ALAC, AC-3, E-AC-3, AMR and Matroska,
 * which the phone plays with its own extractors and decoders, are counted as skipped here, as
 * are WavPack, Monkey's Audio, WMA, DSD, AIFF and the like.
 */

export type Verdict = 'playable' | 'unsupported' | 'not-audio';

const PLAYABLE = new Set(['mp3', 'flac', 'm4a', 'm4b', 'mp4', 'aac', 'ogg', 'oga', 'opus', 'wav', 'webm', 'weba']);
/** Extensions that are video when their MIME type doesn't say audio. */
const VIDEO_TOO = new Set(['mp4', 'webm', 'mka']);
const UNSUPPORTED = new Set(['alac', 'mka', 'amr', 'ac3', 'eac3', 'ec3', 'wv', 'ape', 'wma', 'dsf', 'dff', 'aif', 'aiff', 'aifc', 'tta', 'mpc', 'dts', 'tak', 'ra', 'shn', 'mid', 'midi']);
/** Audio MIME types that are lists of songs or cue sheets, not songs. */
const NOT_SONGS = new Set(['audio/x-mpegurl', 'audio/mpegurl', 'audio/x-scpls', 'audio/x-cue']);
const PLAYLIST_EXTENSIONS = new Set(['m3u', 'm3u8', 'pls', 'cue']);
const PLAYABLE_MIME =
  /^audio\/(mpeg|mp3|mpeg3|x-mp3|flac|x-flac|mp4|m4a|x-m4a|aac|x-aac|aacp|ogg|x-ogg|vorbis|opus|wav|x-wav|wave|vnd\.wave|webm)$/;

export function extensionOf(fileName: string): string {
  const dot = fileName.lastIndexOf('.');
  return dot < 0 ? '' : fileName.slice(dot + 1).toLowerCase();
}

export function judge(fileName: string, mimeType: string, isAudio: boolean): Verdict {
  const mime = (mimeType.toLowerCase().split(';')[0] ?? '').trim();
  const ext = extensionOf(fileName);
  if (NOT_SONGS.has(mime) || PLAYLIST_EXTENSIONS.has(ext)) return 'not-audio';
  const audioMime = mime.startsWith('audio/');
  const known = PLAYABLE.has(ext) || UNSUPPORTED.has(ext);
  if (!isAudio && !audioMime && !known) return 'not-audio';
  if (!isAudio && !audioMime && VIDEO_TOO.has(ext)) return 'not-audio';
  if (UNSUPPORTED.has(ext)) return 'unsupported';
  if (PLAYABLE.has(ext)) return 'playable';
  if (PLAYABLE_MIME.test(mime)) return 'playable';
  // Telegram's own audio type with no telling name: it's almost always MP3 or M4A.
  if (isAudio && (mime === '' || mime === 'application/octet-stream')) return 'playable';
  return 'unsupported';
}

export const judgeMedia = (media: TgMedia): Verdict => judge(media.fileName, media.mimeType, media.isAudio);

const MIME_BY_EXTENSION: Record<string, string> = {
  mp3: 'audio/mpeg',
  flac: 'audio/flac',
  m4a: 'audio/mp4',
  m4b: 'audio/mp4',
  mp4: 'audio/mp4',
  aac: 'audio/aac',
  ogg: 'audio/ogg',
  oga: 'audio/ogg',
  opus: 'audio/ogg',
  wav: 'audio/wav',
  webm: 'audio/webm',
  weba: 'audio/webm',
};

/** The Content-Type a song is served with: by its extension, else its own audio MIME type, else MP3. */
export function contentTypeOf(fileName: string, mimeType: string): string {
  const byExtension = MIME_BY_EXTENSION[extensionOf(fileName)];
  if (byExtension) return byExtension;
  const mime = (mimeType.toLowerCase().split(';')[0] ?? '').trim();
  return /^audio\/[a-z0-9.+-]+$/.test(mime) ? mime : 'audio/mpeg';
}
