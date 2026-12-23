import { describe, expect, it } from 'vitest';
import type { NostrEvent } from '@/together/nostr';
import { fromBase64Url } from './group';
import { AddonMail, apply, canCombine, clean, keptOf, MAX_OWN, merged, refOf, shareable, tagOf, withKept, type AddonsBox, type KeptAddon, type SyncedAddon } from './addonMail';
import { AddonsSync, baseOf, type AddonArrival, type AddonSyncQuestion, type AddonSyncStore, type AddonsTransportFactory, type SyncedAddonList } from './addonsSync';
import vectors from './addonsVectors.json';

const secret = () => fromBase64Url(vectors.secret);
const own = (name: string, on = true): SyncedAddon => ({ url: `https://${name}.example/`, name, on });
const admin = (id: string, on = true): SyncedAddon => ({ admin: id, on });

describe('the add-on box, as the phone makes it', () => {
  it('opens the shared vector, with the same author and tag as AddonMail.kt', async () => {
    const mail = await AddonMail.of(secret());
    expect(mail.author).toBe(vectors.author);
    expect(mail.tag).toBe(vectors.tag);
    const box = await mail.open(vectors.event as NostrEvent);
    expect(box?.by).toBe('web000000001');
    expect(box?.sources.map(refOf)).toEqual(['admin:lossless', 'url:https://mine.example/key/abc/']);
    expect(box?.sources[0]?.on).toBe(false);
  });

  it('opens what the phone sealed', async () => {
    const mail = await AddonMail.of(secret());
    const box = await mail.open(vectors.phone as NostrEvent);
    expect(box).toEqual({ v: 1, at: 7, by: 'phone0000001', sources: [{ url: 'https://mine.example/key/abc/', name: 'Mine', on: true }, { admin: 'lossless', on: true }] });
  });

  it('opens only in its group, and keeps the address sealed', async () => {
    const mail = await AddonMail.of(secret());
    const box: AddonsBox = { v: 1, at: 5, by: 'pc', sources: [admin('a'), own('mine', false)] };
    const event = await mail.event(box, 100);
    expect(await mail.open(event)).toEqual(box);
    expect(event.content).not.toContain('mine.example');
    expect(await (await AddonMail.of(new Uint8Array(32).fill(2))).open(event)).toBeNull();
  });
});

describe('the rules, as on the phone', () => {
  type Item = { ref: string | null; admin?: boolean; on: boolean };
  const applied = (local: Item[], incoming: SyncedAddon[]) =>
    apply(local, incoming, (i) => i.ref, (i) => !!i.admin, (i, on) => ({ ...i, on }), (s) => ({ ref: refOf(s), on: s.on }));

  it('follows the order, switches and removals, keeping the rest where they were', () => {
    const local: Item[] = [{ ref: 'admin:a', admin: true, on: true }, { ref: 'admin:b', admin: true, on: true }, { ref: 'url:https://x.example/', on: true }, { ref: 'url:https://gone.example/', on: true }, { ref: null, on: true }];
    expect(applied(local, [own('new'), admin('c'), own('x', false), admin('a', false)])).toEqual([
      { ref: 'url:https://new.example/', on: true },
      { ref: 'url:https://x.example/', on: false },
      { ref: null, on: true },
      { ref: 'admin:a', admin: true, on: false },
      { ref: 'admin:b', admin: true, on: true },
    ]);
  });

  it('cleans a box and merges lists', () => {
    const many = Array.from({ length: 30 }, (_, i) => own(`s${i}`));
    expect(clean([...many, { on: true }, admin('bad id!'), { url: 'ftp://x/', on: true }, { url: 'https://192.168.1.5/', on: true }])).toEqual(many.slice(0, MAX_OWN));
    expect(merged([own('a'), admin('p')], [own('b'), own('a', false), admin('q')])).toEqual([own('a'), admin('p'), own('b'), admin('q')]);
    const n = (k: number, p: string) => Array.from({ length: k }, (_, i) => own(`${p}${i}`));
    expect(canCombine(n(10, 'g'), n(10, 'm'))).toBe(true);
    expect(canCombine(n(10, 'g'), n(11, 'm'))).toBe(false);
  });

  it('never shares an add-on on the person\'s own network', () => {
    for (const url of ['http://127.0.0.1:8787/', 'https://localhost:8443/', 'https://localhost.:8443/', 'https://nas.local./', 'https://nas.local../', 'https://localhost...:8443/', 'https://192.168.1.20/', 'https://10.0.0.2/x/', 'https://172.20.1.1/',
      'https://100.100.1.1/', 'https://169.254.1.1/', 'https://nas.local/', 'https://nas/', 'https://[::1]/', 'https://[fd00::1]/',
      'https://box.lan/', 'https://box.home.arpa/', 'http://addon.example.com/', 'https://user:pw@addon.example.com/']) expect(shareable(url), url).toBe(false);
    for (const url of ['https://addon.example.com/key/abc/', 'https://8.8.8.8/', 'https://172.32.0.1/']) expect(shareable(url), url).toBe(true);
  });

  it('says on what a device can\'t take, in place', () => {
    const incoming = [own('a'), admin('new'), own('b'), own('c')];
    const here = [own('a'), own('b')];
    const kept = keptOf(incoming, here);
    expect(kept).toEqual<KeptAddon[]>([{ after: 'url:https://a.example/', addon: admin('new') }, { after: 'url:https://b.example/', addon: own('c') }]);
    expect(withKept(here, kept)).toEqual(incoming);
  });

  it('keeps an add-on by its base address', () => {
    expect(baseOf('https://x.example/key/abc/manifest.json')).toBe('https://x.example/key/abc/');
    expect(baseOf('https://x.example/key/abc')).toBe('https://x.example/key/abc/');
  });
});

describe('between devices', () => {
  type Link = { up: () => void; down: () => void };
  /** One relay the devices share: it keeps the newest box and hands it to each new subscription. */
  class Relay {
    kept: NostrEvent | null = null;
    said = 0;
    /** The kept box reaches a new subscription this long after the relay said it was through. */
    lateMs = 0;
    /** Sends that are taken but never get anywhere (a dead socket). */
    lose = 0;
    /** How long a send takes to reach the others (a slow relay, a phone put away). */
    liveMs = 0;
    private listeners = new Set<(e: NostrEvent) => void>();
    links: Link[] = [];
    /** A box a relay that missed the later sends hands out again, to everyone listening. */
    replay(event: NostrEvent) { for (const l of this.listeners) l(event); }
    factory: AddonsTransportFactory = (_filter, onEvent, onConnected, onCatchUp) => {
      let open = false;
      const up = () => {
        open = true;
        this.listeners.add(onEvent);
        onConnected(1);
        onCatchUp(1, 0);
        const kept = this.kept;
        if (this.lateMs === 0) {
          if (kept) onEvent(kept);
          onCatchUp(1, 1);
        } else {
          onCatchUp(1, 1);
          setTimeout(() => { if (kept && open) onEvent(kept); }, this.lateMs);
        }
      };
      const down = () => {
        open = false;
        this.listeners.delete(onEvent);
        onConnected(0);
        onCatchUp(0, 0);
      };
      this.links.push({ up, down });
      return {
        start: up,
        publish: (event) => {
          if (!open) return false;
          if (this.lose > 0) { this.lose--; return true; }
          this.said++;
          if (!this.kept || event.created_at >= this.kept.created_at) this.kept = event;
          const deliver = () => { for (const l of this.listeners) if (l !== onEvent) l(event); };
          if (this.liveMs === 0) deliver(); else setTimeout(deliver, this.liveMs);
          return true;
        },
        close: () => { open = false; this.listeners.delete(onEvent); },
      };
    };
  }

  let now = 1_000_000;
  const clock = () => now++;

  class List implements SyncedAddonList {
    private listeners = new Set<() => void>();
    edited = 0;
    refuse = new Set<string>();
    constructor(public items: SyncedAddon[]) {}
    shared = () => this.items;
    editedAt = () => this.edited;
    onChange(l: () => void) { this.listeners.add(l); return () => this.listeners.delete(l); }
    set(items: SyncedAddon[]) { this.items = items; this.edited = clock(); for (const l of this.listeners) l(); }
    take(incoming: SyncedAddon[]) {
      this.items = apply(this.items, incoming, refOf, (s) => s.admin != null, (s, on) => ({ ...s, on }), (s) => (this.refuse.has(refOf(s)) ? null : s));
    }
  }

  const store = (): AddonSyncStore => ({ at: 0, seenEdit: 0, settled: false, alone: false, aloneAt: 0, kept: [], freshSaid: [], freshSeen: {} });
  const wait = (ms: number) => new Promise((r) => setTimeout(r, ms));
  const until = async (f: () => boolean) => { for (let i = 0; i < 250 && !f(); i++) await wait(10); expect(f()).toBe(true); };
  const bare = (l: SyncedAddon[] | undefined) => l?.map(({ from: _from, ...s }) => s);
  /** The same list, whatever order each entry's fields came in. */
  const sameList = (a: SyncedAddon[] | undefined, b: SyncedAddon[]) =>
    a != null && a.length === b.length && a.every((x, i) => refOf(x) === refOf(b[i]!) && x.on === b[i]!.on && x.name === b[i]!.name);
  let opened: SyncedAddon[] | undefined;
  /** What the relay keeps, opened (kept in [opened] for synchronous checks). */
  let reader: AddonMail | null = null;
  const keeps = async (relay: Relay) => {
    reader ??= await AddonMail.of(secret());
    opened = relay.kept ? (await reader.open(relay.kept))?.sources : undefined;
    return bare(opened);
  };
  const untilKept = async (relay: Relay, want: SyncedAddon[]) => {
    for (let i = 0; i < 250; i++) {
      if (sameList(await keeps(relay), want)) return;
      await wait(10);
    }
    expect(await keeps(relay)).toEqual(want);
  };

  type Dev = { sync: AddonsSync; asked: () => AddonSyncQuestion | null; arrived: AddonArrival[]; link: Link };
  async function device(id: string, relay: Relay, list: List, s = store()): Promise<Dev> {
    const mail = await AddonMail.of(secret());
    let asked: AddonSyncQuestion | null = null;
    const arrived: AddonArrival[] = [];
    const sync = new AddonsSync(mail, id, {
      list, store: s, onQuestion: (q) => { asked = q; }, onArrival: (a) => arrived.push(a), transport: relay.factory,
      clock, myName: () => id.toUpperCase(), settleMs: 20, storedWaitMs: 200, graceMs: 10,
    });
    sync.start();
    return { sync, asked: () => asked, arrived, link: relay.links[relay.links.length - 1]! };
  }

  it('a change on one device reaches the other, and isn\'t said back', async () => {
    const relay = new Relay();
    const phone = new List([admin('a'), own('x')]);
    const a = await device('phone', relay, phone);
    await until(() => relay.kept != null);
    const web = new List([admin('a')]);
    const b = await device('web', relay, web);
    await until(() => web.items.length === 2);
    expect(b.arrived).toEqual([{ name: 'x', from: 'PHONE' }]);
    phone.set([own('x', false), own('y'), admin('a')]);
    await until(() => web.items.length === 3 && web.items[0]!.on === false);
    const said = relay.said;
    await wait(100);
    expect(relay.said).toBe(said);
    a.sync.stop(); b.sync.stop();
  });

  it('an old list coming back doesn\'t overwrite a newer one', async () => {
    const relay = new Relay();
    const phone = new List([own('x')]);
    const a = await device('phone', relay, phone);
    await until(() => relay.kept != null);
    const s = store();
    const tv = new List([]);
    const b = await device('tv', relay, tv, s);
    await until(() => tv.items.length === 1);
    b.sync.stop();
    phone.set([own('x'), own('new')]);
    await untilKept(relay, [own('x'), own('new')]);
    const back = await device('tv', relay, tv, s);
    await until(() => tv.items.length === 2);
    await wait(100);
    expect(await keeps(relay)).toEqual([own('x'), own('new')]);
    a.sync.stop(); back.sync.stop();
  });

  it('a change made offline counts from when it was made', async () => {
    const relay = new Relay();
    const phone = new List([own('x')]);
    const ps = store();
    const a = await device('phone', relay, phone, ps);
    await until(() => relay.kept != null);
    const tv = new List([]);
    const b = await device('tv', relay, tv);
    await until(() => tv.items.length === 1);
    // The TV's answer reached the phone: its list was merged, so a change made there is an edit like any.
    await until(() => !ps.alone);
    a.link.down();
    phone.set([own('x'), own('phone-only')]);
    await wait(50);
    tv.set([own('x', false)]);
    await untilKept(relay, [own('x', false)]);
    a.link.up();
    await until(() => sameList(phone.items, [own('x', false)]));
    await wait(100);
    expect(await keeps(relay)).toEqual([own('x', false)]);
    a.sync.stop(); b.sync.stop();
  });

  it('says a change made offline once the relays are back, and again after a lost send', async () => {
    const relay = new Relay();
    const phone = new List([own('x')]);
    const a = await device('phone', relay, phone);
    await until(() => relay.kept != null);
    a.link.down();
    phone.set([own('x'), own('y')]);
    await wait(100);
    a.link.up();
    await untilKept(relay, [own('x'), own('y')]);
    relay.lose = 1;
    phone.set([own('y')]);
    await wait(100);
    expect(await keeps(relay)).toEqual([own('x'), own('y')]);
    a.link.down();
    a.link.up();
    await untilKept(relay, [own('y')]);
    a.sync.stop();
  });

  it('a group list coming late isn\'t overwritten', async () => {
    const relay = new Relay();
    const a = await device('phone', relay, new List([own('x'), admin('a')]));
    await until(() => relay.kept != null);
    a.sync.stop();
    relay.lateMs = 150;
    const tv = new List([admin('a')]);
    const b = await device('tv', relay, tv);
    await until(() => tv.items.length === 2);
    await untilKept(relay, [own('x'), admin('a')]);
    b.sync.stop();
  });

  it('a device that hears nothing doesn\'t wipe the others while they\'re online', async () => {
    const relay = new Relay();
    const phone = new List([own('x'), admin('a')]);
    const a = await device('phone', relay, phone);
    await until(() => relay.kept != null);
    // A fresh TV with published add-ons only, that can't get the kept list in time: it says nothing.
    relay.lateMs = 5_000;
    const said = relay.said;
    const tv = new List([admin('a')]);
    const b = await device('tv', relay, tv);
    await wait(400);
    expect(relay.said).toBe(said);
    expect(bare(phone.items)).toEqual(bare([own('x'), admin('a')]));
    // Once the phone says its list again (a change), the TV takes it.
    phone.set([own('x'), own('y'), admin('a')]);
    await until(() => tv.items.length === 3);
    a.sync.stop(); b.sync.stop();
  });

  it('asks first when both have their own add-ons, also when the group\'s list comes late', async () => {
    const relay = new Relay();
    const a = await device('phone', relay, new List([own('x')]));
    await until(() => relay.kept != null);
    a.sync.stop();
    relay.lateMs = 150;
    const web = new List([own('y')]);
    const b = await device('web', relay, web);
    await until(() => b.asked() != null);
    expect(b.asked()).toEqual({ theirs: 1, mine: 1, canCombine: true });
    await b.sync.answer('both');
    expect(bare(web.items)).toEqual([own('x'), own('y')]);
    await untilKept(relay, [own('x'), own('y')]);
    b.sync.stop();
  });

  it('doesn\'t take a list that was never merged over the group\'s own', async () => {
    const relay = new Relay();
    const phone = new List([own('x'), admin('a')]);
    const a = await device('phone', relay, phone);
    await until(() => relay.kept != null);
    // A PC where the person added an add-on, turned on without hearing the group's list in time: it says its
    // own, newer by its edit, but never merged with the group's.
    relay.lateMs = 5_000;
    const pc = new List([]);
    pc.set([own('y')]);
    const b = await device('pc', relay, pc);
    await untilKept(relay, [own('y')]);
    // The phone doesn't take it as an edit and drop x: it asks, its own list untouched.
    await until(() => a.asked() != null);
    expect(bare(phone.items)).toEqual(bare([own('x'), admin('a')]));
    await a.sync.answer('both');
    await until(() => ['x', 'y'].every((k) => pc.items.some((s) => refOf(s) === refOf(own(k)))));
    a.sync.stop(); b.sync.stop();
  });

  it('a removal on the first device is taken by one that joined with the same list', async () => {
    const relay = new Relay();
    const phone = new List([own('x'), own('y')]);
    const a = await device('phone', relay, phone);
    await until(() => relay.kept != null);
    // Another device joins with the same list and answers the phone's fresh one, but the answer is slow.
    relay.liveMs = 300;
    const web = new List([own('x'), own('y')]);
    const b = await device('web', relay, web);
    // The phone removes y before it hears the answer, then x: each is taken without asking.
    phone.set([own('x')]);
    await until(() => web.items.length === 1);
    phone.set([]);
    await until(() => web.items.length === 0);
    expect(b.asked()).toBeNull();
    a.sync.stop(); b.sync.stop();
  });

  it('a removal before the answer keeps what the other device added', async () => {
    const relay = new Relay();
    const phone = new List([own('x'), own('y')]);
    const a = await device('phone', relay, phone);
    await until(() => relay.kept != null);
    // A PC with z besides combines the phone's fresh list; its answer is slow.
    relay.liveMs = 300;
    const pc = new List([own('x'), own('y'), own('z')]);
    const b = await device('pc', relay, pc);
    // The phone removes y before the answer comes: y goes on both, and z comes to the phone.
    phone.set([own('x')]);
    const want = [own('x'), own('z')];
    for (let i = 0; i < 300 && !(sameList(bare(phone.items), want) && sameList(bare(pc.items), want)); i++) await wait(10);
    await wait(1000);
    expect(bare(phone.items)).toEqual(want);
    expect(bare(pc.items)).toEqual(want);
    expect(a.asked()).toBeNull();
    expect(b.asked()).toBeNull();
    a.sync.stop(); b.sync.stop();
  });

  it('a removal made before a device saw any list from it is asked about, not applied to its own add-on', async () => {
    const relay = new Relay();
    const phone = new List([own('x'), own('y')]);
    const a = await device('phone', relay, phone);
    await until(() => relay.kept != null);
    // Nobody answered yet: the phone removes y, and its next fresh list says so.
    phone.set([own('x')]);
    await untilKept(relay, [own('x')]);
    a.sync.stop();
    // A TV that has y itself and never saw the phone's first list: its own y isn't dropped on the phone's say-so.
    const tv = new List([own('x'), own('y')]);
    const b = await device('tv', relay, tv);
    await until(() => b.asked() != null);
    expect(b.asked()).toEqual({ theirs: 1, mine: 2, canCombine: true });
    await wait(300);
    expect(bare(tv.items)).toEqual([own('x'), own('y')]);
    b.sync.stop();
    // A PC with one more of its own is asked just the same, and the pick decides.
    const pc = new List([own('x'), own('y'), own('w')]);
    const c = await device('pc', relay, pc);
    await until(() => c.asked() != null);
    expect(c.asked()!.mine).toBe(3);
    await c.sync.answer('theirs');
    await until(() => pc.items.length === 1);
    expect(bare(pc.items)).toEqual([own('x')]);
    c.sync.stop();
  });

  it('a question shown and not answered is asked again after a restart, not decided by what the list said', async () => {
    const relay = new Relay();
    const phone = new List([own('x'), own('y')]);
    const a = await device('phone', relay, phone);
    await until(() => relay.kept != null);
    // The phone removes y before anyone answered, so its next fresh list says y is gone.
    phone.set([own('x')]);
    await untilKept(relay, [own('x')]);
    a.sync.stop();
    // A PC with x and y of its own is asked, and the phone is not yet counted as heard from.
    const pc = new List([own('x'), own('y')]);
    const pcStore = store();
    const b = await device('pc', relay, pc, pcStore);
    await until(() => b.asked() != null);
    expect(b.asked()).toEqual({ theirs: 1, mine: 2, canCombine: true });
    expect(Object.keys(pcStore.freshSeen)).toEqual([]);
    b.sync.stop();
    // Reloaded without an answer: the same question again, and y is still there.
    const c = await device('pc', relay, pc, pcStore);
    await until(() => c.asked() != null);
    await wait(300);
    expect(c.asked()).toEqual({ theirs: 1, mine: 2, canCombine: true });
    expect(bare(pc.items)).toEqual([own('x'), own('y')]);
    // Keeping its own is the answer: only then the phone's list counts as taken in.
    await c.sync.answer('mine');
    expect(Object.keys(pcStore.freshSeen)).toEqual(['phone']);
    c.sync.stop();
  });

  it('a list ignored because of what was taken in is answered, so its device merges', async () => {
    const relay = new Relay();
    const phone = new List([own('x'), own('y')]);
    const a = await device('phone', relay, phone);
    await until(() => relay.kept != null);
    const web = new List([own('x'), own('y')]);
    const webStore = store();
    const b = await device('web', relay, web, webStore);
    await until(() => webStore.settled && Object.keys(webStore.freshSeen).length === 1);
    await wait(300);
    // Sync turned off and on again on the phone: its state is gone, the relays keep nothing, and its list's last
    // change is older than the fresh list the web took in. It has z besides.
    a.sync.stop();
    relay.kept = null;
    const reset = new List([own('x'), own('y'), own('z')]);
    const c = await device('phone', relay, reset);
    // The web answers, and the phone, never merged, merges: both have all three, and nobody is asked.
    await until(() => web.items.length === 3 && reset.items.length === 3);
    expect(bare(web.items)).toEqual([own('x'), own('y'), own('z')]);
    expect(bare(reset.items)).toEqual([own('x'), own('y'), own('z')]);
    expect(b.asked()).toBeNull();
    expect(c.asked()).toBeNull();
    b.sync.stop(); c.sync.stop();
  });

  it('a fresh list replayed many times is answered once', async () => {
    const relay = new Relay();
    const phone = new List([own('x')]);
    const a = await device('phone', relay, phone);
    await until(() => relay.kept != null);
    const old = relay.kept!;
    const web = new List([]);
    const b = await device('web', relay, web);
    await until(() => web.items.length === 1);
    await wait(300);
    const said = relay.said;
    for (let i = 0; i < 5; i++) relay.replay(old);
    await wait(600);
    // One answer at most, for the same list however often a relay sends it.
    expect(relay.said - said).toBeLessThanOrEqual(2);
    a.sync.stop(); b.sync.stop();
  });

  it('what an earlier build kept as addresses is not kept', async () => {
    const relay = new Relay();
    const s = store();
    s.freshSaid = ['url:https://secret.example/?token=abc', await tagOf(refOf(own('x')))];
    const a = await device('phone', relay, new List([own('x')]), s);
    await until(() => relay.kept != null);
    expect(s.freshSaid.some((t) => t.includes('example'))).toBe(false);
    a.sync.stop();
  });

  it('a device whose only add-on was removed elsewhere is asked, not dropped silently', async () => {
    const relay = new Relay();
    const phone = new List([own('x'), own('y')]);
    const a = await device('phone', relay, phone);
    await until(() => relay.kept != null);
    phone.set([own('x')]);
    await untilKept(relay, [own('x')]);
    a.sync.stop();
    // A PC that has its own y, the only one it has: asked, and nothing is dropped before the person picks.
    const pc = new List([own('y')]);
    const b = await device('pc', relay, pc);
    await until(() => b.asked() != null);
    expect(b.asked()).toEqual({ theirs: 1, mine: 1, canCombine: true });
    await wait(300);
    expect(bare(pc.items)).toEqual([own('y')]);
    b.sync.stop();
  });

  it('both together gives what the question counted', async () => {
    const relay = new Relay();
    const phone = new List([own('x'), own('y')]);
    const a = await device('phone', relay, phone);
    await until(() => relay.kept != null);
    phone.set([own('x')]);
    await untilKept(relay, [own('x')]);
    a.sync.stop();
    const web = new List([own('y'), own('w')]);
    const b = await device('web', relay, web);
    await until(() => b.asked() != null);
    expect(b.asked()!.mine).toBe(2);
    await b.sync.answer('both');
    // The group's list first, then this browser's: nothing the question counted is left out.
    await until(() => web.items.length === 3);
    expect(bare(web.items)).toEqual([own('x'), own('y'), own('w')]);
    b.sync.stop();
  });

  it('an old fresh list replayed after a reload deletes nothing', async () => {
    const relay = new Relay();
    const phone = new List([own('x'), own('y')]);
    const a = await device('phone', relay, phone);
    await until(() => relay.kept != null);
    phone.set([own('x')]);
    await untilKept(relay, [own('x')]);
    const old = relay.kept!;
    // The web joins with y, never having seen the phone's first list: asked, and takes the phone's list (y goes
    // there too); the phone is told it was seen.
    const web = new List([own('x'), own('y')]);
    const webStore = store();
    const b = await device('web', relay, web, webStore);
    await until(() => b.asked() != null);
    await b.sync.answer('theirs');
    await until(() => web.items.length === 1 && webStore.settled);
    await wait(300);
    // y is added back on the phone, and the web is reloaded (what it handled is gone from memory).
    phone.set([own('x'), own('y')]);
    await until(() => web.items.length === 2);
    b.sync.stop();
    const again = await device('web', relay, web, webStore);
    await wait(500);
    // A relay that missed the later sends hands out the old fresh list (with y gone) again.
    relay.replay(old);
    await wait(1000);
    expect(bare(web.items)).toEqual([own('x'), own('y')]);
    expect(bare(phone.items)).toEqual([own('x'), own('y')]);
    expect(again.asked()).toBeNull();
    a.sync.stop(); again.sync.stop();
  });

  it('what the state remembers of a removed add-on isn\'t its address', async () => {
    const relay = new Relay();
    const phone = new List([own('x'), own('y')]);
    const phoneStore = store();
    const a = await device('phone', relay, phone, phoneStore);
    await until(() => relay.kept != null);
    phone.set([own('x')]);
    await untilKept(relay, [own('x')]);
    // A short hash of each add-on's ref, the same as the phone makes (see AddonSyncTest).
    expect(await tagOf('url:https://y.example/')).toBe('0b2419bba366d62b');
    await until(() => phoneStore.freshSaid.length === 2);
    expect(new Set(phoneStore.freshSaid)).toEqual(new Set([await tagOf(refOf(own('x'))), await tagOf(refOf(own('y')))]));
    expect(phoneStore.freshSaid.some((t) => t.includes('example'))).toBe(false);
    a.sync.stop();
  });

  it('a removal made offline survives a reload before the answer', async () => {
    const relay = new Relay();
    const phone = new List([own('x'), own('y')]);
    const phoneStore = store();
    const a = await device('phone', relay, phone, phoneStore);
    await until(() => relay.kept != null);
    // The phone goes offline; the web answers its fresh list meanwhile.
    a.link.down();
    const web = new List([own('x'), own('y')]);
    const b = await device('web', relay, web);
    await wait(300);
    // Still offline, the person removes y; then the page is reloaded (what it said is gone from memory).
    phone.set([own('x')]);
    await wait(100);
    a.sync.stop();
    const again = await device('phone', relay, phone, phoneStore);
    for (let i = 0; i < 250 && !(phone.items.length === 1 && web.items.length === 1); i++) await wait(10);
    await wait(500);
    expect(bare(phone.items)).toEqual([own('x')]);
    expect(bare(web.items)).toEqual([own('x')]);
    again.sync.stop(); b.sync.stop();
  });

  it('a removal on the first device isn\'t undone by one that combined', async () => {
    const relay = new Relay();
    const phone = new List([own('x'), admin('a')]);
    const a = await device('phone', relay, phone);
    await until(() => relay.kept != null);
    // A TV with only catalog add-ons combines and says the combined list as the newest.
    const tv = new List([admin('b')]);
    const b = await device('tv', relay, tv);
    await until(() => tv.items.some((s) => refOf(s) === refOf(own('x'))));
    await wait(100);
    // The phone removes x: the TV takes it, and x doesn't come back on the phone.
    phone.set(phone.items.filter((s) => refOf(s) !== refOf(own('x'))));
    await until(() => !tv.items.some((s) => refOf(s) === refOf(own('x'))));
    await wait(200);
    expect(phone.items.some((s) => refOf(s) === refOf(own('x')))).toBe(false);
    expect(b.asked()).toBeNull();
    a.sync.stop(); b.sync.stop();
  });

  it('a device that hasn\'t merged yet doesn\'t wipe the others with its first change', async () => {
    // The phone shared x long ago and is off now; the relays this PC reaches don't keep the group's list.
    const relay = new Relay();
    const pc = new List([own('y')]);
    const pcs = store();
    const b = await device('pc', relay, pc, pcs);
    await untilKept(relay, [own('y')]);
    // A change on the PC before it ever heard the group's list: still fresh.
    pc.set([own('y'), own('z')]);
    await untilKept(relay, [own('y'), own('z')]);
    // The phone comes back: its x isn't dropped unasked.
    const phone = new List([own('x')]);
    const a = await device('phone', relay, phone, { ...store(), settled: true, at: 1 });
    await until(() => a.asked() != null);
    expect(bare(phone.items)).toEqual([own('x')]);
    await a.sync.answer('both');
    await until(() => new Set(pc.items.map(refOf)).size === 3);
    // Merged there, the PC's list is an edit like any from now on.
    await until(() => !pcs.alone);
    pc.set([own('x'), own('y')]);
    await until(() => sameList(phone.items, [own('x'), own('y')]));
    a.sync.stop(); b.sync.stop();
  });

  it('answers a fresh list it already has, so it stops being fresh', async () => {
    const relay = new Relay();
    const pc = new List([own('y')]);
    const pcs = store();
    const b = await device('pc', relay, pc, pcs);
    await untilKept(relay, [own('y')]);
    const phone = new List([own('y')]);
    const a = await device('phone', relay, phone, { ...store(), settled: true, at: 1 });
    await until(() => !pcs.alone);
    expect(a.asked()).toBeNull();
    pc.set([own('y'), own('w')]);
    await until(() => sameList(phone.items, [own('y'), own('w')]));
    a.sync.stop(); b.sync.stop();
  });

  it('doesn\'t ask again about a list the person kept theirs over', async () => {
    const relay = new Relay();
    const phone = new List([own('x')]);
    const ps = store();
    const a = await device('phone', relay, phone, ps);
    await until(() => relay.kept != null);
    const tv = await device('tv', relay, new List([]));
    await until(() => !ps.alone);
    tv.sync.stop();
    // Someone with the secret says a fresh list, again and again, each time as the newest.
    const mail = await AddonMail.of(secret());
    const pool = relay.factory({}, () => {}, () => {}, () => {});
    pool.start();
    pool.publish(await mail.event({ v: 1, at: now + 60_000, by: 'zz', sources: [own('evil')], fresh: true }, Math.floor(now / 1000) + 1));
    await until(() => a.asked() != null);
    await a.sync.answer('mine');
    pool.publish(await mail.event({ v: 1, at: now + 120_000, by: 'zz', sources: [own('evil')], fresh: true }, Math.floor(now / 1000) + 50));
    await wait(300);
    expect(a.asked()).toBeNull();
    expect(bare(phone.items)).toEqual([own('x')]);
    a.sync.stop();
    pool.close();
  });

  it('takes a list from far ahead as from a little ahead', async () => {
    const relay = new Relay();
    const phone = new List([own('x')]);
    const ps = store();
    const a = await device('phone', relay, phone, ps);
    await until(() => relay.kept != null);
    // Another device takes the phone's list, and so the phone's is no longer fresh.
    const tv = await device('tv', relay, new List([]));
    await until(() => !ps.alone);
    tv.sync.stop();
    // Someone with the secret (or a wrong clock) says a list from years ahead.
    const mail = await AddonMail.of(secret());
    const pool = relay.factory({}, () => {}, () => {}, () => {});
    pool.start();
    pool.publish(await mail.event({ v: 1, at: now + 10 * 365 * 24 * 3600_000, by: 'zz', sources: [own('y')] }, Math.floor(now / 1000) + 1));
    await until(() => phone.items.length === 1 && refOf(phone.items[0]!) === refOf(own('y')));
    // A change made here a little later still wins.
    now += 11 * 60_000;
    phone.set([own('z')]);
    await untilKept(relay, [own('z')]);
    a.sync.stop();
    pool.close();
  });

  it('asks about a group list coming late after a reload', async () => {
    const relay = new Relay();
    // The browser's add-on, added before the phone's list was last changed.
    const web = new List([]);
    web.set([own('y')]);
    const phone = new List([]);
    const a = await device('phone', relay, phone);
    await wait(50);
    phone.set([own('x')]);
    await untilKept(relay, [own('x')]);
    a.sync.stop();
    // The browser settles without hearing it, and what it says never reaches the relay.
    relay.lateMs = 5_000;
    relay.lose = 1;
    const s = store();
    const b = await device('web', relay, web, s);
    await until(() => s.settled && s.alone);
    await wait(100);
    b.sync.stop();
    // Reloaded, it hears the phone's older list while catching up: asked about, y not dropped.
    relay.lateMs = 0;
    const back = await device('web', relay, web, s);
    await until(() => back.asked() != null);
    expect(bare(web.items)).toEqual([own('y')]);
    back.sync.stop();
  });

  it('doesn\'t offer both together past twenty of the person\'s own', async () => {
    const relay = new Relay();
    const n = (k: number, p: string) => Array.from({ length: k }, (_, i) => own(`${p}${i}`));
    const a = await device('phone', relay, new List(n(15, 'p')));
    await until(() => relay.kept != null);
    const web = new List(n(10, 'w'));
    const b = await device('web', relay, web);
    await until(() => b.asked() != null);
    expect(b.asked()?.canCombine).toBe(false);
    await b.sync.answer('both');
    expect(web.items).toEqual(n(10, 'w'));
    expect(b.asked()).not.toBeNull();
    a.sync.stop(); b.sync.stop();
  });

  it('an add-on a device can\'t take isn\'t removed through it', async () => {
    const relay = new Relay();
    const phone = new List([own('x'), admin('only-phone'), own('y')]);
    const a = await device('phone', relay, phone);
    await until(() => relay.kept != null);
    const web = new List([]);
    web.refuse = new Set(['admin:only-phone']);
    const b = await device('web', relay, web);
    await until(() => web.items.length === 2);
    web.set([own('x'), own('y', false)]);
    await untilKept(relay, [own('x'), admin('only-phone'), own('y', false)]);
    await until(() => sameList(phone.items, [own('x'), admin('only-phone'), own('y', false)]));
    a.sync.stop(); b.sync.stop();
  });
});
