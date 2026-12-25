import { useEffect, useRef, useState } from 'react';
import { useAddons } from '@/addons/client';
import { moveQueuedRemote, playQueuedRemote, removeQueuedRemote, toggleRemoteAutoplay, useConnect, useControlling } from '@/connect/connect';
import { controllingOf, meant, positionAt, type Device } from '@/connect/session';
import { lengthSec, useShownNowPlaying } from '@/connect/shown';
import { useLikeStatus, useSetLiked } from '@/data/music/queries';
import { useLyrics } from '@/lyrics/useLyrics';
import { qualityLabel } from '@/shell/quality';
import { getAudio, usePlayer } from '@/state/player';
import { useUi } from '@/state/ui';
import { trayPopupHost } from '../desktop';
import { isPopupCommand, modeOf, nextMode, stepsTo, type PopupCommand, type PopupState } from './model';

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
  // Another of the person's devices playing (Connect): the card shows and controls that one,
  // as the player bar does; the play, skip, seek, shuffle and repeat actions already go there.
  const remote = useControlling();
  const shown = useShownNowPlaying();
  const entry = remote ? undefined : player.queue[player.index];
  const videoId = shown?.videoId || null;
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
        song: shown
          ? {
              videoId: shown.videoId,
              title: shown.title,
              artist: shown.artist,
              artworkUrl: shown.artworkUrl,
              durationSec: shown.durationSec || entry?.track.durationSec || 0,
            }
          : null,
        from: entry?.source?.title?.trim() || (entry?.tier === 'autoplay' ? 'AutoPlay' : entry?.tier === 'user' ? 'Your queue' : null),
        remote: remote?.name ?? null,
        playing: remote ? meant(remote.state) : player.status === 'playing' || player.status === 'buffering',
        positionSec: positionNow(remote),
        at: Date.now(),
        volume: remote ? (remote.state?.volume ?? 1) : player.volume,
        muted: remote ? false : player.muted,
        mode: remote ? modeOf(asRepeat(remote.state?.repeat), !!remote.state?.shuffle) : modeOf(player.repeat, player.shuffle),
        autoplay: remote ? !!remote.state?.autoplay : player.autoplay,
        quality: remote
          ? remote.state?.quality
            ? { text: remote.state.quality, lossless: /lossless/i.test(remote.state.quality) }
            : null
          : player.nowPlaying
            ? qualityLabel(player.nowPlaying.streamInfo, addonsOn && upgrading, player.status)
            : null,
        liked,
        // The other device's queue as it last sent it; changes to it go there (as in RemoteUpNext).
        upNext: remote
          ? (remote.state?.queue ?? []).slice(0, UP_NEXT_LIMIT).map((t, i) => ({
              index: i,
              entryId: `${i}:${t.id}`,
              title: t.title,
              artist: t.artist ?? '',
              artworkUrl: t.thumb ?? null,
              durationSec: lengthSec(t.length),
            }))
          : player.queue.slice(player.index + 1, player.index + 1 + UP_NEXT_LIMIT).map((e, i) => ({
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
      if (s) host.sendState({ ...s, positionSec: positionNow(controlling()), at: Date.now() });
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

/** The device this player controls now (Connect), or null when the music is here. */
const controlling = (): Device | null => controllingOf(useConnect.getState().view);

/** Where the song is, in seconds: the other device's, counted on from its last report, or this player's. */
function positionNow(remote: Device | null): number {
  return remote ? positionAt(remote, Date.now()) / 1000 : (getAudio()?.currentTime ?? 0);
}

const asRepeat = (r: string | undefined): 'off' | 'all' | 'one' => (r === 'all' || r === 'one' ? r : 'off');

/** Commands for this player's own volume: left alone while another device plays, whose volume is its own. */
const LOCAL_ONLY = new Set<PopupCommand['kind']>(['volume', 'mute']);

/** Up next's buttons for the other device's queue, sent there as the app's own Up next does. */
function runRemote(command: PopupCommand, remote: Device): boolean {
  const queue = remote.state?.queue ?? [];
  const at = 'index' in command ? command.index : 'from' in command ? command.from : -1;
  const track = queue[at];
  switch (command.kind) {
    case 'jump':
      if (track) playQueuedRemote(at, track);
      return true;
    case 'remove':
      if (track) removeQueuedRemote(at, track);
      return true;
    case 'move':
      if (track && command.to >= 0 && command.to < queue.length) moveQueuedRemote(at, command.to, track);
      return true;
    case 'playNext':
      if (track && at > 0) moveQueuedRemote(at, 0, track);
      return true;
    case 'autoplay':
      if (!!remote.state?.autoplay !== (command.on === true)) toggleRemoteAutoplay();
      return true;
    default:
      return false;
  }
}

function run(command: PopupCommand, state: () => PopupState | null, like: (videoId: string, on: boolean) => void): void {
  const p = usePlayer.getState();
  const remote = controlling();
  if (remote && (LOCAL_ONLY.has(command.kind) || runRemote(command, remote))) return;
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
      return p.seek(Math.max(0, positionNow(remote) + (Number(command.sec) || 0)));
    case 'mode': {
      // From the repeat and shuffle of whichever device plays; the actions go there too.
      const repeat = remote ? asRepeat(remote.state?.repeat) : p.repeat;
      const shuffle = remote ? !!remote.state?.shuffle : p.shuffle;
      const target = nextMode(modeOf(repeat, shuffle));
      if (target === 'shuffle') {
        if (!shuffle) p.toggleShuffle();
        return;
      }
      if (shuffle) p.toggleShuffle();
      // cycleRepeat goes off → all → one → off; press it as often as it takes.
      for (let i = 0; i < stepsTo(repeat, target); i++) p.cycleRepeat();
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
