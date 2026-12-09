import { existsSync, mkdirSync, readFileSync, renameSync, rmSync, writeFileSync } from 'node:fs';
import { mkdir, readFile, rm, writeFile } from 'node:fs/promises';
import { dirname, join } from 'node:path';
import type { TelegramInfo } from '@opentune/shared/bridge';
import { MB, TelegramCache } from '@opentune/shared/telegram/cache';
import { TelegramService, type ArtStore, type ReadyParts } from '@opentune/shared/telegram/service';
import type { ClientHandle, Device, KeySafe } from '@opentune/shared/telegram/session';
import { TelegramStore, type LibraryStorage } from '@opentune/shared/telegram/store';
import { TelegramStreamer } from './stream.ts';

/** The start of the next song fetched ahead: playback streams, so only its start is needed. */
const AHEAD_BYTES = 1024 * 1024;

/** The library as a JSON file in the app's data folder, written whole through a temporary file. */
export function fileStorage(file: string): LibraryStorage {
  return {
    read: () => (existsSync(file) ? readFileSync(file, 'utf8') : null),
    write(text) {
      mkdirSync(dirname(file), { recursive: true });
      const temp = `${file}.tmp`;
      writeFileSync(temp, text, { mode: 0o600 });
      renameSync(temp, file);
    },
  };
}

const artFile = (uniqueId: string) => `${uniqueId.replace(/[^A-Za-z0-9_-]/g, '_')}-t.img`;

/** Covers as files in the art folder, served by neptune-tg://art/ (stream.ts). */
function artFolder(dir: string): ArtStore {
  return {
    async save(uniqueId, bytes) {
      await mkdir(dir, { recursive: true });
      const name = artFile(uniqueId);
      await writeFile(join(dir, name), bytes instanceof Uint8Array ? bytes : new Uint8Array(await bytes.arrayBuffer()));
      return name;
    },
    async remove(uniqueIds) {
      for (const id of uniqueIds) await rm(join(dir, artFile(id)), { force: true }).catch(() => undefined);
    },
    async clear() {
      await rm(dir, { recursive: true, force: true });
    },
  };
}

/**
 * Telegram as a music source in the desktop app (the phone app's Telegram.kt): the shared
 * service (@opentune/shared/telegram/service) with TDLib in the main process, its files under
 * userData/telegram, and songs streamed to the page over the neptune-tg: scheme as they download.
 * Read-only: see READ_ONLY_METHODS (tdjson.ts) for everything ever asked of Telegram.
 */
export class Telegram extends TelegramService {
  private readonly origin: string;
  private readonly artDir: string;
  private streamer: TelegramStreamer | null = null;

  constructor(options: {
    /** userData/telegram: TDLib's database and files, the library file and the covers. */
    root: string;
    safe: KeySafe;
    create: (() => ClientHandle) | null;
    unavailableReason?: string;
    device: Device;
    /** The app page's origin, the only one allowed to read the streams. */
    origin: string;
    broadcast(info: TelegramInfo): void;
  }) {
    const tdlib = join(options.root, 'tdlib');
    const artDir = join(options.root, 'art');
    super({
      store: new TelegramStore(fileStorage(join(options.root, 'library.json'))),
      safe: options.safe,
      create: options.create,
      unavailableReason: options.unavailableReason,
      data: {
        databaseDirectory: join(tdlib, 'db'),
        filesDirectory: join(tdlib, 'files'),
        wipe() {
          if (existsSync(tdlib)) rmSync(tdlib, { recursive: true, force: true });
        },
      },
      device: options.device,
      art: artFolder(artDir),
      async readWhole(client, file) {
        const length = file.size || file.expectedSize;
        if (file.complete && file.localPath) return readFile(file.localPath);
        return length > 0 ? client.readPart(file.id, 0, length) : null;
      },
      cache: (client, store, inUse) => new TelegramCache(client, store, inUse),
      aheadBytes: AHEAD_BYTES,
      broadcast: options.broadcast,
    });
    this.origin = options.origin;
    this.artDir = artDir;
  }

  protected override onClientReady({ files, reader }: ReadyParts): void {
    this.streamer = new TelegramStreamer({
      store: this.store,
      files,
      reader,
      inUse: this.inUse,
      artDir: this.artDir,
      origin: this.origin,
      released: (fileId, uniqueId) => this.released(fileId, uniqueId),
    });
  }

  protected override onClientStopped(): void {
    this.streamer = null;
  }

  /** The neptune-tg: scheme's answers (stream.ts); 503 while Telegram isn't signed in. */
  handle(request: Request): Promise<Response> {
    if (!this.streamer) return Promise.resolve(new Response('Telegram isn’t signed in', { status: 503, headers: { 'access-control-allow-origin': this.origin } }));
    return this.streamer.handle(request);
  }
}

export { MB };
