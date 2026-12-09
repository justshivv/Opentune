import {
  TgError,
  type TgAuth,
  type TgChatKind,
  type TgConnection,
  type TgFile,
  type TgFileType,
  type TgFilter,
  type TgMedia,
  type TgMessage,
  type TgParameters,
  type TgStorageRequest,
  type TgUpdate,
} from './types.ts';
import { fromBase64, toBase64 } from './bytes.ts';

/**
 * TDLib's JSON interface, as far as the read-only Telegram client goes (the phone app's
 * app/src/main/java/com/opentune/telegram/TdJson.kt): the requests it sends, as TDLib names
 * them in td_api.tl for TDLib 1.8.70, and the objects and updates it reads back. Only the
 * calls in READ_ONLY_METHODS are ever sent; the transport refuses anything else.
 *
 * TDLib writes 64-bit integers as strings and 53-bit ones as numbers, and bytes as base64.
 * tdl (the Node binding) renames "@type" to "_" in what it hands back; both are read here.
 * Shared by the desktop app (TDLib through tdl) and the web player (TDLib as WebAssembly, tdweb).
 */

export type TdObject = Record<string, unknown>;

/**
 * Every TDLib method NepTune may call, in the desktop app and the web player alike: signing in, reading chats and messages,
 * fetching and deleting the files it fetched, and keeping the listener offline. Nothing
 * that sends, edits, forwards, views, reads, joins, leaves or reacts is here, and the
 * transport refuses any request whose method isn't (assertReadOnly).
 */
export const READ_ONLY_METHODS: readonly string[] = [
  // Signing in and out.
  'getAuthorizationState',
  'setTdlibParameters',
  'setAuthenticationPhoneNumber',
  'resendAuthenticationCode',
  'checkAuthenticationCode',
  'checkAuthenticationPassword',
  'requestQrCodeAuthentication',
  'logOut',
  'close',
  'getMe',
  // Only ever `online` = false (assertReadOnly checks).
  'setOption',
  // Chats and messages, read only.
  'loadChats',
  'getChats',
  'getChat',
  // Saved Messages: TDLib's local chat with yourself (force false: nothing is asked of Telegram).
  'createPrivateChat',
  'searchChatMessages',
  'getMessage',
  // Files: fetching parts of them, and deleting what was fetched from this computer.
  'getFile',
  'downloadFile',
  'getFileDownloadedPrefixSize',
  'readFilePart',
  'cancelDownloadFile',
  'deleteFile',
  'optimizeStorage',
  'getStorageStatisticsFast',
];

/** Run synchronously (TDLib's execute), before any client: its own log off. */
export const EXECUTE_METHODS: readonly string[] = ['setLogVerbosityLevel', 'setLogStream'];

export class ForbiddenTdlibCall extends Error {
  constructor(method: string) {
    super(`The Telegram client doesn't call ${method}: NepTune only reads from Telegram`);
    this.name = 'ForbiddenTdlibCall';
  }
}

/** Throws unless [request] is a read-only call NepTune makes. */
export function assertReadOnly(request: TdObject): void {
  const method = typeOf(request);
  if (!method || !READ_ONLY_METHODS.includes(method)) throw new ForbiddenTdlibCall(method ?? '(nothing)');
  if (method === 'setOption') {
    const value = request.value as TdObject | undefined;
    if (request.name !== 'online' || !value || typeOf(value) !== 'optionValueBoolean' || value.value !== false) {
      throw new ForbiddenTdlibCall('setOption, other than staying offline');
    }
  }
  if (method === 'createPrivateChat' && request.force !== false) throw new ForbiddenTdlibCall('createPrivateChat with force');
}

// ---- Requests ----

export const request = (type: string, fields: TdObject = {}): TdObject => ({ '@type': type, ...fields });
const typed = (type: string): TdObject => ({ '@type': type });

/** Bytes as TDLib's JSON takes them. */
export const base64 = (bytes: Uint8Array): string => toBase64(bytes);

export const td = {
  setParameters: (p: TgParameters) =>
    request('setTdlibParameters', {
      use_test_dc: false,
      database_directory: p.databaseDirectory,
      files_directory: p.filesDirectory,
      database_encryption_key: base64(p.databaseKey),
      use_file_database: true,
      use_chat_info_database: true,
      use_message_database: true,
      use_secret_chats: false,
      api_id: p.apiId,
      api_hash: p.apiHash,
      system_language_code: p.systemLanguage,
      device_model: p.deviceModel,
      system_version: p.systemVersion,
      application_version: p.appVersion,
    }),
  setPhoneNumber: (phone: string) => request('setAuthenticationPhoneNumber', { phone_number: phone }),
  checkCode: (code: string) => request('checkAuthenticationCode', { code }),
  checkPassword: (password: string) => request('checkAuthenticationPassword', { password }),
  requestQrCode: () => request('requestQrCodeAuthentication', { other_user_ids: [] }),
  stayOffline: () => request('setOption', { name: 'online', value: { '@type': 'optionValueBoolean', value: false } }),
  /** TDLib's own log off: nothing typed at sign-in is ever written anywhere. */
  logOff: [request('setLogVerbosityLevel', { new_verbosity_level: 0 }), request('setLogStream', { log_stream: typed('logStreamEmpty') })],
  chatList: (archive: boolean) => typed(archive ? 'chatListArchive' : 'chatListMain'),
  loadChats: (archive: boolean, limit: number) => request('loadChats', { chat_list: td.chatList(archive), limit }),
  getChats: (archive: boolean, limit: number) => request('getChats', { chat_list: td.chatList(archive), limit }),
  getChat: (chatId: number) => request('getChat', { chat_id: chatId }),
  createPrivateChat: (userId: number) => request('createPrivateChat', { user_id: userId, force: false }),
  search: (chatId: number, fromMessageId: number, limit: number, filter: TgFilter) =>
    request('searchChatMessages', {
      chat_id: chatId,
      query: '',
      from_message_id: fromMessageId,
      offset: 0,
      limit,
      filter: typed(filter === 'audio' ? 'searchMessagesFilterAudio' : 'searchMessagesFilterDocument'),
    }),
  getMessage: (chatId: number, messageId: number) => request('getMessage', { chat_id: chatId, message_id: messageId }),
  getFile: (fileId: number) => request('getFile', { file_id: fileId }),
  download: (fileId: number, offset: number, limit: number, priority: number, synchronous: boolean) =>
    request('downloadFile', { file_id: fileId, priority: Math.min(32, Math.max(1, priority)), offset, limit, synchronous }),
  downloadedPrefix: (fileId: number, offset: number) => request('getFileDownloadedPrefixSize', { file_id: fileId, offset }),
  readPart: (fileId: number, offset: number, count: number) => request('readFilePart', { file_id: fileId, offset, count }),
  cancelDownload: (fileId: number) => request('cancelDownloadFile', { file_id: fileId, only_if_pending: false }),
  deleteFile: (fileId: number) => request('deleteFile', { file_id: fileId }),
  optimizeStorage: (r: TgStorageRequest) =>
    request('optimizeStorage', {
      size: r.sizeBytes,
      ttl: r.ttlSeconds,
      count: r.count,
      immunity_delay: r.immunitySeconds,
      file_types: r.fileTypes.map((t) => typed(FILE_TYPES[t])),
      chat_ids: [],
      exclude_chat_ids: r.excludeChatIds,
      return_deleted_file_statistics: false,
      chat_limit: 0,
    }),
};

const FILE_TYPES: Record<TgFileType, string> = { audio: 'fileTypeAudio', document: 'fileTypeDocument', thumbnail: 'fileTypeThumbnail' };

// ---- Reading ----

export function typeOf(o: unknown): string | null {
  if (!o || typeof o !== 'object') return null;
  const t = (o as TdObject)['@type'] ?? (o as TdObject)._;
  return typeof t === 'string' ? t : null;
}

export const obj = (v: unknown): TdObject | null => (v && typeof v === 'object' && !Array.isArray(v) ? (v as TdObject) : null);
export const str = (o: TdObject | null | undefined, key: string): string => {
  const v = o?.[key];
  return typeof v === 'string' ? v : typeof v === 'number' ? String(v) : '';
};
/** A number written either way (TDLib's int64s are strings); 0 when missing. */
export const num = (o: TdObject | null | undefined, key: string): number => {
  const v = o?.[key];
  const n = typeof v === 'number' ? v : typeof v === 'string' ? Number(v) : NaN;
  return Number.isFinite(n) ? n : 0;
};
const bool = (o: TdObject | null | undefined, key: string): boolean => o?.[key] === true;
const list = (o: TdObject | null | undefined, key: string): unknown[] => (Array.isArray(o?.[key]) ? (o[key] as unknown[]) : []);

/** An error answer as a TgError; null for any other object. */
export function errorOf(o: TdObject): TgError | null {
  return typeOf(o) === 'error' ? new TgError(num(o, 'code'), str(o, 'message')) : null;
}

export function bytesOf(o: TdObject): Uint8Array {
  return fromBase64(str(o, 'data'));
}

export function auth(o: TdObject): TgAuth {
  switch (typeOf(o)) {
    case 'authorizationStateWaitTdlibParameters':
      return { type: 'wait-parameters' };
    case 'authorizationStateWaitPhoneNumber':
      return { type: 'wait-phone' };
    case 'authorizationStateWaitCode': {
      const info = obj(o.code_info);
      const type = obj(info?.type);
      return {
        type: 'wait-code',
        viaTelegram: typeOf(type) === 'authenticationCodeTypeTelegramMessage',
        length: num(type, 'length'),
        nextInSeconds: num(info, 'timeout'),
        canResend: obj(info?.next_type) !== null,
      };
    }
    case 'authorizationStateWaitPassword':
      return { type: 'wait-password', hint: str(o, 'password_hint') };
    case 'authorizationStateWaitOtherDeviceConfirmation':
      return { type: 'wait-qr', link: str(o, 'link') };
    case 'authorizationStateWaitRegistration':
      return { type: 'wait-registration' };
    case 'authorizationStateReady':
      return { type: 'ready' };
    case 'authorizationStateLoggingOut':
      return { type: 'logging-out' };
    case 'authorizationStateClosing':
      return { type: 'closing' };
    case 'authorizationStateClosed':
      return { type: 'closed' };
    default:
      // An email address or code, or a purchase: steps only Telegram's own apps take.
      return { type: 'wait-other' };
  }
}

export function file(o: TdObject): TgFile {
  const local = obj(o.local);
  const remote = obj(o.remote);
  return {
    id: num(o, 'id'),
    size: num(o, 'size'),
    expectedSize: num(o, 'expected_size'),
    uniqueId: str(remote, 'unique_id'),
    localPath: str(local, 'path'),
    downloadedPrefix: num(local, 'downloaded_prefix_size'),
    downloadedSize: num(local, 'downloaded_size'),
    complete: bool(local, 'is_downloading_completed'),
    downloading: bool(local, 'is_downloading_active'),
    canBeDeleted: local?.can_be_deleted !== false,
  };
}

const thumbnailOf = (thumb: unknown): TgFile | null => {
  const f = obj(obj(thumb)?.file);
  return f ? file(f) : null;
};

/** An audio message's or a document's file and what Telegram says about it; null for any other content. */
export function media(content: TdObject | null): TgMedia | null {
  switch (typeOf(content)) {
    case 'messageAudio': {
      const a = obj(content!.audio);
      const f = obj(a?.audio);
      if (!a || !f) return null;
      return {
        isAudio: true,
        file: file(f),
        fileName: str(a, 'file_name'),
        mimeType: str(a, 'mime_type'),
        title: str(a, 'title'),
        performer: str(a, 'performer'),
        durationSeconds: num(a, 'duration'),
        thumbnail: thumbnailOf(a.album_cover_thumbnail),
      };
    }
    case 'messageDocument': {
      const d = obj(content!.document);
      const f = obj(d?.document);
      if (!d || !f) return null;
      return {
        isAudio: false,
        file: file(f),
        fileName: str(d, 'file_name'),
        mimeType: str(d, 'mime_type'),
        title: '',
        performer: '',
        durationSeconds: 0,
        thumbnail: thumbnailOf(d.thumbnail),
      };
    }
    default:
      return null;
  }
}

export function message(o: TdObject): TgMessage {
  return { chatId: num(o, 'chat_id'), id: num(o, 'id'), date: num(o, 'date'), media: media(obj(o.content)) };
}

/** What kind of chat [o] is to the listener ([me]); null for one that's left out (secret chats). */
export function chatKind(o: TdObject, me: number | null): TgChatKind | null {
  const t = obj(o.type);
  switch (typeOf(t)) {
    case 'chatTypePrivate':
      return me !== null && num(t, 'user_id') === me ? 'saved' : 'private';
    case 'chatTypeBasicGroup':
      return 'group';
    case 'chatTypeSupergroup':
      return bool(t, 'is_channel') ? 'channel' : 'group';
    default:
      return null;
  }
}

export function chatIds(o: TdObject): number[] {
  return list(o, 'chat_ids')
    .map((v) => (typeof v === 'number' ? v : Number(v)))
    .filter((n) => Number.isSafeInteger(n));
}

const CONNECTION: Record<string, TgConnection> = {
  connectionStateWaitingForNetwork: 'waiting-for-network',
  connectionStateConnecting: 'connecting',
  connectionStateConnectingToProxy: 'connecting',
  connectionStateUpdating: 'updating',
  connectionStateReady: 'ready',
};

/** The updates the client follows; null for the many it doesn't. */
export function update(o: TdObject): TgUpdate | null {
  switch (typeOf(o)) {
    case 'updateAuthorizationState': {
      const state = obj(o.authorization_state);
      return state ? { type: 'auth', state: auth(state) } : null;
    }
    case 'updateNewMessage': {
      const m = obj(o.message);
      return m ? { type: 'new-message', message: message(m) } : null;
    }
    case 'updateMessageContent':
      return { type: 'content-changed', chatId: num(o, 'chat_id'), messageId: num(o, 'message_id'), media: media(obj(o.new_content)) };
    case 'updateDeleteMessages':
      // Dropped from TDLib's cache only: they're still in the chat.
      if (bool(o, 'from_cache')) return null;
      return {
        type: 'deleted',
        chatId: num(o, 'chat_id'),
        messageIds: list(o, 'message_ids').map((v) => (typeof v === 'number' ? v : Number(v))).filter((n) => Number.isSafeInteger(n)),
      };
    case 'updateFile': {
      const f = obj(o.file);
      return f ? { type: 'file', file: file(f) } : null;
    }
    case 'updateConnectionState': {
      const state = CONNECTION[typeOf(o.state) ?? ''];
      return state ? { type: 'connection', state } : null;
    }
    default:
      return null;
  }
}
