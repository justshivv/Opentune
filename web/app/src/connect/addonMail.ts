import { aesKey, gcmOpen, gcmSeal, publicKeyOf, toHex } from '@/together/crypto';
import { signedEvent, type NostrEvent } from '@/together/nostr';
import { hkdf } from './group';

/**
 * The person's audio add-on list, kept on the relays for every device in the group:
 * AddonMail.kt on the phone and the desktop, with the same keys and box. One stored
 * event (kind 30078) that a relay keeps in its newest version; the signing key, the
 * `d` tag and the sealing key all come from the group's secret, so relays see only
 * ciphertext under a tag that says nothing. An add-on's address may carry a private
 * token: it only ever travels sealed.
 */
export const ADDONS_KIND = 30078;
/** The listener's own add-ons a device takes in, as many as one can add. */
export const MAX_OWN = 20;

/**
 * One add-on as the devices share it: a published one by its catalog [admin] id (its
 * address comes from the catalog), or one of the person's own by its [url], the
 * add-on's base with a trailing slash. [on] is the listener's switch.
 */
export interface SyncedAddon {
  admin?: string;
  url?: string;
  name?: string;
  on: boolean;
}

/** The list in the order sources are asked; [at] is when (the saving device's clock), [by] that device. */
export interface AddonsBox {
  v: 1;
  at: number;
  by: string;
  sources: SyncedAddon[];
}

/** What the same add-on is on every device: "admin:<id>" or "url:<base>". */
export const refOf = (s: SyncedAddon): string => (s.admin != null ? `admin:${s.admin}` : `url:${s.url}`);

export class AddonMail {
  private constructor(
    private readonly signing: Uint8Array,
    private readonly key: CryptoKey,
    readonly tag: string,
    readonly author: string,
  ) {}

  static async of(secret: Uint8Array): Promise<AddonMail> {
    const signing = await hkdf(secret, 'opentune/addons/sign', 32);
    const key = await aesKey(await hkdf(secret, 'opentune/addons/key', 32));
    const tag = toHex(await hkdf(secret, 'opentune/addons/d', 16));
    return new AddonMail(signing, key, tag, publicKeyOf(signing));
  }

  filter(): Record<string, unknown> {
    return { kinds: [ADDONS_KIND], authors: [this.author] };
  }

  async event(box: AddonsBox, createdAt: number): Promise<NostrEvent> {
    // Written as the phone writes it: no empty fields.
    const sources = box.sources.map((s) => ({ ...(s.admin != null ? { admin: s.admin } : {}), ...(s.url != null ? { url: s.url } : {}), ...(s.name != null ? { name: s.name } : {}), on: s.on }));
    return signedEvent(this.signing, ADDONS_KIND, [['d', this.tag]], await gcmSeal(this.key, this.tag, JSON.stringify({ ...box, sources })), createdAt);
  }

  /** What the box says; null if it isn't this group's add-on box. */
  async open(event: NostrEvent): Promise<AddonsBox | null> {
    if (event.kind !== ADDONS_KIND || event.pubkey !== this.author) return null;
    if (!event.tags.some((t) => t.length >= 2 && t[0] === 'd' && t[1] === this.tag)) return null;
    const plain = await gcmOpen(this.key, this.tag, event.content);
    if (!plain) return null;
    try {
      return boxOf(JSON.parse(plain));
    } catch {
      return null;
    }
  }
}

function boxOf(value: unknown): AddonsBox | null {
  const v = value as Partial<AddonsBox> & { v?: unknown };
  if (!v || (v.v ?? 1) !== 1 || typeof v.at !== 'number' || typeof v.by !== 'string' || !Array.isArray(v.sources)) return null;
  const sources = v.sources.flatMap((s): SyncedAddon[] => {
    const e = (s ?? {}) as unknown as Record<string, unknown>;
    const out: SyncedAddon = { on: e.on !== false };
    if (typeof e.admin === 'string') out.admin = e.admin;
    if (typeof e.url === 'string') out.url = e.url;
    if (typeof e.name === 'string') out.name = e.name;
    return [out];
  });
  return { v: 1, at: v.at, by: v.by, sources };
}

const ADMIN_ID = /^[A-Za-z0-9_-]{1,64}$/;

/** Whether [a] and [b] are the same list: the same add-ons, in the same order, switched the same. */
export const same = (a: SyncedAddon[], b: SyncedAddon[]): boolean =>
  a.length === b.length && a.every((x, i) => refOf(x) === refOf(b[i]!) && x.on === b[i]!.on);

/** A list's fingerprint, to tell whether it changed since it was last said or taken. */
export const fingerprint = (list: SyncedAddon[]): string => list.map((s) => `${refOf(s)}=${s.on}`).join('\n');

/** The group's list with this device's add-ons it lacks after it, in this device's order. */
export function merged(group: SyncedAddon[], mine: SyncedAddon[]): SyncedAddon[] {
  const refs = new Set(group.map(refOf));
  return [...group, ...mine.filter((s) => !refs.has(refOf(s)))];
}

/** A box's add-ons as a device takes them: sound entries only, each once, at most [MAX_OWN] of its own. */
export function clean(box: SyncedAddon[]): SyncedAddon[] {
  const seen = new Set<string>();
  let own = 0;
  return box.filter((s) => {
    const sound = s.admin != null
      ? s.url == null && ADMIN_ID.test(s.admin)
      : s.url != null && s.url.length <= 2000 && /^https?:\/\//.test(s.url);
    if (!sound || seen.has(refOf(s))) return false;
    seen.add(refOf(s));
    return s.admin != null || own++ < MAX_OWN;
  });
}

/**
 * [local], a device's list, made what [incoming] says (as AddonSyncRules.apply on the phone):
 * its order and switches; one of the person's own it doesn't name is removed, one it names
 * and [local] lacks is made by [make]. A published add-on keeps to the catalog: one this
 * device doesn't know is left out, one [incoming] doesn't name stays, at the end. What
 * [ref] gives null for is never shared, and stays at the end.
 */
export function apply<T>(
  local: T[],
  incoming: SyncedAddon[],
  ref: (t: T) => string | null,
  isAdmin: (t: T) => boolean,
  switched: (t: T, on: boolean) => T,
  make: (s: SyncedAddon) => T | null,
): T[] {
  const byRef = new Map<string, T>();
  for (const item of local) {
    const r = ref(item);
    if (r != null) byRef.set(r, item);
  }
  const named = new Set<string>();
  const out: T[] = [];
  for (const s of clean(incoming)) {
    named.add(refOf(s));
    const here = byRef.get(refOf(s));
    if (here !== undefined) out.push(switched(here, s.on));
    else if (s.admin == null) {
      const made = make(s);
      if (made != null) out.push(made);
    }
  }
  for (const item of local) {
    const r = ref(item);
    if (r != null && !named.has(r) && isAdmin(item)) out.push(item);
  }
  for (const item of local) if (ref(item) == null) out.push(item);
  return out;
}
