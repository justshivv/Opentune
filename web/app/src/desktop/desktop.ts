import { nativeBridgeHost } from '@opentune/shared/bridge';

/**
 * The NepTune desktop app (web/desktop) runs this player in its own window, with the
 * main process in the extension's place. What the page sees of it beyond the bridge:
 * the tray's play/next/previous and the system it runs on.
 */

interface DesktopHost {
  onCommand(listener: (command: unknown) => void): () => void;
  platform: string;
  windowControl?: (action: WindowAction) => void;
  onWindowState?: (listener: (state: unknown) => void) => () => void;
  onLocalApiRequest?: (listener: (request: unknown) => void) => () => void;
  respondLocalApi?: (response: unknown) => void;
  /** The tray's mini player; absent in an app too old to have one (see trayPopup.ts). */
  trayPopup?: TrayPopupHost;
}

/** What the desktop app's preload hands the page for the tray's mini player. */
export interface TrayPopupHost {
  prefs(): Promise<unknown>;
  onPrefs(listener: (prefs: unknown) => void): () => void;
  setEnabled(on: boolean): void;
  onOpen(listener: (open: unknown) => void): () => void;
  sendState(state: unknown): void;
  onCommand(listener: (command: unknown) => void): () => void;
}

/** The tray mini player's side of the desktop app, or null in a browser or an older app. */
export function trayPopupHost(): TrayPopupHost | null {
  const found = host()?.trayPopup;
  return found && typeof found.sendState === 'function' ? found : null;
}

export type WindowAction = 'close' | 'minimize' | 'zoom';
export interface WindowState {
  focused: boolean;
  maximized: boolean;
  fullScreen: boolean;
}

function host(): DesktopHost | null {
  const found = nativeBridgeHost() as unknown as Partial<DesktopHost> | null;
  return found && typeof found.onCommand === 'function' ? (found as DesktopHost) : null;
}

/** Whether this page runs inside the desktop app. Fixed for the page's life. */
export const isDesktop: boolean = nativeBridgeHost() !== null;

/**
 * The desktop app's window has no system title bar; the page runs to the top edge. 'mac':
 * macOS draws its own close, minimise and zoom lights in the page's top strip. 'drawn':
 * Windows and Linux, where the page draws them. Null in a browser, or in an app too old to
 * hand the page its window buttons.
 */
export const titleBar: 'mac' | 'drawn' | null = (() => {
  const found = host();
  if (!found || typeof found.windowControl !== 'function') return null;
  return found.platform === 'darwin' ? 'mac' : 'drawn';
})();

/** Closes, minimises or zooms the desktop app's window; a no-op elsewhere. */
export function windowControl(action: WindowAction): void {
  host()?.windowControl?.(action);
}

/** The window's state as the desktop app reports it; never called in a browser. */
export function onWindowState(listener: (state: WindowState) => void): () => void {
  const found = host();
  if (!found?.onWindowState) return () => {};
  return found.onWindowState((state) => {
    if (state && typeof state === 'object') {
      const s = state as Partial<WindowState>;
      listener({ focused: s.focused !== false, maximized: s.maximized === true, fullScreen: s.fullScreen === true });
    }
  });
}

export type DesktopCommand = 'play-pause' | 'next' | 'previous';
const COMMANDS: readonly string[] = ['play-pause', 'next', 'previous'];

/** The tray menu's commands; a no-op outside the desktop app. */
export function onDesktopCommand(listener: (command: DesktopCommand) => void): () => void {
  const found = host();
  if (!found) return () => {};
  return found.onCommand((command) => {
    if (typeof command === 'string' && COMMANDS.includes(command)) listener(command as DesktopCommand);
  });
}

/** Opt-in Local API requests from the desktop app's main process; a no-op outside the desktop app. */
export function onLocalApiRequest(listener: (request: { id: string; op: Record<string, unknown> }) => void): () => void {
  const found = host();
  if (!found?.onLocalApiRequest) return () => {};
  return found.onLocalApiRequest((raw) => {
    if (raw && typeof raw === 'object') {
      const r = raw as { id?: unknown; op?: unknown };
      if (typeof r.id === 'string' && r.op && typeof r.op === 'object') {
        listener({ id: r.id, op: r.op as Record<string, unknown> });
      }
    }
  });
}

export function respondLocalApi(id: string, status: number, body: Record<string, unknown>): void {
  host()?.respondLocalApi?.({ id, status, body });
}
