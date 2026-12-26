/**
 * Where the tray's mini player opens: beside the taskbar, over the tray icon, inside the
 * screen's work area, whichever side of the screen the taskbar is on. Kept free of Electron so
 * it can be tested in plain Node (trayPopupLayout.test.ts).
 */

export interface Rect {
  x: number;
  y: number;
  width: number;
  height: number;
}

/** The card's size. */
export const POPUP_WIDTH = 360;
export const POPUP_HEIGHT = 540;
/** Clear space around the card inside the window, for its shadow. */
export const POPUP_MARGIN = 14;
/** Between the card and the taskbar or the screen's edge. */
export const POPUP_GAP = 10;

export type Edge = 'top' | 'bottom' | 'left' | 'right';

/** The side the taskbar is on: the one where the work area falls shortest of the screen; the bottom when it hides. */
export function taskbarEdge(screen: Rect, work: Rect): Edge {
  const insets: [Edge, number][] = [
    ['bottom', screen.y + screen.height - (work.y + work.height)],
    ['top', work.y - screen.y],
    ['left', work.x - screen.x],
    ['right', screen.x + screen.width - (work.x + work.width)],
  ];
  const [edge, size] = insets.reduce((a, b) => (b[1] > a[1] ? b : a));
  return size > 0 ? edge : 'bottom';
}

/**
 * The popup window's bounds (the card and its margin) on the screen [screen] whose work area is
 * [work]: against the taskbar's side, centred on the tray icon [tray] where it's known, otherwise
 * in the corner the tray sits in (the far end of the taskbar), and never past the work area.
 */
export function placePopup(screen: Rect, work: Rect, tray: Rect | null): Rect {
  const width = POPUP_WIDTH + 2 * POPUP_MARGIN;
  const height = POPUP_HEIGHT + 2 * POPUP_MARGIN;
  // The card's edge sits POPUP_GAP inside the work area; the window reaches past it by its margin.
  const reach = POPUP_GAP - POPUP_MARGIN;
  const minX = work.x + reach;
  const maxX = work.x + work.width - width - reach;
  const minY = work.y + reach;
  const maxY = work.y + work.height - height - reach;
  const clamp = (v: number, lo: number, hi: number) => Math.round(Math.min(Math.max(v, lo), Math.max(lo, hi)));
  const edge = taskbarEdge(screen, work);
  const trayX = tray ? tray.x + tray.width / 2 : null;
  const trayY = tray ? tray.y + tray.height / 2 : null;
  switch (edge) {
    case 'top':
      return { x: clamp(trayX !== null ? trayX - width / 2 : maxX, minX, maxX), y: minY, width, height };
    case 'left':
      return { x: minX, y: clamp(trayY !== null ? trayY - height / 2 : maxY, minY, maxY), width, height };
    case 'right':
      return { x: maxX, y: clamp(trayY !== null ? trayY - height / 2 : maxY, minY, maxY), width, height };
    default:
      return { x: clamp(trayX !== null ? trayX - width / 2 : maxX, minX, maxX), y: maxY, width, height };
  }
}
