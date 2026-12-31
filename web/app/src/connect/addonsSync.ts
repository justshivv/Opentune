import { create } from 'zustand';
import { endpoint, type Addon } from '@opentune/shared/addons';
import { isRetiredSource } from '@/addons/catalog';
import { useAddons } from '@/addons/client';
import { toast } from '@/components/toastStore';
import { readStored, writeStored } from '@/reco/storage';
import { RelayPool, type NostrEvent } from '@/together/nostr';
import { CONNECT_RELAYS } from '@/together/session';
import { AddonMail, apply, canCombine, clean, keptOf, merged, refOf, same, shareable, tagOf, withKept, type AddonsBox, type KeptAddon, type SyncedAddon } from './addonMail';

/** A device's own add-on list, as AddonsSync reads and changes it. */
export interface SyncedAddonList {
  /** The list as it's shared, in order, without the add-ons on this device or its network. */
  shared(): SyncedAddon[];
  /** When the listener last changed the list here, by this clock; 0 for never. Kept across visits. */
  editedAt(): number;
  /** Calls [listener] when the listener changes the list here (not when it's taken); returns how to stop. */
  onChange(listener: () => void): () => void;
  /** Makes the list here what [incoming] says (see addonMail.ts apply). */
  take(incoming: SyncedAddon[]): void;
}

/** What this browser remembers between visits about the list it shares (AddonSyncStore on the phone). */
export interface AddonSyncStore {
  /** When the list here was made: the listener's last change here, or the time of the group's list taken. */
  at: number;
  /** The editedAt already counted in [at]. */
  seenEdit: number;
  settled: boolean;
  /** Settled without finding a group list: an older one turning up afterwards is asked about. */
  alone: boolean;
  /** When this browser settled [alone] (its clock); 0 for none. Kept over a reload, as [alone] is. */
  aloneAt: number;
  /** The group's add-ons this browser can't take, said on as they are. */
  kept: KeptAddon[];
  /**
   * The add-ons (tagOf their refOf) this browser said in its fresh lists since it settled [alone], until one was
   * merged: what it removed since is told from them (AddonsBox.gone). Kept over a reload.
   */
  freshSaid: string[];
  /**
   * For each device, the time of the newest fresh list of its this browser took in (merged or asked about): an
   * older one or the same again, replayed by a relay that missed the newer, isn't taken in again. Kept over a
   * reload, and as long as the group is the same.
   */
  freshSeen: Record<string, number>;
}

export type AddonSyncChoice = 'theirs' | 'mine' | 'both';
export interface AddonSyncQuestion { theirs: number; mine: number; canCombine: boolean }
/** One of the person's own add-ons, new here from another device: [from] is where it was added. */
export interface AddonArrival { name: string; from?: string }

/** The lists to choose between, the first time this browser shares. */
export const useAddonQuestion = create<{ question: AddonSyncQuestion | null }>(() => ({ question: null }));

const KEYS = { at: 'addons-at', seenEdit: 'addons-seen-edit', settled: 'addons-settled', alone: 'addons-alone', aloneAt: 'addons-alone-at', kept: 'addons-kept', freshSaid: 'addons-fresh-said', freshSeen: 'addons-fresh-seen' };
/** Kept by earlier versions: the said list in plain text, tokens and all. Removed. */
const OLD_KEYS = ['addons-taken-at', 'addons-said'];

/** This browser's [AddonSyncStore], kept beside what the engine keeps. */
export const storedSync: AddonSyncStore = {
  get at() { return Number(readStored(KEYS.at)) || 0; },
  set at(v) { writeStored(KEYS.at, v); },
  get seenEdit() { return Number(readStored(KEYS.seenEdit)) || 0; },
  set seenEdit(v) { writeStored(KEYS.seenEdit, v); },
  get settled() { return readStored(KEYS.settled) === true; },
  set settled(v) { writeStored(KEYS.settled, v); },
  get alone() { return readStored(KEYS.alone) === true; },
  set alone(v) { writeStored(KEYS.alone, v); },
  get aloneAt() { return Number(readStored(KEYS.aloneAt)) || 0; },
  set aloneAt(v) { writeStored(KEYS.aloneAt, v); },
  get kept() { const v = readStored(KEYS.kept); return Array.isArray(v) ? (v as KeptAddon[]) : []; },
  set kept(v) { writeStored(KEYS.kept, v); },
  get freshSaid() { const v = readStored(KEYS.freshSaid); return Array.isArray(v) ? v.filter((s): s is string => typeof s === 'string') : []; },
  set freshSaid(v) { writeStored(KEYS.freshSaid, v); },
  get freshSeen() {
    const v = readStored(KEYS.freshSeen);
    if (!v || typeof v !== 'object' || Array.isArray(v)) return {};
    return Object.fromEntries(Object.entries(v as Record<string, unknown>).filter((e): e is [string, number] => typeof e[1] === 'number'));
  },
  set freshSeen(v) { writeStored(KEYS.freshSeen, v); },
};

/** Removes what earlier versions kept, the said list among it. */
export function dropOldAddonSync(): void {
  for (const key of OLD_KEYS) {
    try {
      localStorage.removeItem(`opentune:reco:${key}`);
    } catch {
      /* Nothing kept to remove. */
    }
  }
}

/** Forgets the list last said here: turned on again, or in another group, the lists are compared anew. */
export function forgetAddonSync(): void {
  dropOldAddonSync();
  storedSync.at = 0;
  storedSync.seenEdit = 0;
  storedSync.settled = false;
  storedSync.alone = false;
  storedSync.aloneAt = 0;
  storedSync.kept = [];
  storedSync.freshSaid = [];
  storedSync.freshSeen = {};
}

/** An add-on's base address, as the phone keeps it: without manifest.json, with a trailing slash. */
export function baseOf(url: string): string {
  const u = new URL(url);
  u.hash = '';
  u.pathname = u.pathname.replace(/\/manifest\.json\/?$/i, '').replace(/\/+$/, '') + '/';
  return u.href;
}

/** What an add-on is to the other devices; null for one never shared (on this device or its network). */
const addonRef = (a: Addon): string | null => {
  if (a.admin) return a.id;
  try {
    const base = baseOf(a.url);
    return shareable(base) ? `url:${base}` : null;
  } catch {
    return null;
  }
};

export function sharedOf(list: Addon[]): SyncedAddon[] {
  return list.flatMap((a): SyncedAddon[] => {
    if (a.admin) return [{ admin: a.id.replace(/^admin:/, ''), on: a.enabled }];
    const ref = addonRef(a);
    if (!ref) return [];
    return [{ url: ref.slice(4), name: a.name, on: a.enabled, ...(a.from ? { from: a.from } : {}) }];
  });
}

/** The web player's add-on list (useAddons) as the devices share it. */
export const webAddonList: SyncedAddonList = {
  shared: () => sharedOf(useAddons.getState().sources),
  editedAt: () => useAddons.getState().editedAt,
  onChange(listener) {
    return useAddons.subscribe((now, before) => {
      if (now.editedAt !== before.editedAt) listener();
    });
  },
  take(incoming) {
    const { sources, update } = useAddons.getState();
    const next = apply(sources, incoming, addonRef, (a) => !!a.admin, (a, on) => ({ ...a, enabled: on }), (s) => {
      try {
        const url = endpoint(s.url!, 'manifest.json');
        if (isRetiredSource(url)) return null;
        return { id: crypto.randomUUID(), name: s.name?.slice(0, 120) || new URL(url).hostname, url, enabled: s.on, ...(s.from ? { from: s.from.slice(0, 60) } : {}) };
      } catch {
        // An address a page can't reach: kept aside and said on as it is.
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
  onCatchUp: (open: number, done: number) => void,
) => AddonsTransport;

const relays: AddonsTransportFactory = (filter, onEvent, onConnected, onCatchUp) => new RelayPool(CONNECT_RELAYS, filter, onEvent, onConnected, onCatchUp);

export interface AddonsSyncOptions {
  list?: SyncedAddonList;
  store?: AddonSyncStore;
  onQuestion?: (q: AddonSyncQuestion | null) => void;
  /** Told when one of the person's own add-ons comes here from another device. */
  onArrival?: (a: AddonArrival) => void;
  transport?: AddonsTransportFactory;
  clock?: () => number;
  /** This browser's name, shown on the add-ons added here where they arrive. */
  myName?: () => string;
  settleMs?: number;
  /** How long to wait for relays that haven't said what they keep while others have. */
  storedWaitMs?: number;
  graceMs?: number;
}

const arrivalToast = (a: AddonArrival) => toast(a.from ? `New audio add-on from ${a.from}: ${a.name}` : `New audio add-on: ${a.name}`);

/** The person's own add-ons in [list], by address (sorted): what tells two lists apart for declined. */
const ownOf = (list: SyncedAddon[]): string => list.flatMap((s) => (s.url ? [s.url] : [])).sort().join('\n');
/** How far ahead of this device's clock a list's time is believed. */
const AHEAD_MS = 10 * 60_000;
/** How many removed add-ons a fresh list names at most (AddonsBox.gone), and are heeded. */
const MAX_GONE = 64;
/** How many devices' newest fresh lists are remembered (AddonSyncStore.freshSeen). */
const MAX_SEEN = 16;
/** What tagOf gives: 16 hex characters. */
const TAG_FORM = /^[0-9a-f]{16}$/;

/**
 * The add-on list shared between the person's devices while Connect runs, as AddonsSync.kt on
 * the phone: the newest list is the one, timed by when it was changed, not when it was sent.
 * A change here is said a moment later; a newer one from another device is taken. Nothing is
 * said before the relays have told what they keep, after every reconnect. The first time, two
 * different lists wait for the person's pick.
 */
export class AddonsSync {
  private pool: AddonsTransport | null = null;
  private ready = false;
  private latest: AddonsBox | null = null;
  private latestCreated = 0;
  private offChange: (() => void) | null = null;
  private settleTimer: ReturnType<typeof setTimeout> | null = null;
  private waitTimer: ReturnType<typeof setTimeout> | null = null;
  private stopped = false;
  private asked: AddonSyncQuestion | null = null;
  /** The group's list the question is about. */
  private askedAbout: AddonsBox | null = null;
  /** Lists the person kept this browser's own over (their add-ons' addresses, sorted): not asked about again. */
  private readonly declined = new Set<string>();
  /** Fresh lists ignored (not newer than one of their device taken in) that were answered, as "by@at": once each. */
  private readonly answeredStale = new Set<string>();
  /** One step at a time: boxes open asynchronously. */
  private queue: Promise<void> = Promise.resolve();
  private readonly list: SyncedAddonList;
  private readonly store: AddonSyncStore;
  private readonly onQuestion: (q: AddonSyncQuestion | null) => void;
  private readonly onArrival: (a: AddonArrival) => void;
  private readonly transport: AddonsTransportFactory;
  private readonly clock: () => number;
  private readonly myName: () => string;
  private readonly settleMs: number;
  private readonly storedWaitMs: number;
  private readonly graceMs: number;

  constructor(
    private readonly mail: AddonMail,
    private readonly myId: string,
    o: AddonsSyncOptions = {},
  ) {
    this.list = o.list ?? webAddonList;
    this.store = o.store ?? storedSync;
    this.onQuestion = o.onQuestion ?? ((question) => useAddonQuestion.setState({ question }));
    this.onArrival = o.onArrival ?? arrivalToast;
    this.transport = o.transport ?? relays;
    this.clock = o.clock ?? Date.now;
    this.myName = o.myName ?? (() => '');
    this.settleMs = o.settleMs ?? 2_000;
    this.storedWaitMs = o.storedWaitMs ?? 8_000;
    this.graceMs = o.graceMs ?? 500;
  }

  start(): void {
    // What an earlier build kept here as full addresses (which can carry tokens), not as short tags, isn't kept.
    const tags = this.store.freshSaid.filter((t) => TAG_FORM.test(t));
    if (tags.length !== this.store.freshSaid.length) this.store.freshSaid = tags;
    this.pool = this.transport(
      this.mail.filter(),
      (e) => this.step(() => this.onEvent(e)),
      () => {},
      (open, done) => this.onCatchUp(open, done),
    );
    this.pool.start();
    this.offChange = this.list.onChange(() => {
      if (this.settleTimer) clearTimeout(this.settleTimer);
      this.settleTimer = setTimeout(() => this.step(async () => { if (this.ready && this.store.settled) await this.reconcile(false); }), this.settleMs);
    });
  }

  stop(): void {
    this.stopped = true;
    this.offChange?.();
    if (this.settleTimer) clearTimeout(this.settleTimer);
    if (this.waitTimer) clearTimeout(this.waitTimer);
    this.pool?.close();
    this.pool = null;
    this.ask(null);
  }

  /** The person's pick when asked. */
  answer(choice: AddonSyncChoice): Promise<void> {
    return this.step(async () => {
      const box = this.askedAbout ?? this.latest;
      const asked = this.asked;
      if (!box || !asked) return;
      if (choice === 'both' && !asked.canCombine) return;
      this.settle();
      this.noteFresh(box);
      const over = this.answering(box);
      if (choice === 'theirs') {
        this.take(box);
        // Not what the relays keep now (this browser's own, said before the group's turned up), or a fresh
        // list (its device is told it was seen): said as the newest.
        if (this.latest !== box || over) {
          this.store.at = this.after(box);
          await this.say(over);
        }
      } else if (choice === 'mine') {
        this.declined.add(ownOf(clean(box.sources)));
        this.store.at = this.after(box);
        await this.say(over);
      } else {
        // The lists as the question showed them: nothing is dropped from either.
        await this.combine(box);
      }
    });
  }

  private ask(q: AddonSyncQuestion | null, about: AddonsBox | null = null): void {
    this.asked = q;
    this.askedAbout = about;
    this.onQuestion(q);
  }

  private step(f: () => Promise<void> | void): Promise<void> {
    this.queue = this.queue.then(async () => { if (!this.stopped) await f(); }).catch(() => undefined);
    return this.queue;
  }

  /** Ready once every open relay has said what it keeps; one that never does isn't waited for for ever. */
  private onCatchUp(open: number, done: number): void {
    if (this.waitTimer) clearTimeout(this.waitTimer);
    this.waitTimer = null;
    if (open === 0) {
      this.ready = false;
      return;
    }
    if (done === 0) return;
    this.waitTimer = setTimeout(() => this.step(async () => {
      if (!this.ready) {
        this.ready = true;
        await this.becameReady();
      } else {
        // Back after a reconnect: said again if this browser has the newest, in case it never got there.
        await this.reconcile(true);
      }
    }), done >= open ? this.graceMs : this.storedWaitMs);
  }

  private async onEvent(event: NostrEvent): Promise<void> {
    const opened = await this.mail.open(event);
    // A list from far ahead of this clock (a wrong clock, or a forged one) is taken as from a little ahead:
    // it can't outrank every change made here for good.
    const box = opened && opened.at > this.clock() + AHEAD_MS ? { ...opened, at: this.clock() + AHEAD_MS } : opened;
    if (!box) return;
    this.latestCreated = Math.max(this.latestCreated, event.created_at);
    if (!this.latest || box.at > this.latest.at || (box.at === this.latest.at && box.by > this.latest.by)) this.latest = box;
    if (!this.ready) return;
    if (!this.store.settled) await this.firstTime(this.latest);
    // Not the newest perhaps (an older list, or one as old as this browser's own), but one to merge.
    else if (this.toMerge(box) && !box.over?.startsWith(`${this.myId}@`)) await this.reopen(box);
    // A fresh list not newer than one of its device taken in is ignored (toMerge), but that device may be waiting for
    // an answer that never came (its state was reset, or this browser took in a time that its clock didn't reach after
    // it was put right): this browser's list answers it once, and the device, never merged, merges it. Without `over`:
    // it must not take that for the answer to its own list.
    else if (this.staleFresh(box) && !this.answeredStale.has(`${box.by}@${box.at}`)) {
      this.answeredStale.add(`${box.by}@${box.at}`);
      await this.reconcile(false);
      await this.say();
    } else await this.reconcile(false);
  }

  /** [box] is another device's fresh list, no newer than one of its device taken in here. */
  private staleFresh(box: AddonsBox): boolean {
    return box.fresh === true && box.by !== this.myId && box.at <= (this.store.freshSeen[box.by] ?? 0);
  }

  /**
   * Whether [box], another device's list, is to be merged here (or asked about) rather than taken or outdone:
   * this browser's list was never merged with another's (store.alone), so any other one may lack what it has;
   * or [box] is such a list itself (fresh), newer than any fresh list of its device taken in here (freshSeen).
   */
  private toMerge(box: AddonsBox): boolean {
    return box.by !== this.myId && (this.store.alone || (box.fresh === true && box.at > (this.store.freshSeen[box.by] ?? 0)));
  }

  /** [box]'s key when it's another device's fresh list: the answer names it (over). */
  private answering(box: AddonsBox): string | undefined {
    return box.fresh && box.by !== this.myId ? `${box.by}@${box.at}` : undefined;
  }

  /** Back to the first-time choice over [box]: this browser's list and it are combined, or the person asked. */
  private async reopen(box: AddonsBox): Promise<void> {
    this.store.settled = false;
    this.store.alone = false;
    this.store.aloneAt = 0;
    this.store.freshSaid = [];
    await this.firstTime(box);
  }

  private async becameReady(): Promise<void> {
    const box = this.latest;
    if (this.store.settled) {
      // Another device's list where this browser's was never merged with any (or a fresh one): merged or asked
      // about there (toMerge), as when it comes late in the same visit.
      return this.reconcile(true);
    }
    if (box) return this.firstTime(box);
    // Nothing kept: this browser's list is the group's. One with none of the person's own add-ons (catalog
    // ones only, as a fresh browser has) waits for one that has: the group's may be on a relay it can't
    // reach, and saying its own would make the others drop theirs.
    this.settle();
    this.store.alone = true;
    this.store.aloneAt = this.clock();
    this.store.freshSaid = [];
    if (this.mine().some((s) => s.url)) {
      // As old as its last change, not as new as now: a list changed later elsewhere still wins.
      this.store.at = Math.max(this.store.at, this.list.editedAt(), 1);
      await this.say();
    }
  }

  /** This browser's list and the group's newest made one: whichever was changed last. */
  private async reconcile(again: boolean): Promise<void> {
    this.noteEdits();
    const box = this.latest;
    // Another device merged this browser's fresh list, or the person picked over it there: it was seen, so this
    // browser's list is no longer fresh. As it is now: what comes back is an edit like any. An earlier version
    // (changed here meanwhile): the changes made here since go on top of what came back, and nothing that came
    // is dropped.
    if (box && this.store.alone && box.by !== this.myId && box.over?.startsWith(`${this.myId}@`)) {
      if (box.over === `${this.myId}@${this.store.at}`) {
        this.store.alone = false;
        this.store.freshSaid = [];
      } else {
        // Not what this browser removed since it said it: that came back only because the answer is to an older list.
        const here = new Set(this.mine().map(refOf));
        const said = new Set(this.store.freshSaid);
        const sources = clean(box.sources);
        const tags = await Promise.all(sources.map((s) => tagOf(refOf(s))));
        const came = sources.filter((s, i) => here.has(refOf(s)) || !said.has(tags[i]!));
        this.settle();
        this.adopt(merged(this.mine(), came));
        this.store.at = this.after(box);
        return this.say();
      }
    }
    if (!box) {
      if (this.store.at > 0) await this.say(); // The relays forgot it.
    } else if (this.toMerge(box)) {
      // A list never merged with another's, here or there, isn't an edit to take or outdo, whatever the times
      // say: taken, one would drop what the other has and it lacks. Combined, or the person asked.
      await this.reopen(box);
    } else if (box.at > this.store.at) this.take(box);
    else if (box.at < this.store.at) await this.say();
    else if (box.by === this.myId && again) await this.say();
  }

  /** The listener's change made here since last counted: this browser's list is from then. */
  private noteEdits(): void {
    const edited = this.list.editedAt();
    if (edited <= this.store.seenEdit) return;
    this.store.seenEdit = edited;
    // Not before the list it changed, whatever the clocks say.
    this.store.at = Math.max(edited, this.store.at + 1);
  }

  private async firstTime(box: AddonsBox): Promise<void> {
    // Decided on the lists as they are: this browser's own add-ons count for what's to be asked, whatever the other
    // device removed from its earlier fresh list before any was merged. That (AddonsBox.gone) is dropped here only
    // where the lists come together by themselves (not asked), from the result.
    const all = this.mine();
    const theirs = clean(box.sources);
    const named = await this.goneOf(box, theirs);
    // Only a device whose earlier fresh list was taken in here is believed about what it removed from it: this one then
    // had that list, and the change is the sender's own. From one never heard before, a removal of what this browser
    // has of its own is no answer to what this browser has: asked.
    const known = box.by in this.store.freshSeen;
    const gone = known ? named : new Set<string>();
    const ownTags = await Promise.all(all.map((s) => tagOf(refOf(s))));
    const unsure = !known && all.some((s, i) => s.url != null && named.has(ownTags[i]!));
    const over = this.answering(box);
    // Counted as taken in only where it settles, or once the person has answered: a question shown and not
    // answered (a reload, "not now") must be asked again from the same list, not decided by what it said.
    if (same(theirs, all)) {
      this.settle();
      this.noteFresh(box);
      this.store.at = Math.max(box.at, this.latest?.at ?? 0);
      // A fresh list here already: its device is told, by a list that isn't fresh, so it stops saying it is.
      if (over) {
        this.store.at = this.after(box);
        await this.say(over);
      }
    } else if (!unsure && (!all.some((s) => s.url != null) || !theirs.some((s) => s.url != null) ||
      all.filter((s) => s.url != null).every((m) => theirs.some((t) => refOf(t) === refOf(m))) ||
      theirs.filter((s) => s.url != null).every((t) => all.some((m) => refOf(m) === refOf(t))))) {
      // Only one side has add-ons of the person's own, or either already has all of the other's: nothing to
      // choose, both are kept.
      this.settle();
      this.noteFresh(box);
      if (gone.size) {
        const kept = all.filter((_, i) => !gone.has(ownTags[i]!));
        if (kept.length !== all.length) this.adopt(kept);
      }
      await this.combine(box);
    } else if (this.declined.has(ownOf(theirs))) {
      // A list the person already kept this browser's own over (the same one again, or a forged one sent
      // again): kept so, unasked.
      this.settle();
      this.noteFresh(box);
      this.store.at = this.after(box);
      await this.say(over);
    } else {
      this.ask({ theirs: theirs.length, mine: all.length, canCombine: canCombine(theirs, all) }, box);
    }
  }

  /**
   * What [box]'s device removed from its earlier fresh list before any was merged (AddonsBox.gone), as tagOf; nothing
   * for any other list, for an older fresh list than one of the device's taken in (it lacks what the newer said, and
   * may name what was added back since), or for what [theirs] has itself. At most as many as a list holds: more is
   * no list's.
   */
  private async goneOf(box: AddonsBox, theirs: SyncedAddon[]): Promise<Set<string>> {
    if (!box.fresh || box.by === this.myId || box.at < (this.store.freshSeen[box.by] ?? 0)) return new Set();
    const gone = new Set((box.gone ?? []).slice(0, MAX_GONE));
    for (const s of theirs) gone.delete(await tagOf(refOf(s)));
    return gone;
  }

  /** [box], another device's fresh list, is taken in: the next one of its device has to be newer. */
  private noteFresh(box: AddonsBox): void {
    if (!box.fresh || box.by === this.myId || box.at <= (this.store.freshSeen[box.by] ?? 0)) return;
    const seen = Object.entries({ ...this.store.freshSeen, [box.by]: box.at }).sort((x, y) => y[1] - x[1]).slice(0, MAX_SEEN);
    this.store.freshSeen = Object.fromEntries(seen);
  }

  private settle(): void {
    this.store.settled = true;
    this.store.alone = false;
    this.store.aloneAt = 0;
    this.store.freshSaid = [];
    this.store.seenEdit = this.list.editedAt();
    this.ask(null);
  }

  private take(box: AddonsBox): void {
    this.adopt(clean(box.sources));
    this.store.at = box.at;
  }

  private async combine(box: AddonsBox): Promise<void> {
    const theirs = clean(box.sources);
    this.adopt(merged(theirs, this.mine()));
    // A fresh list is always answered (with one that isn't), so its device stops saying it is.
    const over = this.answering(box);
    if (same(this.mine(), theirs) && this.latest === box && !over) this.store.at = box.at;
    else {
      // More than the group's list, or not what the relays keep now: said as the newest.
      this.store.at = this.after(box);
      await this.say(over);
    }
  }

  /** A time after [box] and anything newer seen, whatever this clock says. */
  private after(box: AddonsBox): number {
    return Math.max(this.clock(), box.at + 1, (this.latest?.at ?? 0) + 1, this.store.at + 1);
  }

  /** Makes the list here [incoming], keeping aside what can't be taken and telling what's new. */
  private adopt(incoming: SyncedAddon[]): void {
    const before = new Set(this.list.shared().flatMap((s) => (s.url ? [s.url] : [])));
    this.list.take(incoming);
    const here = this.list.shared();
    this.store.kept = keptOf(incoming, here);
    for (const s of here) {
      if (!s.url || before.has(s.url)) continue;
      let name = s.name || s.url;
      if (!s.name) try { name = new URL(s.url).hostname; } catch { /* The address itself. */ }
      this.onArrival({ name, ...(s.from ? { from: s.from } : {}) });
    }
  }

  /** The list this browser says: its own (the ones added here named as from here) and what it kept aside. */
  private mine(): SyncedAddon[] {
    const name = this.myName().slice(0, 60);
    const here = this.list.shared().map((s) => (s.url != null && !s.from && name ? { ...s, from: name } : s));
    return withKept(here, this.store.kept);
  }

  private async say(over?: string): Promise<void> {
    const pool = this.pool;
    if (!pool) return;
    const sources = this.mine();
    // A list never merged with another device's (none heard yet), changed here since or not: the others combine
    // it, not take it, and answer with theirs. Once one is merged here, it's an edit like any.
    const fresh = this.store.alone;
    const tags = await Promise.all(sources.map((s) => tagOf(refOf(s))));
    const gone = fresh ? this.store.freshSaid.filter((t) => !tags.includes(t)).slice(-MAX_GONE) : [];
    const box: AddonsBox = { v: 1, at: this.store.at, by: this.myId, sources, ...(fresh ? { fresh: true as const } : {}), ...(over ? { over } : {}), ...(gone.length ? { gone } : {}) };
    const created = Math.max(Math.floor(this.clock() / 1000), this.latestCreated + 1);
    // Not sent (no relay open): said once they're back and through what they keep.
    if (!pool.publish(await this.mail.event(box, created))) return;
    if (fresh) this.store.freshSaid = [...new Set([...this.store.freshSaid, ...tags])];
    this.latest = box;
    this.latestCreated = created;
  }
}
