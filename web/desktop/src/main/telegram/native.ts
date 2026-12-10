import { getTdjson } from 'prebuilt-tdlib';
import * as tdl from 'tdl';
import type { TdTransport } from '@opentune/shared/telegram/client';
import { td, type TdObject } from '@opentune/shared/telegram/tdjson';

/**
 * TDLib in the main process: tdl (the Node binding, an N-API addon) over prebuilt-tdlib's
 * libtdjson for this system, the same TDLib (1.8.70) as the phone app. Both are external to
 * the bundle and shipped unpacked from the app's asar (package.json, build.asarUnpack): a
 * native library can't be loaded from inside an archive.
 *
 * tdl's own debug output names every request, codes and passwords included; it's switched
 * off here before tdl loads, and TDLib's log is turned off before any client exists.
 */

export interface TdlibHost {
  /** A new TDLib client; throws when TDLib can't load on this system. */
  create(): TdTransport & { closed: Promise<void> };
}

/** Why TDLib can't run here, or null when it loaded. */
let failure: string | null = null;
let configured = false;

/** The library inside app.asar, as the copy beside it that the system can load. */
export function unpackedPath(path: string): string {
  return path.replace(/([\\/])app\.asar([\\/])/, '$1app.asar.unpacked$2');
}

function load(): void {
  if (configured) return;
  if (failure) throw new Error(failure);
  // tdl uses the `debug` package, which would print requests (phone numbers, codes) under DEBUG=tdl*.
  if (process.env.DEBUG) process.env.DEBUG = process.env.DEBUG.split(',').filter((n) => !/^\s*-?tdl/.test(n) && n.trim() !== '*').join(',');
  try {
    tdl.configure({ tdjson: unpackedPath(getTdjson()), verbosityLevel: 0 });
    for (const request of td.logOff) tdl.execute(request as never);
    configured = true;
  } catch (error) {
    failure =
      error instanceof Error && /not supported/.test(error.message)
        ? `Telegram isn’t available for ${process.platform} on ${process.arch} yet.`
        : 'Telegram’s library didn’t load on this computer.';
    console.warn(`[telegram] TDLib didn't load: ${error instanceof Error ? error.message : String(error)}`);
    throw new Error(failure);
  }
}

/** Why Telegram can't run on this system (no TDLib built for it), or null when it can; loads nothing. */
export function tdlibProblem(): string | null {
  if (failure) return failure;
  try {
    getTdjson();
    return null;
  } catch {
    return `Telegram isn’t available for ${process.platform === 'win32' ? 'Windows' : process.platform} on ${process.arch} yet: there’s no build of Telegram’s library for it.`;
  }
}

export const tdlibHost: TdlibHost = {
  create() {
    load();
    const client = tdl.createBareClient();
    const listeners = new Set<(update: TdObject) => void>();
    client.on('update', (update) => {
      for (const listener of [...listeners]) listener(update as unknown as TdObject);
    });
    // Errors TDLib sends unprompted: not tied to a request, and never carrying what was typed.
    client.on('error', (error) => console.warn(`[telegram] TDLib error: ${error instanceof Error ? error.name : 'unknown'}`));
    const closed = new Promise<void>((resolve) => client.once('close', () => resolve()));
    return {
      invoke: (request) => client.invoke(request as never) as unknown as Promise<TdObject>,
      onUpdate(listener) {
        listeners.add(listener);
        return () => listeners.delete(listener);
      },
      closed,
    };
  },
};
