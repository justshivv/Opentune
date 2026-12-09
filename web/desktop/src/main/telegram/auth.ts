import type { TelegramProblem, TelegramStep } from '@opentune/shared/bridge';
import { TgError, type TgAuth } from './types.ts';

/**
 * Signing in, as the page shows it (the phone app's TelegramAuth.kt and TelegramKeys.kt):
 * TDLib's step as the page's, an error as something the page can say plainly, and the
 * checks made on what's typed before Telegram is asked.
 */

/** The page's step for TDLib's. */
export function stepOf(auth: TgAuth, name: string | null): TelegramStep {
  switch (auth.type) {
    case 'wait-parameters':
    case 'closing':
    case 'closed':
      return { step: 'starting' };
    case 'wait-phone':
      return { step: 'phone' };
    case 'wait-code':
      return { step: 'code', viaTelegram: auth.viaTelegram, length: auth.length, nextInSeconds: auth.nextInSeconds, canResend: auth.canResend };
    case 'wait-password':
      return { step: 'password', hint: auth.hint };
    case 'wait-qr':
      return { step: 'qr', link: auth.link };
    case 'wait-registration':
      return { step: 'no-account' };
    case 'wait-other':
      return { step: 'finish-in-telegram' };
    case 'ready':
      return { step: 'ready', name: name ?? '' };
    case 'logging-out':
      return { step: 'signing-out' };
  }
}

/** FLOOD_WAIT_120, FLOOD_PREMIUM_WAIT_30, "Too Many Requests: retry after 120". */
const WAIT = /(?:WAIT_|retry after )(\d+)/;

/** Node's own network failures, as thrown by sockets and DNS. */
const NETWORK_CODES = new Set(['ECONNRESET', 'ECONNREFUSED', 'ENOTFOUND', 'ETIMEDOUT', 'EAI_AGAIN', 'ENETUNREACH', 'EHOSTUNREACH']);

/** What [error] means for the listener. The message is matched by Telegram's own error names, never shown raw for known ones. */
export function problemOf(error: unknown): TelegramProblem {
  if (!(error instanceof TgError)) {
    const code = (error as { code?: unknown } | null)?.code;
    if (typeof code === 'string' && NETWORK_CODES.has(code)) return { kind: 'network' };
    return { kind: 'other', message: error instanceof Error ? error.name : 'Unknown error' };
  }
  const m = error.message;
  const wait = WAIT.exec(m);
  if (wait && (error.code === 429 || m.includes('FLOOD') || m.includes('retry after'))) return { kind: 'flood-wait', seconds: Number(wait[1]) };
  if (error.code === 429) return { kind: 'flood-wait', seconds: 0 };
  if (m.includes('PHONE_CODE_INVALID') || m.includes('PHONE_CODE_EMPTY') || m.includes('CODE_INVALID')) return { kind: 'wrong-code' };
  if (m.includes('PHONE_CODE_EXPIRED') || m.includes('CODE_EXPIRED')) return { kind: 'code-expired' };
  if (m.includes('PASSWORD_HASH_INVALID') || m.includes('PASSWORD_INVALID')) return { kind: 'wrong-password' };
  if (m.includes('PHONE_NUMBER_INVALID') || m.includes('PHONE_NUMBER_BANNED') || m.includes('PHONE_NUMBER_FLOOD')) return { kind: 'bad-phone' };
  if (m.includes('API_ID_INVALID') || m.includes('API_ID_PUBLISHED_FLOOD') || m.includes('API_HASH')) return { kind: 'bad-keys' };
  // TDLib's own answers when a request can't reach Telegram.
  if (m.includes('Connection') || m.toLowerCase().includes('network') || (error.code === 500 && m.includes('Request aborted'))) return { kind: 'network' };
  return { kind: 'other', message: m.slice(0, 200) };
}

/** A phone number as Telegram takes it: digits with a leading +, spaces, dashes, dots and brackets dropped. Null when it can't be one. */
export function normalizePhone(text: string): string | null {
  const trimmed = text.trim();
  const digits = trimmed.replace(/\D/g, '');
  if (digits.length < 7 || digits.length > 15) return null;
  if (/[^\d +\-().]/.test(trimmed)) return null;
  return `+${digits}`;
}

/** A login code: its digits, or null. */
export function normalizeCode(text: string): string | null {
  const digits = text.replace(/\D/g, '');
  return digits.length >= 3 && digits.length <= 8 ? digits : null;
}

/** An API ID is a positive number; an API hash is 32 hex digits, as my.telegram.org gives them. */
export function validId(text: string): number | null {
  const trimmed = text.trim();
  if (!/^\d{1,10}$/.test(trimmed)) return null;
  const n = Number(trimmed);
  return n > 0 && n <= 2_147_483_647 ? n : null;
}

export function validHash(text: string): string | null {
  const hash = text.trim().toLowerCase();
  return /^[0-9a-f]{32}$/.test(hash) ? hash : null;
}
