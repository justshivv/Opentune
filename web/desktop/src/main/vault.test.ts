import assert from 'node:assert/strict';
import { mkdtempSync, readFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { after, mock, test } from 'node:test';

/** The keyring: there or not, and refusing everything for a while when it's locked. */
const keyring = { there: true, locked: false };
mock.module('electron', {
  namedExports: {
    safeStorage: {
      getSelectedStorageBackend: () => (keyring.there ? 'gnome_libsecret' : 'basic_text'),
      isAsyncEncryptionAvailable: async () => keyring.there,
      encryptStringAsync: async (s: string) => Buffer.from(`sealed:${s}`),
      decryptStringAsync: async (b: Buffer) => {
        if (keyring.locked) throw new Error('temporarily unavailable');
        return { result: b.toString().slice('sealed:'.length), shouldReEncrypt: false };
      },
    },
  },
});
const { Vault } = await import('./vault.ts');
const dir = mkdtempSync(join(tmpdir(), 'neptune-vault-'));
after(() => rmSync(dir, { recursive: true, force: true }));

test('sign-ins outlast a start where the keyring was locked or missing', { skip: process.platform !== 'linux' }, async () => {
  const file = join(dir, 'secrets.json');
  const names = () => Object.keys((JSON.parse(readFileSync(file, 'utf8')) as { entries: object }).entries).sort();
  let vault = await Vault.open(file);
  await vault.set('yt.session', 'COOKIE');
  await vault.set('spotify.session', 'SP');

  keyring.locked = true;
  vault = await Vault.open(file);
  assert.equal(vault.get('yt.session'), null);
  assert.equal(vault.locked('yt.session'), true);
  // Saving something else, and signing out of one, leaves the other.
  await vault.set('localApi.token', 'x');
  await vault.set('spotify.session', null);
  assert.deepEqual(names(), ['localApi.token', 'yt.session']);

  keyring.locked = false;
  vault = await Vault.open(file);
  assert.equal(vault.get('yt.session'), 'COOKIE');
  assert.equal(vault.locked('yt.session'), false);

  keyring.there = false;
  vault = await Vault.open(file);
  assert.equal(vault.get('yt.session'), null);
  keyring.there = true;
  assert.equal((await Vault.open(file)).get('yt.session'), 'COOKIE');
});
