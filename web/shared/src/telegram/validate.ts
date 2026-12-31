import { CLEAR_AFTER_DAYS, LIMITS_MB } from './cache.ts';

/**
 * Shape checks for the page's `telegram.*` requests, before main uses any of them (the
 * extension's validate.ts, for these methods): types, sizes and the few choices, so a
 * malformed or oversized request is refused with the bridge's `protocol` code.
 */

export class BadTelegramRequest extends Error {
  readonly code = 'protocol';
}

function fail(message: string): never {
  throw new BadTelegramRequest(`Malformed request: ${message}`);
}

const NO_PARAMS = [
  'telegram.state',
  'telegram.resendCode',
  'telegram.useQr',
  'telegram.usePhone',
  'telegram.dismissProblem',
  'telegram.signOut',
  'telegram.forgetKeys',
  'telegram.chats',
  'telegram.library',
  'telegram.cacheSize',
  'telegram.clearCache',
];

/** What each method takes: its keys, every one required. */
const KEYS: Record<string, readonly string[]> = {
  'telegram.connect': ['apiId', 'apiHash'],
  'telegram.submitPhone': ['phone'],
  'telegram.submitCode': ['code'],
  'telegram.submitPassword': ['password'],
  'telegram.setSources': ['chatIds'],
  'telegram.sync': ['full'],
  'telegram.setCache': ['limitMb', 'clearAfterDays'],
  'telegram.queue': ['ids', 'playing', 'next'],
};

export const TELEGRAM_METHODS: readonly string[] = [...NO_PARAMS, ...Object.keys(KEYS)];

export const isTelegramMethod = (method: string): boolean => TELEGRAM_METHODS.includes(method);

function text(value: unknown, what: string, max: number, min = 0): string {
  if (typeof value !== 'string') fail(`${what} must be a string`);
  if (value.length > max) fail(`${what} is longer than ${max} characters`);
  if (value.length < min) fail(`${what} is empty`);
  if (value.includes('\0')) fail(`${what} has a NUL in it`);
  return value;
}

function songId(value: unknown, what: string): void {
  const id = text(value, what, 256);
  if (!/^tg:[A-Za-z0-9_-]+$/.test(id) && !/^[A-Za-z0-9_-]{1,64}$/.test(id)) fail(`${what} isn't a song id`);
}

/** Throws unless [params] are what [method] takes. */
export function validateTelegramParams(method: string, value: unknown): void {
  if (!isTelegramMethod(method)) fail(`${method} isn't a Telegram method`);
  if (value === null || typeof value !== 'object' || Array.isArray(value)) fail('params must be an object');
  const params = value as Record<string, unknown>;
  const allowed = KEYS[method] ?? [];
  for (const key of Object.keys(params)) if (!allowed.includes(key)) fail(`${method} doesn't take ${key.slice(0, 40)}`);
  for (const key of allowed) if (!(key in params)) fail(`${key} is missing`);
  switch (method) {
    case 'telegram.connect':
      text(params.apiId, 'apiId', 16, 1);
      text(params.apiHash, 'apiHash', 64, 1);
      return;
    case 'telegram.submitPhone':
      text(params.phone, 'phone', 32, 1);
      return;
    case 'telegram.submitCode':
      text(params.code, 'code', 16, 1);
      return;
    case 'telegram.submitPassword':
      text(params.password, 'password', 256, 1);
      return;
    case 'telegram.setSources': {
      const ids = params.chatIds;
      if (!Array.isArray(ids) || ids.length > 500) fail('chatIds must be a list of at most 500');
      ids.forEach((id, i) => {
        if (typeof id !== 'number' || !Number.isSafeInteger(id) || id === 0) fail(`chatIds[${i}] isn't a chat id`);
      });
      return;
    }
    case 'telegram.sync':
      if (typeof params.full !== 'boolean') fail('full must be true or false');
      return;
    case 'telegram.setCache':
      if (!LIMITS_MB.includes(params.limitMb as number)) fail(`limitMb must be one of ${LIMITS_MB.join(', ')}`);
      if (!CLEAR_AFTER_DAYS.includes(params.clearAfterDays as number)) fail(`clearAfterDays must be one of ${CLEAR_AFTER_DAYS.join(', ')}`);
      return;
    case 'telegram.queue': {
      const ids = params.ids;
      if (!Array.isArray(ids) || ids.length > 2000) fail('ids must be a list of at most 2000');
      ids.forEach((id, i) => songId(id, `ids[${i}]`));
      for (const key of ['playing', 'next'] as const) if (params[key] !== null) songId(params[key], key);
      return;
    }
    default:
      return;
  }
}
