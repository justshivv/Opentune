import { LYRIC_ORIGINS } from '../../../extension/lib/lyricHosts.ts';

/**
 * Which hosts the app reaches for lyrics, and which audio add-on hosts the listener let it
 * reach. The extension asks the browser for each host; here add-on hosts are asked about in a
 * dialog of the app's own and the answer kept. Pure apart from the store the caller hands in.
 */

/**
 * Lyric providers the desktop app may reach. The extension's list less the ones read by
 * scraping a website or a web player's private token (Musixmatch's and Genius's pages, Apple
 * Music's web player), which this app doesn't do.
 */
const LEFT_OUT = new Set(['https://apic.musixmatch.com', 'https://www.musixmatch.com', 'https://genius.com', 'https://music.apple.com', 'https://amp-api.music.apple.com']);

export const DESKTOP_LYRIC_ORIGINS: readonly string[] = LYRIC_ORIGINS.filter((origin) => !LEFT_OUT.has(origin));

export const isDesktopLyricOrigin = (origin: string) => DESKTOP_LYRIC_ORIGINS.includes(origin);

export interface GrantState {
  addons: string[];
}

export const NO_GRANTS: GrantState = { addons: [] };

/** [state] with [origins] added to [kind], without repeats, keeping the list bounded. */
export function withGranted(state: GrantState, kind: keyof GrantState, origins: readonly string[], max = 200): GrantState {
  const merged = [...new Set([...state[kind], ...origins])].slice(-max);
  return { ...state, [kind]: merged };
}

export function withRevoked(state: GrantState, kind: keyof GrantState, origin: string): GrantState {
  return { ...state, [kind]: state[kind].filter((o) => o !== origin) };
}
