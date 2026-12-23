import { GripVertical, ListStart, Infinity as InfinityIcon, Pin, X } from 'lucide-react';
import { useEffect, useLayoutEffect, useMemo, useRef, useState, type CSSProperties, type PointerEvent as ReactPointerEvent } from 'react';
import {
  BackwardIcon,
  ForwardIcon,
  PauseIcon,
  PlayIcon,
  RepeatIcon,
  RepeatOneIcon,
  ShuffleIcon,
  StarFilledIcon,
  StarIcon,
  VolumeIcon,
} from '@/components/icons/Transport';
import { sizedArtwork } from '@/lib/artwork';
import { useArtworkColor } from '@/lib/artworkColor';
import { popupHost } from './host';
import { activeLine, clock, wordFill, type PopupCommand, type PopupLyricLine, type PopupQueueItem, type PopupState } from './model';

const send = (command: PopupCommand) => popupHost.command(command);
/** The lyrics run this far ahead of the position the main window reported, so a word lights as it's sung, not after. */
const LYRIC_LEAD_MS = 120;

/**
 * The tray's mini player: the song playing in the main window, its controls, Up next and the
 * lyrics, on a card coloured from the cover. Escape closes it, as does a click anywhere else
 * unless it's pinned (web/desktop/src/main/trayPopup.ts).
 */
export function PopupApp() {
  const [state, setState] = useState<PopupState | null>(null);
  const [pinned, setPinned] = useState(false);
  // Bumped each time the window comes on screen, so the opening animation plays again.
  const [shown, setShown] = useState(0);
  useEffect(() => popupHost.onState((s) => setState(s as PopupState)), []);
  useEffect(() => popupHost.onShown(() => setShown((n) => n + 1)), []);
  useEffect(() => {
    void popupHost.prefs().then((p) => setPinned((p as { pinned?: boolean } | null)?.pinned === true));
    return popupHost.onPrefs((p) => setPinned((p as { pinned?: boolean } | null)?.pinned === true));
  }, []);
  const latest = useRef(state);
  latest.current = state;
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      const s = latest.current;
      const mod = e.ctrlKey || e.metaKey;
      if (e.key === 'Escape') popupHost.close();
      else if (e.key === ' ') send({ kind: 'toggle' });
      else if (e.key === 'ArrowRight') send(mod ? { kind: 'next' } : { kind: 'seekBy', sec: 5 });
      else if (e.key === 'ArrowLeft') send(mod ? { kind: 'previous' } : { kind: 'seekBy', sec: -5 });
      else if ((e.key === 'ArrowUp' || e.key === 'ArrowDown') && s) send({ kind: 'volume', value: s.volume + (e.key === 'ArrowUp' ? 0.05 : -0.05) });
      else return;
      e.preventDefault();
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, []);

  const color = useArtworkColor(state?.song?.artworkUrl ? sizedArtwork(state.song.artworkUrl, 60) : null);
  const top = useMemo(() => popupTop(color?.background ?? null), [color?.background]);
  const [tab, setTab] = useState<'next' | 'lyrics'>('next');

  // The wheel anywhere but a list changes the volume, in 5% steps (this computer's only).
  const onWheel = (e: React.WheelEvent) => {
    const s = latest.current;
    if (!s || s.remote || (e.target as HTMLElement).closest('[data-scrolls]')) return;
    send({ kind: 'volume', value: (s.muted ? 0 : s.volume) + (e.deltaY < 0 ? 0.05 : -0.05) });
  };

  return (
    <div className="tp-card" style={{ '--tp-top': top } as CSSProperties} onWheel={onWheel}>
      <div className="tp-body" key={shown}>
        <header className="tp-head">
          <span className="tp-head-side" />
          <span className="tp-from">
            {state?.remote ? <>Playing on <b>{state.remote}</b></> : state?.from ? <>Playing from <b>{state.from}</b></> : 'Now playing'}
          </span>
          <button
            className="tp-icon tp-pin"
            data-on={pinned}
            title={pinned ? 'Pinned: stays open when you click elsewhere' : 'Pin: keep open when you click elsewhere'}
            aria-pressed={pinned}
            onClick={() => popupHost.setPinned(!pinned)}
          >
            <Pin size={14} fill={pinned ? 'currentColor' : 'none'} />
          </button>
        </header>
        <SongRow state={state} />
        <LyricLine state={state} onOpen={() => { send({ kind: 'showLyrics' }); popupHost.openApp(); }} />
        <Progress state={state} />
        <Controls state={state} />
        <Tabs tab={tab} onTab={setTab} />
        <div className="tp-panes" data-tab={tab}>
          <div className="tp-pane" aria-hidden={tab !== 'next'} inert={tab !== 'next'}>
            <UpNext state={state} />
          </div>
          <div className="tp-pane" aria-hidden={tab !== 'lyrics'} inert={tab !== 'lyrics'}>
            <Lyrics state={state} active={tab === 'lyrics'} />
          </div>
        </div>
        <footer className="tp-foot">
          <button className="tp-pill tp-open" onClick={() => popupHost.openApp()}>Open NepTune</button>
          <button className="tp-pill tp-quit" onClick={() => popupHost.quit()}>Quit</button>
        </footer>
      </div>
    </div>
  );
}

/** The card's top colour from the cover's: its hue, saturation held to 55%, lightness set to 26%. Brown without a cover. */
export function popupTop(rgb: string | null): string {
  const m = rgb?.match(/(\d+)\D+(\d+)\D+(\d+)/);
  if (!m) return '#4a3222';
  const [r, g, b] = [Number(m[1]) / 255, Number(m[2]) / 255, Number(m[3]) / 255];
  const max = Math.max(r, g, b);
  const min = Math.min(r, g, b);
  const l = (max + min) / 2;
  const d = max - min;
  const s = d === 0 ? 0 : d / (1 - Math.abs(2 * l - 1));
  let h = 0;
  if (d) h = max === r ? ((g - b) / d) % 6 : max === g ? (b - r) / d + 2 : (r - g) / d + 4;
  h = Math.round((h * 60 + 360) % 360);
  return `hsl(${h} ${Math.round(Math.min(s, 0.55) * 100)}% 26%)`;
}

/** The position now: as reported, carried forward while playing; redrawn every frame while [live]. */
function usePosition(state: PopupState | null, live = true): number {
  const [, frame] = useState(0);
  useEffect(() => {
    if (!live || !state?.playing) return;
    let id = requestAnimationFrame(function tick() {
      frame((n) => n + 1);
      id = requestAnimationFrame(tick);
    });
    return () => cancelAnimationFrame(id);
  }, [live, state?.playing]);
  if (!state) return 0;
  const run = state.playing ? (Date.now() - state.at) / 1000 : 0;
  const pos = state.positionSec + run;
  return state.song?.durationSec ? Math.min(pos, state.song.durationSec) : pos;
}

function SongRow({ state }: { state: PopupState | null }) {
  const song = state?.song;
  return (
    <div className="tp-song">
      <div className="tp-art">{song?.artworkUrl && <img src={sizedArtwork(song.artworkUrl, 52)} alt="" />}</div>
      <div className="tp-song-text">
        <div className="tp-title">{song?.title ?? 'Nothing playing'}</div>
        {song && <div className="tp-artist">{song.artist}</div>}
      </div>
      <button
        className="tp-round tp-like"
        data-on={state?.liked === true}
        disabled={!song}
        title={state?.liked ? 'Remove from Favorites' : 'Add to Favorites'}
        onClick={() => send({ kind: 'like' })}
      >
        {state?.liked ? <StarFilledIcon size={18} /> : <StarIcon size={18} />}
      </button>
    </div>
  );
}

/** The line being sung, under the title; each new one rises in. Folds away for a song without timed lyrics. */
function LyricLine({ state, onOpen }: { state: PopupState | null; onOpen: () => void }) {
  const synced = state?.lyrics?.synced ? state.lyrics.lines : null;
  const pos = usePosition(state, !!synced);
  const at = synced ? activeLine(synced, pos * 1000 + LYRIC_LEAD_MS) : -1;
  const text = synced && at >= 0 ? lineText(synced[at]!) || '♪' : null;
  return (
    <div className="tp-line" data-open={!!synced && at >= 0}>
      {text && (
        <button key={`${at}:${text}`} className="tp-line-text" onClick={onOpen} title="Open the lyrics">
          <span>{text}</span> ›
        </button>
      )}
    </div>
  );
}

const lineText = (l: PopupLyricLine) => (l.words.length ? l.words.map((w) => w.text).join(' ') : l.text).trim();

/** The bar: 3px, 5px with a dot under the pointer or while dragged; a click or a drag seeks. */
function Progress({ state }: { state: PopupState | null }) {
  const duration = state?.song?.durationSec ?? 0;
  const pos = usePosition(state);
  const [drag, setDrag] = useState<number | null>(null);
  const bar = useRef<HTMLDivElement>(null);
  const shownSec = drag !== null ? drag * duration : pos;
  const fraction = duration > 0 ? Math.min(1, shownSec / duration) : 0;
  const at = (e: ReactPointerEvent) => {
    const r = bar.current!.getBoundingClientRect();
    return Math.min(1, Math.max(0, (e.clientX - r.left) / r.width));
  };
  return (
    <div className="tp-progress">
      <div
        ref={bar}
        className="tp-bar"
        data-drag={drag !== null}
        style={{ '--tp-f': fraction } as CSSProperties}
        onPointerDown={(e) => {
          if (!duration) return;
          e.currentTarget.setPointerCapture(e.pointerId);
          setDrag(at(e));
        }}
        onPointerMove={(e) => drag !== null && setDrag(at(e))}
        onPointerUp={(e) => {
          if (drag === null) return;
          send({ kind: 'seek', sec: at(e) * duration });
          setDrag(null);
        }}
        onPointerCancel={() => setDrag(null)}
        role="slider"
        aria-label="Position"
        aria-valuemin={0}
        aria-valuemax={Math.round(duration)}
        aria-valuenow={Math.round(shownSec)}
      >
        <div className="tp-bar-track"><div className="tp-bar-fill" /></div>
        <div className="tp-bar-dot" />
      </div>
      <div className="tp-times">
        <span>{clock(shownSec)}</span>
        <span className="tp-quality">{state?.quality?.text ?? ''}</span>
        <span>-{clock(Math.max(0, duration - shownSec))}</span>
      </div>
    </div>
  );
}

function Controls({ state }: { state: PopupState | null }) {
  const mode = state?.mode ?? 'off';
  const has = !!state?.song;
  const level = state ? (state.muted ? 0 : state.volume) : 1;
  return (
    <div className="tp-controls">
      <button
        className="tp-icon tp-side"
        data-dim={mode === 'off'}
        title={mode === 'one' ? 'Repeat one' : mode === 'shuffle' ? 'Shuffle' : mode === 'all' ? 'Repeat all' : 'Repeat off'}
        onClick={() => send({ kind: 'mode' })}
      >
        {mode === 'one' ? <RepeatOneIcon size={26} /> : mode === 'shuffle' ? <ShuffleIcon size={26} /> : <RepeatIcon size={26} />}
      </button>
      <span className="tp-grow" />
      <button className="tp-icon tp-skip" disabled={!has} title="Previous" onClick={() => send({ kind: 'previous' })}><BackwardIcon size={34} /></button>
      <button className="tp-icon tp-play" disabled={!has} title={state?.playing ? 'Pause' : 'Play'} onClick={() => send({ kind: 'toggle' })}>
        {state?.playing ? <PauseIcon size={44} /> : <PlayIcon size={44} />}
      </button>
      <button className="tp-icon tp-skip" disabled={!has} title="Next" onClick={() => send({ kind: 'next' })}><ForwardIcon size={34} /></button>
      <span className="tp-grow" />
      {/* The other device's volume is its own (Connect); the space is kept so the controls stay centred. */}
      <button className="tp-icon tp-side" disabled={!!state?.remote} style={state?.remote ? { visibility: 'hidden' } : undefined} title={level === 0 ? 'Unmute' : 'Mute (scroll to change the volume)'} onClick={() => send({ kind: 'mute' })}>
        <VolumeIcon level={level} size={22} />
      </button>
    </div>
  );
}

function Tabs({ tab, onTab }: { tab: 'next' | 'lyrics'; onTab: (t: 'next' | 'lyrics') => void }) {
  return (
    <div className="tp-tabs" data-tab={tab} role="tablist">
      <span className="tp-tab-glow" />
      <button role="tab" aria-selected={tab === 'next'} onClick={() => onTab('next')}>Up next</button>
      <button role="tab" aria-selected={tab === 'lyrics'} onClick={() => onTab('lyrics')}>Lyrics</button>
    </div>
  );
}

const ROW = 46;

/** Up next: a click plays a song; drag one to move it; right-click for Play next and Remove; AutoPlay at the foot. */
function UpNext({ state }: { state: PopupState | null }) {
  const rows = state?.upNext ?? [];
  const [drag, setDrag] = useState<{ from: number; dy: number; moved: boolean } | null>(null);
  const [menu, setMenu] = useState<{ item: PopupQueueItem; x: number; y: number } | null>(null);
  const list = useRef<HTMLDivElement>(null);
  const first = rows[0]?.index;
  // Back to the top when the song changes, so the next one is in view.
  useEffect(() => {
    list.current?.scrollTo({ top: 0 });
    setMenu(null);
  }, [first]);
  const target = drag ? Math.min(rows.length - 1, Math.max(0, drag.from + Math.round(drag.dy / ROW))) : -1;
  // Another device playing (Connect): its queue is changed there, from its own Up next.
  if (state?.remote) {
    return (
      <p className="tp-empty">
        Playing on {state.remote}. Its queue is on that device; open NepTune to see and change it.
      </p>
    );
  }
  return (
    <div className="tp-list-wrap">
      <div className="tp-list" ref={list} data-scrolls onScroll={() => setMenu(null)}>
        {rows.length === 0 && (
          <p className="tp-empty">{state?.autoplay ? 'Nothing queued after this song. AutoPlay will keep the music going.' : 'Nothing queued after this song.'}</p>
        )}
        {rows.map((item, n) => {
          const lifted = drag?.from === n;
          const shift = !drag || lifted ? 0 : n > drag.from && n <= target ? -ROW : n < drag.from && n >= target ? ROW : 0;
          return (
            <div
              key={item.entryId}
              className="tp-row"
              data-lifted={lifted}
              style={{ transform: `translateY(${lifted ? drag!.dy : shift}px)` }}
              onPointerDown={(e) => {
                if (e.button !== 0) return;
                e.currentTarget.setPointerCapture(e.pointerId);
                setDrag({ from: n, dy: 0, moved: false });
                (e.currentTarget as HTMLElement).dataset.y = String(e.clientY);
              }}
              onPointerMove={(e) => {
                if (drag?.from !== n) return;
                const dy = e.clientY - Number((e.currentTarget as HTMLElement).dataset.y);
                setDrag({ from: n, dy, moved: drag.moved || Math.abs(dy) > 4 });
              }}
              onPointerUp={() => {
                if (drag?.from !== n) return;
                if (!drag.moved) send({ kind: 'jump', index: item.index });
                else if (target !== n) send({ kind: 'move', from: item.index, to: rows[target]!.index });
                setDrag(null);
              }}
              onPointerCancel={() => setDrag(null)}
              onContextMenu={(e) => {
                e.preventDefault();
                const box = list.current!.parentElement!.getBoundingClientRect();
                setMenu({ item, x: e.clientX - box.left, y: e.clientY - box.top });
              }}
              title={`Play ${item.title}`}
            >
              <div className="tp-thumb">
                {item.artworkUrl && <img src={sizedArtwork(item.artworkUrl, 38)} alt="" />}
                <span className="tp-grip"><GripVertical size={18} /></span>
              </div>
              <div className="tp-row-text">
                <div className="tp-row-title">{item.title}</div>
                <div className="tp-row-artist">{item.artist}</div>
              </div>
              <span className="tp-row-end">
                <span className="tp-len">{item.durationSec ? clock(item.durationSec) : ''}</span>
                <button
                  className="tp-icon tp-remove"
                  title={`Remove ${item.title}`}
                  onPointerDown={(e) => e.stopPropagation()}
                  onClick={() => send({ kind: 'remove', index: item.index })}
                >
                  <X size={14} />
                </button>
              </span>
            </div>
          );
        })}
        <button className="tp-row tp-autoplay" role="switch" aria-checked={!!state?.autoplay} onClick={() => send({ kind: 'autoplay', on: !state?.autoplay })}>
          <span className="tp-thumb tp-thumb-icon"><InfinityIcon size={20} /></span>
          <span className="tp-row-text">
            <span className="tp-row-title">AutoPlay</span>
            <span className="tp-row-artist">Similar music, selected to play next</span>
          </span>
          <span className="tp-switch" data-on={!!state?.autoplay} />
        </button>
      </div>
      {menu && (
        <>
          <div className="tp-scrim" onPointerDown={() => setMenu(null)} onContextMenu={(e) => { e.preventDefault(); setMenu(null); }} />
          <Menu at={menu} onDone={() => setMenu(null)} canPlayNext={menu.item.index !== first} />
        </>
      )}
    </div>
  );
}

function Menu({ at, onDone, canPlayNext }: { at: { item: PopupQueueItem; x: number; y: number }; onDone: () => void; canPlayNext: boolean }) {
  const box = useRef<HTMLDivElement>(null);
  const [pos, setPos] = useState({ x: at.x, y: at.y });
  // Opens at the pointer, kept inside the list.
  useLayoutEffect(() => {
    const el = box.current!;
    const area = el.parentElement!.getBoundingClientRect();
    setPos({ x: Math.max(0, Math.min(at.x, area.width - el.offsetWidth)), y: Math.max(0, Math.min(at.y, area.height - el.offsetHeight)) });
  }, [at.x, at.y]);
  return (
    <div className="tp-menu" ref={box} style={{ left: pos.x, top: pos.y }} role="menu">
      {canPlayNext && (
        <button role="menuitem" onClick={() => { send({ kind: 'playNext', index: at.item.index }); onDone(); }}>
          <ListStart size={16} /> Play next
        </button>
      )}
      <button role="menuitem" onClick={() => { send({ kind: 'remove', index: at.item.index }); onDone(); }}>
        <X size={16} /> Remove from queue
      </button>
    </div>
  );
}

/** The lyrics, large and bold: the line being sung bright (filling word by word where timed), the next ones fading. */
function Lyrics({ state, active }: { state: PopupState | null; active: boolean }) {
  const lyrics = state?.lyrics;
  const synced = lyrics?.synced ? lyrics.lines : null;
  const pos = usePosition(state, active && !!synced);
  const ms = pos * 1000 + LYRIC_LEAD_MS;
  const at = synced ? activeLine(synced, ms) : -1;
  const box = useRef<HTMLDivElement>(null);
  // The line being sung kept second from the top, so the one before it still shows.
  useEffect(() => {
    if (!active || at < 0) return;
    const el = box.current?.children[Math.max(0, at - 1)] as HTMLElement | undefined;
    if (el) box.current!.scrollTo({ top: el.offsetTop, behavior: 'smooth' });
  }, [at, active]);
  if (!lyrics) return <p className="tp-empty">{state?.lyricsLoading ? 'Looking for lyrics…' : 'No lyrics for this song.'}</p>;
  if (!synced) return <div className="tp-lyrics tp-plain" data-scrolls>{lyrics.lines.map((l) => l.text).join('\n')}</div>;
  return (
    <div className="tp-lyrics" ref={box} data-scrolls>
      {synced.map((l, i) => {
        const alpha = i === at ? 1 : i < at ? 0.3 : Math.max(0.25, 0.62 - 0.1 * (i - at - 1));
        return (
          <button key={i} className="tp-lyric" style={{ opacity: alpha }} onClick={() => send({ kind: 'seek', sec: l.timeMs / 1000 })}>
            {i === at && l.words.length
              ? l.words.map((w, k) => (
                  <span key={k} className="tp-word" style={{ '--tp-w': wordFill(ms, w.startMs, w.endMs) } as CSSProperties}>
                    {w.text}{' '}
                  </span>
                ))
              : lineText(l) || '♪'}
          </button>
        );
      })}
    </div>
  );
}
