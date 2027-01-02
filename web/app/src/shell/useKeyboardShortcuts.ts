import { useEffect } from 'react';
import { useNavigate } from 'react-router';
import { getAudio, usePlayer } from '@/state/player';
import { useUi } from '@/state/ui';

/** Typing in a field shouldn't trigger the player. */
function typing(target: EventTarget | null): boolean {
  const element = target as HTMLElement | null;
  if (!element) return false;
  return element.isContentEditable || /^(INPUT|TEXTAREA|SELECT)$/.test(element.tagName);
}

/** What answers Space itself when it has the focus. */
const PRESSABLE = 'button, a, summary, [role="slider"], input[type="checkbox"], input[type="radio"]';

/**
 * Whether Space belongs to the focused control rather than to play/pause. A click leaves its
 * button focused, so after one Space would press Next again instead of pausing: the control
 * keeps Space only when it was reached without the pointer, or in a menu or dialog.
 */
function keepsSpace(target: EventTarget | null, pointer: boolean): boolean {
  const element = target as HTMLElement | null;
  if (!element?.closest) return false;
  if (element.matches('input[type="range"]')) return false; // Space does nothing on the seek and volume bars.
  if (!element.closest(PRESSABLE)) return typing(element);
  return !pointer || element.closest('[role="menu"], [role="listbox"], [role="dialog"]:not([data-full-screen])') != null;
}

function focusSearch(navigate: ReturnType<typeof useNavigate>) {
  const field = document.querySelector<HTMLInputElement>('input[type="search"]');
  if (field) return field.focus();
  navigate('/search');
  // The search page is lazy: focus its field once it has rendered (for up to 3 s).
  const started = performance.now();
  const attempt = () => {
    const field = document.querySelector<HTMLInputElement>('input[type="search"]');
    if (field) field.focus();
    else if (performance.now() - started < 3000) setTimeout(attempt, 50);
  };
  attempt();
}

/**
 * The web player's shortcuts, which OpenTune matches (report §8): Space
 * play/pause, also right after a click on a button; ⌘/Ctrl+→ / ← next/previous; ⌘/Ctrl+↑ / ↓ volume; ⌘/Ctrl+F or
 * "/" focuses search; ⌘/Ctrl+\ folds the sidebar; Esc closes the full-screen
 * player, else the side panel. Also Shift+→ / ← to skip ten seconds forward or
 * back, M to mute, S for shuffle, R for repeat, and L for the lyrics.
 */
export function useKeyboardShortcuts() {
  const navigate = useNavigate();
  useEffect(() => {
    // Whether the focus was last moved by a click (or touch) rather than with Tab.
    let pointer = false;
    let swallowKeyUp = false;
    const onPointer = () => {
      pointer = true;
    };
    const onTab = (event: KeyboardEvent) => {
      if (event.key === 'Tab') pointer = false;
    };
    // Firefox presses a focused button when Space is let go, even if the key press was handled.
    const onKeyUp = (event: KeyboardEvent) => {
      if (event.key !== ' ' || !swallowKeyUp) return;
      swallowKeyUp = false;
      event.preventDefault();
    };
    const onKey = (event: KeyboardEvent) => {
      if (event.defaultPrevented || event.altKey) return;
      // The player is locked behind the setup popup.
      if (document.querySelector('[data-allow-gate]')) return;
      const player = usePlayer.getState();
      const command = event.metaKey || event.ctrlKey;

      if (command && (event.key === 'f' || event.key === 'F')) {
        event.preventDefault();
        return focusSearch(navigate);
      }
      // Folds the sidebar to its rail and back; no browser uses this one.
      if (command && event.key === '\\') {
        event.preventDefault();
        return useUi.getState().toggleSidebar();
      }
      if (event.key === ' ' && !command) {
        if (keepsSpace(event.target, pointer)) return;
        event.preventDefault();
        swallowKeyUp = true;
        // Held down, it still counts once.
        if (!event.repeat) player.togglePlay();
        return;
      }
      if (typing(event.target)) return;

      if (!command && event.shiftKey && (event.key === 'ArrowRight' || event.key === 'ArrowLeft')) {
        event.preventDefault();
        const audio = getAudio();
        const at = audio?.currentTime ?? 0;
        return player.seek(at + (event.key === 'ArrowRight' ? 10 : -10));
      }
      if (!command && !event.shiftKey && (event.target as HTMLElement | null)?.closest('[role="slider"], [role="menu"], [role="listbox"]') == null) {
        switch (event.key.toLowerCase()) {
          case 'm':
            return player.toggleMute();
          case 's':
            return player.toggleShuffle();
          case 'r':
            return player.cycleRepeat();
          case 'l':
            if (player.nowPlaying) useUi.getState().toggleSidePanel('lyrics');
            return;
        }
      }
      if (event.key === '/' && !command) {
        event.preventDefault();
        return focusSearch(navigate);
      }
      if (event.key === 'Escape') {
        const ui = useUi.getState();
        // A menu or dialog over the player closes first, on its own.
        if ((event.target as HTMLElement | null)?.closest('[role="menu"], [role="dialog"]:not([data-full-screen])')) return;
        if (ui.fullScreen) ui.setFullScreen(false);
        else if (ui.sidePanel) ui.closeSidePanel();
        return;
      }
      if (!command) return;
      switch (event.key) {
        case 'ArrowRight':
          event.preventDefault();
          return player.next();
        case 'ArrowLeft':
          event.preventDefault();
          return player.previous();
        case 'ArrowUp':
          event.preventDefault();
          return player.setVolume(player.volume + 0.1);
        case 'ArrowDown':
          event.preventDefault();
          return player.setVolume(player.volume - 0.1);
      }
    };
    window.addEventListener('pointerdown', onPointer, true);
    window.addEventListener('keydown', onTab, true);
    window.addEventListener('keydown', onKey);
    window.addEventListener('keyup', onKeyUp, true);
    return () => {
      window.removeEventListener('pointerdown', onPointer, true);
      window.removeEventListener('keydown', onTab, true);
      window.removeEventListener('keydown', onKey);
      window.removeEventListener('keyup', onKeyUp, true);
    };
  }, [navigate]);
}

