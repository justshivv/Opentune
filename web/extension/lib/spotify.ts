import { configureSpotify } from './spotifyCore';
import { installSpotifyFetchRule } from './rules';

/**
 * Spotify in the extension: the session is the browser's own `sp_dc`, and requests go from
 * the worker with the web player's headers set by session rules. The logic is shared with
 * the desktop app (spotifyCore.ts).
 */

export * from './spotifyCore';

const WEB_PLAYER = 'https://open.spotify.com';
const TOKEN_COOKIE_RULE_ID = 303;
let spotifyRules: Promise<void> | null = null;

/**
 * `credentials: 'include'` from the worker did not carry `sp_dc` in testing
 * (Chromium sent the request without it under every SameSite setting), so the
 * cookie goes as an explicit header, as DesktopSpotifyToken sends it: read
 * through the cookies API and set by a session rule that matches only this
 * extension's own token request, for as long as that request takes.
 */
async function withSessionCookie<T>(value: string, run: () => Promise<T>): Promise<T> {
  await browser.declarativeNetRequest.updateSessionRules({
    removeRuleIds: [TOKEN_COOKIE_RULE_ID],
    addRules: [
      {
        id: TOKEN_COOKIE_RULE_ID,
        priority: 2,
        condition: { urlFilter: '||open.spotify.com/api/token', tabIds: [-1], resourceTypes: ['xmlhttprequest'] },
        action: { type: 'modifyHeaders', requestHeaders: [{ header: 'Cookie', operation: 'set', value: `sp_dc=${value}` }] },
      },
    ],
  });
  try {
    return await run();
  } finally {
    await browser.declarativeNetRequest.updateSessionRules({ removeRuleIds: [TOKEN_COOKIE_RULE_ID] }).catch(() => undefined);
  }
}

function platform(): 'windows' | 'macos' | 'linux' {
  const ua = navigator.userAgent;
  return /Windows/.test(ua) ? 'windows' : /Mac OS/.test(ua) ? 'macos' : 'linux';
}

configureSpotify({
  sessionCookie: async () => (await browser.cookies.get({ url: `${WEB_PLAYER}/`, name: 'sp_dc' }).catch(() => null))?.value || null,
  send: async (url, init, cookie) => {
    spotifyRules ??= installSpotifyFetchRule().catch((error: unknown) => {
      spotifyRules = null;
      throw error;
    });
    await spotifyRules;
    return cookie ? withSessionCookie(cookie, () => fetch(url, init)) : fetch(url, init);
  },
  load: async (key) => (await browser.storage.local.get(key))[key],
  save: async (key, value) => {
    await browser.storage.local.set({ [key]: value });
  },
  get platform() {
    return platform();
  },
  signedOut: 'Not signed in to Spotify in this browser',
  expired: 'Your Spotify session has expired. Sign in again at open.spotify.com.',
});

/** `sp_dc` arriving or leaving is a Spotify sign-in or sign-out. */
export function isSessionCookie(cookie: Browser.cookies.Cookie): boolean {
  return cookie.name === 'sp_dc' && cookie.domain.endsWith('spotify.com');
}
