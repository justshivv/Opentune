import type { LastFmTrack } from '@opentune/shared/bridge';

/**
 * When a song counts as listened to, for Last.fm (LastFmDesktop.start in the Compose app):
 * the seconds of it actually heard, sampled once a second, so a seek forward doesn't count.
 * "Now playing" goes once it plays; the scrobble once half of it, or four minutes, has been
 * heard, and never for a song under 30 seconds. A song started over is a new play.
 */

export interface Sample {
  /** The song's id; null with nothing loaded. */
  id: string | null;
  track: LastFmTrack | null;
  positionS: number;
  playing: boolean;
  /** Unix seconds now. */
  nowS: number;
}

export type ListenAction = { kind: 'nowPlaying'; track: LastFmTrack } | { kind: 'scrobble'; track: LastFmTrack; timestamp: number };

/** Whether [heardS] of a [durationS] song is a listen (LastFmDesktop.isListen). */
export function isListen(heardS: number, durationS: number): boolean {
  if (durationS >= 0.1 && durationS < 30) return false;
  const needed = durationS > 0 ? Math.min(durationS / 2, 240) : 240;
  return heardS >= needed;
}

export class ListenTracker {
  private current: { id: string; track: LastFmTrack; startedAt: number; heard: number; announced: boolean; done: boolean } | null = null;
  private last = 0;

  /** One second's sample; what to tell Last.fm, if anything. */
  step(sample: Sample): ListenAction[] {
    const actions: ListenAction[] = [];
    if (!sample.id || !sample.track || !sample.track.artist.trim() || !sample.track.track.trim()) {
      this.current = null;
      return actions;
    }
    const position = sample.positionS;
    const restarted = this.current?.id === sample.id && position + 2 < this.last && position < 3;
    if (this.current?.id !== sample.id || restarted) {
      this.current = { id: sample.id, track: sample.track, startedAt: Math.floor(sample.nowS), heard: 0, announced: false, done: false };
      this.last = position;
    }
    const listening = this.current;
    if (sample.playing) {
      const step = position - this.last;
      if (step > 0 && step < 3) listening.heard += step;
      if (!listening.announced) {
        listening.announced = true;
        actions.push({ kind: 'nowPlaying', track: listening.track });
      }
      if (!listening.done && isListen(listening.heard, listening.track.durationS ?? 0)) {
        listening.done = true;
        actions.push({ kind: 'scrobble', track: listening.track, timestamp: listening.startedAt });
      }
    }
    this.last = position;
    return actions;
  }
}
