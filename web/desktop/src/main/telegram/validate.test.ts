import assert from 'node:assert/strict';
import { test } from 'node:test';
import { BadTelegramRequest, isTelegramMethod, TELEGRAM_METHODS, validateTelegramParams } from '@opentune/shared/telegram/validate';

const ok = (method: string, params: unknown) => assert.doesNotThrow(() => validateTelegramParams(method, params), `${method} ${JSON.stringify(params)}`);
const bad = (method: string, params: unknown) => assert.throws(() => validateTelegramParams(method, params), BadTelegramRequest, `${method} ${JSON.stringify(params)}`);

test('telegram ipc: methods without arguments take an empty object only', () => {
  for (const method of ['telegram.state', 'telegram.useQr', 'telegram.signOut', 'telegram.forgetKeys', 'telegram.chats', 'telegram.library', 'telegram.clearCache']) {
    ok(method, {});
    bad(method, { extra: 1 });
    bad(method, null);
    bad(method, []);
    bad(method, 'x');
  }
  bad('telegram.sendMessage', {});
  assert.ok(!isTelegramMethod('telegram.sendMessage'));
  assert.equal(TELEGRAM_METHODS.length, 19);
});

test('telegram ipc: sign-in arguments are strings of a bounded size', () => {
  ok('telegram.connect', { apiId: '123456', apiHash: '0123456789abcdef0123456789abcdef' });
  bad('telegram.connect', { apiId: 123456, apiHash: '0123456789abcdef0123456789abcdef' });
  bad('telegram.connect', { apiId: '1' });
  bad('telegram.connect', { apiId: '1', apiHash: 'x'.repeat(65) });
  bad('telegram.connect', { apiId: '', apiHash: 'x' });
  ok('telegram.submitPhone', { phone: '+44 7700 900123' });
  bad('telegram.submitPhone', { phone: '1'.repeat(33) });
  bad('telegram.submitPhone', { phone: ['+44'] });
  ok('telegram.submitCode', { code: '12345' });
  bad('telegram.submitCode', { code: 12345 });
  ok('telegram.submitPassword', { password: 'correct horse battery staple' });
  bad('telegram.submitPassword', { password: '' });
  bad('telegram.submitPassword', { password: 'x'.repeat(257) });
  bad('telegram.submitPassword', { password: 'a\0b' });
});

test('telegram ipc: chats, sync, cache and queue', () => {
  ok('telegram.setSources', { chatIds: [777, -1001234567890] });
  ok('telegram.setSources', { chatIds: [] });
  bad('telegram.setSources', { chatIds: ['777'] });
  bad('telegram.setSources', { chatIds: [1.5] });
  bad('telegram.setSources', { chatIds: [2 ** 60] });
  bad('telegram.setSources', { chatIds: [0] });
  bad('telegram.setSources', { chatIds: Array.from({ length: 501 }, (_, i) => i + 1) });
  ok('telegram.sync', { full: true });
  bad('telegram.sync', { full: 'yes' });
  bad('telegram.sync', {});
  ok('telegram.setCache', { limitMb: 2048, clearAfterDays: 7 });
  ok('telegram.setCache', { limitMb: 0, clearAfterDays: 0 });
  bad('telegram.setCache', { limitMb: 3000, clearAfterDays: 7 });
  bad('telegram.setCache', { limitMb: 2048, clearAfterDays: -1 });
  ok('telegram.queue', { ids: ['tg:AgADa1', 'dQw4w9WgXcQ'], playing: 'tg:AgADa1', next: null });
  bad('telegram.queue', { ids: ['tg:../x'], playing: null, next: null });
  bad('telegram.queue', { ids: [], playing: 5, next: null });
  bad('telegram.queue', { ids: 'tg:a', playing: null, next: null });
});
