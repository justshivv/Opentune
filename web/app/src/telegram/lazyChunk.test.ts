import { execFileSync } from 'node:child_process';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { build } from 'vite';
import { afterAll, expect, it } from 'vitest';

/**
 * Builds the web player as Pages does and inspects what a first visit loads
 * (scripts/check-telegram-lazy.mjs, which the Pages workflow also runs): Telegram's browser
 * client must be in a chunk of its own, not in the main entry or anything it imports statically.
 */

const app = fileURLToPath(new URL('../..', import.meta.url));
const out = mkdtempSync(join(tmpdir(), 'neptune-lazy-'));
afterAll(() => rmSync(out, { recursive: true, force: true }));

it('keeps Telegram out of the first load', { timeout: 180_000 }, async () => {
  await build({ root: app, configFile: join(app, 'vite.config.ts'), logLevel: 'silent', build: { outDir: out, emptyOutDir: true } });
  let report = '';
  try {
    report = execFileSync(process.execPath, [join(app, 'scripts/check-telegram-lazy.mjs'), out], { encoding: 'utf8', stdio: 'pipe' });
  } catch (error) {
    const failed = error as { stdout?: string; stderr?: string };
    throw new Error(`${failed.stderr ?? ''}${failed.stdout ?? ''}`);
  }
  expect(report).toMatch(/Telegram's browser client: runtime-[\w-]+\.js/);
});
