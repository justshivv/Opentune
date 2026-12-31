import assert from 'node:assert/strict';
import { test } from 'node:test';
import { linuxPasswordStore } from './keyring.ts';

const bus = { DBUS_SESSION_BUS_ADDRESS: 'unix:path=/run/user/1000/bus' };

test('a desktop Chromium does not recognise is pointed at the Secret Service', () => {
  assert.equal(linuxPasswordStore({ ...bus, XDG_CURRENT_DESKTOP: 'sway' }, []), 'gnome-libsecret');
  assert.equal(linuxPasswordStore({ ...bus, XDG_CURRENT_DESKTOP: 'Hyprland' }, []), 'gnome-libsecret');
  assert.equal(linuxPasswordStore({ ...bus }, []), 'gnome-libsecret');
});

test('desktops Chromium already handles are left to it', () => {
  assert.equal(linuxPasswordStore({ ...bus, XDG_CURRENT_DESKTOP: 'KDE' }, []), null);
  assert.equal(linuxPasswordStore({ ...bus, XDG_CURRENT_DESKTOP: 'ubuntu:GNOME' }, []), null);
  assert.equal(linuxPasswordStore({ ...bus, XDG_CURRENT_DESKTOP: 'X-Cinnamon' }, []), 'gnome-libsecret');
});

test('a choice made on the command line, or no session bus, is left alone', () => {
  assert.equal(linuxPasswordStore({ ...bus, XDG_CURRENT_DESKTOP: 'sway' }, ['--password-store=basic']), null);
  assert.equal(linuxPasswordStore({ XDG_CURRENT_DESKTOP: 'sway' }, []), null);
});
