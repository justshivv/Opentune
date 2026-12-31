import { contextBridge, ipcRenderer, type IpcRendererEvent } from 'electron';

/**
 * The page's only way to the main process: the bridge's envelopes in, its answers and
 * pushes out, and the tray's play/next/previous. Nothing of Node or Electron is exposed.
 * The page finds it as `window.neptuneDesktop` (web/shared/src/bridge/client.ts, nativeBridge).
 */

/** One IPC listener per channel, fanned out to the page's subscribers (the player subscribes from many places). */
const channels = new Map<string, Set<(value: unknown) => void>>();

function listen(channel: string, listener: (value: unknown) => void): () => void {
  let set = channels.get(channel);
  if (!set) {
    const listeners = new Set<(value: unknown) => void>();
    set = listeners;
    channels.set(channel, listeners);
    ipcRenderer.on(channel, (_event: IpcRendererEvent, value: unknown) => {
      for (const l of [...listeners]) l(value);
    });
  }
  set.add(listener);
  return () => {
    set.delete(listener);
  };
}

contextBridge.exposeInMainWorld('neptuneDesktop', {
  request: (request: unknown) => ipcRenderer.invoke('bridge:request', request),
  subscribe: (listener: (event: unknown) => void) => listen('bridge:event', listener),
  /** The tray's commands: 'play-pause', 'next', 'previous'. */
  onCommand: (listener: (command: unknown) => void) => listen('desktop:command', listener),
  platform: process.platform,
  /** The title bar's buttons: 'close' (to the tray while it can play), 'minimize' or 'zoom'. */
  windowControl: (action: 'close' | 'minimize' | 'zoom') => ipcRenderer.send('window:control', action),
  /** Whether the window is the front one, fills the screen, or is full screen. */
  onWindowState: (listener: (state: unknown) => void) => listen('window:state', listener),
  /** Opt-in Local API requests forwarded from the main process to the player. */
  onLocalApiRequest: (listener: (request: unknown) => void) => listen('local-api:request', listener),
  respondLocalApi: (response: unknown) => ipcRenderer.send('local-api:response', response),
  /** The tray's mini player (src/main/trayPopup.ts): its setting, and the player's state for it while it's open. */
  trayPopup: {
    prefs: () => ipcRenderer.invoke('tray:prefs'),
    onPrefs: (listener: (prefs: unknown) => void) => listen('tray:prefs', listener),
    setEnabled: (on: boolean) => ipcRenderer.send('tray:setPopup', on === true),
    /** Whether the mini player is open, so the page sends its state only then. */
    onOpen: (listener: (open: unknown) => void) => listen('popup:open', listener),
    sendState: (state: unknown) => ipcRenderer.send('popup:state', state),
    /** The mini player's buttons. */
    onCommand: (listener: (command: unknown) => void) => listen('popup:command', listener),
  },
});
