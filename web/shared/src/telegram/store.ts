import type { TelegramCacheSettings } from '../bridge/protocol.ts';
import { fromTelegram, merge, type TrackInfo } from './metadata.ts';
import { fileLength, type TgChat, type TgChatKind, type TgMessage } from './types.ts';

/** Telegram songs' ids: this, then the file's unique id (TelegramStore.PREFIX on the phone). */
export const SONG_PREFIX = 'tg:';

export const isTelegramSong = (id: string): boolean => id.startsWith(SONG_PREFIX);
export const uniqueIdOf = (songId: string): string => songId.slice(SONG_PREFIX.length);

/** Where a copy of a file sits: a message in a chat. */
export interface TgRef {
  chatId: number;
  messageId: number;
  date: number;
}

/** One song: one file, however many messages carry it ([refs]; the first is the one played). */
export interface TgTrack {
  /** Telegram's id for the file's content: the same for every copy, so a file posted twice is one song. */
  uniqueId: string;
  refs: TgRef[];
  fileName: string;
  mimeType: string;
  size: number;
  telegram: TrackInfo;
  /** The file's own tags, once read (not read on the desktop yet). */
  tags?: TrackInfo | null;
  /** Telegram has an album cover thumbnail for it, not fetched yet. */
  thumbnailPending: boolean;
  /** The saved cover, as a file name in the art folder. */
  thumbArt?: string | null;
  /** When the first copy was posted, in Unix seconds. */
  addedAt: number;
}

/** How far one search of a chat has got. [newest] is the newest message seen; [resumeFrom] where an unfinished first read goes on. */
export interface ScanMark {
  newest: number;
  resumeFrom: number;
  done: boolean;
}

export const NO_MARK: ScanMark = { newest: 0, resumeFrom: 0, done: false };

export interface TgSource {
  chatId: number;
  title: string;
  kind: TgChatKind;
  audio: ScanMark;
  documents: ScanMark;
  /** When it was last read to the end, ms since the epoch; 0 before the first read finishes. */
  syncedAt: number;
  /** Audio files in it the player can't play, by extension. */
  skipped: Record<string, number>;
}

export const isScanned = (s: TgSource): boolean => s.audio.done && s.documents.done;

export const DEFAULT_CACHE: TelegramCacheSettings = { limitMb: 2048, clearAfterDays: 0 };

export interface LibraryDoc {
  sources: TgSource[];
  tracks: TgTrack[];
  cache: TelegramCacheSettings;
}

const EMPTY: LibraryDoc = { sources: [], tracks: [], cache: DEFAULT_CACHE };

export const infoOf = (t: TgTrack) => merge(t.telegram, t.tags ?? null, t.fileName);

export type Added = 'new-song' | 'new-copy' | 'known';

/** A library file read back: anything malformed is dropped rather than trusted. */
export function parseLibrary(text: string): LibraryDoc {
  const raw = JSON.parse(text) as Partial<LibraryDoc> | null;
  if (!raw || typeof raw !== 'object') return EMPTY;
  const isNum = (n: unknown): n is number => typeof n === 'number' && Number.isFinite(n);
  const mark = (m: unknown): ScanMark => {
    const o = m as Partial<ScanMark> | null;
    return o && isNum(o.newest) && isNum(o.resumeFrom) ? { newest: o.newest, resumeFrom: o.resumeFrom, done: o.done === true } : NO_MARK;
  };
  const sources = (Array.isArray(raw.sources) ? raw.sources : [])
    .filter((s): s is TgSource => !!s && isNum(s.chatId) && typeof s.title === 'string')
    .map((s) => ({
      chatId: s.chatId,
      title: s.title,
      kind: (['saved', 'private', 'group', 'channel'] as const).includes(s.kind) ? s.kind : 'private',
      audio: mark(s.audio),
      documents: mark(s.documents),
      syncedAt: isNum(s.syncedAt) ? s.syncedAt : 0,
      skipped: s.skipped && typeof s.skipped === 'object' ? s.skipped : {},
    }));
  const tracks = (Array.isArray(raw.tracks) ? raw.tracks : []).filter(
    (t): t is TgTrack => !!t && typeof t.uniqueId === 'string' && Array.isArray(t.refs) && t.refs.length > 0 && typeof t.fileName === 'string',
  );
  const cache = raw.cache && isNum(raw.cache.limitMb) && isNum(raw.cache.clearAfterDays) ? raw.cache : DEFAULT_CACHE;
  return { sources, tracks, cache };
}

/**
 * Where the library is kept between runs: one JSON document. The desktop app writes it as a
 * file in its data folder (web/desktop/src/main/telegram/telegram.ts), the web player as a record
 * in IndexedDB (web/app/src/telegram/browser/storage.ts). [write] may throw; it's tried again
 * with the next change.
 */
export interface LibraryStorage {
  /** The document as last written, or null when there's none yet. */
  read(): string | null;
  write(text: string): void;
}

/**
 * The Telegram library on this computer: the chats picked and the songs found in them, kept as
 * one JSON document (nothing in it signs in to anything: no keys, no tokens). Duplicate files
 * are one song; a song goes when its last copy does.
 */
export class TelegramStore {
  private doc: LibraryDoc = EMPTY;
  private byId = new Map<string, TgTrack>();
  private byMessage = new Map<string, string>();
  private readonly storage: LibraryStorage | null;
  private saveTimer: ReturnType<typeof setTimeout> | null = null;
  private dirty = false;
  private readonly listeners = new Set<() => void>();
  /** Goes up with every change, so the page knows to read the library again. */
  revision = 0;

  constructor(storage: LibraryStorage | null) {
    this.storage = storage;
    if (storage) {
      try {
        const text = storage.read();
        if (text) this.publish(parseLibrary(text));
      } catch {
        /* unreadable: an empty library */
      }
    }
  }

  get library(): LibraryDoc {
    return this.doc;
  }
  get tracks(): TgTrack[] {
    return this.doc.tracks;
  }
  get sources(): TgSource[] {
    return this.doc.sources;
  }

  onChange(listener: () => void): () => void {
    this.listeners.add(listener);
    return () => this.listeners.delete(listener);
  }

  track(uniqueId: string): TgTrack | null {
    return this.byId.get(uniqueId) ?? null;
  }

  trackAt(chatId: number, messageId: number): TgTrack | null {
    const id = this.byMessage.get(`${chatId}/${messageId}`);
    return id ? (this.byId.get(id) ?? null) : null;
  }

  /** Adds the song in [message] (which must carry playable media): a new song, another copy of one here, or nothing new. */
  add(message: TgMessage): Added {
    const media = message.media;
    const unique = media?.file.uniqueId.trim();
    if (!media || !unique) return 'known';
    const ref: TgRef = { chatId: message.chatId, messageId: message.id, date: message.date };
    return this.edit((doc) => {
      const existing = this.byId.get(unique);
      if (!existing) {
        const track: TgTrack = {
          uniqueId: unique,
          refs: [ref],
          fileName: media.fileName,
          mimeType: media.mimeType,
          size: fileLength(media.file),
          telegram: fromTelegram(media),
          thumbnailPending: media.thumbnail !== null,
          addedAt: message.date,
        };
        return [{ ...doc, tracks: [...doc.tracks, track] }, 'new-song'];
      }
      if (existing.refs.some((r) => r.chatId === ref.chatId && r.messageId === ref.messageId)) return [doc, 'known'];
      // The copy posted first stays the one played; the song dates from it.
      const earliest = Math.min(existing.addedAt || Infinity, ref.date || Infinity);
      const merged: TgTrack = {
        ...existing,
        refs: [...existing.refs, ref],
        addedAt: Number.isFinite(earliest) ? earliest : existing.addedAt,
        // A copy with a cover gives the song one, if it has none yet.
        thumbnailPending: existing.thumbnailPending || (!existing.thumbArt && media.thumbnail !== null),
      };
      return [{ ...doc, tracks: doc.tracks.map((t) => (t.uniqueId === unique ? merged : t)) }, 'new-copy'];
    });
  }

  /** Takes these messages' copies away; answers the songs left with no copy, which are gone. */
  removeMessages(chatId: number, messageIds: readonly number[]): TgTrack[] {
    const ids = new Set(messageIds);
    return this.removeRefs((r) => r.chatId === chatId && ids.has(r.messageId));
  }

  removeChat(chatId: number): TgTrack[] {
    return this.removeRefs((r) => r.chatId === chatId);
  }

  /** Copies in [chatId] whose message wasn't [seen] on a full read of it. */
  removeUnseen(chatId: number, seen: ReadonlySet<number>): TgTrack[] {
    return this.removeRefs((r) => r.chatId === chatId && !seen.has(r.messageId));
  }

  private removeRefs(gone: (r: TgRef) => boolean): TgTrack[] {
    return this.edit((doc) => {
      const dropped: TgTrack[] = [];
      let changed = false;
      const kept: TgTrack[] = [];
      for (const t of doc.tracks) {
        if (!t.refs.some(gone)) {
          kept.push(t);
          continue;
        }
        changed = true;
        const refs = t.refs.filter((r) => !gone(r));
        if (refs.length) kept.push({ ...t, refs });
        else dropped.push(t);
      }
      return [changed ? { ...doc, tracks: kept } : doc, dropped];
    });
  }

  updateTrack(uniqueId: string, change: (t: TgTrack) => TgTrack): void {
    this.edit((doc) => [{ ...doc, tracks: doc.tracks.map((t) => (t.uniqueId === uniqueId ? change(t) : t)) }, undefined]);
  }

  updateSource(chatId: number, change: (s: TgSource) => TgSource): void {
    this.edit((doc) => [{ ...doc, sources: doc.sources.map((s) => (s.chatId === chatId ? change(s) : s)) }, undefined]);
  }

  /** The chats picked, in order. Chats still picked keep how far they were read; the rest take their songs with them (answered). */
  setSources(chats: readonly TgChat[]): TgTrack[] {
    const keep = new Set(chats.map((c) => c.id));
    const gone = this.sources.filter((s) => !keep.has(s.chatId)).flatMap((s) => this.removeChat(s.chatId));
    this.edit((doc) => {
      const old = new Map(doc.sources.map((s) => [s.chatId, s]));
      const sources = chats.map((c): TgSource => {
        const before = old.get(c.id);
        return before
          ? { ...before, title: c.title, kind: c.kind }
          : { chatId: c.id, title: c.title, kind: c.kind, audio: NO_MARK, documents: NO_MARK, syncedAt: 0, skipped: {} };
      });
      return [{ ...doc, sources }, undefined];
    });
    return gone;
  }

  setCache(settings: TelegramCacheSettings): void {
    this.edit((doc) => [{ ...doc, cache: settings }, undefined]);
  }

  /** Empties the library (signing out). */
  clear(): void {
    this.edit(() => [EMPTY, undefined]);
  }

  private edit<T>(change: (doc: LibraryDoc) => [LibraryDoc, T]): T {
    const [doc, result] = change(this.doc);
    if (doc !== this.doc) {
      this.publish(doc);
      this.dirty = true;
      this.scheduleSave();
      for (const listener of this.listeners) listener();
    }
    return result;
  }

  private publish(doc: LibraryDoc): void {
    this.doc = doc;
    this.revision++;
    this.byId = new Map(doc.tracks.map((t) => [t.uniqueId, t]));
    this.byMessage = new Map();
    for (const t of doc.tracks) for (const r of t.refs) this.byMessage.set(`${r.chatId}/${r.messageId}`, t.uniqueId);
  }

  private scheduleSave(): void {
    if (!this.storage || this.saveTimer) return;
    this.saveTimer = setTimeout(() => {
      this.saveTimer = null;
      this.flush();
    }, 1500);
  }

  /** Writes a change still waiting for its save, whole. */
  flush(): void {
    if (this.saveTimer) clearTimeout(this.saveTimer);
    this.saveTimer = null;
    if (!this.storage || !this.dirty) return;
    this.dirty = false;
    try {
      this.storage.write(JSON.stringify(this.doc));
    } catch {
      // Kept in memory; tried again with the next change.
      this.dirty = true;
    }
  }
}
