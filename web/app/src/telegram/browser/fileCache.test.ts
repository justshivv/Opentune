import { InUse, MB, storageRequest } from '@opentune/shared/telegram/cache';
import type { TelegramStore } from '@opentune/shared/telegram/store';
import { describe, expect, it } from 'vitest';
import { IdbFileCache, planEviction, type FileStore, type StoredFile, type UseLog } from './fileCache';

const DAY = 86_400_000;
const NOW = 100 * DAY;
const f = (key: string, mb: number, usedDaysAgo: number | null): StoredFile => ({ key, bytes: mb * MB, usedAt: usedDaysAgo === null ? 0 : NOW - usedDaysAgo * DAY });

describe('planEviction', () => {
  const files = [f('old', 100, 40), f('mid', 100, 10), f('new', 100, 1), f('never', 50, null), f('justNow', 100, 0)];

  it('keeps everything with no limits', () => {
    expect(planEviction(files, storageRequest({ limitMb: 0, clearAfterDays: 0 }, [], false), new Set(), NOW)).toEqual([]);
  });

  it('removes what went unplayed for the days chosen', () => {
    expect(planEviction(files, storageRequest({ limitMb: 0, clearAfterDays: 30 }, [], false), new Set(), NOW)).toEqual(['old', 'never']);
  });

  it('then the least recently played until the rest fit, never one played within the hour or in use', () => {
    const request = storageRequest({ limitMb: 200, clearAfterDays: 0 }, [], false);
    // 450 MB: “never” (oldest) and “old” go first; “mid” is queued so “new” goes instead.
    expect(planEviction(files, request, new Set(['mid']), NOW)).toEqual(['old', 'new', 'never']);
    // Nothing left that may go: the cache stays over its limit rather than cut a song in use.
    expect(planEviction([f('a', 500, 0)], request, new Set(), NOW)).toEqual([]);
    expect(planEviction([f('a', 500, 5)], request, new Set(['a']), NOW)).toEqual([]);
  });

  it('clearing now removes all but what is open or queued', () => {
    expect(planEviction(files, storageRequest({ limitMb: 2048, clearAfterDays: 0 }, [], true), new Set(['new']), NOW).sort()).toEqual(['justNow', 'mid', 'never', 'old']);
  });
});

describe('IdbFileCache', () => {
  function setup(stored: { key: string; bytes: number }[], used: Record<string, number>) {
    const files = [...stored];
    const log = new Map(Object.entries(used));
    const store: FileStore = {
      list: async () => [...files],
      delete: async (keys) => {
        for (const key of keys) files.splice(files.findIndex((x) => x.key === key), 1);
      },
    };
    const useLog: UseLog = {
      entries: async <T,>() => [...log.entries()] as [string, T][],
      put: async (key, value) => void log.set(key, value as number),
      delete: async (key) => void log.delete(key),
    };
    const inUse = new InUse();
    const library = { library: { cache: { limitMb: 150, clearAfterDays: 0 } } } as unknown as TelegramStore;
    return { files, log, inUse, cache: new IdbFileCache(store, useLog, library, inUse, () => NOW) };
  }

  it('measures tdweb’s store and trims it to the limit, least recently played first', async () => {
    const { files, log, inUse, cache } = setup(
      [
        { key: 'a', bytes: 100 * MB },
        { key: 'b', bytes: 100 * MB },
        { key: 'c', bytes: 40 * MB },
      ],
      { a: NOW - 3 * DAY, b: NOW - 2 * DAY, c: NOW - 5 * DAY },
    );
    inUse.queue(['c']);
    expect(await cache.size()).toBe(240 * MB);
    expect(await cache.overLimit()).toBe(true);
    expect(await cache.enforce()).toBe(140 * MB);
    expect(files.map((x) => x.key)).toEqual(['b', 'c']);
    expect(log.has('a')).toBe(false);
    expect(await cache.overLimit()).toBe(false);
  });

  it('a song just played goes last', async () => {
    const { files, cache } = setup(
      [
        { key: 'a', bytes: 100 * MB },
        { key: 'b', bytes: 100 * MB },
      ],
      {},
    );
    cache.touch('a');
    await Promise.resolve();
    expect(await cache.enforce()).toBe(100 * MB);
    expect(files.map((x) => x.key)).toEqual(['a']);
  });

  it('clears all but what is in use', async () => {
    const { files, inUse, cache } = setup(
      [
        { key: 'a', bytes: 1 },
        { key: 'b', bytes: 2 },
      ],
      {},
    );
    inUse.opened('b');
    expect(await cache.clearNow()).toBe(2);
    expect(files.map((x) => x.key)).toEqual(['b']);
  });
});
