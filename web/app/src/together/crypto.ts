import { schnorr, secp256k1 } from '@noble/curves/secp256k1.js';
import { ml_kem768 } from '@noble/post-quantum/ml-kem.js';

/*
 * The Android app's room crypto (RoomCode.kt, Schnorr.kt), byte for byte, so
 * a browser and a phone meet in the same room. A 12-character code names the
 * room; the relays' tag and the lobby key both come from it. Inside, messages
 * travel under a random room key the host hands to each person it lets in.
 */

/** No 0/O or 1/I, so a code read aloud or off a screen can't be misread. */
export const ALPHABET = '23456789ABCDEFGHJKLMNPQRSTUVWXYZ';
export const CODE_LENGTH = 12;
const ITERATIONS = 40_000;
const enc = new TextEncoder();
const dec = new TextDecoder();

export const toHex = (b: Uint8Array) => Array.from(b, (x) => x.toString(16).padStart(2, '0')).join('');
export function fromHex(s: string): Uint8Array {
  const out = new Uint8Array(s.length / 2);
  for (let i = 0; i < out.length; i++) out[i] = Number.parseInt(s.slice(i * 2, i * 2 + 2), 16);
  return out;
}
export const toBase64 = (b: Uint8Array) => btoa(String.fromCharCode(...b));
export const fromBase64 = (s: string) => Uint8Array.from(atob(s), (c) => c.charCodeAt(0));

export async function sha256(data: Uint8Array | string): Promise<Uint8Array> {
  const bytes = typeof data === 'string' ? enc.encode(data) : data;
  return new Uint8Array(await crypto.subtle.digest('SHA-256', bytes as BufferSource));
}

/** AES-GCM: base64(iv || ciphertext), with [tag] as associated data. */
export async function gcmSeal(key: CryptoKey, tag: string, plain: string): Promise<string> {
  const iv = crypto.getRandomValues(new Uint8Array(12));
  const sealed = new Uint8Array(await crypto.subtle.encrypt({ name: 'AES-GCM', iv, additionalData: enc.encode(tag) }, key, enc.encode(plain)));
  const all = new Uint8Array(12 + sealed.length);
  all.set(iv);
  all.set(sealed, 12);
  return toBase64(all);
}

export async function gcmOpen(key: CryptoKey, tag: string, sealed: string): Promise<string | null> {
  try {
    const all = fromBase64(sealed);
    if (all.length < 12 + 16) return null;
    const plain = await crypto.subtle.decrypt({ name: 'AES-GCM', iv: all.slice(0, 12), additionalData: enc.encode(tag) }, key, all.slice(12));
    return dec.decode(plain);
  } catch {
    return null;
  }
}

export const aesKey = (raw: Uint8Array) => crypto.subtle.importKey('raw', raw as BufferSource, 'AES-GCM', false, ['encrypt', 'decrypt']);

export class RoomCode {
  private constructor(
    readonly raw: string,
    /** What relays index the room's events by; reveals nothing about the code. */
    readonly tag: string,
    private readonly key: CryptoKey,
  ) {}

  /** "K7QX-M2PA-9DTE" */
  get pretty(): string {
    return this.raw.match(/.{4}/g)!.join('-');
  }
  /** The website's invite page, which opens the room in the app or here. */
  get link(): string {
    return `https://justshivv.github.io/Opentune/together/#code=${this.raw}`;
  }

  seal(plain: string) {
    return gcmSeal(this.key, this.tag, plain);
  }
  open(sealed: string) {
    return gcmOpen(this.key, this.tag, sealed);
  }

  /** Derives the tag and the lobby key: PBKDF2, stretched so the code can't be guessed quickly from the tag. */
  static async of(raw: string): Promise<RoomCode> {
    const tag = toHex(await sha256(`opentune/together/tag/${raw}`)).slice(0, 32);
    const base = await crypto.subtle.importKey('raw', enc.encode(raw), 'PBKDF2', false, ['deriveBits']);
    const bits = await crypto.subtle.deriveBits(
      { name: 'PBKDF2', hash: 'SHA-256', salt: enc.encode('opentune/together/key'), iterations: ITERATIONS },
      base,
      256,
    );
    return new RoomCode(raw, tag, await aesKey(new Uint8Array(bits)));
  }

  static generate(): string {
    const pick = crypto.getRandomValues(new Uint32Array(CODE_LENGTH));
    return Array.from(pick, (n) => ALPHABET[n % ALPHABET.length]).join('');
  }

  /** A code typed or pasted in any form ("k7qx m2pa-9dte", or inside an invite link); null if it isn't one. */
  static parse(text: string | null | undefined): string | null {
    if (!text) return null;
    let value = text.trim();
    const link = value.match(/^(?:https:\/\/justshivv\.github\.io\/Opentune\/together\/?#code=|opentune:\/\/together\/)([A-Za-z0-9-]+)/i);
    if (link) value = link[1]!;
    else if (/^[a-z]+:\/\//i.test(value)) return null;
    if (!/^[A-Za-z0-9\s-]+$/.test(value)) return null;
    const cleaned = value.toUpperCase().replace(/[^A-Z0-9]/g, '');
    return cleaned.length === CODE_LENGTH && [...cleaned].every((c) => ALPHABET.includes(c)) ? cleaned : null;
  }
}

/**
 * A guest's ML-KEM-768 key pair (FIPS 203) for being let into a room, as AdmitKem on the
 * phone: the public half rides in its knock, the host encapsulates a secret to it.
 */
export class AdmitKem {
  static readonly PUBLIC_SIZE = 1184;
  static readonly CIPHERTEXT_SIZE = 1088;

  private constructor(
    private readonly secretKey: Uint8Array,
    readonly publicKey: Uint8Array,
  ) {}

  /** A new pair; [seed] (64 bytes, d then z) for tests. */
  static generate(seed?: Uint8Array): AdmitKem {
    const { secretKey, publicKey } = ml_kem768.keygen(seed);
    return new AdmitKem(secretKey, publicKey);
  }

  /** The secret the host encapsulated in [cipherText]; null for anything that isn't one. */
  open(cipherText: Uint8Array): Uint8Array | null {
    if (cipherText.length !== AdmitKem.CIPHERTEXT_SIZE) return null;
    try {
      return ml_kem768.decapsulate(cipherText, this.secretKey);
    } catch {
      return null;
    }
  }

  /** A secret encapsulated to [theirPublic]: the ciphertext to send, and the secret to keep. */
  static encapsulate(theirPublic: Uint8Array): { cipherText: Uint8Array; secret: Uint8Array } | null {
    if (theirPublic.length !== AdmitKem.PUBLIC_SIZE) return null;
    try {
      const { cipherText, sharedSecret } = ml_kem768.encapsulate(theirPublic);
      return { cipherText, secret: sharedSecret };
    } catch {
      return null;
    }
  }
}

/** A room key sealed for one guest: [key], and with ML-KEM the [ciphertext] the guest needs too. */
export interface WrappedKey {
  key: string;
  ciphertext?: string;
}

/**
 * The key a room's own messages travel under once someone is let in. Sealed for a guest
 * under ECDH on secp256k1 and, when the guest sent an ML-KEM key, a secret encapsulated to
 * it as well: both go into the sealing key (RoomKey.wrapFor on the phone).
 */
export class RoomKey {
  private constructor(
    private readonly bytes: Uint8Array,
    private readonly tag: string,
    private readonly key: CryptoKey,
  ) {}

  static async random(tag: string): Promise<RoomKey> {
    const bytes = crypto.getRandomValues(new Uint8Array(32));
    return new RoomKey(bytes, tag, await aesKey(bytes));
  }

  seal(plain: string) {
    return gcmSeal(this.key, this.tag, plain);
  }
  open(sealed: string) {
    return gcmOpen(this.key, this.tag, sealed);
  }

  /** This key, sealed so only the holder of the private key matching [theirPublic] (and of [theirKem], if sent) can open it. */
  async wrapFor(myPrivate: Uint8Array, theirPublic: string, theirKem?: Uint8Array): Promise<WrappedKey | null> {
    const shared = sharedSecret(myPrivate, theirPublic);
    if (!shared) return null;
    if (!theirKem) return { key: await gcmSeal(await admitKey(shared), this.tag, toBase64(this.bytes)) };
    const made = AdmitKem.encapsulate(theirKem);
    if (!made) return null;
    try {
      const key = await admitKeyV2(shared, made.secret, fromHex(publicKeyOf(myPrivate)), fromHex(theirPublic), theirKem, made.cipherText);
      return { key: await gcmSeal(key, this.tag, toBase64(this.bytes)), ciphertext: toBase64(made.cipherText) };
    } finally {
      made.secret.fill(0);
    }
  }

  /**
   * A key [wrapFor] sealed for us, from the host whose public key is [theirPublic]; with
   * [ciphertext], also behind our ML-KEM key [kem]. A seal without one is only taken from a
   * host that predates ML-KEM.
   */
  static async unwrap(wrapped: string, myPrivate: Uint8Array, theirPublic: string, tag: string, ciphertext?: string, kem?: AdmitKem): Promise<RoomKey | null> {
    const shared = sharedSecret(myPrivate, theirPublic);
    if (!shared) return null;
    let key: CryptoKey;
    if (ciphertext == null) key = await admitKey(shared);
    else {
      let ct: Uint8Array;
      try {
        ct = fromBase64(ciphertext);
      } catch {
        return null;
      }
      const secret = kem?.open(ct);
      if (!secret || !kem) return null;
      key = await admitKeyV2(shared, secret, fromHex(theirPublic), fromHex(publicKeyOf(myPrivate)), kem.publicKey, ct);
      secret.fill(0);
    }
    const plain = await gcmOpen(key, tag, wrapped);
    if (!plain) return null;
    try {
      const bytes = fromBase64(plain);
      return bytes.length === 32 ? new RoomKey(bytes, tag, await aesKey(bytes)) : null;
    } catch {
      return null;
    }
  }
}

/** SHA-256 over the label and ECDH's secret: a host from before ML-KEM. */
async function admitKey(shared: Uint8Array): Promise<CryptoKey> {
  const label = enc.encode('opentune/together/admit');
  const all = new Uint8Array(label.length + shared.length);
  all.set(label);
  all.set(shared, label.length);
  const key = aesKey(await sha256(all));
  all.fill(0);
  return key;
}

/**
 * ECDH's secret and ML-KEM's together: HKDF-SHA256 over both, its info binding the host's and the
 * guest's public keys, the guest's ML-KEM key and the ciphertext (RoomKey.admitKey on the phone).
 */
async function admitKeyV2(shared: Uint8Array, kem: Uint8Array, host: Uint8Array, guest: Uint8Array, kemPublic: Uint8Array, cipherText: Uint8Array): Promise<CryptoKey> {
  const label = enc.encode('opentune/together/admit/v2');
  const [km, kc] = [await sha256(kemPublic), await sha256(cipherText)];
  const info = new Uint8Array(label.length + 64 + 64);
  info.set(label);
  info.set(host, label.length);
  info.set(guest, label.length + 32);
  info.set(km, label.length + 64);
  info.set(kc, label.length + 96);
  const ikm = new Uint8Array(shared.length + kem.length);
  ikm.set(shared);
  ikm.set(kem, shared.length);
  const base = await crypto.subtle.importKey('raw', ikm as BufferSource, 'HKDF', false, ['deriveKey']);
  ikm.fill(0);
  return crypto.subtle.deriveKey(
    { name: 'HKDF', hash: 'SHA-256', salt: new Uint8Array(32) as BufferSource, info: info as BufferSource },
    base, { name: 'AES-GCM', length: 256 }, false, ['encrypt', 'decrypt'],
  );
}

/**
 * The x coordinate of [privateKey] times the point whose x is [publicKeyHex]
 * (ECDH on secp256k1), as Schnorr.sharedSecret: both sides get the same 32
 * bytes, whichever y each key's point really has.
 */
export function sharedSecret(privateKey: Uint8Array, publicKeyHex: string): Uint8Array | null {
  try {
    if (publicKeyHex.length !== 64) return null;
    const point = secp256k1.getSharedSecret(privateKey, fromHex(`02${publicKeyHex}`), true);
    return point.slice(1, 33);
  } catch {
    return null;
  }
}

export const newPrivateKey = () => secp256k1.utils.randomSecretKey();
export const publicKeyOf = (privateKey: Uint8Array) => toHex(schnorr.getPublicKey(privateKey));
export const signId = (id: Uint8Array, privateKey: Uint8Array) => toHex(schnorr.sign(id, privateKey));
