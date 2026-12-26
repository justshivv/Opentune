import { useEffect, useState } from 'react';
import { Toggle } from '@/pages/IntegrationSettings';
import { trayPopupHost } from './desktop';

/** The tray mini player's setting, as the desktop app keeps it (tray.json). Off unless turned on. */
export interface TrayPopupPrefs {
  popup: boolean;
  pinned: boolean;
}

export function asTrayPopupPrefs(value: unknown): TrayPopupPrefs {
  const v = value && typeof value === 'object' ? (value as Partial<TrayPopupPrefs>) : {};
  return { popup: v.popup === true, pinned: v.pinned === true };
}

/**
 * Settings › Playback › Mini player from the tray icon: with it on, a click on the tray icon
 * opens a small player over it instead of the window; a right click still shows the menu.
 * Only in a desktop app that has the mini player, and not on a Mac, where the menu bar icon's
 * click opens its menu.
 */
export function TrayPopupSetting() {
  const host = trayPopupHost();
  const [prefs, setPrefs] = useState<TrayPopupPrefs | null>(null);
  useEffect(() => {
    if (!host) return;
    let live = true;
    void host.prefs().then((p) => live && setPrefs(asTrayPopupPrefs(p)));
    const off = host.onPrefs((p) => setPrefs(asTrayPopupPrefs(p)));
    return () => {
      live = false;
      off();
    };
  }, [host]);
  if (!host || !prefs || /mac/i.test(navigator.platform)) return null;
  return (
    <Toggle
      label="Mini player from the tray icon"
      detail="Clicking NepTune’s tray icon opens a small player above it. Right-click still shows the menu."
      checked={prefs.popup}
      onChange={(on) => {
        setPrefs({ ...prefs, popup: on });
        host.setEnabled(on);
      }}
    />
  );
}
