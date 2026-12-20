import { useEffect, useRef, useState } from 'react';
import { useAddons } from '@/addons/client';
import { useLikeStatus, useSetLiked } from '@/data/music/queries';
import { useLyrics } from '@/lyrics/useLyrics';
import { qualityLabel } from '@/shell/quality';
import { getAudio, usePlayer } from '@/state/player';
import { useUi } from '@/state/ui';
import { trayPopupHost } from '../desktop';
import { isPopupCommand, modeOf, nextMode, type PopupCommand, type PopupState } from './model';

/** How many songs of Up next the popup gets. */
const UP_NEXT_LIMIT = 60;
/** How often the position is sent while playing; the popup carries it forward between. */
const TICK_MS = 1000;

/**
 * The main window's side of the tray mini player (web/desktop/src/main/trayPopup.ts): while it's
 * open, the player's state goes to it on every change and once a second, and its buttons come
 * back here to the same player actions the window's own buttons use. Nothing at all while
 * it's closed, or outside the desktop app.
 */
export function useTrayPopupFeed(): void {
  const host = trayPopupHost();
  const [open, setOpen] = useState(false);
  useEffect(() => (host ? host.onOpen((o) => setOpen(o === true)) : undefined), [host]);

  const player = usePlayer();
  const entry = player.queue[player.index];
  const videoId = player.nowPlaying?.videoId ?? null;
  const lyrics = useLyrics();
  const like = useLikeStatus(open ? videoId : null);
  const setLiked = useSetLiked();
  const upgrading = useAddons((s) => s.checkingVideoId === videoId);
  const addonsOn = useAddons((s) => s.jioSaavn || s.sources.some((a) => a.enabled));
  const liked = like.data === undefined ? null : like.data === 'LIKE';

  // The newest state, for the once-a-second tick and the buttons.
  const latest = useRef<PopupState | null>(null);
  const state: PopupState | null = !open
    ? null
    : {
        song: player.nowPlaying
          ? {
              videoId: player.nowPlaying.videoId,
              title: player.nowPlaying.title,
              artist: player.nowPlaying.artist,
              artworkUrl: player.nowPlaying.artworkUrl,
              durationSec: player.nowPlaying.durationSec || entry?.track.durationSec || 0,
            }
          : null,
        from: entry?.source?.title?.trim() || (entry?.tier === 'autoplay' ? 'AutoPlay' : entry?.tier === 'user' ? 'Your queue' : null),
        playing: player.status === 'playing' || player.status === 'buffering',
        positionSec: getAudio()?.currentTime ?? 0,
        at: Date.now(),
        volume: player.volume,
        muted: player.muted,
        mode: modeOf(player.repeat, player.shuffle),
        autoplay: player.autoplay,
        quality: player.nowPlaying ? qualityLabel(player.nowPlaying.streamInfo, addonsOn && upgrading, player.status) : null,
        liked,
        upNext: player.queue.slice(player.index + 1, player.index + 1 + UP_NEXT_LIMIT).map((e, i) => ({
          index: player.index + 1 + i,
          entryId: e.entryId,
          title: e.track.title,
          artist: e.track.artists.map((a) => a.name).join(', '),
          artworkUrl: e.track.thumbnail,
          durationSec: e.track.durationSec ?? 0,
        })),
        lyrics: lyrics.data
          ? {
              synced: lyrics.data.synced,
              lines: lyrics.data.lines.map((l) => ({
                timeMs: l.timeMs,
                text: l.text,
                words: l.words.map((w) => ({ startMs: w.startMs, endMs: w.endMs, text: w.text })),
              })),
            }
          : null,
        lyricsLoading: lyrics.isLoading,
      };
  latest.current = state;

  useEffect(() => {
    if (state) host?.sendState(state);
  });
  useEffect(() => {
    if (!open || !host) return;
    const timer = setInterval(() => {
      const s = latest.current;
      if (s) host.sendState({ ...s, positionSec: getAudio()?.currentTime ?? s.positionSec, at: Date.now() });
    }, TICK_MS);
    // A seek moves the position at once, not at the next tick.
    const audio = getAudio();
    const seeked = () => {
      const s = latest.current;
      if (s) host.sendState({ ...s, positionSec: audio?.currentTime ?? s.positionSec, at: Date.now() });
    };
    audio?.addEventListener('seeked', seeked);
    return () => {
      clearInterval(timer);
      audio?.removeEventListener('seeked', seeked);
    };
  }, [open, host, player.deck]);

  useEffect(() => {
    if (!host) return;
    return host.onCommand((command) => {
      if (isPopupCommand(command)) run(command, () => latest.current, (videoId, on) => setLiked.mutate({ videoId, liked: on }));
    });
  }, [host, setLiked]);
}

/**
 * The feed as a component of its own that draws nothing, so the player state it follows
 * re-renders only it and not the page around it.
 */
export function TrayPopupFeed(): null {
  useTrayPopupFeed();
  return null;
}

function run(command: PopupCommand, state: () => PopupState | null, like: (videoId: string, on: boolean) => void): void {
  const p = usePlayer.getState();
  switch (command.kind) {
    case 'toggle':
      return p.togglePlay();
    case 'next':
      return p.next();
    case 'previous':
      return p.previous();
    case 'seek':
      return p.seek(Number(command.sec) || 0);
    case 'seekBy':
      return p.seek((getAudio()?.currentTime ?? 0) + (Number(command.sec) || 0));
    case 'mode': {
      const target = nextMode(modeOf(p.repeat, p.shuffle));
      if (target === 'shuffle') {
        if (!p.shuffle) p.toggleShuffle();
        return;
      }
      if (p.shuffle) usePlayer.getState().toggleShuffle();
      // cycleRepeat goes off → all → one → off; step it round to the mode wanted.
      for (let i = 0; i < 3 && usePlayer.getState().repeat !== target; i++) usePlayer.getState().cycleRepeat();
      return;
    }
    case 'like': {
      const s = state();
      if (s?.song) like(s.song.videoId, !(s.liked ?? false));
      return;
    }
    case 'volume':
      if (p.muted && command.value > 0) p.toggleMute();
      return p.setVolume(Math.min(1, Math.max(0, Number(command.value) || 0)));
    case 'mute':
      return p.toggleMute();
    case 'jump':
      return p.jumpTo(command.index);
    case 'remove':
      return p.removeAt(command.index);
    case 'move':
      return p.move(command.from, command.to);
    case 'playNext':
      return p.move(command.index, p.index + 1);
    case 'autoplay':
      return p.setAutoplay(command.on === true);
    case 'showLyrics':
      useUi.setState({ sidePanel: 'lyrics' });
      return;
  }
}
