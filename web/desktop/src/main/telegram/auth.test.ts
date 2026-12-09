import assert from 'node:assert/strict';
import { test } from 'node:test';
import { normalizeCode, normalizePhone, problemOf, stepOf, validHash, validId } from '@opentune/shared/telegram/auth';
import { auth } from '@opentune/shared/telegram/tdjson';
import { TgError } from '@opentune/shared/telegram/types';

test('telegram auth: TDLib’s states as tdl hands them back', () => {
  assert.deepEqual(auth({ _: 'authorizationStateWaitTdlibParameters' }), { type: 'wait-parameters' });
  assert.deepEqual(auth({ '@type': 'authorizationStateWaitPhoneNumber' }), { type: 'wait-phone' });
  assert.deepEqual(
    auth({
      _: 'authorizationStateWaitCode',
      code_info: {
        _: 'authenticationCodeInfo',
        phone_number: '+447700900123',
        type: { _: 'authenticationCodeTypeTelegramMessage', length: 5 },
        next_type: { _: 'authenticationCodeTypeSms', length: 5 },
        timeout: 60,
      },
    }),
    { type: 'wait-code', viaTelegram: true, length: 5, nextInSeconds: 60, canResend: true },
  );
  assert.deepEqual(
    auth({ _: 'authorizationStateWaitCode', code_info: { _: 'authenticationCodeInfo', type: { _: 'authenticationCodeTypeSms', length: 6 }, next_type: null, timeout: 0 } }),
    { type: 'wait-code', viaTelegram: false, length: 6, nextInSeconds: 0, canResend: false },
  );
  assert.deepEqual(auth({ _: 'authorizationStateWaitPassword', password_hint: 'cat', has_recovery_email_address: false }), { type: 'wait-password', hint: 'cat' });
  assert.deepEqual(auth({ _: 'authorizationStateWaitOtherDeviceConfirmation', link: 'tg://login?token=AQID' }), { type: 'wait-qr', link: 'tg://login?token=AQID' });
  assert.deepEqual(auth({ _: 'authorizationStateWaitRegistration' }), { type: 'wait-registration' });
  assert.deepEqual(auth({ _: 'authorizationStateReady' }), { type: 'ready' });
  assert.deepEqual(auth({ _: 'authorizationStateClosed' }), { type: 'closed' });
  // Steps only Telegram's own apps take.
  assert.deepEqual(auth({ _: 'authorizationStateWaitEmailAddress' }), { type: 'wait-other' });
  assert.deepEqual(auth({ _: 'authorizationStateWaitPremiumPurchase' }), { type: 'wait-other' });
});

test('telegram auth: the page’s step for each of TDLib’s', () => {
  assert.deepEqual(stepOf({ type: 'wait-parameters' }, null), { step: 'starting' });
  assert.deepEqual(stepOf({ type: 'closed' }, null), { step: 'starting' });
  assert.deepEqual(stepOf({ type: 'wait-phone' }, null), { step: 'phone' });
  assert.deepEqual(stepOf({ type: 'wait-code', viaTelegram: false, length: 5, nextInSeconds: 30, canResend: true }, null), {
    step: 'code',
    viaTelegram: false,
    length: 5,
    nextInSeconds: 30,
    canResend: true,
  });
  assert.deepEqual(stepOf({ type: 'wait-password', hint: '' }, null), { step: 'password', hint: '' });
  assert.deepEqual(stepOf({ type: 'wait-qr', link: 'tg://login?token=x' }, null), { step: 'qr', link: 'tg://login?token=x' });
  assert.deepEqual(stepOf({ type: 'wait-registration' }, null), { step: 'no-account' });
  assert.deepEqual(stepOf({ type: 'wait-other' }, null), { step: 'finish-in-telegram' });
  assert.deepEqual(stepOf({ type: 'ready' }, 'Ada Lovelace'), { step: 'ready', name: 'Ada Lovelace' });
  assert.deepEqual(stepOf({ type: 'ready' }, null), { step: 'ready', name: '' });
  assert.deepEqual(stepOf({ type: 'logging-out' }, null), { step: 'signing-out' });
});

test('telegram auth: Telegram’s errors as plain problems', () => {
  assert.deepEqual(problemOf(new TgError(400, 'PHONE_CODE_INVALID')), { kind: 'wrong-code' });
  assert.deepEqual(problemOf(new TgError(400, 'PHONE_CODE_EMPTY')), { kind: 'wrong-code' });
  assert.deepEqual(problemOf(new TgError(400, 'PHONE_CODE_EXPIRED')), { kind: 'code-expired' });
  assert.deepEqual(problemOf(new TgError(400, 'PASSWORD_HASH_INVALID')), { kind: 'wrong-password' });
  assert.deepEqual(problemOf(new TgError(400, 'PHONE_NUMBER_INVALID')), { kind: 'bad-phone' });
  assert.deepEqual(problemOf(new TgError(400, 'PHONE_NUMBER_BANNED')), { kind: 'bad-phone' });
  assert.deepEqual(problemOf(new TgError(400, 'API_ID_INVALID')), { kind: 'bad-keys' });
  assert.deepEqual(problemOf(new TgError(400, 'API_ID_PUBLISHED_FLOOD')), { kind: 'bad-keys' });
  assert.deepEqual(problemOf(new TgError(429, 'Too Many Requests: retry after 120')), { kind: 'flood-wait', seconds: 120 });
  assert.deepEqual(problemOf(new TgError(420, 'FLOOD_WAIT_37')), { kind: 'flood-wait', seconds: 37 });
  assert.deepEqual(problemOf(new TgError(420, 'FLOOD_PREMIUM_WAIT_5')), { kind: 'flood-wait', seconds: 5 });
  assert.deepEqual(problemOf(new TgError(429, 'Too Many Requests')), { kind: 'flood-wait', seconds: 0 });
  assert.deepEqual(problemOf(new TgError(500, 'Request aborted')), { kind: 'network' });
  assert.deepEqual(problemOf(Object.assign(new Error('getaddrinfo'), { code: 'ENOTFOUND' })), { kind: 'network' });
  assert.deepEqual(problemOf(new TgError(400, 'SESSION_PASSWORD_NEEDED')), { kind: 'other', message: 'SESSION_PASSWORD_NEEDED' });
  // Anything else names only the kind of error: its message might quote what was typed.
  assert.deepEqual(problemOf(new TypeError('the code 12345 was wrong')), { kind: 'other', message: 'TypeError' });
});

test('telegram auth: what’s typed is checked before Telegram is asked', () => {
  assert.equal(normalizePhone('+44 7700 900123'), '+447700900123');
  assert.equal(normalizePhone('(415) 555-0100'), '+4155550100');
  assert.equal(normalizePhone('1.415.555.0100'), '+14155550100');
  assert.equal(normalizePhone('12345'), null);
  assert.equal(normalizePhone('+44 7700 900123 ext 4'), null);
  assert.equal(normalizePhone('1234567890123456'), null);
  assert.equal(normalizeCode(' 12 345 '), '12345');
  assert.equal(normalizeCode('12'), null);
  assert.equal(normalizeCode('123456789'), null);
  assert.equal(validId(' 1234567 '), 1234567);
  assert.equal(validId('0'), null);
  assert.equal(validId('-5'), null);
  assert.equal(validId('12ab'), null);
  assert.equal(validId('99999999999'), null);
  assert.equal(validHash(' 0123456789ABCDEF0123456789abcdef '), '0123456789abcdef0123456789abcdef');
  assert.equal(validHash('0123456789abcdef'), null);
  assert.equal(validHash('g123456789abcdef0123456789abcdef'), null);
});
