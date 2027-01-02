import assert from 'node:assert/strict';
import { test } from 'node:test';
import { trayReachable, trayWatched } from './trayHost.ts';

test('the session bus says whether anything shows tray icons', async () => {
  const asked: string[] = [];
  const answers = (by: Record<string, string>) => async (command: string) => {
    asked.push(command);
    return by[command] ?? null;
  };
  assert.equal(await trayWatched(answers({ gdbus: '(true,)' })), true);
  assert.equal(await trayWatched(answers({ busctl: 'b false' })), false);
  assert.equal(await trayWatched(answers({ 'dbus-send': 'method return\n   boolean true' })), true);
  asked.length = 0;
  assert.equal(await trayWatched(answers({})), null);
  assert.deepEqual(asked, ['gdbus', 'busctl', 'dbus-send']);
});

test('only a desktop sure to show no tray ends the app with its window', () => {
  assert.equal(trayReachable(true, { XDG_CURRENT_DESKTOP: 'GNOME' }), true);
  assert.equal(trayReachable(null, { XDG_CURRENT_DESKTOP: 'GNOME' }), true);
  assert.equal(trayReachable(false, { XDG_CURRENT_DESKTOP: 'ubuntu:GNOME' }), false);
  assert.equal(trayReachable(false, { XDG_CURRENT_DESKTOP: 'sway', XDG_SESSION_TYPE: 'wayland' }), false);
  // An older X11 panel draws icons its own way, which the bus knows nothing of.
  assert.equal(trayReachable(false, { XDG_CURRENT_DESKTOP: 'i3', XDG_SESSION_TYPE: 'x11' }), true);
});
