import assert from 'node:assert/strict';
import { createHash, generateKeyPairSync, sign } from 'node:crypto';
import { mkdtempSync, readdirSync, readFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import type { DesktopUpdateState } from '@opentune/shared/bridge';
import { isNewer, LATEST_RELEASE, parseSums, pickAsset, signatureHolds, Updater, type Host, type InstallKind, type ReleaseAsset } from './updates.ts';

const keys = generateKeyPairSync('ed25519');
const PUBLIC = keys.publicKey.export({ type: 'spki', format: 'pem' }).toString();
const other = generateKeyPairSync('ed25519');
const OTHER_PUBLIC = other.publicKey.export({ type: 'spki', format: 'pem' }).toString();

const signed = (data: Uint8Array, key = keys.privateKey) => sign(null, data, key).toString('base64');
const sha = (data: Uint8Array) => createHash('sha256').update(data).digest('hex');
const bytes = (text: string) => new TextEncoder().encode(text);

const asset = (name: string): ReleaseAsset => ({ name, url: `https://github.com/dl/${name}`, size: 0 });

test('versions compare by number, and a non-version is never newer', () => {
  assert.equal(isNewer('v1.2.0', '1.1.0'), true);
  assert.equal(isNewer('1.10.0', '1.9.3'), true);
  assert.equal(isNewer('v1.2', '1.2.0'), false);
  assert.equal(isNewer('1.2.0', '1.2.0'), false);
  assert.equal(isNewer('1.1.9', '1.2.0'), false);
  assert.equal(isNewer('nightly', '1.2.0'), false);
  assert.equal(isNewer('2.0.0-beta.1', '1.9.0'), true);
});

test('picks this system’s installer, and nothing it can’t install itself', () => {
  const assets = [
    // The Kotlin app's files share some endings with this app's; they're never picked.
    'NepTune-Classic-v1.2.0-linux-x86_64.AppImage',
    'NepTune-Classic-v1.2.0-linux-amd64.deb',
    'NepTune-1.2.0-win-x64.exe',
    'NepTune-1.2.0-win-arm64.exe',
    'NepTune-1.2.0-mac-arm64.dmg',
    'NepTune-1.2.0-mac-x64.dmg',
    'NepTune-1.2.0-linux-x86_64.AppImage',
    'NepTune-1.2.0-linux-amd64.deb',
    'NepTune-desktop-v1.2.0-SHA256SUMS.txt',
    'NepTune-Classic-v1.2.0-windows-x64-setup.exe',
  ].map(asset);
  const at = (host: Partial<Host>) => pickAsset(assets, { platform: 'linux', arch: 'x64', execPath: '/usr/bin/x', ...host });
  assert.deepEqual(at({ platform: 'win32', arch: 'arm64' })?.asset.name, 'NepTune-1.2.0-win-arm64.exe');
  assert.equal(at({ platform: 'win32' })?.kind, 'run');
  assert.deepEqual(at({ platform: 'darwin', arch: 'arm64' }), { asset: assets[4], kind: 'open' });
  assert.deepEqual(at({ appImage: '/home/me/NepTune.AppImage' }), { asset: assets[6], kind: 'replace-appimage' });
  assert.deepEqual(at({ execPath: '/opt/NepTune/neptune' }), { asset: assets[7], kind: 'open' });
  // Run from an unpacked folder: no installer fits.
  assert.equal(at({}), null);
  assert.equal(at({ platform: 'freebsd' }), null);
});

test('reads sha256sum output, text and binary mode', () => {
  const a = 'a'.repeat(64);
  const b = 'B'.repeat(64);
  const sums = parseSums(`${a}  NepTune-1.2.0-win-x64.exe\n${b} *NepTune-1.2.0-mac-x64.dmg\r\nnot a line\n`);
  assert.equal(sums.get('NepTune-1.2.0-win-x64.exe'), a);
  assert.equal(sums.get('NepTune-1.2.0-mac-x64.dmg'), 'b'.repeat(64));
  assert.equal(sums.size, 2);
});

test('a signature holds only for the same bytes and the same key', () => {
  const data = bytes('list');
  const sig = signed(data);
  assert.equal(signatureHolds(data, sig, PUBLIC), true);
  assert.equal(signatureHolds(data, `${sig}\n`, PUBLIC), true);
  assert.equal(signatureHolds(bytes('list '), sig, PUBLIC), false);
  assert.equal(signatureHolds(data, sig, OTHER_PUBLIC), false);
  assert.equal(signatureHolds(data, sig, ''), false);
  assert.equal(signatureHolds(data, 'not base64 at all', PUBLIC), false);
  const rsa = generateKeyPairSync('rsa', { modulusLength: 1024 }).publicKey.export({ type: 'spki', format: 'pem' }).toString();
  assert.equal(signatureHolds(data, sig, rsa), false);
});

interface Fixture {
  version?: string;
  publicKey?: string;
  installer?: Uint8Array;
  /** What the list says the installer's digest is; the real one by default. */
  listed?: Uint8Array;
  signWith?: typeof keys.privateKey | null;
}

function setUp(f: Fixture = {}) {
  const installer = f.installer ?? bytes('the installer');
  const name = 'NepTune-1.3.0-win-x64.exe';
  const tag = 'v1.3.0';
  const sumsName = `NepTune-desktop-${tag}-SHA256SUMS.txt`;
  const sums = bytes(`${sha(f.listed ?? installer)}  ${name}\n${'0'.repeat(64)}  NepTune-1.3.0-mac-x64.dmg\n`);
  const files = new Map<string, Uint8Array>([
    [name, installer],
    [sumsName, sums],
  ]);
  if (f.signWith !== null) files.set(`${sumsName}.sig`, bytes(signed(sums, f.signWith ?? keys.privateKey)));
  const release = {
    tag_name: tag,
    html_url: `https://github.com/justshivv/Opentune/releases/tag/${tag}`,
    assets: [...files].map(([n, b]) => ({ name: n, browser_download_url: `https://github.com/dl/${n}`, size: b.length })),
  };
  const fetched: string[] = [];
  const fakeFetch = (async (input: string | URL | Request) => {
    const url = String(input);
    fetched.push(url);
    if (url === LATEST_RELEASE) return new Response(JSON.stringify(release));
    const file = files.get(url.replace('https://github.com/dl/', ''));
    return file ? new Response(Buffer.from(file)) : new Response('missing', { status: 404 });
  }) as typeof globalThis.fetch;
  const installs: { file: string; kind: InstallKind; content: string }[] = [];
  const states: DesktopUpdateState[] = [];
  let auto = true;
  const downloadDir = mkdtempSync(join(tmpdir(), 'neptune-update-test-'));
  const updater = new Updater({
    version: f.version ?? '1.2.0',
    host: { platform: 'win32', arch: 'x64', execPath: 'C:\\NepTune\\NepTune.exe' },
    publicKey: f.publicKey ?? PUBLIC,
    downloadDir,
    fetch: fakeFetch,
    settings: { get: () => ({ auto }), set: (c) => (auto = c.auto) },
    changed: (s) => states.push(s),
    async install(file, kind) {
      installs.push({ file, kind, content: readFileSync(file, 'utf8') });
      return 'Installer running';
    },
    now: () => 1_000,
  });
  return { updater, installs, states, fetched, downloadDir, name };
}

test('finds a signed update, downloads it, checks it and installs it', async () => {
  const { updater, installs, states, name } = setUp();
  const found = await updater.check();
  assert.equal(found.step, 'available');
  assert.equal(found.installable, true);
  assert.equal(found.latest, '1.3.0');
  assert.equal(found.file, name);
  assert.equal(found.checkedAt, 1_000);
  assert.ok(states.some((s) => s.step === 'checking'));

  const done = await updater.install();
  assert.equal(done.step, 'opened');
  assert.equal(done.note, 'Installer running');
  assert.equal(installs.length, 1);
  assert.equal(installs[0]!.kind, 'run');
  assert.equal(installs[0]!.content, 'the installer');
  assert.ok(installs[0]!.file.endsWith(name));
  assert.ok(states.some((s) => s.step === 'downloading'));
});

test('an installer that doesn’t match the signed list is deleted, never installed', async () => {
  const { updater, installs, downloadDir } = setUp({ listed: bytes('something else') });
  assert.equal((await updater.check()).installable, true);
  const after = await updater.install();
  assert.equal(after.step, 'available');
  assert.match(after.note ?? '', /doesn’t match the signed checksum/);
  assert.equal(installs.length, 0);
  assert.deepEqual(readdirSync(downloadDir), []);
});

test('a list signed with another key, or not signed, only offers the release page', async () => {
  for (const fixture of [{ signWith: other.privateKey }, { signWith: null }, { publicKey: '' }] satisfies Fixture[]) {
    const { updater, installs } = setUp(fixture);
    const found = await updater.check();
    assert.equal(found.step, 'available');
    assert.equal(found.installable, false);
    assert.ok(found.page?.startsWith('https://github.com/'));
    assert.ok(found.note);
    await assert.rejects(updater.install(), (e: { code?: string }) => e.code === 'forbidden');
    assert.equal(installs.length, 0);
  }
});

test('no key built in: nothing is downloaded beyond the release itself', async () => {
  const { updater, fetched } = setUp({ publicKey: '' });
  await updater.check();
  assert.deepEqual(fetched, [LATEST_RELEASE]);
});

test('the same version or an older one is current', async () => {
  for (const version of ['1.3.0', '1.4.0']) {
    const { updater } = setUp({ version });
    const state = await updater.check();
    assert.equal(state.step, 'current');
    assert.equal(state.installable, undefined);
  }
});

test('a failed look keeps an update already found', async () => {
  const { updater } = setUp();
  await updater.check();
  // Swap in a fetch that fails, on the same updater.
  (updater as unknown as { deps: { fetch: typeof fetch } }).deps.fetch = (async () => {
    throw new TypeError('fetch failed');
  }) as typeof fetch;
  const after = await updater.check();
  assert.equal(after.step, 'available');
  assert.equal(after.installable, true);
});

test('turning automatic checks off is kept', () => {
  const { updater, states } = setUp();
  assert.equal(updater.current.auto, true);
  assert.equal(updater.setAuto(false).auto, false);
  assert.equal(states.at(-1)?.auto, false);
  updater.stop();
});
