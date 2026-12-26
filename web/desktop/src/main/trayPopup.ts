import { BrowserWindow, screen, type Session, type Tray } from 'electron';
import { placePopup } from './trayPopupLayout.ts';

/**
 * The tray's mini player: a small frameless window over the tray icon, opened by a left click
 * on the icon when Settings › Playback › Mini player from the tray icon is on. It shows the song
 * playing in the main window and sends its buttons back there (popup:state and popup:command
 * in index.ts); it plays nothing itself.
 *
 * The window is made once and then hidden and shown, so it opens at once; it closes when it
 * loses the focus (unless pinned) and on Escape.
 */
export class TrayPopup {
  private window: BrowserWindow | null = null;
  /** When it last closed by losing the focus: the click on the tray icon that took the focus mustn't open it again. */
  private closedAt = 0;
  /** The page has loaded, so it hears the state sent when it opens. */
  private loaded = false;

  private readonly options: TrayPopupOptions;

  constructor(options: TrayPopupOptions) {
    this.options = options;
  }

  get contents() {
    return this.window && !this.window.isDestroyed() ? this.window.webContents : null;
  }

  get isOpen(): boolean {
    return !!this.window && !this.window.isDestroyed() && this.window.isVisible();
  }

  toggle(tray: Tray | null): void {
    if (this.isOpen) this.close();
    else if (Date.now() - this.closedAt > REOPEN_GUARD_MS) this.show(tray);
  }

  show(tray: Tray | null): void {
    const win = this.window && !this.window.isDestroyed() ? this.window : this.create();
    const icon = tray && !tray.isDestroyed() ? tray.getBounds() : null;
    // The screen the tray icon is on (or the pointer, where the tray doesn't say).
    const at = icon && icon.width > 0 ? { x: icon.x + icon.width / 2, y: icon.y + icon.height / 2 } : screen.getCursorScreenPoint();
    const display = screen.getDisplayNearestPoint(at);
    win.setBounds(placePopup(display.bounds, display.workArea, icon && icon.width > 0 ? icon : null));
    const open = () => {
      if (win.isDestroyed()) return;
      win.show();
      win.focus();
      // Tells the page to play its opening animation, now that it's on screen.
      win.webContents.send('popup:shown');
      this.options.changed(true);
    };
    // The first time, only once the page has loaded: the state the main window sends on
    // opening would otherwise arrive before anything listens, and the card would say
    // "Nothing playing" until the next tick.
    if (this.loaded) open();
    else win.webContents.once('did-finish-load', open);
  }

  close(): void {
    if (!this.isOpen) return;
    this.window!.hide();
    this.closedAt = Date.now();
    this.options.changed(false);
  }

  destroy(): void {
    if (this.window && !this.window.isDestroyed()) this.window.destroy();
    this.window = null;
  }

  private create(): BrowserWindow {
    const win = new BrowserWindow({
      width: 1,
      height: 1,
      show: false,
      frame: false,
      transparent: true,
      backgroundColor: '#00000000',
      hasShadow: false,
      resizable: false,
      movable: false,
      minimizable: false,
      maximizable: false,
      fullscreenable: false,
      skipTaskbar: true,
      alwaysOnTop: true,
      title: 'NepTune',
      webPreferences: {
        session: this.options.session,
        preload: this.options.preload,
        contextIsolation: true,
        sandbox: true,
        nodeIntegration: false,
        webSecurity: true,
        spellcheck: false,
      },
    });
    // Above other always-on-top windows too, as the system's own flyouts are.
    win.setAlwaysOnTop(true, 'pop-up-menu');
    win.on('blur', () => {
      if (!this.options.pinned()) this.close();
    });
    // Alt+F4 hides it as a click elsewhere does, so the main window stops sending its state;
    // only destroy() (on quit) takes the window away, and that skips this event.
    win.on('close', (event) => {
      event.preventDefault();
      this.close();
    });
    // Windows shutting down: let it go, rather than hiding it and holding up the shutdown.
    win.on('session-end', () => this.destroy());
    win.on('closed', () => {
      if (this.window !== win) return;
      this.window = null;
      this.loaded = false;
      this.options.changed(false);
    });
    win.webContents.on('did-finish-load', () => {
      this.loaded = true;
    });
    // A crashed page is made again on the next open.
    win.webContents.on('render-process-gone', () => {
      this.close();
      this.destroy();
      this.loaded = false;
    });
    win.webContents.setWindowOpenHandler(() => ({ action: 'deny' }));
    win.webContents.on('will-navigate', (event) => event.preventDefault());
    void win.loadURL(this.options.url);
    this.window = win;
    return win;
  }
}

const REOPEN_GUARD_MS = 400;

interface TrayPopupOptions {
  session: Session;
  preload: string;
  url: string;
  pinned: () => boolean;
  /** Opened or closed: the main window's page sends the player's state only while it's open. */
  changed: (open: boolean) => void;
}
