import { create } from 'zustand';
import { endpoint, type Addon } from '@opentune/shared/addons';
import { useAddons } from '@/addons/client';
import { readStored, writeStored } from '@/reco/storage';
import { RelayPool, type NostrEvent } from '@/together/nostr';
import { RELAYS } from '@/together/session';
import { AddonMail, apply, clean, fingerprint, merged, same, type AddonsBox, type SyncedAddon } from './addonMail';

/** A device's own add-on list, as AddonsSync reads and changes it. */
export interface SyncedAddonList {
  /** The list as it's shared, in order. */
  shared(): SyncedAddon[];
  /** Calls [listener] when the list here changes; returns how to stop. */
  onChange(listener: () => void): () => void;
  /** Makes the list here what [incoming] says (see addonMail.ts apply). */
  take(incoming: SyncedAddon[]): void;
}

/** What this browser remembers between visits about the list it shares. */
export interface AddonSyncStore {
  takenAt: number;
  said: string;
  settled: boolean;
}

export type AddonSyncChoice = 'theirs' | 'mine' | 'both';

/** The lists to choose between, the first time this browser shares: how many add-ons each has. */
export const useAddonQuestion = create<{ question: { theirs: number; mine: number } | null }>(() => ({ question: null }));

const TAKEN_KEY = 'addons-taken-at';
const SAID_KEY = 'addons-said';
const SETTLED_KEY = 'addons-settled';

/** This browser's [AddonSyncStore], kept beside what the engine keeps. */
export const storedSync: AddonSyncStore = {
  get takenAt() { return Number(readStored(TAKEN_KEY)) || 0; },
  set takenAt(v) { writeStored(TAKEN_KEY, v); },
  get said() { const v = readStored(SAID_KEY); return typeof v === 'string' ? v : ''; },
  set said(v) { writeStored(SAID_KEY, v); },
  get settled() { return readStored(SETTLED_KEY) === true; },
  set settled(v) { writeStored(SETTLED_KEY, v); },
};

/** Forgets the list last said here: turned on again, or in another group, the lists are compared anew. */
export function forgetAddonSync(): void {
  storedSync.takenAt = 0;
  storedSync.said = '';
  storedSync.settled = false;
}

/** An add-on's base address, as the phone keeps it: without manifest.json, with a trailing slash. */
export function baseOf(url: string): string {
  const u = new URL(url);
  u.hash = '';
  u.pathname = u.pathname.replace(/\/manifest\.json\/?$/i, '').replace(/\/+$/, '') + '/';
  return u.href;
}

const addonRef = (a: Addon): string | null => {
  if (a.admin) return a.id;
  try {
    return `url:${baseOf(a.url)}`;
  } catch {
    return null;
  }
};

export function sharedOf(list: Addon[]): SyncedAddon[] {
  return list.flatMap((a): SyncedAddon[] => {
    if (a.admin) return [{ admin: a.id.replace(/^admin:/, ''), on: a.enabled }];
    try {
      return [{ url: baseOf(a.url), name: a.name, on: a.enabled }];
    } catch {
      return [];
    }
  });
}

/** The web player's add-on list (useAddons) as the devices share it. */
export const webAddonList: SyncedAddonList = {
  shared: () => sharedOf(useAddons.getState().sources),
  onChange(listener) {
    return useAddons.subscribe((now, before) => {
      if (now.sources !== before.sources) listener();
    });
  },
  take(incoming) {
    const { sources, update } = useAddons.getState();
    const next = apply(sources, incoming, addonRef, (a) => !!a.admin, (a, on) => ({ ...a, enabled: on }), (s) => {
      try {
        const url = endpoint(s.url!, 'manifest.json');
        return { id: crypto.randomUUID(), name: s.name?.slice(0, 120) || new URL(url).hostname, url, enabled: s.on };
      } catch {
        // An address a page can't reach (one on that device itself): not taken here.
        return null;
      }
    });
    if (JSON.stringify(next) !== JSON.stringify(sources)) update(next);
  },
};

export interface AddonsTransport {
  start(): void;
  publish(event: NostrEvent): boolean;
  close(): void;
}

export type AddonsTransportFactory = (
  filter: Record<string, unknown>,
  onEvent: (e: NostrEvent) => void,
  onConnected: (n: number) => void,
  onCaughtUp: () => void,
) => AddonsTransport;

const relays: AddonsTransportFactory = (filter, onEvent, onConnected, onCaughtUp) => new RelayPool(RELAYS, filter, onEvent, onConnected, onCaughtUp);

/**
 * The add-on list shared between the person's devices while Connect runs, as AddonsSync.kt
 * on the phone: the newest list any device saved is the one; a change here is said a moment
 * later, a newer one from another device is taken. Nothing is said before the relays have
 * told what they keep. The first time, two different lists wait for the person's pick.
 */
export class AddonsSync {
  private pool: AddonsTransport | null = null;
  private connected = 0;
  private ready = false;
  private latest: AddonsBox | null = null;
  private latestCreated = 0;
  private offChange: (() => void) | null = null;
  private settleTimer: ReturnType<typeof setTimeout> | null = null;
  private waitTimer: ReturnType<typeof setTimeout> | null = null;
  private stopped = false;
  /** One step at a time: boxes open asynchronously. */
  private queue: Promise<void> = Promise.resolve();

  constructor(
    private readonly mail: AddonMail,
    private readonly myId: string,
    private readonly list: SyncedAddonList = webAddonList,
    private readonly store: AddonSyncStore = storedSync,
    private readonly onQuestion: (q: { theirs: number; mine: number } | null) => void = (question) => useAddonQuestion.setState({ question }),
    private readonly transport: AddonsTransportFactory = relays,
    private readonly clock: () => number = Date.now,
    private readonly settleMs = 2_000,
    private readonly storedWaitMs = 8_000,
    private readonly graceMs = 1_500,
  ) {}

  start(): void {
    let caught = false;
    const becomeReady = () => this.step(async () => {
      if (this.ready) return;
      this.ready = true;
      const box = this.latest;
      if (box) {
        await this.consider(box);
        // A change made here before the relays answered is said now.
        await this.sayIfChanged();
      } else {
        this.store.settled = true;
        if (this.list.shared().length || this.store.takenAt > 0) await this.say();
      }
    });
    this.pool = this.transport(
      this.mail.filter(),
      (e) => this.step(() => this.onEvent(e)),
      (n) => {
        const before = this.connected;
        this.connected = n;
        if (before === 0 && n > 0) {
          if (!this.ready && !this.waitTimer) this.waitTimer = setTimeout(becomeReady, this.storedWaitMs);
          if (this.ready) this.step(() => this.sayIfChanged());
        }
      },
      () => {
        if (caught) return;
        caught = true;
        if (this.waitTimer) clearTimeout(this.waitTimer);
        this.waitTimer = setTimeout(becomeReady, this.graceMs);
      },
    );
    this.pool.start();
    this.offChange = this.list.onChange(() => {
      if (this.settleTimer) clearTimeout(this.settleTimer);
      this.settleTimer = setTimeout(() => this.step(() => this.sayIfChanged()), this.settleMs);
    });
  }

  stop(): void {
    this.stopped = true;
    this.offChange?.();
    if (this.settleTimer) clearTimeout(this.settleTimer);
    if (this.waitTimer) clearTimeout(this.waitTimer);
    this.pool?.close();
    this.pool = null;
    this.onQuestion(null);
  }

  /** The person's pick when asked. */
  answer(choice: AddonSyncChoice): Promise<void> {
    return this.step(async () => {
      const box = this.latest;
      if (!box) return;
      this.onQuestion(null);
      this.store.settled = true;
      if (choice === 'theirs') this.take(box);
      else if (choice === 'mine') await this.say();
      else await this.combine(box);
    });
  }

  private step(f: () => Promise<void> | void): Promise<void> {
    this.queue = this.queue.then(async () => { if (!this.stopped) await f(); }).catch(() => undefined);
    return this.queue;
  }

  private async onEvent(event: NostrEvent): Promise<void> {
    const box = await this.mail.open(event);
    if (!box) return;
    this.latestCreated = Math.max(this.latestCreated, event.created_at);
    if (!this.latest || box.at > this.latest.at) this.latest = box;
    if (this.ready) await this.consider(box);
  }

  private async consider(box: AddonsBox): Promise<void> {
    if (!this.store.settled) {
      const mine = this.list.shared();
      const theirs = clean(box.sources);
      if (same(theirs, mine)) {
        this.store.settled = true;
        this.store.takenAt = box.at;
        this.store.said = fingerprint(mine);
      } else if (!mine.some((s) => s.url != null) || !theirs.some((s) => s.url != null)) {
        // Only one side has add-ons of the person's own: nothing to choose, both are kept.
        this.store.settled = true;
        await this.combine(box);
      } else {
        this.onQuestion({ theirs: theirs.length, mine: mine.length });
      }
      return;
    }
    if (box.at <= this.store.takenAt) return;
    this.take(box);
  }

  private take(box: AddonsBox): void {
    this.list.take(box.sources);
    this.store.takenAt = box.at;
    // What this browser made of it, so taking it isn't said back as a change.
    this.store.said = fingerprint(this.list.shared());
  }

  private async combine(box: AddonsBox): Promise<void> {
    const theirs = clean(box.sources);
    this.list.take(merged(theirs, this.list.shared()));
    const now = this.list.shared();
    if (same(now, theirs)) {
      this.store.takenAt = box.at;
      this.store.said = fingerprint(now);
    } else await this.say();
  }

  private async sayIfChanged(): Promise<void> {
    if (!this.ready || !this.store.settled) return;
    if (fingerprint(this.list.shared()) !== this.store.said) await this.say();
  }

  private async say(): Promise<void> {
    const pool = this.pool;
    if (!pool) return;
    const sources = this.list.shared();
    // After the newest box seen, whatever this clock says: the change made here is the last.
    const box: AddonsBox = { v: 1, at: Math.max(this.clock(), (this.latest?.at ?? 0) + 1), by: this.myId, sources };
    const created = Math.max(Math.floor(this.clock() / 1000), this.latestCreated + 1);
    if (!pool.publish(await this.mail.event(box, created))) return;
    this.latest = box;
    this.latestCreated = created;
    this.store.takenAt = box.at;
    this.store.said = fingerprint(sources);
  }
}
