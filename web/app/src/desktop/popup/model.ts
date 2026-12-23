/**
 * What the main window sends the tray mini player, and what the mini player sends back
 * (useTrayPopupFeed.ts on the main window's side, PopupApp.tsx on the popup's). Plain data only:
 * it crosses between the two windows over the desktop app's IPC.
 */

export interface PopupSong {
  videoId: string;
  title: string;
  artist: string;
  artworkUrl: string | null;
  durationSec: number;
}

export interface PopupQueueItem {
  /** The entry's place in the player's whole queue (what jump, move and remove name). */
  index: number;
  entryId: string;
  title: string;
  artist: string;
  artworkUrl: string | null;
  durationSec: number;
}

export interface PopupLyricWord {
  startMs: number;
  endMs: number;
  text: string;
}

export interface PopupLyricLine {
  timeMs: number;
  text: string;
  /** Only where the provider timed words; joined with spaces for display. */
  words: PopupLyricWord[];
}

export type PopupMode = 'off' | 'all' | 'one' | 'shuffle';

export interface PopupState {
  song: PopupSong | null;
  /** "Playing from …": the album or playlist, AutoPlay, Your queue; null when nothing says. */
  from: string | null;
  /** The other device playing, while this player controls it (Connect); its queue and volume aren't shown. */
  remote: string | null;
  playing: boolean;
  /** The position when it was read, and when (Date.now()), so the popup can carry it forward. */
  positionSec: number;
  at: number;
  volume: number;
  muted: boolean;
  mode: PopupMode;
  autoplay: boolean;
  quality: { text: string; lossless: boolean } | null;
  /** Null while it isn't known (signed out, or YouTube hasn't answered). */
  liked: boolean | null;
  upNext: PopupQueueItem[];
  lyrics: { synced: boolean; lines: PopupLyricLine[] } | null;
  lyricsLoading: boolean;
}

export type PopupCommand =
  | { kind: 'toggle' }
  | { kind: 'next' }
  | { kind: 'previous' }
  | { kind: 'seek'; sec: number }
  | { kind: 'seekBy'; sec: number }
  | { kind: 'mode' }
  | { kind: 'like' }
  | { kind: 'volume'; value: number }
  | { kind: 'mute' }
  | { kind: 'jump'; index: number }
  | { kind: 'remove'; index: number }
  | { kind: 'move'; from: number; to: number }
  | { kind: 'playNext'; index: number }
  | { kind: 'autoplay'; on: boolean }
  | { kind: 'showLyrics' };

/** The mode button's next step: repeat all → repeat one → shuffle → repeat all; from off, repeat all. */
export function nextMode(mode: PopupMode): PopupMode {
  return mode === 'all' ? 'one' : mode === 'one' ? 'shuffle' : 'all';
}

/** How many presses of repeat (off → all → one → off) take [from] to [to]. */
export function stepsTo(from: 'off' | 'all' | 'one', to: PopupMode): number {
  const order = ['off', 'all', 'one'];
  return to === 'shuffle' ? 0 : (order.indexOf(to) - order.indexOf(from) + 3) % 3;
}

/** The mode the button shows for the player's repeat and shuffle. */
export function modeOf(repeat: 'off' | 'all' | 'one', shuffle: boolean): PopupMode {
  return shuffle ? 'shuffle' : repeat;
}

/** The line being sung at [ms], or -1 before the first. */
export function activeLine(lines: readonly PopupLyricLine[], ms: number): number {
  let lo = 0;
  let hi = lines.length - 1;
  let found = -1;
  while (lo <= hi) {
    const mid = (lo + hi) >> 1;
    if (lines[mid]!.timeMs <= ms) {
      found = mid;
      lo = mid + 1;
    } else hi = mid - 1;
  }
  return found;
}

/** How far a word sung from [startMs] to [endMs] has filled at [ms], 0 to 1. */
export function wordFill(ms: number, startMs: number, endMs: number): number {
  if (ms >= endMs) return 1;
  if (ms <= startMs) return 0;
  return (ms - startMs) / Math.max(1, endMs - startMs);
}

/** "3:07", or "1:02:03" past an hour. */
export function clock(sec: number): string {
  const s = Math.max(0, Math.floor(sec));
  const h = Math.floor(s / 3600);
  const m = Math.floor((s % 3600) / 60);
  const r = String(s % 60).padStart(2, '0');
  return h ? `${h}:${String(m).padStart(2, '0')}:${r}` : `${m}:${r}`;
}

export function isPopupCommand(value: unknown): value is PopupCommand {
  return !!value && typeof value === 'object' && typeof (value as { kind?: unknown }).kind === 'string';
}
