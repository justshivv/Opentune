import { useEffect, useLayoutEffect, useState } from 'react';
import { createPortal } from 'react-dom';
import { onWindowState, titleBar, windowControl, type WindowState } from '@/desktop/desktop';

/**
 * The desktop app's title bar, as a Mac window has it: no title, the page running up to the
 * top edge, and close, minimise and zoom as three lights at the top left. The strip along the
 * top drags the window. On macOS the system draws the lights in it; on Windows and Linux they
 * are drawn here. Dimmed while another window is in front, with their marks shown under the
 * pointer. Nothing in a browser.
 *
 * It sets `data-title-bar` on the root, which gives `--title-bar-height` its height: the
 * sidebar, the page, the side panel and the full-screen player start below it. It's rendered
 * into the body, so the window can be closed even while the shell is inert behind a dialog.
 */
export function TitleBar() {
  const [state, setState] = useState<WindowState>({ focused: true, maximized: false, fullScreen: false });

  useLayoutEffect(() => {
    if (!titleBar) return;
    const root = document.documentElement;
    root.dataset.titleBar = titleBar;
    return () => {
      delete root.dataset.titleBar;
    };
  }, []);

  useEffect(() => onWindowState(setState), []);

  // Full screen has no title bar: on a Mac the lights come down with the menu bar.
  useLayoutEffect(() => {
    if (!titleBar) return;
    const root = document.documentElement;
    if (state.fullScreen) root.dataset.fullScreen = '';
    else delete root.dataset.fullScreen;
  }, [state.fullScreen]);

  if (!titleBar) return null;
  return createPortal(
    <div className="ot-titlebar" data-focused={state.focused}>
      {titleBar === 'drawn' && !state.fullScreen && (
        <div className="ot-lights" role="group" aria-label="Window">
          <button type="button" className="ot-light ot-light-close" aria-label="Close" title="Close" onClick={() => windowControl('close')}>
            <svg viewBox="0 0 12 12" aria-hidden="true">
              <path d="M3.5 3.5l5 5M8.5 3.5l-5 5" />
            </svg>
          </button>
          <button type="button" className="ot-light ot-light-minimize" aria-label="Minimise" title="Minimise" onClick={() => windowControl('minimize')}>
            <svg viewBox="0 0 12 12" aria-hidden="true">
              <path d="M3 6h6" />
            </svg>
          </button>
          <button
            type="button"
            className="ot-light ot-light-zoom"
            aria-label={state.maximized ? 'Restore' : 'Zoom'}
            title={state.maximized ? 'Restore' : 'Zoom'}
            onClick={() => windowControl('zoom')}
          >
            {/* Two small arrows from opposite corners: apart to zoom, together to restore. */}
            <svg viewBox="0 0 12 12" aria-hidden="true">
              {state.maximized ? <path className="ot-light-fill" d="M2.8 6.2h3v3zM9.2 5.8h-3v-3z" /> : <path className="ot-light-fill" d="M3.2 8.8v-4l4 4zM8.8 3.2v4l-4-4z" />}
            </svg>
          </button>
        </div>
      )}
    </div>,
    document.body,
  );
}
