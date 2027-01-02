import { newPrivateKey, publicKeyOf, sha256, signId, toHex } from './crypto';

/** One Nostr event (NIP-01), as relays pass them around. */
export interface NostrEvent {
  id: string;
  pubkey: string;
  created_at: number;
  kind: number;
  tags: string[][];
  content: string;
  sig: string;
}

/**
 * What to ask a relay for to hear [kind] on [tags] from now on. `limit: 0` leaves out anything it might
 * have kept. Not `since` this device's own clock: relays hold live events to that too, by the sender's
 * clock, so a device half a minute fast heard nothing at all. The app asks the same way.
 */
export const liveFilter = (kind: number, tags: string[]) => ({ kinds: [kind], '#t': tags, limit: 0 });

/** Builds and signs an event; [privateKey] is this session's key. */
export async function signedEvent(privateKey: Uint8Array, kind: number, tags: string[][], content: string, created_at = Math.floor(Date.now() / 1000)): Promise<NostrEvent> {
  const pubkey = publicKeyOf(privateKey);
  // NIP-01's serialization is JSON's own escaping of [0, pubkey, created_at, kind, tags, content].
  const id = await sha256(JSON.stringify([0, pubkey, created_at, kind, tags, content]));
  return { id: toHex(id), pubkey, created_at, kind, tags, content, sig: signId(id, privateKey) };
}

function eventOf(value: unknown): NostrEvent | null {
  const e = value as NostrEvent;
  return e && typeof e.id === 'string' && typeof e.pubkey === 'string' && typeof e.content === 'string' && Array.isArray(e.tags) ? e : null;
}

/**
 * Several public relays at once, all carrying one subscription, as the app's
 * RelayPool: every event goes to every connected relay and each one coming in
 * is handed on once, so a room keeps working while any one relay does.
 * Dropped connections come back with growing pauses.
 */
/**
 * Relays that failed this many times in a row without ever opening are left
 * alone for a long while, by every pool (Connect, Listen Together, phone
 * sign-in): each attempt is an error in the console, and the others carry the
 * messages anyway. Not for good: after a bad connection that was every one of
 * them, and nothing worked until the page was loaded again.
 */
export const GIVE_UP_AFTER = 4;
/** How long a relay given up on is left alone before one more try. */
export const DEAD_PAUSE_MS = 15 * 60_000;
const failures = new Map<string, number>();
/** Until when each relay given up on is left alone. */
const restsUntil = new Map<string, number>();
const everOpened = new Set<string>();
/** The browser says there's no network at all: a connection that fails then says nothing about the relay. */
const offline = () => typeof navigator !== 'undefined' && navigator.onLine === false;
function failed(url: string): void {
  if (offline()) return;
  failures.set(url, (failures.get(url) ?? 0) + 1);
  if (isDeadRelay(url)) restsUntil.set(url, Date.now() + DEAD_PAUSE_MS);
}
/** The pools running now, told when the network is back. */
const running = new Set<RelayPool>();
/** The network is back: what failed without it is forgotten, and every pool connects now, not after its pause. */
export function networkBack(): void {
  failures.clear();
  restsUntil.clear();
  for (const pool of [...running]) pool.reconnect();
}
if (typeof window !== 'undefined') window.addEventListener?.('online', networkBack);
export const isDeadRelay = (url: string) => !everOpened.has(url) && (failures.get(url) ?? 0) >= GIVE_UP_AFTER;
/** For tests. */
export function resetRelayHealth(): void {
  failures.clear();
  restsUntil.clear();
  everOpened.clear();
  marks.clear();
  missedAt.clear();
  lastRefused.clear();
  delays.clear();
  measuredAt.clear();
}

/**
 * Why a relay turned an event or a subscription away, read from what it said: NIP-01's prefixes
 * ("rate-limited:", "blocked:", "auth-required:"...) and the ways relays say the same without them
 * ("banned: too many rate-limit violations", "pubkey is not in our web of trust"). As Refusal in the app.
 */
export type Refusal = 'duplicate' | 'rateLimited' | 'banned' | 'authRequired' | 'unwelcome' | 'invalid' | 'other';

export function refusalOf(reason: string): Refusal {
  const r = reason.toLowerCase();
  const prefix = r.includes(':') ? r.slice(0, r.indexOf(':')).trim() : '';
  const has = (...words: string[]) => words.some((w) => r.includes(w));
  // "mute:": nobody was listening for an ephemeral event, as is usual for Connect's: no fault.
  if (prefix === 'duplicate' || prefix === 'mute') return 'duplicate';
  if (prefix === 'auth-required') return 'authRequired';
  if (prefix === 'blocked' || prefix === 'banned' || has('banned', 'blocked', 'blacklist')) return 'banned';
  if (prefix === 'rate-limited' || has('rate-limit', 'rate limit', 'ratelimit', 'too many', 'too fast', 'slow down')) return 'rateLimited';
  if (prefix === 'pow' || prefix === 'restricted' ||
    has('web of trust', 'wot', 'not allowed', 'whitelist', 'allowlist', 'paid', 'payment', 'policy', 'proof of work', 'not accepted', 'unauthorized')) return 'unwelcome';
  if (has('auth')) return 'authRequired';
  if (prefix === 'invalid' || has('too large', 'too big', 'too old', 'in the future', 'expired')) return 'invalid';
  return 'other';
}

const MAX_PAUSE_MS = 6 * 3_600_000;

/** The wait a relay asked for ("try again in 30 seconds"), in ms; null when it named none. */
export function retryAfter(reason: string): number | null {
  const m = /(?:again in|after|wait)\s+(\d+)\s*(ms|s|sec|second|m|min|minute|h|hour)?/i.exec(reason);
  if (!m) return null;
  const n = Number(m[1]);
  const unit = (m[2] ?? '').toLowerCase();
  const ms = unit === 'ms' ? n : unit.startsWith('m') ? n * 60_000 : unit.startsWith('h') ? n * 3_600_000 : n * 1_000;
  return Math.min(Math.max(ms, 1_000), MAX_PAUSE_MS);
}

/**
 * What the relays have said about this browser, kept for the session and shared by every pool:
 * one that banned it isn't reached again by the next pool to start. A relay that refuses again
 * after its pause waits twice as long; one that takes an event is forgiven.
 */
interface Mark { until: number; pause: number; disconnect: boolean; why: Refusal }
const marks = new Map<string, Mark>();
/** When each relay last turned something away: one that did lately is picked after the others. */
const lastRefused = new Map<string, number>();
/** How long each relay takes to pass an event on, as measured here (smoothed), in ms, and when last measured. */
const delays = new Map<string, number>();
const measuredAt = new Map<string, number>();
/** A measurement this old says nothing any more: the relay counts as not yet measured. */
const STALE_MS = 10 * 60_000;
/** How long a relay has to pass one of this browser's events back before it counts as missed. */
const ECHO_WAIT_MS = 8_000;
const TROUBLE_MS = 3_600_000;
/** Up to this a relay counts as quick (differences below it, from where in the world a browser is, change nothing); up to SLOW_MS slow. */
const QUICK_MS = 1_500;
const SLOW_MS = 5_000;
/** [url] passed one of this browser's events back after [ms]. */
export function passedOn(url: string, ms: number, now = Date.now()): void {
  const m = Math.min(Math.max(ms, 0), 60_000);
  // An old measurement weighs nothing: a relay that changed is seen for what it is now.
  const d = now - (measuredAt.get(url) ?? -Infinity) < STALE_MS ? delays.get(url) : undefined;
  delays.set(url, d === undefined ? m : d * 0.7 + m * 0.3);
  measuredAt.set(url, now);
}
/**
 * When each relay last kept one of this browser's events from coming back: it takes events (its OK may
 * be quick) and doesn't pass them on. Kept apart from its speed, and until one comes back.
 */
const missedAt = new Map<string, number>();
/** [url] didn't pass one of this browser's events back in time: put after those that do until one comes back. */
export const missed = (url: string, now = Date.now()) => void missedAt.set(url, now);
/** One of this browser's events came back from [url]: it passes them on. */
export const delivered = (url: string) => void missedAt.delete(url);
/**
 * [urls] best first, as met here: those that refused something in the last hour last, then those slow
 * to pass an event on (in broad steps only), and among the rest the order they came in, or with [spread]
 * (a Connect group's tag) an order of that text's own, so no relay carries every group. As RelayHealth.ranked.
 */
export const ranked = (urls: string[], now = Date.now(), spread: string | null = null) => {
  const trouble = (u: string) => (now - (lastRefused.get(u) ?? -Infinity) < TROUBLE_MS ? 1 : 0);
  const lost = (u: string) => (now - (missedAt.get(u) ?? -Infinity) < STALE_MS ? 1 : 0);
  const slow = (u: string) => {
    const d = now - (measuredAt.get(u) ?? -Infinity) < STALE_MS ? delays.get(u) : undefined;
    return d === undefined || d <= QUICK_MS ? 0 : d <= SLOW_MS ? 1 : 2;
  };
  return urls.map((u, i) => ({ u, i })).sort((a, b) => trouble(a.u) - trouble(b.u) || lost(a.u) - lost(b.u) || slow(a.u) - slow(b.u) ||
    (spread === null ? 0 : spot(spread, a.u) - spot(spread, b.u)) || a.i - b.i).map((x) => x.u);
};
/** Where [url] comes for [spread], the lowest first; the same number as RelayHealth.spot in the app. */
export function spot(spread: string, url: string): number {
  const text = `${url}|${spread}`;
  let h = 0x811c9dc5;
  for (let i = 0; i < text.length; i++) h = Math.imul(h ^ text.charCodeAt(i), 0x01000193);
  h = Math.imul(h ^ (h >>> 16), 0x85ebca6b);
  h = Math.imul(h ^ (h >>> 13), 0xc2b2ae35);
  return (h ^ (h >>> 16)) >>> 0;
}
export const mayPublish = (url: string, now = Date.now()) => now >= (marks.get(url)?.until ?? 0);
export const connectAfter = (url: string) => { const m = marks.get(url); return m?.disconnect ? m.until : 0; };
export const accepted = (url: string) => { marks.delete(url); };
/** Notes [why] from [url]; the new mark, or null when it's still within the last one. */
export function noteRefusal(url: string, why: Refusal, asked: number | null = null, now = Date.now()): Mark | null {
  if (why === 'duplicate') return null;
  if (why !== 'invalid') lastRefused.set(url, now);
  const before = marks.get(url);
  if (before && now < before.until) return null;
  if (why === 'invalid') return { until: 0, pause: 0, disconnect: false, why };
  const again = before?.why === why ? before.pause : null;
  let pause: number;
  let disconnect = false;
  if (why === 'rateLimited') pause = Math.min(asked ?? (again ? again * 2 : 30_000), 10 * 60_000);
  else if (why === 'banned') { pause = Math.min(asked ?? (again ? again * 2 : 30 * 60_000), MAX_PAUSE_MS); disconnect = true; }
  else if (why === 'unwelcome' || why === 'authRequired') { pause = Math.min(again ? again * 4 : 3_600_000, MAX_PAUSE_MS); disconnect = true; }
  else pause = Math.min(asked ?? (again ? again * 2 : 60_000), 10 * 60_000);
  const mark = { until: now + pause, pause, disconnect, why };
  marks.set(url, mark);
  return mark;
}

const AUTH_KIND = 22242;
/** How long after a relay closes the subscription it is asked again. */
const RESUBSCRIBE_MS = 30_000;

export class RelayPool {
  private sockets = new Map<string, WebSocket>();
  private open = new Set<string>();
  private seen = new Set<string>();
  /** The open relays that have sent their EOSE since they opened. */
  private through = new Set<string>();
  private closed = false;
  private timers = new Set<ReturnType<typeof setTimeout>>();
  /** The relays waiting to be connected to again. */
  private waiting = new Map<string, ReturnType<typeof setTimeout>>();
  /** Relays whose subscription was closed on their side: open, but heard nothing on. */
  private unsubscribed = new Set<string>();
  /** Each relay's last AUTH challenge (NIP-42), and the relays answered on their current connection. */
  private challenges = new Map<string, string>();
  private authed = new Set<string>();
  /** The events sent lately, by id: one a relay wanted a login for goes again once logged in. */
  private recent = new Map<string, string>();
  /**
   * The events sent lately that should come back (on a tag this pool listens on), by id: each relay sent
   * to, and when. One that doesn't pass it back in ECHO_WAIT_MS counts as slow: a relay that takes events
   * and stops passing them on must not look quick.
   */
  private awaiting = new Map<string, Map<string, number>>();
  /** The events sent lately, by id: each relay sent to, and when, until it answers OK. */
  private answering = new Map<string, Map<string, number>>();
  private authKey: Uint8Array | null = null;

  constructor(
    private readonly urls: string[],
    private readonly filter: Record<string, unknown>,
    private readonly onEvent: (event: NostrEvent) => void,
    private readonly onConnected: (count: number) => void,
    /** How many relays are open and how many of them have sent everything they keep (their EOSE) since. */
    private readonly onCatchUp: (open: number, done: number) => void = () => {},
    /** What relays that serve this browser equally well are ordered by (see [ranked]). */
    private readonly spread: string | null = null,
  ) {}

  start(): void {
    running.add(this);
    for (const url of this.urls) this.connect(url, 2_000);
  }

  /** Connects now to every relay waiting for its next try. */
  reconnect(): void {
    for (const [url, timer] of [...this.waiting]) {
      clearTimeout(timer);
      this.waiting.delete(url);
      this.connect(url, 2_000);
    }
  }

  private connectIn(url: string, backoff: number, wait: number): void {
    clearTimeout(this.waiting.get(url));
    this.waiting.set(url, setTimeout(() => { this.waiting.delete(url); this.connect(url, backoff); }, wait));
  }

  private connect(url: string, backoff: number): void {
    if (this.closed) return;
    // Banned, not wanted there, or given up on: no connection at all until it's worth trying again.
    const wait = Math.max(connectAfter(url), restsUntil.get(url) ?? 0) - Date.now();
    if (wait > 0) return this.connectIn(url, backoff, wait);
    let ws: WebSocket;
    try {
      ws = new WebSocket(url);
    } catch {
      return this.retry(url, backoff);
    }
    this.sockets.set(url, ws);
    ws.onopen = () => {
      backoff = 2_000;
      failures.delete(url);
      restsUntil.delete(url);
      everOpened.add(url);
      this.open.add(url);
      this.through.delete(url);
      this.onConnected(this.open.size);
      this.counted();
      ws.send(this.subscription());
    };
    ws.onmessage = (m) => this.handle(url, typeof m.data === 'string' ? m.data : '');
    ws.onclose = () => {
      this.through.delete(url);
      this.unsubscribed.delete(url);
      this.authed.delete(url);
      this.challenges.delete(url);
      if (this.open.delete(url)) {
        this.onConnected(this.open.size);
        this.counted();
      } else failed(url);
      this.retry(url, backoff);
    };
  }

  private retry(url: string, backoff: number): void {
    if (!this.closed) this.connectIn(url, Math.min(backoff * 2, 60_000), backoff);
  }

  private counted(): void {
    let done = 0;
    for (const u of this.through) if (this.open.has(u)) done++;
    this.onCatchUp(this.open.size, done);
  }

  private handle(url: string, text: string): void {
    let msg: unknown;
    try {
      msg = JSON.parse(text);
    } catch {
      return;
    }
    if (Array.isArray(msg) && msg[0] === 'EOSE') {
      if (this.open.has(url) && !this.through.has(url)) {
        this.through.add(url);
        this.counted();
      }
      return;
    }
    if (Array.isArray(msg) && msg[0] === 'OK') {
      if (msg[2] === true) {
        accepted(url);
        // How long the relay took to take it: its speed, measured on every event sent, as most no longer
        // come back here (they go to the other devices' inboxes).
        const at = this.answering.get(String(msg[1]))?.get(url);
        if (at !== undefined) {
          this.answering.get(String(msg[1]))!.delete(url);
          passedOn(url, Date.now() - at);
        }
      }
      else if (msg[2] === false) void this.refused(url, typeof msg[3] === 'string' ? msg[3] : '', this.recent.get(String(msg[1])) ?? null);
      return;
    }
    if (Array.isArray(msg) && msg[0] === 'AUTH' && typeof msg[1] === 'string') {
      this.challenges.set(url, msg[1]);
      return;
    }
    // The subscription itself turned away: what's said is read the same way.
    if (Array.isArray(msg) && msg[0] === 'CLOSED') {
      this.unsubscribed.add(url);
      const reason = typeof msg[2] === 'string' ? msg[2] : '';
      // Closed for anything but a login it took, or a relay let go of: subscribed again in a while,
      // or nothing would be heard there until the next reconnect.
      void (reason.trim() ? this.refused(url, reason, this.subscription()) : Promise.resolve(false)).then((handled) => {
        if (!handled) this.resubscribeLater(url);
      });
      return;
    }
    if (!Array.isArray(msg) || msg[0] !== 'EVENT') return;
    const event = eventOf(msg[2]);
    if (!event) return;
    // One of this pool's own, back from the relay: it passes events on (its speed is its OK's).
    if (this.awaiting.get(event.id)?.delete(url)) delivered(url);
    if (this.seen.has(event.id)) return;
    this.remember(event.id);
    this.onEvent(event);
  }

  private remember(id: string): void {
    this.seen.add(id);
    if (this.seen.size > 2000) this.seen.delete(this.seen.values().next().value!);
  }

  private subscription(): string {
    return JSON.stringify(['REQ', 'room', this.filter]);
  }

  /**
   * [url] turned something away for [reason]: a login it asks for is given and [resend] (the event or
   * subscription refused) goes again; anything else is noted, and a relay that won't have this
   * browser is let go of altogether.
   */
  private async refused(url: string, reason: string, resend: string | null): Promise<boolean> {
    const why = refusalOf(reason);
    if (why === 'duplicate') return false;
    const ws = this.sockets.get(url);
    if (why === 'authRequired' && !this.authed.has(url) && this.challenges.has(url) && ws) {
      this.authed.add(url);
      this.authKey ??= newPrivateKey();
      const auth = await signedEvent(this.authKey, AUTH_KIND, [['relay', url], ['challenge', this.challenges.get(url)!]], '');
      if (ws.readyState !== WebSocket.OPEN) return false;
      ws.send(JSON.stringify(['AUTH', auth]));
      if (resend) {
        // The subscription asked for again: heard on once more.
        if (resend === this.subscription()) this.unsubscribed.delete(url);
        ws.send(resend);
      }
      return true;
    }
    // A login already given (or none possible) and still refused: it doesn't want this browser.
    const mark = noteRefusal(url, why === 'authRequired' ? 'unwelcome' : why, retryAfter(reason));
    if (mark?.disconnect) ws?.close(1000);
    return !!mark?.disconnect;
  }

  /** Asks [url] for the events again in a while, on the same connection if it's still open. */
  private resubscribeLater(url: string): void {
    const ws = this.sockets.get(url);
    if (!ws) return;
    const timer = setTimeout(() => {
      this.timers.delete(timer);
      if (!this.closed && this.sockets.get(url) === ws && ws.readyState === WebSocket.OPEN) {
        ws.send(this.subscription());
        this.unsubscribed.delete(url);
      }
    }, RESUBSCRIBE_MS);
    this.timers.add(timer);
  }

  private sent(id: string, frame: string, now: number): void {
    this.recent.set(id, frame);
    if (this.recent.size > 32) this.recent.delete(this.recent.keys().next().value!);
  }

  /** Notes that [event], sent to [to] at [now], should come back from each, and counts the ones overdue. */
  private await(event: NostrEvent, to: string[], now: number): void {
    for (const [id, sent] of this.awaiting) {
      for (const [url, at] of sent) if (now - at > ECHO_WAIT_MS) { sent.delete(url); missed(url, now); }
      if (!sent.size) this.awaiting.delete(id);
    }
    const tags = (this.filter['#t'] as string[] | undefined) ?? [];
    const comesBack = event.tags.some((t) => t[0] === 't' && tags.includes(t[1] ?? ''));
    if (to.length) this.answering.set(event.id, new Map(to.map((u) => [u, now])));
    if (this.answering.size > 64) this.answering.delete(this.answering.keys().next().value!);
    if (comesBack && to.length) this.awaiting.set(event.id, new Map(to.map((u) => [u, now])));
    if (this.awaiting.size > 64) this.awaiting.delete(this.awaiting.keys().next().value!);
  }

  /** The relays heard on now, the best of them (by [ranked]) first. */
  hearing(): string[] {
    return ranked(this.urls.filter((u) => this.open.has(u) && !this.unsubscribed.has(u)), Date.now(), this.spread);
  }

  reachable(): string[] {
    const now = Date.now();
    return ranked(this.urls.filter((u) => this.open.has(u) && mayPublish(u, now)), now, this.spread);
  }

  publishTo(event: NostrEvent, relays: string[]): boolean {
    const now = Date.now();
    const targets = relays
      .filter((u) => this.open.has(u) && mayPublish(u, now))
      .map((u) => this.sockets.get(u))
      .filter((ws): ws is WebSocket => ws?.readyState === WebSocket.OPEN);
    if (!targets.length) return this.publish(event);
    this.remember(event.id); // our own copy coming back isn't news
    const frame = JSON.stringify(['EVENT', event]);
    this.sent(event.id, frame, now);
    this.await(event, relays.filter((u) => this.open.has(u) && mayPublish(u, now) && this.sockets.get(u)?.readyState === WebSocket.OPEN), now);
    targets.forEach((ws) => ws.send(frame));
    return true;
  }

  /** Sends [event] to every connected relay that takes it; false if none is connected. */
  publish(event: NostrEvent): boolean {
    this.remember(event.id); // our own copy coming back isn't news
    const frame = JSON.stringify(['EVENT', event]);
    const now = Date.now();
    this.sent(event.id, frame, now);
    const to: string[] = [];
    for (const url of this.open) {
      if (!mayPublish(url, now)) continue;
      const ws = this.sockets.get(url);
      if (ws?.readyState === WebSocket.OPEN) {
        ws.send(frame);
        to.push(url);
      }
    }
    this.await(event, to, now);
    return to.length > 0;
  }

  close(): void {
    this.closed = true;
    running.delete(this);
    this.timers.forEach(clearTimeout);
    this.waiting.forEach(clearTimeout);
    this.waiting.clear();
    this.sockets.forEach((ws) => ws.close(1000));
    this.sockets.clear();
    this.open.clear();
    this.onConnected(0);
  }
}
