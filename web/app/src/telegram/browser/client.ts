import { TdlTelegramClient } from '@opentune/shared/telegram/client';
import { request } from '@opentune/shared/telegram/tdjson';
import { TgError } from '@opentune/shared/telegram/types';

/**
 * The shared TDLib client (every request checked by assertReadOnly) as tdweb answers it: in the
 * browser, readFilePart's bytes come back as a Blob (tdweb reads them from its own IndexedDB
 * store or the worker's memory) rather than base64.
 */
export class BrowserTelegramClient extends TdlTelegramClient {
  /** [count] bytes of the file from [offset] (0 for the rest), as tdweb hands them over. */
  async readBlob(fileId: number, offset = 0, count = 0): Promise<Blob> {
    const answer = await this.call(request('readFilePart', { file_id: fileId, offset, count }));
    const data = answer.data;
    if (data instanceof Blob) return data;
    if (data instanceof Uint8Array) return new Blob([data as Uint8Array<ArrayBuffer>]);
    throw new TgError(500, 'Telegram’s library answered without the file’s bytes');
  }

  override async readPart(fileId: number, offset: number, count: number): Promise<Uint8Array> {
    return new Uint8Array(await (await this.readBlob(fileId, offset, count)).arrayBuffer());
  }
}
