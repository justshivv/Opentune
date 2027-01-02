// @vitest-environment happy-dom
import { act } from 'react';
import { createRoot } from 'react-dom/client';
import { expect, it, vi } from 'vitest';

const net = vi.hoisted(() => ({ down: false, failPage: -1 }));
vi.mock('@/extension/useSpotifyAuth', () => ({ useSpotifyAuth: () => ({ state: 'ready', auth: { signedIn: true, user: { name: 'u' } } }), useSpotifySignedIn: () => true }));
vi.mock('@/data/music/api', () => ({
  searchSongs: async (q: string) => {
    if (net.down) throw new TypeError('Failed to fetch');
    return [{ videoId: `v${q}`, title: q.split(' ')[0], artists: [{ name: 'A', id: null }], album: null, durationSec: 200, explicit: false, thumbnail: null, index: null, plays: null }];
  },
}));
vi.mock('@/extension/bridge', () => ({
  getBridge: () => ({
    call: async (_method: string, p: { offset: number }) => {
      if (p.offset === net.failPage) throw new Error('network');
      const items = Array.from({ length: Math.min(10, 25 - p.offset) }, (_, i) => ({ id: `t${p.offset + i}`, title: `S${p.offset + i}`, artist: 'A', album: null, durationMs: 200_000, imageUrl: null }));
      return { items, raw: items.length, total: 25 };
    },
  }),
}));

it('a playlist cut short by the connection goes on from there, and its songs are not called missing', async () => {
  (globalThis as unknown as { IS_REACT_ACT_ENVIRONMENT: boolean }).IS_REACT_ACT_ENVIRONMENT = true;
  const { useSpotifyRows } = await import('./queries');
  let rows!: ReturnType<typeof useSpotifyRows>;
  const Page = () => {
    rows = useSpotifyRows('p');
    return null;
  };
  const pass = (ms: number) => act(async () => void (await new Promise((r) => setTimeout(r, ms))));
  const root = createRoot(document.createElement('div'));
  net.down = true;
  net.failPage = 10;
  await act(async () => root.render(<Page />));
  await pass(50);
  expect([rows.status, rows.rows.length]).toEqual(['error', 10]);
  expect(rows.rows.some((t) => t.unavailable === 'missing')).toBe(false);

  net.down = false;
  net.failPage = -1;
  await act(async () => rows.retry());
  await pass(3_600);
  expect([rows.status, rows.rows.length, rows.matching]).toEqual(['ready', 25, 0]);
  expect(rows.rows.every((t) => !t.unavailable)).toBe(true);
  await act(async () => root.unmount());
}, 15_000);
