import assert from 'node:assert/strict';
import { test } from 'node:test';
import { InUse } from '@opentune/shared/telegram/cache';
import type { TelegramFileReader, TelegramFiles } from '@opentune/shared/telegram/files';
import { TelegramStore } from '@opentune/shared/telegram/store';
import { chunksOf, CHUNK, parseRange, rangeHeaders, TelegramStreamer } from './stream.ts';
import type { TgFile } from '@opentune/shared/telegram/types';

test('telegram stream: Range headers as the media element sends them', () => {
  const size = 1000;
  assert.equal(parseRange(null, size), null);
  assert.equal(parseRange('', size), null);
  assert.deepEqual(parseRange('bytes=0-', size), { start: 0, end: 999 });
  assert.deepEqual(parseRange('bytes=0-499', size), { start: 0, end: 499 });
  assert.deepEqual(parseRange('bytes=500-', size), { start: 500, end: 999 });
  assert.deepEqual(parseRange('bytes=900-5000', size), { start: 900, end: 999 });
  assert.deepEqual(parseRange('bytes=999-999', size), { start: 999, end: 999 });
  assert.deepEqual(parseRange('bytes=-100', size), { start: 900, end: 999 });
  assert.deepEqual(parseRange('bytes=-5000', size), { start: 0, end: 999 });
  assert.deepEqual(parseRange('BYTES = 10 - 20', size), { start: 10, end: 20 });
  // Only the first of several ranges is served.
  assert.deepEqual(parseRange('bytes=0-9, 20-29', size), { start: 0, end: 9 });
  assert.equal(parseRange('bytes=1000-', size), 'unsatisfiable');
  assert.equal(parseRange('bytes=5000-6000', size), 'unsatisfiable');
  assert.equal(parseRange('bytes=-0', size), 'unsatisfiable');
  assert.equal(parseRange('bytes=0-', 0), 'unsatisfiable');
  // Ranges that can't be read are ignored: the whole file.
  assert.equal(parseRange('bytes=20-10', size), null);
  assert.equal(parseRange('bytes=-', size), null);
  assert.equal(parseRange('items=0-5', size), null);
  assert.equal(parseRange('bytes=abc-', size), null);
});

test('telegram stream: the answer’s status and headers', () => {
  assert.deepEqual(rangeHeaders(null, 1000), { status: 200, headers: { 'content-length': '1000', 'accept-ranges': 'bytes' } });
  assert.deepEqual(rangeHeaders({ start: 100, end: 199 }, 1000), {
    status: 206,
    headers: { 'content-length': '100', 'content-range': 'bytes 100-199/1000', 'accept-ranges': 'bytes' },
  });
  assert.deepEqual(chunksOf({ start: 0, end: 9 }, 4), [
    { start: 0, end: 3 },
    { start: 4, end: 7 },
    { start: 8, end: 9 },
  ]);
  assert.deepEqual(chunksOf({ start: 5, end: 5 }, 4), [{ start: 5, end: 5 }]);
  assert.equal(chunksOf({ start: 0, end: 3 * CHUNK }).length, 4);
});

function streamer(size: number) {
  const content = new Uint8Array(size).map((_, i) => i % 251);
  const store = new TelegramStore(null);
  store.add({
    chatId: 1,
    id: 10,
    date: 1,
    media: {
      isAudio: true,
      file: { id: 7, size, expectedSize: size, uniqueId: 'song', localPath: '', downloadedPrefix: 0, downloadedSize: 0, complete: false, downloading: false, canBeDeleted: true },
      fileName: 'a.flac',
      mimeType: 'audio/flac',
      title: 'A',
      performer: 'B',
      durationSeconds: 10,
      thumbnail: null,
    },
  });
  const reads: [number, number][] = [];
  const file: TgFile = { id: 7, size, expectedSize: size, uniqueId: 'song', localPath: '', downloadedPrefix: 0, downloadedSize: 0, complete: false, downloading: false, canBeDeleted: true };
  const files = { locate: async () => ({ file, ref: { chatId: 1, messageId: 10, date: 1 } }) } as unknown as TelegramFiles;
  // Hands out at most 300 bytes a read, as a file still arriving would.
  const reader = {
    read: async (_id: number, position: number, count: number) => {
      reads.push([position, count]);
      return content.slice(position, position + Math.min(count, 300));
    },
  } as unknown as TelegramFileReader;
  const released: number[] = [];
  const inUse = new InUse();
  const s = new TelegramStreamer({ store, files, reader, inUse, artDir: '/nowhere', origin: 'app://neptune', released: (id) => released.push(id) });
  return { s, content, reads, released, inUse };
}

test('telegram stream: a Range request answers just that part, read as it arrives', async () => {
  const { s, content, released, inUse } = streamer(2000);
  const response = await s.handle(new Request('neptune-tg://media/song', { headers: { range: 'bytes=100-1099' } }));
  assert.equal(response.status, 206);
  assert.equal(response.headers.get('content-range'), 'bytes 100-1099/2000');
  assert.equal(response.headers.get('content-length'), '1000');
  assert.equal(response.headers.get('content-type'), 'audio/flac');
  assert.equal(response.headers.get('access-control-allow-origin'), 'app://neptune');
  assert.ok(inUse.isOpen('song'));
  const body = new Uint8Array(await response.arrayBuffer());
  assert.deepEqual(body, content.slice(100, 1100));
  assert.ok(!inUse.isOpen('song'));
  assert.deepEqual(released, [7]);
});

test('telegram stream: whole files, HEAD, a range past the end and unknown songs', async () => {
  const { s, content } = streamer(700);
  const whole = await s.handle(new Request('neptune-tg://media/song'));
  assert.equal(whole.status, 200);
  assert.equal(whole.headers.get('content-length'), '700');
  assert.deepEqual(new Uint8Array(await whole.arrayBuffer()), content);

  const head = await s.handle(new Request('neptune-tg://media/song', { method: 'HEAD', headers: { range: 'bytes=0-9' } }));
  assert.equal(head.status, 206);
  assert.equal(head.headers.get('content-length'), '10');

  const past = await s.handle(new Request('neptune-tg://media/song', { headers: { range: 'bytes=700-' } }));
  assert.equal(past.status, 416);
  assert.equal(past.headers.get('content-range'), 'bytes */700');

  assert.equal((await s.handle(new Request('neptune-tg://media/nope'))).status, 404);
  assert.equal((await s.handle(new Request('neptune-tg://media/..%2Fsecrets'))).status, 404);
  assert.equal((await s.handle(new Request('neptune-tg://elsewhere/song'))).status, 404);
  assert.equal((await s.handle(new Request('neptune-tg://media/song', { method: 'POST', body: 'x' }))).status, 405);
});

test('telegram stream: a request the player drops lets go of the file', async () => {
  const { s, released, inUse } = streamer(5000);
  const response = await s.handle(new Request('neptune-tg://media/song', { headers: { range: 'bytes=0-' } }));
  const reader = response.body!.getReader();
  await reader.read();
  assert.ok(inUse.isOpen('song'));
  await reader.cancel();
  assert.ok(!inUse.isOpen('song'));
  assert.deepEqual(released, [7]);
});
