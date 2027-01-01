// @vitest-environment happy-dom
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import '@uimaxbai/am-lyrics/am-lyrics.js';
import { useLyricsSettings } from './settings';

/** The patched am-lyrics itself (see patches/), with Google's endpoint stood in for. */
type Lyrics = HTMLElement & {
  ttml: string;
  noBlur: boolean;
  translationLanguage: string;
  lyrics?: { translation?: string }[];
  toggleTranslation(): Promise<void>;
};

const ttml = (line: string, supplied?: string) =>
  '<tt xmlns="http://www.w3.org/ns/ttml" xmlns:itunes="http://music.apple.com/lyric-ttml-internal"><head><metadata><iTunesMetadata>' +
  (supplied ? `<translations><translation><text for="L1">${supplied}</text></translation></translations>` : '') +
  `</iTunesMetadata></metadata></head><body><div><p begin="1.0" end="2.0" itunes:key="L1">${line}</p></div></body></tt>`;

let answers: { to: string; line: string; give: () => void }[];
let el: Lyrics;
const shown = () => el.lyrics?.[0]?.translation;

beforeEach(async () => {
  answers = [];
  vi.stubGlobal('fetch', (url: string) => {
    const asked = new URL(url).searchParams;
    const to = asked.get('tl')!;
    const line = asked.get('q')!;
    return new Promise((resolve) =>
      answers.push({ to, line, give: () => resolve({ ok: true, json: async () => [[[`${to}: ${line}`]]] }) }),
    );
  });
  el = document.createElement('am-lyrics') as Lyrics;
  el.noBlur = true; // happy-dom rejects the blur's cancelled animations
  el.ttml = ttml('Hallo');
  document.body.append(el);
  await vi.waitFor(() => expect(el.lyrics).toHaveLength(1));
});
afterEach(() => {
  el.remove();
  vi.unstubAllGlobals();
  localStorage.clear();
});

async function answer(to: string, line: string) {
  await vi.waitFor(() => expect(answers.some((a) => a.to === to && a.line === line)).toBe(true));
  answers.find((a) => a.to === to && a.line === line)!.give();
}

it('translates again when the language changes while translations are shown', async () => {
  el.translationLanguage = 'es';
  void el.toggleTranslation();
  await answer('es', 'Hallo');
  await vi.waitFor(() => expect(shown()).toBe('es: Hallo'));
  el.translationLanguage = 'fr';
  await answer('fr', 'Hallo');
  await vi.waitFor(() => expect(shown()).toBe('fr: Hallo'));
});

it("keeps a slow answer off the next song's lyrics", async () => {
  void el.toggleTranslation();
  await vi.waitFor(() => expect(answers).toHaveLength(1));
  el.ttml = ttml('Tschau');
  await vi.waitFor(() => expect(answers).toHaveLength(2));
  await answer('en', 'Hallo');
  await new Promise((resolve) => setTimeout(resolve, 20));
  expect(shown()).toBeUndefined();
  await answer('en', 'Tschau');
  await vi.waitFor(() => expect(shown()).toBe('en: Tschau'));
});

it('keeps the lyrics and the button up while the answer is on its way', async () => {
  const button = () => el.shadowRoot!.querySelector('[aria-label="Toggle translation"]');
  await vi.waitFor(() => expect(button()).toBeTruthy());
  void el.toggleTranslation();
  await vi.waitFor(() => expect(answers).toHaveLength(1));
  await new Promise((resolve) => setTimeout(resolve, 20));
  expect(button()).toBeTruthy();
  // As when another provider is picked.
  el.ttml = ttml('Tschau');
  await vi.waitFor(() => expect(answers).toHaveLength(2));
  await new Promise((resolve) => setTimeout(resolve, 20));
  expect(button()).toBeTruthy();
  expect(el.shadowRoot!.textContent).toContain('Tschau');
});

it('uses a translation that came with the lyrics for English only', async () => {
  el.ttml = ttml('Servus', 'Hi there');
  await vi.waitFor(() => expect(shown()).toBe('Hi there'));
  await el.toggleTranslation();
  expect(answers).toHaveLength(0);
  el.translationLanguage = 'es';
  await answer('es', 'Servus');
  await vi.waitFor(() => expect(shown()).toBe('es: Servus'));
  el.translationLanguage = 'en';
  await vi.waitFor(() => expect(shown()).toBe('Hi there'));
});

it('remembers the language', () => {
  useLyricsSettings.getState().setTranslateTo('es');
  expect(JSON.parse(localStorage.getItem('opentune:lyrics')!)).toMatchObject({ translateTo: 'es' });
});
