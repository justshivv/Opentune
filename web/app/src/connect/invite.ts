import { fromBase64Url, shareOpen, shareSeal, toBase64Url } from '@opentune/shared/share';
import { AdmitKem, newPrivateKey, toHex } from '@/together/crypto';
import { RelayPool, signedEvent, type NostrEvent } from '@/together/nostr';
import { RELAYS, type Transport, type TransportFactory } from '@/together/session';
import { ConnectGroup, hkdf, WEB_PLAYER } from './group';

/** Connect's event kind (session.ts): knocks and answers ride on the same one. */
const KIND = 21421;
const enc = new TextEncoder();
const dec = new TextDecoder();
const ENCODED = /^[A-Za-z0-9_-]{43}$/;
const APP_LINK = 'opentune://connect/invite#';
const INFO = 'OpenTune connect invite v1';
const KNOCK = 'connect/knock';
const ANSWER = 'connect/answer';
const GROUP = 'connect/group';
/** How long a device knocks before giving up: the others may be asleep. */
export const KNOCK_MS = 90_000;
const RESEND_MS = 3_000;
const ecdh = { name: 'ECDH', namedCurve: 'P-256' } as const;

const relays: TransportFactory = (filter, onEvent, onConnected) => new RelayPool(RELAYS, filter, onEvent, onConnected);

/**
 * A way into a person's Connect group that doesn't carry the group's secret, as
 * ConnectInvite.kt on the phone: a link sent to another device, or what the YouTube
 * account keeps. A new device knocks at its door with one-use P-256 and ML-KEM-768 keys;
 * a device of the group answers with the secret sealed under both.
 */
export class ConnectInvite {
  private constructor(
    readonly token: Uint8Array,
    readonly tag: string,
  ) {}

  static async of(token: Uint8Array): Promise<ConnectInvite> {
    if (token.length !== 32) throw new Error('An invite is 32 bytes');
    return new ConnectInvite(token, toHex(await hkdf(token, 'opentune/connect/invite/tag', 16)));
  }

  static generate(): Promise<ConnectInvite> {
    return ConnectInvite.of(crypto.getRandomValues(new Uint8Array(32)));
  }

  /** The invite the YouTube account keeps for [group]: the same on each of its devices, and the secret isn't in it. */
  static async forAccount(group: ConnectGroup): Promise<ConnectInvite> {
    return ConnectInvite.of(await hkdf(group.secret, 'opentune/connect/account-invite', 32));
  }

  /** The invite's bytes, base64url, from its link (the app's or the web player's); null for anything else. */
  static parse(text: string | null | undefined): string | null {
    const value = text?.trim();
    if (!value) return null;
    let raw: string;
    if (value.startsWith(APP_LINK)) raw = value.slice(APP_LINK.length);
    else if (value.startsWith(WEB_PLAYER)) raw = /[?&#]invite=([A-Za-z0-9_-]{43})/.exec(value)?.[1] ?? '';
    else return null;
    return ENCODED.test(raw) ? raw : null;
  }

  static async fromText(text: string | null | undefined): Promise<ConnectInvite | null> {
    const raw = ConnectInvite.parse(text);
    return raw ? ConnectInvite.of(fromBase64Url(raw)) : null;
  }

  get encoded(): string {
    return toBase64Url(this.token);
  }
  get appLink(): string {
    return `${APP_LINK}${this.encoded}`;
  }
  get webLink(): string {
    return `${WEB_PLAYER}#/settings/devices?invite=${this.encoded}`;
  }

  /** The key knocks and answers are sealed in, so the relays don't see who knocks. */
  async doorKey(): Promise<CryptoKey> {
    const raw = await hkdf(this.token, 'opentune/connect/invite/door', 32);
    const key = await crypto.subtle.importKey('raw', raw as BufferSource, 'AES-GCM', false, ['encrypt', 'decrypt']);
    raw.fill(0);
    return key;
  }
}

/** A device knocking: its name and the one-use keys the answer is sealed for. */
export interface Knock {
  id: string;
  name: string;
  ecdh: Uint8Array;
  kem: Uint8Array;
}

/** What a knock got: the group, and the name of the device that let this one in. */
export interface Joined {
  group: ConnectGroup;
  by: string;
}

/**
 * The key the group's secret is sealed in: HKDF-SHA256 with the knock's P-256 key then the
 * answer's as salt, over ECDH's x, ML-KEM's secret and the invite (ConnectDoor.groupKey).
 */
export async function groupKey(
  mine: CryptoKey, theirs: Uint8Array, knocker: Uint8Array, answerer: Uint8Array, kemSecret: Uint8Array, invite: ConnectInvite,
): Promise<CryptoKey> {
  if (theirs.length !== 65 || theirs[0] !== 4) throw new Error('Not a P-256 public key');
  const other = await crypto.subtle.importKey('raw', theirs as BufferSource, ecdh, false, []);
  const bits = new Uint8Array(await crypto.subtle.deriveBits({ name: 'ECDH', public: other }, mine, 256));
  const input = new Uint8Array(bits.length + kemSecret.length + invite.token.length);
  input.set(bits);
  input.set(kemSecret, bits.length);
  input.set(invite.token, bits.length + kemSecret.length);
  const ikm = await crypto.subtle.importKey('raw', input as BufferSource, 'HKDF', false, ['deriveKey']);
  bits.fill(0);
  input.fill(0);
  const salt = new Uint8Array(knocker.length + answerer.length);
  salt.set(knocker);
  salt.set(answerer, knocker.length);
  return crypto.subtle.deriveKey({ name: 'HKDF', hash: 'SHA-256', salt, info: enc.encode(INFO) }, ikm, { name: 'AES-GCM', length: 256 }, false, ['encrypt', 'decrypt']);
}

async function seal(invite: ConnectInvite, field: 'k' | 'a', value: unknown, purpose: string): Promise<string> {
  const sealed = await shareSeal(await invite.doorKey(), enc.encode(JSON.stringify(value)), purpose);
  return JSON.stringify({ [field]: toBase64Url(sealed) });
}

async function open(invite: ConnectInvite, content: string, field: 'k' | 'a', purpose: string): Promise<Record<string, unknown> | null> {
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

/** The knock in an event's [content] at [invite]'s door, or null for anything else. */
export async function readKnock(invite: ConnectInvite, content: string): Promise<Knock | null> {
  const o = await open(invite, content, 'k', KNOCK);
  if (!o) return null;
  const id = text(o, 'id');
  const e = bytes(o, 'e');
  const m = bytes(o, 'm');
  if (!id || id.length < 16 || id.length > 64 || !e || e.length !== 65 || e[0] !== 4 || !m || m.length !== AdmitKem.PUBLIC_SIZE) return null;
  return { id, name: (text(o, 'name') ?? '').slice(0, 60), ecdh: e, kem: m };
}

/** The answer letting [knock] into [group], as an event at [invite]'s door; null when its keys aren't usable. */
export async function answer(invite: ConnectInvite, knock: Knock, group: ConnectGroup, myName: string, signer: Uint8Array): Promise<NostrEvent | null> {
  const made = AdmitKem.encapsulate(knock.kem);
  if (!made) return null;
  try {
    const pair = await crypto.subtle.generateKey(ecdh, false, ['deriveBits']);
    const mine = new Uint8Array(await crypto.subtle.exportKey('raw', pair.publicKey));
    const key = await groupKey(pair.privateKey, knock.ecdh, knock.ecdh, mine, made.secret, invite);
    const sealed = await shareSeal(key, group.secret, GROUP);
    const content = await seal(invite, 'a', {
      to: knock.id, name: myName, e: toBase64Url(mine), c: toBase64Url(made.cipherText), s: toBase64Url(sealed),
    }, ANSWER);
    return signedEvent(signer, KIND, [['t', invite.tag]], content);
  } catch {
    return null;
  } finally {
    made.secret.fill(0);
  }
}

/** A knock made: what's sent, and the one-use keys only this device holds. */
export interface Knocking {
  id: string;
  ecdh: CryptoKeyPair;
  ecdhPublic: Uint8Array;
  kem: AdmitKem;
  content: string;
}

export async function knocking(invite: ConnectInvite, myName: string): Promise<Knocking> {
  const id = toBase64Url(crypto.getRandomValues(new Uint8Array(16)));
  const pair = await crypto.subtle.generateKey(ecdh, false, ['deriveBits']);
  const pub = new Uint8Array(await crypto.subtle.exportKey('raw', pair.publicKey));
  const kem = AdmitKem.generate();
  const content = await seal(invite, 'k', { id, name: myName, e: toBase64Url(pub), m: toBase64Url(kem.publicKey) }, KNOCK);
  return { id, ecdh: pair, ecdhPublic: pub, kem, content };
}

/** The group in an answer's [content] to [knock], or null for anything else. */
export async function readAnswer(invite: ConnectInvite, knock: Knocking, content: string): Promise<Joined | null> {
  const o = await open(invite, content, 'a', ANSWER);
  if (!o || text(o, 'to') !== knock.id) return null;
  const theirs = bytes(o, 'e');
  const c = bytes(o, 'c');
  const s = bytes(o, 's');
  if (!theirs || !c || !s) return null;
  const kemSecret = knock.kem.open(c);
  if (!kemSecret) return null;
  try {
    const key = await groupKey(knock.ecdh.privateKey, theirs, knock.ecdhPublic, theirs, kemSecret, invite);
    const secret = await shareOpen(key, s, GROUP);
    return { group: await ConnectGroup.of(secret), by: (text(o, 'name') ?? '').slice(0, 60) };
  } catch {
    return null;
  } finally {
    kemSecret.fill(0);
  }
}

const filter = (tags: string[]) => ({ kinds: [KIND], '#t': tags, since: Math.floor(Date.now() / 1000) - 10 });

/**
 * A new device's side: knocks at [invite]'s door until a device of the group answers,
 * for up to [waitMs]. The group and who let this one in, or null when nobody did.
 */
export async function knock(invite: ConnectInvite, myName: string, transport: TransportFactory = relays, waitMs = KNOCK_MS): Promise<Joined | null> {
  const made = await knocking(invite, myName);
  const signer = newPrivateKey();
  let done: (j: Joined | null) => void = () => {};
  const result = new Promise<Joined | null>((resolve) => (done = resolve));
  const pool = transport(filter([invite.tag]), (e) => {
    void readAnswer(invite, made, e.content).then((j) => j && done(j));
  }, () => {});
  pool.start();
  const send = async () => pool.publish(await signedEvent(signer, KIND, [['t', invite.tag]], made.content));
  void send();
  const resend = setInterval(() => void send(), RESEND_MS);
  const timeout = setTimeout(() => done(null), waitMs);
  try {
    return await result;
  } finally {
    clearInterval(resend);
    clearTimeout(timeout);
    pool.close();
  }
}

/**
 * Answers knocks at the doors of [invites]: [admit] decides each new knock; a knock said
 * again gets the same answer, so a device that missed it gets in without being let in twice.
 */
export class ConnectDoors {
  private pool: Transport | null = null;
  private readonly answered = new Map<string, NostrEvent>();
  private readonly signer = newPrivateKey();

  constructor(
    private readonly invites: () => ConnectInvite[],
    private readonly group: () => Promise<ConnectGroup | null>,
    private readonly myName: () => string,
    private readonly admit: (invite: ConnectInvite, knock: Knock) => boolean,
    private readonly transport: TransportFactory = relays,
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
    const pool = this.pool;
    const tag = e.tags.find((t) => t[0] === 't')?.[1];
    const invite = this.invites().find((i) => i.tag === tag);
    if (!pool || !invite) return;
    const knock = await readKnock(invite, e.content);
    if (!knock) return;
    const before = this.answered.get(knock.id);
    if (before) return void pool.publish(before);
    const group = await this.group();
    if (!group || !this.admit(invite, knock)) return;
    const event = await answer(invite, knock, group, this.myName(), this.signer);
    if (!event) return;
    this.answered.set(knock.id, event);
    if (this.answered.size > 32) this.answered.delete(this.answered.keys().next().value!);
    pool.publish(event);
  }
}
