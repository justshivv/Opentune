import { nativeBridgeHost } from '@opentune/shared/bridge';

/**
 * The NepTune desktop app (web/desktop) runs this player in its own window, with the
 * main process in the extension's place. What the page sees of it beyond the bridge:
 * the tray's play/next/previous and the system it runs on.
 */

interface DesktopHost {
  onCommand(listener: (command: unknown) => void): () => void;
  platform: string;
}

function host(): DesktopHost | null {
  const found = nativeBridgeHost() as unknown as Partial<DesktopHost> | null;
  return found && typeof found.onCommand === 'function' ? (found as DesktopHost) : null;
}

/** Whether this page runs inside the desktop app. Fixed for the page's life. */
export const isDesktop: boolean = nativeBridgeHost() !== null;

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
