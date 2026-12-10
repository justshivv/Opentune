import { PLAYING } from '@opentune/shared/telegram/files';
import { fileLength, type TelegramClient, type TgFile } from '@opentune/shared/telegram/types';

/**
 * Fetching a whole Telegram file in the browser, with its progress: the web player plays a
 * Telegram song once all of it is here, from a Blob (so seeking is the browser's own, over a
 * file it has whole). TDLib is asked to fetch it at the playing priority, and its updateFile
 * progress is reported until the file is complete; a fetch that stops moving is asked for again,
 * and one that stays stuck fails rather than hanging.
 */

export interface FetchProgress {
  received: number;
  /** 0 when Telegram hasn't said how big the file is. */
  total: number;
}

/** How much of [file] is here, never more than its length. */
export function progressOf(file: TgFile): FetchProgress {
  const total = fileLength(file);
  if (file.complete) return { received: total, total };
  const received = Math.max(file.downloadedPrefix, file.downloadedSize, 0);
  return { received: total > 0 ? Math.min(received, total) : received, total };
}

/** As a share of the whole, 0 to 1; null when the size isn't known. */
export const fractionOf = (p: FetchProgress): number | null => (p.total > 0 ? Math.min(1, p.received / p.total) : null);

export class FetchStalled extends Error {
  constructor() {
    super('Telegram stopped sending this file. Check your connection and try again.');
    this.name = 'FetchStalled';
  }
}

export interface WholeOptions {
  priority?: number;
  onProgress?(progress: FetchProgress): void;
  signal?: AbortSignal;
  /** Asked for again after this long without progress. */
  stallMs?: number;
  /** Given up after this many stalls in a row. */
  maxStalls?: number;
  /** How often progress is looked at. */
  checkMs?: number;
  /** Fetch even though [file] says it's complete (its stored copy turned out to be gone). */
  force?: boolean;
  now?(): number;
}

type Client = Pick<TelegramClient, 'onUpdate' | 'download' | 'file'>;

/** Resolves with [file] once it's all here; rejects when aborted, or when Telegram stops sending it. */
export function downloadWhole(client: Client, file: TgFile, options: WholeOptions = {}): Promise<TgFile> {
  const { priority = PLAYING, onProgress, signal, stallMs = 30_000, maxStalls = 3, checkMs = 2_000, force = false } = options;
  const now = options.now ?? Date.now;
  if (file.complete && !force) {
    onProgress?.(progressOf(file));
    return Promise.resolve(file);
  }
  return new Promise<TgFile>((resolve, reject) => {
    let finished = false;
    let received = -1;
    let movedAt = now();
    let stalls = 0;
    // A forced fetch ignores the stale "complete" until TDLib has said something new.
    let trustComplete = !force;

    const finish = (error: unknown, result?: TgFile) => {
      if (finished) return;
      finished = true;
      off();
      clearInterval(timer);
      signal?.removeEventListener('abort', aborted);
      if (error) reject(error);
      else resolve(result!);
    };
    const seen = (f: TgFile) => {
      if (finished || f.id !== file.id) return;
      if (f.complete && trustComplete) {
        onProgress?.(progressOf(f));
        finish(null, f);
        return;
      }
      if (f.downloading) trustComplete = true;
      const p = progressOf(f);
      if (p.received !== received) {
        received = p.received;
        movedAt = now();
        stalls = 0;
        onProgress?.(p);
      }
    };
    const aborted = () => finish(signal?.reason ?? new DOMException('Aborted', 'AbortError'));
    // Listening before asking: an update for a small file can come back before the answer does.
    const off = client.onUpdate((u) => {
      if (u.type === 'file') seen(u.file);
    });
    const timer = setInterval(() => {
      if (finished || now() - movedAt < stallMs) return;
      movedAt = now();
      if (++stalls > maxStalls) return finish(new FetchStalled());
      // Still fetching but nothing came: ask again (another request may have moved or cancelled it).
      void client
        .file(file.id)
        .then((f) => {
          trustComplete = true;
          seen(f);
          if (!finished && !f.complete) return client.download(file.id, 0, 0, priority, false).then(seen);
        })
        .catch(() => undefined);
    }, checkMs);
    if (signal?.aborted) return aborted();
    signal?.addEventListener('abort', aborted, { once: true });
    client.download(file.id, 0, 0, priority, false).then(
      (f) => {
        trustComplete = trustComplete || f.downloading || !f.complete;
        seen(f);
      },
      (error: unknown) => finish(error),
    );
  });
}
