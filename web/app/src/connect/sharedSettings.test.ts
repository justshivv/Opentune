// @vitest-environment happy-dom
import { describe, expect, it } from 'vitest';
import { DEFAULT_APPEARANCE } from '@/state/appearance';
import type { LyricsSourceId } from '@/lyrics/sources';
import { accentOf, fromPhone, isEmpty, listOf, withSources, type WebSettings } from './sharedSettings';

/** A phone's SettingsState as AppSettings.json writes it (encodeDefaults), cut to what matters here plus some it ignores. */
const phone = {
  theme: {
    mode: 'DARK', dynamicColor: false, seedColor: -16742021 /* 0xFF00897B, teal */, paletteStyle: 'TonalSpot', pureBlack: false,
    colorFromArtwork: false, playerBackground: 'GRADIENT', font: 'SYSTEM', textWeight: 'MEDIUM', customFontId: '', customFontName: '',
  },
  sound: { speed: 1.25, pitch: 1.0, reverb: 'LARGE_HALL', bassBoost: 500, eightD: 'OFF', space: 'OFF' },
  equalizer: { enabled: true },
  playback: {
    sleepWindDown: true, wifiQuality: 'MAX', floatOutput: true, loudnessNormalization: false, volumeLevel: 'LOUD', skipSilenceOff: false,
    autoplayOn: false, crossfadeSeconds: 5, automix: false, bitPerfectUsb: true, bitPerfectOutput: 'USB', qobuzRelayUrl: 'https://relay.example',
  },
  ui: { playerStyle: 'LYRICS_FIRST', reduceAnimation: true, liteMode: false, lyricsAnimation: 'KARAOKE', keepLyricsAwake: true },
  library: {},
  lyrics: {
    sources: [
      { source: 'LRCLIB', enabled: true },
      { source: 'NETEASE', enabled: true },
      { source: 'LRC_RED', enabled: false },
      { source: 'PAXSENIX' },
      { source: 'LRCLIB', enabled: false },
    ],
    preferWordSynced: true, offsets: { abc: 200 }, romanize: true, translateTo: '', chosen: {}, onWidgets: false, floating: false,
  },
};

const web = (): WebSettings => ({
  appearance: { ...DEFAULT_APPEARANCE },
  player: { autoplay: true, crossfadeSec: 0, normalize: true },
  lyrics: { order: ['lrc-red', 'bini', 'paxsenix', 'lrclib', 'genius'], disabled: [], preferSyllables: false },
});

describe('settings from the phone', () => {
  it('takes what the web has, and nothing device-bound', () => {
    const s = fromPhone(phone);
    expect(s.appearance).toEqual({
      mode: 'dark', pureBlack: false, accent: '#00897b', artworkColors: false, playerBackground: 'gradient', playerStyle: 'lyrics-first', motion: false,
    });
    expect(s.player).toEqual({ autoplay: false, crossfadeSec: 6, normalize: false });
    expect(s.lyrics).toEqual({
      preferSyllables: true,
      sources: [{ id: 'lrclib', enabled: true }, { id: 'lrc-red', enabled: false }, { id: 'paxsenix', enabled: true }],
    });
    expect(isEmpty(s)).toBe(false);
    expect(JSON.stringify(s)).not.toMatch(/volume|bitPerfect|relay|bass|speed/i);
  });

  it('says only what would change here', () => {
    const now = web();
    now.appearance = { ...now.appearance, mode: 'dark', pureBlack: false };
    now.player.normalize = false;
    const s = fromPhone(phone, now);
    expect(s.labels).toEqual(['accent color', 'colors from artwork', 'player background', 'player style', 'animations', 'AutoPlay', 'crossfade', 'lyrics']);
    // Everything mapped is still there to apply.
    expect(s.appearance.mode).toBe('dark');
    expect(listOf(s.labels)).toBe('Accent color, colors from artwork, player background and 5 more');
  });

  it('reads garbage as nothing sent', () => {
    for (const junk of [null, undefined, 'settings', 42, [], [{ theme: { mode: 'DARK' } }], { theme: 'DARK', playback: [], ui: null, lyrics: 7 }]) {
      const s = fromPhone(junk);
      expect(isEmpty(s)).toBe(true);
      expect(s.labels).toEqual([]);
    }
    const wrong = fromPhone({
      theme: { mode: 'constructor', pureBlack: 'yes', seedColor: '#e53935', colorFromArtwork: 1, playerBackground: '__proto__' },
      playback: { autoplayOn: 'false', crossfadeSeconds: '6', loudnessNormalization: null, autoplay: false },
      ui: { playerStyle: 'APPLE_MUSIC', reduceAnimation: 0 },
      lyrics: { sources: [{ source: 'NETEASE' }, 'LRCLIB', null, { source: 'toString' }], preferWordSynced: 'true' },
    });
    expect(isEmpty(wrong)).toBe(true);
  });

  it('takes a partial document as it is, the rest left alone', () => {
    const s = fromPhone({ theme: { mode: 'LIGHT' }, playback: { crossfadeSeconds: 0 } }, web());
    expect(s).toEqual({ appearance: { mode: 'light' }, player: { crossfadeSec: 0 }, lyrics: {}, labels: ['theme'] });
  });

  it('skips an accent the web does not offer, and the seed under wallpaper colors', () => {
    expect(fromPhone({ theme: { seedColor: -15584170 /* 0xFF123456 */ } }).appearance).toEqual({});
    expect(fromPhone({ theme: { seedColor: -1754827, dynamicColor: true } }).appearance).toEqual({});
    expect(accentOf(-1754827)).toBe('#e53935');
    expect(accentOf(0xffe53935)).toBe('#e53935');
    expect(accentOf(1.5)).toBeUndefined();
    expect(accentOf(2 ** 40)).toBeUndefined();
  });

  it('rounds the crossfade to a length offered here, and leaves it to Automix', () => {
    const fade = (seconds: unknown, automix = false) => fromPhone({ playback: { crossfadeSeconds: seconds, automix } }).player.crossfadeSec;
    expect([0, 1, 4, 5, 8, 11, 12, 40, -3].map((s) => fade(s))).toEqual([0, 3, 3, 6, 9, 12, 12, 12, 0]);
    expect(fade(6, true)).toBeUndefined();
  });

  it("puts the phone's lyric sources in the places they hold here", () => {
    const order: LyricsSourceId[] = ['lrc-red', 'bini', 'paxsenix', 'lrclib', 'genius'];
    const merged = withSources(order, ['genius', 'lrc-red'], [{ id: 'lrclib', enabled: true }, { id: 'lrc-red', enabled: false }, { id: 'paxsenix', enabled: true }]);
    expect(merged.order).toEqual(['lrclib', 'bini', 'lrc-red', 'paxsenix', 'genius']);
    expect(merged.disabled.sort()).toEqual(['genius', 'lrc-red']);
    // The same order and switches: nothing to say.
    const now = web();
    now.lyrics = { order: merged.order, disabled: merged.disabled, preferSyllables: true };
    expect(fromPhone({ lyrics: phone.lyrics }, now).labels).toEqual([]);
  });

  it('lists what changes in a sentence', () => {
    expect(listOf(['theme'])).toBe('Theme');
    expect(listOf(['theme', 'accent color', 'crossfade', 'lyrics'])).toBe('Theme, accent color, crossfade and lyrics');
  });
});
