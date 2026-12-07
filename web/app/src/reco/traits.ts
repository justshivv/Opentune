import { debounced, numberOr, readStored, writeStored } from './storage';

/**
 * How a song sounds: its tempo, its key, and how much is going on in it.
 * [energy] is 0 (sparse and quiet) to 1 (busy and loud). Any part can be
 * unknown; [reads] counts the stretches of the song it was read from.
 *
 * The phone reads these from the audio it decodes. The web player can't: the
 * stream is YouTube's, played by the browser, and never decoded here. So every
 * song's traits are unknown (null) on the web for now, and everything that
 * uses them (the session's flow, the sound of the listener's taste, smooth
 * steps between songs) comes to 0 and changes nothing. The store is kept,
 * with the same 30-day rule, so a source of traits can fill it later.
 */
export interface SongTraits {
  /** Beats per minute, when the beat was clear. */
  bpm: number | null;
  /** Position on the Camelot wheel, 1..12, when the key was clear. */
  camelot: number | null;
  minor: boolean | null;
  energy: number;
  reads: number;
}

const MAX_READS = 8;

export const traitsOf = (t: Partial<SongTraits> & { energy: number }): SongTraits => ({
  bpm: t.bpm ?? null,
  camelot: t.camelot ?? null,
  minor: t.minor ?? null,
  energy: t.energy,
  reads: t.reads ?? 1,
});

/** Two readings of the same song taken together. */
export function mergeTraits(a: SongTraits, b: SongTraits): SongTraits {
  const n = a.reads + b.reads;
  return {
    bpm: a.bpm == null ? b.bpm : b.bpm == null ? a.bpm : (a.bpm * a.reads + b.bpm * b.reads) / n,
    camelot: a.camelot ?? b.camelot,
    minor: a.minor ?? b.minor,
    energy: (a.energy * a.reads + b.energy * b.reads) / n,
    reads: Math.min(n, MAX_READS),
  };
}

const clamp = (x: number, lo: number, hi: number) => Math.min(hi, Math.max(lo, x));

/**
 * 0..1: how far apart two tempos feel. Half and double time count as close (a
 * song at 70 and one at 140 share a pulse), and 8 % apart already feels like a change.
 */
export function tempoGap(a: number, b: number): number {
  if (a <= 0 || b <= 0) return 0;
  const r = Math.abs(Math.log(a / b));
  const folded = Math.min(r, Math.abs(r - Math.LN2));
  return clamp(folded / 0.25, 0, 1);
}

/** Steps round the Camelot wheel between two keys: 0 the same or relative, 1 a neighbour. */
export function keySteps(a: number, aMinor: boolean, b: number, bMinor: boolean): number {
  const raw = Math.abs(a - b);
  const d = Math.min(raw, 12 - raw);
  return aMinor === bMinor ? d : d === 0 ? 0 : d + 1;
}

/**
 * 0..1: how rough going from [from] to [to] sounds: a tempo jump, a key clash,
 * a drop or jump in energy. Only what's known of both counts; 0 when nothing is.
 */
export function roughness(from: SongTraits | null | undefined, to: SongTraits | null | undefined): number {
  if (!from || !to) return 0;
  let sum = 0;
  let weight = 0;
  if (from.bpm != null && to.bpm != null) {
    sum += tempoGap(from.bpm, to.bpm) * 0.35;
    weight += 0.35;
  }
  if (from.camelot != null && to.camelot != null && from.minor != null && to.minor != null) {
    const steps = keySteps(from.camelot, from.minor, to.camelot, to.minor);
    sum += Math.min(Math.max(0, steps - 1) / 3, 1) * 0.25;
    weight += 0.25;
  }
  sum += Math.min(Math.abs(from.energy - to.energy) / 0.5, 1) * 0.4;
  weight += 0.4;
  return sum / weight;
}

/** A tempo moved into 80..160, so half and double time land together. */
export function foldedBpm(bpm: number): number {
  let b = bpm;
  while (b < 80 && b > 0) b *= 2;
  while (b >= 160) b /= 2;
  return b;
}

/**
 * The listener's taste in sound, from the songs they let play whose traits are
 * known: the tempo and energy they settle on, and how much of it is in minor
 * keys. [fit] says how well a song matches it.
 */
export class SoundTaste {
  /** Songs' worth of listening needed before this says anything. */
  static readonly MIN_WEIGHT = 5;
  /** How much was heard: under MIN_WEIGHT it says nothing. */
  readonly weight: number;
  private readonly energyMean: number;
  private readonly energySpread: number;
  private readonly bpmMean: number | null;
  private readonly minorShare: number | null;

  constructor(heard: readonly (readonly [SongTraits, number])[]) {
    const sumOf = (list: readonly (readonly [SongTraits, number])[], f: (t: SongTraits, w: number) => number) =>
      list.reduce((s, [t, w]) => s + f(t, w), 0);
    this.weight = sumOf(heard, (_, w) => w);
    const w = Math.max(this.weight, 1e-9);
    this.energyMean = sumOf(heard, (t, x) => t.energy * x) / w;
    const variance = sumOf(heard, (t, x) => (t.energy - this.energyMean) ** 2 * x) / w;
    this.energySpread = clamp(Math.sqrt(variance), 0.08, 0.35);
    const timed = heard.filter(([t]) => t.bpm != null);
    const timedWeight = sumOf(timed, (_, x) => x);
    // In logs, so 70 and 140 aren't averaged into 105.
    this.bpmMean =
      timedWeight >= SoundTaste.MIN_WEIGHT ? Math.exp(sumOf(timed, (t, x) => Math.log(foldedBpm(t.bpm!)) * x) / timedWeight) : null;
    const keyed = heard.filter(([t]) => t.minor != null);
    const keyedWeight = sumOf(keyed, (_, x) => x);
    this.minorShare =
      keyedWeight >= SoundTaste.MIN_WEIGHT ? sumOf(keyed, (t, x) => (t.minor ? x : 0)) / keyedWeight : null;
  }

  /** -1..1: how well [t] matches what the listener plays; 0 when either says too little. */
  fit(t: SongTraits | null | undefined): number {
    if (!t || this.weight < SoundTaste.MIN_WEIGHT) return 0;
    let sum = 0;
    let parts = 0;
    const z = Math.abs(t.energy - this.energyMean) / this.energySpread;
    sum += 1 - Math.min(2, z);
    parts += 1;
    if (this.bpmMean != null && t.bpm != null) {
      sum += 1 - 2 * tempoGap(foldedBpm(t.bpm), this.bpmMean);
      parts += 0.6;
    }
    if (this.minorShare != null && t.minor != null) {
      const share = t.minor ? this.minorShare : 1 - this.minorShare;
      sum += (share - 0.5) * 2 * 0.4;
      parts += 0.4;
    }
    return clamp(sum / parts, -1, 1);
  }
}

// ---- The store ---------------------------------------------------------------------

/** How long a song's reading is kept after it was last read or played. */
export const TRAITS_KEEP_MS = 30 * 24 * 60 * 60_000;
const MAX_SONGS = 4_000;
const KEY = 'traits';

interface Kept {
  traits: SongTraits;
  seenAt: number;
}

/** A saved row: [bpm, camelot, minor, energy, reads, seenAt]. */
type Row = [number | null, number | null, boolean | null, number, number, number];

/** The rows saved, those run out left behind. */
export function decodeTraits(saved: unknown, now: number): Map<string, Kept> {
  const out = new Map<string, Kept>();
  if (!saved || typeof saved !== 'object') return out;
  for (const [id, row] of Object.entries(saved as Record<string, unknown>)) {
    if (!id || !Array.isArray(row) || row.length < 6) continue;
    const energy = numberOr(row[3], null);
    const seenAt = numberOr(row[5], null);
    if (energy == null || seenAt == null || now - seenAt >= TRAITS_KEEP_MS) continue;
    const camelot = numberOr(row[1], null);
    out.set(id, {
      traits: {
        bpm: numberOr(row[0], null),
        camelot: camelot != null && camelot >= 1 && camelot <= 12 ? Math.round(camelot) : null,
        minor: typeof row[2] === 'boolean' ? row[2] : null,
        energy: clamp(energy, 0, 1),
        reads: Math.max(1, Math.round(numberOr(row[4], 1))),
      },
      seenAt,
    });
  }
  return out;
}

export function encodeTraits(songs: ReadonlyMap<string, Kept>): Record<string, Row> {
  const out: Record<string, Row> = {};
  for (const [id, { traits: t, seenAt }] of songs) out[id] = [t.bpm, t.camelot, t.minor, t.energy, t.reads, seenAt];
  return out;
}

/**
 * How songs sound, kept in this browser for a while only: a song's reading
 * goes TRAITS_KEEP_MS after it was last read or played, so what's kept follows
 * what the listener plays now and nothing builds up for good. At most
 * MAX_SONGS; the least recently used go first. Nothing on the web fills it yet
 * (see SongTraits); played songs that have a reading are kept longer.
 */
export const SongTraitStore = {
  /** Bumped on every change, so what's built from the store knows when to build again. */
  version: 0,

  /** How [videoId] sounds, if it was read in the last TRAITS_KEEP_MS. */
  get(videoId: string, now = Date.now()): SongTraits | null {
    const all = songs();
    const kept = all.get(videoId);
    if (!kept) return null;
    if (now - kept.seenAt >= TRAITS_KEEP_MS) {
      all.delete(videoId);
      return null;
    }
    // Most recently used last.
    all.delete(videoId);
    all.set(videoId, kept);
    return kept.traits;
  },

  size: (): number => songs().size,

  /** A reading of [videoId], taken together with what was read of it before. */
  add(videoId: string, traits: SongTraits, now = Date.now()): void {
    const all = songs();
    const before = all.get(videoId);
    all.delete(videoId);
    const fresh = before && now - before.seenAt < TRAITS_KEEP_MS ? mergeTraits(before.traits, traits) : traits;
    all.set(videoId, { traits: fresh, seenAt: now });
    while (all.size > MAX_SONGS) all.delete(all.keys().next().value!);
    SongTraitStore.version++;
    save();
  },

  /** [videoId] was played again: its reading is kept another TRAITS_KEEP_MS. */
  touch(videoId: string, now = Date.now()): void {
    const all = songs();
    const kept = all.get(videoId);
    if (!kept || now - kept.seenAt >= TRAITS_KEEP_MS) return;
    all.delete(videoId);
    all.set(videoId, { traits: kept.traits, seenAt: now });
    save();
  },

  clear(): void {
    loaded = new Map();
    SongTraitStore.version++;
  },
};

let loaded: Map<string, Kept> | null = null;
function songs(): Map<string, Kept> {
  loaded ??= decodeTraits(readStored(KEY), Date.now());
  return loaded;
}

const save = debounced(() => {
  const now = Date.now();
  const all = songs();
  for (const [id, kept] of all) if (now - kept.seenAt >= TRAITS_KEEP_MS) all.delete(id);
  writeStored(KEY, encodeTraits(all));
}, 2_000);
