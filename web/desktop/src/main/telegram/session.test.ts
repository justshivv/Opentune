import assert from 'node:assert/strict';
import { test } from 'node:test';
import { TelegramSession, type KeySafe } from '@opentune/shared/telegram/session';
import { TgError, type TelegramClient, type TgUpdate } from '@opentune/shared/telegram/types';

/** A TDLib that takes the parameters, then refuses the keys when sign-in starts, as Telegram does. */
function refusingClient() {
  const listeners = new Set<(u: TgUpdate) => void>();
  const emit = (u: TgUpdate) => listeners.forEach((l) => l(u));
  let closed!: () => void;
  const closedPromise = new Promise<void>((resolve) => (closed = resolve));
  const calls: string[] = [];
  const client = {
    onUpdate(listener: (u: TgUpdate) => void) {
      listeners.add(listener);
      return () => listeners.delete(listener);
    },
    authorizationState: async () => ({ type: 'wait-parameters' }),
    setParameters: async () => {
      calls.push('setParameters');
      queueMicrotask(() => emit({ type: 'auth', state: { type: 'wait-phone' } }));
    },
    requestQrCode: async () => {
      calls.push('requestQrCode');
      throw new TgError(400, 'API_ID_INVALID');
    },
    logOut: async () => {
      calls.push('logOut');
      queueMicrotask(() => {
        emit({ type: 'auth', state: { type: 'closed' } });
        closed();
      });
    },
    close: async () => {
      calls.push('close');
    },
  } as unknown as TelegramClient;
  return { client, closed: closedPromise, calls };
}

function memorySafe(): KeySafe & { entries: Map<string, string> } {
  const entries = new Map<string, string>();
  return {
    entries,
    get: (name) => entries.get(name) ?? null,
    set: async (name, value) => {
      if (value === null) entries.delete(name);
      else entries.set(name, value);
    },
    mode: () => 'keystore',
  };
}

const until = async (what: string, ok: () => boolean) => {
  for (let i = 0; i < 200 && !ok(); i++) await new Promise((r) => setTimeout(r, 5));
  assert.ok(ok(), `timed out waiting for ${what}`);
};

test('telegram session: keys Telegram refuses are forgotten, and the keys step comes back with the reason', async () => {
  const fake = refusingClient();
  const safe = memorySafe();
  let wiped = 0;
  const session = new TelegramSession({
    safe,
    create: () => ({ client: fake.client, closed: fake.closed }),
    data: { databaseDirectory: 'db', filesDirectory: 'files', wipe: () => void wiped++ },
    device: { model: 'Test', system: 'Test', appVersion: '1', language: 'en' },
    onReady: () => assert.fail('never signed in'),
    onSignedOut: () => undefined,
    changed: () => undefined,
  });

  await session.connect('1234567', '0123456789abcdef0123456789abcdef');
  await until('the keys step', () => session.state.step === 'keys');

  assert.deepEqual(session.problem, { kind: 'bad-keys' });
  assert.equal(session.busy, false);
  assert.equal(session.hasKeys, false, 'the refused keys aren’t kept');
  assert.equal(safe.entries.size, 0);
  assert.ok(wiped >= 1, 'TDLib’s local data is deleted');
  assert.deepEqual(fake.calls, ['setParameters', 'requestQrCode', 'logOut']);
});

test('telegram session: keys a locked keyring keeps back are not taken for gone', async () => {
  const fake = refusingClient();
  let wiped = 0;
  const session = new TelegramSession({
    safe: { ...memorySafe(), locked: () => true },
    create: () => ({ client: fake.client, closed: fake.closed }),
    data: { databaseDirectory: 'db', filesDirectory: 'files', wipe: () => void wiped++ },
    device: { model: 'Test', system: 'Test', appVersion: '1', language: 'en' },
    onReady: () => undefined,
    onSignedOut: () => undefined,
    changed: () => undefined,
  });
  session.start();
  await new Promise((r) => setTimeout(r, 20));
  assert.equal(wiped, 0, 'the library stays for when the keyring opens');
  assert.deepEqual(fake.calls, []);
});
