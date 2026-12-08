import { BrowserWindow, session as sessions } from 'electron';
import type { SpotifyAuthState } from '@opentune/shared/bridge';
import * as core from '../../../extension/lib/spotifyCore.ts';
import { fetchWithDeadline } from '../../../extension/lib/http.ts';
import { chromeAgent } from './proxy.ts';
import { JsonStore } from './store.ts';
import type { Vault } from './vault.ts';

/**
 * Spotify import on the desktop, as the extension does it (extension/lib/spotifyCore.ts):
 * the web player's own requests, made with its `sp_dc` session. In a browser that session is
 * the browser's; here the listener signs in to Spotify in a window of the app's own, the
 * session is taken from that window and kept sealed in the vault, and the window's storage
 * is wiped.
 */

const SESSION_KEY = 'spotify.session';
const WEB_PLAYER = 'https://open.spotify.com';
const SIGN_IN = 'https://accounts.spotify.com/login?continue=https%3A%2F%2Fopen.spotify.com%2F';
/** The cookie's value as Spotify sets it: a long URL-safe token. */
const SESSION_VALUE = /^[A-Za-z0-9_\-]{20,1024}$/;

export const isSessionValue = (value: string): boolean => SESSION_VALUE.test(value);

function platform(): 'windows' | 'macos' | 'linux' {
  return process.platform === 'win32' ? 'windows' : process.platform === 'darwin' ? 'macos' : 'linux';
}

export class SpotifySession {
  private readonly vault: Vault;
  private window: BrowserWindow | null = null;
  private readonly changed: (state: SpotifyAuthState) => void;

  constructor(vault: Vault, storeFile: string, userAgent: string, changed: (state: SpotifyAuthState) => void) {
    this.vault = vault;
    this.changed = changed;
    const store = new JsonStore<Record<string, unknown>>(storeFile, {});
    const agent = chromeAgent(userAgent);
    core.configureSpotify({
      sessionCookie: async () => this.vault.get(SESSION_KEY),
      send: (url, init, cookie) => {
        const headers = new Headers(init.headers);
        headers.set('Origin', WEB_PLAYER);
        headers.set('Referer', `${WEB_PLAYER}/`);
        headers.set('User-Agent', agent);
        if (cookie) headers.set('Cookie', `sp_dc=${cookie}`);
        return fetchWithDeadline(url, { ...init, headers, timeoutMs: 15_000 });
      },
      load: async (key) => store.get()[key],
      save: async (key, value) => {
        store.set({ [key]: value });
      },
      platform: platform(),
      signedOut: 'Not signed in to Spotify on this computer',
      expired: 'Your Spotify session has expired. Sign in to Spotify again from Settings.',
    });
  }

  private async announce(): Promise<void> {
    core.invalidateSession();
    this.changed(await core.authState());
  }

  /**
   * Opens Spotify's sign-in page in a window of its own, on a fresh in-memory session that
   * nothing else shares. Once Spotify sets `sp_dc` there, the value is kept in the vault, the
   * window closes and its session's storage is cleared.
   */
  signIn(parent: BrowserWindow | null): void {
    if (this.window && !this.window.isDestroyed()) {
      this.window.focus();
      return;
    }
    const partition = `spotify-sign-in-${Date.now()}`;
    const ses = sessions.fromPartition(partition, { cache: false });
    ses.setPermissionRequestHandler((_contents, _permission, callback) => callback(false));
    ses.setPermissionCheckHandler(() => false);
    ses.on('will-download', (event) => event.preventDefault());
    const win = new BrowserWindow({
      width: 480,
      height: 720,
      title: 'Sign in to Spotify',
      autoHideMenuBar: true,
      ...(parent && { parent }),
      webPreferences: { session: ses, sandbox: true, contextIsolation: true, nodeIntegration: false, spellcheck: false },
    });
    this.window = win;
    const contents = win.webContents;
    // Only Spotify's own pages, and Google's, Apple's and Facebook's for the sign-in buttons.
    const allowed = (url: string) => {
      try {
        const { protocol, hostname } = new URL(url);
        return protocol === 'https:' && /(^|\.)(spotify\.com|google\.com|apple\.com|facebook\.com)$/.test(hostname);
      } catch {
        return false;
      }
    };
    const guard = (target: Electron.WebContents) => {
      target.on('will-navigate', (event, url) => {
        if (!allowed(url)) event.preventDefault();
      });
      // A "Continue with Google" or Apple button opens its page as a pop-up that reports back
      // to the sign-in page: it opens over this window, on the same throwaway session.
      target.setWindowOpenHandler(({ url }) =>
        allowed(url)
          ? {
              action: 'allow',
              overrideBrowserWindowOptions: {
                parent: win,
                autoHideMenuBar: true,
                webPreferences: { session: ses, sandbox: true, contextIsolation: true, nodeIntegration: false, spellcheck: false },
              },
            }
          : { action: 'deny' },
      );
      target.on('did-create-window', (child) => guard(child.webContents));
    };
    guard(contents);
    let taken = false;
    const take = async (value: string) => {
      if (taken || !isSessionValue(value)) return;
      taken = true;
      await this.vault.set(SESSION_KEY, value);
      // The window is done with: close it before anything else can load there.
      if (!win.isDestroyed()) win.close();
      await core.setConnected(true);
      await this.announce();
    };
    const onCookie = (_event: unknown, cookie: Electron.Cookie, _cause: string, removed: boolean) => {
      if (!removed && cookie.name === 'sp_dc' && (cookie.domain ?? '').endsWith('spotify.com')) void take(cookie.value);
    };
    ses.cookies.on('changed', onCookie);
    win.on('closed', () => {
      ses.cookies.removeListener('changed', onCookie);
      if (this.window === win) this.window = null;
      void ses.clearStorageData().catch(() => undefined);
      void ses.clearCache().catch(() => undefined);
    });
    void win.loadURL(SIGN_IN);
  }

  /** Forgets the session on this computer; the Spotify account itself stays signed in elsewhere. */
  async signOut(): Promise<SpotifyAuthState> {
    await this.vault.set(SESSION_KEY, null);
    core.invalidateSession();
    return core.authState();
  }

  authState(refresh: boolean): Promise<SpotifyAuthState> {
    if (refresh) core.invalidateSession();
    return core.authState();
  }

  /** spotify.setConnected: off also forgets the session here, as signing out of the browser would. */
  async setConnected(connected: boolean): Promise<SpotifyAuthState> {
    if (!connected) await this.vault.set(SESSION_KEY, null);
    return core.setConnected(connected);
  }

  playlists = core.playlists;
  tracks = core.tracks;
  playlistInfo = core.playlistInfo;
  searchTracks = core.searchTracks;
  canvas = core.canvas;
}

export const SpotifyAuthError = core.SpotifyAuthError;
