import { useEffect, useRef, useState } from 'react';
import { seekRemote, useControlling } from '@/connect/connect';
import { positionAt } from '@/connect/session';
import { lengthSec } from '@/connect/shown';
import { getAudio, positionNow, resumePosition, usePlayer } from '@/state/player';

export function clock(seconds: number): string {
  if (!Number.isFinite(seconds) || seconds < 0) return '0:00';
  const s = Math.floor(seconds);
  return `${Math.floor(s / 60)}:${String(s % 60).padStart(2, '0')}`;
}

const DRAW_MS = 250;

/**
 * A seek line drawn from the media clock while playing, by writing `--progress`
 * on the bar and the times into their spans: no React state, so nothing
 * re-renders. Four times a second is plenty for a line that crosses in minutes;
 * every frame only while it's dragged. Drawing it every frame all song long kept
 * the graphics card busy, which a game running beside it felt. Pressing or dragging on the scrubber seeks on release.
 * Shared by the LCD and the full-screen player. While the person's other
 * device is the one playing (Connect), the line follows and seeks that one.
 */
export function useScrubber() {
  const bar = useRef<HTMLDivElement>(null);
  const elapsed = useRef<HTMLSpanElement>(null);
  const remaining = useRef<HTMLSpanElement>(null);
  const status = usePlayer((s) => s.status);
  const deck = usePlayer((s) => s.deck);
  const restoredDuration = usePlayer((s) => s.nowPlaying?.durationSec ?? 0);
  const seek = usePlayer((s) => s.seek);
  // Where a drag is, as a fraction of the line: read by the drawing loop, so a pointer move
  // doesn't re-render or restart the loop. Only the start and end of a drag are state.
  const drag = useRef<number | null>(null);
  const [dragging, setDragging] = useState(false);
  const remote = useControlling();
  const remoteRef = useRef(remote);
  remoteRef.current = remote;
  const far = !!remote;

  // The other device's position, counted on from its last report.
  useEffect(() => {
    const element = bar.current;
    if (!far || !element) return;
    let frame = 0;
    let timer = 0;
    const draw = () => {
      const d = remoteRef.current;
      if (!d) return;
      const duration = lengthSec(d.state?.track?.length);
      const time = drag.current !== null ? drag.current * duration : Math.min(positionAt(d, Date.now()) / 1000, duration || Infinity);
      element.style.setProperty('--progress', String(duration > 0 ? Math.min(1, Math.max(0, time / duration)) : 0));
      if (elapsed.current) elapsed.current.textContent = clock(time);
      if (remaining.current) remaining.current.textContent = `-${clock(duration - time)}`;
      if (drag.current !== null) frame = requestAnimationFrame(draw);
      else timer = window.setTimeout(draw, DRAW_MS);
    };
    draw();
    return () => {
      cancelAnimationFrame(frame);
      clearTimeout(timer);
    };
  }, [far, dragging]);

  useEffect(() => {
    if (far) return;
    const audio = getAudio();
    const element = bar.current;
    if (!element) return;
    if (!audio) {
      // A queue restored from the last visit: where it was left, until Play loads it.
      const time = resumePosition();
      element.style.setProperty('--progress', String(restoredDuration > 0 ? Math.min(1, time / restoredDuration) : 0));
      if (elapsed.current) elapsed.current.textContent = clock(time);
      if (remaining.current) remaining.current.textContent = `-${clock(restoredDuration - time)}`;
      return;
    }
    let frame = 0;
    let timer = 0;
    const draw = () => {
      // One loop at a time: each seek used to start another beside it.
      cancelAnimationFrame(frame);
      clearTimeout(timer);
      const duration = audio.duration;
      const time = drag.current !== null && Number.isFinite(duration) ? drag.current * duration : positionNow();
      const fraction = duration > 0 ? time / duration : 0;
      element.style.setProperty('--progress', String(Math.min(1, Math.max(0, fraction))));
      if (elapsed.current) elapsed.current.textContent = clock(time);
      if (remaining.current) remaining.current.textContent = `-${clock((duration || 0) - time)}`;
      if (drag.current !== null) frame = requestAnimationFrame(draw);
      else if (!audio.paused) timer = window.setTimeout(draw, DRAW_MS);
    };
    draw();
    const onSeeked = () => draw();
    audio.addEventListener('seeked', onSeeked);
    return () => {
      cancelAnimationFrame(frame);
      clearTimeout(timer);
      audio.removeEventListener('seeked', onSeeked);
    };
  }, [status, deck, dragging, restoredDuration, far]);

  const fractionAt = (event: React.PointerEvent<HTMLElement>) => {
    const rect = event.currentTarget.getBoundingClientRect();
    return Math.min(1, Math.max(0, (event.clientX - rect.left) / rect.width));
  };

  const handlers = {
    onPointerDown: (e: React.PointerEvent<HTMLElement>) => {
      if (!getAudio() && !remoteRef.current) return;
      e.currentTarget.setPointerCapture(e.pointerId);
      drag.current = fractionAt(e);
      setDragging(true);
    },
    onPointerMove: (e: React.PointerEvent<HTMLElement>) => {
      if (drag.current !== null) drag.current = fractionAt(e);
    },
    onPointerUp: (e: React.PointerEvent<HTMLElement>) => {
      if (drag.current === null) return;
      drag.current = null;
      setDragging(false);
      const d = remoteRef.current;
      if (d) {
        // Without the song's length a click has no place to go: it went to 0:00 and restarted the song.
        const length = lengthSec(d.state?.track?.length);
        if (length > 0) seekRemote(fractionAt(e) * length * 1000);
        return;
      }
      const audio = getAudio();
      if (audio && Number.isFinite(audio.duration)) seek(fractionAt(e) * audio.duration);
    },
    onPointerCancel: () => {
      drag.current = null;
      setDragging(false);
    },
  };

  return { bar, elapsed, remaining, dragging, handlers };
}

