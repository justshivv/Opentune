// @vitest-environment happy-dom
// What a device tells the groups it left, through the real joinGroup and store for the device that moves (D) and real
// ConnectSessions on an in-memory relay, wired as connect.ts restart() wires them (former filtered by the account's
// leftTags only; left = heard + account's; heardLeft merges into the store).
import { describe, expect, it } from 'vitest';
import type { NostrEvent } from '@/together/nostr';
import type { TransportFactory } from '@/together/session';
import { joinGroup, useConnect } from './connect';
import { ConnectGroup } from './group';
import { ConnectSession, type ConnectPlayer, type Timings } from './session';

function bus(): TransportFactory {
  const listeners = new Set<(e: NostrEvent) => void>();
  return (_filter, onEvent, onConnected) => {
    let open = false;
    return {
      start: () => { listeners.add(onEvent); setTimeout(() => { open = true; onConnected(1); }, 0); },
      publish: (e) => { if (!open) return false; listeners.forEach((l) => setTimeout(() => l(e), 2)); return true; },
      close: () => listeners.delete(onEvent),
    };
  };
}
const fast: Timings = { presenceMs: 200, goneMs: 700, stateMs: 100, queueMs: 30_000, commandMs: 400, transferMs: 400, tickMs: 20 };
const player = (): ConnectPlayer => ({
  snapshot: () => null, play: () => {}, pause: () => {}, next: () => {}, previous: () => {}, seekTo: () => {}, setVolume: () => {},
  setShuffle: () => {}, setAutoplay: () => {}, setRepeat: () => {}, needsTap: () => false, playTrack: () => {}, addToQueue: () => {},
  playNext: () => {}, playQueued: () => false, removeQueued: () => false, load: () => true,
});
const wait = (ms: number) => new Promise((r) => setTimeout(r, ms));
async function eventually(what: string, check: () => boolean, ms = 4_000) {
  const until = Date.now() + ms;
  while (Date.now() < until) { if (check()) return; await wait(10); }
  throw new Error(`never: ${what}`);
}

const saved = () => useConnect.getState().saved;
const reset = (part: Partial<ReturnType<typeof saved>> = {}) =>
  useConnect.setState({ saved: { ...saved(), secret: null, former: [], leftTags: [], heardLeft: [], movedFrom: null, enabled: false, accountSync: false, ...part } });
// connect.ts heedLeft / noteHeard (identical on dev and on the PR).
const heedLeft = () => [...saved().heardLeft.filter((t) => !saved().leftTags.includes(t)), ...saved().leftTags];
const noteHeard = (tags: string[]) => {
  const { leftTags, heardLeft } = saved();
  const all = [...heardLeft.filter((t) => !tags.includes(t)), ...tags].filter((t, i, a) => a.indexOf(t) === i && !leftTags.includes(t)).slice(-8);
  useConnect.setState({ saved: { ...saved(), heardLeft: all } });
};

/** A plain device (its own left list). */
function other(transport: TransportFactory, id: string, g: ConnectGroup, former: ConnectGroup[] = [], left: string[] = []) {
  const d = { movedTo: [] as string[], left: [...left], session: null as unknown as ConnectSession };
  d.session = new ConnectSession(g, id, id, 'web', player(), () => {}, () => {}, fast, transport, undefined, (s) => d.movedTo.push(s), former);
  d.session.left = () => d.left;
  d.session.heardLeft = (tags) => { for (const t of tags) if (!d.left.includes(t)) d.left.push(t); };
  d.session.start();
  return d;
}
/** D: a session from the real store, as connect.ts restart() makes it. */
async function sessionOfD(transport: TransportFactory, bring: boolean) {
  const s = saved();
  const group = (await ConnectGroup.fromText(s.secret!))!;
  const former = (await Promise.all(s.former.map((f) => ConnectGroup.fromText(f)))).filter((g): g is ConnectGroup => !!g && g.encoded !== group.encoded && !s.leftTags.includes(g.tag));
  const d = new ConnectSession(group, 'd', 'd', 'web', player(), () => {}, () => {}, fast, transport, undefined, () => {}, former);
  d.left = heedLeft;
  d.heardLeft = noteHeard;
  d.bring = bring;
  d.start();
  return d;
}

describe('groups left, and what a device that moves tells them', () => {
  it('R6: a tag an attacker names in the old group is not said in the new one (no quiet split)', async () => {
    const transport = bus();
    const [f, g1, g2] = await Promise.all([0, 1, 2].map(() => ConnectGroup.generate()));
    // E is in G2 and still listens to its former group F, for F's devices that were off.
    const e = other(transport, 'e', g2!, [f!]);
    // D is in G1. X holds G1's secret and names F (its tag is public, the relays' `t`) as left.
    reset({ secret: g1!.encoded });
    const d1 = await sessionOfD(transport, false);
    const x = other(transport, 'x', g1!, [], [f!.tag]);
    await eventually('D hears X', () => saved().heardLeft.includes(f!.tag));
    d1.stop(); x.session.stop();
    // D is let into G2 by a device that names nothing as left.
    expect(await joinGroup(g2!.encoded, true, true, false, [])).toBe(true);
    const d2 = await sessionOfD(transport, false);
    // A device of F that was off comes back.
    const late = other(transport, 'late', f!);
    await eventually('the late device in F is told where G2 is', () => late.movedTo.includes(g2!.encoded), 15_000);
    expect(e.left).not.toContain(f!.tag);
    e.session.stop(); d2.stop(); late.session.stop();
  }, 20_000);

  for (const how of ['invite', 'follow'] as const) {
    it(`a former group D was told was left is not told the new secret after a join (${how})`, async () => {
      const transport = bus();
      const [f, g1, g2] = await Promise.all([0, 1, 2].map(() => ConnectGroup.generate()));
      // D came to G1 from F on purpose, so F is a former group. P in G1 says F was left (its secret got out);
      // D has no account sync, so this heard tag is all that stops D telling F anything.
      reset({ secret: g1!.encoded, former: [f!.encoded] });
      const d1 = await sessionOfD(transport, false);
      const p = other(transport, 'p', g1!, [], [f!.tag]);
      await eventually('D hears P', () => saved().heardLeft.includes(f!.tag));
      d1.stop(); p.session.stop();
      // D joins G2: by an invite from A, which names nothing as left, or by following a move.
      expect(await joinGroup(g2!.encoded, how === 'invite', true, how === 'follow', [])).toBe(true);
      expect(saved().former.length).toBeGreaterThan(0);
      const a = other(transport, 'a', g2!);
      // X holds F's leaked secret and is present in F.
      const x = other(transport, 'x', f!);
      const d2 = await sessionOfD(transport, how === 'invite');
      await wait(6_000);
      expect(x.movedTo).not.toContain(g2!.encoded);
      a.session.stop(); x.session.stop(); d2.stop();
    }, 20_000);
  }
});
