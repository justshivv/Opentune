import { useEffect, useMemo, useState } from 'react';
import { PageHeader } from '@/components/PageHeader';
import { PauseIcon, PlayIcon } from '@/components/icons/Transport';
import { Artwork } from '@/components/music/Artwork';
import { playList } from '@/components/music/play';
import { EmptyState } from '@/components/music/States';
import { useTrackContextMenu } from '@/components/music/TrackMenu';
import { shelfHeader, shelfSection } from '@/components/shelf';
import { countedPlays, counts, SharedPlays, type CountedPlay } from '@/connect/playsSync';
import type { Track } from '@/data/music/types';
import { listenUnderWay, recordOf } from '@/playback/listens';
import type { QueueSource } from '@/playback/queue/timeline';
import { ListenLog } from '@/reco/listenLog';
import { periodStart, replaySummary, type ReplayPeriod, type TopEntry } from '@/reco/replay';
import { usePlayer } from '@/state/player';

const PERIODS: [ReplayPeriod, string][] = [
  ['30d', 'Last 30 days'],
  ['90d', 'Last 90 days'],
  ['year', 'This year'],
  ['all', 'All time'],
];

const SOURCE: QueueSource = { title: 'Replay', type: 'library', id: 'replay' };
/** How many rows a top list shows before Show All. */
const SHOWN = 10;

const count = (n: number) => n.toLocaleString();
const minutes = (ms: number) => Math.round(ms / 60_000);
const plural = (n: number, one: string, many: string) => `${count(n)} ${n === 1 ? one : many}`;
const hourName = (h: number) => new Date(2000, 0, 1, h).toLocaleTimeString([], { hour: 'numeric' });

/** How often the song playing now is counted again while Replay is open. */
const LIVE_EVERY_MS = 15_000;

/** The plays kept, and the song playing now once it has played long enough to count. */
function withListenUnderWay(plays: CountedPlay[]): CountedPlay[] {
  const live = listenUnderWay();
  if (!live) return plays;
  const r = recordOf(live);
  if (!counts(r)) return plays;
  const play: CountedPlay = {
    videoId: r.videoId, title: r.title ?? '', artist: r.artist, albumName: r.albumName ?? null,
    thumbnail: r.thumbnail ?? null, playedAt: r.playedAt, listenedMs: r.listenedMs, device: null,
  };
  return [play, ...plays];
}

/** Every play counted, again whenever this browser records one or another device's arrive, and as the song playing goes on. */
function useCountedPlays() {
  const [version, setVersion] = useState(0);
  useEffect(() => {
    const bump = () => setVersion((v) => v + 1);
    const offShared = SharedPlays.subscribe(bump);
    const offLocal = ListenLog.onAdd(bump);
    const ticking = setInterval(bump, LIVE_EVERY_MS);
    return () => {
      offShared();
      offLocal();
      clearInterval(ticking);
    };
  }, []);
  // [version] is what changes when the plays do.
  return useMemo(() => withListenUnderWay(countedPlays()), [version]);
}

const trackOf = (e: TopEntry): Track => ({
  videoId: e.videoId,
  title: e.title,
  // The credit line as it was kept, as one name, the way a track started from its id holds it.
  artists: e.subtitle ? [{ name: e.subtitle, id: null }] : [],
  album: null,
  durationSec: null,
  explicit: false,
  thumbnail: e.thumbnail,
  index: null,
  plays: null,
});

/* Rows as the playlist track list draws them: hairline on top, hover fill, the playing row tinted. */
const row = [
  'group/row relative grid h-[54px] grid-cols-[22px_40px_minmax(0,1fr)_auto] items-center gap-x-3 rounded-[12px] px-2 transition-[background-color] duration-150 ease-out',
  'before:pointer-events-none before:absolute before:inset-x-0 before:top-0 before:border-t-[0.5px] before:border-t-divider',
].join(' ');
const playableRow = [
  'hover:bg-tracklist-hover hover:duration-0 hover:before:border-t-transparent [&:hover+&]:before:border-t-transparent',
  'data-current:bg-[color-mix(in_srgb,var(--systemPrimary)_12%,transparent)] data-current:before:border-t-transparent [&[data-current]+&]:before:border-t-transparent',
].join(' ');
const rank = 'text-end type-body tabular-nums text-secondary';
const rowText = 'flex min-w-0 flex-col gap-0.5';
const rowTitle = 'truncate type-body text-primary';
const rowSubtitle = 'truncate type-callout text-secondary';
const rowPlays = 'pe-2 type-body tabular-nums text-secondary';
const moreButton = 'mx-2 mt-2 type-body-emphasized text-key hover:opacity-75';

function SongRow({ entry, position, onPlay }: { entry: TopEntry; position: number; onPlay: () => void }) {
  const current = usePlayer((s) => s.nowPlaying?.videoId === entry.videoId);
  const playing = usePlayer((s) => s.nowPlaying?.videoId === entry.videoId && (s.status === 'playing' || s.status === 'buffering'));
  const togglePlay = usePlayer((s) => s.togglePlay);
  const context = useTrackContextMenu(useMemo(() => trackOf(entry), [entry]));
  return (
    <li className={`${row} ${playableRow}`} data-current={current || undefined} onContextMenu={context.onContextMenu}>
      {/* The whole row plays the song; the playing one pauses and resumes. */}
      <button
        className="absolute inset-0 z-1 cursor-pointer rounded-[inherit] focus-visible:outline-offset-[-2px]"
        onClick={current ? togglePlay : onPlay}
        aria-label={`${playing ? 'Pause' : 'Play'} ${entry.title} by ${entry.subtitle}, ${plural(entry.plays, 'play', 'plays')}`}
      />
      <span className={rank}>{position}</span>
      <span className="relative">
        <Artwork src={entry.thumbnail} displayWidth={40} radius="var(--radius-artwork-small)" />
        <span
          className={`absolute inset-0 grid place-items-center rounded-artwork-sm bg-lockup-hover text-white ${current ? '' : 'opacity-0'} group-hover/row:opacity-100 group-has-[:focus-visible]/row:opacity-100`}
          aria-hidden="true"
        >
          {playing ? <PauseIcon size={18} /> : <PlayIcon size={18} />}
        </span>
      </span>
      <span className={rowText}>
        <span className={rowTitle}>{entry.title}</span>
        <span className={rowSubtitle}>{entry.subtitle}</span>
      </span>
      <span className={rowPlays}>{plural(entry.plays, 'play', 'plays')}</span>
      {context.menu}
    </li>
  );
}

function EntryRow({ entry, position, round }: { entry: TopEntry; position: number; round: boolean }) {
  return (
    <li className={row}>
      <span className={rank}>{position}</span>
      <Artwork src={entry.thumbnail} displayWidth={40} radius={round ? '50%' : 'var(--radius-artwork-small)'} />
      <span className={rowText}>
        <span className={rowTitle}>{entry.title}</span>
        {entry.subtitle && <span className={rowSubtitle}>{entry.subtitle}</span>}
      </span>
      <span className={rowPlays}>{plural(entry.plays, 'play', 'plays')}</span>
    </li>
  );
}

/** A top list: the first rows, and the rest behind Show All. */
function TopList({ title, entries, render }: { title: string; entries: TopEntry[]; render: (entry: TopEntry, i: number) => React.ReactNode }) {
  const [all, setAll] = useState(false);
  if (!entries.length) return null;
  const shown = all ? entries : entries.slice(0, SHOWN);
  return (
    <section className={`${shelfSection} min-w-0`} aria-label={title}>
      <h2 className={shelfHeader}>{title}</h2>
      <ol className="mx-(--body-gutter) flex flex-col">{shown.map(render)}</ol>
      {entries.length > SHOWN && (
        <div className="mx-(--body-gutter)">
          <button className={moreButton} onClick={() => setAll(!all)} aria-expanded={all}>
            {all ? 'Show Less' : `Show All ${entries.length}`}
          </button>
        </div>
      )}
    </section>
  );
}

function Stat({ value, label, big = false }: { value: string; label: string; big?: boolean }) {
  return (
    <div className="flex min-w-0 flex-col gap-1 rounded-[18px] bg-quinary px-4 py-3.5">
      <span className={`${big ? 'type-header-emphasized' : 'type-large-title-emphasized'} truncate tabular-nums text-primary`}>{value}</span>
      <span className="type-body text-secondary">{label}</span>
    </div>
  );
}

/** Listening by hour of day: one bar an hour, the hour under the pointer named below. */
function HourChart({ byHour }: { byHour: number[] }) {
  const [hover, setHover] = useState<number | null>(null);
  const most = Math.max(...byHour);
  const peak = byHour.indexOf(most);
  const shown = hover ?? peak;
  return (
    <section className={shelfSection} aria-label="Listening by hour">
      <h2 className={shelfHeader}>Listening by Hour</h2>
      <div className="mx-(--body-gutter) rounded-[18px] bg-quinary px-4 pt-4 pb-3">
        <p className="mb-3 type-body text-secondary" aria-live="polite">
          {hover == null ? 'You listen most around ' : `${hourName(shown)}: `}
          <span className="type-body-emphasized text-primary">
            {hover == null ? hourName(peak) : plural(minutes(byHour[shown] ?? 0), 'minute', 'minutes')}
          </span>
        </p>
        <div className="flex h-[120px] items-end gap-[2px]" onMouseLeave={() => setHover(null)} aria-hidden="true">
          {byHour.map((ms, h) => (
            <div key={h} className="flex h-full min-w-0 flex-1 items-end" onMouseEnter={() => setHover(h)}>
              <div
                className={`w-full rounded-t-[4px] transition-opacity duration-150 ${ms > 0 ? 'bg-key-bg' : 'bg-quaternary'} ${hover != null && hover !== h ? 'opacity-50' : ''}`}
                style={{ height: ms > 0 ? `${Math.max(3, (ms / most) * 100)}%` : '2px' }}
              />
            </div>
          ))}
        </div>
        <div className="mt-1.5 grid grid-cols-4 type-callout text-tertiary" aria-hidden="true">
          {[0, 6, 12, 18].map((h) => (
            <span key={h}>{hourName(h)}</span>
          ))}
        </div>
        {/* The same numbers for a screen reader. */}
        <table className="sr-only">
          <caption>Minutes listened by hour of day</caption>
          <tbody>
            {byHour.map((ms, h) => (
              <tr key={h}>
                <th scope="row">{hourName(h)}</th>
                <td>{minutes(ms)}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </section>
  );
}

/** Replay: what the person listened to over a period, here and on their other devices. */
export default function ReplayPage() {
  const plays = useCountedPlays();
  const [period, setPeriod] = useState<ReplayPeriod>('30d');
  const summary = useMemo(() => {
    const now = Date.now();
    return replaySummary(plays, periodStart(period, now), now);
  }, [plays, period]);
  const songs = useMemo(() => summary.topSongs.map(trackOf), [summary]);

  return (
    <div className="pb-10">
      <PageHeader title="Replay" />
      <div className="mx-(--body-gutter) mt-4 max-w-full overflow-x-auto [scrollbar-width:none]">
        <div className="ot-segmented" role="radiogroup" aria-label="Period">
          {PERIODS.map(([value, name]) => (
            <button key={value} className="whitespace-nowrap" role="radio" aria-checked={period === value} onClick={() => setPeriod(value)} aria-label={name}>
              {/* "30 days" on a phone, so all four fit across it. */}
              {name.startsWith('Last ') ? (
                <>
                  <span className="max-sm:hidden">Last </span>
                  {name.slice(5)}
                </>
              ) : (
                name
              )}
            </button>
          ))}
        </div>
      </div>

      {summary.totalPlays === 0 ? (
        plays.length === 0 ? (
          <EmptyState title="Nothing played yet" detail="Songs you listen to here and on your other devices will show up here." />
        ) : (
          <EmptyState title="Nothing played in this period" detail="Try a longer one." />
        )
      ) : (
        <>
          <div className="mx-(--body-gutter) mt-6 grid grid-cols-2 gap-2.5">
            <Stat big value={count(minutes(summary.listenedMs))} label={minutes(summary.listenedMs) === 1 ? 'minute listened' : 'minutes listened'} />
            <Stat big value={count(summary.totalPlays)} label={summary.totalPlays === 1 ? 'play' : 'plays'} />
          </div>
          <div className="mx-(--body-gutter) mt-2.5 grid grid-cols-3 gap-2.5">
            <Stat value={count(summary.songCount)} label={summary.songCount === 1 ? 'song' : 'songs'} />
            <Stat value={count(summary.artistCount)} label={summary.artistCount === 1 ? 'artist' : 'artists'} />
            <Stat value={count(summary.albumCount)} label={summary.albumCount === 1 ? 'album' : 'albums'} />
          </div>
          {summary.fromOtherDevices > 0 && (
            <p className="mx-(--body-gutter) mt-3 px-1 type-body-tall text-secondary">
              Includes {plural(summary.fromOtherDevices, 'play', 'plays')} from your other devices
            </p>
          )}

          <TopList
            title="Top Songs"
            entries={summary.topSongs}
            render={(entry, i) => <SongRow key={entry.key} entry={entry} position={i + 1} onPlay={() => playList(songs, i, { source: SOURCE })} />}
          />
          <div className="grid lg:grid-cols-2">
            <TopList title="Top Artists" entries={summary.topArtists} render={(entry, i) => <EntryRow key={entry.key} entry={entry} position={i + 1} round />} />
            <TopList title="Top Albums" entries={summary.topAlbums} render={(entry, i) => <EntryRow key={entry.key} entry={entry} position={i + 1} round={false} />} />
          </div>
          <HourChart byHour={summary.byHour} />
        </>
      )}
    </div>
  );
}
