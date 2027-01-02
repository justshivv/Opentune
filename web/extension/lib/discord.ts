import type { DiscordNowPlaying, DiscordPresenceOptions, DiscordState } from '@opentune/shared/bridge';
import { installDiscordFetchRule } from './rules';

declare const __DISCORD_PRESENCE__: boolean;
declare const __DISCORD_APP_ID__: string;

/**
 * Discord rich presence (prompt §7.2), behind the DISCORD_PRESENCE build flag.
 *
 * This is user-token automation, as on the phone and the desktop: there is no
 * API for a third-party app to set a user's presence, so the gateway is opened
 * with the account's own token, read from a discord.com tab only when the user
 * clicks "Connect Discord". The token is kept in the extension's storage and
 * never sent to the page.
 *
 * Ports, with what changed:
 * - Gateway: com.my.kizzy.gateway.DiscordWebSocket. The same loop (connect,
 *   pump, back off 1 s doubling to 60 s), the heartbeat watchdog that drops a
 *   socket whose heartbeat went unanswered, and the replay of the last
 *   presence onto a new session. It identifies as Discord's web client, not
 *   as Android or the desktop app: the socket comes from a browser and carries
 *   the browser's own User-Agent, which an extension can't change.
 * - Activity: DiscordRPC.updateSong (timestamps with the rate divided out,
 *   the rate tag, buttons with {song_name} variables, external-asset artwork).
 * - An MV3 worker sleeps after 30 s without events. While the socket is up, a
 *   ping every 20 s keeps it awake (an extension API call resets the idle
 *   timer in Chrome and Firefox; Chrome 116+ also counts socket traffic).
 */

/**
 * NepTune's own Discord application, from the build (DISCORD_APP_ID). Empty
 * in a build without one: the card still goes up named NepTune, with the
 * cover as a plain link and no application behind its buttons.
 */
export const APPLICATION_ID: string = __DISCORD_APP_ID__;
const GATEWAY = 'wss://gateway.discord.gg/?v=9&encoding=json';
const API = 'https://discord.com/api/v9';
const PROJECT_URL = 'https://github.com/justshivv/Opentune';
const DEFAULT_BUTTON_1 = 'Listen on YouTube Music';
const DEFAULT_BUTTON_2 = 'Visit NepTune';
const APP_NAME = 'NepTune';

const INITIAL_RECONNECT_MS = 1_000;
const MAX_RECONNECT_MS = 60_000;
const STALE_GRACE_MS = 15_000;
const SESSION_WAIT_MS = 20_000;
const KEEPALIVE_MS = 20_000;
/** A cleared card with nothing new for this long: the socket goes too. */
const IDLE_CLOSE_MS = 5 * 60_000;

const ACCOUNT_KEY = 'discord.account';
const ENABLED_KEY = 'discord.enabled';

interface Account {
  token: string;
  user: { id: string; name: string; username: string; avatarUrl: string | null };
}

// ---- Identity ------------------------------------------------------------------

function browserName(): string {
  return import.meta.env.FIREFOX ? 'Firefox' : 'Chrome';
}

function osName(): string {
  const ua = navigator.userAgent;
  return /Windows/.test(ua) ? 'Windows' : /Mac OS/.test(ua) ? 'Mac OS X' : /Android/.test(ua) ? 'Android' : 'Linux';
}

/** Built once per worker: a real client never rotates these per request (SuperProperties.kt). */
let superProperties: string | null = null;
function superPropertiesBase64(): string {
  superProperties ??= btoa(
    JSON.stringify({
      os: osName(),
      browser: browserName(),
      device: '',
      system_locale: navigator.language,
      browser_user_agent: navigator.userAgent,
      browser_version: navigator.userAgent.match(/(?:Chrome|Firefox)\/([\d.]+)/)?.[1] ?? '',
      os_version: '',
      referrer: '',
      referring_domain: '',
      release_channel: 'stable',
      client_build_number: 352675,
      client_event_source: null,
    }),
  );
  return superProperties;
}

async function api<T>(token: string, path: string, init: RequestInit = {}): Promise<T> {
  await installDiscordFetchRule();
  const response = await fetch(`${API}${path}`, {
    ...init,
    headers: {
      Authorization: token,
      'X-Super-Properties': superPropertiesBase64(),
      ...(init.body && { 'Content-Type': 'application/json' }),
      ...init.headers,
    },
  });
  if (response.status === 401) throw Object.assign(new Error('Discord refused the token'), { code: 'unauthenticated' });
  if (!response.ok) throw new Error(`Discord ${path} failed (${response.status})`);
  return (await response.json()) as T;
}

/** KizzyRPC.getUserInfo. */
async function userInfo(token: string): Promise<Account['user']> {
  const me = await api<{ id: string; username: string; global_name?: string | null; avatar?: string | null }>(token, '/users/@me');
  return {
    id: me.id,
    username: me.username,
    name: me.global_name || me.username,
    avatarUrl: me.avatar ? `https://cdn.discordapp.com/avatars/${me.id}/${me.avatar}.png` : null,
  };
}

/** ExternalAssets.kt: Discord's CDN mirror of an http image, as an `mp:` asset; cached (ArtworkCache). */
const artwork = new Map<string, string | null>();
async function externalAsset(token: string, imageUrl: string): Promise<string | null> {
  if (!APPLICATION_ID) return null;
  if (artwork.has(imageUrl)) return artwork.get(imageUrl)!;
  try {
    const list = await api<{ external_asset_path?: string }[]>(token, `/applications/${APPLICATION_ID}/external-assets`, {
      method: 'POST',
      body: JSON.stringify({ urls: [imageUrl] }),
    });
    const path = list[0]?.external_asset_path;
    const asset = path ? `mp:${path}` : null;
    artwork.set(imageUrl, asset);
    if (artwork.size > 50) artwork.delete(artwork.keys().next().value!);
    return asset;
  } catch {
    return null;
  }
}

// ---- The gateway (DiscordWebSocket.kt) ---------------------------------------------

type Presence = { activities: unknown[]; afk: boolean; since: number; status: string };

interface Payload {
  op: number;
  d?: unknown;
  s?: number | null;
  t?: string | null;
}

const OP = { DISPATCH: 0, HEARTBEAT: 1, IDENTIFY: 2, PRESENCE_UPDATE: 3, RESUME: 6, RECONNECT: 7, INVALID_SESSION: 9, HELLO: 10, HEARTBEAT_ACK: 11 };

export class Gateway {
  private socket: WebSocket | null = null;
  private sequence = 0;
  private sessionId: string | null = null;
  private resumeUrl: string | null = null;
  private heartbeatInterval = 0;
  private heartbeatTimer: ReturnType<typeof setTimeout> | undefined;
  private keepAlive: ReturnType<typeof setInterval> | undefined;
  private awaitingAck = false;
  private lastAckAt = 0;
  private immediateRetry = false;
  private backoff = INITIAL_RECONNECT_MS;
  private retryTimer: ReturnType<typeof setTimeout> | undefined;
  private looping = false;
  private closed = false;
  private ready = false;
  private readyWaiters: (() => void)[] = [];
  /** Replayed onto every new session: Discord discards a presence with the session that set it. */
  private lastPresence: Presence | null = null;
  /** What this session already has, so the replay and a push don't both send it. */
  private delivered: string | null = null;

  constructor(
    private readonly token: string,
    private readonly onStatus: (status: DiscordState['gateway'], problem?: string) => void,
    /** Discord's own gateway; a test points this at a local one. */
    private readonly url = GATEWAY,
  ) {}

  connect(): void {
    if (this.closed || this.looping) return;
    this.looping = true;
    this.open();
  }

  /** Cuts a climbing backoff short: there is something to publish now. */
  retryNow(): void {
    if (this.closed || this.socket || !this.looping) return;
    clearTimeout(this.retryTimer);
    this.open();
  }

  private open(): void {
    if (this.closed) return;
    this.onStatus('connecting');
    const socket = new WebSocket(this.resumeUrl ?? this.url);
    this.socket = socket;
    // Kept up while it's retrying too: a worker put to sleep between tries never makes the next one.
    this.keepAlive ??= setInterval(() => void browser.runtime.getPlatformInfo(), KEEPALIVE_MS);
    let opened = false;
    socket.onopen = () => {
      opened = true;
      this.backoff = INITIAL_RECONNECT_MS;
    };
    socket.onmessage = (event) => {
      // Per frame: one payload this build doesn't understand can't take the connection down.
      try {
        this.onMessage(JSON.parse(String(event.data)) as Payload);
      } catch (error) {
        console.warn('NepTune: Discord gateway payload', error);
      }
    };
    socket.onclose = (event) => {
      if (this.socket !== socket) return;
      this.teardown();
      if (this.closed) return;
      // 4004: authentication failed. Retrying with the same token never helps.
      if (event.code === 4004) {
        this.looping = false;
        this.letSleep();
        this.onStatus('error', 'Discord refused the token. Connect the account again.');
        return;
      }
      // An attempt that never opened is as often a stale resume URL as a dead network.
      if (!opened) this.forgetSession();
      if (this.immediateRetry) {
        this.immediateRetry = false;
        this.open();
        return;
      }
      this.onStatus('connecting');
      this.retryTimer = setTimeout(() => this.open(), this.backoff);
      this.backoff = Math.min(this.backoff * 2, MAX_RECONNECT_MS);
    };
  }

  private teardown(): void {
    this.ready = false;
    this.awaitingAck = false;
    this.delivered = null;
    clearTimeout(this.heartbeatTimer);
    const socket = this.socket;
    this.socket = null;
    if (socket && socket.readyState <= WebSocket.OPEN) socket.close();
  }

  private letSleep(): void {
    clearInterval(this.keepAlive);
    this.keepAlive = undefined;
  }

  private forgetSession(): void {
    this.resumeUrl = null;
    this.sessionId = null;
    this.sequence = 0;
  }

  private drop(why: string): void {
    console.info(`NepTune: Discord gateway dropped (${why})`);
    this.ready = false;
    this.socket?.close();
  }

  private send(op: number, d: unknown): boolean {
    if (this.socket?.readyState !== WebSocket.OPEN) return false;
    this.socket.send(JSON.stringify({ op, d }));
    return true;
  }

  private onMessage(payload: Payload): void {
    if (typeof payload.s === 'number') this.sequence = payload.s;
    switch (payload.op) {
      case OP.DISPATCH:
        if (payload.t === 'READY') {
          const ready = payload.d as { session_id: string; resume_gateway_url: string };
          this.sessionId = ready.session_id;
          this.resumeUrl = `${ready.resume_gateway_url}/?v=9&encoding=json`;
          this.sessionReady();
        } else if (payload.t === 'RESUMED') {
          this.sessionReady();
        }
        break;
      case OP.HEARTBEAT:
        this.heartbeat();
        break;
      case OP.HEARTBEAT_ACK:
        this.awaitingAck = false;
        this.lastAckAt = Date.now();
        break;
      case OP.RECONNECT:
        this.immediateRetry = true;
        this.drop('gateway asked us to reconnect');
        break;
      case OP.INVALID_SESSION:
        this.forgetSession();
        setTimeout(() => this.identify(), 150);
        break;
      case OP.HELLO: {
        this.heartbeatInterval = (payload.d as { heartbeat_interval: number }).heartbeat_interval;
        if (this.sequence > 0 && this.sessionId) {
          this.send(OP.RESUME, { token: this.token, session_id: this.sessionId, seq: this.sequence });
        } else {
          this.identify();
        }
        this.startHeartbeats();
        break;
      }
    }
  }

  private identify(): void {
    // Identify.toIdentifyPayload, with the web client's properties.
    this.send(OP.IDENTIFY, {
      token: this.token,
      capabilities: 16381,
      properties: { os: osName(), browser: browserName(), device: '' },
      presence: { status: 'online', since: 0, activities: [], afk: false },
      compress: false,
      client_state: {
        guild_versions: {},
        highest_last_message_id: '0',
        read_state_version: 0,
        user_guild_settings_version: -1,
        user_settings_version: -1,
        private_channels_version: '0',
        api_code_version: 0,
      },
    });
  }

  private heartbeat(): void {
    this.send(OP.HEARTBEAT, this.sequence || null);
  }

  /** The watchdog: a heartbeat unanswered for a whole interval means the socket is gone. */
  private startHeartbeats(): void {
    clearTimeout(this.heartbeatTimer);
    this.awaitingAck = false;
    this.lastAckAt = Date.now();
    const beat = () => {
      if (this.awaitingAck) return this.drop('heartbeat went unacknowledged');
      this.awaitingAck = true;
      this.heartbeat();
      this.heartbeatTimer = setTimeout(beat, this.heartbeatInterval);
    };
    // Discord asks for the first one after a random fraction of the interval.
    this.heartbeatTimer = setTimeout(beat, this.heartbeatInterval * Math.random());
  }

  private stale(): boolean {
    return this.heartbeatInterval > 0 && this.lastAckAt > 0 && Date.now() - this.lastAckAt > this.heartbeatInterval + STALE_GRACE_MS;
  }

  private sessionReady(): void {
    this.lastAckAt = Date.now();
    this.ready = true;
    this.onStatus('ready');
    this.readyWaiters.splice(0).forEach((resolve) => resolve());
    if (this.lastPresence) this.deliver(this.lastPresence);
  }

  private deliver(presence: Presence): void {
    const json = JSON.stringify(presence);
    if (this.delivered === json) return;
    if (this.send(OP.PRESENCE_UPDATE, presence)) this.delivered = json;
  }

  /** Publishes, waiting a while for a session; a push that times out is replayed when one arrives. */
  async sendActivity(presence: Presence): Promise<void> {
    this.lastPresence = presence;
    if (this.closed) return;
    if (this.ready && this.stale()) this.drop('stale before a presence push');
    this.connect();
    this.retryNow();
    if (!this.ready) {
      await new Promise<void>((resolve) => {
        const timer = setTimeout(resolve, SESSION_WAIT_MS);
        this.readyWaiters.push(() => (clearTimeout(timer), resolve()));
      });
    }
    if (this.ready) this.deliver(presence);
  }

  /** An activity-less presence clears the card; it becomes what a reconnect replays. */
  clearActivity(): void {
    const presence: Presence = { activities: [], afk: true, since: 0, status: 'online' };
    this.lastPresence = presence;
    if (this.ready && !this.stale()) this.deliver(presence);
  }

  close(): void {
    this.closed = true;
    this.looping = false;
    clearTimeout(this.retryTimer);
    this.lastPresence = null;
    this.forgetSession();
    this.teardown();
    this.letSleep();
    this.onStatus('off');
  }
}

// ---- The activity (DiscordRPC.updateSong) -------------------------------------------

function resolveVariables(text: string, track: DiscordNowPlaying): string {
  return text
    .replaceAll('{song_name}', track.title)
    .replaceAll('{artist_name}', track.artist)
    .replaceAll('{album_name}', track.album ?? '');
}

const ACTIVITY_TYPES = { playing: 0, listening: 2, watching: 3, competing: 5 } as const;

/**
 * Discord's limits on a card: a button label up to 32 characters, the name and the two lines up
 * to 128 and at least 2. A card that breaks any of them is dropped whole, without a word back, so
 * everything is fitted here rather than trusted to be short.
 */
const LABEL_MAX = 32;
const TEXT_MAX = 128;
const fit = (text: string, max: number) => {
  const t = text.trim();
  const clipped = t.length > max ? `${t.slice(0, max - 1).trimEnd()}…` : t;
  return clipped.padEnd(2, '\u00a0');
};
const isLink = (text: string) => /^https?:\/\/\S+$/i.test(text.trim());
/** A button's label: the text given, or the usual one when it's empty or is a web address. */
const label = (text: string, fallback: string) => fit(!text.trim() || isLink(text) ? fallback : text, LABEL_MAX);

export async function buildPresence(token: string, track: DiscordNowPlaying, options: DiscordPresenceOptions): Promise<Presence> {
  const now = Date.now();
  const rate = track.playbackRate > 0 ? track.playbackRate : 1;
  const watchUrl = `https://music.youtube.com/watch?v=${track.videoId}`;
  const buttons: [string, string][] = [];
  if (options.button1Visible) buttons.push([label(resolveVariables(options.button1Text, track), DEFAULT_BUTTON_1), watchUrl]);
  // A web address given as the second button's text is where the button goes.
  if (options.button2Visible) {
    const text = options.button2Text.trim();
    buttons.push([label(resolveVariables(text, track), DEFAULT_BUTTON_2), isLink(text) ? text : PROJECT_URL]);
  }
  const art = track.artworkUrl?.startsWith('http') ? track.artworkUrl : null;
  // An unreachable mirror keeps the raw URL, as RpcImage.ExternalImage does.
  const largeImage = art ? ((await externalAsset(token, art)) ?? art) : null;
  return {
    activities: [
      {
        name: fit(options.activityName.trim() || APP_NAME, TEXT_MAX),
        details: fit(rate !== 1 ? `${track.title} [${rate.toFixed(2)}x]` : track.title, TEXT_MAX),
        details_url: watchUrl,
        state: fit(track.artist || 'Unknown artist', TEXT_MAX),
        state_url: null,
        type: ACTIVITY_TYPES[options.activityType] ?? 2,
        status_display_type: options.useDetails ? 2 : 1,
        timestamps: {
          start: Math.round(now - track.positionMs / rate),
          end: Math.round(now + Math.max(0, track.durationMs - track.positionMs) / rate),
        },
        assets: { large_image: largeImage, small_image: null, large_text: null, small_text: null },
        ...(buttons.length && {
          buttons: buttons.map(([label]) => label),
          metadata: { button_urls: buttons.map(([, url]) => url) },
          ...(APPLICATION_ID ? { application_id: APPLICATION_ID } : {}),
        }),
        url: null,
      },
    ],
    afk: true,
    since: now,
    status: options.status,
  };
}

// ---- The service ----------------------------------------------------------------

let gateway: Gateway | null = null;
let gatewayStatus: DiscordState['gateway'] = 'off';
let gatewayProblem: string | null = null;
let idleTimer: ReturnType<typeof setTimeout> | undefined;
let listener: ((state: DiscordState) => void) | null = null;

export const AVAILABLE = typeof __DISCORD_PRESENCE__ !== 'undefined' && __DISCORD_PRESENCE__;

/** The background broadcasts every change to the open pages. */
export function onDiscordState(callback: (state: DiscordState) => void): void {
  listener = callback;
}

async function account(): Promise<Account | null> {
  return ((await browser.storage.local.get(ACCOUNT_KEY))[ACCOUNT_KEY] as Account | undefined) ?? null;
}

async function enabled(): Promise<boolean> {
  return ((await browser.storage.local.get(ENABLED_KEY))[ENABLED_KEY] as boolean | undefined) ?? false;
}

export async function discordState(): Promise<DiscordState> {
  const held = AVAILABLE ? await account() : null;
  return {
    available: AVAILABLE,
    connected: !!held,
    enabled: AVAILABLE && (await enabled()),
    user: held ? { name: held.user.name, username: held.user.username, avatarUrl: held.user.avatarUrl } : null,
    gateway: gatewayStatus,
    problem: gatewayProblem,
  };
}

async function announce(): Promise<void> {
  listener?.(await discordState());
}

/** Counts what's asked of the card, so one whose picture took long doesn't land over a later one. */
let latest = 0;
/** The tab whose song the card shows. */
let cardTab: number | undefined;

function closeGateway(): void {
  latest++;
  cardTab = undefined;
  clearTimeout(idleTimer);
  gateway?.close();
  gateway = null;
}

function ensureGateway(token: string): Gateway {
  gateway ??= new Gateway(token, (status, problem) => {
    gatewayStatus = status;
    gatewayProblem = problem ?? (status === 'error' ? gatewayProblem : null);
    void announce();
  });
  return gateway;
}

/**
 * The page in [tab] reports what's playing; null takes the card down but leaves the socket up for a while.
 * Only the tab whose song it is takes it down: another one, opened and not playing, has nothing to say.
 */
export async function setPresence(track: DiscordNowPlaying | null, options: DiscordPresenceOptions, tab?: number): Promise<void> {
  if (!AVAILABLE) return;
  const held = await account();
  if (!held || !(await enabled())) return;
  if (!track && cardTab !== undefined && tab !== cardTab) return;
  const turn = ++latest;
  clearTimeout(idleTimer);
  if (!track) {
    cardTab = undefined;
    gateway?.clearActivity();
    idleTimer = setTimeout(closeGateway, IDLE_CLOSE_MS);
    return;
  }
  cardTab = tab;
  const presence = await buildPresence(held.token, track, options);
  if (turn !== latest) return;
  await ensureGateway(held.token).sendActivity(presence);
}

/** Every NepTune page has gone: nobody is playing, so the card comes down with the socket. */
export function allPagesClosed(): void {
  latest++;
  cardTab = undefined;
  clearTimeout(idleTimer);
  gateway?.clearActivity();
  idleTimer = setTimeout(closeGateway, 2_000);
}

/** [tab] has gone while others are open: its song's card goes too. */
export function pageClosed(tab: number | undefined): void {
  if (tab !== undefined && tab === cardTab) allPagesClosed();
}

export async function setEnabled(on: boolean): Promise<DiscordState> {
  await browser.storage.local.set({ [ENABLED_KEY]: on });
  if (!on) closeGateway();
  await announce();
  return discordState();
}

export async function disconnect(): Promise<DiscordState> {
  closeGateway();
  gatewayStatus = 'off';
  gatewayProblem = null;
  artwork.clear();
  await browser.storage.local.remove([ACCOUNT_KEY]);
  await announce();
  return discordState();
}

// ---- Connecting an account ------------------------------------------------------

export const DISCORD_ORIGINS = ['https://discord.com/*'];

/** Keeps [token] once Discord confirms whose it is (the phone's, handed over by discordPhone.ts). */
export async function keepToken(token: string): Promise<DiscordState> {
  const user = await userInfo(token);
  closeGateway();
  gatewayStatus = 'off';
  gatewayProblem = null;
  await browser.storage.local.set({ [ACCOUNT_KEY]: { token, user } satisfies Account, [ENABLED_KEY]: true });
  await announce();
  return discordState();
}

/** Opens the extension's connect page: the permission prompt only follows a click there. */
export async function openConnectPage(): Promise<void> {
  await browser.tabs.create({ url: browser.runtime.getURL('/discord.html') });
}

/**
 * The account's token, from a discord.com page, in the page's own world. Discord takes
 * `localStorage` away from its window once the app boots, so after looking there it tries a fresh
 * same-origin iframe, which still sees it (DiscordLoginScreen.TOKEN_SNIPPET); and failing both, asks
 * Discord's own module that hands the token to its requests. Empty when the tab isn't signed in.
 * Runs only on the user's "Connect Discord", and must stand alone: it's serialised into the tab.
 */
function readToken(): string {
  const unquote = (raw: string | null | undefined) => (raw ? raw.replace(/^"|"$/g, '') : '');
  try {
    const direct = unquote(window.localStorage?.getItem('token'));
    if (direct) return direct;
  } catch {
    // Taken away already.
  }
  try {
    const frame = document.createElement('iframe');
    frame.style.display = 'none';
    document.body.appendChild(frame);
    const raw = frame.contentWindow?.localStorage.getItem('token') ?? null;
    frame.remove();
    if (raw) return unquote(raw);
  } catch {
    // No body yet, or no storage there either.
  }
  try {
    type Module = { exports?: Record<string, unknown> };
    const chunks = (window as unknown as { webpackChunkdiscord_app?: unknown[] & { push: (x: unknown) => unknown } }).webpackChunkdiscord_app;
    if (!chunks) return '';
    let found = '';
    chunks.push([
      [Symbol('opentune')],
      {},
      (require: { c: Record<string, Module> }) => {
        for (const id in require.c) {
          try {
            const exports = require.c[id]?.exports;
            for (const candidate of [exports?.default, exports]) {
              const getToken = (candidate as { getToken?: () => unknown } | undefined)?.getToken;
              if (typeof getToken === 'function') {
                const token = getToken.call(candidate);
                if (typeof token === 'string' && token) {
                  found = token;
                  return;
                }
              }
            }
          } catch {
            // A module that can't be looked at.
          }
        }
      },
    ]);
    chunks.pop();
    return found;
  } catch {
    return '';
  }
}

const sleep = (ms: number) => new Promise((resolve) => setTimeout(resolve, ms));

/**
 * Reads the token from a signed-in discord.com tab, opening one if there is none, and keeps it once
 * Discord confirms who it belongs to. A tab the browser has put to sleep is woken first, since nothing
 * runs in it until then. One that still gives nothing after a few seconds (another Discord page, or one
 * that hasn't loaded) is left be, and a fresh discord.com/app tab is read instead. Gives up after two
 * minutes, which covers signing in from scratch, and says what it's waiting for along the way.
 */
export async function connectFromTab(onProgress: (message: string) => void): Promise<DiscordState> {
  const tabs = await browser.tabs.query({ url: 'https://discord.com/*' });
  let tab = tabs.find((t) => /^https:\/\/discord\.com\/(app|channels)/.test(t.url ?? '')) ?? tabs[0];
  let opened = false;
  const openFresh = async () => {
    tab = await browser.tabs.create({ url: 'https://discord.com/app', active: true });
    opened = true;
  };
  if (!tab?.id) {
    await openFresh();
    onProgress('Sign in to Discord in the tab that opened. This page will notice.');
  } else {
    onProgress('Reading your Discord session…');
    if (tab.discarded || tab.status === 'unloaded') await browser.tabs.reload(tab.id).catch(() => undefined);
  }

  const started = Date.now();
  let problem = '';
  while (Date.now() - started < 120_000) {
    try {
      const [result] = await browser.scripting.executeScript({ target: { tabId: tab!.id! }, func: readToken, world: 'MAIN' });
      const token = typeof result?.result === 'string' ? result.result : '';
      if (token) {
        onProgress('Checking the session with Discord…');
        const user = await userInfo(token);
        await browser.storage.local.set({ [ACCOUNT_KEY]: { token, user } satisfies Account, [ENABLED_KEY]: true });
        gatewayProblem = null;
        if (opened) await browser.tabs.remove(tab!.id!).catch(() => undefined);
        await announce();
        return discordState();
      }
      problem = 'signed out';
    } catch (error) {
      // Still loading, between sign-in pages, or a page scripts can't run in.
      problem = error instanceof Error ? error.message : String(error);
    }
    const waited = Date.now() - started;
    if (!opened && waited > 6_000) {
      await openFresh();
      onProgress('Opened Discord in a new tab to read your session there. Sign in if it asks.');
      continue;
    }
    if (waited > 15_000) {
      onProgress(problem === 'signed out' ? 'Waiting for you to sign in to Discord in its tab…' : `Still trying to read the Discord tab (${problem}).`);
    }
    await sleep(1000);
  }
  throw new Error(
    problem === 'signed out'
      ? 'Discord shows as signed out in its tab. Sign in at discord.com, then press Connect again.'
      : `Couldn’t read your Discord session (${problem}). Reload discord.com and press Connect again.`,
  );
}
