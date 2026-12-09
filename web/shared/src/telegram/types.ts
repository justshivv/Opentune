/**
 * Telegram as NepTune reads it: the same model as the phone app's
 * (core/src/main/java/com/opentune/data/telegram/TelegramClient.kt), in TypeScript. Pure types.
 */

/** An error Telegram answered with: its code and its message (FLOOD_WAIT_X, PHONE_CODE_INVALID…). */
export class TgError extends Error {
  readonly code: number;

  constructor(code: number, message: string) {
    super(message);
    this.name = 'TgError';
    this.code = code;
  }
}

/** What TDLib is started with. The hash and the key never leave the main process. */
export interface TgParameters {
  apiId: number;
  apiHash: string;
  databaseDirectory: string;
  filesDirectory: string;
  /** TDLib encrypts its database with this (32 random bytes). */
  databaseKey: Uint8Array;
  systemLanguage: string;
  deviceModel: string;
  systemVersion: string;
  appVersion: string;
}

/** The sign-in step TDLib is at. */
export type TgAuth =
  | { type: 'wait-parameters' }
  | { type: 'wait-phone' }
  | { type: 'wait-code'; viaTelegram: boolean; length: number; nextInSeconds: number; canResend: boolean }
  | { type: 'wait-password'; hint: string }
  | { type: 'wait-qr'; link: string }
  | { type: 'wait-registration' }
  | { type: 'wait-other' }
  | { type: 'ready' }
  | { type: 'logging-out' }
  | { type: 'closing' }
  | { type: 'closed' };

export interface TgUser {
  id: number;
  name: string;
}

export type TgChatKind = 'saved' | 'private' | 'group' | 'channel';
export const CHAT_KIND_ORDER: readonly TgChatKind[] = ['saved', 'private', 'group', 'channel'];

export interface TgChat {
  id: number;
  title: string;
  kind: TgChatKind;
}

export type TgFilter = 'audio' | 'document';

/** A file and how much of it is on this computer. [uniqueId] is the same for every copy of the same file. */
export interface TgFile {
  id: number;
  size: number;
  expectedSize: number;
  uniqueId: string;
  localPath: string;
  downloadedPrefix: number;
  downloadedSize: number;
  complete: boolean;
  downloading: boolean;
  canBeDeleted: boolean;
}

export const fileLength = (f: TgFile): number => (f.size > 0 ? f.size : f.expectedSize);

/** An audio file, or any document, in a message, with what Telegram knows of it. */
export interface TgMedia {
  /** Sent as music (Telegram's audio type) rather than as a plain file. */
  isAudio: boolean;
  file: TgFile;
  fileName: string;
  mimeType: string;
  title: string;
  performer: string;
  durationSeconds: number;
  /** The album cover Telegram shows for it, or a document's preview picture. */
  thumbnail: TgFile | null;
}

/** A message as far as music goes: its place, when it came, and its audio or document if it has one. */
export interface TgMessage {
  chatId: number;
  id: number;
  date: number;
  media: TgMedia | null;
}

export interface TgPage {
  messages: TgMessage[];
  nextFromMessageId: number;
}

export type TgConnection = 'waiting-for-network' | 'connecting' | 'updating' | 'ready';

export type TgUpdate =
  | { type: 'auth'; state: TgAuth }
  | { type: 'new-message'; message: TgMessage }
  /** A message's content changed (an edit replaced its file, or took it away). */
  | { type: 'content-changed'; chatId: number; messageId: number; media: TgMedia | null }
  /** Messages gone: deleted, or out of reach. Not sent for ones only dropped from TDLib's cache. */
  | { type: 'deleted'; chatId: number; messageIds: number[] }
  | { type: 'file'; file: TgFile }
  | { type: 'connection'; state: TgConnection };

export type TgFileType = 'audio' | 'document' | 'thumbnail';

/**
 * What optimizeStorage may delete: files of [fileTypes] beyond [sizeBytes] in all, or unused
 * for [ttlSeconds], or beyond [count] files, oldest first; none newer than [immunitySeconds],
 * none in [excludeChatIds].
 */
export interface TgStorageRequest {
  sizeBytes: number;
  ttlSeconds: number;
  count: number;
  immunitySeconds: number;
  fileTypes: TgFileType[];
  excludeChatIds: number[];
}

/**
 * The few things NepTune asks of Telegram, and nothing else: sign in as the listener, list
 * their chats, read the music in the chats they pick, fetch parts of those files to play them,
 * and keep the files it fetched within a size. It never sends, edits or forwards a message,
 * never joins or leaves a chat, and never marks anything read: there is no call here that
 * could, and the transport refuses any TDLib method outside READ_ONLY_METHODS (tdjson.ts).
 */
export interface TelegramClient {
  /** Updates: sign-in steps, new and deleted messages, file progress, the connection. Returns the unsubscribe. */
  onUpdate(listener: (update: TgUpdate) => void): () => void;

  authorizationState(): Promise<TgAuth>;
  setParameters(parameters: TgParameters): Promise<void>;
  setPhoneNumber(phoneNumber: string): Promise<void>;
  resendCode(): Promise<void>;
  checkCode(code: string): Promise<void>;
  checkPassword(password: string): Promise<void>;
  requestQrCode(): Promise<void>;
  /** Signs this computer out of the account; TDLib then closes and its local data can be deleted. */
  logOut(): Promise<void>;
  /** Closes TDLib, keeping the sign-in for next time. */
  close(): Promise<void>;

  me(): Promise<TgUser>;
  /** Keeps the listener shown as offline: a music player has no business saying they're on Telegram. */
  stayOffline(): Promise<void>;

  chats(limit: number): Promise<TgChat[]>;
  search(chatId: number, fromMessageId: number, limit: number, filter: TgFilter): Promise<TgPage>;
  /** One message, or null when it's gone or out of reach. */
  message(chatId: number, messageId: number): Promise<TgMessage | null>;

  file(fileId: number): Promise<TgFile>;
  /** Starts fetching [fileId] from [offset] ([limit] bytes, 0 for the rest). With [synchronous] it answers once that part is in. */
  download(fileId: number, offset: number, limit: number, priority: number, synchronous: boolean): Promise<TgFile>;
  /** How many bytes from [offset] on are already here, without a gap. */
  downloadedPrefix(fileId: number, offset: number): Promise<number>;
  /** [count] bytes of the file from [offset]; they must be here already. */
  readPart(fileId: number, offset: number, count: number): Promise<Uint8Array>;
  cancelDownload(fileId: number): Promise<void>;
  deleteFile(fileId: number): Promise<void>;
  /** Deletes fetched files as [request] says; answers the size kept. */
  optimizeStorage(request: TgStorageRequest): Promise<number>;
  /** The size of every file TDLib keeps here, quickly. */
  storageSize(): Promise<number>;
}
