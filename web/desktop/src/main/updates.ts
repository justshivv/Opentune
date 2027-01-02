import { createHash, createPublicKey, verify } from 'node:crypto';
import { once } from 'node:events';
import { createWriteStream, mkdirSync, rmSync } from 'node:fs';
import { rename } from 'node:fs/promises';
import { join } from 'node:path';
import type { DesktopUpdateState } from '@opentune/shared/bridge';

/**
 * NepTune's own updates (docs/desktop-updates.md). It reads the newest GitHub release, and
 * offers to install it only when the release's checksum list carries a valid Ed25519
 * signature from the key built into this app and lists a file for this system. The file is
 * then downloaded and its SHA-256 checked against that list before anything runs it.
 * Everything else (no key in this build, an unsigned list, no file for this system) offers
 * the release page instead.
 *
 * No Electron here: running the installer is [UpdaterDeps.install]'s, so this runs under
 * `node --test`.
 */

declare const __UPDATE_PUBLIC_KEY__: string;

/** The key scripts/build.mjs built in; empty in a build without one (and under `node --test`). */
export function builtInKey(): string {
  return typeof __UPDATE_PUBLIC_KEY__ === 'string' ? __UPDATE_PUBLIC_KEY__ : '';
}

export const LATEST_RELEASE = 'https://api.github.com/repos/justshivv/Opentune/releases/latest';
export const RELEASES_PAGE = 'https://github.com/justshivv/Opentune/releases/latest';

const AUTO_FIRST_MS = 15_000;
const AUTO_EVERY_MS = 6 * 60 * 60 * 1000;
const SMALL_LIMIT = 256 * 1024;
const INSTALLER_LIMIT = 1024 * 1024 * 1024;
const PROGRESS_EVERY = 512 * 1024;

export interface ReleaseAsset {
  name: string;
  url: string;
  size: number;
}

export interface Release {
  tag: string;
  page: string;
  assets: ReleaseAsset[];
}

/** Where this copy of the app runs: what decides which file it installs. */
export interface Host {
  platform: string;
  arch: string;
  /** The AppImage it runs from ($APPIMAGE), if it is one. */
  appImage?: string;
  /** The app's executable: under /opt on Linux means the .deb. */
  execPath: string;
}

/** What to do with the checked file. */
export type InstallKind = 'run' | 'open' | 'replace-appimage';

/** "v1.2.0" or "1.2.0-beta" → [1, 2, 0]; null when it isn't a version. */
export function versionParts(version: string): number[] | null {
  const core = version.trim().replace(/^v/i, '').split(/[-+]/, 1)[0] ?? '';
  if (!/^\d+(\.\d+)*$/.test(core)) return null;
  return core.split('.').map(Number);
}

/** Whether [latest] is newer than [current]. Anything that isn't a version is never newer. */
export function isNewer(latest: string, current: string): boolean {
  const a = versionParts(latest);
  const b = versionParts(current);
  if (!a || !b) return false;
  for (let i = 0; i < Math.max(a.length, b.length); i++) {
    const x = a[i] ?? 0;
    const y = b[i] ?? 0;
    if (x !== y) return x > y;
  }
  return false;
}

/**
 * This system's installer among the release's files, as electron-builder names them
 * (`NepTune-<version>-<os>-<arch>.<ext>`), and what to do with it. The Kotlin app's files
 * (`NepTune-Classic-…`) and the checksum list are skipped. Null when there is none this app
 * can install itself.
 */
export function pickAsset(assets: ReleaseAsset[], host: Host): { asset: ReleaseAsset; kind: InstallKind } | null {
  const find = (suffix: string) => assets.find((a) => a.name.startsWith('NepTune-') && !/^NepTune-(desktop|Classic)-/.test(a.name) && a.name.endsWith(suffix));
  const pick = (suffix: string, kind: InstallKind) => {
    const asset = find(suffix);
    return asset ? { asset, kind } : null;
  };
  switch (host.platform) {
    case 'win32':
      return pick(`-win-${host.arch}.exe`, 'run');
    case 'darwin':
      return pick(`-mac-${host.arch}.dmg`, 'open');
    case 'linux': {
      if (host.appImage) return pick(`-linux-${host.arch === 'x64' ? 'x86_64' : host.arch}.AppImage`, 'replace-appimage');
      if (host.execPath.startsWith('/opt/')) return pick(`-linux-${host.arch === 'x64' ? 'amd64' : host.arch}.deb`, 'open');
      return null;
    }
    default:
      return null;
  }
}

/** `sha256sum` output: file name → lower-case hex digest. */
export function parseSums(text: string): Map<string, string> {
  const sums = new Map<string, string>();
  for (const line of text.split(/\r?\n/)) {
    const match = /^([0-9a-fA-F]{64}) [ *](.+)$/.exec(line.trim());
    if (match) sums.set(match[2]!.trim(), match[1]!.toLowerCase());
  }
  return sums;
}

/** Whether [signature] (base64, one line) is [publicKeyPem]'s Ed25519 signature over [data]. */
export function signatureHolds(data: Uint8Array, signature: string, publicKeyPem: string): boolean {
  if (!publicKeyPem.trim()) return false;
  try {
    const key = createPublicKey(publicKeyPem);
    if (key.asymmetricKeyType !== 'ed25519') return false;
    const bytes = Buffer.from(signature.trim(), 'base64');
    if (bytes.length !== 64) return false;
    return verify(null, data, key, bytes);
  } catch {
    return false;
  }
}

/** The GitHub API's answer, reduced to what's used; null when it isn't one. */
export function readRelease(json: unknown): Release | null {
  const r = json as { tag_name?: unknown; html_url?: unknown; assets?: unknown } | null;
  if (!r || typeof r.tag_name !== 'string' || !Array.isArray(r.assets)) return null;
  const assets: ReleaseAsset[] = [];
  for (const a of r.assets as { name?: unknown; browser_download_url?: unknown; size?: unknown }[]) {
    if (typeof a?.name === 'string' && typeof a.browser_download_url === 'string' && a.browser_download_url.startsWith('https://')) {
      assets.push({ name: a.name, url: a.browser_download_url, size: typeof a.size === 'number' ? a.size : 0 });
    }
  }
  const page = typeof r.html_url === 'string' && r.html_url.startsWith('https://github.com/') ? r.html_url : RELEASES_PAGE;
  return { tag: r.tag_name, page, assets };
}

export interface UpdaterDeps {
  version: string;
  host: Host;
  /** The PEM public key built into the app; empty when this build has none. */
  publicKey: string;
  /** Where downloads go while they're checked. */
  downloadDir: string;
  fetch: typeof globalThis.fetch;
  settings: { get(): { auto: boolean }; set(change: { auto: boolean }): unknown };
  changed(state: DesktopUpdateState): void;
  /** Runs, opens or puts in place the checked file. Resolves with what's left for the listener, if anything. */
  install(file: string, kind: InstallKind): Promise<string | undefined>;
  now?: () => number;
}

interface Ready {
  version: string;
  asset: ReleaseAsset;
  kind: InstallKind;
  sha256: string;
}

const coded = (code: string, message: string) => Object.assign(new Error(message), { code });

export class Updater {
  private state: DesktopUpdateState;
  private ready: Ready | null = null;
  private busy: Promise<DesktopUpdateState> | null = null;
  private timer: ReturnType<typeof setTimeout> | undefined;
  private readonly deps: UpdaterDeps;

  constructor(deps: UpdaterDeps) {
    this.deps = deps;
    this.state = { current: deps.version, auto: deps.settings.get().auto, step: 'idle' };
  }

  get current(): DesktopUpdateState {
    return this.state;
  }

  /** Starts the automatic checks, if they're on. */
  start(): void {
    this.schedule(AUTO_FIRST_MS);
  }

  stop(): void {
    clearTimeout(this.timer);
    this.timer = undefined;
  }

  setAuto(enabled: boolean): DesktopUpdateState {
    this.deps.settings.set({ auto: enabled });
    this.set({ auto: enabled });
    this.stop();
    if (enabled) this.schedule(AUTO_FIRST_MS);
    return this.state;
  }

  private schedule(delay: number): void {
    if (!this.state.auto) return;
    clearTimeout(this.timer);
    this.timer = setTimeout(() => {
      void this.check().finally(() => this.schedule(AUTO_EVERY_MS));
    }, delay);
    this.timer.unref?.();
  }

  private set(change: Partial<DesktopUpdateState>, replace = false): DesktopUpdateState {
    const base = { current: this.state.current, auto: this.state.auto };
    this.state = replace ? ({ ...base, ...change } as DesktopUpdateState) : { ...this.state, ...change };
    this.deps.changed(this.state);
    return this.state;
  }

  /** Looks for a newer release. One look at a time; a download in progress is left alone. */
  check(): Promise<DesktopUpdateState> {
    if (this.busy) return this.busy;
    this.busy = this.look().finally(() => {
      this.busy = null;
    });
    return this.busy;
  }

  private async look(): Promise<DesktopUpdateState> {
    const previous = this.state;
    this.set({ step: 'checking' });
    const checkedAt = (this.deps.now ?? Date.now)();
    try {
      const response = await this.deps.fetch(LATEST_RELEASE, {
        headers: { Accept: 'application/vnd.github+json', 'User-Agent': `NepTune/${this.deps.version}` },
        signal: AbortSignal.timeout(15_000),
      });
      if (response.status === 404) return this.set({ step: 'current', checkedAt }, true);
      if (!response.ok) throw new Error(`GitHub answered ${response.status}`);
      const release = readRelease(JSON.parse(new TextDecoder().decode(await this.small(response))));
      if (!release) throw new Error('GitHub sent a release this app can’t read');
      const latest = release.tag.replace(/^v/i, '');
      if (!isNewer(latest, this.deps.version)) {
        this.ready = null;
        return this.set({ step: 'current', latest, page: release.page, checkedAt }, true);
      }
      const offer = { step: 'available' as const, latest, page: release.page, checkedAt };
      const ready = await this.prepare(release, latest).catch((error: unknown) => (error instanceof Error ? error.message : String(error)));
      if (typeof ready === 'string') {
        this.ready = null;
        return this.set({ ...offer, installable: false, note: ready }, true);
      }
      this.ready = ready;
      return this.set({ ...offer, installable: true, file: ready.asset.name, size: ready.asset.size }, true);
    } catch (error) {
      const note = error instanceof Error ? error.message : String(error);
      // A failed look keeps an update already found.
      if (previous.step === 'available') return this.set({ ...previous, checkedAt });
      return this.set({ step: 'failed', note, page: RELEASES_PAGE, checkedAt }, true);
    }
  }

  /** The installer for this system, with its digest from the signed list; or why it can't be installed from here. */
  private async prepare(release: Release, latest: string): Promise<Ready> {
    if (!this.deps.publicKey.trim()) throw new Error('This build can’t check updates itself. Download it from the release page.');
    const picked = pickAsset(release.assets, this.deps.host);
    if (!picked) throw new Error('There’s no installer for this system that the app can run itself.');
    const sumsName = `NepTune-desktop-${release.tag}-SHA256SUMS.txt`;
    const sums = release.assets.find((a) => a.name === sumsName);
    const sig = release.assets.find((a) => a.name === `${sumsName}.sig`);
    if (!sums || !sig) throw new Error('This release isn’t signed for in-app updates.');
    const [sumsBytes, sigBytes] = await Promise.all([this.download(sums.url), this.download(sig.url)]);
    if (!signatureHolds(sumsBytes, new TextDecoder().decode(sigBytes), this.deps.publicKey)) {
      throw new Error('This release’s signature doesn’t match the app’s key, so it won’t be installed from here.');
    }
    const sha256 = parseSums(new TextDecoder().decode(sumsBytes)).get(picked.asset.name);
    if (!sha256) throw new Error('The signed list doesn’t include the installer for this system.');
    return { version: latest, asset: picked.asset, kind: picked.kind, sha256 };
  }

  private async download(url: string): Promise<Uint8Array> {
    const response = await this.deps.fetch(url, { redirect: 'follow', signal: AbortSignal.timeout(30_000) });
    if (!response.ok) throw new Error(`The download answered ${response.status}`);
    return this.small(response);
  }

  private async small(response: Response): Promise<Uint8Array> {
    const body = new Uint8Array(await response.arrayBuffer());
    if (body.length > SMALL_LIMIT) throw new Error('GitHub sent more than expected');
    return body;
  }

  /** Downloads the update, checks its SHA-256 against the signed list, and installs it. */
  install(): Promise<DesktopUpdateState> {
    if (this.busy) return this.busy;
    this.busy = this.fetchAndInstall().finally(() => {
      this.busy = null;
    });
    return this.busy;
  }

  private async fetchAndInstall(): Promise<DesktopUpdateState> {
    const ready = this.ready;
    if (!ready || this.state.step !== 'available' || !this.state.installable) {
      throw coded('forbidden', 'There’s no checked update to install.');
    }
    const offer = this.state;
    this.set({ step: 'downloading', received: 0, note: undefined });
    let dir: string | null = null;
    try {
      dir = join(this.deps.downloadDir, `neptune-${ready.version}-${Math.random().toString(36).slice(2, 10)}`);
      mkdirSync(dir, { recursive: true, mode: 0o700 });
      const part = join(dir, `${ready.asset.name}.part`);
      const digest = await this.save(ready.asset, part);
      if (digest !== ready.sha256) throw new Error('The download doesn’t match the signed checksum, so it was deleted.');
      const file = join(dir, ready.asset.name);
      await rename(part, file);
      const note = await this.deps.install(file, ready.kind);
      return this.set({ ...offer, step: 'opened', received: undefined, note }, true);
    } catch (error) {
      if (dir) rmSync(dir, { recursive: true, force: true });
      const note = error instanceof Error ? error.message : String(error);
      return this.set({ ...offer, note, received: undefined });
    }
  }

  /** Streams [asset] to [path], hashing as it goes; resolves with the hex SHA-256. */
  private async save(asset: ReleaseAsset, path: string): Promise<string> {
    const response = await this.deps.fetch(asset.url, { redirect: 'follow', signal: AbortSignal.timeout(30 * 60_000) });
    if (!response.ok || !response.body) throw new Error(`The download answered ${response.status}`);
    if (!response.url.startsWith('https://') && response.url !== '') throw new Error('The download left HTTPS');
    const hash = createHash('sha256');
    const out = createWriteStream(path, { mode: 0o600 });
    const done = new Promise<void>((resolve, reject) => {
      out.on('finish', resolve);
      out.on('error', reject);
    });
    // Heard below; until then a failure isn't an unhandled one.
    done.catch(() => undefined);
    let received = 0;
    let reported = 0;
    try {
      for await (const chunk of response.body as unknown as AsyncIterable<Uint8Array>) {
        received += chunk.length;
        if (received > INSTALLER_LIMIT || (asset.size > 0 && received > asset.size)) throw new Error('The download is bigger than the release says');
        hash.update(chunk);
        // A failed write (a full disk) never drains: [done] ends the wait with the reason.
        if (!out.write(chunk)) await Promise.race([once(out, 'drain'), done]);
        if (received - reported >= PROGRESS_EVERY) {
          reported = received;
          this.set({ received });
        }
      }
    } catch (error) {
      out.destroy();
      throw error;
    }
    out.end();
    await done;
    this.set({ received });
    return hash.digest('hex');
  }
}
