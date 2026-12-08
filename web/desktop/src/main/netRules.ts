import type { Session } from 'electron';
import { APP_ORIGIN } from './serve.ts';

/**
 * What the extension's declarativeNetRequest rules do (web/extension/lib/rules.ts), for the
 * app's own window: the page talks to YouTube itself, with YouTube's Origin and Referer, and
 * the answers are let through CORS. Only requests the app's page makes are touched; the
 * main process's own requests set their headers directly.
 *
 * - InnerTube (music. and www.youtube.com/youtubei/) as YouTube Music's and YouTube's web clients.
 * - The scripts YouTube.js reads to build a session and decipher stream URLs.
 * - googlevideo media, which serves only YouTube's origin; VISIONOS URLs go with no Origin at all.
 * - BotGuard (www.youtube.com/api/jnn/) is left alone: it allows any origin and refuses a rewritten one.
 *
 * NepTune's own services (the remote config, the add-on catalogue and the lossless add-on)
 * answer only the web player's origin. The window runs the web player itself, so requests to
 * those hosts carry its origin, and their answers are let through to the app's page.
 */

/** The web player's origin, which NepTune's own services allow. */
export const WEB_PLAYER_ORIGIN = 'https://justshivv.github.io';

/** NepTune's own services (web/app/src/config/remote.ts, addons/catalog.ts). */
export const OWN_SERVICE_HOSTS = [
  'addon-opentune.rethinknow.in',
  'opentune-usage.create-a-new-site-with-sites.workers.dev',
  'opentune-lossless-addon.create-a-new-site-with-sites.workers.dev',
];

interface Impersonation {
  origin: string | null;
  /** Also send X-Origin (InnerTube). */
  xOrigin: boolean;
}

/** Which rule a URL falls under, or null for none. Pure, for tests. */
export function ruleFor(url: string): Impersonation | 'cors-only' | 'own-service' | null {
  let parsed: URL;
  try {
    parsed = new URL(url);
  } catch {
    return null;
  }
  if (parsed.protocol !== 'https:') return null;
  const host = parsed.hostname;
  const path = parsed.pathname;
  if (OWN_SERVICE_HOSTS.includes(host)) return 'own-service';
  if (host === 'music.youtube.com' && path.startsWith('/youtubei/')) return { origin: 'https://music.youtube.com', xOrigin: true };
  if (host === 'www.youtube.com' && path.startsWith('/youtubei/')) return { origin: 'https://www.youtube.com', xOrigin: true };
  if (host === 'www.youtube.com' && (path === '/sw.js_data' || path.startsWith('/iframe_api') || path.startsWith('/s/player/'))) {
    return 'cors-only';
  }
  if (host === 'googlevideo.com' || host.endsWith('.googlevideo.com')) {
    if (/[?&]c=VISIONOS(&|$)/.test(parsed.search)) return { origin: null, xOrigin: false };
    return { origin: 'https://www.youtube.com', xOrigin: false };
  }
  return null;
}

/** Whether a request came from the app's own page (not the main process, not another site). */
function fromApp(details: { webContentsId?: number; frame?: { url: string } | null; referrer?: string }): boolean {
  if (details.webContentsId === undefined) return false;
  const frameUrl = details.frame?.url;
  return !!frameUrl && frameUrl.startsWith(`${APP_ORIGIN}/`);
}

function setHeader(headers: Record<string, string>, name: string, value: string | null): void {
  for (const key of Object.keys(headers)) if (key.toLowerCase() === name.toLowerCase()) delete headers[key];
  if (value !== null) headers[name] = value;
}

export function installNetRules(session: Session): void {
  const filter = { urls: ['https://*.youtube.com/*', 'https://*.googlevideo.com/*', ...OWN_SERVICE_HOSTS.map((h) => `https://${h}/*`)] };

  session.webRequest.onBeforeSendHeaders(filter, (details, callback) => {
    const rule = fromApp(details) ? ruleFor(details.url) : null;
    if (!rule || rule === 'cors-only') return callback({ requestHeaders: details.requestHeaders });
    const headers = { ...details.requestHeaders };
    if (rule === 'own-service') {
      if (Object.keys(headers).some((k) => k.toLowerCase() === 'origin')) setHeader(headers, 'Origin', WEB_PLAYER_ORIGIN);
      setHeader(headers, 'Referer', `${WEB_PLAYER_ORIGIN}/Opentune/player/`);
      return callback({ requestHeaders: headers });
    }
    setHeader(headers, 'Origin', rule.origin);
    setHeader(headers, 'Referer', rule.origin ? `${rule.origin}/` : null);
    if (rule.xOrigin && rule.origin) setHeader(headers, 'X-Origin', rule.origin);
    callback({ requestHeaders: headers });
  });

  session.webRequest.onHeadersReceived(filter, (details, callback) => {
    const rule = fromApp(details) ? ruleFor(details.url) : null;
    if (!rule) return callback({ responseHeaders: details.responseHeaders });
    const own = rule === 'own-service';
    const headers: Record<string, string[]> = {};
    let allowed = false;
    for (const [key, value] of Object.entries(details.responseHeaders ?? {})) {
      const lower = key.toLowerCase();
      if (lower === 'access-control-allow-origin') {
        allowed = true;
        continue;
      }
      // NepTune's services say what they expose themselves; YouTube's answers get everything, below.
      if (!own && (lower === 'access-control-expose-headers' || lower === 'access-control-allow-credentials')) continue;
      headers[key] = value;
    }
    if (own) {
      // The service answered the web player's origin, or refused it; the app's page is that player.
      if (allowed) headers['Access-Control-Allow-Origin'] = [APP_ORIGIN];
      return callback({ responseHeaders: headers });
    }
    // The page's requests are anonymous, so any origin may read them, as the extension's rules allow.
    headers['Access-Control-Allow-Origin'] = ['*'];
    headers['Access-Control-Expose-Headers'] = ['*'];
    callback({ responseHeaders: headers });
  });
}
