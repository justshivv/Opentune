import { ACCENTS, PLAYER_STYLES, type Appearance } from '@/state/appearance';
import { CROSSFADE_CHOICES } from '@/state/player';
import type { LyricsSourceId } from '@/lyrics/sources';

/**
 * The phone's settings, as "Send my settings" sends them over Connect,
 * turned into the web player's: Android's SettingsState (AppSettings.kt, its
 * Kotlin property names, enums by name) read field by field. Only what means
 * the same here is taken; what belongs to the device (volume, outputs, bit
 * perfect, the equalizer, caches, downloads, the account) is left alone.
 * Nothing in it is trusted: a field of the wrong type, or a value the web
 * doesn't have, counts as not sent.
 */

type AppearancePart = Partial<Pick<Appearance, 'mode' | 'pureBlack' | 'accent' | 'artworkColors' | 'playerBackground' | 'playerStyle' | 'motion'>>;
interface PlayerPart {
  autoplay?: boolean;
  crossfadeSec?: number;
  normalize?: boolean;
}
export interface SharedSource {
  id: LyricsSourceId;
  enabled: boolean;
}
interface LyricsPart {
  preferSyllables?: boolean;
  /** The sources both have, in the phone's order, on or off there. */
  sources?: SharedSource[];
}

export interface PhoneSettings {
  appearance: AppearancePart;
  player: PlayerPart;
  lyrics: LyricsPart;
  /** What will change, for the prompt ("theme", "crossfade"); every field taken when no current settings were given. */
  labels: string[];
}

/** The web's settings now, to say what would change. */
export interface WebSettings {
  appearance: Appearance;
  player: Required<PlayerPart>;
  lyrics: { order: readonly LyricsSourceId[]; disabled: readonly LyricsSourceId[]; preferSyllables: boolean };
}

const MODES = { SYSTEM: 'system', LIGHT: 'light', DARK: 'dark' } as const;
const BACKGROUNDS = { MESH: 'mesh', GRADIENT: 'gradient', ECHO_GLOW: 'echo' } as const;
/** LyricsSource.kt's names for the providers both have. */
const SOURCES: Record<string, LyricsSourceId> = {
  LRC_RED: 'lrc-red',
  PAXSENIX: 'paxsenix',
  LRCLIB: 'lrclib',
  LYRICSPLUS: 'lyrics-plus',
  BETTERLYRICS: 'better-lyrics',
  BETTERLYRICS_PORTATO: 'better-lyrics-portato',
  UNISON: 'unison',
  KUGOU: 'kugou',
  YOUTUBE_CAPTIONS: 'youtube-captions',
  YOUTUBE_MUSIC: 'youtube-music',
};

const record = (v: unknown): Record<string, unknown> | null => (v && typeof v === 'object' && !Array.isArray(v) ? (v as Record<string, unknown>) : null);
const bool = (v: unknown): boolean | undefined => (typeof v === 'boolean' ? v : undefined);
const pick = <T extends string>(table: Record<string, T>, v: unknown): T | undefined =>
  typeof v === 'string' && Object.hasOwn(table, v) ? table[v] : undefined;

/** An ARGB Int (Compose's Color.toArgb, signed) as one of the web's accents, if it is one. */
export function accentOf(argb: unknown): string | undefined {
  if (typeof argb !== 'number' || !Number.isInteger(argb) || argb < -0x8000_0000 || argb > 0xffff_ffff) return undefined;
  const hex = `#${((argb >>> 0) & 0xff_ffff).toString(16).padStart(6, '0')}`;
  return ACCENTS.find(([, color]) => color === hex)?.[1];
}

/** The phone's crossfade (0 to 12 s, any second) as the nearest length offered here; 0 stays off. */
function crossfadeOf(seconds: unknown): number | undefined {
  if (typeof seconds !== 'number' || !Number.isFinite(seconds)) return undefined;
  if (seconds <= 0) return 0;
  const on = CROSSFADE_CHOICES.filter((c) => c > 0);
  return on.reduce((best, c) => (Math.abs(c - seconds) < Math.abs(best - seconds) ? c : best), on[0]!);
}

function sourcesOf(list: unknown): SharedSource[] | undefined {
  if (!Array.isArray(list)) return undefined;
  const out: SharedSource[] = [];
  for (const item of list.slice(0, 50)) {
    const entry = record(item);
    const id = pick(SOURCES, entry?.source);
    if (!id || out.some((s) => s.id === id)) continue;
    // A missing [enabled] is the Kotlin default, on.
    out.push({ id, enabled: bool(entry!.enabled) ?? true });
  }
  return out.length ? out : undefined;
}

/**
 * [order] and [disabled] with the phone's [sources] in them: those take the
 * places the shared sources hold here, in the phone's order, and are on or
 * off as there. Sources only the web has stay where they are, as they are.
 */
export function withSources(order: readonly LyricsSourceId[], disabled: readonly LyricsSourceId[], sources: readonly SharedSource[]) {
  const ids = sources.map((s) => s.id);
  let next = 0;
  const placed = order.map((id) => (ids.includes(id) ? ids[next++]! : id));
  return {
    order: [...placed, ...ids.slice(next).filter((id) => !placed.includes(id))],
    disabled: [...disabled.filter((id) => !ids.includes(id)), ...sources.filter((s) => !s.enabled).map((s) => s.id)],
  };
}

const sameSet = (a: readonly string[], b: readonly string[]) => a.length === b.length && a.every((x) => b.includes(x));

/** Whether nothing in the phone's settings has a place here. */
export const isEmpty = (s: PhoneSettings) =>
  !Object.keys(s.appearance).length && !Object.keys(s.player).length && !Object.keys(s.lyrics).length;

/**
 * The web's equivalents of the phone's [settings]; with [current], [labels]
 * names only what differs from it.
 */
export function fromPhone(settings: unknown, current?: WebSettings): PhoneSettings {
  const doc = record(settings) ?? {};
  const theme = record(doc.theme) ?? {};
  const ui = record(doc.ui) ?? {};
  const playback = record(doc.playback) ?? {};
  const lyricsDoc = record(doc.lyrics) ?? {};

  const appearance: AppearancePart = {};
  const mode = pick(MODES, theme.mode);
  if (mode) appearance.mode = mode;
  const pureBlack = bool(theme.pureBlack);
  if (pureBlack !== undefined) appearance.pureBlack = pureBlack;
  // With wallpaper colours on, the phone's seed colour isn't what it shows.
  const accent = bool(theme.dynamicColor) === true ? undefined : accentOf(theme.seedColor);
  if (accent) appearance.accent = accent;
  const artworkColors = bool(theme.colorFromArtwork);
  if (artworkColors !== undefined) appearance.artworkColors = artworkColors;
  const background = pick(BACKGROUNDS, theme.playerBackground);
  if (background) appearance.playerBackground = background;
  const style = typeof ui.playerStyle === 'string' ? ui.playerStyle.toLowerCase().replace(/_/g, '-') : '';
  const playerStyle = PLAYER_STYLES.find((s) => s === style);
  if (playerStyle) appearance.playerStyle = playerStyle;
  const reduce = bool(ui.reduceAnimation);
  if (reduce !== undefined) appearance.motion = !reduce;

  const player: PlayerPart = {};
  // Kotlin saves these two under their @SerialName.
  const autoplay = bool(playback.autoplayOn);
  if (autoplay !== undefined) player.autoplay = autoplay;
  // Automix takes over from the crossfade there; the web has no Automix.
  const crossfade = bool(playback.automix) === true ? undefined : crossfadeOf(playback.crossfadeSeconds);
  if (crossfade !== undefined) player.crossfadeSec = crossfade;
  const normalize = bool(playback.loudnessNormalization);
  if (normalize !== undefined) player.normalize = normalize;

  const lyrics: LyricsPart = {};
  const preferSyllables = bool(lyricsDoc.preferWordSynced);
  if (preferSyllables !== undefined) lyrics.preferSyllables = preferSyllables;
  const sources = sourcesOf(lyricsDoc.sources);
  if (sources) lyrics.sources = sources;

  const changed = <T>(value: T | undefined, now: T | undefined) => value !== undefined && (!current || value !== now);
  const a = current?.appearance;
  const p = current?.player;
  const l = current?.lyrics;
  const merged = sources && l ? withSources(l.order, l.disabled, sources) : null;
  const lyricsChanged =
    changed(lyrics.preferSyllables, l?.preferSyllables) ||
    (!!sources && (!l || merged!.order.join() !== l.order.join() || !sameSet(merged!.disabled, l.disabled)));
  const labels = [
    changed(appearance.mode, a?.mode) && 'theme',
    changed(appearance.pureBlack, a?.pureBlack) && 'pure black',
    changed(appearance.accent, a?.accent) && 'accent color',
    changed(appearance.artworkColors, a?.artworkColors) && 'colors from artwork',
    changed(appearance.playerBackground, a?.playerBackground) && 'player background',
    changed(appearance.playerStyle, a?.playerStyle) && 'player style',
    changed(appearance.motion, a?.motion) && 'animations',
    changed(player.autoplay, p?.autoplay) && 'AutoPlay',
    changed(player.crossfadeSec, p?.crossfadeSec) && 'crossfade',
    changed(player.normalize, p?.normalize) && 'loudness normalization',
    lyricsChanged && 'lyrics',
  ].filter((x): x is string => !!x);

  return { appearance, player, lyrics, labels };
}

/** "Theme, accent color and crossfade", at most four named. */
export function listOf(labels: readonly string[]): string {
  const shown = labels.length > 4 ? [...labels.slice(0, 3), `${labels.length - 3} more`] : [...labels];
  const text = shown.length > 1 ? `${shown.slice(0, -1).join(', ')} and ${shown.at(-1)}` : (shown[0] ?? '');
  return text.charAt(0).toUpperCase() + text.slice(1);
}
