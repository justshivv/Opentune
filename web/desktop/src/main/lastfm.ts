import { createHash } from 'node:crypto';
import type { LastFmState, LastFmTrack } from '@opentune/shared/bridge';
import { fetchWithDeadline, MB, readBounded } from '../../../extension/lib/http.ts';
import type { SharedLastFm } from './pairing.ts';

/**
 * Last.fm on the desktop, as the phone (core/…/lastfm/LastFm.kt) and the Compose desktop app
 * (LastFmDesktop.kt) do it: "now playing" when a song starts, a scrobble once half of it (or
 * four minutes) has been heard, kept in a queue until Last.fm takes it. The page follows the
 * player and says when (lastfm.nowPlaying, lastfm.scrobble); this end signs and sends.
 *
 * Sign-in is Last.fm's desktop flow: a token approved on last.fm in the listener's browser,
 * then traded for a session key. No password passes through the app. Or the phone hands its
 * own Last.fm sign-in over when it signs this computer in (pairing.ts). The session key and
 * any secret are kept in the vault; the rest (scrobbling on or off, the queue) in a file.
 */

const API = 'https://ws.audioscrobbler.com/2.0/';
const AUTH_PAGE = 'https://www.last.fm/api/auth/';
const MAX_QUEUED = 500;
const BATCH = 50;
const APPROVAL_POLL_MS = 3_000;
const APPROVAL_TIMEOUT_MS = 5 * 60_000;
const SESSION_KEY = 'lastfm.session';

declare const __LASTFM_API_KEY__: string;
declare const __LASTFM_API_SECRET__: string;
const LASTFM_KEY = /^[A-Za-z0-9]{16,64}$/;

/** NepTune's own Last.fm application, when the build was given one (LASTFM_API_KEY and LASTFM_API_SECRET). */
export function buildKeys(): { key: string; secret: string } | null {
  const key = typeof __LASTFM_API_KEY__ === 'string' ? __LASTFM_API_KEY__ : '';
  const secret = typeof __LASTFM_API_SECRET__ === 'string' ? __LASTFM_API_SECRET__ : '';
  return LASTFM_KEY.test(key) && LASTFM_KEY.test(secret) ? { key, secret } : null;
}
const OWN_SECRET_KEY = 'lastfm.ownSecret';

export interface Session {
  key: string;
  user: string;
  apiKey: string;
  secret: string;
}

export interface Scrobble {
  artist: string;
  track: string;
  album: string | null;
  timestamp: number;
  durationS: number | null;
}

/** What's kept in the plain file: nothing that signs a request. */
export interface LastFmFile {
  scrobbling: boolean;
  ownKey: string;
  queue: Scrobble[];
}

export const NO_LASTFM: LastFmFile = { scrobbling: true, ownKey: '', queue: [] };

export interface LastFmDeps {
  /** This build's own Last.fm application, or null for a build without one. */
  buildKeys: { key: string; secret: string } | null;
  secrets: { get(name: string): string | null; set(name: string, value: string | null): Promise<void> };
  file: { get(): LastFmFile; set(change: Partial<LastFmFile>): LastFmFile };
  openInBrowser(url: string): void;
  changed(state: LastFmState): void;
  /** Tests: the wait between checks for approval. */
  pollMs?: number;
}

export class LastFmError extends Error {
  readonly lastFmCode: number;

  constructor(code: number, message: string) {
    super(message);
    this.lastFmCode = code;
  }
}

/** api_sig: md5 of the parameters sorted by name, each name then value, then the secret. */
export function signature(params: Record<string, string>, secret: string): string {
  const text = Object.keys(params)
    .sort()
    .map((k) => k + params[k])
    .join('');
  return createHash('md5').update(text + secret, 'utf8').digest('hex');
}

/** The first of "A, B & C": Last.fm matches better on the main artist. */
export function primaryArtist(artist: string): string {
  const first = artist.split(/, | & | x | feat\. | ft\. /)[0]?.trim() ?? '';
  return first || artist;
}

/** Whether [heardS] of a [durationS] song is a listen: half of it, or four minutes; never under 30 s. */
export function isListen(heardS: number, durationS: number): boolean {
  if (durationS >= 0.1 && durationS < 30) return false;
  const needed = durationS > 0 ? Math.min(durationS / 2, 240) : 240;
  return heardS >= needed;
}

export class LastFm {
  private readonly deps: LastFmDeps;
  private waiting = false;
  private approval: { cancelled: boolean } | null = null;
  private problem: string | null = null;
  private sending: Promise<void> | null = null;

  constructor(deps: LastFmDeps) {
    this.deps = deps;
  }

  private session(): Session | null {
    const raw = this.deps.secrets.get(SESSION_KEY);
    if (!raw) return null;
    try {
      const s = JSON.parse(raw) as Partial<Session>;
      return s.key && s.user && s.apiKey && s.secret ? (s as Session) : null;
    } catch {
      return null;
    }
  }

  private loginKeys(): { key: string; secret: string } | null {
    if (this.deps.buildKeys) return this.deps.buildKeys;
    const key = this.deps.file.get().ownKey;
    const secret = this.deps.secrets.get(OWN_SECRET_KEY);
    return key && secret ? { key, secret } : null;
  }

  get state(): LastFmState {
    const session = this.session();
    const file = this.deps.file.get();
    return {
      canSignIn: !!this.loginKeys(),
      buildHasKeys: !!this.deps.buildKeys,
      ownKey: file.ownKey,
      signedIn: !!session,
      user: session?.user ?? null,
      scrobbling: file.scrobbling,
      waiting: this.waiting,
      queued: file.queue.length,
      problem: this.problem,
    };
  }

  private announce(): LastFmState {
    const state = this.state;
    this.deps.changed(state);
    return state;
  }

  setScrobbling(enabled: boolean): LastFmState {
    this.deps.file.set({ scrobbling: enabled });
    return this.announce();
  }

  async setKeys(apiKey: string, secret: string): Promise<LastFmState> {
    this.deps.file.set({ ownKey: apiKey.trim() });
    await this.deps.secrets.set(OWN_SECRET_KEY, secret.trim() || null);
    return this.announce();
  }

  async signOut(): Promise<LastFmState> {
    this.cancelSignIn();
    this.problem = null;
    await this.deps.secrets.set(SESSION_KEY, null);
    this.deps.file.set({ queue: [] });
    return this.announce();
  }

  cancelSignIn(): LastFmState {
    if (this.approval) this.approval.cancelled = true;
    this.approval = null;
    this.waiting = false;
    return this.announce();
  }

  /**
   * Opens Last.fm's approval page in the browser and waits, in the background, for the
   * listener to allow NepTune there; the outcome follows as a state change.
   */
  signIn(): LastFmState {
    const keys = this.loginKeys();
    if (!keys) {
      this.problem = 'Add a Last.fm API key and secret first.';
      return this.announce();
    }
    this.cancelSignIn();
    const run = { cancelled: false };
    this.approval = run;
    this.waiting = true;
    this.problem = null;
    void this.approve(keys, run).then(
      async (session) => {
        if (run.cancelled) return;
        await this.deps.secrets.set(SESSION_KEY, JSON.stringify(session));
        this.finish(run, null);
        this.flush();
      },
      (error: unknown) => {
        if (!run.cancelled) this.finish(run, error instanceof Error ? error.message : 'Couldn’t connect to Last.fm');
      },
    );
    return this.announce();
  }

  private finish(run: { cancelled: boolean }, problem: string | null): void {
    if (this.approval === run) this.approval = null;
    this.waiting = false;
    this.problem = problem;
    this.announce();
  }

  private async approve(keys: { key: string; secret: string }, run: { cancelled: boolean }): Promise<Session> {
    const token = str((await this.call({ method: 'auth.getToken' }, keys)).token);
    if (!token) throw new Error('Last.fm didn’t give a sign-in token');
    this.deps.openInBrowser(`${AUTH_PAGE}?api_key=${encodeURIComponent(keys.key)}&token=${encodeURIComponent(token)}`);
    const until = Date.now() + APPROVAL_TIMEOUT_MS;
    while (!run.cancelled && Date.now() < until) {
      await new Promise((r) => setTimeout(r, this.deps.pollMs ?? APPROVAL_POLL_MS));
      if (run.cancelled) break;
      try {
        const s = (await this.call({ method: 'auth.getSession', token }, keys)).session as Record<string, unknown> | undefined;
        const key = str(s?.key);
        if (key) return { key, user: str(s?.name) || 'your account', apiKey: keys.key, secret: keys.secret };
      } catch (error) {
        // 14: not allowed yet. Anything else ends the wait.
        if (!(error instanceof LastFmError) || error.lastFmCode !== 14) throw error;
      }
    }
    throw new Error('Last.fm sign-in timed out. Try again and press “Yes, allow access” on last.fm.');
  }

  /**
   * The phone's Last.fm sign-in, handed over with its YouTube Music session. A session key
   * works only with the application key that made it: this build's own, whose secret it has,
   * or the listener's own application, whose secret came with it (or was typed here). With
   * neither it's left alone: false.
   */
  async adopt(shared: SharedLastFm): Promise<boolean> {
    const build = this.deps.buildKeys;
    const apiKey = shared.apiKey ?? build?.key;
    if (!apiKey) return false;
    const ownKey = this.deps.file.get().ownKey;
    const ownSecret = this.deps.secrets.get(OWN_SECRET_KEY);
    const secret = build && apiKey === build.key ? build.secret : shared.secret ? shared.secret : apiKey === ownKey && ownSecret ? ownSecret : null;
    if (!secret) return false;
    if (this.approval) this.approval.cancelled = true;
    this.approval = null;
    this.waiting = false;
    this.problem = null;
    const before = this.session();
    await this.deps.secrets.set(SESSION_KEY, JSON.stringify({ key: shared.session, user: shared.username, apiKey, secret } satisfies Session));
    if (before?.user !== shared.username) this.deps.file.set({ queue: [] });
    this.announce();
    this.flush();
    return true;
  }

  /** lastfm.nowPlaying: tells Last.fm what's playing; a miss is let go. */
  nowPlaying(track: LastFmTrack): void {
    const session = this.session();
    if (!session || !this.deps.file.get().scrobbling) return;
    const params: Record<string, string> = { method: 'track.updateNowPlaying', artist: primaryArtist(track.artist), track: track.track };
    if (track.album) params.album = track.album;
    if (track.durationS) params.duration = String(Math.round(track.durationS));
    void this.call(params, { key: session.apiKey, secret: session.secret }, session.key).catch((error: unknown) => this.revoked(error));
  }

  /** lastfm.scrobble: queues the listen and sends what's waiting. */
  scrobble(track: LastFmTrack, timestamp: number): void {
    if (!this.session() || !this.deps.file.get().scrobbling) return;
    const entry: Scrobble = {
      artist: primaryArtist(track.artist),
      track: track.track,
      album: track.album,
      timestamp,
      durationS: track.durationS ? Math.round(track.durationS) : null,
    };
    this.deps.file.set({ queue: [...this.deps.file.get().queue, entry].slice(-MAX_QUEUED) });
    this.announce();
    this.flush();
  }

  /** Sends what's waiting, 50 at a time; what Last.fm doesn't take stays for the next try. */
  flush(): Promise<void> {
    this.sending ??= this.send().finally(() => {
      this.sending = null;
    });
    return this.sending;
  }

  private async send(): Promise<void> {
    for (;;) {
      const session = this.session();
      const batch = this.deps.file.get().queue.slice(0, BATCH);
      if (!session || !batch.length) return;
      const params: Record<string, string> = { method: 'track.scrobble' };
      batch.forEach((s, i) => {
        params[`artist[${i}]`] = s.artist;
        params[`track[${i}]`] = s.track;
        params[`timestamp[${i}]`] = String(s.timestamp);
        if (s.album) params[`album[${i}]`] = s.album;
        if (s.durationS) params[`duration[${i}]`] = String(s.durationS);
      });
      try {
        await this.call(params, { key: session.apiKey, secret: session.secret }, session.key);
      } catch (error) {
        await this.revoked(error);
        return;
      }
      this.deps.file.set({ queue: this.deps.file.get().queue.slice(batch.length) });
      this.announce();
    }
  }

  /** 9: the session was revoked on last.fm; it signs out here and the queue goes with it. */
  private async revoked(error: unknown): Promise<void> {
    if (error instanceof LastFmError && error.lastFmCode === 9) {
      await this.signOut();
      this.problem = 'Last.fm signed NepTune out. Sign in again to keep scrobbling.';
      this.announce();
    }
  }

  private async call(params: Record<string, string>, keys: { key: string; secret: string }, sk?: string): Promise<Record<string, unknown>> {
    const all: Record<string, string> = { ...params, api_key: keys.key, ...(sk && { sk }) };
    const body = new URLSearchParams({ ...all, api_sig: signature(all, keys.secret), format: 'json' });
    const response = await fetchWithDeadline(API, {
      method: 'POST',
      headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
      body: body.toString(),
      timeoutMs: 15_000,
    });
    let root: Record<string, unknown> | null = null;
    try {
      root = JSON.parse(new TextDecoder().decode(await readBounded(response, MB))) as Record<string, unknown>;
    } catch {
      root = null;
    }
    if (!root || typeof root !== 'object') throw new Error(`Last.fm answered ${response.status}`);
    if ('error' in root) throw new LastFmError(Number(root.error), str(root.message) || 'Last.fm refused the request');
    return root;
  }
}

const str = (value: unknown): string => (typeof value === 'string' ? value : '');
