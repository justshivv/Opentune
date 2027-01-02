// @vitest-environment happy-dom
import { expect, it, vi } from 'vitest';

const listen = (id: string, at: number) => ({ videoId: id, artist: 'A', durationSec: 200, playedAt: at, listenedMs: 150_000, title: id, albumName: null, thumbnail: null });
const openTab = async () => {
  vi.resetModules();
  return import('./listenLog');
};

it('two tabs keep what both heard, whichever closes last', async () => {
  localStorage.clear();
  const first = (await openTab()).ListenLog;
  first.add(listen('old', 1));
  first.flush();
  const second = (await openTab()).ListenLog;
  for (let i = 0; i < 20; i++) second.add(listen(`b${i}`, 10 + i));
  second.flush();
  first.flush();
  const after = (await openTab()).ListenLog.records();
  expect(after).toHaveLength(21);
  expect(after[0]!.videoId).toBe('b19');
  expect(after.at(-1)!.videoId).toBe('old');
});
