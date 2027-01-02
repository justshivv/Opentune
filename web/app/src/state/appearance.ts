import { create } from 'zustand';

export const ACCENTS = [
  ['Coral', '#ff6b57'], ['Red', '#e53935'], ['Amber', '#ff6f00'], ['Yellow', '#fdd835'], ['Green', '#43a047'],
  ['Teal', '#00897b'], ['Sky', '#039be5'], ['Indigo', '#3949ab'], ['Purple', '#8e24aa'],
  ['Pink', '#d81b60'], ['Brown', '#6d4c41'],
] as const;
export const PLAYER_STYLES = ['classic', 'vinyl', 'lyrics-first', 'minimal', 'cassette', 'halo', 'polaroid'] as const;
export interface Appearance {
  mode: 'system' | 'light' | 'dark';
  accent: string;
  pureBlack: boolean;
  artworkColors: boolean;
  playerBackground: 'mesh' | 'gradient' | 'echo';
  playerStyle: typeof PLAYER_STYLES[number];
  motion: boolean;
  /** The floating pills bend what's behind them (Chromium only; frosted elsewhere). */
  liquidGlass: boolean;
  /** A soft glow of the accent colour behind the top of Home, in dark mode. */
  homeGlow: boolean;
  /** Artist, album and playlist pages: the artwork's own colour, or always a dark or light shade of it. */
  pageTone: 'auto' | 'dark' | 'light';
  /** The desktop app's window buttons where the page draws them: a Mac's lights at the left, or Windows' at the right. */
  windowButtons: 'left' | 'right';
}
export const DEFAULT_APPEARANCE: Appearance = {
  mode: 'system', accent: '#ff6b57', pureBlack: true, artworkColors: true,
  playerBackground: 'mesh', playerStyle: 'classic', motion: true, liquidGlass: true, homeGlow: false, pageTone: 'auto',
  windowButtons: 'left',
};
export function appearanceOf(value: unknown): Appearance {
  const v = (value && typeof value === 'object' ? value : {}) as Partial<Appearance>;
  return {
    mode: ['system', 'light', 'dark'].includes(v.mode ?? '') ? v.mode! : DEFAULT_APPEARANCE.mode,
    accent: ACCENTS.some(([, color]) => color === v.accent) ? v.accent! : DEFAULT_APPEARANCE.accent,
    pureBlack: typeof v.pureBlack === 'boolean' ? v.pureBlack : true,
    artworkColors: typeof v.artworkColors === 'boolean' ? v.artworkColors : true,
    playerBackground: ['mesh', 'gradient', 'echo'].includes(v.playerBackground ?? '') ? v.playerBackground! : 'mesh',
    playerStyle: PLAYER_STYLES.includes(v.playerStyle!) ? v.playerStyle! : 'classic',
    motion: typeof v.motion === 'boolean' ? v.motion : true,
    liquidGlass: typeof v.liquidGlass === 'boolean' ? v.liquidGlass : true,
    homeGlow: typeof v.homeGlow === 'boolean' ? v.homeGlow : false,
    pageTone: ['auto', 'dark', 'light'].includes(v.pageTone ?? '') ? v.pageTone! : 'auto',
    windowButtons: v.windowButtons === 'right' ? 'right' : 'left',
  };
}
const KEY = 'opentune:appearance';
function read(): Appearance {
  try { return appearanceOf(JSON.parse(localStorage.getItem(KEY) ?? '{}')); } catch { return { ...DEFAULT_APPEARANCE }; }
}
export const useAppearance = create<Appearance & { update: (change: Partial<Appearance>) => void }>((set, get) => ({
  ...read(),
  update(change) {
    const next = appearanceOf({ ...get(), ...change });
    try { localStorage.setItem(KEY, JSON.stringify(next)); } catch { /* Still applies for this session. */ }
    set(next);
  },
}));
