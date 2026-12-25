import { describe, expect, it, vi } from 'vitest';
import { newPrivateKey, toHex } from '@/together/crypto';
import { signedEvent, type NostrEvent } from '@/together/nostr';
import type { TransportFactory } from '@/together/session';
import { ConnectGroup, fromBase64Url, hkdf } from './group';
import { decode, encode, fit, MAX_QUEUE, MAX_SEALED, queueId, type ConnectMsg, type CTrack } from './messages';
import { ConnectSession, KIND, meant, positionAt, route, type ConnectPlayer, type ConnectView, type Snapshot, type Timings } from './session';
import vectors from './vectors.json';

describe('group key, as the phone makes it', () => {
  it('matches the RFC and the shared vectors', async () => {
    expect(toHex(await hkdf(new Uint8Array(22).fill(0x0b), '', 42))).toBe(
      '8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8',
    );
    const group = await ConnectGroup.of(fromBase64Url(vectors.secret));
    expect(group.encoded).toBe(vectors.secret);
    expect(group.tag).toBe(vectors.tag);
    expect(await group.open(vectors.sealed)).toBe(vectors.plain);
    expect(await group.open(await group.seal('back'))).toBe('back');
    expect(await (await ConnectGroup.generate()).open(vectors.sealed)).toBeNull();
  });

  it('reads links and the bare secret', async () => {
    const g = await ConnectGroup.generate();
    expect(ConnectGroup.parse(g.appLink)).toBe(g.encoded);
    expect(ConnectGroup.parse(g.webLink)).toBe(g.encoded);
    expect(ConnectGroup.parse(` ${g.encoded} `)).toBe(g.encoded);
    expect(ConnectGroup.parse(`https://example.com/#/settings/devices?join=${g.encoded}`)).toBeNull();
    expect(ConnectGroup.parse(g.encoded.slice(1))).toBeNull();
  });
});

describe('messages, as the phone writes them', () => {
  it('reads the pinned format and drops strangers', () => {
    expect(decode('{"type":"command","from":"a","seq":1,"at":2,"to":"b","id":"c","action":"seek","pos":5000}')).toEqual({
      type: 'command', from: 'a', seq: 1, at: 2, to: 'b', id: 'c', action: 'seek', pos: 5000,
    });
    expect(decode('{"type":"dance","from":"a","seq":1,"at":2}')).toBeNull();
    expect(decode('not json')).toBeNull();
    expect(encode({ type: 'ack', from: 'a', seq: 1, at: 2, to: 'b', id: 'c' })).toBe('{"type":"ack","from":"a","seq":1,"at":2,"to":"b","id":"c"}');
  });

  it('reads settings offered to a device', async () => {
    const text = '{"type":"settings","from":"a","seq":1,"at":2,"to":"b","id":"c","name":"Pixel 8","settings":{"theme":{"mode":"DARK"}}}';
    expect(decode(text)).toEqual({ type: 'settings', from: 'a', seq: 1, at: 2, to: 'b', id: 'c', name: 'Pixel 8', settings: { theme: { mode: 'DARK' } } });
    expect(decode('{"type":"settings","from":"a","to":"b","id":"c","settings":{}}')).toBeNull();
    // A whole settings document goes sealed as it is, well under a relay's limit.
    const group = await ConnectGroup.generate();
    const settings = { theme: { mode: 'DARK', seedColor: -1754827 }, playback: Object.fromEntries(Array.from({ length: 80 }, (_, i) => [`switch${i}`, true])) };
    const msg: ConnectMsg = { type: 'settings', from: 'a', seq: 1, at: 2, to: 'b', id: 'c', name: 'Pixel 8', settings };
    const sealed = await fit(msg, group);
    expect(sealed.length).toBeLessThan(MAX_SEALED);
    expect(decode((await group.open(sealed))!)).toEqual(msg);
  });

  it('cuts a long queue to fit', async () => {
    const group = await ConnectGroup.generate();
    const long: CTrack = { id: 'dQw4w9WgXcQ', title: 'x'.repeat(300), artist: 'y'.repeat(300) };
    const sealed = await fit({ type: 'state', from: 'a', seq: 1, at: 2, track: long, playing: true, queue: Array(1000).fill(long) }, group);
    expect(sealed.length).toBeLessThanOrEqual(MAX_SEALED);
    const back = decode((await group.open(sealed))!);
    expect(back?.type === 'state' && back.queue!.length).toBeGreaterThan(0);
    expect(back?.type === 'state' && back.queue!.length).toBeLessThanOrEqual(MAX_QUEUE);
  });
});

// ---- Sessions against each other ---------------------------------------------------------------

/**
 * How relays treat each message: the delays its copies arrive after. Empty
 * drops it, two copies duplicate it, a longer delay than the next message's
 * reorders them.
 */
type Rule = (m: ConnectMsg) => number[];

/**
 * Relays in memory. Like real ones, nothing goes out until a transport has connected, [connectMs] after it starts.
 * With [chaos], each message is opened with its group and delivered as chaos.rule says.
 */
function bus(connectMs = 0, chaos?: { group?: ConnectGroup; rule: Rule }): TransportFactory {
  const listeners = new Set<(e: NostrEvent) => void>();
  const deliver = (e: NostrEvent) => {
    const group = chaos?.group;
    if (!group) return listeners.forEach((l) => setTimeout(() => l(e), 2));
    void group.open(e.content).then((plain) => {
      const m = plain ? decode(plain) : null;
      for (const d of m ? chaos.rule(m) : [0]) listeners.forEach((l) => setTimeout(() => l(e), 2 + d));
    });
  };
  return (_filter, onEvent, onConnected) => {
    let open = false;
    return {
      start: () => { listeners.add(onEvent); setTimeout(() => { open = true; onConnected(1); }, connectMs); },
      publish: (e) => { if (!open) return false; deliver(e); return true; },
      close: () => listeners.delete(onEvent),
    };
  };
}

const fast: Timings = { presenceMs: 200, goneMs: 700, stateMs: 100, queueMs: 30_000, commandMs: 400, transferMs: 400, tickMs: 20 };
const track = (c: string): CTrack => ({ id: c.repeat(11), title: `Song ${c}`, artist: 'Artist' });

function fakePlayer(playable = true, canMove = true) {
  // [stalled]: meant to play, but stalled to load and not moving.
  const s = { track: null as CTrack | null, queue: [] as CTrack[], playing: false, stalled: false, pos: 0, volume: 1, calls: [] as string[], needsTap: false };
  const player: ConnectPlayer = {
    snapshot: (): Snapshot | null =>
      s.track ? { track: s.track, private: false, playing: s.playing && !s.stalled, wants: s.playing, pos: s.pos, queue: s.queue, volume: s.volume, shuffle: false, repeat: 'off' } : null,
    play: () => { s.calls.push('play'); s.playing = true; },
    pause: () => { s.calls.push('pause'); s.playing = false; },
    next: () => { s.calls.push('next'); s.track = s.queue[0] ?? null; s.queue = s.queue.slice(1); s.pos = 0; },
    previous: () => { s.calls.push('previous'); },
    seekTo: (ms) => { s.calls.push(`seek ${ms}`); s.pos = ms; },
    setVolume: (v) => { s.calls.push(`volume ${v}`); s.volume = v; },
    setShuffle: (on, smart) => { s.calls.push(smart ? `shuffle ${on} smart` : `shuffle ${on}`); },
    setAutoplay: (on) => { s.calls.push(`autoplay ${on}`); },
    setRepeat: (mode) => { s.calls.push(`repeat ${mode}`); },
    needsTap: () => s.needsTap,
    playTrack: (t) => { s.track = t; s.playing = true; },
    addToQueue: (ts) => { s.queue = [...s.queue, ...ts]; },
    playNext: (ts) => { s.calls.push(`playNext ${ts.length}`); s.queue = [...ts, ...s.queue]; },
    playQueued: (at, id) => {
      const i = s.queue[at]?.id === id ? at : s.queue.findIndex((t) => t.id === id);
      if (i < 0) return false;
      s.calls.push(`jump ${i}`);
      s.track = s.queue[i]!;
      s.queue = s.queue.slice(i + 1);
      return true;
    },
    removeQueued: (at, id) => {
      const i = s.queue[at]?.id === id ? at : s.queue.findIndex((t) => t.id === id);
      if (i < 0) return false;
      s.calls.push(`remove ${i}`);
      s.queue = s.queue.filter((_, j) => j !== i);
      return true;
    },
    ...(canMove && {
      moveQueued: (from: number, to: number, id: string) => {
        if (s.queue[from]?.id !== id || to < 0 || to >= s.queue.length) return false;
        s.calls.push(`move ${from} ${to}`);
        const next = [...s.queue];
        const [t] = next.splice(from, 1);
        next.splice(to, 0, t!);
        s.queue = next;
        return true;
      },
    }),
    load: (queue, index, pos, playing) => {
      s.calls.push(`load ${queue.length}`);
      if (!playable) return false;
      s.track = queue[index]!; s.queue = queue.slice(index + 1); s.pos = pos; s.playing = playing;
      return true;
    },
  };
  return { s, player };
}

async function eventually(what: string, check: () => boolean, ms = 3_000): Promise<void> {
  const until = Date.now() + ms;
  while (Date.now() < until) {
    if (check()) return;
    await new Promise((r) => setTimeout(r, 10));
  }
  throw new Error(`never: ${what}`);
}

async function devices(...names: [string, string, boolean?, boolean?][]) {
  return devicesWith(fast, bus(), ...names);
}

async function devicesWith(timings: Timings, transport: TransportFactory, ...names: [string, string, boolean?, boolean?][]) {
  const group = await ConnectGroup.generate();
  return names.map(([id, name, playable, canMove]) => {
    const { s, player } = fakePlayer(playable ?? true, canMove ?? true);
    const d = { id, s, view: null as ConnectView | null, notices: [] as string[], movedTo: [] as string[], session: null as unknown as ConnectSession };
    d.session = new ConnectSession(group, id, name, 'web', player, (v) => { d.view = v; }, (t, n) => d.notices.push(t.replace('{0}', n)), timings, transport, undefined, (secret) => d.movedTo.push(secret));
    d.session.start();
    return d;
  });
}

const play = (d: Pick<Awaited<ReturnType<typeof devices>>[number], 's' | 'session'>, t: CTrack, pos = 0) => {
  d.s.track = t; d.s.playing = true; d.s.pos = pos;
  d.session.localChanged();
};

describe('sessions', () => {
  it('find each other, follow the one playing and act on it', async () => {
    const [a, b] = await devices(['a', 'Phone'], ['b', 'Chrome']);
    await eventually('see each other', () => a!.view?.devices.length === 1 && b!.view?.devices.length === 1);
    play(a!, track('x'));
    await eventually('b shows a', () => b!.view?.activeId === 'a' && b!.view.devices[0]!.state?.track?.id === track('x').id);
    expect(b!.session.intercept('pause')).toBe(true);
    await eventually('a paused', () => a!.s.calls.includes('pause'));
    await eventually('answered', () => b!.view!.pending.length === 0);
    expect(b!.notices).toEqual([]);
    expect(a!.session.intercept('pause')).toBe(false);
    a!.session.stop(); b!.session.stop();
  });

  it('says it is here once a relay connects, not only on the next round', async () => {
    const [a, b] = await devicesWith({ ...fast, presenceMs: 60_000 }, bus(50), ['a', 'Phone'], ['b', 'Chrome']);
    await eventually('see each other', () => a!.view?.devices.length === 1 && b!.view?.devices.length === 1, 1_000);
    a!.session.stop(); b!.session.stop();
  });

  it('moves paused music, and it stays where it was moved', async () => {
    const [a, b] = await devices(['a', 'Phone'], ['b', 'Chrome']);
    await eventually('see each other', () => a!.view?.devices.length === 1 && b!.view?.devices.length === 1);
    play(a!, track('x'));
    await eventually('b sees a', () => b!.view?.activeId === 'a');
    a!.s.playing = false;
    a!.session.localChanged();
    await new Promise((r) => setTimeout(r, 50));
    b!.session.transferTo('b');
    await eventually('b has it', () => b!.s.track?.id === track('x').id && !b!.s.playing);
    // a, told to pause (it already is), says so again: that doesn't take the music back.
    await new Promise((r) => setTimeout(r, 100));
    a!.session.localChanged();
    await new Promise((r) => setTimeout(r, 200));
    expect(a!.view?.activeId).toBe('b');
    expect(b!.view?.activeId).toBe('b');
    a!.session.stop(); b!.session.stop();
  });

  it('keeps a pause on screen over a report from before it landed', async () => {
    const [a, b] = await devices(['a', 'Phone'], ['b', 'Chrome']);
    play(a!, track('x'));
    await eventually('b controls a', () => b!.view?.activeId === 'a' && !!b!.view.devices[0]?.state?.playing);
    b!.session.intercept('pause');
    b!.session.handle({ type: 'state', from: 'a', seq: Number.MAX_SAFE_INTEGER - 1, at: Date.now(), track: track('x'), playing: true });
    expect(b!.view!.devices[0]!.state?.playing).toBe(false);
    a!.session.stop(); b!.session.stop();
  });

  it('keeps shuffle and repeat on screen over a report from before they landed', async () => {
    const [a, b] = await devices(['a', 'Phone'], ['b', 'Chrome']);
    play(a!, track('x'));
    await eventually('b controls a', () => b!.view?.activeId === 'a');
    b!.session.intercept('shuffle', 0, 1);
    b!.session.intercept('repeat', 0, 0, 'all');
    b!.session.intercept('autoplay', 0, 0);
    b!.session.handle({ type: 'state', from: 'a', seq: Number.MAX_SAFE_INTEGER - 1, at: Date.now(), track: track('x'), playing: true, autoplay: true });
    expect(b!.view!.devices[0]!.state?.shuffle).toBe(true);
    expect(b!.view!.devices[0]!.state?.repeat).toBe('all');
    expect(b!.view!.devices[0]!.state?.autoplay).toBe(false);
    a!.session.stop(); b!.session.stop();
  });

  it('sends shuffle and repeat to the device playing', async () => {
    const [a, b] = await devices(['a', 'Phone'], ['b', 'Chrome']);
    play(a!, track('x'));
    await eventually('b controls a', () => b!.view?.activeId === 'a');
    b!.session.intercept('repeat', 0, 0, 'all');
    b!.session.intercept('shuffle', 0, 1);
    await eventually('a set', () => a!.s.calls.includes('repeat all') && a!.s.calls.includes('shuffle true'));
    b!.session.intercept('shuffle', 0, 1, 'smart');
    b!.session.intercept('autoplay', 0, 0);
    await eventually('a set again', () => a!.s.calls.includes('shuffle true smart') && a!.s.calls.includes('autoplay false'));
    a!.session.stop(); b!.session.stop();
  });

  it('plays what is started here on the device playing', async () => {
    const [a, b] = await devices(['a', 'Phone'], ['b', 'Chrome']);
    play(a!, track('x'));
    await eventually('b controls a', () => b!.view?.activeId === 'a');
    b!.session.playOn('a', [track('p'), track('q'), track('r')], 1);
    expect(b!.view!.devices[0]!.state?.track?.id[0]).toBe('q');
    await eventually('a plays q', () => a!.s.track?.id[0] === 'q' && a!.s.queue.map((t) => t.id[0]).join('') === 'r');
    expect(b!.s.track).toBeNull();
    b!.session.playNextOn('a', [track('n')]);
    await eventually('n next on a', () => a!.s.queue[0]?.id[0] === 'n');
    a!.session.stop(); b!.session.stop();
  });

  it('changes the Up Next of another device', async () => {
    const [a, b] = await devices(['a', 'Phone'], ['b', 'Chrome']);
    a!.s.queue = [track('p'), track('q'), track('r')];
    play(a!, track('x'));
    await eventually('b sees the queue', () => b!.view?.devices[0]?.state?.queue?.length === 3);
    b!.session.removeOn('a', 0, track('p'));
    await eventually('p gone', () => a!.s.queue.map((t) => t.id[0]).join('') === 'qr');
    // Taken out on b at once too: r is entry 1 there.
    await eventually('b sees qr', () => b!.view?.devices[0]?.state?.queue?.map((t) => t.id[0]).join('') === 'qr');
    b!.session.moveOn('a', 1, 0, track('r'));
    expect(b!.view!.devices[0]!.state?.queue?.map((t) => t.id[0]).join('')).toBe('rq');
    await eventually('r first on a', () => a!.s.queue.map((t) => t.id[0]).join('') === 'rq');
    b!.session.jumpOn('a', 0, track('r'));
    await eventually('r plays', () => a!.s.track?.id[0] === 'r');
    a!.session.stop(); b!.session.stop();
  });

  it('reorders the Up Next of another device with `move`, shown at once', async () => {
    const [a, b] = await devices(['a', 'Phone'], ['b', 'Chrome']);
    a!.s.queue = [track('p'), track('q'), track('r')];
    play(a!, track('x'));
    await eventually('b sees the queue', () => b!.view?.devices[0]?.state?.queue?.length === 3);
    const sent = vi.spyOn(b!.session as unknown as { send: (m: ConnectMsg) => void }, 'send');
    const refused = vi.fn();
    b!.session.moveOn('a', 0, 2, track('p'), refused);
    // Shown in its new place before the phone answers.
    expect(b!.view!.devices[0]!.state!.queue!.map((t) => t.id[0]).join('')).toBe('qrp');
    // The command as the phone reads it: from in `pos` (left out when 0, as for every command), to in `value`.
    const command = sent.mock.calls.map(([m]) => m).find((m) => m.type === 'command');
    expect(command).toMatchObject({ type: 'command', to: 'a', action: 'move', value: 2, track: track('p') });
    expect(decode(encode(command!))).toEqual(command);
    await eventually('moved there', () => a!.s.queue.map((t) => t.id[0]).join('') === 'qrp');
    expect(a!.s.calls).toContain('move 0 2');
    await eventually('answered', () => b!.view!.pending.length === 0);
    expect(refused).not.toHaveBeenCalled();
    a!.session.stop(); b!.session.stop();
  });

  it('puts the order back, and says so, when the other device can\'t reorder (an older app)', async () => {
    const [a, b] = await devices(['a', 'Phone', true, false], ['b', 'Chrome']);
    a!.s.queue = [track('p'), track('q'), track('r')];
    play(a!, track('x'));
    await eventually('b sees the queue', () => b!.view?.devices[0]?.state?.queue?.length === 3);
    const refused = vi.fn();
    b!.session.moveOn('a', 2, 0, track('r'), refused);
    expect(b!.view!.devices[0]!.state!.queue!.map((t) => t.id[0]).join('')).toBe('rpq');
    await eventually('refused', () => refused.mock.calls.length === 1);
    expect(b!.view!.devices[0]!.state!.queue!.map((t) => t.id[0]).join('')).toBe('pqr');
    expect(a!.s.queue.map((t) => t.id[0]).join('')).toBe('pqr');
    a!.session.stop(); b!.session.stop();
  });

  it('tells a device that missed a merge where the others went', async () => {
    const transport = bus();
    const old = await ConnectGroup.generate();
    const merged = await ConnectGroup.generate();
    const make = (id: string, g: ConnectGroup, former: ConnectGroup[] = []) => {
      const { player } = fakePlayer();
      const d = { movedTo: [] as string[], session: null as unknown as ConnectSession };
      d.session = new ConnectSession(g, id, id, 'web', player, () => {}, () => {}, fast, transport, undefined, (secret) => d.movedTo.push(secret), former);
      d.session.start();
      return d;
    };
    // a moved from old to merged while c was off; c comes back still in old.
    const a = make('a', merged, [old]);
    const c = make('c', old);
    // Nothing goes to the old group before another device of the new one is heard (it may know the old one
    // was left because its secret got out).
    await new Promise((r) => setTimeout(r, 400));
    expect(c.movedTo).toEqual([]);
    const b = make('b', merged);
    await eventually('c is told', () => c.movedTo.length === 1 && c.movedTo[0] === merged.encoded);
    await new Promise((r) => setTimeout(r, 200));
    expect(b.movedTo).toEqual([]);
    a.session.stop(); b.session.stop(); c.session.stop();
  });

  it('never tells a group left because its secret got out where the others went', async () => {
    const transport = bus();
    const old = await ConnectGroup.generate();
    const merged = await ConnectGroup.generate();
    const make = (id: string, g: ConnectGroup, former: ConnectGroup[] = [], left: string[] = [], bring = false) => {
      const { player } = fakePlayer();
      const d = { movedTo: [] as string[], left: [...left], session: null as unknown as ConnectSession };
      d.session = new ConnectSession(g, id, id, 'web', player, () => {}, () => {}, fast, transport, undefined, (secret) => d.movedTo.push(secret), former);
      d.session.left = () => d.left;
      d.session.heardLeft = (tags) => { for (const t of tags) if (!d.left.includes(t)) d.left.push(t); };
      d.session.bring = bring;
      d.session.start();
      return d;
    };
    // b knows old was left; c is still in it; a is added again by a link, from old, and means to bring it along.
    const b = make('b', merged, [], [old.tag]);
    const c = make('c', old);
    const a = make('a', merged, [old], [], true);
    await eventually('a hears that old was left', () => a.left.includes(old.tag));
    await new Promise((r) => setTimeout(r, 800));
    expect(c.movedTo).toEqual([]);
    a.session.stop(); b.session.stop(); c.session.stop();
  });

  it('an older device heard first doesn\'t let the old group be told before one that knows', async () => {
    const old = await ConnectGroup.generate();
    const fresh = await ConnectGroup.generate();
    // The device that knows old was left answers 3 s late (a slow relay, a phone put away after letting d in).
    const transport = bus(0, { group: fresh, rule: (m) => (m.type === 'presence' && m.from === 'a' ? [3_000] : [0]) });
    const make = (id: string, g: ConnectGroup, former: ConnectGroup[] = [], left: string[] = [], bring = false, older = false) => {
      const { player } = fakePlayer();
      const d = { movedTo: [] as string[], left: [...left], session: null as unknown as ConnectSession };
      d.session = new ConnectSession(g, id, id, 'web', player, () => {}, () => {}, fast, transport, undefined, (secret) => d.movedTo.push(secret), former);
      d.session.left = () => d.left;
      d.session.heardLeft = (tags) => { for (const t of tags) if (!d.left.includes(t)) d.left.push(t); };
      d.session.bring = bring;
      if (older) {
        // A device from before: its presence says nothing of doors or left groups.
        const s = d.session as unknown as { send: (m: Record<string, unknown>, g?: unknown) => void };
        const send = s.send.bind(d.session);
        s.send = (m, g) => { if (m.type === 'presence') { const { doors: _d, left: _l, ...rest } = m; send(rest, g); } else send(m, g); };
      }
      d.session.start();
      return d;
    };
    const a = make('a', fresh, [], [old.tag]);
    const o = make('o', fresh, [], [], false, true);
    await new Promise((r) => setTimeout(r, 300));
    const x = make('x', old);
    const d = make('d', fresh, [old], [], true);
    await new Promise((r) => setTimeout(r, 6_000));
    expect(d.left).toContain(old.tag);
    expect(x.movedTo).toEqual([]);
    a.session.stop(); o.session.stop(); x.session.stop(); d.session.stop();
  }, 10_000);

  it('brings a paired device\'s old group along once it hears the new one', async () => {
    const transport = bus();
    const old = await ConnectGroup.generate();
    const merged = await ConnectGroup.generate();
    const make = (id: string, g: ConnectGroup, former: ConnectGroup[] = [], bring = false) => {
      const { player } = fakePlayer();
      const d = { movedTo: [] as string[], session: null as unknown as ConnectSession };
      d.session = new ConnectSession(g, id, id, 'web', player, () => {}, () => {}, fast, transport, undefined, (secret) => d.movedTo.push(secret), former);
      d.session.bring = bring;
      d.session.start();
      return d;
    };
    const c = make('c', old);
    const a = make('a', merged, [old], true);
    await new Promise((r) => setTimeout(r, 300));
    expect(c.movedTo).toEqual([]);
    const b = make('b', merged);
    await eventually('c follows', () => c.movedTo[0] === merged.encoded);
    a.session.stop(); b.session.stop(); c.session.stop();
  });

  it('hears a restarted device again', async () => {
    const [a, b] = await devices(['a', 'Phone'], ['b', 'Chrome']);
    // b has said a lot before it goes, more than a new b could catch up with by counting from 0.
    (b!.session as unknown as { seq: number }).seq = 1e9;
    b!.session.rename('Chrome');
    await eventually('see each other', () => a!.view?.devices.length === 1);
    await new Promise((r) => setTimeout(r, 300));
    b!.session.stop();
    await eventually('a forgets b', () => a!.view!.devices.length === 0);
    await new Promise((r) => setTimeout(r, 20));
    const again = new ConnectSession(b!.session.group, 'b', 'Chrome', 'web', fakePlayer(true).player, () => {}, () => {}, fast, (b!.session as unknown as { transport: never }).transport);
    again.start();
    await eventually('a sees the new b', () => a!.view!.devices.length === 1);
    a!.session.stop(); again.stop();
  });

  it('takes the others along when a device joins another group', async () => {
    const [a, b] = await devices(['a', 'Phone'], ['b', 'Chrome']);
    await eventually('see each other', () => a!.view?.devices.length === 1 && b!.view?.devices.length === 1);
    b!.session.stop('the-new-secret');
    await eventually('a follows b', () => a!.movedTo.join() === 'the-new-secret' && a!.view!.devices.length === 0);
    a!.session.stop();
  });

  it('names a device that does not answer, and forgets it', async () => {
    const [a, b] = await devices(['a', 'Phone'], ['b', 'Chrome']);
    play(a!, track('x'));
    await eventually('b controls a', () => b!.view?.activeId === 'a');
    // a stops hearing anything, without saying goodbye.
    (a!.session as unknown as { pool: { close(): void } }).pool.close();
    b!.session.intercept('next');
    await eventually('notice', () => b!.notices.includes("Phone isn't answering"));
    a!.session.stop(); b!.session.stop();
  });

  it('moves playback with its queue and position, and back', async () => {
    const [a, b, c] = await devices(['a', 'Phone'], ['b', 'Chrome'], ['c', 'Laptop']);
    await eventually('all here', () => c!.view?.devices.length === 2);
    a!.s.queue = [track('y')];
    play(a!, track('x'), 60_000);
    await eventually('c sees a', () => c!.view?.activeId === 'a');
    a!.session.transferTo('b');
    await eventually('b plays', () => b!.s.playing && b!.s.track?.id === track('x').id);
    expect(b!.s.queue).toEqual([track('y')]);
    expect(b!.s.pos).toBeGreaterThanOrEqual(60_000);
    await eventually('a stops', () => !a!.s.playing);
    await eventually('c sees b', () => c!.view?.activeId === 'b');
    c!.session.transferTo('c');
    await eventually('c plays, b stops', () => c!.s.playing && !b!.s.playing);
    [a, b, c].forEach((d) => d!.session.stop());
  });

  it('keeps the music where it is when the target tab cannot start sound yet', async () => {
    const [a, b] = await devices(['a', 'Phone'], ['b', 'Chrome']);
    b!.s.needsTap = true;
    play(a!, track('x'));
    await eventually('b sees a', () => b!.view?.activeId === 'a' && a!.view?.devices.length === 1);
    a!.session.transferTo('b');
    await eventually('a told why', () => a!.notices.includes('Click in Chrome first, then try again'));
    expect(a!.s.playing).toBe(true);
    expect(b!.s.calls).not.toContain('load 1');
    a!.session.stop(); b!.session.stop();
  });

  it('leaves playback where it was when the target cannot play it', async () => {
    const [a, b] = await devices(['a', 'Phone'], ['b', 'Chrome', false]);
    await eventually('here', () => a!.view?.devices.length === 1);
    play(a!, track('x'));
    a!.session.transferTo('b');
    await eventually('told', () => a!.notices.includes("Can't play this on Chrome"));
    expect(a!.s.playing).toBe(true);
    a!.session.stop(); b!.session.stop();
  });

  it('quiets the other device when something starts here', async () => {
    const [a, b] = await devices(['a', 'Phone'], ['b', 'Chrome']);
    play(a!, track('x'));
    await eventually('b sees a playing', () => b!.view?.devices[0]?.state?.playing === true);
    play(b!, track('z'));
    await eventually('a paused', () => !a!.s.playing);
    await eventually('both show b', () => a!.view?.activeId === 'b' && b!.view?.activeId === 'b');
    a!.session.stop(); b!.session.stop();
  });

  it('passes on settings offered to it, once, and answers them', async () => {
    const group = await ConnectGroup.generate();
    const transport = bus();
    const heard: ConnectMsg[] = [];
    const listener = transport({ kinds: [], '#t': [], since: 0 }, (e) => void group.open(e.content).then((p) => p && heard.push(decode(p)!)), () => {});
    listener.start();
    const { player } = fakePlayer();
    let view: ConnectView | null = null;
    const b = new ConnectSession(group, 'b', 'Chrome', 'web', player, (v) => { view = v; }, () => {}, fast, transport);
    b.start();
    await eventually('connected', () => (view?.relays ?? 0) > 0);
    const offers: [string, string][] = [];
    const offer = (seq: number, to = 'b', settings: object = { theme: {} }, name?: string): ConnectMsg => ({ type: 'settings', from: 'a', seq, at: 0, to, id: `s${seq}`, settings, ...(name ? { name } : {}) });
    // No one here to ask: answered at once.
    b.handle(offer(1, 'b', { theme: {} }, 'Pixel 8'));
    b.handle(offer(1, 'b', { theme: {} }, 'Pixel 8'));
    b.handle(offer(2, 'c'));
    b.onSettings = (m, name) => offers.push([m.id, name]);
    b.handle(offer(3, 'b', { theme: {} }, '  Pixel 8  '));
    b.handle(offer(3, 'b', { theme: {} }, 'Pixel 8'));
    b.handle(offer(4));
    // Not a settings document.
    b.handle(offer(5, 'b', [] as unknown as object));
    expect(offers).toEqual([['s3', 'Pixel 8'], ['s4', '']]);
    b.answer('a', 's3', true);
    b.answer('a', 's4', false, 'declined');
    const acks = () => heard.flatMap((m) => (m.type === 'ack' ? [[m.to, m.id, m.ok, m.reason]] : []));
    await eventually('answered', () => acks().length === 4);
    expect(acks()).toEqual(expect.arrayContaining([['a', 's1', false, 'unsupported'], ['a', 's5', false, 'unsupported'], ['a', 's3', true, undefined], ['a', 's4', false, 'declined']]));
    b.stop();
    listener.close();
  });

  it('ignores old and own messages', async () => {
    const [a] = await devices(['a', 'Phone']);
    a!.session.handle({ type: 'presence', from: 'b', seq: 5, at: 0, name: 'New', form: 'web' });
    a!.session.handle({ type: 'presence', from: 'b', seq: 4, at: 0, name: 'Old', form: 'web' });
    a!.session.handle({ type: 'presence', from: 'a', seq: 9, at: 0, name: 'Me', form: 'web' });
    expect(a!.view?.devices.map((d) => d.name)).toEqual(['New']);
    a!.session.stop();
  });
});

// ---- Handovers over relays that delay, reorder, duplicate and drop ---------------------------

const wait = (ms: number) => new Promise((r) => setTimeout(r, ms));

/** Devices on one chaotic bus; each with its clock [skew] ms off. Set [chaos.rule] to change how the relays behave. */
async function chaotic(...specs: { id: string; name: string; skew?: number }[]) {
  const group = await ConnectGroup.generate();
  const chaos: { group: ConnectGroup; rule: Rule } = { group, rule: () => [0] };
  const transport = bus(0, chaos);
  const make = (id: string, name: string, skew = 0, took = 0, player = fakePlayer()) => {
    const d = { id, s: player.s, player, view: null as ConnectView | null, notices: [] as string[], clock: () => Date.now() + skew, session: null as unknown as ConnectSession };
    d.session = new ConnectSession(group, id, name, 'web', player.player, (v) => { d.view = v; }, (t, n) => d.notices.push(t.replace('{0}', n)), fast, transport, d.clock, () => {}, [], took);
    d.session.start();
    return d;
  };
  const devs = specs.map((s) => make(s.id, s.name, s.skew));
  await eventually('all here', () => devs.every((d) => d.view?.devices.length === devs.length - 1));
  type Dev = (typeof devs)[number];
  /** Connect starting over on [d] (a group joined, the switch flipped), its player left as it is. */
  const restart = (d: Dev): Dev => {
    const took = d.session.tookAt;
    d.session.stop();
    return make(d.id, d.id, 0, took, d.player);
  };
  return { devs, chaos, restart, stop: () => devs.forEach((d) => d.session.stop()) };
}

describe('handovers over real-world relays', () => {
  const x = track('x');
  const y = track('y');

  it('takes an answer overtaken by a later report', async () => {
    const { devs: [a, b], chaos, stop } = await chaotic({ id: 'a', name: 'Phone' }, { id: 'b', name: 'Chrome' });
    play(a!, x, 60_000);
    await eventually('b sees a', () => b!.view?.activeId === 'a');
    // b's answer to the handover takes a slow relay; what b says after it gets there first.
    chaos.rule = (m) => (m.type === 'ack' ? [150] : [0]);
    a!.session.transferTo('b');
    await eventually('b plays, a stops', () => b!.s.playing && !a!.s.playing);
    await wait(fast.transferMs + 200);
    expect(a!.notices).toEqual([]);
    stop();
  });

  it('does not take a repeated or late handover again', async () => {
    const [b] = await devices(['b', 'Chrome']);
    const now = Date.now();
    const t = { type: 'transfer' as const, from: 'a', seq: 10, at: now, to: 'b', id: 't1', queue: [x], pos: 1_000 };
    b!.session.handle(t);
    b!.session.handle(t); // a second relay's copy
    b!.session.handle({ type: 'command', from: 'a', seq: 12, at: now, to: 'b', id: 'c1', action: 'pause' });
    // An older handover, held up on its way, arriving after the pause that followed it.
    b!.session.handle({ type: 'transfer', from: 'a', seq: 11, at: now, to: 'b', id: 't0', queue: [y], pos: 5_000 });
    expect(b!.s.calls.filter((c) => c.startsWith('load'))).toHaveLength(1);
    expect(b!.s.track?.id).toBe(x.id);
    expect(b!.s.playing).toBe(false);
    b!.session.stop();
  });

  it('starts a handover where it was, whatever the clocks say', async () => {
    // The browser's clock runs 20 s ahead of the phone's.
    const { devs: [a, b], stop } = await chaotic({ id: 'a', name: 'Phone' }, { id: 'b', name: 'Chrome', skew: 20_000 });
    play(a!, x, 60_000);
    await eventually('b sees a', () => b!.view?.activeId === 'a');
    a!.session.transferTo('b');
    await eventually('b plays', () => b!.s.playing && b!.s.track?.id === x.id);
    expect(b!.s.pos).toBeGreaterThanOrEqual(60_000);
    expect(b!.s.pos).toBeLessThanOrEqual(61_000);
    stop();
  });

  it("learns the other device's clock over the relays", async () => {
    const { devs: [a, b], chaos, stop } = await chaotic({ id: 'a', name: 'Phone' }, { id: 'b', name: 'Chrome', skew: 20_000 });
    // Every message takes 100 ms to arrive.
    chaos.rule = () => [100];
    await eventually("b knows a's clock", () => b!.session.clockOffset('a') !== null);
    const offset = b!.session.clockOffset('a')!;
    expect(offset).toBeGreaterThanOrEqual(-20_100);
    expect(offset).toBeLessThanOrEqual(-19_900);
    play(a!, x, 60_000);
    await eventually('b sees a', () => b!.view?.activeId === 'a');
    a!.session.transferTo('b');
    await eventually('b plays', () => b!.s.playing && b!.s.track?.id === x.id);
    // Started on from where a was when it said so, the relay's 100 ms included.
    expect(b!.s.pos).toBeGreaterThanOrEqual(60_030);
    expect(b!.s.pos).toBeLessThanOrEqual(60_300);
    stop();
  });

  it('keeps the place of paused music handed over', async () => {
    const { devs: [a, b], stop } = await chaotic({ id: 'a', name: 'Phone' }, { id: 'b', name: 'Chrome', skew: 5_000 });
    play(a!, x, 30_000);
    await eventually('b sees a', () => b!.view?.activeId === 'a');
    a!.s.playing = false;
    a!.session.localChanged();
    await wait(50);
    a!.session.transferTo('b');
    await eventually('b has it', () => b!.s.track?.id === x.id);
    expect(b!.s.pos).toBe(30_000);
    expect(b!.s.playing).toBe(false);
    stop();
  });

  it("judges who took the music last on each device's own clock", async () => {
    // The phone's clock runs a minute ahead.
    const { devs: [a, b], stop } = await chaotic({ id: 'a', name: 'Phone', skew: 60_000 }, { id: 'b', name: 'Chrome' });
    play(a!, x);
    await eventually('b sees a', () => b!.view?.activeId === 'a');
    a!.s.playing = false;
    a!.session.localChanged();
    await wait(50);
    b!.session.transferTo('b');
    await eventually('b has it', () => b!.s.track?.id === x.id);
    await eventually('both show b', () => a!.view?.activeId === 'b' && b!.view?.activeId === 'b');
    stop();
  });

  it('keeps a device stalled to load as the one playing', async () => {
    const { devs: [a, b], stop } = await chaotic({ id: 'a', name: 'Phone' }, { id: 'b', name: 'Chrome' });
    play(a!, x);
    await eventually('b sees a', () => b!.view?.activeId === 'a');
    await wait(30);
    // b has a song of its own loaded, paused; then a stalls to load.
    b!.s.track = y;
    b!.session.localChanged();
    a!.s.stalled = true;
    a!.session.localChanged();
    await wait(200);
    expect(a!.view?.activeId).toBe('a');
    expect(b!.view?.activeId).toBe('a');
    expect(meant(b!.view!.devices[0]!.state)).toBe(true);
    expect(b!.view!.devices[0]!.state?.playing).toBe(false);
    stop();
  });

  it('does not take the music back when a paused device starts Connect again', async () => {
    const { devs: [a, b], restart, stop } = await chaotic({ id: 'a', name: 'Phone' }, { id: 'b', name: 'Chrome' });
    a!.s.track = x;
    a!.session.localChanged();
    await wait(30);
    play(b!, y);
    await eventually('a shows b', () => a!.view?.activeId === 'b');
    b!.s.playing = false;
    b!.session.localChanged();
    await wait(50);
    const again = restart(a!);
    await wait(300);
    await eventually('they meet again', () => again.view?.devices.length === 1 && b!.view?.devices.length === 1);
    expect(b!.view?.activeId).toBe('b');
    expect(again.view?.activeId).toBe('b');
    again.session.stop();
    stop();
  });

  it("hears a paused device again when a restart's hello overtakes its goodbye", async () => {
    const { devs: [a, b], chaos, restart, stop } = await chaotic({ id: 'a', name: 'Phone' }, { id: 'b', name: 'Chrome' });
    play(b!, y);
    await eventually('a shows b', () => a!.view?.activeId === 'b');
    b!.s.playing = false;
    b!.session.localChanged();
    await wait(50);
    // a's goodbye takes a slow relay: its new hello gets to b first, so b still knows a.
    chaos.rule = (m) => (m.type === 'leave' ? [200] : [0]);
    const again = restart(a!);
    // b is paused, so it says its state again only when told someone new is listening.
    await eventually("a hears b's state again", () => again.view?.activeId === 'b');
    again.session.stop();
    stop();
  });

  it('leaves one device playing when the answer and the pause are lost', async () => {
    const { devs: [a, b], chaos, stop } = await chaotic({ id: 'a', name: 'Phone' }, { id: 'b', name: 'Chrome' });
    play(a!, x);
    await eventually('b sees a', () => b!.view?.activeId === 'a');
    // Nothing b sends to a in particular gets through: only what b says it plays.
    chaos.rule = (m) => (m.from === 'b' && (m.type === 'ack' || m.type === 'command') ? [] : [0]);
    a!.session.transferTo('b');
    await eventually('b plays', () => b!.s.playing);
    await eventually('a stops', () => !a!.s.playing);
    await eventually('both show b', () => a!.view?.activeId === 'b' && b!.view?.activeId === 'b');
    await wait(fast.transferMs + 100);
    expect(a!.notices.filter((n) => n.startsWith("Can't play"))).toEqual([]);
    stop();
  });

  it('leaves one device playing over a relay that duplicates and reorders', async () => {
    const { devs: [a, b], chaos, stop } = await chaotic({ id: 'a', name: 'Phone' }, { id: 'b', name: 'Chrome' });
    play(a!, x, 60_000);
    await eventually('b sees a', () => b!.view?.activeId === 'a');
    // Every message twice, the second copy late; answers, commands and handovers slower than reports.
    chaos.rule = (m) => (m.type === 'ack' || m.type === 'command' || m.type === 'transfer' ? [60, 250] : [0, 200]);
    a!.session.transferTo('b');
    await eventually('b plays, a stops', () => b!.s.playing && !a!.s.playing);
    await wait(600);
    expect(b!.s.playing).toBe(true);
    expect(a!.s.playing).toBe(false);
    expect(b!.s.calls.filter((c) => c.startsWith('load'))).toHaveLength(1);
    expect(a!.s.calls).not.toContain('play');
    expect(a!.view?.activeId).toBe('b');
    expect(b!.view?.activeId).toBe('b');
    stop();
  });

  it('keeps a seek on screen over a report from before it landed', async () => {
    const { devs: [a, b], stop } = await chaotic({ id: 'a', name: 'Phone' }, { id: 'b', name: 'Chrome' });
    play(a!, x, 10_000);
    await eventually('b controls a', () => b!.view?.activeId === 'a');
    b!.session.intercept('seek', 42_000);
    // a's report, sent before the seek reached it.
    b!.session.handle({ type: 'state', from: 'a', seq: Number.MAX_SAFE_INTEGER - 1, at: Date.now(), track: x, playing: true, pos: 10_000 });
    const shown = positionAt(b!.view!.devices[0]!, Date.now());
    expect(shown).toBeGreaterThanOrEqual(42_000);
    expect(shown).toBeLessThanOrEqual(43_000);
    await eventually('a seeked', () => a!.s.calls.includes('seek 42000'));
    stop();
  });

  it('shows the next song from its start at once', async () => {
    const { devs: [a, b], stop } = await chaotic({ id: 'a', name: 'Phone' }, { id: 'b', name: 'Chrome' });
    a!.s.queue = [y];
    play(a!, x, 100_000);
    await eventually('b controls a', () => b!.view?.activeId === 'a' && b!.view.devices[0]!.state?.track?.id === x.id);
    b!.session.intercept('next');
    const shown = () => { const d = b!.view!.devices[0]!; return { id: d.state?.track?.id, at: positionAt(d, Date.now()) }; };
    expect(shown().id).toBe(y.id);
    expect(shown().at).toBeLessThan(1_000);
    // a's report from before the skip landed: neither the old song nor its place come back.
    b!.session.handle({ type: 'state', from: 'a', seq: Number.MAX_SAFE_INTEGER - 1, at: Date.now(), track: x, playing: true, pos: 100_000, queue: [y] });
    expect(shown().id).toBe(y.id);
    expect(shown().at).toBeLessThan(1_000);
    await eventually('a skipped', () => a!.s.track?.id === y.id);
    stop();
  });
});

describe('the group kept in the YouTube account', () => {
  it('finds its playlist and reads the account invite back, never the secret', async () => {
    const { description, pick, keptIn } = await import('./accountSync');
    const { ConnectInvite } = await import('./invite');
    const g = await ConnectGroup.generate();
    const text = await description(g);
    expect(text).not.toContain(g.encoded);
    expect(keptIn(JSON.stringify({ header: { description: { runs: [{ text }] } } }))).toEqual({ invite: (await ConnectInvite.forAccount(g)).bare, epoch: 0, left: [], group: g.tag });
    // A secret kept from before invites is still read.
    expect(keptIn(`opentune-connect:v1:${g.encoded}`)).toEqual({ secret: g.encoded });
    expect(keptIn('{"header":{"description":"just a playlist"}}')).toBeNull();
    const item = (title: string, id: string) => ({ musicTwoRowItemRenderer: { title: { runs: [{ text: title, navigationEndpoint: { browseEndpoint: { browseId: id } } }] } } });
    expect(pick({ contents: [item('OpenTune Connect fans', 'VLPL9'), item('OpenTune Connect', 'VLPL123')] })).toBe('VLPL123');
    expect(pick({ contents: [item('Liked Music', 'VLLM')] })).toBeNull();
  });

  it('also finds the playlist a phone app made after the rename to NepTune', async () => {
    const { pick, TITLE } = await import('./accountSync');
    const item = (title: string, id: string) => ({ musicTwoRowItemRenderer: { title: { runs: [{ text: title, navigationEndpoint: { browseEndpoint: { browseId: id } } }] } } });
    expect(pick({ contents: [item('NepTune Connect', 'VLPL456')] })).toBe('VLPL456');
    // The web player still makes it under the name released phone apps look for.
    expect(TITLE).toBe('OpenTune Connect');
  });
});

describe('the state, kept light', () => {
  it('leaves an unchanged queue out for devices that take that, and sends a change whole', async () => {
    const { devs: [a, b], chaos, stop } = await chaotic({ id: 'a', name: 'Phone' }, { id: 'b', name: 'Chrome' });
    const sent: Extract<ConnectMsg, { type: 'state' }>[] = [];
    chaos.rule = (m) => { if (m.type === 'state' && m.from === 'a') sent.push(m); return [0]; };
    a!.s.queue = [track('y'), track('z')];
    play(a!, track('x'));
    await eventually('a state without its queue', () => sent.some((m) => m.kept));
    expect(sent.find((m) => m.kept)!.queue ?? []).toEqual([]);
    await wait(300);
    expect(b!.view!.devices[0]!.state?.queue?.map((t) => t.id)).toEqual([track('y').id, track('z').id]);
    a!.s.queue = [...a!.s.queue, track('w')];
    a!.session.localChanged();
    await eventually('the new queue reaches b', () => b!.view!.devices[0]!.state?.queue?.length === 3);
    stop();
  });

  it('gives a device restarted without a goodbye the queue at once', async () => {
    const { devs: [a, b], chaos, restart, stop } = await chaotic({ id: 'a', name: 'Phone' }, { id: 'b', name: 'Chrome' });
    a!.s.queue = [track('y'), track('z')];
    play(a!, track('x'));
    await eventually('b sees the queue', () => b!.view!.devices[0]?.state?.queue?.length === 2);
    // b's tab crashes: no goodbye, so a still knows it and sends no state whole.
    chaos.rule = (m) => (m.type === 'leave' && m.from === 'b' ? [] : [0]);
    const again = restart(b!);
    await eventually('the new b shows the queue', () => again.view?.devices[0]?.state?.queue?.map((t) => t.id).join() === [track('y').id, track('z').id].join(), 1_500);
    again.session.stop();
    stop();
  });

  it('says nothing every few seconds while alone', async () => {
    const group = await ConnectGroup.generate();
    const sent: ConnectMsg[] = [];
    const chaos = { group, rule: (m: ConnectMsg) => { if (m.type === 'state') sent.push(m); return [0]; } };
    const { s, player } = fakePlayer();
    const session = new ConnectSession(group, 'a', 'Phone', 'web', player, () => {}, () => {}, fast, bus(0, chaos));
    session.start();
    await wait(50);
    s.queue = [track('y')];
    play({ s, session }, track('x'));
    await wait(fast.stateMs * 8);
    expect(sent.length).toBeLessThanOrEqual(1);
    session.stop();
  });
});

describe('where a state goes, as ConnectSession.route', () => {
  const r = Array.from({ length: 8 }, (_, i) => `wss://r${i + 1}`);
  it('goes to two relays each device hears on, the ones that suit them all', () => {
    expect(route(r, [r, r])).toEqual(r.slice(0, 2));
    expect(route(r, [[r[2]!, r[3]!, r[5]!], [r[0]!, r[2]!, r[3]!]])).toEqual([r[2], r[3]]);
    expect(route(r, [[r[5]!, r[6]!, r[2]!], [r[6]!, r[5]!, r[2]!]])).toEqual([r[2], r[5]]);
  });
  it('gives four devices with no two relays in common two each', () => {
    expect(route(r, [[r[0]!, r[1]!], [r[2]!, r[3]!], [r[4]!, r[5]!], [r[6]!, r[7]!]])).toEqual(r);
    const shared = [0, 1, 2, 3].map((i) => [r[7]!, r[i]!]);
    const picked = route(r, shared)!;
    expect(picked).toContain(r[7]);
    for (const h of shared) expect(picked.filter((x) => h.includes(x)).length).toBe(2);
    expect(picked.length).toBe(5);
  });
  it('goes everywhere for a device that can’t be reached or hasn’t said', () => {
    expect(route(r.slice(0, 4), [r, [r[6]!, r[7]!]])).toBeNull();
    expect(route(r, [r, null])).toBeNull();
    expect(route([], [r])).toBeNull();
    expect(route([r[0]!, r[5]!], [[r[5]!, r[6]!], r])).toEqual([r[0], r[5]]);
  });
  it('goes to a few relays only without the queue, and a relay lost is told at once', async () => {
    const group = await ConnectGroup.generate();
    const listeners = new Set<(e: NostrEvent) => void>();
    const relaysOf: Record<string, string[]> = { a: r, b: [r[3]!, r[4]!, r[5]!] };
    const sent: { from: string; m: ConnectMsg; to: string[] | null }[] = [];
    const note = (from: string, e: NostrEvent, to: string[] | null) => void group.open(e.content).then((p) => { const m = p ? decode(p) : null; if (m) sent.push({ from, m, to }); });
    const linked = (id: string): TransportFactory => (_f, onEvent, onConnected) => ({
      start: () => { listeners.add(onEvent); setTimeout(() => onConnected(1), 0); },
      publish: (e) => { note(id, e, null); listeners.forEach((l) => setTimeout(() => l(e), 2)); return true; },
      publishTo: (e, to) => { note(id, e, to); listeners.forEach((l) => setTimeout(() => l(e), 2)); return true; },
      hearing: () => relaysOf[id]!,
      reachable: () => relaysOf[id]!,
      close: () => listeners.delete(onEvent),
    });
    const timings = { ...fast, presenceMs: 60_000, goneMs: 180_000, hearsMs: 50 };
    const pa = fakePlayer(); const pb = fakePlayer();
    let va: ConnectView | null = null; let vb: ConnectView | null = null;
    const a = new ConnectSession(group, 'a', 'Phone', 'web', pa.player, (v) => { va = v; }, () => {}, timings, linked('a'));
    const b = new ConnectSession(group, 'b', 'Chrome', 'web', pb.player, (v) => { vb = v; }, () => {}, timings, linked('b'));
    a.start(); b.start();
    await eventually('connected', () => (va as ConnectView | null)?.devices.length === 1 && (vb as ConnectView | null)?.devices.length === 1);
    play({ s: pa.s, session: a }, track('x'));
    await eventually('routed states', () => sent.filter((s) => s.from === 'a' && s.m.type === 'state' && s.to).length >= 2);
    const states = sent.filter((s) => s.from === 'a' && s.m.type === 'state');
    expect(states.filter((s) => s.to).at(-1)!.to).toEqual([r[3], r[4]]);
    for (const s of states.filter((x) => x.to)) expect(!!(s.m as { kept?: boolean }).kept).toBe(true);
    // A pause is a change: everywhere, as a paused device says nothing after it.
    const before = sent.length;
    pa.s.playing = false;
    a.localChanged();
    await eventually('the pause went out', () => sent.slice(before).some((s) => s.from === 'a' && s.m.type === 'state' && !s.m.playing));
    const pause = sent.slice(before).find((s) => s.from === 'a' && s.m.type === 'state' && !s.m.playing)!;
    expect(pause.to).toBeNull();
    pa.s.playing = true;
    a.localChanged();
    const presences = () => sent.filter((s) => s.from === 'b' && s.m.type === 'presence').length;
    await wait(300);
    const n = presences();
    relaysOf.b = [r[3]!, r[4]!, r[5]!, r[6]!];
    await wait(400);
    expect(presences()).toBe(n);
    relaysOf.b = [r[3]!, r[6]!];
    await eventually('b says where it hears now', () => presences() > n);
    a.stop(); b.stop();
  });
  it('says it is still here on a few relays, and on all of them now and then', async () => {
    const group = await ConnectGroup.generate();
    const sent: (string[] | null)[] = [];
    const alone: TransportFactory = (_f, _onEvent, onConnected) => ({
      start: () => void setTimeout(() => onConnected(1), 0),
      publish: () => { sent.push(null); return true; },
      publishTo: (_e, to) => { sent.push(to); return true; },
      hearing: () => r, reachable: () => r, close: () => {},
    });
    const session = new ConnectSession(group, 'a', 'Phone', 'web', fakePlayer().player, () => {}, () => {}, { ...fast, presenceMs: 30, goneMs: 180_000 }, alone);
    session.start();
    await eventually('routine presences', () => sent.filter((t) => t).length >= 6);
    session.stop();
    expect(sent[0]).toBeNull();
    for (const to of sent.filter((t) => t)) expect(to).toEqual(r.slice(0, 3));
    expect(sent.slice(sent.findIndex((t) => t))).toContain(null);
  });
  it('takes a new inbox for a new device, so a paused one is heard after a restart without a goodbye', async () => {
    const group = await ConnectGroup.generate();
    const listeners = new Map<(e: NostrEvent) => void, string[]>();
    const quiet = new Set<string>();
    const tagsOf = (e: NostrEvent) => e.tags.filter((t) => t[0] === 't').map((t) => t[1]!);
    const linked = (id: string): TransportFactory => (filter, onEvent, onConnected) => ({
      start: () => { listeners.set(onEvent, (filter['#t'] as string[]) ?? []); setTimeout(() => onConnected(1), 0); },
      publish: (e: NostrEvent) => {
        if (!quiet.has(id)) listeners.forEach((tags, l) => { if (tagsOf(e).some((t) => tags.includes(t))) setTimeout(() => l(e), 2); });
        return true;
      },
      close: () => listeners.delete(onEvent),
    });
    const pa = fakePlayer(); const pb = fakePlayer();
    let vb: ConnectView | null = null;
    const a = new ConnectSession(group, 'a', 'Phone', 'web', pa.player, () => {}, () => {}, fast, linked('a'));
    const b = new ConnectSession(group, 'b', 'Chrome', 'web', pb.player, (v) => { vb = v; }, () => {}, fast, linked('b'));
    a.start(); b.start();
    pa.s.queue = [track('y'), track('z')];
    play({ s: pa.s, session: a }, track('x'));
    pa.s.playing = false;
    a.localChanged();
    await eventually('b sees a', () => (vb as ConnectView | null)?.devices[0]?.state?.queue?.length === 2);
    // b's tab crashes: no goodbye. a is paused, so it says nothing more on its own.
    quiet.add('b');
    b.stop();
    quiet.delete('b');
    let v2: ConnectView | null = null;
    const b2 = new ConnectSession(group, 'b', 'Chrome', 'web', pb.player, (v) => { v2 = v; }, () => {}, fast, linked('b'));
    b2.start();
    await eventually('the new b is told about a at once', () => {
      const st = (v2 as ConnectView | null)?.devices[0]?.state;
      return st?.track?.id === track('x').id && st.queue?.map((t) => t.id).join() === [track('y').id, track('z').id].join();
    }, 1_000);
    a.stop(); b2.stop();
  });

  it('names a queue cut to fit as it went, so it isn’t asked for whole every time', async () => {
    const group = await ConnectGroup.generate();
    const sent: ConnectMsg[] = [];
    const transport = bus(0, { group, rule: (m) => { sent.push(m); return [0]; } });
    const pa = fakePlayer(); const pb = fakePlayer();
    let vb: ConnectView | null = null;
    const a = new ConnectSession(group, 'a', 'Phone', 'web', pa.player, () => {}, () => {}, fast, transport);
    const b = new ConnectSession(group, 'b', 'Chrome', 'web', pb.player, (v) => { vb = v; }, () => {}, fast, transport);
    a.start(); b.start();
    // A hundred long-titled songs: more than fits under the relays' limit, so fit() cuts the queue.
    pa.s.queue = Array.from({ length: MAX_QUEUE }, (_, i) => ({ id: String(i).padStart(11, '0'), title: `Song ${i} ${'x'.repeat(900)}`, artist: 'Artist' }));
    play({ s: pa.s, session: a }, track('x'));
    await eventually('b has the queue, cut', () => {
      const n = (vb as ConnectView | null)?.devices[0]?.state?.queue?.length ?? 0;
      return n > 0 && n < MAX_QUEUE;
    });
    const before = sent.length;
    await wait(fast.stateMs * 10);
    const later = sent.slice(before);
    expect(later.some((m) => m.from === 'a' && m.type === 'state' && m.kept)).toBe(true);
    expect(later.some((m) => m.from === 'b' && m.type === 'ping' && m.full)).toBe(false);
    a.stop(); b.stop();
  });

  it('goes to the others’ inboxes, so it doesn’t come back; under the group’s tag with an old device', async () => {
    const group = await ConnectGroup.generate();
    const listeners = new Map<(e: NostrEvent) => void, string[]>();
    const filed: { from: string; m: ConnectMsg; tags: string[] }[] = [];
    const heard: { by: string; m: ConnectMsg }[] = [];
    const tagsOf = (e: NostrEvent) => e.tags.filter((t) => t[0] === 't').map((t) => t[1]!);
    const linked = (id: string): TransportFactory => (filter, onEvent, onConnected) => {
      const mine = (e: NostrEvent) => {
        void group.open(e.content).then((p) => { const m = p ? decode(p) : null; if (m) heard.push({ by: id, m }); });
        onEvent(e);
      };
      const publish = (e: NostrEvent) => {
        void group.open(e.content).then((p) => { const m = p ? decode(p) : null; if (m) filed.push({ from: id, m, tags: tagsOf(e) }); });
        listeners.forEach((tags, l) => { if (tagsOf(e).some((t) => tags.includes(t))) setTimeout(() => l(e), 2); });
        return true;
      };
      return {
        start: () => { listeners.set(mine, (filter['#t'] as string[]) ?? []); setTimeout(() => onConnected(1), 0); },
        publish,
        close: () => listeners.delete(mine),
      };
    };
    const pa = fakePlayer(); const pb = fakePlayer(); const pc = fakePlayer();
    let vb: ConnectView | null = null; let vc: ConnectView | null = null;
    const a = new ConnectSession(group, 'a', 'Phone', 'web', pa.player, () => {}, () => {}, fast, linked('a'));
    const b = new ConnectSession(group, 'b', 'Chrome', 'web', pb.player, (v) => { vb = v; }, () => {}, fast, linked('b'));
    const c = new ConnectSession(group, 'c', 'TV', 'web', pc.player, (v) => { vc = v; }, () => {}, fast, linked('c'));
    a.start(); b.start(); c.start();
    await eventually('connected', () => (vb as ConnectView | null)?.devices.length === 2 && (vc as ConnectView | null)?.devices.length === 2);
    play({ s: pa.s, session: a }, track('x'));
    await eventually('b and c follow a', () => [vb, vc].every((v) => (v as ConnectView | null)?.devices.find((d) => d.id === 'a')?.state?.track?.id === track('x').id));
    const inboxOf = (id: string) => filed.filter((f) => f.from === id && f.m.type === 'presence').map((f) => (f.m as { inbox?: string }).inbox).at(-1)!;
    const want = new Set([inboxOf('b'), inboxOf('c')]);
    expect(want.size).toBe(2);
    expect([...want].every((t) => /^[0-9a-f]{32}$/.test(t))).toBe(true);
    await eventually('a state to the inboxes', () => filed.some((f) => f.from === 'a' && f.m.type === 'state' && f.tags.length === 2 && f.tags.every((t) => want.has(t))));
    expect(filed.filter((f) => f.from === 'a' && f.m.type === 'presence').every((f) => f.tags.join() === group.tag)).toBe(true);
    // a isn't sent its own states back once the others have said they have inboxes.
    const n = heard.filter((h) => h.by === 'a' && h.m.from === 'a' && h.m.type === 'state').length;
    await wait(400);
    expect(heard.filter((h) => h.by === 'a' && h.m.from === 'a' && h.m.type === 'state').length).toBe(n);
    // An old device (no inbox) joins: the states go under the group's tag again.
    const old = await signedEvent(newPrivateKey(), KIND, [['t', group.tag]], await fit({ type: 'presence', from: 'old', seq: 1, at: Date.now(), name: 'Old', form: 'web' }, group));
    listeners.forEach((_, l) => l(old));
    const before = filed.length;
    await eventually('a state under the group’s tag', () => filed.slice(before).some((f) => f.from === 'a' && f.m.type === 'state' && f.tags.join() === group.tag));
    a.stop(); b.stop(); c.stop();
  });
  it('goes out less often on mobile data', async () => {
    const group = await ConnectGroup.generate();
    const sent: ConnectMsg[] = [];
    const chaos = { group, rule: (m: ConnectMsg) => { if (m.type === 'state' && m.from === 'a') sent.push(m); return [0]; } };
    const transport = bus(0, chaos);
    const timings = { ...fast, meteredStateMs: 600 };
    const pa = fakePlayer(); const pb = fakePlayer();
    let va: ConnectView | null = null;
    const a = new ConnectSession(group, 'a', 'Phone', 'web', pa.player, (v) => { va = v; }, () => {}, timings, transport, undefined, () => {}, [], 0, () => true);
    const b = new ConnectSession(group, 'b', 'Chrome', 'web', pb.player, () => {}, () => {}, timings, transport);
    a.start(); b.start();
    await eventually('connected', () => (va as ConnectView | null)?.devices.length === 1);
    sent.length = 0;
    play({ s: pa.s, session: a }, track('x'));
    await wait(1_300);
    expect(sent.length).toBeGreaterThanOrEqual(2);
    expect(sent.length).toBeLessThanOrEqual(4);
    a.stop(); b.stop();
  });
});

describe('queueId', () => {
  it('is the same as the app works out', () => {
    // core/.../ConnectMessagesTest.kt checks the same values.
    const t = (c: string): CTrack => ({ id: c.repeat(11), title: c.toUpperCase(), artist: 'X' }) as CTrack;
    expect(queueId([t('a'), t('b')])).toBe('36bbfb2a');
    expect(queueId([])).toBe('811c9dc5');
  });
});
