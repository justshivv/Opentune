/**
 * Which keyring Electron is told to use on Linux. Chromium picks one from the desktop's name
 * (XDG_CURRENT_DESKTOP) and knows only the big ones: on Sway, Hyprland, i3 and the like it
 * settles on "basic_text", a fixed password that is no keyring, even with gnome-keyring or
 * KWallet's Secret Service running. The sign-in then couldn't be kept and seemed never to
 * have been added. Where Chromium wouldn't look and a session bus is there, it's told to try
 * the Secret Service; with none answering it falls back to basic_text as before, and the
 * vault asks the listener what to do (see vault.ts). Nothing is ever kept in plain text
 * without asking.
 */
export function linuxPasswordStore(env: NodeJS.ProcessEnv, argv: readonly string[]): string | null {
  if (argv.some((a) => a.startsWith('--password-store'))) return null;
  if (!env.DBUS_SESSION_BUS_ADDRESS) return null;
  const desktop = (env.XDG_CURRENT_DESKTOP ?? '').toLowerCase();
  // Chromium finds these itself: KWallet on KDE, the Secret Service on the rest.
  const known = ['kde', 'gnome', 'unity', 'pantheon', 'xfce', 'deepin', 'ukui', 'budgie', 'cinnamon'];
  if (known.some((name) => desktop.split(':').includes(name))) return null;
  return 'gnome-libsecret';
}
