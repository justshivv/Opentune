import { Maximize, MonitorSmartphone, Minimize, X } from 'lucide-react';
import { useControlling } from '@/connect/connect';
import { meant } from '@/connect/session';
import { DevicesPanel } from '@/connect/DevicesPanel';
import { RemoteUpNext } from '@/connect/RemoteUpNext';
import { useShownNowPlaying } from '@/connect/shown';
import { useEffect, useLayoutEffect, useRef, useState, useSyncExternalStore } from 'react';
import { useLocation } from 'react-router';
import {
  BackwardIcon,
  ForwardIcon,
  LyricsActiveIcon,
  LyricsIcon,
  RepeatIcon,
  RepeatOneIcon,
  ShuffleIcon,
  UpNextIcon,
} from '@/components/icons/Transport';
import { ExplicitBadge } from '@/components/music/ExplicitBadge';
import { FavoriteButton } from '@/components/music/FavoriteButton';
import { albumHref } from '@/components/music/links';
import { MotionArtwork } from '@/components/music/MotionArtwork';
import { VideoSurface } from '@/components/music/VideoSurface';
import { useTrackMotion } from '@/data/apple/motionArt';
import { sizedArtwork } from '@/lib/artwork';
import { useLyrics } from '@/lyrics/useLyrics';
import { usePlayer } from '@/state/player';
import { useUi } from '@/state/ui';
import { useHasVideo, useVideo } from '@/state/video';
import { Credits, PageLink, pageLink } from './Lcd';
import { LyricsPanel } from './LyricsPanel';
import { MeshBackdrop } from './MeshBackdrop';
import { albumPageFor } from './nowPlayingLinks';
import { UpNext } from './UpNext';
import { useAppearance } from '@/state/appearance';
import { useArtworkColor } from '@/lib/artworkColor';
import { QualityLabel, RemoteQualityLabel } from './QualityLabel';
import { useScrubber } from './useScrubber';
import { MorphPlayButton } from './MorphPlayButton';
import { morphPlayer } from './playerMorph';

function useBrowserFullScreen(): boolean {
  return useSyncExternalStore(
    (onChange) => {
      document.addEventListener('fullscreenchange', onChange);
      return () => document.removeEventListener('fullscreenchange', onChange);
    },
    () => document.fullscreenElement !== null,
  );
}

/**
 * The seek line under the track's names: thicker on hover, with the times
 * beneath its ends. The played part waves and travels while music plays and
 * lies flat again when it stops, as the app's seek bar does.
 */
function Scrubber() {
  const { bar, elapsed, remaining, dragging, handlers } = useScrubber();
  const remote = useControlling();
  const playing = usePlayer((s) => s.status === 'playing') || !!remote?.state?.playing;
  return (
    <div className="group/scrub mt-3.5" data-dragging={dragging || undefined} data-no-swipe data-morph-fade>
      {/* A taller hit area than the line it carries. */}
      <div className="flex h-4 cursor-pointer touch-none items-center" {...handlers}>
        <div ref={bar} className="ot-wave [--progress:0]" data-wavy={(playing && !dragging) || undefined} data-dragging={dragging || undefined} aria-hidden="true">
          <span className="ot-wave-rest" />
          <span className="ot-wave-flat" />
          <span className="ot-wave-line" />
        </div>
      </div>
      <div className="ot-quality-row">
        <span ref={elapsed} />
        {remote ? <RemoteQualityLabel text={remote.state?.quality ?? null} /> : <QualityLabel />}
        <span ref={remaining} />
      </div>
    </div>
  );
}

const transportButton =
  'grid place-items-center rounded-full transition-[background-color,scale] duration-100 ease-in enabled:hover:bg-quinary enabled:active:scale-90 disabled:opacity-40';
// Shuffle and repeat, when on: full white on a soft fill with a dot under it (.ot-toggle); red would clash with the mesh.
const toggle = `${transportButton} ot-toggle size-9 text-tertiary aria-pressed:text-primary`;
const skip = `${transportButton} size-12 text-primary`;

/** Shuffle, previous, play/pause, next, repeat. No volume: the pill keeps that. */
function Transport() {
  // The person's other device playing (Connect): the buttons act there (state/player.ts sends them).
  const remote = useControlling();
  const hasTrack = usePlayer((s) => s.nowPlaying !== null) || !!remote;
  const playingHere = usePlayer((s) => s.status === 'playing' || s.status === 'buffering');
  const playing = remote ? meant(remote.state) : playingHere;
  const buffering = usePlayer((s) => s.status === 'buffering' || s.status === 'loading') && !remote;
  const hasNext = usePlayer((s) => s.index + 1 < s.queue.length || s.repeat !== 'off' || (s.autoplay && s.index >= 0)) || !!remote;
  const localShuffle = usePlayer((s) => s.shuffle);
  const localRepeat = usePlayer((s) => s.repeat);
  const shuffle = remote ? !!remote.state?.shuffle : localShuffle;
  const repeat = remote ? (remote.state?.repeat ?? 'off') : localRepeat;
  const { togglePlay, next, previous, toggleShuffle, cycleRepeat } = usePlayer.getState();

  return (
    <div className="mx-auto mt-[clamp(8px,1.6vh,16px)] mb-0 flex h-17 w-[min(100%,315px)] items-center justify-between" data-morph-fade>
      <button className={toggle} aria-label="Shuffle" aria-pressed={shuffle} onClick={toggleShuffle}>
        <ShuffleIcon size={30} />
      </button>
      <button className={skip} disabled={!hasTrack} aria-label="Previous" onClick={previous}>
        <BackwardIcon size={40} />
      </button>
      <MorphPlayButton playing={playing} buffering={buffering} disabled={!hasTrack} onClick={togglePlay} />
      <button className={skip} disabled={!hasTrack || !hasNext} aria-label="Next" onClick={next}>
        <ForwardIcon size={40} />
      </button>
      <button
        className={toggle}
        aria-label={repeat === 'one' ? 'Repeat one' : repeat === 'all' ? 'Repeat all' : 'Repeat'}
        aria-pressed={repeat !== 'off'}
        onClick={cycleRepeat}
      >
        {repeat === 'one' ? <RepeatOneIcon size={30} /> : <RepeatIcon size={30} />}
      </button>
    </div>
  );
}

// Close, browser full screen, and the column toggles, in the corners.
const chrome =
  'absolute z-1 grid size-8 place-items-center rounded-full text-secondary transition-[background-color,color] duration-100 ease-in hover:bg-quinary hover:text-primary';
const artworkLayer = 'absolute inset-0 size-full rounded-[inherit] object-cover opacity-0 transition-opacity duration-300 ease-out';

/** How long the pointer can rest before a playing music video hides its controls. */
const IDLE_MS = 3000;

/**
 * The full-screen player (report §7): the artwork on the left with the
 * track's names, the seek line and the transport under it; the lyrics, the
 * same am-lyrics panel as the side panel's, on the right; all over a mesh
 * gradient of the artwork's colours. Without lyrics, the artwork column sits
 * in the middle on its own, as Apple's does.
 *
 * A music video plays as Apple's do: on its own, it fills the window with
 * the names and transport over its foot, fading out while the pointer rests;
 * beside the lyrics or Up Next, it takes the artwork's place at 16:9.
 */
export function FullScreenPlayer({ closing = false, onClosed }: { closing?: boolean; onClosed?: () => void }) {
  // Another of the person's devices playing (Connect): this player shows that one, the same way.
  const remote = useControlling();
  const nowPlaying = useShownNowPlaying();
  const appearance = useAppearance();
  const coverColor = useArtworkColor(nowPlaying?.artworkUrl);
  // The queue's row for what's playing: it carries the album and each artist's channel.
  const localTrack = usePlayer((s) => {
    const entry = s.queue[s.index]?.track;
    return entry && entry.videoId === s.nowPlaying?.videoId ? entry : null;
  });
  const track = remote ? null : localTrack;
  // Apple's animated sleeve over the cover, as the phone's now-playing shows it.
  const motion = useTrackMotion(nowPlaying?.title, nowPlaying?.artist, track?.album?.name);
  const { pathname } = useLocation();
  const openedAt = useRef(pathname);
  const playingHere = usePlayer((s) => s.status === 'playing' || s.status === 'buffering');
  const playing = remote ? meant(remote.state) : playingHere;
  const setFullScreen = useUi((s) => s.setFullScreen);
  const lyrics = useLyrics();
  // A music video plays only where the music does.
  const video = useHasVideo(remote ? undefined : nowPlaying?.videoId);
  // The right-hand column: the lyrics, Up Next, or nothing. Lyrics toggle bottom left, Up Next bottom right.
  // A music video opens on its own, without the lyrics.
  const [panel, setPanel] = useState<'lyrics' | 'queue' | 'devices' | null>(() =>
    appearance.playerStyle === 'lyrics-first' && !(nowPlaying && useVideo.getState().videoId === nowPlaying.videoId) ? 'lyrics' : null,
  );
  // Once the listener picks a column, a video arriving late doesn't take it away.
  const picked = useRef(false);
  const [idle, setIdle] = useState(false);
  const idleTimer = useRef<ReturnType<typeof setTimeout> | null>(null);
  const browserFullScreen = useBrowserFullScreen();
  const close = useRef<HTMLButtonElement>(null);
  // Whether this player put the page in the browser's full screen, so closing it leaves it again.
  const enteredBrowserFullScreen = useRef(false);
  const root = useRef<HTMLDivElement>(null);
  const cover = useRef<HTMLDivElement>(null);
  // A touch drag down on the sheet: where it started and how far it has gone.
  const drag = useRef<{ id: number; y: number; dy: number } | null>(null);
  const pulled = useRef(0);

  // Opens out of the mini player, and folds back into it on close.
  useLayoutEffect(() => {
    const el = root.current;
    if (!el) {
      if (closing) onClosed?.();
      return;
    }
    const done = morphPlayer(el, cover.current, !closing, pulled.current);
    el.style.translate = '';
    pulled.current = 0;
    // A close cut short by opening again rejects, and leaves the player up.
    done.then(() => closing && onClosed?.(), () => undefined);
  }, [closing]);

  const isPanel = (target: EventTarget) =>
    !!(target as HTMLElement).closest('button, a, input, [data-no-swipe], [aria-label="Lyrics"], [aria-label="Up Next"], [aria-label="Devices"]');
  const dragStart = (e: React.PointerEvent<HTMLDivElement>) => {
    wake();
    if (e.pointerType !== 'touch' || closing || isPanel(e.target)) return;
    drag.current = { id: e.pointerId, y: e.clientY, dy: 0 };
  };
  const dragMove = (e: React.PointerEvent<HTMLDivElement>) => {
    wake();
    const d = drag.current;
    if (!d || d.id !== e.pointerId || !root.current) return;
    d.dy = Math.max(0, e.clientY - d.y);
    if (d.dy > 8 && !root.current.hasPointerCapture(e.pointerId)) root.current.setPointerCapture(e.pointerId);
    root.current.dataset.dragging = '';
    root.current.style.translate = `0 ${d.dy}px`;
  };
  const dragEnd = (e: React.PointerEvent<HTMLDivElement>) => {
    const d = drag.current;
    const el = root.current;
    if (!d || d.id !== e.pointerId || !el) return;
    drag.current = null;
    delete el.dataset.dragging;
    if (d.dy > Math.min(140, innerHeight * 0.18)) {
      pulled.current = d.dy;
      setFullScreen(false);
      return;
    }
    // Not far enough: it springs back up.
    el.dataset.settling = '';
    el.style.translate = '';
    setTimeout(() => delete el.dataset.settling, 340);
  };

  // The lyrics column is there while lyrics are on and there are lyrics, or might be.
  const hasLyrics = !!lyrics.data || (lyrics.isPending && lyrics.fetchStatus !== 'idle');
  const showLyrics = panel === 'lyrics' && hasLyrics;
  const showQueue = panel === 'queue';
  const showDevices = panel === 'devices';
  const togglePanel = (p: 'lyrics' | 'queue' | 'devices') => {
    picked.current = true;
    setPanel((on) => (on === p ? null : p));
  };

  useEffect(() => {
    if (video && !picked.current) setPanel(null);
  }, [video]);

  const wake = () => {
    setIdle(false);
    if (idleTimer.current) clearTimeout(idleTimer.current);
    idleTimer.current = setTimeout(() => setIdle(true), IDLE_MS);
  };
  useEffect(() => {
    wake();
    return () => {
      if (idleTimer.current) clearTimeout(idleTimer.current);
    };
  }, []);

  useEffect(() => {
    const opener = document.activeElement as HTMLElement | null;
    close.current?.focus({ preventScroll: true });
    return () => {
      if (enteredBrowserFullScreen.current && document.fullscreenElement) void document.exitFullscreen();
      opener?.focus({ preventScroll: true });
    };
  }, []);

  // A title, artist or album link went somewhere: get out of the way so the page shows.
  useEffect(() => {
    if (pathname !== openedAt.current) setFullScreen(false);
  }, [pathname, setFullScreen]);

  // Nothing left to show once the queue ends.
  useEffect(() => {
    if (!nowPlaying) setFullScreen(false);
  }, [nowPlaying, setFullScreen]);

  const toggleBrowserFullScreen = () => {
    if (document.fullscreenElement) {
      void document.exitFullscreen();
    } else {
      // The whole page, not this overlay: menus and dialogs portal to <body> and must stay visible.
      void document.documentElement.requestFullscreen().then(
        () => (enteredBrowserFullScreen.current = true),
        () => undefined,
      );
    }
  };

  if (!nowPlaying) return null;
  const { videoId, title, artist } = nowPlaying;
  const album = track?.album ?? null;
  // With a right-hand column; on narrow windows that column fills the screen and the controls sit under it, without the artwork.
  const column = showLyrics || showQueue || showDevices;
  // A music video on its own fills the window.
  const theater = video && !column;
  // ...and hides the controls and the pointer while it plays undisturbed.
  const hidden = theater && playing && idle ? ' pointer-events-none opacity-0' : '';
  const corner = `${chrome} transition-[background-color,color,opacity] duration-300${hidden}`;

  return (
    <div
      // Over everything but menus and dialogs, which portal above it. The on-dark colours come from tokens.css (data-full-screen).
      // --art, the artwork's side: Apple's 461px at 1440px wide, and never taller than the screen leaves room for.
      ref={root}
      className={`fixed inset-0 z-[calc(var(--z-contextual-menus)-2)] isolate overflow-hidden text-primary [--art:min(32vw,calc(100dvh-330px),720px)] max-md:[--art:min(84vw,calc(100dvh-330px),420px)] ${closing ? 'pointer-events-none' : ''}`}
      role="dialog"
      aria-modal="true"
      aria-label="Now Playing"
      data-full-screen
      data-player-style={appearance.playerStyle}
      data-paused={!playing || undefined}
      onPointerMove={dragMove}
      onPointerDown={dragStart}
      onPointerUp={dragEnd}
      onPointerCancel={dragEnd}
      onKeyDown={wake}
      style={theater && playing && idle ? { cursor: 'none' } : undefined}
    >
      {appearance.playerBackground === 'mesh'
        ? <MeshBackdrop artworkUrl={nowPlaying.artworkUrl} playing={playing && appearance.motion} />
        : <div className={`ot-player-backdrop ot-${appearance.playerBackground}`} style={{ '--cover-color': coverColor?.background ?? '#463231' } as React.CSSProperties} aria-hidden="true" />}
      <div className="ot-playing-from" data-morph-fade>
        {remote ? <>Playing on<br /><strong>{remote.name || 'another device'}</strong></> : <>Playing from<br /><strong>NepTune</strong></>}
      </div>
      {theater && (
        <div className="absolute inset-0 animate-fade-in bg-black">
          <VideoSurface fit="contain" className="size-full" />
        </div>
      )}

      <button ref={close} data-morph-fade className={`${corner} top-[calc(16px+var(--title-bar-height))] left-5`} aria-label="Close" onClick={() => setFullScreen(false)}>
        <X size={20} />
      </button>
      {document.fullscreenEnabled && (
        <button
          data-morph-fade
          className={`${corner} top-[calc(16px+var(--title-bar-height))] right-5`}
          aria-label={browserFullScreen ? 'Exit full screen' : 'Enter full screen'}
          onClick={toggleBrowserFullScreen}
        >
          {browserFullScreen ? <Minimize size={18} /> : <Maximize size={18} />}
        </button>
      )}

      {/* Apple's grid areas "controls lyrics": the artwork column, then the lyrics. */}
      <div
        className={
          theater
            ? `absolute inset-x-0 bottom-0 flex justify-center bg-[linear-gradient(to_top,rgb(0_0_0/0.72),rgb(0_0_0/0.35)_55%,transparent)] px-6 pt-32 pb-16 transition-opacity duration-300${hidden}`
            : `grid h-full items-center justify-center gap-x-[clamp(48px,7vw,144px)] px-[clamp(24px,9vw,144px)] py-16 max-md:px-6 max-md:pb-18 ${
                column
                  ? 'grid-cols-[var(--art)_minmax(0,38vw)] max-md:grid-cols-[minmax(0,1fr)] max-md:grid-rows-[minmax(0,1fr)_auto] max-md:items-stretch max-md:gap-y-4'
                  : 'grid-cols-[var(--art)]'
              }`
        }
        data-lyrics={column || undefined}
      >
        <section
          className={
            theater ? 'flex w-[min(720px,100%)] min-w-0 flex-col' : `flex w-(--art) min-w-0 flex-col${column ? ' max-md:order-2 max-md:w-full' : ''}`
          }
          aria-label="Player"
        >
          {/* Shrinks a touch while paused, as Apple's does. Beside a column, a music video plays here at 16:9. */}
          <div
            ref={cover}
            className={`ot-player-cover relative w-(--art) rounded-[28px] transition-[scale] duration-450 ease-(--ot-ease-settle) motion-reduce:transition-none${
              video ? ' aspect-video overflow-hidden bg-black' : ' aspect-square'
            }${playing ? '' : ' scale-92'}${column ? ' max-md:hidden' : ''}${theater ? ' hidden' : ''}`}
          >
            {nowPlaying.artworkUrl && (
              <>
                <img
                  key={`glow-${nowPlaying.artworkUrl}`}
                  // The radiosity glow: a small copy, blurred and saturated, behind the artwork.
                  className={`${artworkLayer} -z-1 translate-y-2 scale-96 blur-[20px] saturate-200 data-loaded:opacity-40`}
                  src={sizedArtwork(nowPlaying.artworkUrl, 60)}
                  alt=""
                  referrerPolicy="no-referrer"
                  decoding="async"
                  onLoad={(e) => e.currentTarget.setAttribute('data-loaded', '')}
                />
                <img
                  key={nowPlaying.artworkUrl}
                  className={`${artworkLayer} bg-[#ffffff12] shadow-[0_4px_10px_#0000001a] data-loaded:opacity-100`}
                  src={sizedArtwork(nowPlaying.artworkUrl, 600)}
                  alt=""
                  referrerPolicy="no-referrer"
                  decoding="async"
                  onLoad={(e) => e.currentTarget.setAttribute('data-loaded', '')}
                />
              </>
            )}
            {/* Apple's motion artwork, over the cover once it's playing. */}
            {motion && appearance.motion && (
              <MotionArtwork
                key={motion.url}
                motion={motion}
                className="absolute inset-0 size-full rounded-[inherit] object-cover opacity-0 transition-opacity duration-600 ease-out data-ready:opacity-100"
                playing={playing}
              />
            )}
            {video && !theater && <VideoSurface className="absolute inset-0" />}
          </div>

          <div key={videoId} data-morph-fade className={`ot-swap-in flex items-center gap-3${theater ? '' : ' mt-[clamp(20px,3.2vh,32px)]'}${column ? ' max-md:mt-0' : ''}`}>
            {/* As the mini player's: the title opens the album, each credited name its artist. */}
            <div className="flex min-w-0 flex-1 flex-col gap-0.5">
              <div className="flex min-w-0 items-center">
                <PageLink
                  className={`min-w-0 max-w-full self-start truncate type-[600_17px/22px] ${pageLink}`}
                  href={albumHref(album?.id ?? null)}
                  resolve={() => albumPageFor(videoId, album, [title, artist].filter(Boolean).join(' '))}
                >
                  {title}
                </PageLink>
                {track?.explicit && <ExplicitBadge size={14} />}
              </div>
              <span className="truncate type-title-3 text-secondary">
                {artist && <Credits videoId={videoId} line={artist} artists={track?.artists ?? []} className={pageLink} />}
                {artist && album?.name && ' — '}
                {album?.name && (
                  <PageLink
                    className={pageLink}
                    href={albumHref(album.id ?? null)}
                    resolve={() => albumPageFor(videoId, album, [title, artist].filter(Boolean).join(' '))}
                  >
                    {album.name}
                  </PageLink>
                )}
              </span>
            </div>
            <FavoriteButton
              videoId={nowPlaying.videoId}
              className="grid size-8 flex-none place-items-center rounded-full bg-quinary text-primary hover:bg-quaternary"
              size={18}
              likedColor={coverColor?.accent}
            />
          </div>

          <Scrubber />
          <Transport />
        </section>

        {showLyrics && (
          <section className="flex min-h-0 animate-fade-in self-stretch" aria-label="Lyrics" data-morph-fade>
            <LyricsPanel variant="full" />
          </section>
        )}
        {showQueue && (
          // Up Next in the right-hand column: the side panel's list, laid out as a column.
          <section
            className="flex min-h-0 animate-fade-in flex-col self-stretch [mask-image:linear-gradient(180deg,#000_calc(100%-80px),transparent)]"
            aria-label="Up Next"
            data-morph-fade
          >
            {remote ? <RemoteUpNext device={remote} /> : <UpNext />}
          </section>
        )}
        {showDevices && (
          <section className="flex min-h-0 animate-fade-in flex-col self-stretch" aria-label="Devices" data-morph-fade>
            <DevicesPanel />
          </section>
        )}
      </div>

      {hasLyrics && (
        <button
          data-morph-fade
          className={`${corner} ot-toggle bottom-5 left-5 aria-pressed:text-primary`}
          aria-label="Lyrics"
          aria-pressed={showLyrics}
          onClick={() => togglePanel('lyrics')}
        >
          {showLyrics ? <LyricsActiveIcon size={18} /> : <LyricsIcon size={18} />}
        </button>
      )}
      <button
        data-morph-fade
        className={`${corner} ot-toggle right-5 bottom-5 aria-pressed:text-primary`}
        aria-label="Up Next"
        aria-pressed={showQueue}
        onClick={() => togglePanel('queue')}
      >
        <UpNextIcon size={18} />
      </button>
      <button
        data-morph-fade
        className={`${corner} ot-toggle right-15 bottom-5 aria-pressed:text-primary ${remote ? 'text-key' : ''}`}
        aria-label="Devices"
        aria-pressed={showDevices}
        onClick={() => togglePanel('devices')}
      >
        <MonitorSmartphone size={18} />
      </button>
    </div>
  );
}

