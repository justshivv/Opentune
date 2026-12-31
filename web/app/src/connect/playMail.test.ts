import { beforeEach, describe, expect, it, vi } from 'vitest';
import { ListenLog } from '@/reco/listenLog';
import type { NostrEvent } from '@/together/nostr';
import { fromBase64Url } from './group';
import { boxesOf, PER_BOX, PlayMail, type PlaysBox } from './playMail';
import { countedPlays, counts, ownShareable, PlaysSync, SharedPlays, type PlaysTransportFactory } from './playsSync';
import vectors from './playsVectors.json';

const secret = () => fromBase64Url(vectors.secret);

describe('plays boxes, as the phone makes them', () => {
  it('opens the shared vector, with the same author and tag as PlayMail.kt', async () => {
    const mail = await PlayMail.of(secret());
    expect(mail.author).toBe(vectors.author);
    expect(await mail.tag('phone0000001', '2026-12-08', 0)).toBe(vectors.tag);
    const box = await mail.open(vectors.event as NostrEvent);
    expect(box?.device).toBe('phone0000001');
    expect(box?.plays.map((p) => p.videoId)).toEqual(['dQw4w9WgXcQ', 'abcdefghijk']);
    expect(box?.plays[0]?.albumName).toBe('Glasshouse');
  });

  it('opens only in its group, under its own tag', async () => {
    const mail = await PlayMail.of(secret());
    const box: PlaysBox = { device: 'pc', day: '2026-12-08', part: 0, plays: [{ videoId: 'a', title: 'A', artist: 'B', playedAt: 1, listenedMs: 40_000 }] };
    const event = await mail.event(box, 100);
    expect(await mail.open(event)).toMatchObject(box);
    expect(await (await PlayMail.of(new Uint8Array(32).fill(2))).open(event)).toBeNull();
    const moved = { ...event, tags: [['d', await mail.tag('phone', '2026-12-08', 0)]] };
    expect(await mail.open(moved)).toBeNull();
  });

  it('boxes plays by UTC day, oldest first, PER_BOX to a box', () => {
    const start = Date.UTC(2025, 11, 8);
    const plays = Array.from({ length: 90 }, (_, i) => ({ videoId: `s${i}`, title: 't', artist: 'a', playedAt: start + i * 60_000, listenedMs: 60_000 }));
    plays.push({ videoId: 'next', title: 't', artist: 'a', playedAt: start + 86_400_000, listenedMs: 60_000 });
    const boxes = boxesOf('me', plays.reverse());
    expect(boxes.map((b) => `${b.day}/${b.part}`)).toEqual(['2025-12-08/0', '2025-12-08/1', '2025-12-09/0']);
    expect(boxes[0]?.plays).toHaveLength(PER_BOX);
    expect(boxes[0]?.plays[0]?.videoId).toBe('s0');
  });
});

describe('sharing plays', () => {
  beforeEach(() => {
    ListenLog.clear();
  });

  it('counts a listen as a play by the phone rule', () => {
    const r = { videoId: 'a', artist: 'A', durationSec: 200, playedAt: 1, listenedMs: 29_000 };
    expect(counts(r)).toBe(false);
    expect(counts({ ...r, listenedMs: 30_000 })).toBe(true);
    // A 40-second song counts at half.
    expect(counts({ ...r, durationSec: 40, listenedMs: 20_000 })).toBe(true);
  });

  it('shares only listens that count and carry a title', () => {
    const now = Date.now();
    ListenLog.add({ videoId: 'old-row', artist: 'A', durationSec: 200, playedAt: now - 5_000, listenedMs: 100_000 });
    ListenLog.add({ videoId: 'skip', artist: 'A', durationSec: 200, playedAt: now - 4_000, listenedMs: 3_000, title: 'Skip' });
    ListenLog.add({ videoId: 'play', artist: 'A', durationSec: 200, playedAt: now - 3_000, listenedMs: 90_000, title: 'Play', albumName: 'LP', thumbnail: 'https://img.test/p' });
    const shared = ownShareable(now);
    expect(shared.map((p) => p.videoId)).toEqual(['play']);
    expect(shared[0]).toMatchObject({ durationText: '3:20', albumName: 'LP', thumbnailUrl: 'https://img.test/p' });
  });

  it('says its own plays, takes in the phone’s, and counts both', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    try {
      const mail = await PlayMail.of(secret());
      const kept = new Map<string, NostrEvent>();
      const listeners: ((e: NostrEvent) => void)[] = [];
      const relay: PlaysTransportFactory = (_filter, onEvent, onConnected) => ({
        start: () => {
          listeners.push(onEvent);
          for (const e of kept.values()) onEvent(e);
          onConnected(1);
        },
        publish: (e) => {
          kept.set(e.tags[0]![1]!, e);
          for (const l of listeners) l(e);
          return true;
        },
        close: () => undefined,
      });
      const now = Date.now();
      // The phone's box is already on the relay.
      const phone: PlaysBox = { device: 'phone', day: new Date(now).toISOString().slice(0, 10), part: 0, plays: [{ videoId: 'p1', title: 'From phone', artist: 'Sela', playedAt: now - 60_000, listenedMs: 180_000 }] };
      const phoneEvent = await mail.event(phone, 10);
      kept.set(phoneEvent.tags[0]![1]!, phoneEvent);
      ListenLog.add({ videoId: 'w1', artist: 'Mira', durationSec: 200, playedAt: now - 30_000, listenedMs: 100_000, title: 'From web' });

      const sync = new PlaysSync(mail, 'web', relay, ownShareable, Date.now, 0);
      sync.start();
      await sync.sayChanged();
      await vi.advanceTimersByTimeAsync(2_000);
      expect(SharedPlays.rows().map((r) => `${r.videoId}@${r.device}`)).toEqual(['p1@phone']);
      expect(countedPlays().map((p) => p.videoId)).toEqual(['w1', 'p1']);
      // Its own box went to the relay, and isn't taken back in as another device's.
      expect(kept.size).toBe(2);
      // Heard again, the phone's play stays one play.
      expect(SharedPlays.merge(phone.plays.map((p) => ({ ...p, device: 'phone' })))).toBe(0);
      sync.stop();
    } finally {
      vi.useRealTimers();
    }
  });

  it('says every play again to a group it has just joined, and not again to the same one', async () => {
    const saved = new Map<string, string>();
    vi.stubGlobal('localStorage', { getItem: (k: string) => saved.get(k) ?? null, setItem: (k: string, v: string) => void saved.set(k, v), removeItem: (k: string) => void saved.delete(k) });
    const now = Date.now();
    ListenLog.add({ videoId: 'mine', artist: 'Mira', durationSec: 200, playedAt: now - 30_000, listenedMs: 100_000, title: 'Mine' });
    const saidTo = async (mail: PlayMail) => {
      let said = 0;
      const relay: PlaysTransportFactory = (_filter, _onEvent, onConnected) => ({ start: () => onConnected(1), publish: () => { said++; return true; }, close: () => undefined });
      const sync = new PlaysSync(mail, 'web', relay, ownShareable, Date.now, 0);
      sync.start();
      await sync.sayChanged();
      sync.stop();
      return said;
    };
    const first = await PlayMail.of(new Uint8Array(32).fill(7));
    expect(await saidTo(first)).toBe(1);
    expect(await saidTo(first)).toBe(0);
    expect(await saidTo(await PlayMail.of(new Uint8Array(32).fill(8)))).toBe(1);
    vi.unstubAllGlobals();
  });
});
