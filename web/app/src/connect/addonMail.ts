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
  /** The name of the device it was first added on, shown where it arrives. */
  from?: string;
}

/**
 * An add-on of the group's list this device can't take: kept aside and said on as it is,
 * after the add-on it came after ([after], a ref; null: first).
 */
export interface KeptAddon {
  after: string | null;
  addon: SyncedAddon;
}

/** The list in the order sources are asked; [at] is when (the saving device's clock), [by] that device. */
export interface AddonsBox {
  v: 1;
  at: number;
  by: string;
  sources: SyncedAddon[];
  /**
   * Said by a device that never had the group's list (it heard none), so never merged with it: the others
   * combine it with theirs or ask, as on the first share, instead of taking it as an edit.
   */
  fresh?: true;
  /**
   * The fresh list ("by@at") this one answers, merged with it or picked over it there: its device takes it as
   * an edit (that list was seen), and stops saying its own is fresh. Older versions don't say it.
   */
  over?: string;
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
    const sources = box.sources.map((s) => ({ ...(s.admin != null ? { admin: s.admin } : {}), ...(s.url != null ? { url: s.url } : {}), ...(s.name != null ? { name: s.name } : {}), on: s.on, ...(s.from != null ? { from: s.from } : {}) }));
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
    if (typeof e.from === 'string') out.from = e.from;
    return [out];
  });
  return { v: 1, at: v.at, by: v.by, sources, ...(v.fresh === true ? { fresh: true as const } : {}), ...(typeof v.over === 'string' ? { over: v.over } : {}) };
}

const ADMIN_ID = /^[A-Za-z0-9_-]{1,64}$/;
const PRIVATE_NAME = /(?:^|\.)(localhost|local|internal|test|invalid|lan|home\.arpa)$/;

/** Whether [a] and [b] are the same list: the same add-ons, in the same order, switched the same. */
export const same = (a: SyncedAddon[], b: SyncedAddon[]): boolean =>
  a.length === b.length && a.every((x, i) => refOf(x) === refOf(b[i]!) && x.on === b[i]!.on);

/** How many of the listener's own add-ons [list] has. */
export const ownCount = (list: SyncedAddon[]): number => list.filter((s) => s.url != null).length;

/** The group's list with this device's add-ons it lacks after it, in this device's order. */
export function merged(group: SyncedAddon[], mine: SyncedAddon[]): SyncedAddon[] {
  const refs = new Set(group.map(refOf));
  return [...group, ...mine.filter((s) => !refs.has(refOf(s)))];
}

/**
 * [mine] with what [theirs] changed in [base] since (AddonSyncRules.rebased on the phone): the add-ons it
 * dropped gone, the ones it added after, the ones it switched switched (where this side hasn't switched them
 * itself). What this side changed since [base] stays, so neither side's changes are lost.
 */
export function rebased(mine: SyncedAddon[], base: SyncedAddon[], theirs: SyncedAddon[]): SyncedAddon[] {
  const was = new Map(base.map((s) => [refOf(s), s]));
  const now = new Map(theirs.map((s) => [refOf(s), s]));
  const kept = mine.filter((m) => !was.has(refOf(m)) || now.has(refOf(m))).map((m) => {
    const b = was.get(refOf(m));
    const t = now.get(refOf(m));
    return b && t && t.on !== b.on && m.on === b.on ? { ...m, on: t.on } : m;
  });
  const refs = new Set(kept.map(refOf));
  return [...kept, ...theirs.filter((t) => !refs.has(refOf(t)) && !was.has(refOf(t)))];
}

/** Whether "both together" fits: no more than [MAX_OWN] of the listener's own add-ons. */
export const canCombine = (group: SyncedAddon[], mine: SyncedAddon[]): boolean => ownCount(merged(group, mine)) <= MAX_OWN;

/**
 * Whether an add-on at [url] may go to the person's other devices (AddonSyncRules.shareable on
 * the phone): only one out on the internet, over HTTPS. One on this device or the person's own
 * network (a private or loopback address, `.local`, a name without a dot) stays where it was added.
 */
export function shareable(url: string): boolean {
  let u: URL;
  try {
    u = new URL(url);
  } catch {
    return false;
  }
  // Trailing dots (a fully qualified name, "nas.local.", or more of them) name the same host: taken off first.
  const host = u.hostname.toLowerCase().replace(/^\[|\]$/g, '').replace(/\.+$/, '');
  if (u.protocol !== 'https:' || u.username || u.password || !host.includes('.') || host.includes(':') || PRIVATE_NAME.test(host)) return false;
  const ip = /^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$/.exec(host);
  if (!ip) return true;
  const a = Number(ip[1]);
  const b = Number(ip[2]);
  return !(a === 0 || a === 10 || a === 127 || a >= 224 || (a === 169 && b === 254) || (a === 172 && b >= 16 && b <= 31) || (a === 192 && b === 168) || (a === 100 && b >= 64 && b <= 127));
}

/** A box's add-ons as a device takes them: sound entries only, each once, at most [MAX_OWN] of its own. */
export function clean(box: SyncedAddon[]): SyncedAddon[] {
  const seen = new Set<string>();
  let own = 0;
  return box
    .filter((s) => {
      const sound = s.admin != null
        ? s.url == null && ADMIN_ID.test(s.admin)
        : s.url != null && s.url.length <= 2000 && shareable(s.url);
      if (!sound || seen.has(refOf(s))) return false;
      seen.add(refOf(s));
      return s.admin != null || own++ < MAX_OWN;
    })
    .map((s) => (s.from != null && s.from.length > 60 ? { ...s, from: s.from.slice(0, 60) } : s));
}

/** The entries of [incoming] that [here] (what a device made of it) lacks, each with the one before it. */
export function keptOf(incoming: SyncedAddon[], here: SyncedAddon[]): KeptAddon[] {
  const refs = new Set(here.map(refOf));
  return incoming.flatMap((s, i) => (refs.has(refOf(s)) ? [] : [{ after: i > 0 ? refOf(incoming[i - 1]!) : null, addon: s }]));
}

/** [here], a device's list, with what it [kept] aside back in place: the list it says. */
export function withKept(here: SyncedAddon[], kept: KeptAddon[]): SyncedAddon[] {
  const out = [...here];
  for (const k of kept) {
    if (out.some((s) => refOf(s) === refOf(k.addon))) continue;
    let at = 0;
    if (k.after != null) {
      const i = out.findIndex((s) => refOf(s) === k.after);
      at = i < 0 ? out.length : i + 1;
    }
    out.splice(at, 0, k.addon);
  }
  return out;
}

/**
 * [local], a device's list, made what [incoming] says (as AddonSyncRules.apply on the phone):
 * its order and switches; one of the person's own it doesn't name is removed, one it names
 * and [local] lacks is made by [make]. A published add-on keeps to the catalog: one this
 * device doesn't know is left out, one [incoming] doesn't name stays. What [ref] gives null
 * for is never shared. Both stay where they were: after the add-on they followed here.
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
  // The ones staying go back after the add-on they followed here (first, if none did).
  let at = -1;
  for (const item of local) {
    const r = ref(item);
    if (r != null && named.has(r)) {
      const i = out.findIndex((x) => ref(x) === r);
      if (i >= 0) at = i;
    } else if (r == null || isAdmin(item)) {
      out.splice(at + 1, 0, item);
      at++;
    }
  }
  return out;
}
