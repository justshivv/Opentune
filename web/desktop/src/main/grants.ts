import { LYRIC_ORIGINS } from '../../../extension/lib/lyricHosts.ts';

/**
 * Which hosts the app reaches for lyrics, and which audio add-on hosts the listener let it
 * reach. The extension asks the browser for each host; here add-on hosts are asked about in a
 * dialog of the app's own and the answer kept. Pure apart from the store the caller hands in.
 */

/**
 * Lyric providers the desktop app may reach: all of the extension's (lyricHosts.ts), Apple
 * Music's pages for artist art and animated covers among them. The extension asks the
 * browser for each; here they are reached without asking, as the phone app reaches them.
 */
export const DESKTOP_LYRIC_ORIGINS: readonly string[] = LYRIC_ORIGINS;

export const isDesktopLyricOrigin = (origin: string) => DESKTOP_LYRIC_ORIGINS.includes(origin);

/**
 * Headers the extension's network rules add for two providers (extension/lib/lyricsFetch.ts):
 * Apple's catalog API answers only its web player's origin, and Musixmatch's routes need its
 * `mxm_bab` cookie. Set here on the main process's own request instead.
 */
export function extraLyricHeaders(url: URL): Record<string, string> {
  if (url.hostname === 'amp-api.music.apple.com') return { Origin: 'https://music.apple.com', Referer: 'https://music.apple.com/' };
  if (url.hostname === 'musixmatch.com' || url.hostname.endsWith('.musixmatch.com')) return { Cookie: 'mxm_bab=AB' };
  return {};
}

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
