import { useEffect, useState } from 'react';
import { popupHost } from './host';

/**
 * The tray's mini player: a card over the tray icon with the song playing in the main window.
 * Escape closes it; the window closes itself when it loses the focus (web/desktop/src/main/trayPopup.ts).
 */
export function PopupApp() {
  // Bumped each time the window comes on screen, so the opening animation plays again.
  const [shown, setShown] = useState(0);
  useEffect(() => popupHost.onShown(() => setShown((n) => n + 1)), []);
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') popupHost.close();
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, []);
  return (
    <div className="tp-card">
      <div className="tp-body" key={shown} />
    </div>
  );
}
