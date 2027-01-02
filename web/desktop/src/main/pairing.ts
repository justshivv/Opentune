import { createCipheriv, createDecipheriv, randomBytes } from 'node:crypto';
import { createServer, isIPv4, isIPv6, type Server, type Socket } from 'node:net';
import { networkInterfaces } from 'node:os';

/**
 * "Sign in with your phone": the receiving end of NepTune's local-network pairing, as the TV
 * and the Compose desktop app have it (core/.../account/SessionPairing.kt and Lan.kt). The
 * phone scans a code holding this computer's address, a port and a one-use key; it connects
 * over the home network and sends its YouTube Music session sealed with that key. Nothing
 * goes through a server, and nothing is looked up by name.
 *
 * Wire format, unchanged so every phone works: each packet is a 4-byte big-endian length then
 * `nonce(12) || AES-256-GCM(ciphertext || tag)`, with "OpenTune pairing v1/<purpose>" as the
 * associated data. The phone sends purpose "session" (the cookie); this end answers "ack"
 * ("signed-in") or a "nack" naming why ("expired", "session").
 *
 * A code that asks for more (`take=lastfm` in the link) then waits up to two seconds for one
 * more packet, purpose "extras": the phone's other sign-ins the listener ticked for this scan,
 * `{lastfm?:{session,username,apiKey?,secret?}}`. This end answers "extras-ack" with the
 * kinds it kept. An older phone sends nothing more, which is the same as sending nothing.
 */

export const LIFETIME_MS = 120_000;
const MAX_STRANGERS = 48;
const ACK = 'signed-in';
export const EXTRAS_WAIT_MS = 2_000;
export const NACK_EXPIRED = 'expired';
export const NACK_SESSION = 'session';
/** The cookies a session must have for its requests to be signed (AccountStore.SESSION_COOKIES). */
const SIGNING_COOKIES = new Set(['SAPISID', '__Secure-3PAPISID', '__Secure-1PAPISID']);

// ---- Crypto ------------------------------------------------------------------------

const aad = (purpose: string) => Buffer.from(`OpenTune pairing v1/${purpose}`, 'utf8');

export function seal(key: Buffer, value: Buffer, purpose: string): Buffer {
  const nonce = randomBytes(12);
  const cipher = createCipheriv('aes-256-gcm', key, nonce);
  cipher.setAAD(aad(purpose));
  return Buffer.concat([nonce, cipher.update(value), cipher.final(), cipher.getAuthTag()]);
}

export function open(key: Buffer, packet: Buffer, purpose: string): Buffer {
  if (packet.length < 29 || packet.length > 65536) throw new Error('bad packet size');
  const decipher = createDecipheriv('aes-256-gcm', key, packet.subarray(0, 12));
  decipher.setAAD(aad(purpose));
  decipher.setAuthTag(packet.subarray(packet.length - 16));
  return Buffer.concat([decipher.update(packet.subarray(12, packet.length - 16)), decipher.final()]);
}

export const b64url = (bytes: Buffer) => bytes.toString('base64url');

// ---- Addresses ---------------------------------------------------------------------

function octets(host: string): number[] | null {
  const parts = host.split('.');
  if (parts.length !== 4 || parts.some((p) => !/^\d{1,3}$/.test(p) || (p.length > 1 && p.startsWith('0')))) return null;
  const ip = parts.map(Number);
  return ip.every((n) => n <= 255) ? ip : null;
}

/** IPv4 a home network hands out (Lan.ipv4): 10/8, 172.16/12, 192.168/16, 100.64/10, and link-local but not 169.254.169.254. */
export function homeIpv4(host: string): boolean {
  const ip = octets(host);
  if (!ip) return false;
  const [a, b, c, d] = ip as [number, number, number, number];
  return a === 10 || (a === 172 && b >= 16 && b <= 31) || (a === 192 && b === 168) || (a === 100 && b >= 64 && b <= 127) || (a === 169 && b === 254 && !(c === 169 && d === 254));
}

/** The ranges every phone takes as a code's main address (Lan.classicIpv4). */
export function classicIpv4(host: string): boolean {
  const ip = octets(host);
  if (!ip) return false;
  const [a, b] = ip as [number, number];
  return a === 10 || (a === 172 && b >= 16 && b <= 31) || (a === 192 && b === 168);
}

/** Unique-local (fc00::/7) or link-local (fe80::/10) IPv6. */
export function homeIpv6(host: string): boolean {
  const bare = host.split('%')[0] ?? '';
  if (!isIPv6(bare)) return false;
  const first = parseInt(bare.split(':')[0] || '0', 16);
  return (first & 0xfe00) === 0xfc00 || (first & 0xffc0) === 0xfe80;
}

export const onHomeNetwork = (host: string) => homeIpv4(host) || homeIpv6(host);

/** Interfaces that aren't the home network: VPNs, containers, virtual machines (Lan.aside). */
const ASIDE = /^(docker|br-|veth|virbr|vmnet|vboxnet|vEthernet|tun|tap|utun|wg|tailscale|zt|ipsec|ppp|llw|awdl|anpi|bridge)/i;
const HOME = /^(en|eth|wl|wlan|wi-?fi|ethernet)/i;

function rank(host: string): number {
  const ip = octets(host);
  if (!ip) return host.toLowerCase().startsWith('fe80') ? 7 : 6;
  if (ip[0] === 192 && ip[1] === 168) return 0;
  if (ip[0] === 10) return 1;
  if (ip[0] === 172) return 2;
  if (ip[0] === 100) return 3;
  return 4;
}

export interface Local {
  host: string;
  name: string;
}

/** This computer's home-network addresses, best first (Lan.order). */
export function orderAddresses(all: readonly Local[]): string[] {
  const seen = new Set<string>();
  return all
    .filter((l) => onHomeNetwork(l.host) && !seen.has(l.host) && seen.add(l.host))
    .sort((x, y) => Number(ASIDE.test(x.name)) - Number(ASIDE.test(y.name)) || Number(!HOME.test(x.name)) - Number(!HOME.test(y.name)) || rank(x.host) - rank(y.host))
    .map((l) => l.host);
}

function locals(): Local[] {
  return Object.entries(networkInterfaces()).flatMap(([name, list]) =>
    (list ?? []).filter((a) => !a.internal).map((a) => ({ host: a.family === 'IPv6' && a.scopeid ? `${a.address.split('%')[0]}%${name}` : a.address, name })),
  );
}

// ---- The offer ---------------------------------------------------------------------

export interface Offer {
  host: string;
  port: number;
  /** Wall-clock expiry, written in the code for older phones; this end times it by its own steady clock. */
  expires: number;
  key: Buffer;
  /** The phone's other sign-ins this code asks for. */
  take: ExtraKind[];
  also: string[];
}

/** The QR's link: `opentune://pair/[?take=…&also=…]#<base64url("1|host|port|expires|key")>`. */
export function linkOf(offer: Offer): string {
  const payload = b64url(Buffer.from(`1|${offer.host}|${offer.port}|${offer.expires}|${b64url(offer.key)}`, 'utf8'));
  const query = [
    ...(offer.take.length ? [`take=${[...offer.take].sort().join(',')}`] : []),
    ...(offer.also.length ? [`also=${offer.also.join(',')}`] : []),
  ];
  return `opentune://pair/${query.length ? `?${query.join('&')}` : ''}#${payload}`;
}

// ---- The phone's other sign-ins ------------------------------------------------------

/** The kinds this app can take. (The phone can also hand over Discord; this app uses the Discord app instead.) */
export type ExtraKind = 'lastfm';

/**
 * The phone's Last.fm sign-in. A session key works only with the application key that made
 * it: [apiKey] names that application, and [secret] comes only with the listener's own one.
 */
export interface SharedLastFm {
  session: string;
  username: string;
  apiKey: string | null;
  secret: string | null;
}

export interface Extras {
  lastfm?: SharedLastFm;
}

const KEY = /^[A-Za-z0-9_-]{1,128}$/;

/** What's well formed in [bytes], limited to [take]; anything else is left out rather than trusted (PairingExtras.decode). */
export function decodeExtras(bytes: Buffer, take: readonly ExtraKind[]): Extras {
  if (bytes.length > 16384) return {};
  let root: unknown;
  try {
    root = JSON.parse(bytes.toString('utf8'));
  } catch {
    return {};
  }
  if (!root || typeof root !== 'object' || Array.isArray(root)) return {};
  const text = (o: Record<string, unknown>, name: string) => (typeof o[name] === 'string' ? (o[name] as string) : null);
  const out: Extras = {};
  const l = (root as Record<string, unknown>).lastfm;
  if (take.includes('lastfm') && l && typeof l === 'object' && !Array.isArray(l)) {
    const o = l as Record<string, unknown>;
    const session = text(o, 'session');
    const username = text(o, 'username')?.trim() ?? '';
    // eslint-disable-next-line no-control-regex
    if (session && KEY.test(session) && username.length >= 1 && username.length <= 64 && !/[\u0000-\u001f\u007f-\u009f]/.test(username)) {
      const apiKey = text(o, 'apiKey');
      const secret = text(o, 'secret');
      out.lastfm = { session, username, apiKey: apiKey && KEY.test(apiKey) ? apiKey : null, secret: secret && KEY.test(secret) ? secret : null };
    }
  }
  return out;
}

/** Takes what it can of the phone's other sign-ins and says which kinds it kept. */
export type TakeExtras = (extras: Extras) => ExtraKind[] | Promise<ExtraKind[]>;

/** Whether [cookie] has a cookie requests can be signed with, and nothing that could split a header. */
export function isSession(cookie: string): boolean {
  if (cookie.length > 32768 || /[\r\n\0]/.test(cookie)) return false;
  return cookie.split(';').some((part) => SIGNING_COOKIES.has(part.trim().split('=')[0] ?? ''));
}

// ---- The connection ----------------------------------------------------------------

/** Reads length-prefixed packets off a socket. */
class PacketReader {
  private buffer = Buffer.alloc(0);
  private waiting: ((packet: Buffer | Error) => void) | null = null;
  private failed: Error | null = null;

  constructor(socket: Socket) {
    socket.on('data', (chunk: Buffer) => {
      this.buffer = Buffer.concat([this.buffer, chunk]);
      if (this.buffer.length > 70_000) this.fail(new Error('too much data'));
      else this.pump();
    });
    socket.on('error', (error) => this.fail(error));
    socket.on('close', () => this.fail(new Error('closed')));
  }

  private fail(error: Error): void {
    this.failed ??= error;
    const waiting = this.waiting;
    this.waiting = null;
    waiting?.(error);
  }

  private pump(): void {
    if (!this.waiting || this.buffer.length < 4) return;
    const size = this.buffer.readInt32BE(0);
    if (size < 29 || size > 65536) return this.fail(new Error('bad packet size'));
    if (this.buffer.length < 4 + size) return;
    const packet = this.buffer.subarray(4, 4 + size);
    this.buffer = this.buffer.subarray(4 + size);
    const waiting = this.waiting;
    this.waiting = null;
    waiting(Buffer.from(packet));
  }

  next(timeoutMs: number): Promise<Buffer> {
    if (this.failed) return Promise.reject(this.failed);
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        this.waiting = null;
        reject(new Error('timed out'));
      }, timeoutMs);
      this.waiting = (packet) => {
        clearTimeout(timer);
        if (packet instanceof Error) reject(packet);
        else resolve(packet);
      };
      this.pump();
    });
  }
}

function writePacket(socket: Socket, bytes: Buffer): void {
  const header = Buffer.alloc(4);
  header.writeInt32BE(bytes.length, 0);
  socket.write(Buffer.concat([header, bytes]));
}

type Outcome = 'accepted' | 'wrong-code' | 'bad-session' | 'expired' | 'silent';

/** One phone's connection (PairingWire.serve). */
async function serveOne(
  socket: Socket,
  key: Buffer,
  valid: () => boolean,
  accept: (cookie: string) => boolean,
  take: readonly ExtraKind[],
  extras: TakeExtras | null,
): Promise<Outcome> {
  const reader = new PacketReader(socket);
  let packet: Buffer;
  try {
    packet = await reader.next(2500);
  } catch {
    return 'silent';
  }
  let clear: Buffer;
  // The code was used or withdrawn while this one waited: its key is gone, and nothing is taken.
  if (!valid()) return 'expired';
  try {
    clear = open(key, packet, 'session');
  } catch {
    return 'wrong-code';
  }
  const refuse = (why: string): Outcome => {
    clear.fill(0);
    try {
      writePacket(socket, seal(key, Buffer.from(why, 'utf8'), 'nack'));
    } catch {
      /* the phone hears nothing and says the device hung up */
    }
    return why === NACK_EXPIRED ? 'expired' : 'bad-session';
  };
  if (!valid()) return refuse(NACK_EXPIRED);
  const cookie = clear.toString('utf8');
  clear.fill(0);
  if (!isSession(cookie) || !accept(cookie)) return refuse(NACK_SESSION);
  writePacket(socket, seal(key, Buffer.from(ACK, 'utf8'), 'ack'));
  if (take.length && extras) {
    // Signed in either way: the extras never decide that.
    try {
      const plain = open(key, await reader.next(EXTRAS_WAIT_MS), 'extras');
      let offered: Extras;
      try {
        offered = decodeExtras(plain, take);
      } finally {
        plain.fill(0);
      }
      const kinds = (Object.keys(offered) as ExtraKind[]).filter((k) => offered[k]);
      const took = kinds.length ? (await extras(offered)).filter((k) => kinds.includes(k)) : [];
      writePacket(socket, seal(key, Buffer.from([...new Set(took)].sort().join(','), 'utf8'), 'extras-ack'));
    } catch {
      /* an older phone, or one with nothing to hand over */
    }
  }
  return 'accepted';
}

export type PairingFailure = 'no-network' | 'expired' | 'wrong-code' | 'bad-session' | 'too-many-tries' | 'stopped';

export class PairingError extends Error {
  readonly reason: PairingFailure;

  constructor(reason: PairingFailure) {
    super(reason);
    this.reason = reason;
  }
}

/**
 * Listens for one phone for two minutes. [take] gets the session and says whether it was
 * kept. Resolves once one was; rejects with a [PairingError] otherwise.
 */
export class PairingReceiver {
  /** Tests only: take connections from 127.0.0.1 too (Lan.allowLoopback). */
  static allowLoopback = false;
  readonly offer: Offer;
  private readonly server: Server;
  private readonly deadline: number;
  private stopped = false;
  private closed = false;

  private constructor(server: Server, offer: Offer) {
    this.server = server;
    this.offer = offer;
    this.deadline = performance.now() + LIFETIME_MS;
  }

  static async start(addresses: () => Local[] = locals, take: ExtraKind[] = []): Promise<PairingReceiver> {
    const ordered = orderAddresses(addresses());
    const main = ordered.find(classicIpv4) ?? ordered.find(homeIpv4);
    if (!main) throw new PairingError('no-network');
    const server = createServer();
    server.maxConnections = 8;
    await new Promise<void>((resolve, reject) => {
      server.once('error', reject);
      // Every interface, not only the one in the code: a phone may reach this computer on another.
      server.listen({ port: 0, host: '::', ipv6Only: false }, () => resolve());
    }).catch(
      () =>
        new Promise<void>((resolve, reject) => {
          server.once('error', reject);
          server.listen({ port: 0, host: '0.0.0.0' }, () => resolve());
        }),
    );
    const address = server.address();
    if (!address || typeof address === 'string') {
      server.close();
      throw new PairingError('no-network');
    }
    const offer: Offer = {
      host: main,
      port: address.port,
      expires: Date.now() + LIFETIME_MS,
      key: randomBytes(32),
      take,
      also: ordered.filter((h) => h !== main).map((h) => h.split('%')[0] ?? h).filter((h, i, all) => all.indexOf(h) === i && h !== main).slice(0, 5),
    };
    return new PairingReceiver(server, offer);
  }

  private valid(): boolean {
    return !this.closed && performance.now() < this.deadline;
  }

  receive(accept: (cookie: string) => boolean, extras: TakeExtras | null = null): Promise<void> {
    return new Promise<void>((resolve, reject) => {
      let strangers = 0;
      let wrongCode = false;
      let badSession = false;
      let finished = false;
      const finish = (error: PairingError | null) => {
        if (finished) return;
        finished = true;
        clearTimeout(timer);
        this.close();
        if (error) reject(error);
        else resolve();
      };
      const timer = setTimeout(() => finish(new PairingError(badSession ? 'bad-session' : wrongCode ? 'wrong-code' : 'expired')), Math.max(0, this.deadline - performance.now()));
      this.server.on('close', () => finish(new PairingError(this.stopped ? 'stopped' : badSession ? 'bad-session' : wrongCode ? 'wrong-code' : 'expired')));
      this.server.on('connection', (socket) => {
        const from = (socket.remoteAddress ?? '').replace(/^::ffff:/, '');
        const home = onHomeNetwork(from) || (PairingReceiver.allowLoopback && from === '127.0.0.1');
        if (finished || !home) {
          socket.destroy();
          if (++strangers >= MAX_STRANGERS) finish(new PairingError('too-many-tries'));
          return;
        }
        socket.setNoDelay(true);
        void serveOne(socket, this.offer.key, () => this.valid(), accept, this.offer.take, extras).then((outcome) => {
          // Let the answer reach the phone before the socket goes.
          socket.end();
          setTimeout(() => socket.destroy(), 1000).unref();
          if (outcome === 'accepted') return finish(null);
          if (outcome === 'wrong-code') wrongCode = true;
          if (outcome === 'bad-session') badSession = true;
          if (outcome === 'wrong-code' || outcome === 'silent') strangers++;
          if (strangers >= MAX_STRANGERS) finish(new PairingError('too-many-tries'));
        });
      });
    });
  }

  close(): void {
    if (this.server.listening && this.valid()) this.stopped = true;
    this.closed = true;
    this.server.close();
    this.offer.key.fill(0);
  }
}
