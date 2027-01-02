import assert from 'node:assert/strict';
import { test } from 'node:test';
import { audioMessage, documentMessage, textMessage } from './fixtures.test-util.ts';
import { judge } from '@opentune/shared/telegram/formats';
import { libraryOf } from '@opentune/shared/telegram/libraryView';
import { fromFileName, merge } from '@opentune/shared/telegram/metadata';
import { TelegramStore } from '@opentune/shared/telegram/store';
import { TelegramSync } from '@opentune/shared/telegram/sync';
import { message, update, type TdObject } from '@opentune/shared/telegram/tdjson';
import type { TelegramClient, TgFilter, TgPage } from '@opentune/shared/telegram/types';

const SAVED = 777;
const CHANNEL = -1001234567890;

/** A client that answers searchChatMessages from [chats] (newest first), a page at a time, and nothing else. */
function fakeSearch(chats: Record<number, { audio: TdObject[]; document: TdObject[] }>): TelegramClient {
  const search = async (chatId: number, from: number, limit: number, filter: TgFilter): Promise<TgPage> => {
    const all = (chats[chatId]?.[filter] ?? []).map(message).sort((a, b) => b.id - a.id);
    const rest = from === 0 ? all : all.filter((m) => m.id < from);
    const page = rest.slice(0, limit);
    return { messages: page, nextFromMessageId: rest.length > limit ? page[page.length - 1]!.id : 0 };
  };
  return new Proxy({ search } as Partial<TelegramClient>, {
    get: (target, key) => (target as Record<string | symbol, unknown>)[key] ?? (() => Promise.reject(new Error(`unexpected call ${String(key)}`))),
  }) as TelegramClient;
}

const sample = {
  [SAVED]: {
    audio: [
      audioMessage(SAVED, 10, 1_700_000_010, { fileId: 1, uniqueId: 'AgADa1', title: 'Digital Love', performer: 'Daft Punk', fileName: '03 Digital Love.mp3', cover: true }),
      audioMessage(SAVED, 11, 1_700_000_011, { fileId: 2, uniqueId: 'AgADa2', title: 'One More Time', performer: 'Daft Punk', fileName: 'one.mp3' }),
      // Telegram's audio type with no title: named after its file.
      audioMessage(SAVED, 12, 1_700_000_012, { fileId: 3, uniqueId: 'AgADa3', fileName: '02 - Massive Attack - Teardrop.m4a', mime: 'audio/mp4' }),
      // The same file posted again: one song, two copies.
      audioMessage(SAVED, 13, 1_700_000_013, { fileId: 4, uniqueId: 'AgADa1', title: 'Digital Love', performer: 'Daft Punk', fileName: '03 Digital Love.mp3' }),
    ],
    document: [
      documentMessage(SAVED, 20, 1_700_000_020, { fileId: 5, uniqueId: 'AgADd1', fileName: 'Aphex Twin - Xtal.flac', mime: 'audio/flac' }),
      // Can't be played here: counted as skipped.
      documentMessage(SAVED, 21, 1_700_000_021, { fileId: 6, uniqueId: 'AgADd2', fileName: 'Live.ape', mime: 'application/octet-stream' }),
      // Not music at all.
      documentMessage(SAVED, 22, 1_700_000_022, { fileId: 7, uniqueId: 'AgADd3', fileName: 'notes.pdf', mime: 'application/pdf' }),
      documentMessage(SAVED, 23, 1_700_000_023, { fileId: 8, uniqueId: 'AgADd4', fileName: 'set.m3u', mime: 'audio/x-mpegurl' }),
    ],
  },
  [CHANNEL]: {
    audio: Array.from({ length: 7 }, (_, i) =>
      audioMessage(CHANNEL, 100 + i, 1_600_000_000 + i, { fileId: 50 + i, uniqueId: `AgADc${i}`, title: `Track ${i}`, performer: 'Boards of Canada', fileName: `${i}.mp3` }),
    ),
    document: [textMessage(CHANNEL, 200, 1_600_000_100)],
  },
};

test('telegram library: messages read from TDLib’s JSON', () => {
  const m = message(sample[SAVED].audio[0]!);
  assert.equal(m.chatId, SAVED);
  assert.equal(m.id, 10);
  assert.equal(m.media?.isAudio, true);
  assert.equal(m.media?.file.uniqueId, 'AgADa1');
  assert.equal(m.media?.file.size, 5_000_000);
  assert.equal(m.media?.title, 'Digital Love');
  assert.equal(m.media?.thumbnail?.uniqueId, 'AgADa1-thumb');
  assert.equal(message(textMessage(1, 2, 3)).media, null);
  assert.deepEqual(update({ _: 'updateDeleteMessages', chat_id: 5, message_ids: [1, 2], is_permanent: true, from_cache: false }), {
    type: 'deleted',
    chatId: 5,
    messageIds: [1, 2],
  });
  // Only dropped from TDLib's cache: still in the chat.
  assert.equal(update({ _: 'updateDeleteMessages', chat_id: 5, message_ids: [1], is_permanent: false, from_cache: true }), null);
});

test('telegram library: which files are songs the desktop plays', () => {
  assert.equal(judge('a.mp3', 'audio/mpeg', true), 'playable');
  assert.equal(judge('a.flac', 'audio/flac', false), 'playable');
  assert.equal(judge('a.FLAC', '', false), 'playable');
  assert.equal(judge('', 'audio/ogg', false), 'playable');
  assert.equal(judge('voice', '', true), 'playable');
  assert.equal(judge('a.ape', '', false), 'unsupported');
  assert.equal(judge('a.alac', 'audio/alac', false), 'unsupported');
  assert.equal(judge('clip.mp4', 'video/mp4', false), 'not-audio');
  assert.equal(judge('a.pdf', 'application/pdf', false), 'not-audio');
  assert.equal(judge('list.m3u8', 'audio/x-mpegurl', false), 'not-audio');
});

test('telegram library: names from Telegram, then the file name', () => {
  assert.deepEqual(fromFileName('01 - Artist - Title.flac'), { title: 'Title', artist: 'Artist', trackNumber: 1 });
  assert.deepEqual(fromFileName('Artist - Title.mp3'), { title: 'Title', artist: 'Artist', trackNumber: null });
  assert.deepEqual(fromFileName('03. Title.m4a'), { title: 'Title', trackNumber: 3 });
  assert.deepEqual(fromFileName('my_song.ogg'), { title: 'my song', trackNumber: null });
  const named = merge({ title: ' ', artist: '<unknown>' }, { album: 'Mezzanine', albumArtist: 'Massive Attack', year: 1998 }, '02 - Massive Attack - Teardrop.m4a');
  assert.equal(named.title, 'Teardrop');
  assert.equal(named.artist, 'Massive Attack');
  assert.equal(named.album, 'Mezzanine');
  assert.equal(named.trackNumber, 2);
  assert.equal(named.year, 1998);
});

test('telegram library: a sync builds songs, albums and artists, chat by chat', async () => {
  const store = new TelegramStore(null);
  store.setSources([
    { id: SAVED, title: 'Saved Messages', kind: 'saved' },
    { id: CHANNEL, title: 'Ambient', kind: 'channel' },
  ]);
  const progress: unknown[] = [];
  const sync = new TelegramSync({ client: fakeSearch(sample), store, pageSize: 3, onProgress: (p) => progress.push(p) });
  const outcome = await sync.sync();
  assert.deepEqual(outcome, { newSongs: 11, copies: 1, skipped: 1, removed: 0, failed: 0 });
  assert.ok(progress.length > 2);
  assert.equal(progress.at(-1), null);

  const saved = store.sources.find((s) => s.chatId === SAVED)!;
  assert.deepEqual(saved.skipped, { ape: 1 });
  assert.ok(saved.audio.done && saved.documents.done && saved.syncedAt > 0);
  assert.equal(saved.audio.newest, 13);

  const digital = store.track('AgADa1')!;
  assert.deepEqual(digital.refs.map((r) => r.messageId).sort(), [10, 13]);
  assert.equal(digital.addedAt, 1_700_000_010);
  assert.equal(digital.thumbnailPending, true);

  const lib = libraryOf(store.tracks, store.revision);
  assert.equal(lib.songs.length, 11);
  // Newest posted first.
  assert.equal(lib.songs[0]!.title, 'Xtal');
  assert.equal(lib.songs[0]!.artist, 'Aphex Twin');
  assert.equal(lib.songs[0]!.id, 'tg:AgADd1');
  const teardrop = lib.songs.find((s) => s.id === 'tg:AgADa3')!;
  assert.deepEqual([teardrop.title, teardrop.artist, teardrop.trackNumber], ['Teardrop', 'Massive Attack', 2]);
  assert.equal(lib.songs.find((s) => s.id === 'tg:AgADa1')!.durationSec, 200);
  // No album tags read yet: no albums; every credited artist is one.
  assert.equal(lib.albums.length, 0);
  assert.deepEqual(
    lib.artists.map((a) => [a.name, a.songIds.length]),
    [
      ['Aphex Twin', 1],
      ['Boards of Canada', 7],
      ['Daft Punk', 2],
      ['Massive Attack', 1],
    ],
  );
});

test('telegram library: albums group by album and album artist, in track order', () => {
  const store = new TelegramStore(null);
  const add = (id: number, unique: string, title: string, track: number, album: string, artist: string) => {
    store.add(message(audioMessage(1, id, id, { fileId: id, uniqueId: unique, title, performer: artist })));
    store.updateTrack(unique, (t) => ({ ...t, tags: { album, albumArtist: artist, trackNumber: track, year: 2001 } }));
  };
  add(1, 'u1', 'Aerodynamic', 2, 'Discovery', 'Daft Punk');
  add(2, 'u2', 'One More Time', 1, 'Discovery', 'Daft Punk');
  add(3, 'u3', 'Da Funk', 2, 'Homework', 'daft punk');
  const lib = libraryOf(store.tracks, store.revision);
  assert.deepEqual(
    lib.albums.map((a) => [a.title, a.artist, a.year, a.songIds]),
    [
      ['Discovery', 'Daft Punk', 2001, ['tg:u2', 'tg:u1']],
      ['Homework', 'daft punk', 2001, ['tg:u3']],
    ],
  );
  // One artist whatever the spelling, named as most of their songs have it.
  assert.equal(lib.artists.length, 1);
  assert.equal(lib.artists[0]!.name, 'Daft Punk');
  assert.equal(lib.artists[0]!.albumIds.length, 2);
});

test('telegram library: live updates for picked chats only', async () => {
  const store = new TelegramStore(null);
  store.setSources([{ id: SAVED, title: 'Saved Messages', kind: 'saved' }]);
  const gone: string[] = [];
  const sync = new TelegramSync({ client: fakeSearch({}), store, onGone: (t) => gone.push(...t.map((x) => x.uniqueId)) });
  const newMessage = (raw: TdObject) => update({ _: 'updateNewMessage', message: raw })!;

  assert.equal(sync.apply(newMessage(audioMessage(SAVED, 50, 1, { fileId: 1, uniqueId: 'n1', title: 'New' }))), true);
  // A chat that isn't a source, and a message that isn't music, change nothing.
  assert.equal(sync.apply(newMessage(audioMessage(999, 51, 1, { fileId: 2, uniqueId: 'n2', title: 'Elsewhere' }))), false);
  assert.equal(sync.apply(newMessage(textMessage(SAVED, 52, 1))), false);
  assert.equal(store.tracks.length, 1);

  // An edit that swaps the file: the old song goes, the new one comes.
  const edited = update({ _: 'updateMessageContent', chat_id: SAVED, message_id: 50, new_content: audioMessage(SAVED, 50, 1, { fileId: 3, uniqueId: 'n3', title: 'Edited' }).content })!;
  assert.equal(sync.apply(edited), true);
  assert.deepEqual(store.tracks.map((t) => t.uniqueId), ['n3']);
  assert.deepEqual(gone, ['n1']);

  assert.equal(sync.apply(update({ _: 'updateDeleteMessages', chat_id: SAVED, message_ids: [50], is_permanent: true, from_cache: false })!), true);
  assert.equal(store.tracks.length, 0);
  assert.deepEqual(gone, ['n1', 'n3']);
});

test('telegram library: a chat no longer picked takes its songs with it', async () => {
  const store = new TelegramStore(null);
  store.setSources([
    { id: SAVED, title: 'Saved Messages', kind: 'saved' },
    { id: CHANNEL, title: 'Ambient', kind: 'channel' },
  ]);
  await new TelegramSync({ client: fakeSearch(sample), store }).sync();
  const gone = store.setSources([{ id: SAVED, title: 'Saved Messages', kind: 'saved' }]);
  assert.equal(gone.length, 7);
  assert.equal(store.tracks.length, 4);
  // The ones still picked keep how far they were read.
  assert.equal(store.sources[0]!.audio.done, true);
});

test('telegram library: a chat unticked while it is read leaves nothing behind', async () => {
  const store = new TelegramStore(null);
  store.setSources([{ id: CHANNEL, title: 'Ambient', kind: 'channel' }]);
  const client = fakeSearch(sample);
  const search = client.search.bind(client);
  let pages = 0;
  client.search = async (...args) => {
    const page = await search(...args);
    if (++pages === 2) store.setSources([]);
    return page;
  };
  await new TelegramSync({ client, store, pageSize: 3 }).sync();
  assert.equal(store.sources.length, 0);
  assert.equal(store.tracks.length, 0);
});
