import type { DetectedExtension } from '@opentune/shared/bridge';
import { create } from 'zustand';
import type { Track } from '@/data/music/types';
import { extensionQueryKey } from '@/extension/useExtension';
import { artworkAtPixels } from '@/lib/artwork';
import { queryClient } from '@/lib/queryClient';
import { extendStation } from '@/playback/queue/builder';
import {
  applyJump,
  asEntry,
  BACK_RESTARTS_AFTER_SEC,
  buildContextQueue,
  buildOneOffQueue,
  playedUserQueueIndices,
  sectionedOrder,
  shuffledStartingOrder,
  shuffledUpcomingOrder,
  upcomingUserQueueIndices,
  userQueueInsertionIndex,
  type QueueEntry,
  type QueueSource,
} from '@/playback/queue/timeline';
import { isTelegramSong } from '@/desktop/telegramMedia';
import { trackLog } from '@/playback/trackLog';
import type { LoadedTrack, YouTubeEngine } from '@/playback/youtube/engine';
import { ARTIST_GAP, seeds, shuffle as engineShuffle, steer, upNext } from '@/reco/queueEngine';
import { ListeningSession } from '@/reco/session';
import { profileNow, tasteNow } from '@/reco/signals';
import { songOfEntry, songOfTrack } from '@/reco/song';

export interface NowPlaying {
  videoId: string;
  title: string;
  artist: string;
  /** Largest available; size it for display with sizedArtwork(). */
  artworkUrl: string | null;
  durationSec: number;
  /** "251 opus 140kbps via VISIONOS", once known; for the debug panel. */
  streamInfo: string | null;
}

export type PlayerStatus = 'idle' | 'loading' | 'playing' | 'paused' | 'buffering' | 'error';
export type RepeatMode = 'off' | 'all' | 'one';

/** Crossfade lengths offered, in seconds; 0 is off. */
export const CROSSFADE_CHOICES = [0, 3, 6, 9, 12] as const;

interface Settings {
  shuffle: boolean;
  repeat: RepeatMode;
  /** Keep playing similar music (YouTube Music radio) when the queue runs out. */
  autoplay: boolean;
  volume: number;
  muted: boolean;
  crossfadeSec: number;
  /** Turn down songs YouTube measured as louder than its reference level (Android: Loudness normalization). */
  normalize: boolean;
}

interface PlayerState extends Settings {
  /** The whole timeline: what played, what plays, what's next (playback/queue/timeline.ts). */
  queue: QueueEntry[];
  /** The playing entry in [queue]; -1 when nothing is loaded. */
  index: number;
  nowPlaying: NowPlaying | null;
  status: PlayerStatus;
  error: string | null;
  /** Bumped whenever the audio element in front changes (crossfade swaps them). */
  deck: number;

  /** Plays [tracks] as the context (an album, a playlist), from [startIndex]. */
  playTracks: (tracks: Track[], startIndex: number, source: QueueSource) => void;
  /** Plays one song on its own (search, home); AutoPlay carries on after it. */
  playTrack: (track: Track, source: QueueSource) => void;
  /** Plays a bare video id (the Debug page). */
  playVideo: (videoId: string, hint?: Partial<Omit<NowPlaying, 'videoId'>>) => Promise<void>;
  playNext: (tracks: Track[], source?: QueueSource | null) => void;
  addToQueue: (tracks: Track[], source?: QueueSource | null) => void;
  /** Tapping a row in Up Next (QueueTimeline.computeJumpOrder). */
  jumpTo: (index: number) => void;
  removeAt: (index: number) => void;
  /** Moves an upcoming row; both indices are into [queue] and after the playing one. */
  move: (from: number, to: number) => void;
  /** "Clear": the upcoming hand-queued tracks. The album or playlist and AutoPlay stay. */
  clearUpNext: () => void;
  next: () => void;
  previous: () => void;
  togglePlay: () => void;
  seek: (seconds: number) => void;
  toggleShuffle: () => void;
  cycleRepeat: () => void;
  setAutoplay: (on: boolean) => void;
  setVolume: (volume: number) => void;
  toggleMute: () => void;
  setCrossfade: (seconds: number) => void;
  setNormalize: (on: boolean) => void;
}

// ---- Settings, kept across visits ---------------------------------------------------

const SETTINGS_KEY = 'opentune:player';
const DEFAULT_SETTINGS: Settings = { shuffle: false, repeat: 'off', autoplay: true, volume: 1, muted: false, crossfadeSec: 0, normalize: true };

function loadSettings(): Settings {
  try {
    return { ...DEFAULT_SETTINGS, ...(JSON.parse(localStorage.getItem(SETTINGS_KEY) ?? '{}') as Partial<Settings>) };
  } catch {
    return DEFAULT_SETTINGS;
  }
}

function saveSettings(state: Settings) {
  const { shuffle, repeat, autoplay, volume, muted, crossfadeSec, normalize } = state;
  localStorage.setItem(SETTINGS_KEY, JSON.stringify({ shuffle, repeat, autoplay, volume, muted, crossfadeSec, normalize }));
}

// ---- Decks: two engines, so a crossfade can play the next track under this one ------------

interface Deck {
  engine: YouTubeEngine;
  audio: HTMLAudioElement;
  /** The crossfade's share of the volume, 0–1. */
  gain: number;
  /** YouTube's loudness measurement for the track this deck plays, in dB over its reference; null when unknown. */
  loudnessDb: number | null;
}

let decks: Deck[] | null = null;
let decksPromise: Promise<Deck[]> | null = null;
let active = 0;

/** The audio element in front, if playback has started at least once. */
export function getAudio(): HTMLAudioElement | null {
  return decks?.[active]?.audio ?? null;
}

function getDecks(): Promise<Deck[]> {
  decksPromise ??= (async () => {
    // Shaka, YouTube.js and googlevideo are the heavy part of the app; they
    // load on the first play, not with the page (prompt §3).
    const { YouTubeEngine } = await import('@/playback/youtube/engine');
    decks = [0, 1].map((n) => {
      const audio = new Audio();
      audio.preload = 'auto';
      // Media from another origin is silent inside an AudioContext unless it
      // is fetched with CORS (prompt §6, the Web Audio caveat).
      audio.crossOrigin = 'anonymous';
      const engine = new YouTubeEngine(audio);
      const deck: Deck = { engine, audio, gain: 1, loudnessDb: null };
      engine.onFatal = (videoId, message, left) => {
        if (decks?.[active] !== deck || loading) return;
        trackLog.e(`stopped: ${message}`, videoId);
        resumeSec = left.at;
        usePlayer.setState({ status: 'error', error: message });
        if (left.network && left.playing) retryWhenReachable();
      };
      engine.onLoudness = (loudnessDb) => {
        deck.loudnessDb = loudnessDb;
        applyVolumes();
      };
      engine.onRecovered = (track) => {
        if (decks?.[active] !== deck) return;
        // Keep YouTube Music's title and artist: without the queue's track the
        // video's own ("Doja Cat - Woman" by "dojacatVEVO") would replace them.
        const { queue, index } = usePlayer.getState();
        const entry = queue[index];
        setLoudness(deck, track);
        applyTrack(track, entry?.track.videoId === track.videoId ? entry.track : undefined);
        // The element's events were left alone while it moved (bindElement).
        usePlayer.setState({ status: audio.paused ? 'paused' : 'playing' });
      };
      bindElement(deck, n);
      return deck;
    });
    applyVolumes();
    // For browser-driven tests: the elements aren't in the DOM.
    if (import.meta.env.DEV) Object.defineProperty(window, '__bcAudio', { get: getAudio, configurable: true });
    return decks;
  })();
  return decksPromise;
}

/**
 * The volume factor that brings a song YouTube measured at [loudnessDb] down to its reference
 * level, as the phone's Loudness normalization does at its Normal level. An audio element can't
 * go over full volume, so a quiet song is left as it is rather than lifted.
 */
export function normalizationGain(loudnessDb: number | null, on: boolean): number {
  if (!on || loudnessDb == null || !Number.isFinite(loudnessDb) || loudnessDb <= 0) return 1;
  return 10 ** (-loudnessDb / 20);
}

function applyVolumes() {
  const { volume, muted, normalize } = usePlayer.getState();
  for (const deck of decks ?? []) {
    const level = volume * deck.gain * normalizationGain(deck.loudnessDb, normalize);
    deck.audio.volume = muted ? 0 : Math.min(1, Math.max(0, level));
  }
}

/** Notes the measured loudness of what [deck] now plays (none for a Telegram song) and applies it. */
function setLoudness(deck: Deck, track: LoadedTrack) {
  deck.loudnessDb = track.loudnessDb;
  applyVolumes();
}

function extensionReady(): boolean {
  const detected = queryClient.getQueryData<DetectedExtension | null>(extensionQueryKey);
  return !!detected?.info.capabilities.includes('yt');
}

const artistNames = (track: Track) => track.artists.map((a) => a.name).join(', ');

function hintOf(track: Track): NowPlaying {
  return {
    videoId: track.videoId,
    title: track.title,
    artist: artistNames(track),
    artworkUrl: track.thumbnail,
    durationSec: track.durationSec ?? 0,
    streamInfo: null,
  };
}

// ---- Listen Together's two doors (together/room.ts) --------------------------------
//
// Every user action reports an intent through [partyHooks]; that is how a
// room this device hosts hears about it. A guest's controls and picks are
// offered to the room first. What the room does to this player goes through
// [partyPlayer] instead, which reports nothing, so a correction can never
// come back around as a control.

export type PartyControl = { kind: 'toggle' } | { kind: 'next' } | { kind: 'previous' } | { kind: 'seek'; ms: number };
/** What Connect can take over: the party's controls, and shuffle and repeat. */
export type ConnectControl = PartyControl | { kind: 'shuffle' } | { kind: 'repeat' };

export interface PartyHooks {
  /** The user did something to playback, or the queue moved on by itself. */
  onIntent(): void;
  /** A guest's play/pause, skip or seek: true when the room took it, so nothing happens here. */
  intercept(control: PartyControl): boolean;
  /** A guest picking songs: true when they went to the room instead of this queue. */
  suggest(tracks: Track[], now: boolean): boolean;
  /** Following someone else's room: their queue is played, so AutoPlay stays out of it. */
  inParty(): boolean;
}

let partyHooks: PartyHooks | null = null;
export function setPartyHooks(hooks: PartyHooks | null): void {
  partyHooks = hooks;
}
/** Following someone else's room: what plays is their queue, not this listener's choices. */
export const inParty = (): boolean => partyHooks?.inParty() ?? false;
const intent = () => {
  partyHooks?.onIntent();
  connectHooks?.onIntent?.();
};

// ---- Connect's door (connect/connect.ts) --------------------------------------------
//
// While another of the person's devices is the one playing, this player's
// play/pause, skips and seeks act on that device instead.

export interface ConnectHooks {
  /** True when another device took the control, so nothing happens here. */
  intercept(control: ConnectControl): boolean;
  /** The user did something to playback here. */
  onIntent?(): void;
  /** Music started here: true when it went to the device playing elsewhere. */
  play?(tracks: Track[], startIndex: number, shuffle: boolean): boolean;
  /** Play next / add to queue here: true when it went to the device playing elsewhere. */
  queue?(tracks: Track[], next: boolean): boolean;
  /** What another of the person's devices plays while this one controls it, for the system's media controls; null otherwise. */
  remote?(): RemoteMedia | null;
}

export interface RemoteMedia {
  title: string;
  artist: string;
  artworkUrl: string | null;
  playing: boolean;
  posSec: number;
  durationSec: number | null;
}
let connectHooks: ConnectHooks | null = null;
export function setConnectHooks(hooks: ConnectHooks | null): void {
  connectHooks = hooks;
}

// ---- Store ------------------------------------------------------------------------

/** Each load gets a number; an answer for an older one is dropped. */
let loadToken = 0;
/** Canonical positions of the queue before shuffle, for turning it off again. */
let canonical: Map<string, number> | null = null;

// ---- The queue, kept across reloads --------------------------------------------------

const SESSION_KEY = 'opentune:session';
/** Where the restored track was left, until it is played again. */
let resumeSec = 0;
/** The restored track's place, for the seek line before anything has loaded; while one loads, where it starts. */
export const resumePosition = () => resumeSec;
/**
 * The track being loaded, until its stream is in the audio element: where it
 * starts (seconds) and whether it plays then. Meanwhile the element still has
 * the last track's time in it, which isn't this one's.
 */
let loading: { startSec: number; plays: boolean } | null = null;
/** The same while the playing song moves to another source (JioSaavn, a FLAC): the element reads 0:00 and paused then. */
export const loadingTrack = (): { startSec: number; plays: boolean } | null => {
  if (loading) return loading;
  const moving = decks?.[active]?.engine.pending;
  return moving ? { startSec: moving.at, plays: moving.playing } : null;
};

/** Where the playing song is, in seconds, whether its audio is in the element yet or not. */
export function positionNow(): number {
  const { status, nowPlaying } = usePlayer.getState();
  const audio = getAudio();
  // A song that failed leaves the element at 0:00, or with the one before it.
  if (!audio || !nowPlaying || status === 'error') return resumeSec;
  return loadingTrack()?.startSec ?? audio.currentTime;
}

/**
 * Play or pause, and seek, for a song whose audio isn't in the element yet: kept for when it is.
 * False when it is, and the element takes them itself.
 */
function wantOfLoading(change: { at?: number; playing?: boolean }): boolean {
  if (!loadingTrack()) return false;
  decks?.[active]?.engine.want(change);
  if (change.at !== undefined) resumeSec = change.at;
  if (loading) loading = { startSec: change.at ?? loading.startSec, plays: change.playing ?? loading.plays };
  if (change.playing !== undefined) usePlayer.setState({ status: !change.playing ? 'paused' : loading ? 'loading' : 'buffering' });
  return true;
}

// ---- Trying again once YouTube can be reached -----------------------------------------

/** Waits between tries while the browser thinks it's online; offline, it waits for the browser to say it's back. */
const RETRY_AFTER_SEC = [5, 15, 30, 60];
let retries = 0;
let stopRetry: (() => void) | null = null;

/** Gives up waiting for the connection: something else was asked for. */
export function stopRetrying(): void {
  stopRetry?.();
  stopRetry = null;
}

/** The song failed for want of a connection: it starts again by itself, where it was, once there is one. */
function retryWhenReachable(): void {
  stopRetrying();
  const token = loadToken;
  const again = () => {
    stopRetrying();
    const { status, index } = usePlayer.getState();
    if (token !== loadToken || status !== 'error') return;
    trackLog.i('trying again after the connection failed');
    void startAt(index, { startSec: resumeSec, retry: true });
  };
  const wait = navigator.onLine ? RETRY_AFTER_SEC[retries++] : undefined;
  const timer = wait === undefined ? 0 : window.setTimeout(again, wait * 1000);
  window.addEventListener('online', again);
  stopRetry = () => {
    clearTimeout(timer);
    window.removeEventListener('online', again);
  };
}

interface SavedSession {
  queue: QueueEntry[];
  index: number;
  positionSec: number;
  /** Under shuffle, each row's place in the order it's to go back to. */
  order?: (number | null)[];
}

/**
 * The queue and the place in the playing track as the last visit left them,
 * loaded paused: Play picks up where the listener stopped instead of a blank player.
 */
function restoredSession(): Pick<PlayerState, 'queue' | 'index' | 'nowPlaying' | 'status'> {
  const empty = { queue: [], index: -1, nowPlaying: null, status: 'idle' as const };
  try {
    const saved = JSON.parse(localStorage.getItem(SESSION_KEY) ?? 'null') as SavedSession | null;
    if (!saved || !Array.isArray(saved.queue)) return empty;
    const queue = saved.queue.filter((e) => typeof e?.track?.videoId === 'string' && typeof e.entryId === 'string');
    const entry = queue[saved.index];
    if (!entry) return empty;
    if (Array.isArray(saved.order)) {
      canonical = new Map(saved.queue.flatMap((e, i) => (typeof saved.order![i] === 'number' ? [[e.entryId, saved.order![i]] as const] : [])));
    }
    resumeSec = Number.isFinite(saved.positionSec) ? Math.max(0, saved.positionSec) : 0;
    return { queue, index: saved.index, nowPlaying: hintOf(entry.track), status: 'paused' };
  } catch {
    return empty;
  }
}

/** At most this many entries are kept: what played a long while ago isn't worth the storage. */
const SAVED_QUEUE_LIMIT = 300;

function saveSession() {
  const { queue, index } = usePlayer.getState();
  // Someone else's room isn't this listener's queue.
  if (partyHooks?.inParty()) return;
  try {
    if (index < 0 || !queue.length) return localStorage.removeItem(SESSION_KEY);
    const from = Math.max(0, Math.min(index - 50, queue.length - SAVED_QUEUE_LIMIT));
    const positionSec = positionNow();
    const kept = queue.slice(from, from + SAVED_QUEUE_LIMIT);
    const order = canonical;
    const saved: SavedSession = { queue: kept, index: index - from, positionSec, ...(order && { order: kept.map((e) => order.get(e.entryId) ?? null) }) };
    localStorage.setItem(SESSION_KEY, JSON.stringify(saved));
  } catch {
    /* Full or blocked storage: the queue just isn't kept. */
  }
}

let saveTimer = 0;
function scheduleSave() {
  if (saveTimer) return;
  saveTimer = window.setTimeout(() => {
    saveTimer = 0;
    saveSession();
  }, 1000);
}

const restored = restoredSession();

/** A play() cut short by the next load (AbortError) is routine; anything else is worth a warning. */
function playRefused(what: string, error: unknown): void {
  if (error instanceof DOMException && error.name === 'AbortError') trackLog.d(`${what} interrupted by the next load`);
  else trackLog.w(`${what} refused: ${String(error)}`);
}

export const usePlayer = create<PlayerState>()((set, get) => ({
  ...loadSettings(),
  ...restored,
  error: null,
  deck: 0,

  playTracks(tracks, startIndex, source) {
    if (!tracks.length) return;
    if (partyHooks?.suggest([tracks[startIndex] ?? tracks[0]!], true)) return;
    if (connectHooks?.play?.(tracks, startIndex, get().shuffle)) return;
    const { queue, index, shuffle } = get();
    const built = buildContextQueue(queue, index, tracks, startIndex, source);
    if (shuffle) {
      canonical = positions(built.timeline);
      set({ queue: shuffledStartingOrder(built.timeline, built.startIndex, undefined, smartOrder) });
      void startAt(0);
    } else {
      canonical = null;
      set({ queue: built.timeline });
      void startAt(built.startIndex);
    }
    intent();
  },

  playTrack(track, source) {
    if (partyHooks?.suggest([track], true)) return;
    if (connectHooks?.play?.([track], 0, false)) return;
    const { queue, index } = get();
    canonical = null;
    set({ queue: buildOneOffQueue(queue, index, track, source) });
    void startAt(0);
    intent();
  },

  async playVideo(videoId, hint = {}) {
    get().playTrack(
      {
        videoId,
        title: hint.title ?? '',
        artists: hint.artist ? [{ name: hint.artist, id: null }] : [],
        album: null,
        durationSec: hint.durationSec ?? null,
        explicit: false,
        thumbnail: hint.artworkUrl ?? null,
        index: null,
        plays: null,
      },
      { title: 'Debug', type: 'other' },
    );
  },

  playNext(tracks, source = null) {
    if (partyHooks?.suggest(tracks, false)) return;
    if (connectHooks?.queue?.(tracks, true)) return;
    insertUser(tracks, source, true);
    intent();
  },

  addToQueue(tracks, source = null) {
    if (partyHooks?.suggest(tracks, false)) return;
    if (connectHooks?.queue?.(tracks, false)) return;
    insertUser(tracks, source, false);
    intent();
  },

  jumpTo(target) {
    const { queue, index } = get();
    if (target === index) return;
    const jumped = applyJump(queue, index, target);
    if (!jumped) return;
    set({ queue: jumped.timeline });
    void startAt(jumped.index);
    intent();
  },

  removeAt(at) {
    const { queue, index } = get();
    if (at === index || at < 0 || at >= queue.length) return;
    set({ queue: queue.filter((_, i) => i !== at), index: at < index ? index - 1 : index });
    void refillAutoplay();
    intent();
  },

  move(from, to) {
    const { queue, index } = get();
    if (from <= index || to <= index || from >= queue.length || to >= queue.length || from === to) return;
    const next = [...queue];
    const [entry] = next.splice(from, 1);
    next.splice(to, 0, entry!);
    set({ queue: next });
    intent();
  },

  clearUpNext() {
    const { queue, index } = get();
    const drop = new Set(upcomingUserQueueIndices(queue.map((e) => e.tier), index));
    set({ queue: queue.filter((_, i) => !drop.has(i)) });
    intent();
  },

  next() {
    if (connectHooks?.intercept({ kind: 'next' })) return;
    if (partyHooks?.intercept({ kind: 'next' })) return;
    void advance(false).then(intent);
  },

  previous() {
    if (connectHooks?.intercept({ kind: 'previous' })) return;
    if (partyHooks?.intercept({ kind: 'previous' })) return;
    const { index, queue, repeat } = get();
    const audio = getAudio();
    if (audio && positionNow() > BACK_RESTARTS_AFTER_SEC) return get().seek(0);
    if (index > 0) void startAt(index - 1);
    else if (repeat === 'all' && queue.length > 1) void startAt(queue.length - 1);
    else return get().seek(0);
    intent();
  },

  togglePlay() {
    if (connectHooks?.intercept({ kind: 'toggle' })) return;
    const audio = getAudio();
    const { nowPlaying, status, index } = get();
    if (!nowPlaying) return;
    if (partyHooks?.intercept({ kind: 'toggle' })) return;
    const coming = loadingTrack();
    if (status !== 'error' && coming) {
      wantOfLoading({ playing: !coming.plays });
    } else if (!audio || status === 'error') {
      // A stopped or failed track starts again from where it was.
      void startAt(index, { startSec: resumeSec });
    } else if (audio.paused) {
      void audio.play().catch((e: unknown) => playRefused('play()', e));
    } else {
      cancelCrossfade();
      audio.pause();
    }
    intent();
  },

  seek(seconds) {
    if (connectHooks?.intercept({ kind: 'seek', ms: seconds * 1000 })) return;
    const audio = getAudio();
    if (!audio) {
      // A restored track not started yet: Play starts it from here.
      if (get().nowPlaying) resumeSec = Math.max(0, seconds);
      return;
    }
    if (partyHooks?.intercept({ kind: 'seek', ms: seconds * 1000 })) return;
    cancelCrossfade();
    if (get().status === 'error') resumeSec = Math.max(0, seconds);
    else if (!wantOfLoading({ at: Math.max(0, seconds) })) {
      audio.currentTime = Math.max(0, Math.min(seconds, audio.duration || seconds));
      updatePositionState();
    }
    intent();
  },

  toggleShuffle() {
    if (connectHooks?.intercept({ kind: 'shuffle' })) return;
    const { queue, index, shuffle } = get();
    const head = queue.slice(0, index + 1);
    const upcoming = queue.slice(index + 1);
    if (!shuffle) {
      canonical = positions(queue);
      const order = shuffledUpcomingOrder(
        upcoming.map((e) => e.tier),
        undefined,
        (indices) => smartOrder(indices.map((i) => ({ i, entry: upcoming[i]! }))).map((x) => x.i),
      );
      set({ shuffle: true, queue: [...head, ...order.map((i) => upcoming[i]!)] });
    } else {
      // Back to the order the queue had, by section; tracks added since keep their place at the end.
      const known = canonical ?? new Map<string, number>();
      const restored = upcoming
        .map((entry, i) => ({ i, at: known.get(entry.entryId) ?? Number.MAX_SAFE_INTEGER - upcoming.length + i }))
        .sort((a, b) => a.at - b.at)
        .map((x) => x.i);
      const order = sectionedOrder(restored, upcoming.map((e) => e.tier));
      canonical = null;
      set({ shuffle: false, queue: [...head, ...order.map((i) => upcoming[i]!)] });
    }
    saveSettings(get());
  },

  cycleRepeat() {
    if (connectHooks?.intercept({ kind: 'repeat' })) return;
    const repeat: RepeatMode = { off: 'all', all: 'one', one: 'off' }[get().repeat] as RepeatMode;
    set({ repeat });
    saveSettings(get());
    if (repeat === 'off') void refillAutoplay(true);
  },

  setAutoplay(autoplay) {
    set({ autoplay });
    saveSettings(get());
    if (autoplay) void refillAutoplay(true);
    else {
      // Turning it off takes the radio out of what's to come.
      const { queue, index } = get();
      set({ queue: queue.filter((e, i) => i <= index || e.tier !== 'autoplay') });
    }
  },

  setVolume(volume) {
    set({ volume: Math.min(1, Math.max(0, volume)), muted: false });
    applyVolumes();
    saveSettings(get());
  },

  toggleMute() {
    set({ muted: !get().muted });
    applyVolumes();
    saveSettings(get());
  },

  setCrossfade(crossfadeSec) {
    set({ crossfadeSec });
    saveSettings(get());
  },

  setNormalize(normalize) {
    set({ normalize });
    applyVolumes();
    saveSettings(get());
  },
}));

// The queue is saved as it changes, and the place in the track every so often and on leaving.
usePlayer.subscribe((state, before) => {
  if (state.queue !== before.queue || state.index !== before.index) scheduleSave();
});
if (typeof window !== 'undefined') {
  window.setInterval(() => {
    if (usePlayer.getState().status === 'playing') saveSession();
  }, 10_000);
  window.addEventListener('pagehide', saveSession);
  document.addEventListener('visibilitychange', () => document.visibilityState === 'hidden' && saveSession());
}

// For browser-driven tests, next to __bcAudio.
if (import.meta.env.DEV) Object.assign(window, { __bcPlayer: usePlayer });

function positions(queue: readonly QueueEntry[]): Map<string, number> {
  return new Map(queue.map((e, i) => [e.entryId, i]));
}

/**
 * Shuffle's order (reco/queueEngine.ts shuffle): artists spread out, songs
 * heard in the last few hours and songs usually skipped further back.
 */
export function smartOrder<T extends QueueEntry | { entry: QueueEntry }>(items: readonly T[], random: () => number = Math.random): T[] {
  return engineShuffle(items, random, profileNow(), (x) => songOfEntry('entry' in x ? x.entry : x));
}

function insertUser(tracks: Track[], source: QueueSource | null, isNext: boolean) {
  if (!tracks.length) return;
  const { queue, index } = usePlayer.getState();
  const entries = tracks.map((t) => asEntry(t, 'user', source));
  if (index < 0) {
    usePlayer.setState({ queue: entries });
    void startAt(0);
    return;
  }
  const at = userQueueInsertionIndex(queue, index, isNext);
  usePlayer.setState({ queue: [...queue.slice(0, at), ...entries, ...queue.slice(at)] });
}

// ---- Loading and moving through the queue -------------------------------------------

/** Loads queue[at] into the deck in front and plays it. `auto` marks a move the player made on its own. */
async function startAt(at: number, { startSec = 0, auto = false, autoplay = true, retry = false } = {}): Promise<void> {
  const state = usePlayer.getState();
  const entry = state.queue[at];
  if (!entry) return;
  cancelCrossfade();
  stopRetrying();
  if (!retry) retries = 0;
  const token = ++loadToken;
  // Where this load starts; kept if it fails, so Try Again starts there too.
  resumeSec = startSec;
  loading = { startSec, plays: autoplay };

  if (!extensionReady()) {
    loading = null;
    usePlayer.setState({
      index: at,
      nowPlaying: { ...hintOf(entry.track), title: entry.track.title || 'Can’t play this here yet' },
      status: 'error',
      error: 'YouTube playback needs the NepTune extension.',
    });
    return;
  }

  usePlayer.setState({ index: at, nowPlaying: hintOf(entry.track), status: 'loading', error: null });
  updateMediaSession(usePlayer.getState().nowPlaying);
  try {
    const all = await getDecks();
    if (token !== loadToken) return;
    const deck = all[active]!;
    all[1 - active]!.engine.stop().catch(() => {});
    deck.gain = 1;
    applyVolumes();
    const track = await deck.engine.load(entry.track.videoId, {
      // Paused or sought before the player itself was there.
      startSec: loading?.startSec ?? startSec,
      autoplay: loading?.plays ?? autoplay,
      hint: searchHintOf(entry.track),
    });
    if (token !== loadToken) return;
    resumeSec = 0;
    retries = 0;
    loading = null;
    setLoudness(deck, track);
    applyTrack(track, entry.track);
    // The element's own events were left alone while it loaded (bindElement).
    usePlayer.setState({ status: deck.audio.paused ? 'paused' : 'playing' });
    afterTrackStarted();
  } catch (error) {
    if (token !== loadToken || (error instanceof Error && error.name === 'SupersededError')) return;
    // Try Again starts where this was to start, or where it was sought to meanwhile.
    const plays = loading?.plays ?? autoplay;
    resumeSec = loading?.startSec ?? startSec;
    loading = null;
    const message = error instanceof Error ? error.message : String(error);
    usePlayer.setState({ status: 'error', error: message });
    // The song before was left sounding until this one answered.
    void decks?.[active]?.engine.stop().catch(() => {});
    // No connection is no reason to skip: every song after it would go the same way.
    if (error instanceof Error && error.name === 'NetworkError') {
      if (plays) retryWhenReachable();
      return;
    }
    // A track the player reached on its own that can't play is skipped, as on the phone.
    if (auto && planNext(true)) {
      trackLog.w(`skipping: ${message}`, entry.track.videoId);
      setTimeout(() => {
        if (token === loadToken) void advance(true);
      }, 1500);
    }
  }
}

type NextPlan = { kind: 'repeat-one' } | { kind: 'index'; queue: QueueEntry[]; index: number };

/**
 * What comes after the playing track, without doing it. `auto` is a track
 * ending (repeat-one replays it); a Next tap moves on regardless.
 */
function planNext(auto: boolean): NextPlan | null {
  const { queue, index, repeat } = usePlayer.getState();
  if (auto && repeat === 'one') return { kind: 'repeat-one' };
  if (index + 1 < queue.length) return { kind: 'index', queue, index: index + 1 };
  if (repeat !== 'off' && queue.length) {
    // Round again: the hand-queued tracks have had their turn; the context repeats.
    const tiers = queue.map((e) => e.tier);
    const played = new Set(playedUserQueueIndices(tiers, index));
    const kept = queue.filter((e, i) => !played.has(i) && (e.tier !== 'user' || i > index));
    // A queue put together by hand, all of it, repeats as it is.
    return { kind: 'index', queue: kept.length ? kept : queue, index: 0 };
  }
  return null;
}

/** The sleep timer's "end of this song": the song ends and nothing follows it. */
let stopAfterCurrent: (() => void) | null = null;
export function setStopAfterCurrent(onStopped: (() => void) | null): void {
  stopAfterCurrent = onStopped;
}

async function advance(auto: boolean): Promise<void> {
  if (auto && stopAfterCurrent) {
    const stopped = stopAfterCurrent;
    stopAfterCurrent = null;
    usePlayer.setState({ status: 'paused' });
    stopped();
    return;
  }
  let plan = planNext(auto);
  if (!plan && usePlayer.getState().autoplay) {
    const token = loadToken;
    await refillAutoplay(true);
    // Another song was started while the radio loaded: that one plays, nothing moves on from it.
    if (token !== loadToken) return;
    plan = planNext(auto);
  }
  if (!plan) {
    // The end: leave the last track loaded and paused, as a music app does.
    if (auto) usePlayer.setState({ status: 'paused' });
    return;
  }
  if (plan.kind === 'repeat-one') {
    const audio = getAudio();
    if (audio) {
      audio.currentTime = 0;
      void audio.play();
    }
    return;
  }
  usePlayer.setState({ queue: plan.queue });
  await startAt(plan.index, { auto });
}

/** Once a track is under way: prune hand-queued tracks already played, and top up AutoPlay. */
function afterTrackStarted() {
  const { queue, index, repeat } = usePlayer.getState();
  const played = new Set(playedUserQueueIndices(queue.map((e) => e.tier), index));
  // With nothing but hand-queued songs to go round, Repeat All needs the ones that played.
  const keepsAll = repeat === 'all' && queue.every((e) => e.tier === 'user');
  if (played.size && !keepsAll) {
    usePlayer.setState({
      queue: queue.filter((_, i) => !played.has(i)),
      index: index - [...played].filter((i) => i < index).length,
    });
  }
  void refillAutoplay();
}

// ---- AutoPlay ---------------------------------------------------------------------

/**
 * How many AutoPlay tracks wait after the playing one (Autoplay.MAX_QUEUED_AUTOPLAY).
 * Topped back up on every track change, as on the phone: a suggestion that
 * starts playing is replaced by a new one at the end, rather than the whole
 * station arriving in one burst once the queue has run dry.
 */
const MAX_QUEUED_AUTOPLAY = 10;
/** The radio being loaded, and the track it is for. */
let refilling: { seed: string; done: Promise<void> } | null = null;
/** The track the last top-up was seeded from, so one track isn't asked about twice. */
let autoplaySeed: string | null = null;
/** Seeds that gave nothing new, so the same empty radio isn't asked for again. */
const exhaustedSeeds = new Set<string>();

const queuedAutoplay = (queue: readonly QueueEntry[], index: number) => queue.slice(index + 1).filter((e) => e.tier === 'autoplay').length;

function refillAutoplay(force = false): Promise<void> {
  const { autoplay, repeat, queue, index } = usePlayer.getState();
  if (!autoplay || repeat !== 'off' || index < 0) return Promise.resolve();
  // A guest plays the host's queue; the host's AutoPlay fills it for everyone.
  if (partyHooks?.inParty()) return Promise.resolve();
  if (MAX_QUEUED_AUTOPLAY - queuedAutoplay(queue, index) <= 0) return Promise.resolve();
  // Seeded from the playing track (loadAutoplayForCurrentTrack), not the queue's tail.
  const seed = queue[index]?.track;
  // A song from the listener's Telegram chats has no YouTube radio to start.
  if (!seed || exhaustedSeeds.has(seed.videoId) || isTelegramSong(seed.videoId)) return Promise.resolve();
  if (refilling?.seed === seed.videoId) return refilling.done;
  if (!force && autoplaySeed === seed.videoId) return Promise.resolve();
  autoplaySeed = seed.videoId;
  // What the listener let play this session leads over what they skipped: after two of
  // AutoPlay's songs skipped in a row, the radio comes from the last song they played
  // through instead (reco/queueEngine.ts seeds).
  const leader = seeds(queue.slice(0, index + 1).map(songOfEntry), ListeningSession.snapshot(), () => true)[0];
  const radioSeed = leader && !exhaustedSeeds.has(leader.videoId) && !isTelegramSong(leader.videoId) ? { videoId: leader.videoId, title: leader.title } : seed;
  // A radio still loading for an earlier track doesn't hold this one up: its answer is
  // dropped when it comes (the track moved on), and this track asks for its own now.
  const run = { seed: seed.videoId, done: Promise.resolve() };
  run.done = (async () => {
    try {
      const { fetchRadio } = await import('@/data/music/api');
      const candidates = await fetchRadio(radioSeed.videoId);
      const current = usePlayer.getState();
      // Still on the same track? One that moved on has its own top-up.
      if (current.queue[current.index]?.track.videoId !== seed.videoId || !current.autoplay || current.repeat !== 'off' || partyHooks?.inParty()) {
        if (autoplaySeed === seed.videoId) autoplaySeed = null;
        return;
      }
      // Counted on the queue as it is now: it may have changed while the radio loaded.
      const needed = MAX_QUEUED_AUTOPLAY - queuedAutoplay(current.queue, current.index);
      if (needed <= 0) return;
      // Everything usable from the radio (nothing queued already, artists capped), then put
      // in the order this listener most likely plays through (learned in this browser from
      // their listens, likes, playlists and this session), spaced by artist and album.
      const usable = extendStation(
        current.queue.map((e) => e.track),
        candidates,
        Infinity,
      );
      if (!usable.length) {
        exhaustedSeeds.add(radioSeed.videoId);
        return;
      }
      const videos = new Set(candidates.filter((c) => c.isVideo).map((c) => c.track.videoId));
      const byId = new Map(usable.map((t) => [t.videoId, t]));
      const ranked = upNext(
        usable.map((t) => songOfTrack(t, 'autoplay', null, videos.has(t.videoId))),
        tasteNow(),
        current.queue.slice(-ARTIST_GAP).map(songOfEntry),
      );
      const extra = ranked.slice(0, needed).map((s) => byId.get(s.videoId)!);
      const source: QueueSource = { title: `${radioSeed.title} Radio`, type: 'radio', id: `RDAMVM${radioSeed.videoId}` };
      usePlayer.setState({ queue: [...current.queue, ...extra.map((t) => asEntry(t, 'autoplay', source))] });
      trackLog.i(`AutoPlay added ${extra.length} tracks from ${radioSeed.title}'s radio`, radioSeed.videoId);
    } catch (error) {
      trackLog.w(`AutoPlay couldn't load the radio: ${String(error)}`, seed.videoId);
      if (autoplaySeed === seed.videoId) autoplaySeed = null;
    } finally {
      if (refilling === run) refilling = null;
    }
  })();
  refilling = run;
  return run.done;
}

/**
 * After a skip, AutoPlay's songs still to come put back in order with it taken
 * in (reco/queueEngine.ts steer). The next song stays: it may be loading or
 * fading in already. Not under shuffle or repeat-one, nor in someone else's room.
 */
export function steerAfterSkip(): void {
  const { queue, index, shuffle, repeat } = usePlayer.getState();
  if (shuffle || repeat === 'one' || index < 0 || partyHooks?.inParty()) return;
  const from = index + 2;
  const tail = queue.slice(from);
  if (tail.filter((e) => e.tier === 'autoplay').length < 2) return;
  const order = steer(tail.map(songOfEntry), tasteNow(), queue.slice(0, from).slice(-ARTIST_GAP).map(songOfEntry));
  if (!order) return;
  // The queue's own entries go back in the new order, so each keeps its id.
  const byId = new Map<string, QueueEntry[]>();
  for (const e of tail) byId.set(e.track.videoId, [...(byId.get(e.track.videoId) ?? []), e]);
  const moved = order.map((s) => byId.get(s.videoId)?.shift()).filter((e): e is QueueEntry => !!e);
  if (moved.length !== tail.length) return;
  usePlayer.setState({ queue: [...queue.slice(0, from), ...moved] });
  trackLog.d('AutoPlay reordered after a skip');
}

// ---- Crossfade ----------------------------------------------------------------------

/**
 * The fade is stepped by a timer, not requestAnimationFrame: Chrome stops
 * frames altogether in a background tab, or a window covered by another,
 * which is where music usually plays from. The new track then sat at volume
 * 0 under the old one's end, silent until the tab was looked at again.
 * Timers keep running there (at most a second apart), and each step works
 * the volumes out from the clock, so a late step only lands further along.
 */
const FADE_STEP_MS = 40;

let fade: { token: number; frame: number; pending: boolean } | null = null;

function cancelCrossfade() {
  if (!fade) return;
  clearTimeout(fade.frame);
  const wasPending = fade.pending;
  fade = null;
  if (!decks) return;
  // Whichever deck isn't in front stops; the one in front plays on at full volume.
  void decks[1 - active]!.engine.stop().catch(() => {});
  decks[active]!.gain = 1;
  applyVolumes();
  if (wasPending) loadToken++;
}

/** Called as the track in front plays: within the crossfade length of its end, start the next one underneath. */
function maybeCrossfade() {
  const state = usePlayer.getState();
  if (!decks || fade || !state.crossfadeSec || state.status !== 'playing' || stopAfterCurrent) return;
  const front = decks[active]!;
  const remaining = front.audio.duration - front.audio.currentTime;
  if (!Number.isFinite(remaining) || remaining > state.crossfadeSec || remaining < 1) return;
  const plan = planNext(true);
  if (!plan || plan.kind !== 'index') return;

  const back = decks[1 - active]!;
  const entry = plan.queue[plan.index]!;
  const token = ++loadToken;
  fade = { token, frame: 0, pending: true };
  back.gain = 0;
  applyVolumes();
  trackLog.i(`crossfading into the next track over ${Math.round(remaining)}s`, entry.track.videoId);

  /** The fade is given up: whatever comes next then starts when this one ends (or fades in, if there is still time). */
  const giveUp = () => {
    fade = null;
    back.gain = 1;
    void back.engine.stop().catch(() => {});
    applyVolumes();
    // If the track in front already ended while this loaded, move on now.
    if (front.audio.ended) void advance(true);
  };

  back.engine
    .load(entry.track.videoId, { autoplay: true, hint: searchHintOf(entry.track) })
    .then((track) => {
      if (!fade || fade.token !== token || !decks) return;
      // The queue may have changed while the track loaded (a song queued or removed, shuffle,
      // AutoPlay's top-up): fade only into what still comes next, in the queue as it is now.
      const now = planNext(true);
      if (now?.kind !== 'index' || now.queue[now.index]?.entryId !== entry.entryId) {
        trackLog.i('the queue changed while the next track loaded; not fading into it', entry.track.videoId);
        return giveUp();
      }
      fade.pending = false;
      const from = front;
      const to = back;
      // The new track is the one playing now, as far as everything else knows.
      active = 1 - active;
      usePlayer.setState((s) => ({ queue: now.queue, index: now.index, deck: s.deck + 1, status: 'playing' }));
      setLoudness(to, track);
      applyTrack(track, entry.track);
      afterTrackStarted();

      const length = Math.max(0.5, Math.min(from.audio.duration - from.audio.currentTime, usePlayer.getState().crossfadeSec)) * 1000;
      const started = performance.now();
      const step = () => {
        if (!fade || fade.token !== token) return;
        const t = Math.min(1, (performance.now() - started) / length);
        // Equal-power: the sum stays level through the middle.
        from.gain = Math.cos((t * Math.PI) / 2);
        to.gain = Math.sin((t * Math.PI) / 2);
        applyVolumes();
        if (t < 1 && !from.audio.ended) fade.frame = window.setTimeout(step, FADE_STEP_MS);
        else {
          fade = null;
          to.gain = 1;
          from.gain = 1;
          void from.engine.stop().catch(() => {});
          applyVolumes();
        }
      };
      step();
    })
    .catch((error: unknown) => {
      if (!fade || fade.token !== token) return;
      trackLog.w(`crossfade load failed: ${String(error)}; the next track starts when this one ends`, entry.track.videoId);
      giveUp();
    });
}

/** The YouTube Music names a track goes by, for searching other catalogs (add-ons, JioSaavn). */
function searchHintOf(track: Track) {
  return { title: track.title, artist: artistNames(track), album: track.album?.name ?? null };
}

function applyTrack(track: LoadedTrack, from?: Track) {
  const nowPlaying: NowPlaying = {
    videoId: track.videoId,
    // YouTube Music metadata (from the queue) beats the video's own title.
    title: from?.title || track.title,
    // Auto-generated YouTube channels are named "Artist - Topic".
    artist: (from && artistNames(from)) || track.author.replace(/ - Topic$/, ''),
    artworkUrl: from?.thumbnail ?? track.thumbnails[0]?.url ?? null,
    durationSec: track.durationSec || from?.durationSec || 0,
    streamInfo: `${track.format} via ${track.client}`,
  };
  usePlayer.setState({ nowPlaying, error: null });
  updateMediaSession(nowPlaying);
  followVideo();
}

/** A music video's picture follows the deck in front (playback/youtube/videoDeck.ts, loaded with the engine). */
function followVideo() {
  const deck = decks?.[active];
  if (!deck) return;
  void import('@/playback/youtube/videoDeck').then((m) => m.followVideo(deck.engine, deck.audio));
}

/** The elements' own events are the source of truth for play state; only the deck in front speaks. */
function bindElement(deck: Deck, n: number) {
  const element = deck.audio;
  const inFront = () => active === n;
  const set = (status: PlayerStatus) => {
    // While a song loads, the element still speaks for the one before it.
    if (!inFront() || loadingTrack()) return;
    if (usePlayer.getState().status === 'error' && status !== 'playing') return;
    usePlayer.setState({ status });
  };
  element.addEventListener('playing', () => set('playing'));
  element.addEventListener('pause', () => {
    if (!element.ended) set('paused');
  });
  element.addEventListener('waiting', () => set('buffering'));
  element.addEventListener('ended', () => {
    // A song picked as this one ended is already on its way: moving on now would skip it.
    if (!inFront() || loading) return;
    // The track ran out before the crossfade's next one could start: give up
    // on the fade and play the next track here. Waiting on it was silence for
    // as long as that load took, which on a slow or failing load (each client
    // gets 15 s for first audio) came to half a minute.
    if (fade?.pending) cancelCrossfade();
    // The queue moving on by itself is the user's intent, as far as a party is concerned.
    void advance(true).then(intent);
  });
  element.addEventListener('timeupdate', () => {
    if (inFront()) maybeCrossfade();
  });
  for (const event of ['durationchange', 'ratechange', 'seeked'] as const) {
    element.addEventListener(event, () => {
      if (inFront()) updatePositionState();
    });
  }
  element.addEventListener('play', () => {
    if (inFront() && !connectHooks?.remote?.() && 'mediaSession' in navigator) navigator.mediaSession.playbackState = 'playing';
  });
  element.addEventListener('pause', () => {
    if (inFront() && !connectHooks?.remote?.() && 'mediaSession' in navigator) navigator.mediaSession.playbackState = 'paused';
  });
}

// ---- Media Session (prompt §5.2 step 6) ---------------------------------------------

let handlersBound = false;

/**
 * The system's media controls (Windows' media flyout, a keyboard's media
 * keys) say again what plays: the device playing elsewhere while this one
 * controls it, otherwise this player's song.
 */
export function refreshMediaSession(): void {
  updateMediaSession(usePlayer.getState().nowPlaying);
  if (!('mediaSession' in navigator) || connectHooks?.remote?.()) return;
  const audio = getAudio();
  navigator.mediaSession.playbackState = audio && !audio.paused ? 'playing' : audio ? 'paused' : 'none';
  updatePositionState();
}

function showRemoteMedia(session: MediaSession, far: RemoteMedia) {
  session.metadata = new MediaMetadata({
    title: far.title,
    artist: far.artist,
    artwork: far.artworkUrl ? [96, 256, 512].map((px) => ({ src: artworkAtPixels(far.artworkUrl!, px), sizes: `${px}x${px}` })) : [],
  });
  session.playbackState = far.playing ? 'playing' : 'paused';
  if (far.durationSec && far.durationSec > 0) {
    try {
      session.setPositionState({ duration: far.durationSec, playbackRate: 1, position: Math.min(Math.max(far.posSec, 0), far.durationSec) });
    } catch {
      // A position just past the end; the next report corrects it.
    }
  }
}

function updateMediaSession(track: NowPlaying | null) {
  if (!('mediaSession' in navigator)) return;
  const session = navigator.mediaSession;
  const far = connectHooks?.remote?.();
  if (far) showRemoteMedia(session, far);
  else if (!track) {
    session.metadata = null;
    return;
  } else {
    session.metadata = new MediaMetadata({
      title: track.title,
      artist: track.artist,
      artwork: track.artworkUrl
        ? [96, 256, 512].map((px) => ({ src: artworkAtPixels(track.artworkUrl!, px), sizes: `${px}x${px}` }))
        : [],
    });
  }

  if (handlersBound) return;
  handlersBound = true;
  const handle = (action: MediaSessionAction, handler: MediaSessionActionHandler | null) => {
    try {
      session.setActionHandler(action, handler);
    } catch {
      // Not every browser knows every action.
    }
  };
  const player = () => usePlayer.getState();
  // Through the store, so a party hears about them like any other press, and
  // the device playing elsewhere (Connect) gets them while this one controls it.
  const playing = () => {
    const far = connectHooks?.remote?.();
    return far ? far.playing : getAudio()?.paused === false;
  };
  const position = () => connectHooks?.remote?.()?.posSec ?? getAudio()?.currentTime ?? 0;
  handle('play', () => !playing() && player().togglePlay());
  handle('pause', () => playing() && player().togglePlay());
  handle('seekto', (details) => {
    if (details.seekTime !== undefined) player().seek(details.seekTime);
  });
  handle('seekbackward', (details) => player().seek(position() - (details.seekOffset ?? 10)));
  handle('seekforward', (details) => player().seek(position() + (details.seekOffset ?? 10)));
  handle('previoustrack', () => player().previous());
  handle('nexttrack', () => player().next());
}

function updatePositionState() {
  const audio = getAudio();
  if (connectHooks?.remote?.()) return;
  if (!audio || !('mediaSession' in navigator) || !Number.isFinite(audio.duration) || audio.duration <= 0) return;
  try {
    navigator.mediaSession.setPositionState({
      duration: audio.duration,
      playbackRate: audio.playbackRate,
      position: Math.min(audio.currentTime, audio.duration),
    });
  } catch {
    // Position past duration during a seek; the next event corrects it.
  }
}

// ---- The party's door (party/partySync.ts): moves the player, reports nothing ----------

const PARTY_SOURCE: QueueSource = { title: 'Listen Together', type: 'queue' };

export const partyPlayer = {
  /** Puts the party's running order on the player at [index], at [startSec]; starts it only when [play]. */
  load(tracks: Track[], tiers: ('user' | 'autoplay')[], index: number, startSec: number, play: boolean, source: QueueSource = PARTY_SOURCE): Promise<void> {
    canonical = null;
    usePlayer.setState({ queue: tracks.map((t, i) => asEntry(t, tiers[i] ?? 'user', source)) });
    return startAt(index, { startSec, autoplay: play });
  },
  play(): void {
    if (loadingTrack()) return void wantOfLoading({ playing: true });
    const audio = getAudio();
    if (audio?.paused) void audio.play().catch((e: unknown) => playRefused('party play()', e));
  },
  pause(): void {
    if (loadingTrack()) return void wantOfLoading({ playing: false });
    const audio = getAudio();
    if (audio && !audio.paused) {
      cancelCrossfade();
      audio.pause();
    }
  },
  seekTo(seconds: number): void {
    const audio = getAudio();
    if (!audio) return;
    cancelCrossfade();
    if (wantOfLoading({ at: Math.max(0, seconds) })) return;
    audio.currentTime = Math.max(0, seconds);
    updatePositionState();
  },
  /** The playback speed, for nudging a guest back into step without a seek; 1 is normal. */
  setRate(rate: number): void {
    const audio = getAudio();
    if (audio && Math.abs(audio.playbackRate - rate) > 0.001) audio.playbackRate = rate;
  },
  /** Replaces everything after the playing track; the playing track is left alone. */
  setUpcoming(tracks: Track[], tiers: ('user' | 'autoplay')[]): void {
    const { queue, index } = usePlayer.getState();
    if (index < 0) return;
    usePlayer.setState({ queue: [...queue.slice(0, index + 1), ...tracks.map((t, i) => asEntry(t, tiers[i] ?? 'user', PARTY_SOURCE))] });
  },
};

