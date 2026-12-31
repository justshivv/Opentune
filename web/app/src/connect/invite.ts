import { fromBase64Url, shareOpen, shareSeal, toBase64Url } from '@opentune/shared/share';
import { AdmitKem, newPrivateKey, toHex } from '@/together/crypto';
import { RelayPool, signedEvent, type NostrEvent } from '@/together/nostr';
import { CONNECT_RELAYS, type Transport, type TransportFactory } from '@/together/session';
import { ConnectGroup, hkdf, WEB_PLAYER } from './group';

/** Connect's event kind (session.ts): knocks, offers and answers ride on the same one. */
const KIND = 21421;
const enc = new TextEncoder();
const dec = new TextDecoder();
const ENCODED = /^([A-Za-z0-9_-]{43})\.([A-Za-z0-9_-]{22})$/;
const APP_LINK = 'opentune://connect/invite#';
const INFO = 'OpenTune connect invite v2';
const CODE = 'OpenTune connect code v3';
const COMMIT = 'OpenTune connect commit v3';
const NONCE = 'connect/nonce';
const REVEAL = 'connect/reveal';
const OUTDATED = 'connect/outdated';
export const NONCE_SIZE = 16;
/**
 * How many offers one knock answers (a group's devices that are on, each with one). Anyone with the invite can
 * offer too, and each offer answered is one more code they could choose to reveal. As ConnectDoor.MAX_OFFERS.
 */
export const MAX_OFFERS = 3;
const KNOCK = 'connect/knock';
const OFFER = 'connect/offer';
const ANSWER = 'connect/answer';
const GROUP = 'connect/group';
/** How long a device knocks before giving up: the others may be asleep, or the person slow to let it in. */
export const KNOCK_MS = 180_000;
const RESEND_MS = 3_000;
const ecdh = { name: 'ECDH', namedCurve: 'P-256' } as const;

const relays: TransportFactory = (filter, onEvent, onConnected) => new RelayPool(CONNECT_RELAYS, filter, onEvent, onConnected);

const concat = (...parts: Uint8Array[]): Uint8Array => {
  const out = new Uint8Array(parts.reduce((n, p) => n + p.length, 0));
  let at = 0;
  for (const p of parts) {
    out.set(p, at);
    at += p.length;
  }
  return out;
};
const sha256 = async (...parts: Uint8Array[]) => new Uint8Array(await crypto.subtle.digest('SHA-256', concat(...parts) as BufferSource));

/** Equal bytes, without saying how far they matched. */
function sameBytes(a: Uint8Array, b: Uint8Array): boolean {
  if (a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a[i]! ^ b[i]!;
  return diff === 0;
}

/**
 * A way into a person's Connect group that doesn't carry the group's secret, as
 * ConnectInvite.kt on the phone: a link sent to another device, or what the YouTube
 * account keeps. A new device knocks at its door with one-use P-256 and ML-KEM-768 keys;
 * a device of the group offers its own keys back, both show a six-digit code of the two,
 * and once the person lets the device in there, the secret goes to it sealed under both.
 *
 * A device only takes a secret that matches the invite: a link carries a commitment to the
 * group's secret ([commit]); the account's invite is the one the secret derives ([accountEpoch]).
 */
export class ConnectInvite {
  private constructor(
    readonly token: Uint8Array,
    readonly tag: string,
    /** A link's commitment to the group's secret; null for the account's invite. */
    readonly commit: Uint8Array | null,
    /** Which of the account's invites this is; null for a link. */
    readonly accountEpoch: number | null,
  ) {}

  static async of(token: Uint8Array, commit: Uint8Array | null = null, accountEpoch: number | null = null): Promise<ConnectInvite> {
    if (token.length !== 32 || (commit && commit.length !== 16)) throw new Error('Not an invite');
    return new ConnectInvite(token, toHex(await hkdf(token, 'opentune/connect/invite/tag', 16)), commit, accountEpoch);
  }

  /** A new link's invite into [group]. */
  static async generate(group: ConnectGroup): Promise<ConnectInvite> {
    const bare = await ConnectInvite.of(crypto.getRandomValues(new Uint8Array(32)));
    return ConnectInvite.of(bare.token, await commitFor(group, bare));
  }

  /** The invite the YouTube account keeps for [group]: the same on each of its devices; a new [epoch] makes another. */
  static async forAccount(group: ConnectGroup, epoch = 0): Promise<ConnectInvite> {
    const info = epoch === 0 ? 'opentune/connect/account-invite' : `opentune/connect/account-invite/${epoch}`;
    return ConnectInvite.of(await hkdf(group.secret, info, 32), null, epoch);
  }

  /** The account's invite as its playlist keeps it, or null. */
  static async ofAccount(bare: string, epoch: number): Promise<ConnectInvite | null> {
    try {
      return await ConnectInvite.of(fromBase64Url(bare), null, epoch);
    } catch {
      return null;
    }
  }

  /** The invite's text (bytes, a dot, the commitment) from its link (the app's or the web player's); null for anything else. */
  static parse(text: string | null | undefined): string | null {
    const value = text?.trim();
    if (!value) return null;
    let raw: string;
    if (value.startsWith(APP_LINK)) raw = value.slice(APP_LINK.length);
    else if (value.startsWith(WEB_PLAYER)) raw = /[?&#]invite=([A-Za-z0-9_-]{43}\.[A-Za-z0-9_-]{22})/.exec(value)?.[1] ?? '';
    else return null;
    return ENCODED.test(raw) ? raw : null;
  }

  static async fromText(text: string | null | undefined): Promise<ConnectInvite | null> {
    const raw = ConnectInvite.parse(text);
    const m = raw ? ENCODED.exec(raw) : null;
    if (!m) return null;
    try {
      return await ConnectInvite.of(fromBase64Url(m[1]!), fromBase64Url(m[2]!));
    } catch {
      return null;
    }
  }

  /** The invite's bytes alone, as the account keeps them. */
  get bare(): string {
    return toBase64Url(this.token);
  }
  /** The invite as a link carries it. */
  get encoded(): string {
    return this.bare + (this.commit ? `.${toBase64Url(this.commit)}` : '');
  }
  get appLink(): string {
    return `${APP_LINK}${this.encoded}`;
  }
  get webLink(): string {
    return `${WEB_PLAYER}#/settings/devices?invite=${this.encoded}`;
  }

  /** Whether [group] is the one this invite leads to: anything else answering is someone else's. */
  async leadsTo(group: ConnectGroup): Promise<boolean> {
    if (this.commit) return sameBytes(await commitFor(group, this), this.commit);
    if (this.accountEpoch !== null) return sameBytes((await ConnectInvite.forAccount(group, this.accountEpoch)).token, this.token);
    return false;
  }

  /** The key knocks and answers are sealed in, so the relays don't see who knocks. */
  async doorKey(): Promise<CryptoKey> {
    const raw = await hkdf(this.token, 'opentune/connect/invite/door', 32);
    const key = await crypto.subtle.importKey('raw', raw as BufferSource, 'AES-GCM', false, ['encrypt', 'decrypt']);
    raw.fill(0);
    return key;
  }
}

/** The commitment a link into [group] carries: 16 bytes the group's secret derives for the invite. */
export const commitFor = (group: ConnectGroup, invite: ConnectInvite) => hkdf(group.secret, `opentune/connect/invite-commit/${invite.tag}`, 16);

/** A device knocking: its name and the one-use keys the answer is sealed for. */
export interface Knock {
  id: string;
  name: string;
  ecdh: Uint8Array;
  kem: Uint8Array;
}

/** The knock as a whole: its id and both its keys, so another knock under the same id is another one (Knock.key). */
export const knockKey = async (k: Knock) => `${k.id}|${toBase64Url(k.ecdh)}|${toBase64Url(await sha256(k.kem))}`;

/**
 * What a knock got: the group, the name of the device that let this one in, and the groups it knows were
 * left because their secret got out (tags): nothing is said under those on the way in.
 */
export interface Joined {
  group: ConnectGroup;
  by: string;
  left: string[];
}

/** A group's tag, as a presence's or an answer's `left` names it. */
const GROUP_TAG = /^[0-9a-f]{32}$/;
/** How many left groups an answer names (the newest), as a presence does. */
const MAX_LEFT = 8;

/** A device of the group offering to let this one in: its name, and the code both screens show. */
export interface KnockOffer {
  by: string;
  code: string;
}

/** A device knocking at a door of this one, waiting for the person: [decide] lets it in, or not. */
export interface KnockRequest {
  id: string;
  name: string;
  code: string;
  decide: (letIn: boolean) => void;
}

/** The six digits both screens show, from both sides' keys and both nonces (ConnectDoor.code). */
export async function code(
  knockEcdh: Uint8Array, knockKem: Uint8Array, answerEcdh: Uint8Array, cipherText: Uint8Array, id: string,
  knockNonce: Uint8Array, offerNonce: Uint8Array,
): Promise<string> {
  const d = await sha256(enc.encode(CODE), knockEcdh, await sha256(knockKem), answerEcdh, await sha256(cipherText), enc.encode(id), knockNonce, offerNonce);
  const n = ((d[0]! << 24) >>> 0) + (d[1]! << 16) + (d[2]! << 8) + d[3]!;
  return String(n % 1_000_000).padStart(6, '0');
}

/** What an offer commits to before it hears the knocking device's nonce: its keys and its own nonce (ConnectDoor.commitment). */
export const commitment = async (answerEcdh: Uint8Array, cipherText: Uint8Array, nonce: Uint8Array) =>
  sha256(enc.encode(COMMIT), answerEcdh, await sha256(cipherText), nonce);

/**
 * The key the group's secret is sealed in: HKDF-SHA256 with the knock's P-256 key then the answer's
 * as salt, over ECDH's x, ML-KEM's secret and the invite, its info binding the knock's ML-KEM key,
 * the ciphertext and the knock's id (ConnectDoor.groupKey).
 */
export async function groupKey(
  mine: CryptoKey, theirs: Uint8Array, knocker: Uint8Array, answerer: Uint8Array,
  kemSecret: Uint8Array, knockKem: Uint8Array, cipherText: Uint8Array, id: string, invite: ConnectInvite,
): Promise<CryptoKey> {
  if (theirs.length !== 65 || theirs[0] !== 4) throw new Error('Not a P-256 public key');
  const other = await crypto.subtle.importKey('raw', theirs as BufferSource, ecdh, false, []);
  const bits = new Uint8Array(await crypto.subtle.deriveBits({ name: 'ECDH', public: other }, mine, 256));
  const input = concat(bits, kemSecret, invite.token);
  const ikm = await crypto.subtle.importKey('raw', input as BufferSource, 'HKDF', false, ['deriveKey']);
  bits.fill(0);
  input.fill(0);
  const info = concat(enc.encode(INFO), await sha256(knockKem), await sha256(cipherText), enc.encode(id));
  return crypto.subtle.deriveKey(
    { name: 'HKDF', hash: 'SHA-256', salt: concat(knocker, answerer) as BufferSource, info: info as BufferSource },
    ikm, { name: 'AES-GCM', length: 256 }, false, ['encrypt', 'decrypt'],
  );
}

type Field = 'k' | 'o' | 'a' | 'n' | 'r' | 'x';

async function seal(invite: ConnectInvite, field: Field, value: unknown, purpose: string): Promise<string> {
  const sealed = await shareSeal(await invite.doorKey(), enc.encode(JSON.stringify(value)), purpose);
  return JSON.stringify({ [field]: toBase64Url(sealed) });
}

async function open(invite: ConnectInvite, content: string, field: Field, purpose: string): Promise<Record<string, unknown> | null> {
  try {
    const sealed = (JSON.parse(content) as Record<string, unknown>)[field];
    if (typeof sealed !== 'string') return null;
    const value = JSON.parse(dec.decode(await shareOpen(await invite.doorKey(), fromBase64Url(sealed), purpose))) as unknown;
    return value && typeof value === 'object' ? (value as Record<string, unknown>) : null;
  } catch {
    return null;
  }
}

const text = (o: Record<string, unknown>, name: string): string | null => (typeof o[name] === 'string' ? (o[name] as string) : null);
const bytes = (o: Record<string, unknown>, name: string): Uint8Array | null => {
  const t = text(o, name);
  if (t === null) return null;
  try {
    return fromBase64Url(t);
  } catch {
    return null;
  }
};
const isEcdh = (b: Uint8Array | null): b is Uint8Array => !!b && b.length === 65 && b[0] === 4;

/** The knock in an event's [content] at [invite]'s door, or null for anything else. */
export async function readKnock(invite: ConnectInvite, content: string): Promise<Knock | null> {
  const o = await open(invite, content, 'k', KNOCK);
  if (!o) return null;
  const id = text(o, 'id');
  const e = bytes(o, 'e');
  const m = bytes(o, 'm');
  if (!id || id.length < 16 || id.length > 64 || !isEcdh(e) || !m || m.length !== AdmitKem.PUBLIC_SIZE) return null;
  return { id, name: (text(o, 'name') ?? '').slice(0, 60), ecdh: e, kem: m };
}

/** What [Offer.reveal] gave: the code, the reveal event, and whether this was the first time. */
export interface Revealed {
  code: string;
  event: NostrEvent;
  first: boolean;
}

/**
 * A device of the group's offer to a knock: the offer event now, the reveal and the code once the knocking
 * device's nonce comes ([reveal]: the first nonce is the one), and the answer once the person lets it in.
 */
export interface Offer {
  knock: Knock;
  offer: NostrEvent;
  ecdh: Uint8Array;
  code: () => string | null;
  reveal: (nonce: Uint8Array) => Promise<Revealed | null>;
  answer: () => Promise<NostrEvent | null>;
}

export async function offer(invite: ConnectInvite, knock: Knock, group: ConnectGroup, myName: string, signer: Uint8Array, left: string[] = []): Promise<Offer | null> {
  const made = AdmitKem.encapsulate(knock.kem);
  if (!made) return null;
  const pair = await crypto.subtle.generateKey(ecdh, false, ['deriveBits']);
  const mine = new Uint8Array(await crypto.subtle.exportKey('raw', pair.publicKey));
  const nonce = crypto.getRandomValues(new Uint8Array(NONCE_SIZE));
  const fields = { to: knock.id, name: myName, e: toBase64Url(mine), c: toBase64Url(made.cipherText) };
  const h = await commitment(mine, made.cipherText, nonce);
  const offerEvent = await signedEvent(signer, KIND, [['t', invite.tag]], await seal(invite, 'o', { ...fields, h: toBase64Url(h) }, OFFER));
  let heard: Uint8Array | null = null;
  let revealed: Promise<{ code: string; event: NostrEvent }> | null = null;
  let shown: string | null = null;
  const reveal = async (theirs: Uint8Array): Promise<Revealed | null> => {
    if (heard) {
      if (!sameBytes(heard, theirs) || !revealed) return null;
      const r = await revealed;
      return { ...r, first: false };
    }
    heard = theirs.slice();
    revealed = (async () => ({
      code: await code(knock.ecdh, knock.kem, mine, made.cipherText, knock.id, theirs, nonce),
      event: await signedEvent(signer, KIND, [['t', invite.tag]], await seal(invite, 'r', { to: knock.id, e: toBase64Url(mine), n: toBase64Url(nonce) }, REVEAL)),
    }))();
    const r = await revealed;
    shown = r.code;
    return { ...r, first: true };
  };
  let answered: Promise<NostrEvent | null> | null = null;
  const answer = () => {
    // None before the code was shown.
    if (!shown) return Promise.resolve(null);
    return (answered ??= (async () => {
      try {
        const key = await groupKey(pair.privateKey, knock.ecdh, knock.ecdh, mine, made.secret, knock.kem, made.cipherText, knock.id, invite);
        const s = await shareSeal(key, group.secret, GROUP);
        return await signedEvent(signer, KIND, [['t', invite.tag]], await seal(invite, 'a', { ...fields, l: left.filter((t) => GROUP_TAG.test(t) && t !== group.tag).slice(-MAX_LEFT), s: toBase64Url(s) }, ANSWER));
      } catch {
        return null;
      } finally {
        made.secret.fill(0);
      }
    })());
  };
  return { knock, offer: offerEvent, ecdh: mine, code: () => shown, reveal, answer };
}

/** A knocking device's nonce for one offer: the knock, the offer it's for (its P-256 key), the nonce. */
export interface Nonce {
  id: string;
  of: Uint8Array;
  n: Uint8Array;
}

/** The nonce in an event's [content] at [invite]'s door, or null for anything else. */
export async function readNonce(invite: ConnectInvite, content: string): Promise<Nonce | null> {
  const o = await open(invite, content, 'n', NONCE);
  if (!o) return null;
  const id = text(o, 'id');
  const of = bytes(o, 'e');
  const n = bytes(o, 'n');
  if (!id || id.length < 16 || id.length > 64 || !isEcdh(of) || !n || n.length !== NONCE_SIZE) return null;
  return { id, of, n };
}

/** Tells the device behind [knock] that [invite] leads to a group this device is no longer in. */
export async function outdated(invite: ConnectInvite, knock: Knock, signer: Uint8Array): Promise<NostrEvent> {
  return signedEvent(signer, KIND, [['t', invite.tag]], await seal(invite, 'x', { to: knock.id }, OUTDATED));
}

/** An offer heard: who, its keys and commitment, the Nostr key it came from, this device's nonce for it, its code once revealed. */
export interface Offered {
  by: string;
  e: Uint8Array;
  c: Uint8Array;
  h: Uint8Array;
  from: string;
  n: Uint8Array;
  code: string | null;
}

/** A knock made: what's sent, the one-use keys only this device holds, and the offers it heard (by their P-256 key). */
export interface Knocking {
  id: string;
  ecdh: CryptoKeyPair;
  ecdhPublic: Uint8Array;
  kem: AdmitKem;
  content: string;
  offers: Map<string, Offered>;
  shown: Set<string>;
  /** A fresh nonce for each offer (fixed ones in tests). */
  nonces: () => Uint8Array;
  /** Whether a device said the invite leads to a group it's no longer in. */
  outdated: boolean;
}

/** A knock; [keys] (an ECDH pair, its public key, an ML-KEM pair, an id, and the nonces) for tests. */
export async function knocking(
  invite: ConnectInvite, myName: string,
  keys?: { pair: CryptoKeyPair; pub: Uint8Array; kem: AdmitKem; id: string; nonces?: () => Uint8Array },
): Promise<Knocking> {
  const id = keys?.id ?? toBase64Url(crypto.getRandomValues(new Uint8Array(16)));
  const pair = keys?.pair ?? (await crypto.subtle.generateKey(ecdh, false, ['deriveBits']));
  const pub = keys?.pub ?? new Uint8Array(await crypto.subtle.exportKey('raw', pair.publicKey));
  const kem = keys?.kem ?? AdmitKem.generate();
  const content = await seal(invite, 'k', { id, name: myName, e: toBase64Url(pub), m: toBase64Url(kem.publicKey) }, KNOCK);
  const nonces = keys?.nonces ?? (() => crypto.getRandomValues(new Uint8Array(NONCE_SIZE)));
  return { id, ecdh: pair, ecdhPublic: pub, kem, content, offers: new Map(), shown: new Set(), nonces, outdated: false };
}

/**
 * An offer to [knock] in [event]: the nonce event to send back for it, signed by [signer] (the same nonce
 * again for an offer heard before); null for anything else.
 */
export async function readOffer(invite: ConnectInvite, knock: Knocking, event: NostrEvent, signer: Uint8Array): Promise<NostrEvent | null> {
  const o = await open(invite, event.content, 'o', OFFER);
  if (!o || text(o, 'to') !== knock.id) return null;
  const e = bytes(o, 'e');
  const c = bytes(o, 'c');
  const h = bytes(o, 'h');
  if (!isEcdh(e) || !c || c.length !== AdmitKem.CIPHERTEXT_SIZE || !h || h.length !== 32) return null;
  const key = toBase64Url(e);
  let offered = knock.offers.get(key);
  // A few offers at most: each one answered is a code someone could pick to show, out of all they sent.
  if (!offered && knock.offers.size >= MAX_OFFERS) return null;
  if (!offered) {
    offered = { by: (text(o, 'name') ?? '').slice(0, 60), e, c, h, from: event.pubkey, n: knock.nonces(), code: null };
    knock.offers.set(key, offered);
  }
  // Another offer under a key heard before (someone replaying it, changed): not answered.
  if (offered.from !== event.pubkey || !sameBytes(offered.c, c) || !sameBytes(offered.h, h)) return null;
  return signedEvent(signer, KIND, [['t', invite.tag]], await seal(invite, 'n', { id: knock.id, e: key, n: toBase64Url(offered.n) }, NONCE));
}

/** A reveal for [knock] in [event]: the offer's code to show once its commitment checks; null for anything else. */
export async function readReveal(invite: ConnectInvite, knock: Knocking, event: NostrEvent): Promise<KnockOffer | null> {
  const o = await open(invite, event.content, 'r', REVEAL);
  if (!o || text(o, 'to') !== knock.id) return null;
  const offered = knock.offers.get(text(o, 'e') ?? '');
  const n = bytes(o, 'n');
  if (!offered || offered.from !== event.pubkey || !n || n.length !== NONCE_SIZE) return null;
  if (!sameBytes(await commitment(offered.e, offered.c, n), offered.h)) return null;
  const shown = await code(knock.ecdhPublic, knock.kem.publicKey, offered.e, offered.c, knock.id, offered.n, n);
  offered.code = shown;
  knock.shown.add(shown);
  return { by: offered.by, code: shown };
}

/** Whether [event] says, to [knock], that the invite leads to a group the device answering is no longer in. */
export async function readOutdated(invite: ConnectInvite, knock: Knocking, event: NostrEvent): Promise<boolean> {
  const o = await open(invite, event.content, 'x', OUTDATED);
  return !!o && text(o, 'to') === knock.id;
}

/**
 * The group in an answer to [knock] in [event], or null for anything else: an answer from a device whose
 * code this device didn't show, or whose group isn't the one [invite] leads to.
 */
export async function readAnswer(invite: ConnectInvite, knock: Knocking, event: NostrEvent): Promise<Joined | null> {
  const o = await open(invite, event.content, 'a', ANSWER);
  if (!o || text(o, 'to') !== knock.id) return null;
  const theirs = bytes(o, 'e');
  const c = bytes(o, 'c');
  const s = bytes(o, 's');
  if (!isEcdh(theirs) || !c || !s) return null;
  // Only from the device whose code the person was shown.
  const offered = knock.offers.get(toBase64Url(theirs));
  if (!offered?.code || offered.from !== event.pubkey || !sameBytes(offered.c, c) || !knock.shown.has(offered.code)) return null;
  const kemSecret = knock.kem.open(c);
  if (!kemSecret) return null;
  try {
    const key = await groupKey(knock.ecdh.privateKey, theirs, knock.ecdhPublic, theirs, kemSecret, knock.kem.publicKey, c, knock.id, invite);
    const group = await ConnectGroup.of(await shareOpen(key, s, GROUP));
    // Someone else holding the invite can answer too, with a group of their own: not taken.
    if (!(await invite.leadsTo(group))) return null;
    const named = Array.isArray(o.l) ? o.l.filter((t): t is string => typeof t === 'string' && GROUP_TAG.test(t) && t !== group.tag) : [];
    return { group, by: (text(o, 'name') ?? '').slice(0, 60), left: named.slice(-MAX_LEFT) };
  } catch {
    return null;
  } finally {
    kemSecret.fill(0);
  }
}

const filter = (tags: string[]) => ({ kinds: [KIND], '#t': tags, since: Math.floor(Date.now() / 1000) - 10 });

/**
 * A new device's side: knocks at [invite]'s door until a device of the group lets it in, for up
 * to [waitMs]. Each offer is told to [offered] (its code for the screen). The group and who let
 * this one in, or null when nobody did (or [signal] gave up).
 */
export async function knock(
  invite: ConnectInvite, myName: string, offered: (o: KnockOffer) => void = () => {},
  transport: TransportFactory = relays, waitMs = KNOCK_MS, signal?: AbortSignal,
  /** Told when a device of the group says the link leads to a group it's no longer in. */
  outdated: () => void = () => {},
): Promise<Joined | null> {
  const made = await knocking(invite, myName);
  const signer = newPrivateKey();
  let done: (j: Joined | null) => void = () => {};
  const result = new Promise<Joined | null>((resolve) => (done = resolve));
  const told = new Set<string>();
  let pool: Transport | null = null;
  pool = transport(filter([invite.tag]), (e) => {
    void (async () => {
      // An offer: this browser's nonce for it goes back (again for one heard before, in case it was lost).
      const nonce = await readOffer(invite, made, e, signer);
      if (nonce) {
        pool?.publish(nonce);
        return;
      }
      const o = await readReveal(invite, made, e);
      if (o) {
        if (!told.has(o.code)) {
          told.add(o.code);
          offered(o);
        }
        return;
      }
      if (await readOutdated(invite, made, e)) {
        if (!made.outdated) {
          made.outdated = true;
          outdated();
        }
        return;
      }
      const j = await readAnswer(invite, made, e);
      if (j) done(j);
    })();
  }, () => {});
  pool.start();
  const send = async () => pool.publish(await signedEvent(signer, KIND, [['t', invite.tag]], made.content));
  void send();
  const resend = setInterval(() => void send(), RESEND_MS);
  const timeout = setTimeout(() => done(null), waitMs);
  signal?.addEventListener('abort', () => done(null));
  try {
    return await result;
  } finally {
    clearInterval(resend);
    clearTimeout(timeout);
    pool.close();
  }
}

/** One new knock a door every this long, so many waiting for the person, so many a door an hour (ConnectDoors). */
export const NEW_EVERY_MS = 5_000;
export const MAX_WAITING = 3;
export const MAX_AN_HOUR = 20;
/** So many new knocks an hour from one Nostr key, one of them waiting at a time. */
export const MAX_FROM_AN_HOUR = 3;
/** How long an offer waits for the person, and an answer is said again, before it's dropped. */
export const KEPT_MS = 5 * 60_000;
const HOUR_MS = 3_600_000;

interface Waiting { invite: ConnectInvite; offer: Offer; from: string; at: number; answered: boolean }

/**
 * Answers knocks at the doors of [invites]: a new knock gets an offer; once its device's nonce comes, the
 * reveal, and [ask] puts it to the person with the code. Let in, [allow] checks it once more (a link lets
 * one device in) and it gets the secret. A knock or nonce said again gets the same offer, reveal or answer.
 * Knocks are told apart by their id and both keys, the rest of an exchange is taken only from the Nostr key
 * that knocked, and they're limited as ConnectDoors.kt's are. A knock at a link that leads to a group this
 * browser is no longer in is told so.
 */
export class ConnectDoors {
  private pool: Transport | null = null;
  /** By knockKey. */
  private readonly waiting = new Map<string, Waiting>();
  private readonly refused = new Set<string>();
  private readonly making = new Set<string>();
  private readonly newAt = new Map<string, number[]>();
  private readonly fromAt = new Map<string, number[]>();
  private readonly toldOutdated = new Set<string>();
  private readonly signer = newPrivateKey();
  /** The groups this browser knows were left because their secret got out: told to the device let in. */
  left: () => string[] = () => [];

  constructor(
    private readonly invites: () => ConnectInvite[],
    private readonly group: () => Promise<ConnectGroup | null>,
    private readonly myName: () => string,
    private readonly ask: (invite: ConnectInvite, request: KnockRequest) => void,
    private readonly allow: (invite: ConnectInvite, knock: Knock) => boolean = () => true,
    private readonly letIn: (invite: ConnectInvite, knock: Knock) => void = () => {},
    private readonly transport: TransportFactory = relays,
    private readonly clock: () => number = Date.now,
    /** False only in tests: someone else's door, answering with a group the invite doesn't lead to. */
    private readonly checksGroup = true,
  ) {}

  /** Listens at the doors of the invites as they are now; again after they change. */
  open(): void {
    this.close();
    const tags = this.invites().map((i) => i.tag);
    if (!tags.length) return;
    const pool = this.transport(filter(tags), (e) => void this.handle(e), () => {});
    this.pool = pool;
    pool.start();
  }

  close(): void {
    this.pool?.close();
    this.pool = null;
  }

  private async handle(e: NostrEvent): Promise<void> {
    const tag = e.tags.find((t) => t[0] === 't')?.[1];
    const invite = this.invites().find((i) => i.tag === tag);
    if (!this.pool || !invite) return;
    const knock = await readKnock(invite, e.content);
    if (knock) return this.knocked(invite, knock, e.pubkey);
    const n = await readNonce(invite, e.content);
    if (n) return this.nonce(n, e.pubkey);
  }

  private async knocked(invite: ConnectInvite, knock: Knock, from: string): Promise<void> {
    const pool = this.pool;
    if (!pool) return;
    const key = await knockKey(knock);
    const now = this.clock();
    this.prune(now);
    if (this.refused.has(key) || this.making.has(key)) return;
    const again = this.waiting.get(key);
    if (again) {
      if (again.from !== from) return;
      const event = again.answered ? await again.offer.answer() : again.offer.offer;
      if (event) pool.publish(event);
      return;
    }
    this.making.add(key);
    try {
      const group = await this.group();
      if (!group) return;
      // A link made before the group's secret changed: it can't let anyone in, and the device is told why.
      if (this.checksGroup && !(await invite.leadsTo(group))) {
        if (!this.toldOutdated.has(key)) {
          this.toldOutdated.add(key);
          pool.publish(await outdated(invite, knock, this.signer));
        }
        return;
      }
      if (!this.admitNew(invite, from, now) || !this.allow(invite, knock)) return;
      const made = await offer(invite, knock, group, this.myName(), this.signer, this.left());
      if (!made) return;
      this.waiting.set(key, { invite, offer: made, from, at: now, answered: false });
      pool.publish(made.offer);
    } finally {
      this.making.delete(key);
    }
  }

  /** A knocking device's nonce for an offer of this browser's: the reveal goes back, and the first time the person is asked. */
  private async nonce(n: Nonce, from: string): Promise<void> {
    const found = [...this.waiting].find(([, w]) => w.offer.knock.id === n.id && sameBytes(w.offer.ecdh, n.of));
    if (!found) return;
    const [key, w] = found;
    // Only from the device that knocked.
    if (w.from !== from) return;
    const revealed = await w.offer.reveal(n.n);
    if (!revealed) return;
    this.pool?.publish(revealed.event);
    const knock = w.offer.knock;
    if (revealed.first) this.ask(w.invite, { id: knock.id, name: knock.name, code: revealed.code, decide: (yes) => void this.decide(key, yes) });
  }

  /** Whether a new knock at [invite]'s door from [from] is heard now, by the limits; counted if it is. */
  private admitNew(invite: ConnectInvite, from: string, now: number): boolean {
    const open = [...this.waiting.values()].filter((w) => !w.answered);
    if (open.length >= MAX_WAITING) return false;
    // One key's knocks: one waiting at a time, a few an hour, before they count against the door's.
    if (open.some((w) => w.from === from)) return false;
    const mine = (this.fromAt.get(from) ?? []).filter((t) => now - t <= HOUR_MS);
    if (mine.length >= MAX_FROM_AN_HOUR) return false;
    const times = (this.newAt.get(invite.tag) ?? []).filter((t) => now - t <= HOUR_MS);
    this.newAt.set(invite.tag, times);
    const last = times[times.length - 1];
    if (times.length >= MAX_AN_HOUR || (last !== undefined && now - last < NEW_EVERY_MS)) return false;
    times.push(now);
    mine.push(now);
    this.fromAt.set(from, mine);
    return true;
  }

  private prune(now: number): void {
    for (const [key, w] of this.waiting) if (now - w.at > KEPT_MS) this.waiting.delete(key);
    if (this.refused.size > 64) this.refused.clear();
    if (this.toldOutdated.size > 64) this.toldOutdated.clear();
    for (const [key, times] of this.fromAt) if (!times.length || now - times[times.length - 1]! > HOUR_MS) this.fromAt.delete(key);
    while (this.fromAt.size > 256) this.fromAt.delete(this.fromAt.keys().next().value!);
  }

  private async decide(key: string, yes: boolean): Promise<void> {
    const w = this.waiting.get(key);
    if (!w || w.answered) return;
    if (!yes || !this.allow(w.invite, w.offer.knock)) {
      this.waiting.delete(key);
      this.refused.add(key);
      return;
    }
    const event = await w.offer.answer();
    if (!event) return;
    w.answered = true;
    this.letIn(w.invite, w.offer.knock);
    this.pool?.publish(event);
  }
}
