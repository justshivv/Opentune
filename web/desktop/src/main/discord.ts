import { randomUUID } from 'node:crypto';
import { existsSync } from 'node:fs';
import { connect, type Socket } from 'node:net';
import { join } from 'node:path';
import type { DiscordNowPlaying, DiscordPresenceOptions, DiscordState } from '@opentune/shared/bridge';
import { JsonStore } from './store.ts';

/**
 * "Listening to NepTune" on the listener's Discord profile, through the Discord app running
 * on this computer (its local RPC socket), the way Discord means apps to do it. No account
 * token is involved, and it works only while the Discord app is open. As the Compose app
 * (desktop/.../DiscordPresence.kt).
 *
 * Discord heads the card with the registered name of the application whose id the handshake
 * gives, so it has to be NepTune's own: the build's (DISCORD_APP_ID) or one pasted in
 * Settings. With neither, nothing is shown rather than a card carrying another app's name.
 * The card also names itself NepTune (or the name chosen in Settings), which a Discord that
 * takes an activity's own name shows instead of the registered one.
 */

declare const __DISCORD_APP_ID__: string;

const APP_ID = /^[0-9]{17,20}$/;
const OP_HANDSHAKE = 0;
const OP_FRAME = 1;
const OP_CLOSE = 2;
const RETRY_MS = 15_000;
const SITE = 'https://justshivv.github.io/Opentune/';
const APP_NAME = 'NepTune';
/** The app's mark, as the phone's card carries it. */
export const LOGO_URL = 'https://raw.githubusercontent.com/justshivv/Opentune/main/site/icon-512.png';

export const BUILD_APP_ID: string = typeof __DISCORD_APP_ID__ === 'string' && APP_ID.test(__DISCORD_APP_ID__) ? __DISCORD_APP_ID__ : '';

interface Saved {
  enabled: boolean;
  appId: string;
}

/** Discord drops a card whose lines are shorter than 2 or longer than 128 characters, without a word back. */
export function line(text: string, max = 128): string {
  const t = text.trim();
  return (t.length > max ? `${t.slice(0, max - 1).trimEnd()}…` : t).padEnd(2, '\u00a0');
}

/** A bigger cover than the list's thumbnail, where the address says how big. */
export function cover(url: string | null): string | null {
  if (!url?.startsWith('https://')) return null;
  const big = url.replace(/=w\d+-h\d+[^/]*$/, '=w512-h512');
  return big.length <= 300 ? big : null;
}

const TYPES = { playing: 0, listening: 2, watching: 3, competing: 5 } as const;
const isLink = (text: string) => /^https?:\/\/\S+$/i.test(text.trim());

/** {song_name}, {artist_name} and {album_name} in a button's text, as the extension fills them. */
function resolve(text: string, track: DiscordNowPlaying): string {
  return text.replaceAll('{song_name}', track.title).replaceAll('{artist_name}', track.artist).replaceAll('{album_name}', track.album ?? '');
}

/** A button's label: the text given, or the usual one when it's empty or a web address. */
const label = (text: string, fallback: string) => line(!text.trim() || isLink(text) ? fallback : text, 32);

/**
 * The activity for [track] with the page's [options], as the extension builds it (lib/discord.ts,
 * buildPresence). The name goes with the type: a Discord old enough to refuse one refuses both.
 */
export function activityOf(track: DiscordNowPlaying, options: DiscordPresenceOptions, withType: boolean, now = Date.now()): Record<string, unknown> {
  const rate = track.playbackRate > 0 ? track.playbackRate : 1;
  const started = Math.round(now - track.positionMs / rate);
  const timestamps: Record<string, number> = { start: started };
  if (track.durationMs > 0) timestamps.end = Math.round(started + track.durationMs / rate);
  const buttons: { label: string; url: string }[] = [];
  if (options.button1Visible && /^[A-Za-z0-9_-]{11}$/.test(track.videoId)) {
    buttons.push({ label: label(resolve(options.button1Text, track), 'Listen on YouTube Music'), url: `https://music.youtube.com/watch?v=${track.videoId}` });
  }
  if (options.button2Visible) {
    // A web address given as the second button's text is where the button goes.
    const text = options.button2Text.trim();
    buttons.push({ label: label(resolve(text, track), 'Visit NepTune'), url: isLink(text) && text.length <= 512 ? text : SITE });
  }
  const image = cover(track.artworkUrl);
  const name = line(options.activityName.trim() || APP_NAME);
  return {
    ...(withType && { name, type: TYPES[options.activityType] ?? 2, status_display_type: options.useDetails ? 2 : 0 }),
    details: line(rate !== 1 ? `${track.title} [${rate.toFixed(2)}x]` : track.title),
    state: line(track.artist || 'Unknown artist'),
    timestamps,
    // The cover, with the app's mark on its corner; with no cover, the mark alone.
    assets: {
      large_image: image ?? LOGO_URL,
      large_text: line(track.album ?? track.title),
      ...(image && { small_image: LOGO_URL, small_text: name }),
    },
    ...(buttons.length && { buttons }),
  };
}

/** Where the Discord app listens: discord-ipc-0…9, in the usual folders and the Flatpak and Snap ones. */
function candidates(): string[] {
  const out: string[] = [];
  for (let i = 0; i < 10; i++) {
    if (process.platform === 'win32') {
      out.push(`\\\\?\\pipe\\discord-ipc-${i}`);
      continue;
    }
    const roots = [...new Set([process.env.XDG_RUNTIME_DIR, process.env.TMPDIR, process.env.TMP, process.env.TEMP, '/tmp'].filter((r): r is string => !!r))];
    for (const root of roots) {
      for (const sub of ['', 'app/com.discordapp.Discord', 'snap.discord', '.flatpak/com.discordapp.Discord/xdg-run']) {
        const path = join(root, sub, `discord-ipc-${i}`);
        if (existsSync(path)) out.push(path);
      }
    }
  }
  return out;
}

/** One connection to the Discord app, speaking its framed JSON. */
class Pipe {
  private buffer = Buffer.alloc(0);
  private waiting: ((frame: { op: number; body: Record<string, unknown> } | Error) => void) | null = null;
  private closed: Error | null = null;
  private ended = false;

  private readonly socket: Socket;

  private constructor(socket: Socket) {
    this.socket = socket;
    socket.on('data', (chunk: Buffer) => {
      this.buffer = Buffer.concat([this.buffer, chunk]);
      this.pump();
    });
    const fail = (error: Error) => {
      this.closed ??= error;
      const waiting = this.waiting;
      this.waiting = null;
      waiting?.(error);
    };
    socket.on('error', fail);
    socket.on('close', () => fail(new Error('Discord closed the connection')));
  }

  /** Calls [then] when the Discord app ends the connection (it quit or restarted), not when [close] does. */
  onLost(then: () => void): void {
    this.socket.once('close', () => {
      if (!this.ended) then();
    });
  }

  static open(path: string): Promise<Pipe> {
    return new Promise((resolve, reject) => {
      const socket = connect(path);
      socket.once('connect', () => resolve(new Pipe(socket)));
      socket.once('error', reject);
    });
  }

  private pump(): void {
    if (!this.waiting || this.buffer.length < 8) return;
    const op = this.buffer.readInt32LE(0);
    const length = this.buffer.readInt32LE(4);
    if (length < 0 || length > 1_000_000) {
      this.socket.destroy(new Error(`Discord sent a frame of ${length} bytes`));
      return;
    }
    if (this.buffer.length < 8 + length) return;
    let body: Record<string, unknown> = {};
    try {
      body = JSON.parse(this.buffer.subarray(8, 8 + length).toString('utf8')) as Record<string, unknown>;
    } catch {
      /* an unreadable answer counts as an empty one */
    }
    this.buffer = this.buffer.subarray(8 + length);
    const waiting = this.waiting;
    this.waiting = null;
    waiting({ op, body });
  }

  send(op: number, payload: unknown): void {
    const body = Buffer.from(JSON.stringify(payload), 'utf8');
    const header = Buffer.alloc(8);
    header.writeInt32LE(op, 0);
    header.writeInt32LE(body.length, 4);
    this.socket.write(Buffer.concat([header, body]));
  }

  receive(timeoutMs = 5000): Promise<{ op: number; body: Record<string, unknown> }> {
    if (this.closed) return Promise.reject(this.closed);
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        this.waiting = null;
        reject(new Error('Discord did not answer'));
      }, timeoutMs);
      this.waiting = (frame) => {
        clearTimeout(timer);
        if (frame instanceof Error) reject(frame);
        else resolve(frame);
      };
      this.pump();
    });
  }

  close(): void {
    this.ended = true;
    this.socket.destroy();
  }
}

export class DiscordPresence {
  private readonly store: JsonStore<Saved>;
  private pipe: Pipe | null = null;
  private connectedAs: string | null = null;
  private status: DiscordState['gateway'] = 'off';
  private problem: string | null = null;
  private withType = true;
  /** What the page last said, and when: the card counts the song from then. */
  private wanted: { track: DiscordNowPlaying; options: DiscordPresenceOptions; at: number } | null = null;
  private retry: ReturnType<typeof setTimeout> | undefined;
  private busy: Promise<void> = Promise.resolve();
  private listeners = new Set<(state: DiscordState) => void>();

  constructor(file: string) {
    this.store = new JsonStore<Saved>(file, { enabled: true, appId: '' });
  }

  onChange(listener: (state: DiscordState) => void): () => void {
    this.listeners.add(listener);
    return () => this.listeners.delete(listener);
  }

  private appId(): string | null {
    if (BUILD_APP_ID) return BUILD_APP_ID;
    const own = this.store.get().appId.trim();
    return APP_ID.test(own) ? own : null;
  }

  get state(): DiscordState {
    const app = this.appId();
    return {
      available: true,
      // There is no account to connect: "connected" means set up (an application id to show the card as).
      // Whether the Discord app answers is \`gateway\`; the activity waits here until it does.
      connected: !!app,
      enabled: this.store.get().enabled,
      user: null,
      gateway: this.status,
      problem: !app
        ? 'This build has no Discord application of its own. Paste the id of one you made at discord.com/developers to show a card.'
        : this.problem,
    };
  }

  private changed(): void {
    const state = this.state;
    for (const listener of this.listeners) listener(state);
  }

  setEnabled(enabled: boolean): DiscordState {
    this.store.set({ enabled });
    this.schedule();
    return this.state;
  }

  setAppId(appId: string): DiscordState {
    const clean = appId.trim();
    if (clean && !APP_ID.test(clean)) throw Object.assign(new Error('A Discord application id is 17 to 20 digits'), { code: 'protocol' });
    this.store.set({ appId: clean });
    this.schedule();
    return this.state;
  }

  /** The page's now-playing (null: paused or nothing). */
  setPresence(track: DiscordNowPlaying | null, options: DiscordPresenceOptions): void {
    this.wanted = track ? { track, options, at: Date.now() } : null;
    this.schedule();
  }

  /** Runs one sync after any in progress, so frames never interleave. */
  private schedule(): void {
    this.busy = this.busy.then(() => this.sync()).catch(() => undefined);
  }

  private disconnect(): void {
    this.pipe?.close();
    this.pipe = null;
    this.connectedAs = null;
  }

  private async sync(): Promise<void> {
    clearTimeout(this.retry);
    const app = this.appId();
    if (!this.store.get().enabled || !app) {
      if (this.pipe) await this.setActivity(null).catch(() => undefined);
      this.disconnect();
      this.status = 'off';
      this.changed();
      return;
    }
    if (this.pipe && this.connectedAs !== app) {
      await this.setActivity(null).catch(() => undefined);
      this.disconnect();
    }
    if (!this.pipe) {
      // Nothing to show and no connection: don't open one just to say nothing.
      if (!this.wanted) return;
      this.status = 'connecting';
      this.changed();
      this.pipe = await this.open(app);
      if (!this.pipe) {
        this.status = 'error';
        this.problem = "Discord isn't running on this computer. Open it and the card appears within a few seconds.";
        this.changed();
        this.retry = setTimeout(() => this.schedule(), RETRY_MS);
        return;
      }
      this.connectedAs = app;
      const pipe = this.pipe;
      pipe.onLost(() => {
        if (this.pipe !== pipe) return;
        this.disconnect();
        this.status = 'error';
        this.problem = 'Discord closed. The card comes back when it opens again.';
        this.changed();
        this.schedule();
      });
      this.status = 'ready';
      this.problem = null;
      this.changed();
    }
    try {
      const wanted = this.wanted;
      await this.setActivity(wanted ? activityOf(wanted.track, wanted.options, this.withType, wanted.at) : null);
    } catch {
      this.disconnect();
      this.status = 'error';
      this.problem = 'Lost the connection to Discord; trying again.';
      this.changed();
      this.retry = setTimeout(() => this.schedule(), RETRY_MS);
    }
  }

  private async open(app: string): Promise<Pipe | null> {
    for (const path of candidates()) {
      try {
        const pipe = await Pipe.open(path);
        pipe.send(OP_HANDSHAKE, { v: 1, client_id: app });
        const { op, body } = await pipe.receive();
        if (op === OP_CLOSE || body.evt !== 'READY') {
          pipe.close();
          continue;
        }
        return pipe;
      } catch {
        // Not this one; the next.
      }
    }
    return null;
  }

  private async setActivity(activity: Record<string, unknown> | null): Promise<void> {
    const pipe = this.pipe;
    if (!pipe) return;
    pipe.send(OP_FRAME, { cmd: 'SET_ACTIVITY', args: { pid: process.pid, activity }, nonce: randomUUID() });
    const { op, body } = await pipe.receive();
    if (op === OP_CLOSE) throw new Error('Discord closed the connection');
    // An older Discord refuses the activity type; then the card goes without it.
    if (body.evt === 'ERROR' && this.withType && activity) {
      this.withType = false;
      const wanted = this.wanted;
      if (wanted) await this.setActivity(activityOf(wanted.track, wanted.options, false));
    }
  }

  /** The window closed for good: the card comes down. */
  async shutdown(): Promise<void> {
    clearTimeout(this.retry);
    await this.setActivity(null).catch(() => undefined);
    this.disconnect();
  }
}
