/**
 * Byte ranges as a media element asks for them (RFC 9110 §14), and what a cover file is: the
 * pure part of serving Telegram files to the player, used by the desktop app's neptune-tg:
 * scheme (web/desktop/src/main/telegram/stream.ts).
 */

/** One read's most: about a second or two of lossless audio, half a TDLib part. */
export const CHUNK = 512 * 1024;

/** An inclusive byte range. */
export interface ByteRange {
  start: number;
  end: number;
}

/**
 * The part a Range header asks for, of a file [size] bytes long (RFC 9110 §14): null for the
 * whole file (no header, or one that can't be read, which is then ignored as the RFC says), or
 * 'unsatisfiable' when it starts past the end. Only the first of several ranges is served.
 */
export function parseRange(header: string | null | undefined, size: number): ByteRange | 'unsatisfiable' | null {
  if (!header) return null;
  const match = /^\s*bytes\s*=\s*(\d*)\s*-\s*(\d*)\s*(?:,.*)?$/i.exec(header);
  if (!match) return null;
  const [, first = '', last = ''] = match;
  if (first === '' && last === '') return null;
  if (first === '') {
    // The last [suffix] bytes.
    const suffix = Number(last);
    if (suffix === 0 || size <= 0) return 'unsatisfiable';
    return { start: Math.max(0, size - suffix), end: size - 1 };
  }
  const start = Number(first);
  if (start >= size) return 'unsatisfiable';
  const end = last === '' ? size - 1 : Number(last);
  if (end < start) return null;
  return { start, end: Math.min(end, size - 1) };
}

/** The response headers for [range] of a [size]-byte file. */
export function rangeHeaders(range: ByteRange | null, size: number): { status: 200 | 206; headers: Record<string, string> } {
  if (!range) return { status: 200, headers: { 'content-length': String(size), 'accept-ranges': 'bytes' } };
  return {
    status: 206,
    headers: { 'content-length': String(range.end - range.start + 1), 'content-range': `bytes ${range.start}-${range.end}/${size}`, 'accept-ranges': 'bytes' },
  };
}

/** The reads that cover [range], each at most [chunk] bytes. */
export function chunksOf(range: ByteRange, chunk = CHUNK): ByteRange[] {
  const parts: ByteRange[] = [];
  for (let at = range.start; at <= range.end; at += chunk) parts.push({ start: at, end: Math.min(range.end, at + chunk - 1) });
  return parts;
}

/** What a cover file is, by its first bytes. */
export function imageType(bytes: Uint8Array): string {
  if (bytes[0] === 0x89 && bytes[1] === 0x50) return 'image/png';
  if (bytes[0] === 0x52 && bytes[1] === 0x49 && bytes[8] === 0x57) return 'image/webp';
  return 'image/jpeg';
}
