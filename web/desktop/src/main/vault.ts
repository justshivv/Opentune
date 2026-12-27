import { safeStorage } from 'electron';
import { JsonStore } from './store.ts';

/**
 * The desktop app's sign-ins at rest (the YouTube Music session the phone handed over).
 *
 * Each is sealed with Electron's safeStorage, whose key the system keeps: Windows data
 * protection, the macOS Keychain, or the Secret Service (GNOME Keyring, KWallet) on Linux.
 * Where no keyring answers (Linux's "basic_text" backend is a fixed password, not a keyring),
 * nothing is written in plain text until the listener says so: until then, and for good if
 * they choose "session only", sign-ins live in memory and are gone when the app quits.
 * This is the Compose app's SecretVault, in the same words.
 */

export type VaultMode =
  /** Sealed with a key the system keeps. */
  | 'keystore'
  /** No keyring; the listener chose plain files only their user can read. */
  | 'plain'
  /** No keyring; the listener chose to sign in again after each start. */
  | 'session'
  /** No keyring, and the listener hasn't chosen yet: held in memory meanwhile. */
  | 'undecided';

interface VaultFile {
  /** The listener's choice when there's no keyring; null until they make one. */
  choice: 'plain' | 'session' | null;
  /** name → sealed (base64) or, with `plain`, the value itself. */
  entries: Record<string, string>;
  sealed: boolean;
}

export interface VaultState {
  mode: VaultMode;
  /** The keyring Electron found, for Settings to name ("gnome_libsecret", "kwallet5", "dpapi", "keychain"). */
  backend: string;
}

export class Vault {
  private readonly memory = new Map<string, string>();
  private readonly listeners = new Set<(state: VaultState) => void>();
  private writing: Promise<void> = Promise.resolve();

  private readonly store: JsonStore<VaultFile>;
  private readonly hasKeyring: boolean;
  private readonly backend: string;

  private constructor(store: JsonStore<VaultFile>, hasKeyring: boolean, backend: string) {
    this.store = store;
    this.hasKeyring = hasKeyring;
    this.backend = backend;
  }

  /** Opens the vault at [file]; call once the app is ready. */
  static async open(file: string): Promise<Vault> {
    const store = new JsonStore<VaultFile>(file, { choice: null, entries: {}, sealed: false });
    const backend = process.platform === 'linux' ? safeStorage.getSelectedStorageBackend() : process.platform === 'darwin' ? 'keychain' : 'dpapi';
    const available = await safeStorage.isAsyncEncryptionAvailable().catch(() => false);
    const vault = new Vault(store, available && backend !== 'basic_text' && backend !== 'unknown', backend);
    await vault.load();
    return vault;
  }

  get state(): VaultState {
    return { mode: this.mode(), backend: this.backend };
  }

  onChange(listener: (state: VaultState) => void): () => void {
    this.listeners.add(listener);
    return () => this.listeners.delete(listener);
  }

  private mode(): VaultMode {
    if (this.hasKeyring) return 'keystore';
    return this.store.get().choice ?? 'undecided';
  }

  private async load(): Promise<void> {
    const { entries, sealed } = this.store.get();
    const mode = this.mode();
    let reseal = mode === 'keystore' && !sealed && Object.keys(entries).length > 0;
    for (const [name, value] of Object.entries(entries)) {
      try {
        if (sealed) {
          // Sealed under a keyring that answers now; a keyring that went away leaves them unreadable, so they're dropped.
          if (mode !== 'keystore') continue;
          const { result, shouldReEncrypt } = await safeStorage.decryptStringAsync(Buffer.from(value, 'base64'));
          this.memory.set(name, result);
          reseal ||= shouldReEncrypt;
        } else if (mode === 'plain' || mode === 'keystore') {
          // Plain: as the listener chose. Keystore: written before a keyring was there, sealed in place below.
          this.memory.set(name, value);
        }
      } catch {
        // Unreadable: treated as not saved.
      }
    }
    if (reseal) await this.persist();
    if (mode === 'undecided' && Object.keys(entries).length) this.store.set({ entries: {}, sealed: false });
  }

  private persist(): Promise<void> {
    // One write at a time, in order, so the last change is the one on disk.
    // One that failed doesn't stop the ones after it.
    this.writing = this.writing.catch(() => undefined).then(async () => {
      const mode = this.mode();
      if (mode === 'session' || mode === 'undecided') {
        this.store.set({ entries: {}, sealed: false });
        return;
      }
      const entries: Record<string, string> = {};
      for (const [name, value] of this.memory) {
        entries[name] = mode === 'keystore' ? (await safeStorage.encryptStringAsync(value)).toString('base64') : value;
      }
      this.store.set({ entries, sealed: mode === 'keystore' });
    });
    return this.writing;
  }

  get(name: string): string | null {
    return this.memory.get(name) ?? null;
  }

  /** Keeps (or with null, forgets) [name]; in memory at once, on disk once sealed. */
  set(name: string, value: string | null): Promise<void> {
    if (value === null) this.memory.delete(name);
    else this.memory.set(name, value);
    return this.persist();
  }

  /** The listener's answer where there's no keyring. Session-only also removes anything already written. */
  async choose(choice: 'plain' | 'session'): Promise<VaultState> {
    if (this.hasKeyring) return this.state;
    this.store.set({ choice });
    await this.persist();
    const state = this.state;
    for (const listener of this.listeners) listener(state);
    return state;
  }
}
