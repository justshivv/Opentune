import { newPrivateKey, publicKeyOf, toHex } from '@/together/crypto';
import { RelayPool, signedEvent, type NostrEvent } from '@/together/nostr';
import { CONNECT_RELAYS, type Transport, type TransportFactory } from '@/together/session';
import type { ConnectGroup } from './group';
import { decode, fitted, MAX_QUEUE, queueId, type Ack, type Command, type ConnectMsg, type CTrack, type SettingsMsg, type StateMsg } from './messages';

export const KIND = 21421;
export const NOT_ANSWERING = "{0} isn't answering";
export const CANT_PLAY = "Can't play this on {0}";
export const NEEDS_TAP = 'Click in {0} first, then try again';

/** What Connect needs from this device's player; ConnectPlayer on the phone. */
export interface ConnectPlayer {
  snapshot(): Snapshot | null;
  play(): void;
  pause(): void;
  next(): void;
  previous(): void;
  seekTo(ms: number): void;
  setVolume(v: number): void;
  /** [smart]: smart shuffle, where this device can; plain shuffle otherwise. */
  setShuffle(on: boolean, smart?: boolean): void;
  setAutoplay(on: boolean): void;
  /** "off", "all" or "one". */
  setRepeat(mode: string): void;
  playTrack(t: CTrack): void;
  addToQueue(ts: CTrack[]): void;
  /** [ts] right after the song playing, in their order. */
  playNext(ts: CTrack[]): void;
  /**
   * Plays, or takes out, entry [at] of the queue this device last told
   * (Snapshot.queue) when it's still [id]; otherwise the first one that is.
   * False when there's none.
   */
  playQueued(at: number, id: string): boolean;
  removeQueued(at: number, id: string): boolean;
  /** Moves Up Next's entry [from] ([id]) to [to]; false when it isn't there. Optional: added after the others. */
  moveQueued?(from: number, to: number, id: string): boolean;
  /** Loads [queue] from [index] at [pos] ms; false when none of it can play here. */
  load(queue: CTrack[], index: number, pos: number, playing: boolean): boolean;
  /** True while this device can't start sound by itself (a browser tab nobody has clicked in yet). */
  needsTap?(): boolean;
}

export interface Snapshot {
  track: CTrack | null;
  private: boolean;
  /** Moving: the clock other devices run on for this one. Not while it stalls to load. */
  playing: boolean;
  /** Meant to play, stalled or not: starting to play is judged by this, so a stall ending isn't a start. */
  wants?: boolean;
  pos: number;
  /** What comes after [track]. */
  queue: CTrack[];
  volume: number;
  shuffle: boolean;
  smart?: boolean;
  canSmart?: boolean;
  /** Null where this device has no such thing. */
  autoplay?: boolean | null;
  repeat: string;
  /** How it sounds here, in this device's words; null when it can't say. */
  quality?: string | null;
}

/** How many left groups a presence names (the newest). */
export const MAX_LEFT = 8;
/** How long after another device of the group is first heard the former groups may be told anything. */
const HEAR_ALL_MS = 1500;
/** What this version says of a presence's `doors`. */
export const DOORS = 2;
/** How long former groups wait for a device of this version before they're told anyway (only older ones answer). */
const OLDER_ONLY_MS = 10_000;

export interface Device {
  id: string;
  name: string;
  form: string;
  lastSeen: number;
  state: StateMsg | null;
  /** When, on this device's clock, [state] was true: the moment it was sent, as near as the clocks' difference is known. */
  receivedAt: number;
  /** When it took the music (see StateMsg.since), on this device's clock. */
  since: number;
  /** What its presence said of `doors` (messages.ts); none before one was heard (a state can come first). */
  doors?: number;
  /** Its presence says it found the group's secret in the account in the clear. */
  seen?: boolean;
}

/**
 * Meant to play, stalled to load or not: who has the music is judged by this,
 * and play/pause buttons for the device go by it. A device too old to say is
 * taken at its `playing`.
 */
export const meant = (s: StateMsg | null | undefined): boolean => !!(s?.wants ?? s?.playing);

/** Where its song is now, counting on from its last state while it moves. */
export const positionAt = (d: Device, now: number) =>
  d.state ? (d.state.playing ? (d.state.pos ?? 0) + Math.max(0, now - d.receivedAt) : (d.state.pos ?? 0)) : 0;
const hasSomething = (d: Device) => !!d.state && (!!d.state.track || !!d.state.private);

export interface ConnectView {
  myId: string;
  myName: string;
  relays: number;
  devices: Device[];
  activeId: string | null;
  pending: string[];
}

export const controllingOf = (v: ConnectView | null): Device | null =>
  v && v.activeId && v.activeId !== v.myId ? (v.devices.find((d) => d.id === v.activeId) ?? null) : null;

export interface Timings {
  presenceMs: number;
  goneMs: number;
  /** How often the state goes out while a song plays and another device is there to hear it. */
  stateMs: number;
  /** How long a queue left out of the state ([kept]) goes before it's sent again whole. */
  queueMs: number;
  /** [stateMs] on a metered network (mobile data, data saver): a change still goes out at once. */
  meteredStateMs?: number;
  /** At least this long between presences sent because a relay was lost here. */
  hearsMs?: number;
  commandMs: number;
  transferMs: number;
  tickMs: number;
}
/** How long a play or pause pressed here outlasts reports from before it landed. */
const GUESS_MS = 1_500;
/** The same for a place pressed (a seek, a skip): the command goes, the player settles, its report comes back. */
const PLACE_MS = 3_000;
/** How far off a pressed place a report can be and still be after it. */
const PLACE_SLACK_MS = 2_000;
/** How often a device may be asked for its queue whole. */
const ASK_FULL_MS = 5_000;
/** How long a device dropped after a silence still gets the states in its inbox. */
const DROPPED_KEEP_MS = 120_000;
/** A message's trip is never counted longer than this: one held up longer is late, not news. */
const MAX_TRANSIT_MS = 5_000;
const MAX_RTT_MS = 20_000;
/** A clock measured on a slower trip replaces the best one once that's this old. */
const OFFSET_KEEP_MS = 10 * 60_000;
const PING_TRIES = 3;
const PING_RETRY_MS = 2_000;
/** How much later another device has to have taken the music for this one to stop for it. */
const YIELD_MS = 1_500;
/** A handover's target taking the music this long before it was sent still counts as taking it. */
const TOOK_SLACK_MS = 2_000;
/** Entry [at] of [q] when it's still [track]; otherwise the first that is. */
function indexAt(q: CTrack[], at: number, track: CTrack): number | null {
  if (q[at]?.id === track.id) return at;
  const i = q.findIndex((t) => t.id === track.id);
  return i >= 0 ? i : null;
}
/**
 * Pressed here for a device a moment ago: play/pause, shuffle, smart shuffle,
 * repeat, autoplay and its Up Next as changed here until [until]; a place in a
 * song (a seek, a skip, and the song skipped to as [track]) until [placeUntil],
 * set at [placeAt].
 */
interface Guess {
  until: number;
  playing?: boolean;
  shuffle?: boolean;
  smart?: boolean;
  repeat?: string;
  autoplay?: boolean;
  queue?: CTrack[];
  placeUntil?: number;
  placeAt?: number;
  pos?: number;
  track?: string;
}
/** How often a device left in a former group is told again where the others went. */
const FORWARD_MS = 60_000;
const DEFAULT_TIMINGS: Timings = { presenceMs: 30_000, goneMs: 75_000, stateMs: 10_000, queueMs: 120_000, commandMs: 5_000, transferMs: 8_000, tickMs: 1_000 };

/** What's meant here: wants, or moving for a player that can't say. */
const wants = (s: Snapshot | null | undefined): boolean => !!(s?.wants ?? s?.playing);
const has = (s: Snapshot | null | undefined): boolean => !!s && (!!s.track || s.private);

/** The group's tag comes first in the filter (see start); the relays are ordered by it, so each group uses its own few. */
const relays: TransportFactory = (filter, onEvent, onConnected) =>
  new RelayPool(CONNECT_RELAYS, filter, onEvent, onConnected, undefined, (filter['#t'] as string[] | undefined)?.[0] ?? null);
const METERED_STATE_MS = 30_000;
/** How many relays each device should hear a state on, where there are that many. */
export const ROUTE_COPIES = 2;
/** How many relays a routine presence goes to with no other device here, and every which one goes to all of them. */
export const ALONE_COPIES = 3;
export const EVERYWHERE_EVERY = 4;
/** A presence goes out this soon after the last when the relays this browser hears on changed. */
const HEARS_MS = 5_000;
/** On mobile data or with data saver on, as far as the browser says. */
const browserMetered = (): boolean => {
  const c = (navigator as Navigator & { connection?: { saveData?: boolean; type?: string } }).connection;
  return !!c?.saveData || c?.type === 'cellular';
};

/**
 * The relays a state goes to: as few as give every device [copies] it hears on and this one can reach
 * (all such, where there are fewer), in the order that suits them all best ([reach] and each of [hears]
 * best first). Null for every relay: a device that didn't say where it hears (one too old to), or one
 * this browser can't reach on any relay it hears on. As ConnectSession.route in the app.
 */
export function route(reach: string[], hears: (string[] | null | undefined)[], copies = ROUTE_COPIES): string[] | null {
  if (!reach.length || !hears.length) return null;
  const needs: string[][] = [];
  for (const h of hears) {
    if (!h) return null;
    const n = reach.filter((r) => h.includes(r));
    if (!n.length) return null;
    needs.push(n);
  }
  // Each relay's places in every list added up (one a device doesn't hear on counts as past the end of
  // its list), the lowest first: the devices settle on the same few without saying more than where they hear.
  const miss = reach.length + 1;
  const place = (list: string[], r: string) => { const i = list.indexOf(r); return i >= 0 ? i : list.length + miss; };
  const score = (r: string, i: number) => i + hears.reduce((sum, h) => sum + place(h!, r), 0);
  const ranked = reach.map((r, i) => ({ r, i, s: score(r, i) })).sort((a, b) => a.s - b.s || a.i - b.i).map((x) => x.r);
  const chosen = new Set<string>();
  for (const n of needs) {
    let have = n.filter((r) => chosen.has(r)).length;
    const want = Math.min(copies, n.length);
    for (const r of ranked) {
      if (have >= want) break;
      if (n.includes(r) && !chosen.has(r)) { chosen.add(r); have++; }
    }
  }
  return reach.filter((r) => chosen.has(r));
}
const newId = () => crypto.randomUUID().replace(/-/g, '').slice(0, 12);

interface Pending {
  to: string;
  timer: ReturnType<typeof setTimeout>;
  onAck: (a: Ack) => void;
}

/**
 * One device's part in its group, a port of ConnectSession.kt: says it's
 * here, tells the others what it plays, follows what they play, and passes
 * commands and handovers between them.
 */
export class ConnectSession {
  private readonly key = newPrivateKey();
  private readonly myPub = publicKeyOf(this.key);
  private pool: Transport | null = null;
  private seq = 0;
  private readonly devices = new Map<string, Device>();
  // Relays deliver late, out of order and more than once. Each message is taken once; a report or
  // a presence only over an older one of its kind, and a command or handover for this device only
  // over older ones, so a late copy never undoes what came after it. An answer counts whenever it
  // comes: what followed it can't make it stale.
  private readonly seen = new Set<string>();
  private readonly lastSeq = new Map<string, number>();
  private readonly lastState = new Map<string, number>();
  private readonly lastPresence = new Map<string, number>();
  private readonly lastControl = new Map<string, number>();
  private readonly lastSettings = new Map<string, number>();
  /** The seq of each device's goodbye: anything it said before that is over. */
  private readonly leftAt = new Map<string, number>();
  /** Each other device's clock against this one's (theirs minus mine), from the quickest round trip over the relays. */
  private readonly offsets = new Map<string, { offset: number; rtt: number; at: number }>();
  private readonly pinged = new Map<string, { at: number; unanswered: number }>();
  private readonly pending = new Map<string, Pending>();
  /** Pressed here for a device a moment ago: until when, and what it was. */
  private readonly guesses = new Map<string, Guess>();
  private mine: Snapshot | null = null;
  private mineAt = 0;
  private lastStateSent = 0;
  private lastPresenceSent = 0;
  /** The queue the last state that carried one carried (its JSON), and when: the states after it can leave it out. */
  private queueSent: string | null = null;
  private queueSentAt = 0;
  /** The devices that take a state without its queue (see the presence's [lite]). */
  private readonly lite = new Set<string>();
  /** The relays each device said it hears on, best for it first (the presence's [hears]); missing for one that didn't say. */
  private readonly hearsOf = new Map<string, string[]>();
  /** The inbox each device said it listens under too (see inboxFor). */
  private readonly withInbox = new Map<string, string>();
  /**
   * Devices dropped after a silence, by id: their inbox and when. The states still go there a while, as
   * they went on following the group's tag before inboxes, until they say they're here.
   */
  private readonly droppedInboxes = new Map<string, { inbox: string; at: number }>();
  /**
   * The tag this session listens under besides the group's, as ConnectSession.newInbox in the app: random, new
   * each time, so nothing a relay sees ties it to this browser across sessions. Its presence names it.
   */
  private readonly inbox = toHex(crypto.getRandomValues(new Uint8Array(16)));
  /** The relays this browser last said it hears on. */
  private hearsSaid = '';
  /**
   * Each device's Up Next as it last said it whole: what a state leaving it out means. Kept apart
   * from what's on screen, which a guess (an entry taken out here) may have changed.
   */
  private readonly reported = new Map<string, CTrack[]>();
  /** When each device was last asked for its queue whole. */
  private readonly askedFull = new Map<string, number>();
  private ticker: ReturnType<typeof setInterval> | null = null;
  private sending: Promise<void> = Promise.resolve();
  /** The id of the queue the last whole state carried, as cut to fit: what the others keep. */
  private sentQid: string | null = null;
  private reading: Promise<void> = Promise.resolve();
  private stopped = false;
  /** When each device left behind in a former group was last told to follow. */
  private readonly forwarded = new Map<string, number>();
  view: ConnectView;
  /**
   * Another device's settings offered to this one, with the name to show for
   * it (empty if it has none); answered later with [answer]. Unset, each is answered "unsupported".
   */
  onSettings: ((msg: SettingsMsg, name: string) => void) | null = null;
  /** Whether this browser found the group's secret in the account in the clear: said in its presence (`seen`). */
  secretSeen: () => boolean = () => false;
  /** Groups known to be left because their secret got out (tags): said in presence, and never told where this one is. */
  left: () => string[] = () => [];
  /** Left groups another device of this one named (presence `left`): kept, for this browser to say and heed too. */
  heardLeft: (tags: string[]) => void = () => {};
  /**
   * Whether the former groups' devices are to be told to come over as soon as this session may (pairing
   * brings the old group's devices along). Not before another device of this group is heard: that one may
   * know the old group was left because its secret got out, and then nothing goes there at all.
   */
  bring = false;
  /**
   * When another device of this group was first heard (0: not yet). Former groups are told anything only once
   * a device of this version was heard here (it names the groups it knows were left, an older one says nothing
   * of them), and HEAR_ALL_MS more for the rest of this version to say theirs. Where only older devices answer,
   * after OLDER_ONLY_MS.
   */
  private clearedAt = 0;
  /** Whether a device of this version (presence `doors`) was heard here: it says which groups were left. */
  private informed = false;
  /** Whether former groups may be told anything now (see clearedAt). */
  private mayTell = false;

  constructor(
    readonly group: ConnectGroup,
    readonly myId: string,
    private myName: string,
    private readonly form: string,
    private readonly player: ConnectPlayer,
    private readonly publish: (view: ConnectView) => void,
    /** A message for the person: an English template and the device name for its {0}. */
    private readonly notice: (template: string, name: string) => void,
    private readonly timings: Timings = DEFAULT_TIMINGS,
    private readonly transport: TransportFactory = relays,
    private readonly clock: () => number = Date.now,
    /** Another device here moved to the group with this secret: this one follows. */
    private readonly moved: (secret: string) => void = () => {},
    /** Groups this device was in before: a device still there (it was off when they were merged) is told where everyone went. */
    private readonly former: ConnectGroup[] = [],
    /**
     * When this browser last took the music, on its clock, as an earlier
     * session here left it (tookAt); 0 when there was none. Connect starting
     * over doesn't count as taking it.
     */
    private readonly took = 0,
    /** On a metered network now: the state goes out less often. */
    private readonly metered: () => boolean = browserMetered,
  ) {
    this.view = { myId, myName, relays: 0, devices: [], activeId: null, pending: [] };
  }

  /** When this device took the music, for the next session here to carry on from. */
  get tookAt(): number {
    return this.mineAt;
  }

  /** Theirs minus mine, once a round trip has measured it; for tests. */
  clockOffset(id: string): number | null {
    return this.offsets.get(id)?.offset ?? null;
  }

  /** How long ago, on this device's clock, [msg] was sent; 0 while the sender's clock isn't known. */
  private transit(msg: ConnectMsg, now: number): number {
    const o = this.offsets.get(msg.from);
    return o ? Math.min(Math.max(now - (msg.at - o.offset), 0), MAX_TRANSIT_MS) : 0;
  }

  start(): void {
    // Numbered from the clock, so a restarted device's messages still count as newer than its last ones.
    this.seq = Math.max(this.seq, this.clock());
    // Its own inbox too, which its presence names (see inboxFor).
    const tags = [this.group.tag, this.inbox, ...this.former.map((g) => g.tag)];
    const filter = { kinds: [KIND], '#t': tags, since: Math.floor(this.clock() / 1000) - 10 };
    this.pool = this.transport(filter, (e) => this.onEvent(e), (n) => {
      // What was said with no relay connected (at start, or after losing them all) went nowhere: said again.
      const reached = this.view.relays === 0 && n > 0;
      this.update({ relays: n });
      if (reached && !this.stopped) {
        this.sayPresence();
        this.sayState();
      }
    });
    this.pool.start();
    this.ticker = setInterval(() => this.tick(), this.timings.tickMs);
    this.mine = this.player.snapshot();
    // Connect starting over isn't taking the music: when it was taken here is carried on.
    // Only a device starting from nothing (the page opened afresh) counts its song from now.
    if (has(this.mine)) this.mineAt = this.took > 0 ? this.took : this.clock();
    this.refresh();
    this.sayPresence();
    this.sayState();
  }

  /** Leaves the group; [next] (another group's secret) takes the devices here along. */
  stop(next?: string): void {
    if (this.stopped) return;
    this.send({ type: 'leave', from: this.myId, seq: ++this.seq, at: this.clock(), ...(next ? { next } : {}) });
    this.stopped = true;
    if (this.ticker) clearInterval(this.ticker);
    for (const p of this.pending.values()) clearTimeout(p.timer);
    const pool = this.pool;
    void this.sending.then(() => setTimeout(() => pool?.close(), 300));
  }

  rename(name: string): void {
    this.myName = name;
    this.update({ myName: name });
    this.sayPresence();
  }

  /** This device's player changed: tell the others, and quiet whichever other one was playing. */
  localChanged(): void {
    const before = this.mine;
    const now = this.player.snapshot();
    this.mine = now;
    if (!now) return this.refresh();
    const started = wants(now) && !wants(before);
    const newSong = now.track?.id !== before?.track?.id || now.private !== before?.private;
    // Taking the music: starting it, or a new song while it's meant to play. Pausing leaves it
    // where it was taken, and so does a song put on paused (a queue restored, a list edited).
    if (started || (newSong && wants(now)) || (this.mineAt === 0 && has(now))) this.mineAt = this.clock();
    // Stalled or not: a device still meant to play would otherwise start up again.
    if (started) for (const d of this.devices.values()) if (meant(d.state)) this.command(d.id, 'pause', { quiet: true });
    this.sayState();
    this.refresh();
  }

  /** Notes a change pressed here for [id], on top of the ones still waiting to show in its reports. */
  private guess(id: string, change: Pick<Guess, 'playing' | 'shuffle' | 'smart' | 'repeat' | 'autoplay' | 'queue'>): void {
    const now = this.clock();
    const before = this.guesses.get(id) ?? { until: 0 };
    const live = now < before.until;
    this.guesses.set(id, {
      ...before,
      ...(live ? {} : { playing: undefined, shuffle: undefined, smart: undefined, repeat: undefined, autoplay: undefined, queue: undefined }),
      ...change,
      until: now + GUESS_MS,
    });
  }

  /** Notes a place pressed here for [id]: [pos] in [track] (undefined: the song it's on). */
  private guessPlace(id: string, pos: number, track?: string): void {
    const now = this.clock();
    this.guesses.set(id, { ...(this.guesses.get(id) ?? { until: 0 }), placeUntil: now + PLACE_MS, placeAt: now, pos, track });
  }

  /** A change shown at once that [target] didn't make: back to what it said last. */
  private undoGuess(target: Device, shown: StateMsg | null): void {
    this.guesses.delete(target.id);
    const d = this.devices.get(target.id);
    if (shown && d) this.setDevice({ ...d, state: shown, receivedAt: target.receivedAt });
  }

  /** A button pressed here while another device plays: sends it there. True when it went. */
  intercept(action: string, pos = 0, value = 0, mode?: string): boolean {
    const target = controllingOf(this.view);
    if (!target) return false;
    const shown = target.state;
    if (shown) {
      const now = this.clock();
      const next = shown.queue?.[0];
      const guess: StateMsg | null =
        action === 'play' ? { ...shown, playing: true, wants: true, pos: positionAt(target, now) }
        : action === 'pause' ? { ...shown, playing: false, wants: false, pos: positionAt(target, now) }
        : action === 'seek' ? { ...shown, pos }
        // A skip shows where it lands at once, standing until the song there starts: the last
        // song's place, counted on against the new one, ran ahead until a report came.
        : action === 'next' ? (next ? { ...shown, track: next, queue: shown.queue!.slice(1), pos: 0, playing: false } : null)
        : action === 'previous' ? { ...shown, pos: 0, playing: false }
        : action === 'volume' ? { ...shown, volume: value }
        : action === 'shuffle' ? { ...shown, shuffle: value > 0.5, smart: value > 0.5 && mode === 'smart' }
        : action === 'autoplay' ? { ...shown, autoplay: value > 0.5 }
        : action === 'repeat' ? { ...shown, repeat: mode ?? shown.repeat }
        : null;
      if (guess) this.setDevice({ ...target, state: guess, receivedAt: now });
      if (guess && (action === 'play' || action === 'pause')) this.guess(target.id, { playing: meant(guess) });
      if (guess && action === 'shuffle') this.guess(target.id, { shuffle: !!guess.shuffle, smart: !!guess.smart });
      if (guess && action === 'autoplay') this.guess(target.id, { autoplay: !!guess.autoplay });
      if (guess && action === 'repeat') this.guess(target.id, { repeat: guess.repeat ?? 'off' });
      if (guess && action === 'seek') this.guessPlace(target.id, pos);
      if (guess && action === 'next') this.guessPlace(target.id, 0, next?.id);
      if (guess && action === 'previous') this.guessPlace(target.id, 0);
    }
    this.command(target.id, action, {
      pos,
      value,
      ...(mode ? { mode } : {}),
      onAck: (ack) => {
        if (!ack.ok) this.undoGuess(target, shown);
      },
    });
    return true;
  }

  /** [track] starting from its beginning on [deviceId], shown at once: the queue up to it goes. */
  private showStarting(deviceId: string, track: CTrack): Device | null {
    const target = this.devices.get(deviceId);
    const shown = target?.state;
    if (!target || !shown) return null;
    const queue = shown.queue ?? [];
    const at = queue.findIndex((t) => t.id === track.id);
    this.setDevice({ ...target, state: { ...shown, track, queue: at >= 0 ? queue.slice(at + 1) : queue, pos: 0, playing: false }, receivedAt: this.clock() });
    this.guessPlace(deviceId, 0, track.id);
    return target;
  }

  playTrackOn(deviceId: string, track: CTrack): void {
    const before = this.showStarting(deviceId, track);
    this.command(deviceId, 'playTrack', { track, onAck: (ack) => { if (!ack.ok && before) this.undoGuess(before, before.state); } });
  }

  addToQueueOn(deviceId: string, tracks: CTrack[]): void {
    this.command(deviceId, 'addToQueue', { tracks });
  }

  playNextOn(deviceId: string, tracks: CTrack[]): void {
    this.command(deviceId, 'playNext', { tracks });
  }

  /**
   * Starts [queue] from [index] on [deviceId], the device playing: what's
   * started here while another device plays goes there. Shown at once.
   */
  playOn(deviceId: string, queue: CTrack[], index: number): void {
    const target = this.devices.get(deviceId);
    const start = queue[index];
    if (!target || !start) return;
    const shown = target.state;
    const now = this.clock();
    if (shown) {
      this.setDevice({ ...target, state: { ...shown, track: start, private: false, playing: true, pos: 0, queue: queue.slice(index + 1, index + 1 + MAX_QUEUE) }, receivedAt: now });
      this.guess(deviceId, { playing: true });
      this.guessPlace(deviceId, 0, start.id);
    }
    const id = newId();
    this.send({ type: 'transfer', from: this.myId, seq: ++this.seq, at: now, to: deviceId, id, queue, index, pos: 0, playing: true });
    this.expect(id, deviceId, this.timings.transferMs, (ack) => {
      if (ack.ok) return;
      this.guesses.delete(deviceId);
      const d = this.devices.get(deviceId);
      if (d && shown) this.setDevice({ ...d, state: shown });
      this.refused(ack, deviceId);
    });
  }

  /** Plays entry [at] of [deviceId]'s Up Next ([track], so a queue changed meanwhile still finds it). */
  jumpOn(deviceId: string, at: number, track: CTrack): void {
    const before = this.showStarting(deviceId, track);
    this.command(deviceId, 'jump', { pos: at, track, onAck: (ack) => { if (!ack.ok && before) this.undoGuess(before, before.state); } });
  }

  /** [deviceId]'s Up Next shown changed at once by [edit], until it reports; back as it was if it refuses. */
  private editQueueShown(deviceId: string, edit: (queue: CTrack[]) => CTrack[] | null): { target: Device; shown: StateMsg } | null {
    const target = this.devices.get(deviceId);
    const shown = target?.state;
    if (!target || !shown) return null;
    const queue = edit(shown.queue ?? []);
    if (!queue) return null;
    this.setDevice({ ...target, state: { ...shown, queue }, receivedAt: target.receivedAt });
    return { target, shown };
  }

  /** Takes entry [at] ([track]) out of [deviceId]'s Up Next. */
  removeOn(deviceId: string, at: number, track: CTrack, onRefused?: (reason: string | null) => void): void {
    const before = this.editQueueShown(deviceId, (queue) => (queue[at]?.id === track.id ? queue.filter((_, i) => i !== at) : null));
    this.command(deviceId, 'remove', {
      pos: at,
      track,
      onAck: (ack) => {
        if (ack.ok) return;
        if (before) this.undoGuess(before.target, before.shown);
        onRefused?.(ack.reason ?? null);
      },
    });
  }

  /**
   * Moves entry [from] ([track]) of [deviceId]'s Up Next to [to]: shown at
   * once, put back if the device refuses. `move` carries [from] in `pos` and
   * [to] in `value`; a device too old to know it answers the ack with ok
   * false, as for any action it doesn't know, and nothing else changes.
   */
  moveOn(deviceId: string, from: number, to: number, track: CTrack, onRefused?: (reason: string | null) => void): void {
    const before = this.editQueueShown(deviceId, (queue) => {
      if (queue[from]?.id !== track.id || to < 0 || to >= queue.length || to === from) return null;
      const next = [...queue];
      const [item] = next.splice(from, 1);
      next.splice(to, 0, item!);
      return next;
    });
    this.command(deviceId, 'move', {
      pos: from,
      value: to,
      track,
      onAck: (ack) => {
        if (ack.ok) return;
        if (before) this.undoGuess(before.target, before.shown);
        onRefused?.(ack.reason ?? null);
      },
    });
  }

  /** Moves playback to [deviceId]; this device's own id pulls it here. */
  transferTo(deviceId: string): void {
    const activeId = this.view.activeId;
    if (!activeId || deviceId === activeId) return;
    if (activeId === this.myId) {
      const snap = this.player.snapshot();
      if (!snap?.track) return;
      const track = snap.track;
      const id = newId();
      const sentAt = this.clock();
      // Meant to play goes over as playing: a stall here at that moment isn't a pause.
      this.send({ type: 'transfer', from: this.myId, seq: ++this.seq, at: sentAt, to: deviceId, id, queue: [track, ...snap.queue], index: 0, pos: Math.round(snap.pos), playing: wants(snap) });
      this.expect(id, deviceId, this.timings.transferMs, (ack) => {
        if (ack.ok) this.player.pause();
        else this.refused(ack, deviceId);
      }, () => this.tookOver(deviceId, track, sentAt));
      return;
    }
    const source = this.devices.get(activeId);
    const state = source?.state;
    if (!source || !state) return;
    if (!state.track) return this.notice(CANT_PLAY, this.nameOf(deviceId));
    const track = state.track;
    const queue = [track, ...(state.queue ?? [])];
    const now = this.clock();
    const pos = Math.round(positionAt(source, now));
    const playing = meant(state);
    if (deviceId === this.myId) {
      if (this.player.load(queue, 0, pos, playing)) {
        this.command(source.id, 'pause', { quiet: true });
        this.mine = null;
        this.mineAt = now;
        this.localChanged();
      } else this.notice(CANT_PLAY, this.myName);
      return;
    }
    const id = newId();
    this.send({ type: 'transfer', from: this.myId, seq: ++this.seq, at: now, to: deviceId, id, queue, index: 0, pos, playing });
    this.expect(id, deviceId, this.timings.transferMs, (ack) => {
      if (ack.ok) this.command(source.id, 'pause', { quiet: true });
      else this.refused(ack, deviceId);
    }, () => this.tookOver(deviceId, track, now));
  }

  /** Whether [deviceId] says it has [track] and took it after [after]: a handover it took, its answer lost. */
  private tookOver(deviceId: string, track: CTrack, after: number): boolean {
    const d = this.devices.get(deviceId);
    return !!d && d.state?.track?.id === track.id && d.since >= after - TOOK_SLACK_MS;
  }

  /** Why [deviceId] didn't take the music, for the person. */
  private refused(ack: { reason?: string | null }, deviceId: string): void {
    this.notice(ack.reason === 'needs-tap' ? NEEDS_TAP : CANT_PLAY, this.nameOf(deviceId));
  }

  // ---- In ------------------------------------------------------------------------------------

  private onEvent(event: NostrEvent): void {
    if (event.pubkey === this.myPub) return;
    // Opened in the order they came, as the phone does.
    this.reading = this.reading.then(async () => {
      const plain = await this.group.open(event.content);
      const msg = plain ? decode(plain) : null;
      if (msg) {
        if (!this.stopped) this.handle(msg);
        return;
      }
      for (const old of this.former) {
        const before = await old.open(event.content);
        const heard = before ? decode(before) : null;
        if (heard) return this.forward(heard, old);
      }
    });
  }

  /** Whether [msg] is newer than the last of its kind from its sender in [last]; noted if so. */
  private newer(last: Map<string, number>, msg: ConnectMsg): boolean {
    const before = last.get(msg.from);
    if (before !== undefined && msg.seq <= before) return false;
    last.set(msg.from, msg.seq);
    return true;
  }

  handle(msg: ConnectMsg): void {
    if (msg.from === this.myId) return;
    // Another relay's copy, or one heard again after a relay came back.
    const key = `${msg.from}/${msg.seq}`;
    if (this.seen.has(key)) return;
    this.seen.add(key);
    if (this.seen.size > 2000) this.seen.delete(this.seen.values().next().value!);
    // Said before the device said goodbye: over.
    const left = this.leftAt.get(msg.from);
    if (left !== undefined && msg.seq <= left) return;
    const latest = this.lastSeq.get(msg.from) ?? -Infinity;
    this.lastSeq.set(msg.from, Math.max(latest, msg.seq));
    const now = this.clock();
    const known = this.devices.get(msg.from);
    switch (msg.type) {
      case 'presence': {
        if (!this.newer(this.lastPresence, msg)) return this.touch(msg.from, now);
        if (msg.lite) this.lite.add(msg.from);
        else this.lite.delete(msg.from);
        if (Array.isArray(msg.hears) && msg.hears.length) this.hearsOf.set(msg.from, [...new Set(msg.hears.filter((h) => typeof h === 'string'))]);
        else this.hearsOf.delete(msg.from);
        const box = typeof msg.inbox === 'string' && /^[0-9a-f]{32}$/.test(msg.inbox) ? msg.inbox : null;
        // A new inbox is a new session there (a restart, perhaps without a goodbye): it knows nothing of
        // this browser, and what went to the old inbox is lost.
        const before = this.withInbox.get(msg.from);
        const restarted = !!known && !!box && before !== undefined && before !== box;
        if (box) this.withInbox.set(msg.from, box);
        else this.withInbox.delete(msg.from);
        this.droppedInboxes.delete(msg.from);
        if (restarted) this.reported.delete(msg.from);
        const base: Device = known ?? { id: msg.from, name: msg.name, form: msg.form, lastSeen: now, state: null, receivedAt: 0, since: 0 };
        this.setDevice({ ...base, name: msg.name, form: msg.form, lastSeen: now, doors: typeof msg.doors === 'number' ? msg.doors : 0, seen: msg.seen === true });
        const named = Array.isArray(msg.left) ? msg.left.filter((t): t is string => typeof t === 'string' && /^[0-9a-f]{32}$/.test(t) && t !== this.group.tag).slice(0, MAX_LEFT) : [];
        if (named.length) this.heardLeft(named);
        if (typeof msg.doors === 'number' && msg.doors >= DOORS) this.informed = true;
        if (!this.clearedAt) {
          this.clearedAt = now;
          void (async () => {
            for (let waited = 0; !this.informed && waited < OLDER_ONLY_MS; waited += 100) await new Promise((r) => setTimeout(r, 100));
            await new Promise((r) => setTimeout(r, HEAR_ALL_MS));
            if (this.stopped) return;
            this.mayTell = true;
            if (!this.bring) return;
            this.bring = false;
            const gone = this.left();
            for (const old of this.former) if (!gone.includes(old.tag)) this.send({ type: 'leave', from: this.myId, seq: ++this.seq, at: this.clock(), next: this.group.encoded }, old);
          })();
        }
        // A device just arrived: tell it about this one straight away, and learn its clock.
        if (!known || restarted) {
          this.sayPresence();
          this.sayState(true);
          // The ping asks for its state whole too: one paused, restarted or back after it was dropped
          // for silence says nothing unasked, and has no queue id here to compare.
          this.ping(msg.from, now, true);
        }
        return;
      }
      case 'state':
        return this.onState(msg, known, now);
      case 'leave':
        // A goodbye from before something newer it said (a restart's hello overtaking it) is stale.
        // That hello found this device still known, so nothing went back: the restarted one
        // hasn't heard of it, and a paused one won't say its state again unasked.
        if (msg.seq < latest) {
          if (known) {
            this.sayPresence();
            this.sayState(true);
          }
          return;
        }
        this.leftAt.set(msg.from, msg.seq);
        this.devices.delete(msg.from);
        this.lite.delete(msg.from);
        this.hearsOf.delete(msg.from);
        this.withInbox.delete(msg.from);
        // Gone for good: no more states kept going to the inbox it had when dropped for silence.
        this.droppedInboxes.delete(msg.from);
        this.reported.delete(msg.from);
        this.offsets.delete(msg.from);
        this.pinged.delete(msg.from);
        this.refresh();
        if (typeof msg.next === 'string') this.moved(msg.next);
        return;
      case 'command': {
        this.touch(msg.from, now);
        if (msg.to !== this.myId || !this.newer(this.lastControl, msg)) return;
        const ok = this.apply(msg);
        this.send({ type: 'ack', from: this.myId, seq: ++this.seq, at: now, to: msg.from, id: msg.id, ok, ...(ok ? {} : { reason: 'unplayable' }) });
        // Let the player settle before saying what it does now.
        setTimeout(() => this.localChanged(), 50);
        return;
      }
      case 'transfer': {
        this.touch(msg.from, now);
        // A copy of one taken already, or one older than a command that came after it, isn't taken again.
        if (msg.to !== this.myId || !this.newer(this.lastControl, msg)) return;
        const playing = msg.playing ?? true;
        // Playing, it has gone on for as long as the message took, measured on one clock (the sender's, turned
        // into this one's); the two clocks' difference, seconds at times, is no part of it. Paused, it stays put.
        const late = playing ? this.transit(msg, now) : 0;
        // Taken only if it can sound here: otherwise the music stays where it is.
        const reason = playing && this.player.needsTap?.() ? 'needs-tap' : null;
        const ok = !reason && this.player.load(msg.queue ?? [], msg.index ?? 0, (msg.pos ?? 0) + late, playing);
        this.send({ type: 'ack', from: this.myId, seq: ++this.seq, at: now, to: msg.from, id: msg.id, ok, ...(ok ? {} : { reason: reason ?? 'unplayable' }) });
        if (ok) {
          this.mine = null;
          this.mineAt = this.clock();
          setTimeout(() => this.localChanged(), 50);
        }
        return;
      }
      case 'settings': {
        this.touch(msg.from, now);
        if (msg.to !== this.myId || typeof msg.id !== 'string' || !this.newer(this.lastSettings, msg)) return;
        const doc = msg.settings as unknown;
        if (!this.onSettings || !doc || typeof doc !== 'object' || Array.isArray(doc)) return this.answer(msg.from, msg.id, false, 'unsupported');
        const named = typeof msg.name === 'string' ? msg.name.trim().slice(0, 40) : '';
        // Empty when neither it nor its presence names it.
        this.onSettings(msg, named || this.devices.get(msg.from)?.name || '');
        return;
      }
      case 'ack': {
        this.touch(msg.from, now);
        if (msg.to !== this.myId) return;
        const p = this.pending.get(msg.id);
        if (!p) return;
        this.pending.delete(msg.id);
        clearTimeout(p.timer);
        this.refresh();
        p.onAck({ ...msg, ok: msg.ok !== false });
        return;
      }
      case 'ping':
        this.touch(msg.from, now);
        if (msg.to === this.myId) {
          this.send({ type: 'pong', from: this.myId, seq: ++this.seq, at: now, to: msg.from, c: msg.c, h: now });
          if (msg.full) this.sayState(true);
        }
        return;
      case 'pong':
        this.touch(msg.from, now);
        if (msg.to === this.myId) this.clockHeard(msg.from, msg.c, msg.h, now);
        return;
      default:
        this.touch((msg as ConnectMsg).from, now);
    }
  }

  private onState(heard: StateMsg, known: Device | undefined, now: number): void {
    if (!this.newer(this.lastState, heard)) return this.touch(heard.from, now);
    // A queue left out is the one it last said whole, if that's the one it means; if not (this device
    // restarted, or dropped that one a while), what's on screen stays and it's asked for.
    const last = this.reported.get(heard.from);
    let msg: StateMsg;
    if (!heard.kept) {
      msg = heard;
      this.reported.set(heard.from, heard.queue ?? []);
    } else if (last && (heard.qid === undefined || heard.qid === queueId(last))) {
      msg = { ...heard, queue: last, kept: undefined, qid: undefined };
    } else {
      this.askFull(heard.from, now);
      msg = { ...heard, queue: known?.state?.queue ?? [], kept: undefined, qid: undefined };
    }
    let st = msg;
    // Something pressed here a moment ago: a report from before it landed doesn't undo it on screen.
    const g0 = this.guesses.get(msg.from);
    if (g0) {
      let g: Guess = { ...g0 };
      if (now >= g.until) g = { ...g, playing: undefined, shuffle: undefined, smart: undefined, repeat: undefined, autoplay: undefined, queue: undefined };
      if (now >= (g.placeUntil ?? 0)) g = { ...g, pos: undefined, track: undefined };
      if (g.playing !== undefined && meant(msg) !== g.playing) return this.touch(msg.from, now);
      if (g.pos !== undefined) {
        // The place pressed (a seek, a skip): a report elsewhere in the song, or on another one, is from before.
        const off = (g.track !== undefined && msg.track?.id !== g.track) || Math.abs((msg.pos ?? 0) - g.pos) > PLACE_SLACK_MS + (now - (g.placeAt ?? now));
        if (off) return this.touch(msg.from, now);
      }
      const confirmed =
        (g.shuffle === undefined || !!msg.shuffle === g.shuffle) && (g.smart === undefined || !!msg.smart === g.smart) &&
        (g.repeat === undefined || (msg.repeat ?? 'off') === g.repeat) && (g.autoplay === undefined || msg.autoplay === g.autoplay) &&
        (g.queue === undefined ||
          (heard.kept ? heard.qid === queueId(g.queue) : (msg.queue ?? []).map((t) => t.id).join() === g.queue.map((t) => t.id).join()));
      if (confirmed) this.guesses.delete(msg.from);
      else {
        st = {
          ...msg,
          ...(g.shuffle !== undefined ? { shuffle: g.shuffle } : {}),
          ...(g.smart !== undefined ? { smart: g.smart } : {}),
          ...(g.repeat !== undefined ? { repeat: g.repeat } : {}),
          ...(g.autoplay !== undefined ? { autoplay: g.autoplay } : {}),
          ...(g.queue !== undefined ? { queue: g.queue } : {}),
        };
        this.guesses.set(msg.from, { ...g, playing: undefined, pos: undefined, track: undefined });
      }
    }
    const base: Device = known ?? { id: msg.from, name: '', form: '', lastSeen: now, state: null, receivedAt: 0, since: 0 };
    // When it was said, on this clock: its position counts on from then.
    const said = now - this.transit(msg, now);
    // When it took the music, as long before it said so as its own clock says: the two clocks'
    // difference (seconds, at times) doesn't decide which device took it last.
    const took = base.state?.track?.id !== st.track?.id || (meant(st) && !meant(base.state));
    const since = typeof st.since === 'number' ? said - Math.max(0, st.at - st.since) : took ? now : base.since;
    const d: Device = { ...base, lastSeen: now, state: st, receivedAt: said, since };
    this.setDevice(d);
    if (!known) this.sayPresence();
    this.yieldTo(d);
  }

  /**
   * Two devices meant to play at once (a pause command or a handover's answer
   * lost on the way): the one that took the music last keeps it, and this one,
   * if it took it earlier, stops.
   */
  private yieldTo(d: Device): void {
    if (!meant(d.state) || !hasSomething(d) || d.since - this.mineAt < YIELD_MS) return;
    const here = this.player.snapshot();
    if (!wants(here) || !has(here)) return;
    this.player.pause();
    setTimeout(() => this.localChanged(), 50);
  }

  /** Asks [id] for its state with the queue whole, at most every few seconds. */
  private askFull(id: string, now: number): void {
    if (now - (this.askedFull.get(id) ?? -Infinity) < ASK_FULL_MS) return;
    this.askedFull.set(id, now);
    const before = this.pinged.get(id);
    this.pinged.set(id, { at: now, unanswered: (before?.unanswered ?? 0) + 1 });
    this.send({ type: 'ping', from: this.myId, seq: ++this.seq, at: now, to: id, c: now, full: true });
  }

  private ping(id: string, now: number, full = false): void {
    const before = this.pinged.get(id);
    this.pinged.set(id, { at: now, unanswered: (before?.unanswered ?? 0) + 1 });
    this.send({ type: 'ping', from: this.myId, seq: ++this.seq, at: now, to: id, c: now, ...(full ? { full: true } : {}) });
  }

  private clockHeard(from: string, c: number, h: number, now: number): void {
    const rtt = now - c;
    if (!(rtt >= 0 && rtt <= MAX_RTT_MS)) return;
    const p = this.pinged.get(from);
    if (p) this.pinged.set(from, { at: p.at, unanswered: 0 });
    // The answer was made about halfway through the round trip.
    const sample = { offset: h - (c + now) / 2, rtt, at: now };
    const best = this.offsets.get(from);
    if (!best || rtt <= best.rtt || now - best.at > OFFSET_KEEP_MS) this.offsets.set(from, sample);
  }

  private apply(c: Command): boolean {
    switch (c.action) {
      case 'play': this.player.play(); return true;
      case 'pause': this.player.pause(); return true;
      case 'next': this.player.next(); return true;
      case 'previous': this.player.previous(); return true;
      case 'seek': this.player.seekTo(c.pos ?? 0); return true;
      case 'volume': this.player.setVolume(c.value ?? 1); return true;
      case 'shuffle': this.player.setShuffle((c.value ?? 0) > 0.5, c.mode === 'smart'); return true;
      case 'autoplay': this.player.setAutoplay((c.value ?? 0) > 0.5); return true;
      case 'repeat':
        if (c.mode !== 'off' && c.mode !== 'all' && c.mode !== 'one') return false;
        this.player.setRepeat(c.mode);
        return true;
      case 'playTrack': if (!c.track) return false; this.player.playTrack(c.track); return true;
      case 'addToQueue': this.player.addToQueue(c.tracks ?? []); return true;
      case 'playNext': this.player.playNext(c.tracks ?? []); return true;
      case 'jump': return !!c.track && this.player.playQueued(c.pos ?? 0, c.track.id);
      case 'remove': return !!c.track && this.player.removeQueued(c.pos ?? 0, c.track.id);
      case 'move': return !!c.track && !!this.player.moveQueued?.(c.pos ?? 0, Math.round(c.value ?? 0), c.track.id);
      default: return false;
    }
  }

  // ---- Out -----------------------------------------------------------------------------------

  private command(
    to: string,
    action: string,
    o: { pos?: number; value?: number; track?: CTrack; tracks?: CTrack[]; mode?: string; index?: number; quiet?: boolean; onAck?: (a: Ack) => void } = {},
  ): void {
    const id = newId();
    this.send({
      type: 'command', from: this.myId, seq: ++this.seq, at: this.clock(), to, id, action,
      ...(o.pos ? { pos: Math.round(o.pos) } : {}),
      ...(o.value ? { value: o.value } : {}),
      ...(o.track ? { track: o.track } : {}),
      ...(o.mode ? { mode: o.mode } : {}),
      ...(o.tracks?.length ? { tracks: o.tracks } : {}),
      ...(typeof o.index === 'number' ? { index: o.index } : {}),
    });
    if (!o.quiet) this.expect(id, to, this.timings.commandMs, o.onAck ?? (() => {}));
  }

  /** Waits for the answer to [id]; says so if none comes in [ms], unless [answered] says the device did it all the same (its answer lost). */
  private expect(id: string, to: string, ms: number, onAck: (a: Ack) => void, answered: () => boolean = () => false): void {
    const timer = setTimeout(() => {
      if (!this.pending.delete(id)) return;
      this.refresh();
      if (answered()) return onAck({ type: 'ack', from: to, seq: 0, at: this.clock(), to: this.myId, id, ok: true });
      this.notice(NOT_ANSWERING, this.nameOf(to));
      onAck({ type: 'ack', from: to, seq: 0, at: this.clock(), to: this.myId, id, ok: false, reason: 'timeout' });
    }, ms);
    this.pending.set(id, { to, timer, onAck });
    this.refresh();
  }

  private tick(): void {
    const now = this.clock();
    let gone = false;
    for (const [id, d] of this.devices) {
      if (now - d.lastSeen <= this.timings.goneMs) continue;
      this.devices.delete(id);
      this.lite.delete(id);
      this.hearsOf.delete(id);
      const box = this.withInbox.get(id);
      if (box) this.droppedInboxes.set(id, { inbox: box, at: now });
      this.withInbox.delete(id);
      this.reported.delete(id);
      this.offsets.delete(id);
      this.pinged.delete(id);
      gone = true;
    }
    if (gone) this.refresh();
    if (now - this.lastPresenceSent >= this.timings.presenceMs) this.sayPresence(true);
    // Only while another device is there to hear it: alone, the place in the song every few seconds
    // went to the relays (and came back from each) for nobody. A device that comes is told at once.
    if (this.mine?.playing && this.devices.size > 0) {
      // On mobile data, less often: the others count the place on by themselves, and a change still goes out at once.
      const since = now - this.lastStateSent;
      if (since >= this.timings.stateMs && (since >= (this.timings.meteredStateMs ?? METERED_STATE_MS) || !this.metered())) this.sayState(false, true);
    }
    // A relay lost here: the others hear of it now, so that what they send stops going where this browser no
    // longer hears. So too while it hears on fewer than two and finds another. A relay only found waits for the
    // next presence: one that drops and comes back again and again would otherwise have a presence out every few
    // seconds. (Only which relays: their order, as measured here, changes more often and waits too.)
    const hearing = this.pool?.hearing?.() ?? [];
    const said = this.hearsSaid ? this.hearsSaid.split(' ') : [];
    const lost = said.some((r) => !hearing.includes(r));
    const few = said.length < ROUTE_COPIES && hearing.length > said.length;
    if (hearing.length && (lost || few) && now - this.lastPresenceSent >= (this.timings.hearsMs ?? HEARS_MS)) this.sayPresence();
    // Each device's clock, measured again now and then; a few quick tries for one not yet measured
    // (a device too old to answer is left at the slow pace after those).
    for (const d of this.devices.values()) {
      const p = this.pinged.get(d.id);
      const quick = !this.offsets.has(d.id) && (p?.unanswered ?? 0) < PING_TRIES;
      const wait = quick ? Math.min(this.timings.presenceMs, PING_RETRY_MS) : this.timings.presenceMs;
      if (!p || now - p.at >= wait) this.ping(d.id, now);
    }
  }

  private routines = 0;

  /**
   * Where a presence that only says "still here" goes: the relays the others hear on, or a few of this group's
   * with nobody else here; null, every relay, each EVERYWHERE_EVERYth time. As ConnectSession.routineRelays in the app.
   */
  private routineRelays(): string[] | null {
    if (++this.routines % EVERYWHERE_EVERY === 0) return null;
    const reach = this.pool?.reachable?.() ?? [];
    if (this.devices.size) return route(reach, [...this.devices.keys()].map((id) => this.hearsOf.get(id)));
    return reach.length ? reach.slice(0, ALONE_COPIES) : null;
  }

  /** [routine]: only "still here", with nothing new in it. Anything else goes to every relay. */
  private sayPresence(routine = false): void {
    this.lastPresenceSent = this.clock();
    const hears = this.pool?.hearing?.() ?? [];
    this.hearsSaid = [...hears].sort().join(' ');
    this.send({ type: 'presence', from: this.myId, seq: ++this.seq, at: this.clock(), name: this.myName, form: this.form, active: this.view.activeId === this.myId, lite: true, ...(hears.length ? { hears } : {}), inbox: this.inbox, doors: DOORS, ...(this.secretSeen() ? { seen: true } : {}), ...(this.left().length ? { left: this.left().slice(-MAX_LEFT) } : {}) }, this.group, routine ? this.routineRelays() : null);
  }

  /** [periodic]: only the place in the song, said again every few seconds; anything else is a change. */
  private sayState(force = false, periodic = false): void {
    const s = this.player.snapshot();
    if (!s) return;
    this.mine = s;
    if (!s.track && !s.private && !force) return;
    const now = this.clock();
    this.lastStateSent = now;
    const queue = s.queue.slice(0, MAX_QUEUE);
    // The queue as sent last time, to devices that all take a state without it: left out. A hundred
    // songs made each state tens of kilobytes. Sent whole again now and then, in case one of them
    // missed it, and always when asked for ([force]: a device that just came).
    const key = JSON.stringify(queue);
    const kept = !force && key === this.queueSent && now - this.queueSentAt < this.timings.queueMs &&
      this.devices.size > 0 && [...this.devices.keys()].every((id) => this.lite.has(id));
    if (!kept) {
      this.queueSent = key;
      this.queueSentAt = now;
    }
    this.send({
      type: 'state', from: this.myId, seq: ++this.seq, at: now,
      track: s.track, private: s.private, playing: s.playing, pos: Math.round(s.pos), queue: kept ? [] : queue,
      ...(kept ? { kept: true, qid: queueId(queue) } : {}),
      volume: s.volume, shuffle: s.shuffle, repeat: s.repeat,
      ...(s.smart ? { smart: true } : {}),
      ...(s.canSmart ? { canSmart: true } : {}),
      ...(typeof s.autoplay === 'boolean' ? { autoplay: s.autoplay } : {}),
      ...(this.mineAt > 0 ? { since: this.mineAt } : {}),
      ...(s.quality ? { quality: s.quality } : {}),
      wants: wants(s),
    // Only the states said every few seconds, leaving the queue out, go to a few relays. A change (a pause, a
    // skip, a seek: a paused device says nothing after it) and one with the queue (when it changes, a device
    // comes, and every queueMs) go to all of them, so neither is lost with the few, and a relay picked that
    // stopped passing things on leaves nobody behind long.
    }, this.group, kept && periodic ? route(this.pool?.reachable?.() ?? [], [...this.devices.keys()].map((id) => this.hearsOf.get(id))) : null);
  }

  /** A device heard in a former group: told, at most once a minute, to come over to this one. */
  private forward(msg: ConnectMsg, old: ConnectGroup): void {
    if (this.stopped || msg.from === this.myId || msg.type === 'leave') return;
    // Nothing before another device here was heard (it may know [old] was left), nor ever to one left.
    if (!this.mayTell || this.left().includes(old.tag)) return;
    const key = `${old.tag}/${msg.from}`;
    const now = this.clock();
    if (now - (this.forwarded.get(key) ?? 0) < FORWARD_MS) return;
    this.forwarded.set(key, now);
    this.send({ type: 'leave', from: this.myId, seq: ++this.seq, at: now, next: this.group.encoded }, old);
  }

  /** Answers [id] from [to] (settings offered here): taken, or why not. */
  answer(to: string, id: string, ok: boolean, reason?: string): void {
    this.send({ type: 'ack', from: this.myId, seq: ++this.seq, at: this.clock(), to, id, ok, ...(ok || !reason ? {} : { reason }) });
  }

  /**
   * The inboxes [m] goes to, so the relays don't send it back here: that of the device it's for, or the others'
   * for a state. Null (the group's tag) for anything for everyone, or when one of them has no inbox
   * (a device too old to).
   */
  private inboxFor(m: ConnectMsg): string[] | null {
    const to = m.type === 'state' ? [...this.devices.keys()] : 'to' in m && typeof m.to === 'string' ? [m.to] : [];
    if (!to.length || !to.every((id) => this.withInbox.has(id))) return null;
    const boxes = to.map((id) => this.withInbox.get(id)!);
    if (m.type !== 'state') return boxes;
    // A device dropped after a silence still gets the states a while, until it's heard again.
    const now = this.clock();
    for (const [id, d] of this.droppedInboxes) if (now - d.at > DROPPED_KEEP_MS) this.droppedInboxes.delete(id);
    return [...new Set([...boxes, ...[...this.droppedInboxes.values()].map((d) => d.inbox)])];
  }

  /** Sends [m] in group [to], to [relays] only, or all of them when null. */
  private send(m: ConnectMsg, to: ConnectGroup = this.group, relays: string[] | null = null): void {
    if (this.stopped) return;
    const inboxes = to === this.group ? this.inboxFor(m) : null;
    this.sending = this.sending.then(async () => {
      try {
        const tags = inboxes ?? [to.tag];
        // A state without its queue names the queue as the others got it, not as it was before fit()
        // cut it: else the id never matches, and they ask for the whole state every time.
        const msg = m.type === 'state' && m.kept && this.sentQid ? { ...m, qid: this.sentQid } : m;
        const { sealed, msg: went } = await fitted(msg, to);
        if (went.type === 'state' && !went.kept && to === this.group) this.sentQid = queueId(went.queue ?? []);
        const event = await signedEvent(this.key, KIND, tags.map((t) => ['t', t]), sealed);
        if (relays && this.pool?.publishTo) this.pool.publishTo(event, relays);
        else this.pool?.publish(event);
      } catch {
        // Best effort, like the rest of the relays' traffic.
      }
    });
  }

  // ---- The view ------------------------------------------------------------------------------

  private touch(id: string, now: number): void {
    const d = this.devices.get(id);
    if (d) this.devices.set(id, { ...d, lastSeen: now });
  }

  private setDevice(d: Device): void {
    this.devices.set(d.id, d);
    this.refresh();
  }

  private update(part: Partial<ConnectView>): void {
    this.view = { ...this.view, ...part };
    this.publish(this.view);
  }

  private refresh(): void {
    const others = [...this.devices.values()];
    this.update({ devices: others, activeId: this.active(others), pending: [...this.pending.keys()] });
  }

  /**
   * Whichever device is meant to play (the latest to take the music, if
   * several), stalled to load or not; else the one that took it last. A stall
   * isn't a pause: judged by moving, a device loading a song it was just
   * handed lost the music to the one that handed it over, and the buttons
   * pressed meanwhile went there.
   */
  private active(others: Device[]): string | null {
    const m = this.mine;
    const meHas = has(m);
    const newest = (list: Device[]) => list.reduce<Device | null>((a, b) => (!a || b.since > a.since ? b : a), null);
    const playing = newest(others.filter((d) => hasSomething(d) && meant(d.state)));
    if (meHas && wants(m) && (!playing || this.mineAt >= playing.since)) return this.myId;
    if (playing) return playing.id;
    const latest = newest(others.filter(hasSomething));
    if (meHas && (!latest || this.mineAt >= latest.since)) return this.myId;
    return latest?.id ?? null;
  }

  private nameOf(id: string): string {
    if (id === this.myId) return this.myName;
    return this.devices.get(id)?.name || 'The other device';
  }
}
