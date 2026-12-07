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
import { rmSync } from 'node:fs';
import { builtinModules } from 'node:module';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { build } from 'vite';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const web = resolve(root, '..');
const withApp = !process.argv.includes('--no-app');

const external = ['electron', ...builtinModules, ...builtinModules.map((m) => `node:${m}`)];

async function bundle(entry, outDir) {
  rmSync(resolve(root, outDir), { recursive: true, force: true });
  await build({
    configFile: false,
    root,
    logLevel: 'warn',
    resolve: { conditions: ['node'] },
    // NepTune's Discord application, when the build has one (as the Compose app's DISCORD_APP_ID).
    define: { __DISCORD_APP_ID__: JSON.stringify((process.env.DISCORD_APP_ID ?? '').trim()) },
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

if (withApp) {
  rmSync(resolve(root, 'dist/renderer'), { recursive: true, force: true });
  execFileSync('pnpm', ['--filter', '@opentune/app', 'exec', 'vite', 'build', '--outDir', resolve(root, 'dist/renderer'), '--emptyOutDir'], {
    cwd: web,
    stdio: 'inherit',
    env: { ...process.env, OPENTUNE_WEB_BASE: '/', VITE_DESKTOP: '1' },
  });
}
