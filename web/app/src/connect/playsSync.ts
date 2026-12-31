import { ListenLog, type PlayRecord } from '@/reco/listenLog';
import { debounced, readStored, writeStored } from '@/reco/storage';
import { RelayPool, type NostrEvent } from '@/together/nostr';
import { CONNECT_RELAYS } from '@/together/session';
import { boxesOf, fingerprint, keepFrom, type PlayMail, type SharedPlay } from './playMail';

/** A play counted in Replay: this browser's own, or one shared by another device ([device]). */
export interface CountedPlay {
  videoId: string;
  title: string;
  artist: string;
  albumName: string | null;
  thumbnail: string | null;
  playedAt: number;
  listenedMs: number;
  /** The Connect device it was played on; null for this browser. */
  device: string | null;
}

const SHARED_KEY = 'shared-plays';
const SAID_KEY = 'plays-said';
const FULL_KEY = 'plays-last-full';
const MAX_SHARED = 10_000;
const FULL_EVERY_MS = 7 * 86_400_000;
const SETTLE_MS = 20_000;
const MERGE_AFTER_MS = 1_500;
const PACE_MS = 300;

type SharedRow = SharedPlay & { device: string };

let shared: SharedRow[] | null = null;
const listeners = new Set<() => void>();
const saveShared = debounced(() => writeStored(SHARED_KEY, shared ?? []), 1_000);

function sharedRows(): SharedRow[] {
  if (shared) return shared;
  const saved = readStored(SHARED_KEY);
  shared = Array.isArray(saved)
    ? (saved as SharedRow[]).filter((r) => r && typeof r.videoId === 'string' && typeof r.playedAt === 'number' && typeof r.device === 'string')
    : [];
  return shared;
}

/** The plays other devices shared, kept in this browser. */
export const SharedPlays = {
  rows(): readonly SharedRow[] {
    return sharedRows();
  },

  /** Takes in [rows]; a play is the song and the moment, so one heard twice is kept once. Returns how many were new. */
  merge(rows: readonly SharedRow[]): number {
    const current = sharedRows();
    const seen = new Set(current.map((r) => `${r.videoId}@${r.playedAt}`));
    const fresh = rows.filter((r) => {
      const key = `${r.videoId}@${r.playedAt}`;
      if (seen.has(key)) return false;
      seen.add(key);
      return true;
    });
    if (!fresh.length) return 0;
    shared = [...current, ...fresh].sort((a, b) => b.playedAt - a.playedAt).slice(0, MAX_SHARED);
    saveShared();
    for (const l of listeners) l();
    return fresh.length;
  },

  /** Hears plays arriving; returns how to stop. */
  subscribe(listener: () => void): () => void {
    listeners.add(listener);
    return () => listeners.delete(listener);
  },
};

/**
 * Whether a listen here counts as a play, by the phone's rule (PlaybackService): heard for
 * 30 seconds, or half the song when it's shorter. The listen log keeps shorter ones for the
 * engine; those aren't plays.
 */
export function counts(r: PlayRecord): boolean {
  const half = r.durationSec != null && r.durationSec > 0 ? r.durationSec * 500 : Infinity;
  return r.listenedMs >= Math.min(30_000, half);
}

const lengthText = (sec: number | null): string | null => {
  if (sec == null || !(sec > 0)) return null;
  const s = Math.round(sec);
  const h = Math.floor(s / 3600);
  const m = Math.floor((s % 3600) / 60);
  const pad = (n: number) => String(n).padStart(2, '0');
  return h > 0 ? `${h}:${pad(m)}:${pad(s % 60)}` : `${m}:${pad(s % 60)}`;
};

/** This browser's own plays, as it shares them: those that count, with a title to show, from the window kept. */
export function ownShareable(now = Date.now()): SharedPlay[] {
  const from = keepFrom(now);
  return ListenLog.records()
    .filter((r) => r.title && r.playedAt >= from && counts(r))
    .map((r) => ({
      videoId: r.videoId,
      title: r.title ?? '',
      artist: r.artist,
      albumName: r.albumName ?? null,
      durationText: lengthText(r.durationSec),
      thumbnailUrl: r.thumbnail ?? null,
      playedAt: r.playedAt,
      listenedMs: r.listenedMs,
    }));
}

/** Every play Replay counts: this browser's and the other devices', newest first. */
export function countedPlays(): CountedPlay[] {
  const own: CountedPlay[] = ListenLog.records()
    .filter(counts)
    .map((r) => ({
      videoId: r.videoId, title: r.title ?? '', artist: r.artist, albumName: r.albumName ?? null,
      thumbnail: r.thumbnail ?? null, playedAt: r.playedAt, listenedMs: r.listenedMs, device: null,
    }));
  const others: CountedPlay[] = sharedRows().map((r) => ({
    videoId: r.videoId, title: r.title, artist: r.artist, albumName: r.albumName ?? null,
    thumbnail: r.thumbnailUrl ?? null, playedAt: r.playedAt, listenedMs: r.listenedMs, device: r.device,
  }));
  return [...own, ...others].sort((a, b) => b.playedAt - a.playedAt);
}

export interface PlaysTransport {
  start(): void;
  publish(event: NostrEvent): boolean;
  close(): void;
}

export type PlaysTransportFactory = (filter: Record<string, unknown>, onEvent: (e: NostrEvent) => void, onConnected: (n: number) => void) => PlaysTransport;

const relays: PlaysTransportFactory = (filter, onEvent, onConnected) => new RelayPool(CONNECT_RELAYS, filter, onEvent, onConnected);

/**
 * Plays shared between the person's devices while Connect runs, as PlaysSync.kt on the phone:
 * this browser says its own plays, a box a day, again when a day's plays change, and takes in
 * the boxes the others say.
 */
export class PlaysSync {
  private pool: PlaysTransport | null = null;
  private connected = 0;
  private lastCreated = 0;
  private saying: Promise<void> = Promise.resolve();
  private heard: SharedRow[] = [];
  private mergeTimer: ReturnType<typeof setTimeout> | null = null;
  private settleTimer: ReturnType<typeof setTimeout> | null = null;
  private offAdd: (() => void) | null = null;
  private stopped = false;

  constructor(
    private readonly mail: PlayMail,
    private readonly myId: string,
    private readonly transport: PlaysTransportFactory = relays,
    private readonly own: () => SharedPlay[] = ownShareable,
    private readonly clock: () => number = Date.now,
    private readonly pace = PACE_MS,
  ) {}

  start(): void {
    this.pool = this.transport(this.mail.filter(), (e) => void this.onEvent(e), (n) => {
      const before = this.connected;
      this.connected = n;
      if (before === 0 && n > 0) void this.sayChanged();
    });
    this.pool.start();
    this.offAdd = ListenLog.onAdd(() => {
      if (this.settleTimer) clearTimeout(this.settleTimer);
      this.settleTimer = setTimeout(() => {
        if (this.connected > 0) void this.sayChanged();
      }, SETTLE_MS);
    });
  }

  stop(): void {
    this.stopped = true;
    this.offAdd?.();
    if (this.mergeTimer) clearTimeout(this.mergeTimer);
    if (this.settleTimer) clearTimeout(this.settleTimer);
    this.flush();
    this.pool?.close();
    this.pool = null;
  }

  private async onEvent(event: NostrEvent): Promise<void> {
    const box = await this.mail.open(event);
    if (!box || box.device === this.myId) return;
    for (const p of box.plays) this.heard.push({ ...p, device: box.device });
    if (this.mergeTimer) clearTimeout(this.mergeTimer);
    this.mergeTimer = setTimeout(() => this.flush(), MERGE_AFTER_MS);
  }

  private flush(): void {
    const batch = this.heard;
    this.heard = [];
    if (batch.length) SharedPlays.merge(batch);
  }

  /** Says the boxes whose plays changed since they were last said; every box, now and then. One at a time. */
  sayChanged(): Promise<void> {
    this.saying = this.saying.then(() => this.say()).catch(() => undefined);
    return this.saying;
  }

  private async say(): Promise<void> {
    const pool = this.pool;
    if (!pool || this.stopped) return;
    const now = this.clock();
    // Kept with the group they were said to: joined to another one, none of them had been said there,
    // and this browser's plays stayed unknown to it for up to a week.
    const group = this.mail.author;
    const lastFull = readStored(FULL_KEY) as { group?: string; at?: number } | null;
    const lastSaid = readStored(SAID_KEY) as { group?: string; said?: Record<string, string> } | null;
    const full = lastFull?.group !== group || now - (Number(lastFull.at) || 0) > FULL_EVERY_MS;
    const said = full || lastSaid?.group !== group ? {} : (lastSaid.said ?? {});
    const boxes = boxesOf(this.myId, this.own());
    const keys = new Set(boxes.map((b) => `${b.day}/${b.part}`));
    // Days gone past the window are forgotten; a box not said yet keeps its old fingerprint.
    const next: Record<string, string> = Object.fromEntries(Object.entries(said).filter(([k]) => keys.has(k)));
    let stoppedShort = false;
    // Newest days first: those Replay is most likely showing.
    for (const box of [...boxes].sort((a, b) => (a.day < b.day ? 1 : a.day > b.day ? -1 : 0))) {
      if (this.stopped) { stoppedShort = true; break; }
      const key = `${box.day}/${box.part}`;
      const print = fingerprint(box);
      if (said[key] === print) continue;
      // No relay: what's left is said once one is reached.
      if (!pool.publish(await this.mail.event(box, this.created()))) { stoppedShort = true; break; }
      next[key] = print;
      if (this.pace > 0) await new Promise((r) => setTimeout(r, this.pace));
    }
    writeStored(SAID_KEY, { group, said: next });
    if (full && !stoppedShort) writeStored(FULL_KEY, { group, at: now });
  }

  /** Seconds, always after the last: a relay keeps the box with the later time. */
  private created(): number {
    this.lastCreated = Math.max(Math.floor(this.clock() / 1000), this.lastCreated + 1);
    return this.lastCreated;
  }
}
