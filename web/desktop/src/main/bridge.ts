import {
  BRIDGE_PROTOCOL,
  errorResponse,
  okResponse,
  type BridgeErrorCode,
  type BridgeEvent,
  type BridgeRequest,
  type BridgeResponse,
  type Capability,
  type HttpRequest,
  type HttpResponse,
  type LastFmTrack,
  type PhoneSignInState,
} from '@opentune/shared/bridge';
import { publicHttps } from '@opentune/shared/addons';
import { isReservedHost, lyricHeaders } from '../../../extension/lib/hostPolicy.ts';
import { fetchWithDeadline, MB, readBounded, serialise } from '../../../extension/lib/http.ts';
import { validateParams } from '../../../extension/lib/validate.ts';
import { selectChannel, setConnected } from '../../../extension/lib/ytAuthCore.ts';
import type { DiscordPresence } from './discord.ts';
import { DESKTOP_LYRIC_ORIGINS, extraLyricHeaders, isDesktopLyricOrigin, withGranted, type GrantState } from './grants.ts';
import { PairingError, PairingReceiver, linkOf } from './pairing.ts';
import type { LastFm } from './lastfm.ts';
import type { SpotifySession } from './spotify.ts';
import type { Updater } from './updates.ts';
import type { JsonStore } from './store.ts';
import type { Telegram } from './telegram/telegram.ts';
import { isTelegramMethod, validateTelegramParams } from './telegram/validate.ts';
import type { Vault } from './vault.ts';
import type { YouTubeSession } from './youtube.ts';

/**
 * The extension's job, done by the desktop app's main process (as extension/entrypoints/
 * background.ts does it in a browser): the page sends the same envelopes and gets the same
 * answers, so the web player runs unchanged. What the desktop leaves out: Discord account
 * tokens (presence goes through the Discord app on this computer instead).
 */

const CAPABILITIES: Capability[] = ['yt', 'yt.auth', 'yt.stats', 'addon', 'lyrics', 'spotify', 'discord', 'discord.local', 'desktop.phone', 'desktop.vault', 'lastfm', 'desktop.update', 'telegram'];
const MAX_ERROR_MESSAGE = 500;
const PASSED_THROUGH: readonly string[] = ['forbidden', 'unauthenticated', 'permission', 'network', 'protocol', 'unsupported'];

export interface BridgeDeps {
  version: string;
  /** The Chrome the app runs, as a user agent: lyric sites answer a browser's. */
  userAgent: string;
  youtube: YouTubeSession;
  vault: Vault;
  discord: DiscordPresence;
  grants: JsonStore<GrantState>;
  spotify: SpotifySession;
  lastfm: LastFm;
  updater: Updater;
  /** Telegram (telegram/telegram.ts); null leaves it out of the capabilities. */
  telegram: Telegram | null;
  /** Opens Spotify's sign-in window over the app's. */
  spotifySignIn(): void;
  /** Asks the listener, in a dialog of the app's own, whether the app may reach these add-on [origins]; true when they allow it. */
  askHosts(origins: string[]): Promise<boolean>;
  broadcast(event: BridgeEvent): void;
}

function failure(id: string, error: unknown): BridgeResponse {
  const known = (error as { code?: unknown } | null)?.code;
  const code: BridgeErrorCode =
    typeof known === 'string' && PASSED_THROUGH.includes(known)
      ? (known as BridgeErrorCode)
      : error instanceof DOMException && (error.name === 'TimeoutError' || error.name === 'AbortError')
        ? 'network'
        : error instanceof TypeError && /fetch|network/i.test(error.message)
          ? 'network'
          : 'internal';
  const message = error instanceof Error ? error.message : String(error);
  return errorResponse(id, code, message.length > MAX_ERROR_MESSAGE ? `${message.slice(0, MAX_ERROR_MESSAGE)}…` : message);
}

const coded = (code: BridgeErrorCode, message: string) => Object.assign(new Error(message), { code });

export class DesktopBridge {
  private pairing: PairingReceiver | null = null;
  private phone: PhoneSignInState = { step: 'idle' };

  private readonly deps: BridgeDeps;

  constructor(deps: BridgeDeps) {
    this.deps = deps;
  }

  async handle(request: BridgeRequest): Promise<BridgeResponse> {
    if (request.protocol !== BRIDGE_PROTOCOL) {
      return errorResponse(request.id, 'protocol', `The page speaks bridge protocol ${request.protocol}; this app speaks ${BRIDGE_PROTOCOL}.`);
    }
    try {
      if (isTelegramMethod(request.method)) {
        // Every Telegram argument is checked here, in main, before any of it is used.
        validateTelegramParams(request.method, request.params);
        return okResponse(request.id, (await this.telegram(request.method, request.params as Record<string, unknown>)) as never);
      }
      validateParams(request.method, request.params);
      return okResponse(request.id, (await this.dispatch(request)) as never);
    } catch (error) {
      return failure(request.id, error);
    }
  }

  private async dispatch(request: BridgeRequest): Promise<unknown> {
    const { youtube, vault, discord, grants } = this.deps;
    const params = request.params as Record<string, unknown>;
    switch (request.method) {
      case 'ping':
        return {
          version: this.deps.version,
          protocol: BRIDGE_PROTOCOL,
          browser: 'chromium',
          capabilities: this.deps.telegram ? CAPABILITIES : CAPABILITIES.filter((c) => c !== 'telegram'),
        };
      case 'yt.fetch':
        return youtube.fetch(request.params as BridgeRequest<'yt.fetch'>['params']);
      case 'yt.authState':
        return youtube.authState(params.refresh === true);
      case 'yt.selectChannel': {
        const state = await selectChannel(String(params.channelId));
        this.deps.broadcast({ event: 'yt.authState', data: state });
        return state;
      }
      case 'yt.setConnected': {
        const state = await setConnected(params.connected === true);
        this.deps.broadcast({ event: 'yt.authState', data: state });
        return state;
      }
      case 'addon.requestPermission': {
        const urls = [String(params.url), ...((params.urls as string[] | undefined) ?? [])];
        const origins = [...new Set(urls.map((u) => addonOrigin(u).origin))].slice(0, 40);
        const missing = origins.filter((o) => !grants.get().addons.includes(o));
        if (missing.length && (await this.deps.askHosts(missing))) grants.set(withGranted(grants.get(), 'addons', missing));
        return {};
      }
      case 'addon.fetch':
        return this.addonFetch(request.params as HttpRequest);
      // The lyric providers the app knows are reached without asking, as the phone and the
      // Compose app reach them: the browser's per-host prompt has no counterpart here.
      case 'lyrics.permissions':
        return { granted: ((params.origins as string[] | undefined) ?? []).filter(isDesktopLyricOrigin) };
      case 'lyrics.requestPermissions':
        return {};
      case 'lyrics.fetch':
        return this.lyricsFetch(request.params as HttpRequest);
      case 'spotify.authState':
        return this.deps.spotify.authState(params.refresh === true);
      case 'spotify.setConnected': {
        const state = await this.deps.spotify.setConnected(params.connected === true);
        this.deps.broadcast({ event: 'spotify.authState', data: state });
        return state;
      }
      case 'spotify.signIn':
        this.deps.spotifySignIn();
        return {};
      case 'spotify.playlists':
        return this.deps.spotify.playlists(Number(params.offset ?? 0));
      case 'spotify.tracks':
        return this.deps.spotify.tracks(String(params.playlistId), Number(params.offset ?? 0));
      case 'spotify.playlist':
        return this.deps.spotify.playlistInfo(String(params.playlistId));
      case 'spotify.searchTracks':
        return this.deps.spotify.searchTracks(String(params.query));
      case 'spotify.canvas':
        return { url: await this.deps.spotify.canvas(String(params.trackId)) };
      case 'discord.state':
        return discord.state;
      case 'discord.setEnabled':
        return discord.setEnabled(params.enabled === true);
      case 'discord.setAppId':
        if (typeof params.appId !== 'string' || params.appId.length > 64) throw coded('protocol', 'Malformed request: appId');
        return discord.setAppId(params.appId);
      case 'discord.presence': {
        const p = request.params as BridgeRequest<'discord.presence'>['params'];
        discord.setPresence(p.track, p.options);
        return {};
      }
      case 'discord.disconnect':
        return discord.setEnabled(false);
      case 'desktop.phoneSignIn':
        return this.startPhoneSignIn();
      case 'desktop.cancelPhoneSignIn': {
        // Closed by the listener: nothing to report, so the code's own failure is kept quiet.
        const pairing = this.pairing;
        this.pairing = null;
        pairing?.close();
        return pairing ? this.setPhone({ step: 'idle' }) : this.phone;
      }
      case 'desktop.signOut': {
        youtube.signOut();
        const state = await youtube.authState(true);
        this.deps.broadcast({ event: 'yt.authState', data: state });
        return state;
      }
      case 'lastfm.state':
        return this.deps.lastfm.state;
      case 'lastfm.signIn':
        return this.deps.lastfm.signIn();
      case 'lastfm.cancelSignIn':
        return this.deps.lastfm.cancelSignIn();
      case 'lastfm.signOut':
        return this.deps.lastfm.signOut();
      case 'lastfm.setScrobbling':
        return this.deps.lastfm.setScrobbling(params.enabled === true);
      case 'lastfm.setKeys':
        return this.deps.lastfm.setKeys(String(params.apiKey), String(params.secret));
      case 'lastfm.nowPlaying':
        this.deps.lastfm.nowPlaying(params.track as LastFmTrack);
        return {};
      case 'lastfm.scrobble':
        this.deps.lastfm.scrobble(params.track as LastFmTrack, Number(params.timestamp));
        return {};
      case 'desktop.vault':
        return vault.state;
      case 'desktop.update':
        return this.deps.updater.current;
      case 'desktop.checkUpdate':
        return this.deps.updater.check();
      case 'desktop.installUpdate':
        return this.deps.updater.install();
      case 'desktop.setAutoUpdate':
        return this.deps.updater.setAuto(params.enabled === true);
      case 'desktop.chooseVault':
        if (params.choice !== 'plain' && params.choice !== 'session') throw coded('protocol', 'Malformed request: choice must be plain or session');
        return vault.choose(params.choice);
      default:
        throw coded('unsupported', `${request.method} isn't available in the desktop app.`);
    }
  }

  /** `telegram.*`, with params already checked by validateTelegramParams. Sign-in steps answer at once; their outcome follows as events. */
  private async telegram(method: string, params: Record<string, unknown>): Promise<unknown> {
    const tg = this.deps.telegram;
    if (!tg) throw coded('unsupported', 'Telegram isn’t available in this build.');
    const session = tg.session;
    switch (method) {
      case 'telegram.state':
        return tg.info();
      case 'telegram.connect':
        await session.connect(params.apiId as string, params.apiHash as string);
        return tg.info();
      case 'telegram.submitPhone':
        session.submitPhone(params.phone as string);
        return tg.info();
      case 'telegram.submitCode':
        session.submitCode(params.code as string);
        return tg.info();
      case 'telegram.submitPassword':
        session.submitPassword(params.password as string);
        return tg.info();
      case 'telegram.resendCode':
        session.resendCode();
        return tg.info();
      case 'telegram.useQr':
        session.useQr();
        return tg.info();
      case 'telegram.usePhone':
        session.usePhone();
        return tg.info();
      case 'telegram.dismissProblem':
        session.dismissProblem();
        return tg.info();
      case 'telegram.signOut':
        session.signOut(false);
        return tg.info();
      case 'telegram.forgetKeys':
        session.signOut(true);
        return tg.info();
      case 'telegram.chats':
        return tg.chats();
      case 'telegram.setSources':
        tg.setSources(params.chatIds as number[]);
        return tg.info();
      case 'telegram.sync':
        void tg.syncNow(params.full === true);
        return tg.info();
      case 'telegram.library':
        return tg.library();
      case 'telegram.setCache':
        tg.setCache({ limitMb: params.limitMb as number, clearAfterDays: params.clearAfterDays as number });
        return tg.info();
      case 'telegram.cacheSize':
        return { bytes: await tg.cacheSize() };
      case 'telegram.clearCache':
        return { bytes: await tg.clearCache() };
      case 'telegram.queue':
        tg.onQueue(params.ids as string[], params.playing as string | null, params.next as string | null);
        return {};
      default:
        throw coded('unsupported', `${method} isn't available in the desktop app.`);
    }
  }

  private setPhone(state: PhoneSignInState): PhoneSignInState {
    this.phone = state;
    this.deps.broadcast({ event: 'desktop.phoneSignIn', data: state });
    return state;
  }

  /** A new code for the phone; one at a time, so a new one replaces any still showing. */
  private async startPhoneSignIn(): Promise<PhoneSignInState> {
    const previous = this.pairing;
    this.pairing = null;
    previous?.close();
    let receiver: PairingReceiver;
    try {
      // The phone may hand over its Last.fm sign-in with the session, if the listener ticks it.
      receiver = await PairingReceiver.start(undefined, ['lastfm']);
    } catch (error) {
      return this.setPhone({ step: 'failed', reason: error instanceof PairingError ? error.reason : 'internal' });
    }
    this.pairing = receiver;
    const showing = this.setPhone({ step: 'code', link: linkOf(receiver.offer), host: receiver.offer.host, expiresInMs: 120_000 });
    let lastfm = false;
    receiver
      .receive(
        (cookie) => {
          this.deps.youtube.signIn(cookie);
          return true;
        },
        async (extras) => {
          lastfm = !!extras.lastfm && (await this.deps.lastfm.adopt(extras.lastfm));
          return lastfm ? ['lastfm'] : [];
        },
      )
      .then(
        async () => {
          if (this.pairing === receiver) this.pairing = null;
          this.setPhone({ step: 'done', ...(lastfm && { lastfm }) });
          const state = await this.deps.youtube.authState(true).catch(() => null);
          if (state) this.deps.broadcast({ event: 'yt.authState', data: state });
        },
        (error: unknown) => {
          // A newer code replaced this one: that one speaks now.
          if (this.pairing !== receiver) return;
          this.pairing = null;
          this.setPhone({ step: 'failed', reason: error instanceof PairingError ? error.reason : 'internal' });
        },
      );
    return showing;
  }

  private async addonFetch(request: HttpRequest): Promise<HttpResponse> {
    const url = addonOrigin(request.url);
    if ((request.method && request.method !== 'GET') || request.body || (request.headers && Object.keys(request.headers).length)) {
      throw coded('forbidden', 'Add-on requests are plain GETs without custom headers');
    }
    if (!this.deps.grants.get().addons.includes(url.origin)) throw coded('permission', 'Allow this add-on host from Audio add-ons first');
    const response = await fetchWithDeadline(url, { redirect: 'error', timeoutMs: 8_000 });
    const body = await readBounded(response, 2 * MB);
    return {
      status: response.status,
      headers: { 'retry-after': response.headers.get('retry-after') ?? '' },
      body: new TextDecoder().decode(body),
      bodyEncoding: 'text',
      url: url.href,
    };
  }

  private async lyricsFetch(request: HttpRequest): Promise<HttpResponse> {
    const url = new URL(request.url);
    if (url.protocol !== 'https:' || !isDesktopLyricOrigin(url.origin)) throw coded('forbidden', `lyrics.fetch doesn't serve ${url.origin}`);
    const headers = { 'User-Agent': this.deps.userAgent, ...lyricHeaders(request.headers), ...extraLyricHeaders(url) };
    const response = await fetchWithDeadline(url, {
      method: request.method ?? 'GET',
      headers,
      ...(request.body !== undefined && { body: request.body }),
      // A redirect may move within a provider's hosts, never off them: where it landed is checked below.
      redirect: 'follow',
      timeoutMs: 14_000,
    });
    const landed = response.url ? new URL(response.url).origin : url.origin;
    if (!isDesktopLyricOrigin(landed)) {
      await response.body?.cancel().catch(() => undefined);
      throw coded('forbidden', `${url.host} redirected to ${new URL(response.url).host}, which isn't a lyric source`);
    }
    return serialise(response, 16 * MB);
  }
}

/** The add-on origin for [raw]: public HTTPS, and not one of the hosts the app holds sessions for. */
function addonOrigin(raw: string): URL {
  let url: URL;
  try {
    url = publicHttps(raw);
  } catch (error) {
    throw coded('forbidden', error instanceof Error ? error.message : 'Use a public HTTPS URL');
  }
  if (isReservedHost(url.hostname)) throw coded('forbidden', `${url.host} can't be used as an audio add-on host`);
  return url;
}

export { DESKTOP_LYRIC_ORIGINS };
