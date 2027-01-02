// @vitest-environment happy-dom
import { beforeEach, expect, it, vi } from 'vitest';

const KEY = 'opentune:connect';
beforeEach(() => {
  localStorage.clear();
  vi.resetModules();
});

it('a change here keeps what another tab saved meanwhile', async () => {
  localStorage.setItem(KEY, JSON.stringify({ id: 'browser', name: 'Firefox', secret: 'old' }));
  const { setDeviceName, useConnect } = await import('./connect');
  expect(useConnect.getState().saved.secret).toBe('old');
  // Another tab pairs with a phone; this one, opened before, only changes the name.
  localStorage.setItem(KEY, JSON.stringify({ id: 'browser', name: 'Firefox', secret: 'paired', syncPlays: false }));
  setDeviceName('Desk');
  expect(JSON.parse(localStorage.getItem(KEY)!)).toMatchObject({ id: 'browser', name: 'Desk', secret: 'paired', syncPlays: false });
  expect(useConnect.getState().saved.secret).toBe('paired');
});

it('finds where a long library goes on', async () => {
  const { morePlaylists, pick } = await import('./accountSync');
  const row = (title: string, browseId: string) => ({ title: { runs: [{ text: title }] }, navigationEndpoint: { browseEndpoint: { browseId } } });
  expect(morePlaylists({ grid: { items: [row('Mix', 'VL1')], continuations: [{ nextContinuationData: { continuation: 'page2' } }] } })).toBe('page2');
  expect(morePlaylists({ items: [{ continuationItemRenderer: { continuationEndpoint: { continuationCommand: { token: 'page3' } } } }] })).toBe('page3');
  const last = { grid: { items: [row('OpenTune Connect', 'VL9')] } };
  expect(morePlaylists(last)).toBeNull();
  expect(pick(last)).toBe('VL9');
});
