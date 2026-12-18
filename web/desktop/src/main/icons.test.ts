import assert from 'node:assert/strict';
import { existsSync, readFileSync } from 'node:fs';
import { dirname, join, relative, resolve } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { ICON_FILES, iconPath } from './icons.ts';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..', '..');
const mainDir = join(root, 'dist', 'main');

test('the tray uses the .ico on Windows and the PNG elsewhere', () => {
  assert.equal(iconPath(mainDir, 'tray', 'win32'), join(root, 'dist', 'icons', 'icon.ico'));
  assert.equal(iconPath(mainDir, 'tray', 'darwin'), join(root, 'dist', 'icons', 'icon.png'));
  assert.equal(iconPath(mainDir, 'window', 'win32'), join(root, 'dist', 'icons', 'icon.png'));
});

test('every icon the app opens is inside what gets packed', () => {
  const files: string[] = JSON.parse(readFileSync(join(root, 'package.json'), 'utf8')).build.files;
  assert.ok(files.includes('dist/**'));
  for (const kind of ['window', 'tray'] as const) {
    for (const platform of ['win32', 'darwin', 'linux'] as const) {
      const path = relative(root, iconPath(mainDir, kind, platform)).split('\\').join('/');
      assert.ok(path.startsWith('dist/'), `${kind} icon on ${platform} is at ${path}, which isn't packed`);
      assert.ok(ICON_FILES.some((f) => path.endsWith(`/${f}`)), `${path} isn't one of the icons the build copies`);
    }
  }
});

test('the icons the build copies are there to copy', () => {
  for (const f of ICON_FILES) assert.ok(existsSync(join(root, 'build', f)), `build/${f} is missing`);
});
