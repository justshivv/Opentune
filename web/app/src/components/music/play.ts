import type { ArtistRef, MusicItem, Track } from '@/data/music/types';
import { asEntry, type QueueSource } from '@/playback/queue/timeline';
import { toast } from '@/components/Toast';
import { smartOrder, usePlayer } from '@/state/player';

/** A shelf or search item as a queue track. */
export function toTrack(item: Track | MusicItem, fallbackArtwork?: string | null): Track {
  if ('videoId' in item) return item.thumbnail || !fallbackArtwork ? item : { ...item, thumbnail: fallbackArtwork };
  return {
    videoId: item.id,
    title: item.title,
    artists: item.artists,
    album: item.album,
    durationSec: item.durationSec,
    explicit: item.explicit,
    thumbnail: item.thumbnail ?? fallbackArtwork ?? null,
    index: null,
    plays: null,
  };
}

/** One song on its own (Search, Home, a shelf): the queue is that song, then AutoPlay. */
export function playTrack(item: Track | MusicItem, fallbackArtwork?: string | null, source?: QueueSource) {
  const track = toTrack(item, fallbackArtwork);
  usePlayer.getState().playTrack(track, source ?? { title: track.title, type: 'other' });
}

export interface ListContext {
  source: QueueSource;
  /** Album artwork, for tracks that have none of their own. */
  fallbackArtwork?: string | null | undefined;
  /** The album's artists, for tracks credited to nobody. */
  fallbackArtists?: ArtistRef[] | undefined;
}

function prepared(tracks: Track[], { fallbackArtwork, fallbackArtists }: ListContext): Track[] {
  return tracks.map((t) => {
    const withArt = toTrack(t, fallbackArtwork);
    return withArt.artists.length || !fallbackArtists ? withArt : { ...withArt, artists: fallbackArtists };
  });
}

/** An album, playlist or list of songs, from [startIndex]: the list becomes the queue's context. */
export function playList(tracks: Track[], startIndex: number, context: ListContext) {
  usePlayer.getState().playTracks(prepared(tracks, context), startIndex, context.source);
}

/**
 * The header's Shuffle: shuffle on, and the list from the track the shuffle
 * puts first, so it doesn't open on a song heard an hour ago (smartOrder).
 */
export function shuffleList(tracks: Track[], context: ListContext) {
  if (!tracks.length) return;
  const player = usePlayer.getState();
  if (!player.shuffle) player.toggleShuffle();
  const list = prepared(tracks, context);
  const first = smartOrder(list.map((track, i) => ({ i, entry: asEntry(track, 'context', context.source) })))[0]?.i ?? 0;
  player.playTracks(list, first, context.source);
}

/** A whole album or playlist after what's playing ([next]) or at the end of the queue. */
export function queueList(tracks: Track[], context: ListContext, next: boolean) {
  if (!tracks.length) return;
  const player = usePlayer.getState();
  const list = prepared(tracks, context);
  if (next) player.playNext(list, context.source);
  else player.addToQueue(list, context.source);
  toast(`${next ? 'Playing next' : 'Added to queue'}: ${context.source.title}`);
}
