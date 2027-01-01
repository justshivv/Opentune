// @vitest-environment happy-dom
import { act } from 'react';
import { createRoot } from 'react-dom/client';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';

(globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true;

const state = vi.hoisted(() => ({
  canvas: null as string | null,
  translateTo: 'en',
  ttml: '<tt xmlns="http://www.w3.org/ns/ttml"><body><div><p>Hello</p></div></body></tt>',
}));

vi.mock('@uimaxbai/am-lyrics/am-lyrics.js', () => ({}));
vi.mock('@/data/spotify/canvas', () => ({ useCanvas: () => state.canvas }));
vi.mock('@/lyrics/useLyrics', () => ({
  useLyrics: () => ({ data: { ttml: state.ttml, source: 'better-lyrics' }, isPending: false, fetchStatus: 'success', isFetching: false }),
  useLyricsUi: (sel: (s: unknown) => unknown) => sel({ states: {}, picked: {}, pick: () => undefined }),
}));
vi.mock('@/lyrics/http', () => ({ onUngrantedChange: () => () => undefined, ungrantedOrigins: new Set(), LYRIC_EXTENSION_ORIGINS: [] }));
vi.mock('@/lyrics/settings', () => ({
  enabledSources: () => ['better-lyrics'],
  useLyricsSettings: (sel: (s: unknown) => unknown = (s) => s) =>
    sel({ order: ['better-lyrics'], disabled: [], preferSyllables: false, paxsenixKey: '', translateTo: state.translateTo, setEnabled: () => undefined, move: () => undefined, setPreferSyllables: () => undefined, setPaxsenixKey: () => undefined, setTranslateTo: () => undefined, reset: () => undefined }),
}));
vi.mock('@/connect/shown', () => ({ useShownNowPlaying: () => ({ videoId: 'v1' }) }));
vi.mock('@/connect/connect', () => ({ useControlling: () => null, seekRemote: () => undefined }));
vi.mock('@/state/player', () => ({
  usePlayer: (sel: (s: unknown) => unknown) => sel({ deck: null, status: 'paused', seek: () => undefined }),
  getAudio: () => null,
}));

class FakeAmLyrics extends HTMLElement {
  updateComplete = Promise.resolve();
  currentTime = 0;
  ttml = '';
  highlightColor = '';
  interpolate = false;
  autoScroll = false;
  constructor() {
    super();
    this.attachShadow({ mode: 'open' });
  }
}
customElements.define('am-lyrics', FakeAmLyrics);

const fonts = document.fonts as unknown as { load?: (font: string) => Promise<unknown> };
if (typeof fonts?.load !== 'function') {
  Object.defineProperty(document, 'fonts', { configurable: true, value: { load: () => Promise.resolve([]) } });
}

const { LyricsPanel } = await import('./LyricsPanel');

let root: ReturnType<typeof createRoot> | null = null;
beforeEach(() => {
  state.canvas = null;
  localStorage.clear();
});
afterEach(() => {
  act(() => root?.unmount());
  root = null;
  document.body.innerHTML = '';
});

async function render() {
  const host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
  await act(async () => {
    root!.render(<LyricsPanel />);
  });
  await act(async () => {
    await new Promise((resolve) => setTimeout(resolve, 0));
  });
}

it('switches lyrics and picker to on-dark only after the Canvas fades in', async () => {
  await render();
  const el = document.querySelector('am-lyrics') as HTMLElement;
  expect(el).toBeTruthy();
  const ink = () => el.parentElement!.style.getPropertyValue('--am-lyrics-highlight-color');
  expect(ink()).toBe('var(--systemPrimary)');
  expect(el.className).not.toContain('--am-lyrics-highlight-color');
  const pickerButton = document.querySelector('button[aria-haspopup="menu"]') as HTMLButtonElement;
  const settingsButton = document.querySelector('button[aria-label="Lyric settings"]') as HTMLButtonElement;
  const expectChrome = (onDark: boolean) => {
    for (const button of [pickerButton, settingsButton]) {
      expect(button.classList.contains('text-secondary')).toBe(!onDark);
      expect(button.classList.contains('text-secondary-on-dark')).toBe(onDark);
      expect(button.classList.contains('hover:bg-quinary')).toBe(!onDark);
      expect(button.classList.contains('hover:bg-[#ffffff1a]')).toBe(onDark);
    }
  };
  expectChrome(false);

  const sheets = (el.shadowRoot as ShadowRoot).adoptedStyleSheets;
  expect(sheets.length).toBeGreaterThan(0);
  const css = sheets.map((sheet) => [...sheet.cssRules].map((rule) => rule.cssText).join('\n')).join('\n');
  expect(css).toContain('.no-lyrics');
  expect(css).toContain('.format-select');
  expect(css).toContain('.source-switch-btn');
  expect(css).toContain('var(--lyplus-text-secondary)');
  expect(css).toContain('var(--lyplus-text-primary)');

  state.canvas = 'https://example.test/canvas.mp4';
  await act(async () => {
    root!.render(<LyricsPanel />);
  });
  const video = document.querySelector('video')!;
  expect(video).toBeTruthy();
  expect(video.style.transitionDuration).toBe('600ms');
  expect(video.hasAttribute('data-ready')).toBe(false);
  expect(ink()).toBe('var(--systemPrimary)');
  expectChrome(false);

  await act(async () => {
    video.dispatchEvent(new Event('canplay'));
  });
  expect(video.hasAttribute('data-ready')).toBe(true);
  expect(ink()).toBe('var(--systemPrimary)');
  expectChrome(false);

  await act(async () => {
    await new Promise((resolve) => setTimeout(resolve, 700));
  });
  expect(ink()).toBe('var(--systemPrimary-onDark)');
  expectChrome(true);

  await act(async () => {
    video.dispatchEvent(new Event('error'));
  });
  expect(video.hasAttribute('data-ready')).toBe(false);
  expect(ink()).toBe('var(--systemPrimary)');
  expectChrome(false);

  await act(async () => {
    video.dispatchEvent(new Event('canplay'));
  });
  state.canvas = null;
  await act(async () => {
    root!.render(<LyricsPanel />);
  });
  expect(ink()).toBe('var(--systemPrimary)');
  await act(async () => {
    await new Promise((resolve) => setTimeout(resolve, 700));
  });
  expect(ink()).toBe('var(--systemPrimary)');
});

it('translates into the language picked, and follows a change of it', async () => {
  state.translateTo = 'es';
  await render();
  const el = document.querySelector('am-lyrics') as unknown as { translationLanguage: string };
  expect(el.translationLanguage).toBe('es');
  state.translateTo = 'de';
  await act(async () => {
    root!.render(<LyricsPanel />);
  });
  expect(el.translationLanguage).toBe('de');
});
