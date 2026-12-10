import { readFile } from 'node:fs/promises';
import { extname, join, normalize, sep } from 'node:path';

/**
 * The web player's files, served on app://neptune/ from the app's own folder. A custom
 * scheme rather than file://: it gets a real origin (storage, CORS and the bridge's sender
 * check all key on it), and nothing outside the folder can be named.
 */

export const SCHEME = 'app';
export const HOST = 'neptune';
export const APP_ORIGIN = `${SCHEME}://${HOST}`;

const TYPES: Record<string, string> = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.jpg': 'image/jpeg',
  '.jpeg': 'image/jpeg',
  '.webp': 'image/webp',
  '.ico': 'image/x-icon',
  '.woff2': 'font/woff2',
  '.woff': 'font/woff',
  '.ttf': 'font/ttf',
  '.wasm': 'application/wasm',
  '.mp4': 'video/mp4',
  '.webm': 'video/webm',
  '.mp3': 'audio/mpeg',
  '.txt': 'text/plain; charset=utf-8',
  '.webmanifest': 'application/manifest+json',
};

/**
 * What the page may load. Scripts only from the app itself; `unsafe-eval` because the player
 * runs YouTube's own player script to read stream URLs (app/src/playback/youtube/innertube.ts),
 * as the web player does in a browser tab. Connections and media go wherever the player's
 * sources are (YouTube, lyric hosts, add-ons, relays), as on the web, and to the app's own
 * neptune-tg: scheme for Telegram songs and covers (telegram/stream.ts).
 */
export const CONTENT_SECURITY_POLICY = [
  "default-src 'self'",
  "script-src 'self' 'unsafe-eval' 'wasm-unsafe-eval'",
  "style-src 'self' 'unsafe-inline' https://fonts.googleapis.com",
  "font-src 'self' data: https://fonts.gstatic.com",
  "img-src 'self' data: blob: https: neptune-tg:",
  "media-src 'self' data: blob: https: neptune-tg:",
  "connect-src 'self' data: blob: https: wss:",
  "worker-src 'self' blob:",
  "frame-src 'none'",
  "object-src 'none'",
  "base-uri 'none'",
  "form-action 'none'",
].join('; ');

/** The file under [root] a request path names, or null when it would leave [root]. */
export function resolveInside(root: string, pathname: string): string | null {
  let decoded: string;
  try {
    decoded = decodeURIComponent(pathname);
  } catch {
    return null;
  }
  if (decoded.includes('\0')) return null;
  const relative = normalize(decoded).replace(/^([/\\])+/, '');
  if (relative.split(/[/\\]/).includes('..')) return null;
  const full = join(root, relative || 'index.html');
  const base = root.endsWith(sep) ? root : root + sep;
  return full === root || full.startsWith(base) ? full : null;
}

/** Answers one app:// request from [root]. Unknown paths get the page itself (the router is a hash router, so these are rare). */
export async function serve(root: string, request: Request): Promise<Response> {
  const url = new URL(request.url);
  if (url.host !== HOST || (request.method !== 'GET' && request.method !== 'HEAD')) {
    return new Response('Not found', { status: 404 });
  }
  const file = resolveInside(root, url.pathname);
  if (!file) return new Response('Not found', { status: 404 });
  const headers = (path: string) => ({
    'content-type': TYPES[extname(path).toLowerCase()] ?? 'application/octet-stream',
    'content-security-policy': CONTENT_SECURITY_POLICY,
    'x-content-type-options': 'nosniff',
    'cache-control': 'no-cache',
  });
  try {
    const body = await readFile(file);
    return new Response(request.method === 'HEAD' ? null : body, { status: 200, headers: headers(file) });
  } catch {
    if (extname(file)) return new Response('Not found', { status: 404 });
    const index = join(root, 'index.html');
    return new Response(await readFile(index), { status: 200, headers: headers(index) });
  }
}
