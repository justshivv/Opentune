import { randomUUID } from 'node:crypto';
import { spawn } from 'node:child_process';
import { chmod, copyFile, rename, rm } from 'node:fs/promises';
import { release, type as osType } from 'node:os';
import { dirname, join } from 'node:path';
import {
  app,
  BrowserWindow,
  clipboard,
  dialog,
  ipcMain,
  Menu,
  nativeImage,
  protocol,
  screen,
  session as sessions,
  shell,
  Tray,
  type IpcMainInvokeEvent,
  type Session,
} from 'electron';
import { isBridgeRequest, errorResponse, type BridgeEvent } from '@opentune/shared/bridge';
import { DesktopBridge } from './bridge.ts';
import { DiscordPresence } from './discord.ts';
import { NO_GRANTS, type GrantState } from './grants.ts';
import { iconPath } from './icons.ts';
import { installNetRules } from './netRules.ts';
import { APP_ORIGIN, SCHEME, serve } from './serve.ts';
import { buildKeys, LastFm, NO_LASTFM, type LastFmFile } from './lastfm.ts';
import { LocalApiService, NO_LOCAL_API, type LocalApiConfig, type LocalApiDispatchResult, type LocalApiOp } from './localApi.ts';
import { chromeAgent, trustSystemCertificates, useSystemProxy } from './proxy.ts';
import { SpotifySession } from './spotify.ts';
import { JsonStore } from './store.ts';
import { linuxPasswordStore } from './keyring.ts';
import { TdlTelegramClient } from '@opentune/shared/telegram/client';
import { tdlibHost, tdlibProblem } from './telegram/native.ts';
import { STREAM_SCHEME } from './telegram/stream.ts';
import { Telegram } from './telegram/telegram.ts';
import { trayReachable, trayWatched } from './trayHost.ts';
import { TrayPopup } from './trayPopup.ts';
import { builtInKey, Updater, type InstallKind } from './updates.ts';
import { Vault } from './vault.ts';
import { YouTubeSession } from './youtube.ts';

/**
 * NepTune for Windows, macOS and Linux, on Electron: the web player (web/app) in a window of
 * its own, with what the browser extension does for it done here in the main process
 * (bridge.ts). The page runs sandboxed and isolated, with no Node; it reaches this process
 * only through the preload's bridge, and only from the app's own origin.
 */

protocol.registerSchemesAsPrivileged([
  { scheme: SCHEME, privileges: { standard: true, secure: true, supportFetchAPI: true, corsEnabled: true, stream: true, codeCache: true } },
  // Telegram songs and covers (telegram/stream.ts): streamed, so seeking sends Range requests.
  { scheme: STREAM_SCHEME, privileges: { standard: true, secure: true, supportFetchAPI: true, corsEnabled: true, stream: true } },
]);

app.setName('NepTune');

// Before the app is ready, or Chromium has already chosen (see keyring.ts).
if (process.platform === 'linux') {
  const store = linuxPasswordStore(process.env, process.argv);
  if (store) app.commandLine.appendSwitch('password-store', store);
}

// Hidden in the tray, the page stops drawing, which it once went on doing under a game. Its timers
// would drop to one a minute there once the music is paused, and Connect's other devices would
// take this one for gone: this keeps them at one a second.
app.commandLine.appendSwitch('disable-features', 'IntensiveWakeUpThrottling');

const RENDERER = join(__dirname, '..', 'renderer');
const PRELOAD = join(__dirname, '..', 'preload', 'index.cjs');
const POPUP_PRELOAD = join(__dirname, '..', 'preload-popup', 'index.cjs');

/** The tray's mini player, off unless turned on in Settings; pinned keeps it open when it loses the focus. */
interface TrayPrefs {
  popup: boolean;
  pinned: boolean;
}
const ICON = iconPath(__dirname, 'window');

if (!app.requestSingleInstanceLock()) {
  app.quit();
} else {
  let window: BrowserWindow | null = null;
  let tray: Tray | null = null;
  let popup: TrayPopup | null = null;
  let trayPrefs: JsonStore<TrayPrefs> | null = null;
  let quitting = false;

  const showWindow = () => {
    if (!window) return;
    if (window.isMinimized()) window.restore();
    window.show();
    window.focus();
  };

  app.on('second-instance', showWindow);

  /** Only https links leave the app, and they open in the listener's browser. */
  const openOutside = (url: string) => {
    try {
      if (new URL(url).protocol === 'https:') void shell.openExternal(url);
    } catch {
      /* not a URL */
    }
  };

  const isAppUrl = (url: string) => url === APP_ORIGIN || url.startsWith(`${APP_ORIGIN}/`);

  function lockDown(session: Session): void {
    // What the page may ask the system for: full screen, writing to the clipboard and
    // notifications. Camera, microphone, location and the rest are refused.
    const allowed = new Set(['fullscreen', 'clipboard-sanitized-write', 'notifications', 'media-key-system-access']);
    session.setPermissionRequestHandler((contents, permission, callback, details) => {
      callback(allowed.has(permission) && isAppUrl(details.requestingUrl ?? contents.getURL()));
    });
    session.setPermissionCheckHandler((_contents, permission, origin) => allowed.has(permission) && isAppUrl(origin));
    session.on('will-download', (event) => event.preventDefault());
  }

  async function start(): Promise<void> {
    const data = app.getPath('userData');
    const session = sessions.fromPartition('persist:neptune');
    session.protocol.handle(SCHEME, (request) => serve(RENDERER, request));
    installNetRules(session);
    lockDown(session);
    trustSystemCertificates();
    // The main process's own requests go the way the system's proxy settings say, as the page's do.
    useSystemProxy((url) => session.resolveProxy(url));

    const vault = await Vault.open(join(data, 'secrets.json'));
    const youtube = new YouTubeSession(vault, join(data, 'youtube.json'));
    const discord = new DiscordPresence(join(data, 'discord.json'));
    const grants = new JsonStore<GrantState>(join(data, 'grants.json'), NO_GRANTS);

    const broadcast = (event: BridgeEvent) => {
      if (window && !window.isDestroyed()) window.webContents.send('bridge:event', event);
    };
    vault.onChange((data) => broadcast({ event: 'desktop.vault', data }));
    discord.onChange((data) => broadcast({ event: 'discord.state', data }));
    const lastfm = new LastFm({
      buildKeys: buildKeys(),
      secrets: vault,
      file: new JsonStore<LastFmFile>(join(data, 'lastfm.json'), NO_LASTFM),
      openInBrowser: openOutside,
      changed: (data) => broadcast({ event: 'lastfm.state', data }),
    });
    void lastfm.flush();

    const pendingLocalApi = new Map<string, (res: LocalApiDispatchResult) => void>();
    ipcMain.on('local-api:response', (event, payload: unknown) => {
      const frame = event.senderFrame;
      if (!window || window.isDestroyed() || event.sender !== window.webContents || !frame || frame !== window.webContents.mainFrame || !isAppUrl(frame.url)) return;
      if (!payload || typeof payload !== 'object') return;
      const p = payload as { id?: unknown; status?: unknown; body?: unknown };
      if (typeof p.id !== 'string') return;
      const resolve = pendingLocalApi.get(p.id);
      if (!resolve) return;
      pendingLocalApi.delete(p.id);
      const status = typeof p.status === 'number' && p.status >= 100 && p.status <= 599 ? p.status : 500;
      const body = p.body && typeof p.body === 'object' && !Array.isArray(p.body) ? (p.body as Record<string, unknown>) : { error: 'invalid_response' };
      resolve({ status, body });
    });

    const dispatchLocalApi = (op: LocalApiOp): Promise<LocalApiDispatchResult> => {
      if (!window || window.isDestroyed()) {
        return Promise.resolve({ status: 503, body: { error: 'window_unavailable' } });
      }
      const id = randomUUID();
      return new Promise<LocalApiDispatchResult>((resolve) => {
        const timer = setTimeout(() => {
          pendingLocalApi.delete(id);
          resolve({ status: 504, body: { error: 'player_timeout' } });
        }, 15_000);
        pendingLocalApi.set(id, (res) => {
          clearTimeout(timer);
          resolve(res);
        });
        window!.webContents.send('local-api:request', { id, op });
      });
    };

    const localApi = new LocalApiService({
      config: new JsonStore<LocalApiConfig>(join(data, 'local-api.json'), NO_LOCAL_API),
      secrets: vault,
      dispatch: dispatchLocalApi,
      copyToClipboard: (text) => clipboard.writeText(text),
      changed: (data) => broadcast({ event: 'desktop.localApi', data }),
    });
    void localApi.startIfEnabled();
    const spotify = new SpotifySession(vault, join(data, 'spotify.json'), session.getUserAgent(), (data) => broadcast({ event: 'spotify.authState', data }));

    // Telegram: TDLib's database and files, the library and the covers under userData/telegram;
    // the API keys and the database key in the vault, sealed by the system's keyring.
    const tdlibMissing = tdlibProblem();
    const telegram = new Telegram({
      root: join(data, 'telegram'),
      safe: { get: (name) => vault.get(name), set: (name, value) => vault.set(name, value), locked: (name) => vault.locked(name), mode: () => vault.state.mode },
      create: tdlibMissing
        ? null
        : () => {
            const transport = tdlibHost.create();
            return { client: new TdlTelegramClient(transport), closed: transport.closed };
          },
      unavailableReason: tdlibMissing ?? undefined,
      device: {
        model: process.platform === 'darwin' ? 'Mac' : process.platform === 'win32' ? 'Windows PC' : 'Linux PC',
        system: `${osType()} ${release()}`,
        appVersion: `NepTune ${app.getVersion()}`,
        language: app.getLocale().split('-')[0] || 'en',
      },
      origin: APP_ORIGIN,
      broadcast: (data) => broadcast({ event: 'telegram.state', data }),
    });
    session.protocol.handle(STREAM_SCHEME, (request) => telegram.handle(request));
    telegram.start();

    const updater = new Updater({
      version: app.getVersion(),
      host: { platform: process.platform, arch: process.arch, appImage: process.env.APPIMAGE, execPath: process.execPath },
      publicKey: builtInKey(),
      downloadDir: app.getPath('temp'),
      fetch: (input, init) => globalThis.fetch(input, init),
      settings: new JsonStore(join(data, 'updates.json'), { auto: true }),
      changed: (data) => broadcast({ event: 'desktop.update', data }),
      install: installUpdate,
    });
    // Only in a packaged build: a development run has no release of its own to move to.
    if (app.isPackaged) updater.start();

    const bridge = new DesktopBridge({
      version: app.getVersion(),
      userAgent: chromeAgent(session.getUserAgent()),
      youtube,
      vault,
      discord,
      grants,
      spotify,
      lastfm,
      localApi,
      updater,
      telegram,
      spotifySignIn: () => spotify.signIn(window),
      broadcast,
      async askHosts(origins) {
        const hosts = origins.map((o) => new URL(o).host);
        const options = {
          type: 'question' as const,
          buttons: ['Allow', 'Not now'],
          defaultId: 0,
          cancelId: 1,
          message: 'Let NepTune reach these audio add-on hosts?',
          detail: `${hosts.join('\n')}\n\nNepTune sends them only what an add-on lookup needs: no cookies and no account.`,
        };
        const { response } = window ? await dialog.showMessageBox(window, options) : await dialog.showMessageBox(options);
        return response === 0;
      },
    });

    ipcMain.handle('bridge:request', async (event: IpcMainInvokeEvent, request: unknown) => {
      // Only the app's own page, in its main frame, gets an answer.
      const frame = event.senderFrame;
      if (!frame || frame !== event.sender.mainFrame || !isAppUrl(frame.url)) {
        const id = (request as { id?: unknown } | null)?.id;
        return errorResponse(typeof id === 'string' ? id.slice(0, 64) : '', 'forbidden', 'Not the app’s own page.');
      }
      if (!isBridgeRequest(request) || request.id.length > 256) return errorResponse('', 'protocol', 'Malformed request');
      return bridge.handle(request);
    });

    window = createWindow(session, data);
    trayPrefs = new JsonStore<TrayPrefs>(join(data, 'tray.json'), { popup: false, pinned: false });
    popup = new TrayPopup({
      session,
      preload: POPUP_PRELOAD,
      url: `${APP_ORIGIN}/popup.html`,
      pinned: () => trayPrefs?.get().pinned === true,
      changed: (open) => window?.webContents.send('popup:open', open),
    });
    wireTrayPopup();
    tray = createTray();

    app.on('before-quit', () => {
      quitting = true;
      popup?.destroy();
      updater.stop();
      void localApi.stop();
      void discord.shutdown();
      void telegram.shutdown();
    });
  }

  /**
   * Puts a checked update (updates.ts has matched its SHA-256 to the signed list) to work:
   * the Windows installer runs and the app quits for it; an AppImage takes the old one's
   * place and the app restarts; a .dmg or .deb opens in the system's own installer.
   */
  async function installUpdate(file: string, kind: InstallKind): Promise<string | undefined> {
    if (kind === 'run') {
      spawn(file, [], { detached: true, stdio: 'ignore' }).unref();
      setTimeout(() => app.quit(), 800);
      return 'The installer is open. NepTune closes so it can finish.';
    }
    if (kind === 'replace-appimage') {
      const target = process.env.APPIMAGE;
      if (!target) throw new Error('NepTune isn’t running from an AppImage.');
      // Copied beside the old one first, so the last step is a rename on the same disk.
      const next = `${target}.update`;
      try {
        await copyFile(file, next);
        await chmod(next, 0o755);
        await rename(next, target);
      } catch {
        await rm(next, { force: true }).catch(() => undefined);
        shell.showItemInFolder(file);
        return `NepTune can’t write to ${dirname(target)}. The checked AppImage is in the folder that opened: put it in place of the old one.`;
      }
      app.relaunch({ execPath: target, args: process.argv.slice(1) });
      app.exit(0);
      return undefined;
    }
    const problem = await shell.openPath(file);
    if (problem) {
      shell.showItemInFolder(file);
      return `The installer didn’t open (${problem}). It’s in the folder that opened.`;
    }
    return process.platform === 'darwin'
      ? 'Drag NepTune into Applications, replacing the old one, then open it again.'
      : 'Finish in the installer that opened, then open NepTune again.';
  }

  function createWindow(session: Session, data: string): BrowserWindow {
    const bounds = new JsonStore(join(data, 'window.json'), { width: 1280, height: 820, x: undefined as number | undefined, y: undefined as number | undefined, maximized: false });
    const saved = bounds.get();
    // A window saved on a screen that's gone opens centred on the main one.
    const visible =
      saved.x !== undefined &&
      saved.y !== undefined &&
      screen.getAllDisplays().some((d) => {
        const a = d.workArea;
        return saved.x! < a.x + a.width - 100 && saved.x! + saved.width > a.x + 100 && saved.y! >= a.y - 20 && saved.y! < a.y + a.height - 100;
      });
    const win = new BrowserWindow({
      width: saved.width,
      height: saved.height,
      ...(visible && { x: saved.x, y: saved.y }),
      minWidth: 380,
      minHeight: 560,
      show: false,
      title: 'NepTune',
      backgroundColor: '#000000',
      icon: ICON,
      autoHideMenuBar: true,
      // No system title bar: the page runs to the top edge, as a Mac window's does. macOS keeps
      // its own close, minimise and zoom lights, set in the page's top strip; on Windows and
      // Linux the page draws the same three (web/app/src/shell/TitleBar.tsx). Windows keeps
      // its resize edges, Snap and shadow with a hidden title bar; Linux goes frameless.
      ...(process.platform === 'linux'
        ? { frame: false }
        : { titleBarStyle: 'hidden' as const, ...(process.platform === 'darwin' && { trafficLightPosition: { x: 16, y: 13 } }) }),
      webPreferences: {
        session,
        preload: PRELOAD,
        contextIsolation: true,
        sandbox: true,
        nodeIntegration: false,
        webSecurity: true,
        spellcheck: false,
        // The queue goes on to the next song by itself, with no click in between.
        autoplayPolicy: 'no-user-gesture-required',
      },
    });
    if (saved.maximized) win.maximize();
    win.once('ready-to-show', () => win.show());

    const remember = () => {
      if (win.isDestroyed() || win.isMinimized()) return;
      const maximized = win.isMaximized();
      try {
        bounds.set(maximized ? { maximized } : { ...win.getNormalBounds(), maximized });
      } catch (error) {
        // A full disk, or an antivirus holding the file: the window opens where it last could be saved.
        console.error('[window] place not saved:', error);
      }
    };
    let timer: ReturnType<typeof setTimeout> | undefined;
    const later = () => {
      clearTimeout(timer);
      timer = setTimeout(remember, 500);
    };
    win.on('resize', later);
    win.on('move', later);

    // Closing hides to the tray while something can play; quitting is the tray's, or the app menu's.
    win.on('close', (event) => {
      remember();
      if (!quitting && tray) {
        event.preventDefault();
        // A Mac's full-screen window leaves its space first; hidden in it, a black one stays behind.
        if (process.platform === 'darwin' && win.isFullScreen()) {
          win.once('leave-full-screen', () => win.hide());
          win.setFullScreen(false);
        } else if (process.platform === 'linux') {
          // With nothing drawing the tray, the window would be out of reach: closing quits, as without one.
          void trayWatched().then((watched) => (trayReachable(watched, process.env) ? win.hide() : app.quit()));
        } else win.hide();
      }
    });

    const contents = win.webContents;
    contents.setWindowOpenHandler(({ url }) => {
      openOutside(url);
      return { action: 'deny' };
    });
    contents.on('will-navigate', (event, url) => {
      if (isAppUrl(url)) return;
      event.preventDefault();
      openOutside(url);
    });
    contents.on('will-attach-webview', (event) => event.preventDefault());

    // A page that crashed (out of memory, most often) is loaded again; one that keeps crashing
    // is left alone, so it doesn't go round for ever.
    let crashes: number[] = [];
    contents.on('render-process-gone', (_event, { reason }) => {
      if (reason === 'clean-exit' || quitting) return;
      crashes = [...crashes.filter((at) => Date.now() - at < 5 * 60_000), Date.now()];
      console.error(`[window] the page is gone (${reason})`);
      if (crashes.length <= 3) setTimeout(() => !win.isDestroyed() && contents.reload(), 500);
    });

    // The title bar the page draws: its buttons, and the state they show (dimmed while the
    // window isn't the front one, zoom's look while it fills the screen).
    const sendState = () => {
      if (!win.isDestroyed()) contents.send('window:state', { focused: win.isFocused(), maximized: win.isMaximized(), fullScreen: win.isFullScreen() });
    };
    win.on('focus', sendState);
    win.on('blur', sendState);
    win.on('maximize', sendState);
    win.on('unmaximize', sendState);
    win.on('enter-full-screen', sendState);
    win.on('leave-full-screen', sendState);
    contents.on('did-finish-load', sendState);
    ipcMain.on('window:control', (event, action: unknown) => {
      // Only this window's own page, in its main frame.
      const frame = event.senderFrame;
      if (event.sender !== contents || !frame || frame !== contents.mainFrame || !isAppUrl(frame.url)) return;
      if (action === 'close') win.close();
      else if (action === 'minimize') win.minimize();
      else if (action === 'zoom') {
        if (win.isFullScreen()) win.setFullScreen(false);
        else if (win.isMaximized()) win.unmaximize();
        else win.maximize();
      }
    });

    void win.loadURL(`${APP_ORIGIN}/index.html`);
    return win;
  }

  /**
   * The mini player's messages: its setting (from the main window's Settings), the player's state
   * (from the main window, while the popup is open) and the popup's buttons (back to the main
   * window). Each is taken only from the window it belongs to, and only from the app's own page.
   */
  function wireTrayPopup(): void {
    const fromMain = (event: Electron.IpcMainEvent | IpcMainInvokeEvent) =>
      !!window && event.sender === window.webContents && event.senderFrame === window.webContents.mainFrame && isAppUrl(event.senderFrame?.url ?? '');
    const fromPopup = (event: Electron.IpcMainEvent | IpcMainInvokeEvent) =>
      !!popup?.contents && event.sender === popup.contents && event.senderFrame === popup.contents.mainFrame && isAppUrl(event.senderFrame?.url ?? '');
    const sendPrefs = () => {
      const prefs = trayPrefs!.get();
      window?.webContents.send('tray:prefs', prefs);
      popup?.contents?.send('tray:prefs', prefs);
    };
    ipcMain.handle('tray:prefs', (event) => (fromMain(event) || fromPopup(event) ? trayPrefs!.get() : null));
    ipcMain.on('tray:setPopup', (event, on: unknown) => {
      if (!fromMain(event)) return;
      trayPrefs!.set({ ...trayPrefs!.get(), popup: on === true });
      if (on !== true) popup?.close();
      sendPrefs();
      refreshTrayMenu();
    });
    ipcMain.on('popup:pin', (event, on: unknown) => {
      if (!fromPopup(event)) return;
      trayPrefs!.set({ ...trayPrefs!.get(), pinned: on === true });
      sendPrefs();
    });
    ipcMain.on('popup:state', (event, state: unknown) => {
      if (fromMain(event) && popup?.isOpen) popup.contents?.send('popup:state', state);
    });
    ipcMain.on('popup:command', (event, command: unknown) => {
      if (fromPopup(event)) window?.webContents.send('popup:command', command);
    });
    ipcMain.on('popup:close', (event) => {
      if (fromPopup(event)) popup?.close();
    });
    ipcMain.on('popup:quit', (event) => {
      if (fromPopup(event)) app.quit();
    });
    ipcMain.on('popup:openApp', (event) => {
      if (!fromPopup(event)) return;
      popup?.close();
      showWindow();
    });
  }

  /** The tray menu, with Open mini player while the mini player is turned on. */
  function trayMenu(): Menu {
    const command = (name: 'play-pause' | 'next' | 'previous') => () => window?.webContents.send('desktop:command', name);
    const withPopup = trayPrefs?.get().popup === true;
    return Menu.buildFromTemplate([
      { label: 'Show NepTune', click: showWindow },
      ...(withPopup ? [{ label: 'Open mini player', click: () => popup?.show(tray) }] : []),
      { type: 'separator' },
      { label: 'Play/Pause', click: command('play-pause') },
      { label: 'Next', click: command('next') },
      { label: 'Previous', click: command('previous') },
      { type: 'separator' },
      { label: 'Quit NepTune', click: () => app.quit() },
    ]);
  }

  function refreshTrayMenu(): void {
    if (tray && !tray.isDestroyed()) tray.setContextMenu(trayMenu());
  }

  function createTray(): Tray | null {
    try {
      const path = iconPath(__dirname, 'tray');
      const image = nativeImage.createFromPath(path);
      // No tray at all beats an empty square: without one, closing the window quits.
      if (image.isEmpty()) {
        console.error(`Tray icon missing or unreadable at ${path}`);
        return null;
      }
      // Windows picks the .ico's own size and Linux panels scale the PNG themselves (sharp on
      // HiDPI); the macOS menu bar wants it at its own size.
      const icon = process.platform === 'darwin' ? image.resize({ width: 18, height: 18 }) : image;
      const t = new Tray(icon);
      t.setToolTip('NepTune');
      t.setContextMenu(trayMenu());
      // A left click opens the mini player when it's turned on (not on a Mac, where a click on a
      // menu bar icon opens its menu); otherwise it shows the window, as before.
      t.on('click', () => {
        if (trayPrefs?.get().popup === true && process.platform !== 'darwin') popup?.toggle(t);
        else showWindow();
      });
      return t;
    } catch {
      // No tray on this desktop (some Linux ones): closing the window quits instead.
      return null;
    }
  }

  app.on('window-all-closed', () => app.quit());
  app.on('activate', showWindow);
  // No web contents may make another window or load another site.
  app.on('web-contents-created', (_event, contents) => {
    contents.setWindowOpenHandler(({ url }) => {
      openOutside(url);
      return { action: 'deny' };
    });
  });

  void app.whenReady().then(start);
}
