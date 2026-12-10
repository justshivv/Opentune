import { join } from 'node:path';

/**
 * Where the app's icons are once built: scripts/build.mjs copies them from build/ into
 * dist/icons, which is packed into the app. build/ itself is only electron-builder's own
 * resources folder and isn't packed, so a path into it worked when run from the source
 * folder and found nothing in an installed app: no tray icon on Windows (issue: tray icon
 * missing in 1.2.0).
 *
 * [mainDir] is the folder the main process runs from (dist/main).
 */
export function iconPath(mainDir: string, kind: 'window' | 'tray', platform: NodeJS.Platform = process.platform): string {
  // Windows takes the tray's size from the .ico's several, sharp at any scaling; elsewhere
  // the PNG is drawn at tray size.
  const file = kind === 'tray' && platform === 'win32' ? 'icon.ico' : 'icon.png';
  return join(mainDir, '..', 'icons', file);
}

/** The icons copied into dist/icons, by their name in build/. */
export const ICON_FILES = ['icon.png', 'icon.ico'] as const;
