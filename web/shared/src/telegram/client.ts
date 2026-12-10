import * as tdjson from './tdjson.ts';
import { assertReadOnly, chatIds, errorOf, num, str, td, type TdObject } from './tdjson.ts';
import {
  CHAT_KIND_ORDER,
  TgError,
  type TelegramClient,
  type TgAuth,
  type TgChat,
  type TgFile,
  type TgFilter,
  type TgMessage,
  type TgPage,
  type TgParameters,
  type TgStorageRequest,
  type TgUpdate,
  type TgUser,
} from './types.ts';

/**
 * One TDLib client: tdl's in the desktop app (web/desktop/src/main/telegram/native.ts), tdweb's
 * WebAssembly build in the web player (web/app/src/telegram/browser/tdweb.ts), a fake in tests.
 * Requests go with "@type"; answers may come back with tdl's "_" in its place.
 */
export interface TdTransport {
  /** Sends [request] and answers TDLib's reply; an error reply rejects (tdl's TDLibError, or a TgError). */
  invoke(request: TdObject): Promise<TdObject>;
  /** Every update TDLib sends this client. Returns the unsubscribe. */
  onUpdate(listener: (update: TdObject) => void): () => void;
}

/** A TDLib error from tdl ({code, message}) as a TgError. */
function asTgError(error: unknown): unknown {
  if (error instanceof TgError) return error;
  const e = error as { code?: unknown; message?: unknown } | null;
  if (e && typeof e.code === 'number' && typeof e.message === 'string') return new TgError(e.code, e.message);
  return error;
}

/**
 * [TelegramClient] over TDLib's JSON interface (TdlTelegramClient.kt). Every request passes
 * assertReadOnly first, so a call outside the read-only list never reaches TDLib.
 */
export class TdlTelegramClient implements TelegramClient {
  private readonly transport: TdTransport;

  constructor(transport: TdTransport) {
    this.transport = transport;
  }

  onUpdate(listener: (update: TgUpdate) => void): () => void {
    return this.transport.onUpdate((raw) => {
      const u = tdjson.update(raw);
      if (u) listener(u);
    });
  }

  /** Every request goes through here: refused unless read-only, an error answer thrown as a TgError. */
  protected async call(request: TdObject): Promise<TdObject> {
    assertReadOnly(request);
    let answer: TdObject;
    try {
      answer = await this.transport.invoke(request);
    } catch (error) {
      throw asTgError(error);
    }
    const error = errorOf(answer);
    if (error) throw error;
    return answer;
  }

  async authorizationState(): Promise<TgAuth> {
    return tdjson.auth(await this.call(tdjson.request('getAuthorizationState')));
  }
  async setParameters(p: TgParameters): Promise<void> {
    await this.call(td.setParameters(p));
  }
  async setPhoneNumber(phoneNumber: string): Promise<void> {
    await this.call(td.setPhoneNumber(phoneNumber));
  }
  async resendCode(): Promise<void> {
    await this.call(tdjson.request('resendAuthenticationCode'));
  }
  async checkCode(code: string): Promise<void> {
    await this.call(td.checkCode(code));
  }
  async checkPassword(password: string): Promise<void> {
    await this.call(td.checkPassword(password));
  }
  async requestQrCode(): Promise<void> {
    await this.call(td.requestQrCode());
  }
  async logOut(): Promise<void> {
    await this.call(tdjson.request('logOut'));
  }
  async close(): Promise<void> {
    await this.call(tdjson.request('close'));
  }

  async me(): Promise<TgUser> {
    const u = await this.call(tdjson.request('getMe'));
    return { id: num(u, 'id'), name: [str(u, 'first_name'), str(u, 'last_name')].filter((s) => s.trim()).join(' ') };
  }

  async stayOffline(): Promise<void> {
    await this.call(td.stayOffline());
  }

  private async meId(): Promise<number | null> {
    try {
      return (await this.me()).id;
    } catch {
      return null;
    }
  }

  async chats(limit: number): Promise<TgChat[]> {
    const me = await this.meId();
    const ids = new Set<number>();
    for (const archive of [false, true]) {
      // loadChats answers 404 once every chat of the list is loaded.
      while (ids.size < limit) {
        try {
          await this.call(td.loadChats(archive, 100));
        } catch {
          break;
        }
        const before = ids.size;
        for (const id of chatIds(await this.call(td.getChats(archive, limit)))) ids.add(id);
        if (ids.size === before) break;
      }
      for (const id of chatIds(await this.call(td.getChats(archive, limit)))) ids.add(id);
    }
    // Saved Messages is the chat with yourself; it's listed even when it has no messages yet.
    if (me !== null) {
      try {
        ids.add(num(await this.call(td.createPrivateChat(me)), 'id'));
      } catch {
        /* not there: left out */
      }
    }
    const chats: TgChat[] = [];
    for (const id of [...ids].slice(0, limit)) {
      const chat = await this.chat(id, me);
      if (chat) chats.push(chat);
    }
    // A stable sort: Saved Messages, private chats, groups, channels, each in Telegram's order.
    return chats.sort((a, b) => CHAT_KIND_ORDER.indexOf(a.kind) - CHAT_KIND_ORDER.indexOf(b.kind));
  }

  private async chat(chatId: number, me: number | null): Promise<TgChat | null> {
    let c: TdObject;
    try {
      c = await this.call(td.getChat(chatId));
    } catch {
      return null;
    }
    // Secret chats live on one device only, and are off for this client.
    const kind = tdjson.chatKind(c, me);
    if (!kind) return null;
    return { id: num(c, 'id'), title: kind === 'saved' ? 'Saved Messages' : str(c, 'title'), kind };
  }

  async search(chatId: number, fromMessageId: number, limit: number, filter: TgFilter): Promise<TgPage> {
    const found = await this.call(td.search(chatId, fromMessageId, limit, filter));
    const messages = (Array.isArray(found.messages) ? found.messages : [])
      .map((m) => tdjson.obj(m))
      .filter((m): m is TdObject => m !== null)
      .map(tdjson.message);
    return { messages, nextFromMessageId: num(found, 'next_from_message_id') };
  }

  async message(chatId: number, messageId: number): Promise<TgMessage | null> {
    try {
      return tdjson.message(await this.call(td.getMessage(chatId, messageId)));
    } catch {
      return null;
    }
  }

  async file(fileId: number): Promise<TgFile> {
    return tdjson.file(await this.call(td.getFile(fileId)));
  }
  async download(fileId: number, offset: number, limit: number, priority: number, synchronous: boolean): Promise<TgFile> {
    return tdjson.file(await this.call(td.download(fileId, offset, limit, priority, synchronous)));
  }
  async downloadedPrefix(fileId: number, offset: number): Promise<number> {
    return num(await this.call(td.downloadedPrefix(fileId, offset)), 'size');
  }
  async readPart(fileId: number, offset: number, count: number): Promise<Uint8Array> {
    return tdjson.bytesOf(await this.call(td.readPart(fileId, offset, count)));
  }
  async cancelDownload(fileId: number): Promise<void> {
    await this.call(td.cancelDownload(fileId));
  }
  async deleteFile(fileId: number): Promise<void> {
    await this.call(td.deleteFile(fileId));
  }
  async optimizeStorage(r: TgStorageRequest): Promise<number> {
    return num(await this.call(td.optimizeStorage(r)), 'size');
  }
  async storageSize(): Promise<number> {
    return num(await this.call(tdjson.request('getStorageStatisticsFast')), 'files_size');
  }
}
