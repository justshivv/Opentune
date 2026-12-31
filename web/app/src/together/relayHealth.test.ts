import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { accepted, connectAfter, DEAD_PAUSE_MS, GIVE_UP_AFTER, delivered, isDeadRelay, mayPublish, missed, networkBack, noteRefusal, passedOn, ranked, RelayPool, refusalOf, resetRelayHealth, retryAfter, spot } from './nostr';

const GROUP = '00112233445566778899aabbccddeeff';
it('orders the relays by group, as the app does', () => {
  const urls = ['wss://relay.primal.net', 'wss://nos.lol', 'wss://offchain.pub', 'wss://relay.snort.social'];
  // The same numbers as RelayHealthTest's.
  expect(spot(GROUP, urls[0]!)).toBe(3096042331);
  expect(spot('ffeeddccbbaa99887766554433221100', urls[0]!)).toBe(3650240193);
  const now = Date.now();
  expect(ranked(urls, now)).toEqual(urls);
  const mine = ranked(urls, now, GROUP);
  expect(ranked([...urls].reverse(), now, GROUP)).toEqual(mine);
  noteRefusal(mine[0]!, 'rateLimited', null, now);
  expect(ranked(urls, now, GROUP).at(-1)).toBe(mine[0]);
});

/** A socket to a relay that is down: it closes as soon as it's made. */
class DeadSocket {
  static made: string[] = [];
  static OPEN = 1;
  readyState = 3;
  onopen: (() => void) | null = null;
  onclose: (() => void) | null = null;
  onmessage: ((m: { data: unknown }) => void) | null = null;
  constructor(readonly url: string) {
    DeadSocket.made.push(url);
    setTimeout(() => this.onclose?.(), 0);
  }
  send() {}
  close() {}
}

beforeEach(() => {
  vi.useFakeTimers();
  resetRelayHealth();
  DeadSocket.made = [];
  vi.stubGlobal('WebSocket', DeadSocket);
});
afterEach(() => {
  vi.useRealTimers();
  vi.unstubAllGlobals();
});

it('backs off from a dead relay, then leaves it alone for a long while', async () => {
  const pool = new RelayPool(['wss://dead.example'], {}, () => {}, () => {});
  pool.start();
  await vi.advanceTimersByTimeAsync(5 * 60_000);
  expect(DeadSocket.made.length).toBe(GIVE_UP_AFTER);
  expect(isDeadRelay('wss://dead.example')).toBe(true);
  // A pool started later (Listen Together after Connect) doesn't try it either.
  const later = new RelayPool(['wss://dead.example'], {}, () => {}, () => {});
  later.start();
  await vi.advanceTimersByTimeAsync(60_000);
  expect(DeadSocket.made.length).toBe(GIVE_UP_AFTER);
  later.close();
  // One more try after the pause, and then it's left alone again.
  await vi.advanceTimersByTimeAsync(DEAD_PAUSE_MS);
  expect(DeadSocket.made.length).toBe(GIVE_UP_AFTER + 1);
  pool.close();
  await vi.advanceTimersByTimeAsync(2 * DEAD_PAUSE_MS);
  expect(DeadSocket.made.length).toBe(GIVE_UP_AFTER + 1);
});

it('gives up on no relay while the browser is offline, and connects at once when it is back', async () => {
  const net = { onLine: false };
  vi.stubGlobal('navigator', net);
  const pool = new RelayPool(['wss://dead.example'], {}, () => {}, () => {});
  pool.start();
  await vi.advanceTimersByTimeAsync(10 * 60_000);
  expect(isDeadRelay('wss://dead.example')).toBe(false);
  await vi.advanceTimersByTimeAsync(5_000);
  const before = DeadSocket.made.length;
  net.onLine = true;
  networkBack();
  expect(DeadSocket.made.length).toBe(before + 1);
  pool.close();
});

it('tries a relay it had given up on once the network is back', async () => {
  const pool = new RelayPool(['wss://dead.example'], {}, () => {}, () => {});
  pool.start();
  await vi.advanceTimersByTimeAsync(5 * 60_000);
  expect(DeadSocket.made.length).toBe(GIVE_UP_AFTER);
  networkBack();
  expect(DeadSocket.made.length).toBe(GIVE_UP_AFTER + 1);
  pool.close();
});

it('reads why a relay refused, as the app does', () => {
  expect(refusalOf('banned: too many rate-limit violations, try again later')).toBe('banned');
  expect(refusalOf('Policy violated and pubkey is not in our web of trust.')).toBe('unwelcome');
  expect(refusalOf('duplicate: already have this event')).toBe('duplicate');
  // Nobody listening for an ephemeral event: no fault of this browser's.
  expect(refusalOf("mute: no one was listening to your ephemeral event and it wasn't handled in any way, it was ignored")).toBe('duplicate');
  expect(refusalOf('rate-limited: slow down there chief')).toBe('rateLimited');
  expect(refusalOf('auth-required: we only accept events from registered users')).toBe('authRequired');
  expect(refusalOf('pow: difficulty 26 is less than 30')).toBe('unwelcome');
  expect(refusalOf('invalid: event too large')).toBe('invalid');
  expect(retryAfter('rate-limited: try again in 30 seconds')).toBe(30_000);
  expect(retryAfter('banned: try again later')).toBeNull();
});

it('lets go of a relay that banned it, and waits longer each time', () => {
  const first = noteRefusal('wss://r.example', 'banned', null, 0)!;
  expect(first.disconnect).toBe(true);
  expect(mayPublish('wss://r.example', 1_000)).toBe(false);
  expect(connectAfter('wss://r.example')).toBe(first.until);
  expect(noteRefusal('wss://r.example', 'banned', null, 2_000)).toBeNull();
  expect(noteRefusal('wss://r.example', 'banned', null, first.until + 1)!.pause).toBe(2 * first.pause);
  accepted('wss://r.example');
  expect(connectAfter('wss://r.example')).toBe(0);
});

it('counts a relay that stops passing events on as slow, and lets old measurements fade', () => {
  resetRelayHealth();
  const urls = ['wss://a', 'wss://b', 'wss://c'];
  const t = 1_000_000;
  passedOn('wss://a', 200, t);
  passedOn('wss://b', 200, t);
  missed('wss://a', t + 1_000);
  expect(ranked(urls, t + 2_000)).toEqual(['wss://b', 'wss://c', 'wss://a']);
  // Quick OKs between the checks don't make up for it: it stays last until an event comes back.
  for (let i = 0; i < 10; i++) passedOn('wss://a', 50, t + 3_000 + i);
  expect(ranked(urls, t + 4_000)).toEqual(['wss://b', 'wss://c', 'wss://a']);
  delivered('wss://a');
  expect(ranked(urls, t + 5_000)).toEqual(urls);
  // Ten minutes on, a measurement says nothing: a is as good as unmeasured again.
  passedOn('wss://a', 9_000, t + 6_000);
  missed('wss://c', t + 6_000);
  expect(ranked(urls, t + 17 * 60_000)).toEqual(urls);
  passedOn('wss://a', 300, t + 18 * 60_000);
  expect(ranked(urls, t + 18 * 60_000)).toEqual(urls);
});
