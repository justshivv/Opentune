import type { TelegramInfo, TelegramProblem, TelegramStep } from '../bridge/protocol.ts';
import { normalizeCode, normalizePhone, problemOf, stepOf, validHash, validId } from './auth.ts';
import { fromBase64, randomBytes, toBase64 } from './bytes.ts';
import type { TelegramClient, TgAuth, TgConnection } from './types.ts';

/**
 * Where the keys are kept: the desktop app's vault (vault.ts), sealed by the system's keyring;
 * in the web player, IndexedDB under a WebCrypto key the browser won't hand out
 * (web/app/src/telegram/browser/secrets.ts). [get] answers from what's already unsealed.
 */
export interface KeySafe {
  get(name: string): string | null;
  set(name: string, value: string | null): Promise<void>;
  /** Whether [name] is kept but the keyring wouldn't open it this time. */
  locked?(name: string): boolean;
  /** 'keystore' when sealed by a keyring; otherwise what the listener chose ('undecided' until they do). */
  mode(): 'keystore' | 'plain' | 'session' | 'undecided';
}

export interface Keys {
  apiId: number;
  apiHash: string;
  databaseKey: Uint8Array;
}

const KEYS_ENTRY = 'telegram.keys';
const DATABASE_KEY_BYTES = 32;
const SIGN_OUT_WAIT_MS = 20_000;

/** A client and what ends it: TDLib's own close, after which a new client is made. */
export interface ClientHandle {
  client: TelegramClient;
  closed: Promise<void>;
  /**
   * True when TDLib closed because another copy of NepTune took its database over (the web
   * player in a second tab): nothing is deleted then, and this one stops.
   */
  closedElsewhere?(): boolean;
}

/** Where TDLib keeps its database and files, and how they're deleted (signing out). */
export interface TdlibData {
  databaseDirectory: string;
  filesDirectory: string;
  /** Deletes TDLib's database and files; called with no client open. */
  wipe(): void | Promise<void>;
}

export interface Device {
  model: string;
  system: string;
  appVersion: string;
  language: string;
}

/**
 * Signing in to Telegram and staying signed in (the phone app's TelegramSession.kt): the API ID
 * and hash, then TDLib's own steps. The desktop offers a QR code first (scanned in Telegram on
 * a phone), and the phone number, the code and the two-step password on request.
 *
 * Signing out logs this computer out of the account (TDLib's logOut) and deletes TDLib's
 * database and files, so nothing of the account stays; the API keys stay until the listener
 * forgets them. Nothing typed here is logged: not the number, the code, the password or the hash.
 */
export class TelegramSession {
  private readonly safe: KeySafe;
  private readonly create: (() => ClientHandle) | null;
  private readonly data: TdlibData;
  private readonly device: Device;
  private readonly onReady: (client: TelegramClient) => void;
  private readonly onSignedOut: () => void;
  private readonly changed: () => void;
  private readonly onClosedElsewhere: () => void;

  state: TelegramStep;
  problem: TelegramProblem | null = null;
  busy = false;
  connection: TelegramInfo['connection'] = null;
  client: TelegramClient | null = null;

  private current: Keys | null = null;
  private handle: ClientHandle | null = null;
  private unsubscribe: (() => void) | null = null;
  /** What closing the client means: the listener signing out, forgetting the keys, or starting sign-in over. */
  private leaving: 'none' | 'sign-out' | 'forget' | 'restart' = 'none';
  private signedInOnce = false;
  private lastAuth = '';
  private name: string | null = null;
  /** The listener asked for the phone number steps rather than the QR code. */
  private preferPhone = false;

  constructor(options: {
    safe: KeySafe;
    /** Null where TDLib can't run: the state stays unavailable. */
    create: (() => ClientHandle) | null;
    unavailableReason?: string;
    data: TdlibData;
    device: Device;
    onReady(client: TelegramClient): void;
    onSignedOut(): void;
    changed(): void;
    /** TDLib was taken over elsewhere (closedElsewhere); this copy stops. */
    onClosedElsewhere?(): void;
  }) {
    this.safe = options.safe;
    this.create = options.create;
    this.data = options.data;
    this.device = options.device;
    this.onReady = options.onReady;
    this.onSignedOut = options.onSignedOut;
    this.changed = options.changed;
    this.onClosedElsewhere = options.onClosedElsewhere ?? (() => undefined);
    this.state = options.create ? { step: 'keys' } : { step: 'unavailable', reason: options.unavailableReason ?? 'Telegram isn’t available here.' };
  }

  private set(state: TelegramStep): void {
    this.state = state;
    this.changed();
  }

  private setProblem(problem: TelegramProblem | null): void {
    this.problem = problem;
    this.changed();
  }

  // ---- Keys ----

  private loadKeys(): Keys | null {
    const text = this.safe.get(KEYS_ENTRY);
    if (!text) return null;
    try {
      const o = JSON.parse(text) as { apiId?: unknown; apiHash?: unknown; databaseKey?: unknown };
      const key = typeof o.databaseKey === 'string' ? fromBase64(o.databaseKey) : null;
      if (typeof o.apiId !== 'number' || typeof o.apiHash !== 'string' || !key || key.length !== DATABASE_KEY_BYTES) throw new Error('malformed');
      return { apiId: o.apiId, apiHash: o.apiHash, databaseKey: key };
    } catch {
      console.warn('[telegram] the stored keys can’t be read; cleared, connect again');
      void this.safe.set(KEYS_ENTRY, null);
      return null;
    }
  }

  /** Stores the keys with the database key already stored or a new random one; null, with nothing kept, when the vault didn't keep them. */
  private async saveKeys(apiId: number, apiHash: string): Promise<Keys | null> {
    const databaseKey = this.loadKeys()?.databaseKey ?? randomBytes(DATABASE_KEY_BYTES);
    const text = JSON.stringify({ apiId, apiHash, databaseKey: toBase64(databaseKey) });
    try {
      await this.safe.set(KEYS_ENTRY, text);
      if (this.safe.get(KEYS_ENTRY) !== text) throw new Error('didn’t read back');
      return { apiId, apiHash, databaseKey };
    } catch {
      console.warn('[telegram] couldn’t keep the keys; nothing kept');
      await this.safe.set(KEYS_ENTRY, null).catch(() => undefined);
      return null;
    }
  }

  get hasKeys(): boolean {
    return this.safe.get(KEYS_ENTRY) !== null;
  }

  // ---- Starting ----

  /** At app start: opens Telegram again when it was connected. */
  start(): void {
    if (!this.create || this.client) return;
    const stored = this.loadKeys();
    if (!stored) {
      // Kept, but the keyring is locked or refused this time: the next start can open it.
      if (this.safe.locked?.(KEYS_ENTRY)) return;
      // A database whose key is gone can't be opened again: nothing of it is kept.
      this.wipeData();
      return;
    }
    this.open(stored);
  }

  /** The first step: the listener's own API ID and hash. */
  async connect(apiIdText: string, apiHashText: string): Promise<void> {
    if (!this.create) return;
    const apiId = validId(apiIdText);
    const apiHash = validHash(apiHashText);
    if (apiId === null || apiHash === null) return this.setProblem({ kind: 'bad-keys' });
    // No keyring, and nothing chosen: the keys aren't kept in plain text without the listener saying so.
    if (this.safe.mode() === 'undecided') return this.setProblem({ kind: 'choose-storage' });
    // Set up afresh while the old key is out of reach: what it locked can't be opened with a new one.
    if (this.safe.locked?.(KEYS_ENTRY)) this.wipeData();
    const saved = await this.saveKeys(apiId, apiHash);
    if (!saved) return this.setProblem({ kind: 'cant-store-keys' });
    this.problem = null;
    this.preferPhone = false;
    this.open(saved);
  }

  private open(keys: Keys): void {
    if (!this.create) return;
    let handle: ClientHandle;
    try {
      handle = this.create();
    } catch (error) {
      this.set({ step: 'unavailable', reason: error instanceof Error ? error.message : 'Telegram can’t start on this computer.' });
      return;
    }
    const c = handle.client;
    this.current = keys;
    this.client = c;
    this.handle = handle;
    this.leaving = 'none';
    this.signedInOnce = false;
    this.lastAuth = '';
    this.unsubscribe?.();
    console.info('[telegram] starting');
    this.set({ step: 'starting' });
    // Listening before TDLib is asked anything: its updates aren't kept for late listeners.
    this.unsubscribe = c.onUpdate((u) => {
      if (u.type === 'auth') void this.onAuth(c, u.state);
      else if (u.type === 'connection') {
        this.connection = u.state satisfies TgConnection;
        this.changed();
      }
    });
    // tdl's own close (after logOut or close): the same as authorizationStateClosed.
    void handle.closed.then(() => this.closed(c));
    c.authorizationState().then(
      (auth) => this.onAuth(c, auth),
      (error: unknown) => this.fail(error),
    );
  }

  private async onAuth(c: TelegramClient, auth: TgAuth): Promise<void> {
    const key = JSON.stringify(auth);
    if (c !== this.client || key === this.lastAuth) return;
    this.lastAuth = key;
    console.info(`[telegram] sign-in step: ${auth.type}`);
    switch (auth.type) {
      case 'wait-parameters': {
        const k = this.current;
        if (!k) return;
        try {
          await c.setParameters({
            apiId: k.apiId,
            apiHash: k.apiHash,
            databaseDirectory: this.data.databaseDirectory,
            filesDirectory: this.data.filesDirectory,
            databaseKey: k.databaseKey,
            systemLanguage: this.device.language,
            deviceModel: this.device.model,
            systemVersion: this.device.system,
            appVersion: this.device.appVersion,
          });
        } catch (error) {
          this.fail(error);
        }
        return;
      }
      case 'wait-phone':
        // The QR code first: scanned in Telegram on the phone, no code to type.
        if (!this.preferPhone) {
          this.set({ step: 'starting' });
          this.step((client) => client.requestQrCode());
        } else this.set({ step: 'phone' });
        return;
      case 'ready':
        this.signedInOnce = true;
        this.name = (await c.me().catch(() => null))?.name ?? this.name;
        await c.stayOffline().catch(() => undefined);
        this.problem = null;
        this.set({ step: 'ready', name: this.name ?? '' });
        this.onReady(c);
        return;
      case 'closed':
        this.closed(c);
        return;
      default:
        this.set(stepOf(auth, this.name));
    }
  }

  /** TDLib closed: after a sign-out everything goes; after the account ended this session elsewhere, sign in again. */
  private closed(c: TelegramClient): void {
    if (c !== this.client) return;
    const elsewhere = this.handle?.closedElsewhere?.() === true;
    this.client = null;
    this.handle = null;
    this.unsubscribe?.();
    this.unsubscribe = null;
    this.connection = null;
    if (elsewhere) {
      // Another copy of NepTune has the database now: everything stays as it is, for it.
      console.info('[telegram] taken over by another NepTune window; stopped here');
      this.leaving = 'none';
      this.onClosedElsewhere();
      this.set({ step: 'unavailable', reason: 'Telegram is open in another NepTune tab or window. Close it, then reload this page to use Telegram here.' });
      return;
    }
    const leaving = this.leaving;
    this.leaving = 'none';
    const signedIn = this.signedInOnce;
    this.wipeData();
    this.name = null;
    this.onSignedOut();
    let keys = this.current;
    if (leaving === 'forget') {
      void this.safe.set(KEYS_ENTRY, null);
      keys = null;
    }
    // Only a session that was signed in starts over by itself; a TDLib that closes on its own
    // before that would close again, so it stops here instead of going round.
    if (leaving === 'none' && !signedIn) {
      void this.safe.set(KEYS_ENTRY, null);
      keys = null;
      this.problem = { kind: 'other', message: 'Telegram closed before signing in finished. Check the API ID and hash, then try again.' };
    }
    this.current = keys;
    if (keys) {
      console.info(leaving === 'none' ? '[telegram] the session ended; signing in again' : '[telegram] local data deleted; ready to sign in again');
      this.open(keys);
    } else {
      console.info('[telegram] signed out; local data and keys deleted');
      this.set({ step: 'keys' });
    }
  }

  private wipeData(): void {
    const failed = () => console.warn('[telegram] some of Telegram’s local files couldn’t be deleted');
    try {
      const done = this.data.wipe();
      if (done) void done.catch(failed);
    } catch {
      failed();
    }
  }

  // ---- Steps ----

  submitPhone(text: string): void {
    const phone = normalizePhone(text);
    if (!phone) return this.setProblem({ kind: 'bad-phone' });
    this.step((c) => c.setPhoneNumber(phone));
  }

  submitCode(text: string): void {
    const code = normalizeCode(text);
    if (!code) return this.setProblem({ kind: 'wrong-code' });
    this.step((c) => c.checkCode(code));
  }

  submitPassword(password: string): void {
    this.step((c) => c.checkPassword(password));
  }

  resendCode(): void {
    this.step((c) => c.resendCode());
  }

  useQr(): void {
    this.preferPhone = false;
    this.step((c) => c.requestQrCode());
  }

  /** From the QR code to the phone number: TDLib can't go back by itself, so sign-in starts over with the same keys. */
  usePhone(): void {
    this.preferPhone = true;
    const c = this.client;
    if (this.state.step === 'phone' || !c) return;
    this.leaving = 'restart';
    this.set({ step: 'starting' });
    void c.logOut().catch(() => c.close().catch(() => undefined));
  }

  /** Runs one sign-in step, busy meanwhile, saying what went wrong. */
  private step(run: (client: TelegramClient) => Promise<void>): void {
    const c = this.client;
    if (!c || this.busy) return;
    this.busy = true;
    this.problem = null;
    this.changed();
    run(c)
      .catch((error: unknown) => this.fail(error))
      .finally(() => {
        this.busy = false;
        this.changed();
      });
  }

  private fail(error: unknown): void {
    const p = problemOf(error);
    // Only the kind: a message could quote what was typed.
    console.warn(`[telegram] sign-in step failed: ${p.kind}${p.kind === 'flood-wait' ? ` (${p.seconds} s)` : ''}`);
    // Keys Telegram refuses before anyone signed in with them: forgotten, TDLib closed, and back
    // to the keys with the reason, so they can be typed again (Telegram checks them only now).
    if (p.kind === 'bad-keys' && this.client && !this.signedInOnce && this.leaving === 'none') this.signOut(true);
    this.setProblem(p);
  }

  dismissProblem(): void {
    this.setProblem(null);
  }

  /** Logs this computer out, then its Telegram data and library go; [forget] forgets the keys too. */
  signOut(forget: boolean): void {
    const c = this.client;
    this.leaving = forget ? 'forget' : 'sign-out';
    this.problem = null;
    if (!c) {
      this.leaving = 'none';
      if (forget) void this.safe.set(KEYS_ENTRY, null);
      this.wipeData();
      this.onSignedOut();
      const keys = forget ? null : this.loadKeys();
      if (keys && this.create) this.open(keys);
      else this.set(this.create ? { step: 'keys' } : this.state);
      return;
    }
    this.set({ step: 'signing-out' });
    void c.logOut().catch(() => c.close().catch(() => undefined));
    // TDLib closes once it has logged out. Without a connection that can wait: after a while
    // it's closed here, and everything on this computer is deleted all the same.
    const timer = setTimeout(() => {
      if (this.client !== c) return;
      console.warn('[telegram] sign-out didn’t finish in time; closing and deleting local data anyway');
      void c.close().catch(() => undefined);
      this.closed(c);
    }, SIGN_OUT_WAIT_MS);
    (timer as { unref?: () => void }).unref?.();
  }

  /** Closes TDLib as the app quits, keeping the sign-in. */
  async shutdown(): Promise<void> {
    const c = this.client;
    if (!c) return;
    this.leaving = 'restart';
    this.client = null;
    this.handle = null;
    await Promise.race([c.close().catch(() => undefined), new Promise((r) => setTimeout(r, 2000))]);
  }
}
