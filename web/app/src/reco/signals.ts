import { ListeningHabits } from './habits';
import { LikedSongs, ListenLog } from './listenLog';
import { PlaylistListens } from './playlistListens';
import { ListenerProfile } from './profile';
import { ListeningSession, outcomeOf, type Outcome } from './session';
import { artistKey, type RecoSong } from './song';
import { Taste, TasteModel } from './tasteModel';
import { SongTraitStore } from './traits';

/**
 * Where the engine's signals meet: what the player hands in when a song ends,
 * and what it reads back when it ranks AutoPlay or shuffles. Everything stays
 * in this browser.
 */

/** A song the listener chose themselves teaches the model this much of a full step (PlaybackService.OWN_CHOICE_WEIGHT). */
export const OWN_CHOICE_WEIGHT = 0.4;

/** Everything known now, for ranking: the listen log, the likes, this session, the playlists played. */
export function tasteNow(now = Date.now()): Taste {
  const records = ListenLog.records();
  return Taste.now(records, LikedSongs.current(records), now);
}

/** The listener's long view, for the shuffles. */
export function profileNow(now = Date.now()): ListenerProfile {
  const records = ListenLog.records();
  return ListenerProfile.current(records, LikedSongs.current(records).artists, now);
}

/**
 * What the listener did with [song] (let it play, skipped it, stopped part
 * way), heard for [heardMs] from [startedAt], goes to what chooses the songs to
 * come: the taste model learns from every song (AutoPlay's the most), the
 * habits from AutoPlay's, the session and the playlists played from take every
 * song in, and the listen kept for the long view. Null when nothing was heard.
 */
export function learnFromListen(
  song: RecoSong,
  heardMs: number,
  lengthMs: number | null,
  startedAt: number,
  now = Date.now(),
  /** What Replay shows of the listen: the album's name and the cover. */
  shown: { albumName: string | null; thumbnail: string | null } | null = null,
): Outcome | null {
  if (!(heardMs > 0)) return null;
  const outcome = outcomeOf(heardMs, lengthMs);
  const records = ListenLog.records();
  const artist = artistKey(song.artist);
  const familiar = !!artist && records.some((r) => r.playedAt < startedAt - 1_000 && artistKey(r.artist) === artist);
  // Learned before this listen joins the session and the log, so the song is judged as it stood when it was chosen.
  if (outcome !== 'partial') {
    const through = outcome === 'through';
    TasteModel.learn(song, through, Taste.now(records, LikedSongs.current(records), now), 0.5, song.tier === 'autoplay' ? 1 : OWN_CHOICE_WEIGHT);
    if (song.tier === 'autoplay') ListeningHabits.observe(familiar, through);
  }
  ListeningSession.record(song, heardMs, lengthMs, familiar, now);
  PlaylistListens.record(song, outcome, now);
  // Read for a while only: played again, its reading is kept longer (see TRAITS_KEEP_MS).
  if (outcome !== 'skipped') SongTraitStore.touch(song.videoId, now);
  if (heardMs >= 1_000) {
    ListenLog.add({
      videoId: song.videoId, artist: song.artist, durationSec: song.durationSec, playedAt: startedAt, listenedMs: heardMs,
      title: song.title, albumName: shown?.albumName ?? null, thumbnail: shown?.thumbnail ?? null,
    });
  }
  return outcome;
}
