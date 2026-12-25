import { contextBridge, ipcRenderer, type IpcRendererEvent } from 'electron';

/**
 * The tray mini player's only way to the main process (src/main/trayPopup.ts): the player's
 * state as the main window sends it, and its buttons back. Nothing of Node or Electron is
 * exposed. The page finds it as `window.neptunePopup` (web/app/src/desktop/popup).
 */

function listen(channel: string, listener: (value: unknown) => void): () => void {
  const handler = (_event: IpcRendererEvent, value: unknown) => listener(value);
  ipcRenderer.on(channel, handler);
  return () => {
    ipcRenderer.removeListener(channel, handler);
  };
}

contextBridge.exposeInMainWorld('neptunePopup', {
  /** The player's state, sent by the main window while the popup is open. */
  onState: (listener: (state: unknown) => void) => listen('popup:state', listener),
  /** The popup has just come on screen. */
  onShown: (listener: () => void) => listen('popup:shown', () => listener()),
  /** A button pressed in the popup, for the main window's player. */
  command: (command: unknown) => ipcRenderer.send('popup:command', command),
  close: () => ipcRenderer.send('popup:close'),
  openApp: () => ipcRenderer.send('popup:openApp'),
  quit: () => ipcRenderer.send('popup:quit'),
  /** Kept open when it loses the focus. */
  setPinned: (on: boolean) => ipcRenderer.send('popup:pin', on === true),
  onPrefs: (listener: (prefs: unknown) => void) => listen('tray:prefs', listener),
  prefs: () => ipcRenderer.invoke('tray:prefs'),
  platform: process.platform,
});
