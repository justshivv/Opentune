/**
 * The tray mini player's way to the desktop app (web/desktop/src/preload/popup.ts): the
 * player's state from the main window, and its buttons back. This page plays nothing itself.
 */

export interface PopupHost {
  onState(listener: (state: unknown) => void): () => void;
  onShown(listener: () => void): () => void;
  command(command: unknown): void;
  close(): void;
  openApp(): void;
  quit(): void;
  setPinned(on: boolean): void;
  onPrefs(listener: (prefs: unknown) => void): () => void;
  prefs(): Promise<unknown>;
  platform: string;
}

/** The host, or a stand-in that does nothing (the page opened outside the app). */
export const popupHost: PopupHost =
  ((globalThis as { neptunePopup?: PopupHost }).neptunePopup as PopupHost | undefined) ?? {
    onState: () => () => {},
    onShown: () => () => {},
    command: () => {},
    close: () => {},
    openApp: () => {},
    quit: () => {},
    setPinned: () => {},
    onPrefs: () => () => {},
    prefs: async () => null,
    platform: 'web',
  };
