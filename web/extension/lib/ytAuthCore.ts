import type { YtAccount, YtAuthState, YtChannel } from '@opentune/shared/bridge';
import {
  freshness,
  HttpStatusError,
  isTransient,
  mapPool,
  mergeLogins,
  parseRetryAfter,
  ttlFor,
  withRetry,
  type LoginOutcome,
} from './accountRead.ts';
import { NetworkError } from './http.ts';
import type { BoundedInit } from './http.ts';

/**
 * YouTube Music sign-in (prompt §5.3), shared by the extension (lib/ytAuth.ts, the browser's
 * own session) and the desktop app (web/desktop, the session the phone handed over). What
 * differs between them, where the cookies come from, how they go out with a request and where
 * the small state is kept, is the [YtAuthEnv] each configures; the rest is here.
 *
 * In the extension: the user's own browser session, used
 * from here and nowhere else. The cookies stay in the browser's jar (requests
 * go out with `credentials: 'include'`), the SAPISIDHASH is computed here, and
 * the page only ever learns names and pictures.
 *
 * The scheme is the one Innertube.kt and DesktopYouTubeAuth.kt use: the
 * signature over SAPISID, `X-Goog-AuthUser` to pick the login in the jar, and
 * `X-Goog-PageId` for a brand channel. Logins and channels are listed the way
 * the desktop app lists them: `account/account_menu` for each login, then
 * `account/accounts_list` for that login's channels.
 */

export const MUSIC_ORIGIN = 'https://music.youtube.com';

/** The cookies the signature can be taken over, in the order Google's clients prefer them. */
const SIGNING_COOKIES = ['SAPISID', '__Secure-3PAPISID', '__Secure-1PAPISID'];
/** Cookies whose arrival or departure means a sign-in or sign-out (SIDCC and friends rotate constantly). */
const SESSION_COOKIES = new Set([...SIGNING_COOKIES, 'SID', '__Secure-1PSID', '__Secure-3PSID']);

/** Any recent WEB_REMIX version is accepted for the account endpoints (Innertube.kt keeps a fallback the same way). */
const WEB_REMIX_VERSION = '1.20251006.03.00';
/**
 * How many `X-Goog-AuthUser` indices are tried. Google allows ten logins per
 * browser, and the live ones needn't be contiguous: the user's jar had 1, 2
 * and 4 signed in, with 0 and 3 expired (account_menu answers 403 for those).
 */
const MAX_LOGINS = 10;
/**
 * The indices are read a few at a time, not all at once: eleven signed
 * requests in one burst is what YouTube answers slowly or with 429.
 */
const CONCURRENCY = 3;
/** The whole read, every index and its channels, ends by then; what hasn't answered counts as failed. */
const READ_BUDGET_MS = 20_000;
/** One request's own deadline, inside the read's: generous, for slow networks. */
const REQUEST_TIMEOUT_MS = 12_000;

// ---- Preferences --------------------------------------------------------------

export interface Prefs {
  /** "Disconnect" sets this false; the Google session itself is left alone. */
  connected: boolean;
  selectedChannelId: string | null;
  /** The address of the login it belongs to: its number in the browser moves as others sign in and out. */
  selectedEmail?: string | null;
}

/** What each host supplies. */
export interface YtAuthEnv {
  /** The signing cookies (SAPISID and its 1P/3P twins) the session holds, by name; empty when signed out. */
  signingCookies(): Promise<Map<string, string>>;
  /**
   * A request with the session's cookies attached (the extension: the browser's jar with
   * `credentials: 'include'`; the desktop: a Cookie header). Origin and Referer are the
   * host's to set to the origin the request is signed for, [origin].
   */
  send(url: string, init: BoundedInit, origin: string): Promise<Response>;
  loadPrefs(): Promise<Partial<Prefs> | null>;
  savePrefs(prefs: Prefs): Promise<void>;
  /** The last account list (names, pictures, login indices; never cookies), kept across restarts of the worker. */
  loadCache(): Promise<unknown>;
  saveCache(value: unknown): Promise<void>;
  clearCache(): Promise<void>;
  /** Said when YouTube's own page didn't see the session either. */
  cookiesNotSent: string;
}

let configured: YtAuthEnv | null = null;

/** Sets where the session comes from; called once, before any other function here. */
export function configureYtAuth(env: YtAuthEnv): void {
  configured = env;
}

function env(): YtAuthEnv {
  if (!configured) throw new Error('YouTube sign-in is not set up (configureYtAuth)');
  return configured;
}

async function loadPrefs(): Promise<Prefs> {
  const stored = await env().loadPrefs();
  return { connected: stored?.connected ?? true, selectedChannelId: stored?.selectedChannelId ?? null, selectedEmail: stored?.selectedEmail ?? null };
}

async function savePrefs(change: Partial<Prefs>): Promise<void> {
  await env().savePrefs({ ...(await loadPrefs()), ...change });
}

// ---- Signing --------------------------------------------------------------------

/** The signing cookies the session holds, by name. */
function signingCookies(): Promise<Map<string, string>> {
  return env().signingCookies();
}

async function signingSecret(): Promise<string | null> {
  return (await signingCookies()).values().next().value ?? null;
}

async function sha1Hex(text: string): Promise<string> {
  const digest = await crypto.subtle.digest('SHA-1', new TextEncoder().encode(text));
  return [...new Uint8Array(digest)].map((b) => b.toString(16).padStart(2, '0')).join('');
}

/**
 * The Authorization value YouTube's own web client sends: one hash per
 * signing cookie, `<scheme> <seconds>_<sha1(seconds + " " + cookie + " " + origin)>`.
 *
 * All three matter. Where the browser treats the extension's request as
 * cross-site (some Chromium builds and privacy settings), only the
 * SameSite=None cookies go with it, `__Secure-3PSID` and `__Secure-3PAPISID`,
 * and Google checks the request against SAPISID3PHASH. A lone SAPISIDHASH
 * then has no SAPISID cookie to match, and YouTube answers as signed out.
 */
async function sapisidHashes(cookies: Map<string, string>, origin: string): Promise<string> {
  const timestamp = Math.floor(Date.now() / 1000);
  const first = cookies.get('SAPISID') ?? cookies.get('__Secure-3PAPISID');
  const schemes: [string, string | undefined][] = [
    ['SAPISIDHASH', first],
    ['SAPISID1PHASH', cookies.get('__Secure-1PAPISID')],
    ['SAPISID3PHASH', cookies.get('__Secure-3PAPISID')],
  ];
  const parts: string[] = [];
  for (const [scheme, secret] of schemes) {
    if (secret) parts.push(`${scheme} ${timestamp}_${await sha1Hex(`${timestamp} ${secret} ${origin}`)}`);
  }
  return parts.join(' ');
}

/** Who a signed request acts as. */
interface Identity {
  authUser: string;
  pageId: string | null;
}

export class SignedOutError extends Error {
  readonly code = 'unauthenticated';
}

/**
 * A request made as [identity], signed for [signAs] when that isn't the URL's
 * own origin. The browser attaches the cookies; the
 * extension's session rule gives it the YouTube Origin the signature was
 * computed for (rules.ts, installExtensionFetchRule).
 */
export async function signedFetch(
  url: string,
  init: {
    method?: string;
    headers?: Record<string, string>;
    body?: BodyInit | null | undefined;
    /** InnerTube never redirects; a redirect off it is refused rather than followed with the session. */
    redirect?: RequestRedirect;
    timeoutMs?: number;
  },
  identity: Identity,
  signAs?: string,
): Promise<Response> {
  const cookies = await signingCookies();
  if (!cookies.size) throw new SignedOutError('Not signed in to YouTube.');

  const origin = signAs ?? new URL(url).origin;
  const headers = new Headers(init.headers);
  headers.set('Authorization', await sapisidHashes(cookies, origin));
  headers.set('X-Goog-AuthUser', identity.authUser);
  headers.set('X-Origin', origin);
  if (identity.pageId) headers.set('X-Goog-PageId', identity.pageId);
  else headers.delete('X-Goog-PageId');
  return env().send(
    url,
    {
      method: init.method ?? 'GET',
      headers,
      body: init.body ?? null,
      redirect: init.redirect ?? 'error',
      timeoutMs: init.timeoutMs ?? 15_000,
    },
    origin,
  );
}

/** A request's deadline: its own, cut to what is left of the read's. */
function timeoutWithin(deadline: number): number {
  return Math.max(1000, Math.min(REQUEST_TIMEOUT_MS, deadline - Date.now()));
}

async function musicApi(endpoint: string, identity: Identity, timeoutMs = REQUEST_TIMEOUT_MS): Promise<unknown> {
  const response = await signedFetch(
    `${MUSIC_ORIGIN}/youtubei/v1/${endpoint}?prettyPrint=false`,
    {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        'X-Youtube-Client-Name': '67',
        'X-Youtube-Client-Version': WEB_REMIX_VERSION,
      },
      body: JSON.stringify({
        context: { client: { clientName: 'WEB_REMIX', clientVersion: WEB_REMIX_VERSION, hl: 'en', gl: 'US' }, user: {} },
      }),
      timeoutMs,
    },
    identity,
  );
  if (!response.ok) throw new HttpStatusError(response.status, parseRetryAfter(response.headers.get('retry-after')));
  return response.json();
}

// ---- Reading the account renderers (DesktopAccountParser) ----------------------

type Json = Record<string, unknown>;

/** Every object stored under [key], anywhere inside. */
function renderers(root: unknown, key: string, out: Json[] = []): Json[] {
  if (Array.isArray(root)) for (const item of root) renderers(item, key, out);
  else if (root && typeof root === 'object') {
    for (const [k, v] of Object.entries(root)) {
      if (k === key && v && typeof v === 'object' && !Array.isArray(v)) out.push(v as Json);
      else renderers(v, key, out);
    }
  }
  return out;
}

/** The first string under [key], anywhere inside. */
function findString(root: unknown, key: string): string | null {
  if (Array.isArray(root)) {
    for (const item of root) {
      const found = findString(item, key);
      if (found) return found;
    }
  } else if (root && typeof root === 'object') {
    for (const [k, v] of Object.entries(root)) {
      if (k === key && typeof v === 'string' && v) return v;
      const found = findString(v, key);
      if (found) return found;
    }
  }
  return null;
}

/** A `runs` or `simpleText` field as plain text. */
function text(node: unknown): string {
  const n = node as { runs?: { text?: string }[]; simpleText?: string } | undefined;
  if (n?.runs) return n.runs.map((r) => r.text ?? '').join('');
  return n?.simpleText ?? '';
}

function photo(item: Json): string | null {
  const thumbnails = (item.accountPhoto as { thumbnails?: { url?: string }[] } | undefined)?.thumbnails;
  return thumbnails?.at(-1)?.url ?? null;
}

interface StoredChannel extends YtChannel {
  authUser: string;
  pageId: string | null;
  /** YouTube's own choice for this login, which is the default here too. */
  selectedOnWeb: boolean;
}

interface StoredAccount extends Omit<YtAccount, 'channels'> {
  channels: StoredChannel[];
}

function channelId(authUser: string, pageId: string | null): string {
  return `${authUser}:${pageId ?? 'own'}`;
}

function parseChannels(root: unknown, authUser: string): StoredChannel[] {
  const channels: StoredChannel[] = [];
  for (const item of renderers(root, 'accountItem')) {
    const name = text(item.accountName);
    if (!name) continue;
    const pageId = findString(item, 'pageId');
    const handle = text(item.channelHandle) || text(item.accountByline) || null;
    const id = channelId(authUser, pageId);
    if (channels.some((c) => c.id === id)) continue;
    channels.push({
      id,
      name,
      handle,
      avatarUrl: photo(item),
      brand: pageId !== null,
      authUser,
      pageId,
      selectedOnWeb: item.isSelected === true,
    });
  }
  return channels;
}

/** Why a response has no account in it, read from what Google says about the session. */
function describeEmpty(endpoint: string, body: unknown): string {
  // responseContext.serviceTrackingParams carries GFEEDBACK's `logged_in`
  // flag ("0" on an anonymous answer), whatever else the response holds.
  const services =
    (body as { responseContext?: { serviceTrackingParams?: { params?: Json[] }[] } })?.responseContext
      ?.serviceTrackingParams ?? [];
  const loggedIn = services.flatMap((service) => service.params ?? []).find((param) => param.key === 'logged_in')?.value;
  if (loggedIn === '0') return `${endpoint}: YouTube answered as if signed out (the session wasn't accepted)`;
  const keys = body && typeof body === 'object' ? Object.keys(body).join(', ') : typeof body;
  return `${endpoint}: no account in the answer (${keys})`;
}

/**
 * One login: its account, 'none' when YouTube says no login is at that index,
 * or 'failed' when YouTube didn't give a usable answer (slow, busy, out of
 * reach), which says nothing about the index. Only `account_menu` decides:
 * `accounts_list` answers even for an expired index (with another login's
 * channels), which once made a dead login look like the active one.
 */
async function readLogin(
  authUser: string,
  deadline: number,
  previous: readonly StoredAccount[] | null,
): Promise<LoginOutcome<StoredAccount>> {
  const identity = { authUser, pageId: null };
  const call = (endpoint: string) => withRetry(() => musicApi(endpoint, identity, timeoutWithin(deadline)), { deadline });
  if (Date.now() >= deadline) return { kind: 'failed', why: 'account_menu: no time left for this login', retryAfterMs: null };
  let header: Json | undefined;
  try {
    const menu = await call('account/account_menu');
    header = renderers(menu, 'activeAccountHeaderRenderer')[0];
    if (!header) return { kind: 'none', why: describeEmpty('account_menu', menu) };
  } catch (error) {
    const why = `account_menu: ${error instanceof Error ? error.message : String(error)}`;
    if (!isTransient(error)) return { kind: 'none', why };
    return { kind: 'failed', why, retryAfterMs: error instanceof HttpStatusError ? error.retryAfterMs : null };
  }

  const name = text(header.accountName) || 'YouTube Music';
  const email = text(header.email) || null;
  const handle = text(header.channelHandle) || null;
  const avatarUrl = photo(header);
  let channels: StoredChannel[] = [];
  try {
    channels = parseChannels(await call('account/accounts_list'), authUser);
  } catch {
    // The switcher isn't answered for every account. When it failed only for
    // now, the channels read last time are kept, so a chosen brand channel isn't lost.
    channels = previous?.find((a) => a.authUser === authUser && (a.email ?? a.name) === (email ?? name))?.channels ?? [];
  }
  if (!channels.length) {
    channels = [
      { id: channelId(authUser, null), name, handle: handle ?? email, avatarUrl, brand: false, authUser, pageId: null, selectedOnWeb: true },
    ];
  }
  return { kind: 'account', account: { authUser, name, email, avatarUrl, channels } };
}

/**
 * The login YouTube Music itself is using in this browser: its page's
 * `SESSION_INDEX` (ytcfg). That's the right default rather than index 0,
 * which may be a login that has expired. The same page says whether YouTube
 * saw a session on the request at all (`LOGGED_IN`).
 */
async function webSession(deadline: number): Promise<{ index: string | null; loggedIn: boolean | null }> {
  try {
    // The page may send a visitor through consent.youtube.com first; that answer just has no SESSION_INDEX.
    const response = await signedFetch(
      `${MUSIC_ORIGIN}/`,
      { headers: { Accept: 'text/html' }, redirect: 'follow', timeoutMs: timeoutWithin(deadline) },
      { authUser: '0', pageId: null },
    );
    const html = await response.text();
    const loggedIn = /"LOGGED_IN":(true|false)/.exec(html)?.[1];
    return { index: /"SESSION_INDEX":"?(\d+)/.exec(html)?.[1] ?? null, loggedIn: loggedIn ? loggedIn === 'true' : null };
  } catch {
    return { index: null, loggedIn: null };
  }
}

/** Said when YouTube's own page didn't see the session either: the cookies never reached it. */

async function readAccounts(previous: Accounts | null): Promise<Accounts> {
  const deadline = Date.now() + READ_BUDGET_MS;
  const indices = Array.from({ length: MAX_LOGINS }, (_, i) => String(i));
  const [outcomes, web] = await Promise.all([
    mapPool(indices, CONCURRENCY, (index) => readLogin(index, deadline, previous?.list ?? null)),
    webSession(deadline),
  ]);
  const merged = mergeLogins(outcomes, previous?.list ?? null);
  const webIndex = web.index ?? previous?.webIndex ?? null;
  let problem: string | null = null;
  if (!merged.list.length) {
    if (!merged.complete) {
      problem = `YouTube didn't answer in time (${merged.failedWhy}). NepTune will try again`;
    } else {
      const outcome = outcomes[Number(webIndex ?? 0)] ?? outcomes[0];
      const why = outcome && outcome.kind !== 'account' ? outcome.why : 'no signed-in Google account found';
      problem = web.loggedIn === false ? env().cookiesNotSent : why;
    }
    console.warn(`NepTune: no YouTube account found: ${problem}`);
  } else if (!merged.complete) {
    console.warn(`NepTune: some YouTube logins didn't answer: ${merged.failedWhy}`);
  }
  return { list: merged.list, webIndex, problem, complete: merged.complete, retryAfterMs: merged.retryAfterMs };
}

// ---- State --------------------------------------------------------------------

interface Accounts {
  list: StoredAccount[];
  /** The login YouTube Music's own page uses, the default choice. */
  webIndex: string | null;
  /** What went wrong reading the accounts, in words the popup can show; null when it worked. */
  problem: string | null;
  /** Every login index answered; false when some were slow or refused for now. */
  complete: boolean;
  /** How long YouTube asked to wait before the next read, when it said. */
  retryAfterMs: number | null;
}

type HeldAccounts = Accounts & { at: number; until: number };

/**
 * The list is read with a request per login (about twenty in all), so it is
 * kept by the host as well as here (the extension: `storage.session`): its worker is stopped after half
 * a minute idle, and the next request shouldn't read every login again. That
 * storage is memory only, cleared with the browser session, and holds names,
 * pictures and login indices, never cookies.
 *
 * A full read is kept ten minutes, a partial one a minute and a failed one
 * seconds (accountRead.ts, ttlFor). Once old, a list with accounts in it is
 * still answered from while a new read runs behind it; a failure never is.
 */
let cache: HeldAccounts | null = null;
let reading: { promise: Promise<Accounts>; generation: number } | null = null;
/** Bumped by every invalidation, so a read that started before one doesn't store its stale answer. */
let generation = 0;
/** Told when a read made behind a stale answer changes what the page should show. */
let onChanged: (() => void) | null = null;

export function onAccountsChanged(listener: () => void): void {
  onChanged = listener;
}

async function storedCache(): Promise<HeldAccounts | null> {
  try {
    const held = (await env().loadCache()) as Partial<HeldAccounts> | undefined | null;
    if (!held || !Array.isArray(held.list) || typeof held.at !== 'number') return null;
    // 0.2.0 kept neither `complete` nor `until`: a list it stored counts as complete, an empty one as expired.
    return { webIndex: null, problem: null, complete: held.list.length > 0, retryAfterMs: null, until: 0, ...held } as HeldAccounts;
  } catch {
    return null;
  }
}

const summary = (read: Accounts) => JSON.stringify(read.list.map((a) => [a.authUser, a.name, a.channels.map((c) => c.id)]));

function startRead(): Promise<Accounts> {
  // Callers share one read, unless it began before the last invalidation.
  if (!reading || reading.generation !== generation) {
    const started = generation;
    const promise: Promise<Accounts> = readAccounts(cache)
      .then((read) => {
        if (generation === started) {
          const at = Date.now();
          cache = { ...read, at, until: at + ttlFor(read) };
          void env().saveCache(cache).catch(() => undefined);
        }
        return read;
      })
      .finally(() => {
        if (reading?.promise === promise) reading = null;
      });
    reading = { promise, generation: started };
  }
  return reading.promise;
}

async function accounts(refresh: boolean): Promise<Accounts> {
  const started = generation;
  // A worker that was stopped starts from what the last one stored.
  if (!cache) {
    const held = await storedCache();
    if (generation === started && !cache) cache = held;
  }
  if (!refresh && cache && generation === started) {
    const held = cache;
    const state = freshness(held);
    if (state === 'fresh') return held;
    if (state === 'usable') {
      void startRead()
        .then((read) => {
          if (summary(read) !== summary(held)) onChanged?.();
        })
        .catch(() => undefined);
      return held;
    }
  }
  return startRead();
}

/** Forgets the account list, after a sign-in or sign-out. */
export function invalidateAccounts(): void {
  generation++;
  cache = null;
  void env().clearCache().catch(() => undefined);
}

export function isSessionCookie(cookie: { name: string; domain: string }): boolean {
  return SESSION_COOKIES.has(cookie.name) && /(^|\.)youtube\.com$/.test(cookie.domain.replace(/^\./, ''));
}

export function chooseChannel({ list, webIndex }: Pick<Accounts, 'list' | 'webIndex'>, { selectedChannelId, selectedEmail }: Prefs): StoredChannel | null {
  // By the login's address where it's known: its number may be another person's by now.
  const theirs = selectedEmail ? list.find((a) => a.email === selectedEmail) : undefined;
  const channel = selectedChannelId?.slice(selectedChannelId.indexOf(':') + 1);
  const web = list.find((a) => a.authUser === webIndex) ?? list[0];
  return (
    (selectedEmail
      ? theirs?.channels.find((c) => (c.pageId ?? 'own') === channel)
      : list.flatMap((a) => a.channels).find((c) => c.id === selectedChannelId)) ??
    web?.channels.find((c) => c.selectedOnWeb) ??
    web?.channels[0] ??
    null
  );
}

function publicChannel({ id, name, handle, avatarUrl, brand }: StoredChannel): YtChannel {
  return { id, name, handle, avatarUrl, brand };
}

export async function authState(refresh = false): Promise<YtAuthState> {
  const prefs = await loadPrefs();
  const browserSignedIn = (await signingSecret()) !== null;
  if (!browserSignedIn || !prefs.connected) {
    return { browserSignedIn, connected: prefs.connected, signedIn: false, accounts: [], active: null, problem: null };
  }
  const read = await accounts(refresh);
  const { list } = read;
  const active = chooseChannel(read, prefs);
  return {
    browserSignedIn,
    connected: true,
    signedIn: active !== null,
    problem: active ? null : read.problem,
    accounts: list.map((a) => ({ ...a, channels: a.channels.map(publicChannel) })),
    active: active && { ...publicChannel(active), authUser: active.authUser },
    ...(!active && { retryable: !read.complete, retryAfterMs: read.retryAfterMs }),
  };
}

/** The identity signed requests use right now, or null when they can't be made. */
export async function activeIdentity(): Promise<Identity | null> {
  const prefs = await loadPrefs();
  if (!prefs.connected || (await signingSecret()) === null) return null;
  const read = await accounts(false);
  const active = chooseChannel(read, prefs);
  // Not "signed out": YouTube didn't answer the account read, and asking again soon may work.
  if (!active && !read.complete) throw new NetworkError(`Couldn't read your Google account just now: ${read.problem}`);
  return active && { authUser: active.authUser, pageId: active.pageId };
}

export async function selectChannel(id: string): Promise<YtAuthState> {
  const { list } = await accounts(false);
  const account = list.find((a) => a.channels.some((c) => c.id === id));
  if (!account) throw new Error(`No channel ${id} in this browser`);
  await savePrefs({ selectedChannelId: id, selectedEmail: account.email });
  return authState();
}

export async function setConnected(connected: boolean): Promise<YtAuthState> {
  await savePrefs({ connected });
  return authState(connected);
}

