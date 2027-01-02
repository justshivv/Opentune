import type { LyricLine } from './model';

/**
 * Which of several timed answers fits the song, as the phone's LyricsQuality has it: the order in
 * the settings says whose words are wanted, but one timed unlike what the others agree on is
 * another cut's, however high it stands.
 */

/** Two sources placing their lines this close together, and this evenly, time the song alike. */
const ALIKE_SHIFT_MS = 450;
const ALIKE_SPREAD_MS = 350;
const MIN_MATCHED = 5;

const keyOf = (text: string) => text.toLowerCase().replace(/[^\p{L}\p{N}]/gu, '');
const median = (values: number[]) => {
  const s = [...values].sort((a, b) => a - b);
  const mid = s.length >> 1;
  return s.length % 2 ? s[mid]! : (s[mid - 1]! + s[mid]!) / 2;
};

/** Whether [a] and [b] time the song alike; null when too few lines match to say. */
export function timedAlike(a: readonly LyricLine[], b: readonly LyricLine[]): boolean | null {
  const ref = b.filter((l) => l.text.trim()).map((l) => ({ key: keyOf(l.text), at: l.timeMs }));
  const lines = a.filter((l) => l.text.trim());
  const apart: number[] = [];
  let from = 0;
  for (const line of lines) {
    const key = keyOf(line.text);
    if (key.length < 4) continue;
    // In order, and only a few lines ahead, so a chorus matches its own repeat.
    const hit = ref.slice(from, from + 8).findIndex((r) => r.key === key);
    if (hit < 0) continue;
    apart.push(ref[from + hit]!.at - line.timeMs);
    from += hit + 1;
  }
  if (apart.length < MIN_MATCHED || apart.length * 4 < lines.length) return null;
  const middle = median(apart);
  return Math.abs(middle) <= ALIKE_SHIFT_MS && median(apart.map((d) => Math.abs(d - middle))) <= ALIKE_SPREAD_MS;
}

/** How [mine] stands with the [others]: how many time it alike, and the most that agree with each other on another timing. */
function sides(mine: readonly LyricLine[], others: readonly (readonly LyricLine[])[]) {
  const verdicts = others.map((o) => timedAlike(mine, o));
  const against = others.filter((_, i) => verdicts[i] === false);
  const rival = Math.max(0, ...against.map((a) => against.filter((o) => o === a || timedAlike(a, o) === true).length));
  return { with: verdicts.filter((v) => v === true).length, rival };
}

/** More of the others agree with each other on another timing than agree with [mine]. */
export function mistimed(mine: readonly LyricLine[], others: readonly (readonly LyricLine[])[]): boolean {
  const s = sides(mine, others);
  return s.rival > s.with + 1;
}

/** Another source backs [mine]'s timing up. */
export function confirmed(mine: readonly LyricLine[], others: readonly (readonly LyricLine[])[]): boolean {
  const s = sides(mine, others);
  return s.with > 0 && s.rival <= s.with + 1;
}
