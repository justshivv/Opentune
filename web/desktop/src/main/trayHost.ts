import { execFile } from 'node:child_process';

/**
 * Whether this Linux desktop shows tray icons. Electron makes its tray without complaint where
 * nothing draws one (a stock GNOME), and a window hidden to it is out of reach while the music
 * plays on. Every desktop that draws them today owns the name below on the session bus; older
 * X11 panels draw them another way, which can't be asked about from here.
 */
const WATCHER = 'org.kde.StatusNotifierWatcher';
const BUS = 'org.freedesktop.DBus';

const ASK: readonly [string, readonly string[]][] = [
  ['gdbus', ['call', '--session', '--dest', BUS, '--object-path', '/org/freedesktop/DBus', '--method', `${BUS}.NameHasOwner`, WATCHER]],
  ['busctl', ['--user', 'call', BUS, '/org/freedesktop/DBus', BUS, 'NameHasOwner', 's', WATCHER]],
  ['dbus-send', ['--session', '--print-reply', `--dest=${BUS}`, '/org/freedesktop/DBus', `${BUS}.NameHasOwner`, `string:${WATCHER}`]],
];

const run = (command: string, args: readonly string[]): Promise<string | null> =>
  new Promise((resolve) => {
    execFile(command, [...args], { timeout: 2000 }, (error, stdout) => resolve(error ? null : stdout));
  });

/** True or false as the session bus says; null when it couldn't be asked. */
export async function trayWatched(ask = run): Promise<boolean | null> {
  for (const [command, args] of ASK) {
    const answer = /\b(true|false)\b/.exec((await ask(command, args)) ?? '');
    if (answer) return answer[1] === 'true';
  }
  return null;
}

/** Whether a window closed now can be got back from the tray. Only a sure "no" says otherwise. */
export function trayReachable(watched: boolean | null, env: NodeJS.ProcessEnv): boolean {
  if (watched !== false) return true;
  const desktop = (env.XDG_CURRENT_DESKTOP ?? '').toLowerCase().split(':');
  return env.XDG_SESSION_TYPE !== 'wayland' && !env.WAYLAND_DISPLAY && !desktop.includes('gnome');
}
