import { describe, expect, it } from 'vitest';
import { isListen, ListenTracker, type Sample } from './lastfmListen';

const SONG = { artist: 'Daft Punk', track: 'Digital Love', album: 'Discovery', durationS: 300 };

function play(tracker: ListenTracker, from: number, seconds: number, extra: Partial<Sample> = {}) {
  const actions = [];
  for (let s = 0; s <= seconds; s++) {
    actions.push(...tracker.step({ id: 'v1', track: SONG, positionS: from + s, playing: true, nowS: 1_700_000_000 + s, ...extra }));
  }
  return actions;
}

describe('Last.fm listens', () => {
  it('counts half the song or four minutes, never a short one', () => {
    expect(isListen(89, 180)).toBe(false);
    expect(isListen(90, 180)).toBe(true);
    expect(isListen(240, 900)).toBe(true);
    expect(isListen(25, 25)).toBe(false);
    expect(isListen(120, 0)).toBe(false);
  });

  it('says now playing once, then scrobbles once at half the song', () => {
    const tracker = new ListenTracker();
    const actions = play(tracker, 0, 160);
    expect(actions.map((a) => a.kind)).toEqual(['nowPlaying', 'scrobble']);
    expect(actions[1]).toMatchObject({ kind: 'scrobble', timestamp: 1_700_000_000 });
  });

  it('doesn’t count a seek forward as heard', () => {
    const tracker = new ListenTracker();
    play(tracker, 0, 10);
    // Jumped to 200 s: only the seconds after it count.
    const after = play(tracker, 200, 20);
    expect(after.some((a) => a.kind === 'scrobble')).toBe(false);
  });

  it('doesn’t count paused time, and a song started over is a new play', () => {
    const tracker = new ListenTracker();
    play(tracker, 0, 5, { playing: false });
    expect(play(tracker, 0, 3).map((a) => a.kind)).toEqual(['nowPlaying']);
    play(tracker, 3, 150);
    // Back to the start: a new play, announced again.
    expect(tracker.step({ id: 'v1', track: SONG, positionS: 0, playing: true, nowS: 1_700_001_000 })).toEqual([{ kind: 'nowPlaying', track: SONG }]);
  });
});
