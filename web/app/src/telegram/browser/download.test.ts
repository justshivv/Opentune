import type { TgFile, TgUpdate } from '@opentune/shared/telegram/types';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { downloadWhole, FetchStalled, fractionOf, progressOf, type FetchProgress } from './download';

const file = (over: Partial<TgFile> = {}): TgFile => ({
  id: 5,
  size: 1000,
  expectedSize: 1000,
  uniqueId: 'u5',
  localPath: '',
  downloadedPrefix: 0,
  downloadedSize: 0,
  complete: false,
  downloading: false,
  canBeDeleted: false,
  ...over,
});

/** A TDLib client as downloadWhole uses it: updates are pushed by the test. */
function fakeClient(answer: (id: number) => TgFile = () => file({ downloading: true })) {
  const listeners = new Set<(u: TgUpdate) => void>();
  const client = {
    downloads: [] as number[][],
    files: 0,
    onUpdate(listener: (u: TgUpdate) => void) {
      listeners.add(listener);
      return () => listeners.delete(listener);
    },
    async download(id: number, offset: number, limit: number, priority: number) {
      client.downloads.push([id, offset, limit, priority]);
      return answer(id);
    },
    async file(id: number) {
      client.files++;
      return answer(id);
    },
    push(f: TgFile) {
      for (const l of [...listeners]) l({ type: 'file', file: f } as TgUpdate);
    },
    listening: () => listeners.size,
  };
  return client;
}

describe('progressOf', () => {
  it('counts what is here, never past the file’s length', () => {
    expect(progressOf(file({ downloadedPrefix: 200, downloadedSize: 300 }))).toEqual({ received: 300, total: 1000 });
    expect(progressOf(file({ downloadedSize: 5000 }))).toEqual({ received: 1000, total: 1000 });
    expect(progressOf(file({ complete: true, downloadedSize: 10 }))).toEqual({ received: 1000, total: 1000 });
    expect(progressOf(file({ size: 0, expectedSize: 0, downloadedSize: 42 }))).toEqual({ received: 42, total: 0 });
    expect(fractionOf({ received: 250, total: 1000 })).toBe(0.25);
    expect(fractionOf({ received: 42, total: 0 })).toBeNull();
  });
});

describe('downloadWhole', () => {
  beforeEach(() => vi.useFakeTimers());
  afterEach(() => vi.useRealTimers());

  it('resolves at once for a file that is here', async () => {
    const client = fakeClient();
    const seen: FetchProgress[] = [];
    const done = await downloadWhole(client, file({ complete: true }), { onProgress: (p) => seen.push(p) });
    expect(done.complete).toBe(true);
    expect(client.downloads).toEqual([]);
    expect(seen).toEqual([{ received: 1000, total: 1000 }]);
  });

  it('reports progress from updates until the file is complete, then stops listening', async () => {
    const client = fakeClient();
    const seen: FetchProgress[] = [];
    const whole = downloadWhole(client, file(), { onProgress: (p) => seen.push(p), priority: 32 });
    expect(client.listening()).toBe(1);
    client.push(file({ downloading: true, downloadedSize: 400 }));
    client.push(file({ downloading: true, downloadedSize: 400 }));
    client.push(file({ id: 9, downloading: true, downloadedSize: 900 }));
    client.push(file({ downloading: true, downloadedSize: 800 }));
    client.push(file({ complete: true, downloadedSize: 1000 }));
    const done = await whole;
    expect(done.complete).toBe(true);
    expect(client.downloads).toEqual([[5, 0, 0, 32]]);
    expect(seen.map((p) => p.received)).toEqual([400, 800, 1000]);
    expect(client.listening()).toBe(0);
  });

  it('fetches again a file whose stored copy is gone, ignoring the stale “complete”', async () => {
    const client = fakeClient(() => file({ complete: true }));
    let settled = false;
    const whole = downloadWhole(client, file({ complete: true }), { force: true }).then((f) => ((settled = true), f));
    await vi.advanceTimersByTimeAsync(0);
    expect(client.downloads.length).toBe(1);
    client.push(file({ downloading: true, downloadedSize: 10 }));
    await vi.advanceTimersByTimeAsync(0);
    expect(settled).toBe(false);
    client.push(file({ complete: true }));
    expect((await whole).complete).toBe(true);
  });

  it('asks again when nothing comes, and gives up after a few stalls', async () => {
    const client = fakeClient();
    const whole = downloadWhole(client, file(), { stallMs: 1000, checkMs: 100, maxStalls: 2 });
    const failed = expect(whole).rejects.toBeInstanceOf(FetchStalled);
    await vi.advanceTimersByTimeAsync(1100);
    expect(client.files).toBe(1);
    expect(client.downloads.length).toBe(2);
    await vi.advanceTimersByTimeAsync(2200);
    await failed;
    expect(client.listening()).toBe(0);
  });

  it('progress resets the stall clock', async () => {
    const client = fakeClient();
    let failed = false;
    const whole = downloadWhole(client, file(), { stallMs: 1000, checkMs: 100, maxStalls: 0 }).catch(() => (failed = true));
    for (let i = 1; i <= 5; i++) {
      await vi.advanceTimersByTimeAsync(800);
      client.push(file({ downloading: true, downloadedSize: i * 100 }));
    }
    expect(failed).toBe(false);
    client.push(file({ complete: true }));
    await whole;
    expect(failed).toBe(false);
  });

  it('stops when aborted (a new song was chosen)', async () => {
    const client = fakeClient();
    const controller = new AbortController();
    const whole = downloadWhole(client, file(), { signal: controller.signal });
    controller.abort();
    await expect(whole).rejects.toHaveProperty('name', 'AbortError');
    expect(client.listening()).toBe(0);
    const already = downloadWhole(client, file(), { signal: controller.signal });
    await expect(already).rejects.toHaveProperty('name', 'AbortError');
  });

  it('fails with TDLib’s error', async () => {
    const client = fakeClient();
    client.download = async () => {
      throw new Error('FILE_REFERENCE_EXPIRED');
    };
    await expect(downloadWhole(client, file())).rejects.toThrow('FILE_REFERENCE_EXPIRED');
    expect(client.listening()).toBe(0);
  });
});
