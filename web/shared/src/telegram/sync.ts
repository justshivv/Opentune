import type { TelegramSyncOutcome, TelegramSyncProgress } from '../bridge/protocol.ts';
import { extensionOf, judgeMedia } from './formats.ts';
import { NO_MARK, isScanned, type ScanMark, type TelegramStore, type TgSource, type TgTrack } from './store.ts';
import type { TelegramClient, TgFilter, TgMessage, TgUpdate } from './types.ts';

/**
 * Keeps the Telegram library in step with the chats picked (the phone app's TelegramSync.kt).
 *
 * A chat is first read to the end, a page at a time, newest first: its music messages, then its
 * documents (audio files sent as files). A first read cut short goes on where it stopped. After
 * that only what's newer than the newest message seen is read; while the app runs, new, edited
 * and deleted messages arrive as updates ([apply]). A full read reads everything again and
 * drops copies that are no longer there.
 */
export class TelegramSync {
  private readonly client: TelegramClient;
  private readonly store: TelegramStore;
  private readonly pageSize: number;
  private readonly onGone: (gone: TgTrack[]) => void;
  private readonly onProgress: (progress: TelegramSyncProgress | null) => void;
  private running: Promise<unknown> = Promise.resolve();
  private newSongs = 0;
  private copies = 0;
  private skipped = 0;
  private read = 0;

  constructor(options: {
    client: TelegramClient;
    store: TelegramStore;
    pageSize?: number;
    onGone?: (gone: TgTrack[]) => void;
    onProgress?: (progress: TelegramSyncProgress | null) => void;
  }) {
    this.client = options.client;
    this.store = options.store;
    this.pageSize = options.pageSize ?? 100;
    this.onGone = options.onGone ?? (() => undefined);
    this.onProgress = options.onProgress ?? (() => undefined);
  }

  /** Reads every source chat as described above. A read already running is waited for first. */
  sync(full = false): Promise<TelegramSyncOutcome> {
    const next = this.running.catch(() => undefined).then(() => this.syncAll(full));
    this.running = next;
    return next;
  }

  private async syncAll(full: boolean): Promise<TelegramSyncOutcome> {
    this.newSongs = 0;
    this.copies = 0;
    this.skipped = 0;
    this.read = 0;
    let removed = 0;
    let failed = 0;
    const sources = this.store.sources;
    try {
      for (const [i, source] of sources.entries()) {
        this.progress(source, i, sources.length);
        try {
          removed += await this.syncChat(source, full, i, sources.length);
        } catch {
          // Tried again at the next sync. Only the count is logged: a chat's name is the listener's.
          failed++;
        }
      }
    } finally {
      this.onProgress(null);
    }
    console.info(`[telegram] sync of ${sources.length} chats: ${this.newSongs} new songs, ${this.copies} copies, ${this.skipped} skipped, ${removed} removed, ${failed} failed`);
    return { newSongs: this.newSongs, copies: this.copies, skipped: this.skipped, removed, failed };
  }

  private progress(source: TgSource, index: number, total: number): void {
    this.onProgress({ chat: source.title, chatsDone: index, chats: total, newSongs: this.newSongs, read: this.read });
  }

  private async syncChat(source: TgSource, full: boolean, index: number, total: number): Promise<number> {
    const fresh = full || !isScanned(source);
    // A read from the start counts the unplayable files afresh.
    if (fresh && source.audio.resumeFrom === 0 && source.documents.resumeFrom === 0) this.store.updateSource(source.chatId, (s) => ({ ...s, skipped: {} }));
    const seen = full ? new Set<number>() : null;
    const audioDone = await this.pass(source, 'audio', full, seen, index, total);
    const documentsDone = await this.pass(source, 'document', full, seen, index, total);
    let removed = 0;
    if (seen && audioDone && documentsDone) {
      const gone = this.store.removeUnseen(source.chatId, seen);
      removed = gone.length;
      if (gone.length) this.onGone(gone);
    }
    if (audioDone && documentsDone) this.store.updateSource(source.chatId, (s) => ({ ...s, syncedAt: Date.now() }));
    return removed;
  }

  /** One search of one chat; true once it has reached what was already known, or the end. */
  private async pass(source: TgSource, filter: TgFilter, full: boolean, seen: Set<number> | null, index: number, total: number): Promise<boolean> {
    const chatId = source.chatId;
    const start = filter === 'audio' ? source.audio : source.documents;
    const mark = full ? NO_MARK : start;
    // Read before: only what's newer than the newest seen. Not yet read to the end: on from where it stopped.
    const stopAt = mark.done ? mark.newest : 0;
    let from = mark.done ? 0 : mark.resumeFrom;
    let newest = mark.newest;
    for (;;) {
      const page = await this.client.search(chatId, from, this.pageSize, filter);
      // No longer picked while it was being read: its songs are gone, and none are brought back.
      if (!this.store.sources.some((s) => s.chatId === chatId)) return false;
      let reachedKnown = false;
      for (const message of page.messages) {
        if (stopAt > 0 && message.id <= stopAt) {
          reachedKnown = true;
          break;
        }
        newest = Math.max(newest, message.id);
        seen?.add(message.id);
        this.take(message);
      }
      this.progress(source, index, total);
      from = page.nextFromMessageId;
      if (reachedKnown || page.messages.length === 0 || from === 0) {
        this.setMark(chatId, filter, { newest, resumeFrom: 0, done: true });
        return true;
      }
      // A first read keeps its place, so one cut short goes on from here.
      if (!mark.done) this.setMark(chatId, filter, { newest, resumeFrom: from, done: false });
    }
  }

  private setMark(chatId: number, filter: TgFilter, mark: ScanMark): void {
    this.store.updateSource(chatId, (s) => (filter === 'audio' ? { ...s, audio: mark } : { ...s, documents: mark }));
  }

  /** Keeps [message]'s song if it has one the player can play; counts it as skipped if it can't. */
  private take(message: TgMessage): void {
    this.read++;
    const media = message.media;
    if (!media) return;
    const verdict = judgeMedia(media);
    if (verdict === 'not-audio') return;
    if (verdict === 'unsupported') {
      this.skipped++;
      const ext = extensionOf(media.fileName) || media.mimeType.split('/')[1] || '?';
      this.store.updateSource(message.chatId, (s) => ({ ...s, skipped: { ...s.skipped, [ext]: (s.skipped[ext] ?? 0) + 1 } }));
      return;
    }
    const added = this.store.add(message);
    if (added === 'new-song') this.newSongs++;
    else if (added === 'new-copy') this.copies++;
  }

  /**
   * Applies one of TDLib's updates to the library: a new music message in a source chat is
   * added, an edited one follows its new file, a deleted one goes. True when the library changed.
   * A new message doesn't move the newest-seen mark: one missed while the app was closed would
   * be skipped by the next start's read otherwise.
   */
  apply(update: TgUpdate): boolean {
    const picked = (chatId: number) => this.store.sources.some((s) => s.chatId === chatId);
    switch (update.type) {
      case 'new-message': {
        const m = update.message;
        if (!picked(m.chatId) || !m.media || judgeMedia(m.media) !== 'playable') return false;
        return this.store.add(m) !== 'known';
      }
      case 'content-changed': {
        if (!picked(update.chatId)) return false;
        const before = this.store.trackAt(update.chatId, update.messageId);
        const media = update.media && judgeMedia(update.media) === 'playable' ? update.media : null;
        if (before && media && before.uniqueId === media.file.uniqueId) return false;
        const date = before?.refs.find((r) => r.chatId === update.chatId && r.messageId === update.messageId)?.date ?? 0;
        if (before) {
          const gone = this.store.removeMessages(update.chatId, [update.messageId]);
          if (gone.length) this.onGone(gone);
        }
        if (media) this.store.add({ chatId: update.chatId, id: update.messageId, date, media });
        return before !== null || media !== null;
      }
      case 'deleted': {
        if (!picked(update.chatId)) return false;
        const gone = this.store.removeMessages(update.chatId, update.messageIds);
        if (gone.length) this.onGone(gone);
        return true;
      }
      default:
        return false;
    }
  }
}
