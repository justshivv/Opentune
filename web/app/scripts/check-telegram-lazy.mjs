#!/usr/bin/env node
// Checks a built web player (vite build output) for the one thing Telegram in the browser must
// not change: what a first visit loads. The page's entry script, its modulepreloads and
// everything they import statically must hold none of Telegram's browser client (TDLib's
// requests, the key store, tdweb's loader); that code must be in a chunk of its own, loaded
// only when Telegram is opened. Prints the size of the first load; exits 1 when it fails.
//
//   node app/scripts/check-telegram-lazy.mjs app/dist
import { existsSync, readFileSync } from 'node:fs';
import { join } from 'node:path';

/** Strings only Telegram's browser client has: TDLib requests, its key store, tdweb's file store. */
const MARKERS = ['setTdlibParameters', 'checkAuthenticationPassword', 'wrapping-key', 'keyvaluepairs'];

const dist = process.argv[2];
if (!dist || !existsSync(join(dist, 'index.html'))) {
  console.error('usage: check-telegram-lazy.mjs <vite dist folder with index.html>');
  process.exit(2);
}

const html = readFileSync(join(dist, 'index.html'), 'utf8');
/** assets/… named by a src or href in the page, whatever the base path. */
const assetsIn = (pattern) => [...html.matchAll(pattern)].map((m) => m[1].replace(/^.*?(assets\/)/, '$1'));
const roots = [
  ...assetsIn(/<script[^>]*type="module"[^>]*src="([^"]+\.js)"/g),
  ...assetsIn(/<link[^>]*rel="modulepreload"[^>]*href="([^"]+\.js)"/g),
];
if (roots.length === 0) {
  console.error('No entry script found in index.html');
  process.exit(1);
}

/** Static imports and re-exports only: import("…") and vite's preload lists are what loads later. */
const staticImports = (code) => [...code.matchAll(/(?:\bfrom|\bimport)\s*["'](\.\/[\w.-]+\.js)["']/g)].map((m) => m[1].slice(2));

const first = new Set();
const queue = [...roots];
while (queue.length) {
  const file = queue.shift();
  if (first.has(file)) continue;
  first.add(file);
  const code = readFileSync(join(dist, file), 'utf8');
  for (const name of staticImports(code)) queue.push(`assets/${name}`);
}

let failed = false;
let bytes = 0;
for (const file of first) {
  const code = readFileSync(join(dist, file), 'utf8');
  bytes += Buffer.byteLength(code);
  for (const marker of MARKERS) {
    if (code.includes(marker)) {
      console.error(`${file} is loaded on first visit but has Telegram's browser client in it ("${marker}")`);
      failed = true;
    }
  }
}

// And the client is in the build at all, in a chunk of its own.
const { readdirSync } = await import('node:fs');
const lazy = readdirSync(join(dist, 'assets'))
  .filter((name) => name.endsWith('.js') && !first.has(`assets/${name}`))
  .filter((name) => {
    const code = readFileSync(join(dist, 'assets', name), 'utf8');
    return code.includes('setTdlibParameters') && code.includes('wrapping-key');
  });
if (lazy.length === 0) {
  console.error("Telegram's browser client isn't in a lazily loaded chunk");
  failed = true;
}

console.log(`First load: ${first.size} scripts, ${bytes} bytes. Telegram's browser client: ${lazy.join(', ') || 'missing'}.`);
process.exit(failed ? 1 : 0);
