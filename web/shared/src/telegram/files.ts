import type { TelegramStore, TgRef, TgTrack } from './store.ts';
import type { TelegramClient, TgFile } from './types.ts';

/** TDLib's highest download priority: the song playing. */
export const PLAYING = 32;
/** Reading ahead, and covers. */
export const BACKGROUND = 4;

export class NotFound extends Error {
  constructor(message: string) {
    super(message);
    this.name = 'NotFound';
  }
}

/**
 * Finds a song's file through its messages (TelegramFiles.kt). File ids last only as long as
 * TDLib's session, so the message is asked for each time (TDLib answers from its database). A
 * copy whose message has gone is dropped from the song and the next copy is used; a song with
 * none left is gone.
 */
export class TelegramFiles {
  private readonly client: TelegramClient;
  private readonly store: TelegramStore;
  private readonly onGone: (gone: TgTrack[]) => void;

  constructor(client: TelegramClient, store: TelegramStore, onGone: (gone: TgTrack[]) => void = () => undefined) {
    this.client = client;
    this.store = store;
    this.onGone = onGone;
  }

  async locate(track: TgTrack): Promise<{ file: TgFile; ref: TgRef }> {
    for (const ref of track.refs) {
      const message = await this.client.message(ref.chatId, ref.messageId);
      const file = message?.media?.file;
      if (file && file.uniqueId === track.uniqueId) return { file, ref };
      // Only a message that answered without this file is dropped; one that didn't answer may be a passing failure.
      if (message) {
        const gone = this.store.removeMessages(ref.chatId, [ref.messageId]);
        if (gone.length) this.onGone(gone);
      }
    }
    throw new NotFound('This song is no longer in the Telegram chats it came from');
  }
}

/**
 * Reads a Telegram file by position while TDLib fetches it (TelegramFileReader.kt): the bytes
 * asked for are read as soon as they're here, and when they aren't, TDLib is asked to fetch
 * the file from there on, so playback starts once the first part is in and a seek fetches from
 * where it lands rather than from the start.
 */
export class TelegramFileReader {
  private readonly client: TelegramClient;
  private readonly waitMs: number;
  private readonly pollMs: number;

  constructor(client: TelegramClient, options: { waitMs?: number; pollMs?: number } = {}) {
    this.client = client;
    this.waitMs = options.waitMs ?? 30_000;
    this.pollMs = options.pollMs ?? 60;
  }

  /** Up to [count] bytes of [fileId] from [position]: fewer when fewer are in yet, none only at the end. */
  async read(fileId: number, position: number, count: number, length: number, priority = PLAYING): Promise<Uint8Array> {
    if (count <= 0 || (length > 0 && position >= length)) return new Uint8Array(0);
    let ready = await this.client.downloadedPrefix(fileId, position);
    if (ready <= 0) {
      // Fetch from here on: TDLib keeps what it already has and goes on from this point.
      await this.client.download(fileId, position, 0, priority, false);
      ready = await this.waitFor(fileId, position, priority);
    }
    const n = Math.min(count, ready, length > 0 ? length - position : Infinity);
    if (n <= 0) return new Uint8Array(0);
    return this.client.readPart(fileId, position, n);
  }

  private async waitFor(fileId: number, position: number, priority: number): Promise<number> {
    const deadline = Date.now() + this.waitMs;
    let looks = 0;
    for (;;) {
      // A file update wakes this early; otherwise it looks again shortly.
      await new Promise<void>((resolve) => {
        const timer = setTimeout(done, this.pollMs);
        const off = this.client.onUpdate((u) => {
          if (u.type === 'file' && u.file.id === fileId) done();
        });
        function done() {
          clearTimeout(timer);
          off();
          resolve();
        }
      });
      const n = await this.client.downloadedPrefix(fileId, position);
      if (n > 0) return n;
      if (Date.now() > deadline) throw new Error('Telegram didn’t send this part of the file in time');
      // A fetch stopped meanwhile (another reader moved it, or it was cancelled) is asked for again.
      if (++looks % 40 === 0 && !(await this.client.file(fileId)).downloading) await this.client.download(fileId, position, 0, priority, false);
    }
  }
}
