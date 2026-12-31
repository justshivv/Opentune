/**
 * Builds the desktop app into dist/:
 *
 * - dist/renderer: the web player (web/app), built for the app:// origin the window loads.
 * - dist/main/index.cjs and dist/preload/index.cjs: the main process and the preload,
 *   bundled with Vite. Both are CommonJS: Electron runs a sandboxed preload only as a script.
 *
 * `--no-app` skips the web player (for working on the main process alone).
 */
import { execFileSync } from 'node:child_process';
import { copyFileSync, existsSync, mkdirSync, readFileSync, rmSync } from 'node:fs';
import { builtinModules, createRequire } from 'node:module';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { build } from 'vite';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const web = resolve(root, '..');
const withApp = !process.argv.includes('--no-app');

// The public key the app checks its updates with (docs/desktop-updates.md); a build made
// before it's committed carries none, and offers the release page instead of installing.
const updateKeyFile = resolve(web, '..', 'keys', 'desktop-update-ed25519.pem');
const updateKey = existsSync(updateKeyFile) ? readFileSync(updateKeyFile, 'utf8').trim() : '';

// Telegram's native client stays out of the bundle: tdl loads its addon and prebuilt-tdlib
// finds libtdjson relative to their own folders in node_modules (shipped unpacked, see
// package.json build.asarUnpack).
const external = ['electron', 'tdl', 'prebuilt-tdlib', ...builtinModules, ...builtinModules.map((m) => `node:${m}`)];

async function bundle(entry, outDir) {
  rmSync(resolve(root, outDir), { recursive: true, force: true });
  await build({
    configFile: false,
    root,
    logLevel: 'warn',
    resolve: { conditions: ['node'] },
    // NepTune's Discord and Last.fm applications, when the build has them (as the Compose app's
    // DISCORD_APP_ID, LASTFM_API_KEY and LASTFM_API_SECRET).
    define: {
      __DISCORD_APP_ID__: JSON.stringify((process.env.DISCORD_APP_ID ?? '').trim()),
      __LASTFM_API_KEY__: JSON.stringify((process.env.LASTFM_API_KEY ?? '').trim()),
      __LASTFM_API_SECRET__: JSON.stringify((process.env.LASTFM_API_SECRET ?? '').trim()),
      __UPDATE_PUBLIC_KEY__: JSON.stringify(updateKey),
    },
    build: {
      ssr: resolve(root, entry),
      outDir: resolve(root, outDir),
      target: 'node22',
      minify: false,
      sourcemap: false,
      emptyOutDir: true,
      rollupOptions: {
        external,
        output: { format: 'cjs', entryFileNames: 'index.cjs' },
      },
    },
    ssr: { noExternal: true },
  });
}

await bundle('src/main/index.ts', 'dist/main');
await bundle('src/preload/index.ts', 'dist/preload');
// The tray mini player's own preload (src/main/trayPopup.ts), exposing only what it needs.
await bundle('src/preload/popup.ts', 'dist/preload-popup');

// The window's and the tray's icons, into dist/ so they're packed with the app (package.json
// build.files); build/ is only electron-builder's resources folder. See src/main/icons.ts.
mkdirSync(resolve(root, 'dist/icons'), { recursive: true });
for (const file of ['icon.png', 'icon.ico']) copyFileSync(resolve(root, 'build', file), resolve(root, 'dist/icons', file));

if (withApp) {
  rmSync(resolve(root, 'dist/renderer'), { recursive: true, force: true });
  // The web player's own Vite, run by this Node: `pnpm` as a command isn't found on Windows
  // without a shell, and Node's own path needs no lookup.
  const app = resolve(web, 'app');
  const vitePackage = createRequire(resolve(app, 'package.json')).resolve('vite/package.json');
  const vite = resolve(dirname(vitePackage), 'bin/vite.js');
  execFileSync(process.execPath, [vite, 'build', '--outDir', resolve(root, 'dist/renderer'), '--emptyOutDir'], {
    cwd: app,
    stdio: 'inherit',
    env: { ...process.env, OPENTUNE_WEB_BASE: '/', VITE_DESKTOP: '1' },
  });
}
