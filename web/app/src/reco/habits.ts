import { numberOr, readStored, writeStored } from './storage';

/** The share of AutoPlay's songs by artists new to the listener, to start with. */
export const DISCOVERY = 0.3;
export const MIN_DISCOVERY = 0.1;
export const MAX_DISCOVERY = 0.5;

/** How far each listen moves the rates: about the last hundred listens count. */
const RATE = 0.02;
const START_NEW = 0.5;
const START_KNOWN = 0.7;
const KEY = 'habits';

const clamp = (x: number, lo: number, hi: number) => Math.min(hi, Math.max(lo, x));

let rates: { fresh: number; known: number } | null = null;
function current() {
  if (!rates) {
    const saved = readStored(KEY) as { new?: unknown; known?: unknown } | null;
    rates = { fresh: clamp(numberOr(saved?.new, START_NEW), 0, 1), known: clamp(numberOr(saved?.known, START_KNOWN), 0, 1) };
  }
  return rates;
}

/**
 * How this listener takes to what the queue offers, learned over every session
 * and kept in this browser: how often they let a song by an artist new to them
 * play, against one they know. Each AutoPlay song moves it a little (RATE), so
 * it follows them as their habits change, and [discovery] turns it into how
 * much new music the queue should bring.
 */
export const ListeningHabits = {
  /** An AutoPlay song by an artist [familiar] or not was let play ([through]) or skipped. */
  observe(familiar: boolean, through: boolean): void {
    const r = current();
    const x = through ? 1 : 0;
    if (familiar) r.known += RATE * (x - r.known);
    else r.fresh += RATE * (x - r.fresh);
    writeStored(KEY, { new: r.fresh, known: r.known });
  },

  /**
   * The share of AutoPlay's songs to bring from artists new to the listener:
   * three in ten to start, less for someone who skips new artists more than
   * known ones, more for someone who lets them play as often.
   */
  discovery(): number {
    const r = current();
    return discoveryFor(r.fresh, r.known);
  },

  reset(): void {
    rates = { fresh: START_NEW, known: START_KNOWN };
  },
};

export function discoveryFor(newRate: number, knownRate: number): number {
  const ratio = (newRate + 0.1) / (knownRate + 0.1);
  const start = (START_NEW + 0.1) / (START_KNOWN + 0.1);
  return clamp((DISCOVERY * ratio) / start, MIN_DISCOVERY, MAX_DISCOVERY);
}
