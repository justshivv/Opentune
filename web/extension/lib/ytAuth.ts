import { fetchWithDeadline } from './http';
import { ensureExtensionFetchRule } from './rules';
import { configureYtAuth, MUSIC_ORIGIN, type Prefs } from './ytAuthCore';

/**
 * YouTube Music sign-in in the extension: the browser's own session. The cookies stay in the
 * browser's jar (requests go out with `credentials: 'include'`); the extension's session rule
 * gives each request the YouTube Origin its signature was computed for (rules.ts,
 * installExtensionFetchRule). The reading and signing are ytAuthCore.ts, shared with the
 * desktop app.
 */

/** The cookies the signature can be taken over, in the order Google's clients prefer them. */
const SIGNING_COOKIES = ['SAPISID', '__Secure-3PAPISID', '__Secure-1PAPISID'];

const PREFS_KEY = 'yt.prefs';
const CACHE_KEY = 'yt.accounts';

configureYtAuth({
  async signingCookies() {
    const found = new Map<string, string>();
    for (const name of SIGNING_COOKIES) {
      const cookie = await browser.cookies.get({ url: `${MUSIC_ORIGIN}/`, name }).catch(() => null);
      if (cookie?.value) found.set(name, cookie.value);
    }
    return found;
  },
  async send(url, init) {
    await ensureExtensionFetchRule();
    return fetchWithDeadline(url, { ...init, credentials: 'include' });
  },
  async loadPrefs() {
    return ((await browser.storage.local.get(PREFS_KEY))[PREFS_KEY] as Partial<Prefs> | undefined) ?? null;
  },
  async savePrefs(prefs) {
    await browser.storage.local.set({ [PREFS_KEY]: prefs });
  },
  async loadCache() {
    return (await browser.storage.session.get(CACHE_KEY))[CACHE_KEY];
  },
  async saveCache(value) {
    await browser.storage.session.set({ [CACHE_KEY]: value });
  },
  async clearCache() {
    await browser.storage.session.remove(CACHE_KEY);
  },
  cookiesNotSent:
    "the browser didn't send your YouTube session with the extension's requests. Open music.youtube.com in a tab, check you're signed in there, then retry. If it still fails, allow cookies for youtube.com in the browser's privacy settings (Brave Shields, Edge tracking prevention)",
});

export {
  activeIdentity,
  authState,
  invalidateAccounts,
  isSessionCookie,
  MUSIC_ORIGIN,
  onAccountsChanged,
  selectChannel,
  setConnected,
  signedFetch,
  SignedOutError,
} from './ytAuthCore';
