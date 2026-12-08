import { aesKey, gcmOpen, gcmSeal, publicKeyOf, toHex } from '@/together/crypto';
import { signedEvent, type NostrEvent } from '@/together/nostr';
import { hkdf } from './group';

/**
 * The plays each of a person's devices has made, kept on the relays so the
 * others count them in Replay: PlayMail.kt on the phone, with the same keys
 * and boxes. Stored events (kind 30078) that a relay keeps in their newest
 * version per author and `d` tag; a signing key every device shares, the `d`
 * tags and the sealing key all come from the group's secret, so relays see
 * only ciphertext under tags that say nothing. Each device writes only its
 * own plays, one box per day (UTC) and PER_BOX plays.
 */
export const PLAYS_KIND = 30078;
export const PER_BOX = 80;
export const KEEP_DAYS = 400;
const DAY_MS = 86_400_000;

const enc = new TextEncoder();

/** One play as the devices pass it. */
export interface SharedPlay {
  videoId: string;
  title: string;
  artist: string;
  albumName?: string | null;
  durationText?: string | null;
  thumbnailUrl?: string | null;
  playedAt: number;
  listenedMs: number;
}

export interface PlaysBox {
  device: string;
  day: string;
  part: number;
  plays: SharedPlay[];
}

export class PlayMail {
  private constructor(
    private readonly signing: Uint8Array,
    private readonly key: CryptoKey,
    private readonly salt: Uint8Array,
    readonly author: string,
  ) {}

  static async of(secret: Uint8Array): Promise<PlayMail> {
    const signing = await hkdf(secret, 'opentune/plays/sign', 32);
    const key = await aesKey(await hkdf(secret, 'opentune/plays/key', 32));
    const salt = await hkdf(secret, 'opentune/plays/d', 32);
    return new PlayMail(signing, key, salt, publicKeyOf(signing));
  }

  async tag(device: string, day: string, part: number): Promise<string> {
    const name = enc.encode(`plays/${device}/${day}/${part}`);
    const ikm = new Uint8Array(this.salt.length + name.length);
    ikm.set(this.salt);
    ikm.set(name, this.salt.length);
    return toHex(await hkdf(ikm, 'opentune/plays/tag', 16));
  }

  filter(): Record<string, unknown> {
    return { kinds: [PLAYS_KIND], authors: [this.author] };
  }

  async event(box: PlaysBox, createdAt: number): Promise<NostrEvent> {
    const d = await this.tag(box.device, box.day, box.part);
    return signedEvent(this.signing, PLAYS_KIND, [['d', d]], await gcmSeal(this.key, d, JSON.stringify(box)), createdAt);
  }

  /** What a box says; null if it isn't one of this group's, or its tag doesn't match what's in it. */
  async open(event: NostrEvent): Promise<PlaysBox | null> {
    if (event.kind !== PLAYS_KIND || event.pubkey !== this.author) return null;
    const d = event.tags.find((t) => t.length >= 2 && t[0] === 'd')?.[1];
    if (!d) return null;
    const plain = await gcmOpen(this.key, d, event.content);
    if (!plain) return null;
    const box = boxOf(safeParse(plain));
    if (!box || (await this.tag(box.device, box.day, box.part)) !== d) return null;
    return box;
  }
}

function safeParse(text: string): unknown {
  try {
    return JSON.parse(text) as unknown;
  } catch {
    return null;
  }
}

const text = (x: unknown): string | null => (typeof x === 'string' ? x : null);
const num = (x: unknown): number | null => (typeof x === 'number' && Number.isFinite(x) ? x : null);

/** A box read from the wire, its plays checked one by one; null if it isn't one. */
export function boxOf(value: unknown): PlaysBox | null {
  const v = value as Record<string, unknown> | null;
  if (!v || typeof v !== 'object') return null;
  const device = text(v.device);
  const day = text(v.day);
  const part = num(v.part);
  if (!device || !day || part == null || !Array.isArray(v.plays)) return null;
  const plays: SharedPlay[] = [];
  for (const raw of v.plays as unknown[]) {
    const p = raw as Record<string, unknown> | null;
    const videoId = text(p?.videoId);
    const playedAt = num(p?.playedAt);
    if (!p || !videoId || playedAt == null) continue;
    plays.push({
      videoId,
      title: text(p.title) ?? '',
      artist: text(p.artist) ?? '',
      albumName: text(p.albumName),
      durationText: text(p.durationText),
      thumbnailUrl: text(p.thumbnailUrl),
      playedAt,
      listenedMs: Math.max(0, num(p.listenedMs) ?? 0),
    });
  }
  return { device, day, part, plays };
}

/** The UTC day a play counts on, as the phone files it: "2026-12-08". */
export const dayOf = (at: number): string => new Date(at).toISOString().slice(0, 10);

/** [plays] as boxes: by day, oldest first in each, PER_BOX to a box. Nulls are left out, as the phone leaves them. */
export function boxesOf(device: string, plays: readonly SharedPlay[]): PlaysBox[] {
  const byDay = new Map<string, SharedPlay[]>();
  for (const p of plays) {
    const day = dayOf(p.playedAt);
    const list = byDay.get(day);
    if (list) list.push(p);
    else byDay.set(day, [p]);
  }
  const out: PlaysBox[] = [];
  for (const [day, list] of [...byDay].sort(([a], [b]) => (a < b ? -1 : a > b ? 1 : 0))) {
    list.sort((a, b) => a.playedAt - b.playedAt);
    for (let i = 0; i * PER_BOX < list.length; i++) {
      out.push({ device, day, part: i, plays: list.slice(i * PER_BOX, (i + 1) * PER_BOX).map(trimmed) });
    }
  }
  return out;
}

function trimmed(p: SharedPlay): SharedPlay {
  const out: SharedPlay = { videoId: p.videoId, title: p.title, artist: p.artist, playedAt: p.playedAt, listenedMs: Math.round(p.listenedMs) };
  if (p.albumName) out.albumName = p.albumName;
  if (p.durationText) out.durationText = p.durationText;
  if (p.thumbnailUrl) out.thumbnailUrl = p.thumbnailUrl;
  return out;
}

/** The oldest moment a device shares plays from. */
export const keepFrom = (now: number): number => now - KEEP_DAYS * DAY_MS;

/** A box's fingerprint, to tell whether it changed since it was last said. */
export function fingerprint(box: PlaysBox): string {
  let h = 0;
  for (const p of box.plays) {
    const s = `${p.videoId}@${p.playedAt}:${Math.floor(p.listenedMs / 1000)},`;
    for (let i = 0; i < s.length; i++) h = (Math.imul(h, 31) + s.charCodeAt(i)) | 0;
  }
  return `${box.plays.length}:${(h >>> 0).toString(16)}`;
}
