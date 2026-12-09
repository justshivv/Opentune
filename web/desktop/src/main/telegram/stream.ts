import { open, readFile } from 'node:fs/promises';
import { join } from 'node:path';
import type { InUse } from './cache.ts';
import { TelegramFiles, TelegramFileReader, NotFound } from './files.ts';
import { contentTypeOf } from './formats.ts';
import type { TelegramStore } from './store.ts';
import { fileLength, type TgFile } from './types.ts';

/**
 * The page plays Telegram songs from neptune-tg://media/<unique id>, a scheme the main process
 * registers as privileged (standard, secure, streaming, CORS) and answers here; covers come
 * from neptune-tg://art/<unique id>. A request is answered with what TDLib has of the file, and
 * a Range request (the media element's, for every seek) with that part, fetched from Telegram
 * as it's read: downloadFile from the offset asked, then readFilePart; a file already complete
 * is read from disk.
 */

export const STREAM_SCHEME = 'neptune-tg';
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

export interface StreamDeps {
  store: TelegramStore;
  files: TelegramFiles;
  reader: TelegramFileReader;
  inUse: InUse;
  artDir: string;
  /** The origin allowed to read the answers (the app's page). */
  origin: string;
  /** The player let go of a file: unless it opens it again soon, TDLib stops fetching the rest. */
  released(fileId: number, uniqueId: string): void;
}

const plain = (status: number, text: string, origin: string) =>
  new Response(text, { status, headers: { 'content-type': 'text/plain; charset=utf-8', 'access-control-allow-origin': origin } });

export class TelegramStreamer {
  private readonly deps: StreamDeps;

  constructor(deps: StreamDeps) {
    this.deps = deps;
  }

  async handle(request: Request): Promise<Response> {
    const { origin } = this.deps;
    if (request.method !== 'GET' && request.method !== 'HEAD') return plain(405, 'Method not allowed', origin);
    let url: URL;
    try {
      url = new URL(request.url);
    } catch {
      return plain(400, 'Bad request', origin);
    }
    let id: string;
    try {
      id = decodeURIComponent(url.pathname.replace(/^\/+/, ''));
    } catch {
      return plain(400, 'Bad request', origin);
    }
    if (!id || id.length > 256 || /[/\\\0]/.test(id)) return plain(404, 'Not found', origin);
    if (url.host === 'art') return this.art(id);
    if (url.host === 'media') return this.media(id, request);
    return plain(404, 'Not found', origin);
  }

  private async art(uniqueId: string): Promise<Response> {
    const name = this.deps.store.track(uniqueId)?.thumbArt;
    if (!name) return plain(404, 'Not found', this.deps.origin);
    try {
      const bytes = await readFile(join(this.deps.artDir, name));
      return new Response(bytes, {
        status: 200,
        headers: { 'content-type': imageType(bytes), 'access-control-allow-origin': this.deps.origin, 'cache-control': 'max-age=86400' },
      });
    } catch {
      return plain(404, 'Not found', this.deps.origin);
    }
  }

  private async media(uniqueId: string, request: Request): Promise<Response> {
    const { store, files, origin } = this.deps;
    const track = store.track(uniqueId);
    if (!track) return plain(404, 'This song isn’t in your Telegram library', origin);
    let file: TgFile;
    try {
      file = (await files.locate(track)).file;
    } catch (error) {
      return plain(error instanceof NotFound ? 404 : 502, error instanceof Error ? error.message : 'Telegram didn’t answer', origin);
    }
    const size = fileLength(file) || track.size;
    if (size <= 0) return plain(502, 'Telegram didn’t say how long this file is', origin);
    const range = parseRange(request.headers.get('range'), size);
    const common = {
      'content-type': contentTypeOf(track.fileName, track.mimeType),
      'access-control-allow-origin': origin,
      'access-control-expose-headers': 'content-range, content-length, accept-ranges',
      'cache-control': 'no-store',
    };
    if (range === 'unsatisfiable') {
      return new Response(null, { status: 416, headers: { ...common, 'content-range': `bytes */${size}` } });
    }
    const { status, headers } = rangeHeaders(range, size);
    if (request.method === 'HEAD') return new Response(null, { status, headers: { ...common, ...headers } });
    return new Response(this.body(file, range ?? { start: 0, end: size - 1 }, size, uniqueId), { status, headers: { ...common, ...headers } });
  }

  /** The bytes of [range], read a chunk at a time as the player takes them. */
  private body(file: TgFile, range: ByteRange, size: number, uniqueId: string): ReadableStream<Uint8Array> {
    const { reader, inUse, released } = this.deps;
    let at = range.start;
    let finished = false;
    let handle: Awaited<ReturnType<typeof open>> | null = null;
    inUse.opened(uniqueId);
    const finish = () => {
      if (finished) return;
      finished = true;
      inUse.closed(uniqueId);
      void handle?.close().catch(() => undefined);
      handle = null;
      released(file.id, uniqueId);
    };
    return new ReadableStream<Uint8Array>({
      pull: async (controller) => {
        try {
          if (at > range.end) {
            finish();
            controller.close();
            return;
          }
          const want = Math.min(CHUNK, range.end - at + 1);
          let bytes: Uint8Array;
          if (file.complete && file.localPath) {
            // All here: read from disk, as any file.
            handle ??= await open(file.localPath, 'r');
            const buffer = new Uint8Array(want);
            const { bytesRead } = await handle.read(buffer, 0, want, at);
            bytes = buffer.subarray(0, bytesRead);
          } else {
            bytes = await reader.read(file.id, at, want, size);
          }
          if (!bytes.length) {
            // The end came early (the file was shorter than Telegram said).
            finish();
            controller.close();
            return;
          }
          at += bytes.length;
          controller.enqueue(bytes);
        } catch (error) {
          finish();
          controller.error(error);
        }
      },
      cancel: finish,
    });
  }
}
