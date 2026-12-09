import { isDesktop } from '@/desktop/desktop';

/** What this device is to the others: the desktop app, or a browser. */
export const deviceForm = (desktop = isDesktop): 'desktop' | 'web' => (desktop ? 'desktop' : 'web');

/**
 * The name this device starts with: "Chrome on Windows" in a browser. The desktop app runs on
 * Chromium too, so it's named for itself, "NepTune Desktop on Windows", not for Chrome.
 */
export function defaultName(ua = navigator.userAgent, desktop = isDesktop): string {
  const os = /Windows/.test(ua) ? 'Windows' : /Mac OS X/.test(ua) ? 'Mac' : /Android/.test(ua) ? 'Android' : /CrOS/.test(ua) ? 'ChromeOS' : /Linux/.test(ua) ? 'Linux' : '';
  const app = desktop ? 'NepTune Desktop'
    : /Edg\//.test(ua) ? 'Edge' : /OPR\//.test(ua) ? 'Opera' : /Firefox\//.test(ua) ? 'Firefox' : /Chrome\//.test(ua) ? 'Chrome' : /Safari\//.test(ua) ? 'Safari' : 'Browser';
  return os ? `${app} on ${os}` : app;
}

/** A browser's own starting name ("Chrome on Windows"), as opposed to one the listener chose. */
const BROWSER_NAME = /^(Edge|Opera|Firefox|Chrome|Safari|Browser)( on (Windows|Mac|Android|ChromeOS|Linux))?$/;

/**
 * The name kept for this device. The desktop app was named "Chrome on Windows" before it knew
 * itself; that one becomes the app's own name, but a name the listener typed stays.
 */
export function savedName(name: string | undefined, ua = navigator.userAgent, desktop = isDesktop): string {
  if (!name || (desktop && BROWSER_NAME.test(name))) return defaultName(ua, desktop);
  return name;
}
