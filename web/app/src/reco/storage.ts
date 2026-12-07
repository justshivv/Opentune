/**
 * What the engine learns is kept in this browser's localStorage only, under
 * `opentune:reco:*`. Storage can be full, blocked or missing (a private
 * window, a test): then it's kept for this visit only.
 */

export function readStored(key: string): unknown {
  try {
    const raw = localStorage.getItem(`opentune:reco:${key}`);
    return raw == null ? null : (JSON.parse(raw) as unknown);
  } catch {
    return null;
  }
}

export function writeStored(key: string, value: unknown): void {
  try {
    localStorage.setItem(`opentune:reco:${key}`, JSON.stringify(value));
  } catch {
    /* Kept for this visit only. */
  }
}

const finite = (x: unknown): x is number => typeof x === 'number' && Number.isFinite(x);
export const numberOr = <T>(x: unknown, otherwise: T): number | T => (finite(x) ? x : otherwise);

/** Writes [save]'s value a moment after the last change, so a burst of changes is one write. */
export function debounced(save: () => void, ms: number): () => void {
  let timer: ReturnType<typeof setTimeout> | null = null;
  return () => {
    if (timer) return;
    timer = setTimeout(() => {
      timer = null;
      save();
    }, ms);
  };
}
