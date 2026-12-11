import { describe, expect, it } from 'vitest';
import type { NostrEvent } from '@/together/nostr';
import { fromBase64Url } from './group';
import { AddonMail, apply, clean, MAX_OWN, merged, refOf, type AddonsBox, type SyncedAddon } from './addonMail';
import { AddonsSync, baseOf, type AddonSyncStore, type AddonsTransportFactory, type SyncedAddonList } from './addonsSync';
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

  it('follows the order, switches and removals, keeping published ones to the catalog', () => {
    const local: Item[] = [{ ref: 'admin:a', admin: true, on: true }, { ref: 'admin:b', admin: true, on: true }, { ref: 'url:https://x.example/', on: true }, { ref: 'url:https://gone.example/', on: true }, { ref: null, on: true }];
    expect(applied(local, [own('new'), admin('c'), own('x', false), admin('a', false)])).toEqual([
      { ref: 'url:https://new.example/', on: true },
      { ref: 'url:https://x.example/', on: false },
      { ref: 'admin:a', admin: true, on: false },
      { ref: 'admin:b', admin: true, on: true },
      { ref: null, on: true },
    ]);
  });

  it('cleans a box and merges lists', () => {
    const many = Array.from({ length: 30 }, (_, i) => own(`s${i}`));
    expect(clean([...many, { on: true }, admin('bad id!'), { url: 'ftp://x/', on: true }])).toEqual(many.slice(0, MAX_OWN));
    expect(merged([own('a'), admin('p')], [own('b'), own('a', false), admin('q')])).toEqual([own('a'), admin('p'), own('b'), admin('q')]);
  });

  it('keeps an add-on by its base address', () => {
    expect(baseOf('https://x.example/key/abc/manifest.json')).toBe('https://x.example/key/abc/');
    expect(baseOf('https://x.example/key/abc')).toBe('https://x.example/key/abc/');
  });
});

describe('between devices', () => {
  /** One relay the devices share: it keeps the newest box and hands it to each new subscription. */
  class Relay {
    kept: NostrEvent | null = null;
    said = 0;
    private listeners = new Set<(e: NostrEvent) => void>();
    factory: AddonsTransportFactory = (_filter, onEvent, onConnected, onCaughtUp) => ({
      start: () => {
        this.listeners.add(onEvent);
        onConnected(1);
        if (this.kept) onEvent(this.kept);
        onCaughtUp();
      },
      publish: (event) => {
        this.said++;
        if (!this.kept || event.created_at >= this.kept.created_at) this.kept = event;
        for (const l of this.listeners) if (l !== onEvent) l(event);
        return true;
      },
      close: () => { this.listeners.delete(onEvent); },
    });
  }

  class List implements SyncedAddonList {
    private listeners = new Set<() => void>();
    constructor(public items: SyncedAddon[]) {}
    shared = () => this.items;
    onChange(l: () => void) { this.listeners.add(l); return () => this.listeners.delete(l); }
    set(items: SyncedAddon[]) { this.items = items; for (const l of this.listeners) l(); }
    take(incoming: SyncedAddon[]) {
      this.items = apply(this.items, incoming, refOf, (s) => s.admin != null, (s, on) => ({ ...s, on }), (s) => s);
    }
  }

  const store = (): AddonSyncStore => ({ takenAt: 0, said: '', settled: false });
  let now = 1_000_000;
  const clock = () => now++;
  const wait = (ms: number) => new Promise((r) => setTimeout(r, ms));
  const until = async (f: () => boolean) => { for (let i = 0; i < 200 && !f(); i++) await wait(10); expect(f()).toBe(true); };

  async function device(id: string, relay: Relay, list: List, s = store(), ask: (q: unknown) => void = () => {}) {
    const mail = await AddonMail.of(secret());
    const sync = new AddonsSync(mail, id, list, s, ask, relay.factory, clock, 20, 200, 10);
    sync.start();
    return sync;
  }

  it('a change on one device reaches the other, and isn\'t said back', async () => {
    const relay = new Relay();
    const phone = new List([admin('a'), own('x')]);
    const a = await device('phone', relay, phone);
    await until(() => relay.kept != null);
    const web = new List([admin('a')]);
    const b = await device('web', relay, web);
    await until(() => web.items.length === 2);
    phone.set([own('x', false), own('y'), admin('a')]);
    await until(() => web.items.length === 3 && web.items[0]!.on === false);
    const said = relay.said;
    await wait(100);
    expect(relay.said).toBe(said);
    a.stop(); b.stop();
  });

  it('says a change made before the relays answered', async () => {
    const relay = new Relay();
    const s = store();
    const a = await device('phone', relay, new List([own('x')]), s);
    await until(() => relay.kept != null);
    a.stop();
    const b = await device('phone', relay, new List([own('x'), own('y')]), s);
    const mail = await AddonMail.of(secret());
    await until(() => relay.said >= 2);
    expect((await mail.open(relay.kept!))?.sources).toEqual([own('x'), own('y')]);
    b.stop();
  });

  it('asks first when both have their own add-ons', async () => {
    const relay = new Relay();
    const a = await device('phone', relay, new List([own('x')]));
    await until(() => relay.kept != null);
    let asked: unknown = null;
    const web = new List([own('y')]);
    const b = await device('web', relay, web, store(), (q) => { asked = q; });
    await until(() => asked != null);
    expect(asked).toEqual({ theirs: 1, mine: 1 });
    await b.answer('both');
    expect(web.items).toEqual([own('x'), own('y')]);
    a.stop(); b.stop();
  });
});
