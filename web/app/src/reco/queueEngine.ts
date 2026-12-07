import type { ListenerProfile } from './profile';
import type { SessionSnapshot } from './session';
import { albumOf, artistOf, type RecoSong } from './song';
import { TasteModel, type Taste } from './tasteModel';
import { roughness, type SongTraits } from './traits';

/**
 * How the songs to come are chosen and put in order, for AutoPlay, after a
 * skip, and for shuffle: a port of the phone's QueueEngine.kt. It works from
 * three things, all in this browser: the radio's picks, TasteModel's chance
 * that the listener plays each one through (which takes in ListenerProfile,
 * the long view, and ListeningSession, this session), and a few rules for a
 * queue that sounds right:
 *
 *  - the likeliest songs first, but not the same artist within ARTIST_GAP
 *    songs, nor two from one album in a row, where anything else can go there;
 *  - about the session's discoveryShare of the songs by artists new to the
 *    listener, more or fewer as this session shows they want;
 *  - the next radio follows what they played through rather than what they skipped;
 *  - a skip reorders AutoPlay's songs still to come, so the next ones follow what they let play;
 *  - where how the songs sound has been read (SongTraits), each one follows
 *    the last smoothly in tempo, key and energy, as far as the scores allow.
 */

/** The same artist isn't placed again within this many songs, where it can be helped. */
export const ARTIST_GAP = 3;
/** How many songs the next radio is based on, the last queued one included. */
export const MAX_SEEDS = 3;
/** How far back through the queue the other seeds can come from. */
const SEED_WINDOW = 12;
/** How far below the best song a song of the wanted kind (new or familiar) may score and still go first. */
const SLACK = 0.15;
/** How far back a song heard just now goes, as a share of the list. */
const FATIGUE_PUSH = 0.35;
/** How far back a song the listener always skips goes. */
const SKIPPED_PUSH = 0.25;
/** How far forward a song they keep playing comes. */
const LOVED_PULL = 0.08;
/** How much of its score a song can lose for following the one before it roughly. */
const TRANSITION = 0.12;
/** Rougher than this, a step is worth easing in a shuffle. */
const JARRING = 0.55;

const distinctBy = <T>(items: readonly T[], key: (t: T) => string): T[] => {
  const seen = new Set<string>();
  return items.filter((t) => {
    const k = key(t);
    if (seen.has(k)) return false;
    seen.add(k);
    return true;
  });
};

/**
 * AutoPlay's songs in the order to play them: [candidates] in the radio's
 * order, scored with [taste], then laid out by [sequence]. [before] is the
 * queue they follow, whose last few artists count for the spacing.
 */
export function upNext(candidates: readonly RecoSong[], taste: Taste, before: readonly RecoSong[] = []): RecoSong[] {
  if (candidates.length <= 1) return [...candidates];
  const scored = candidates.map((s, i) => [s, TasteModel.score(s, 1 - i / candidates.length, taste)] as const);
  return sequence(scored, before, taste.profile.knows, taste.session.discoveryShare(), taste.traits, TasteModel.smoothness());
}

/**
 * [scored] songs (each with its chance of being played through) in play order.
 * Each place takes the best song left that keeps the artist and album rules,
 * preferring a new artist while fewer than [discovery] of the songs so far are
 * new, or a familiar one otherwise, as long as it scores within SLACK of the
 * best. When nothing keeps the rules, the rules loosen rather than the queue
 * stopping. [known] says which artists the listener has played.
 *
 * Where [traits] knows how two songs sound, a song that would follow the one
 * before it roughly (see roughness) loses up to TRANSITION of its score for
 * that place (times [smoothness]), so a song a little less likely but smoother
 * after this one can go first.
 */
export function sequence(
  scored: readonly (readonly [RecoSong, number])[],
  before: readonly RecoSong[],
  known: (artist: string) => boolean,
  discovery: number,
  traits: (song: RecoSong) => SongTraits | null = () => null,
  /** How much flowing matters to this listener (see TasteModel.smoothness). */
  smoothness = 1,
): RecoSong[] {
  const pool = distinctBy(scored, ([s]) => s.videoId).sort((a, b) => b[1] - a[1]);
  const out: RecoSong[] = [];
  const recent = before.slice(-(ARTIST_GAP - 1)).map(artistOf);
  const last = before.at(-1);
  let lastAlbum = last ? albumOf(last) : null;
  let previous = last ? traits(last) : null;
  let fresh = 0;
  while (pool.length) {
    const keeps = (s: RecoSong, gap: number) => {
      const album = albumOf(s);
      return !recent.slice(-gap).includes(artistOf(s)) && (album == null || album !== lastAlbum);
    };
    let eligible = pool.filter(([s]) => keeps(s, ARTIST_GAP - 1));
    if (!eligible.length) eligible = pool.filter(([s]) => keeps(s, 1));
    if (!eligible.length) eligible = pool;
    const from = previous;
    const here = from
      ? eligible.map(([s, score]) => [s, score - TRANSITION * smoothness * roughness(from, traits(s))] as const).sort((a, b) => b[1] - a[1])
      : eligible;
    const best = here[0]!;
    // The first song is a familiar one where the scores allow; new artists come in after.
    const wantNew = fresh < discovery * out.length;
    const song = (here.find(([s, score]) => !known(s.artist) === wantNew && score >= best[1] - SLACK) ?? best)[0];
    pool.splice(
      pool.findIndex(([s]) => s.videoId === song.videoId),
      1,
    );
    out.push(song);
    if (!known(song.artist)) fresh++;
    recent.push(artistOf(song));
    while (recent.length > ARTIST_GAP) recent.shift();
    lastAlbum = albumOf(song);
    previous = traits(song);
  }
  return out;
}

/**
 * The songs to base more radio on: the last one queued, then earlier ones
 * walking back through the end of the queue, one per artist, so a queue that
 * moved between artists carries on from all of them, not only the last.
 * [usable] says which songs have radio at all (Autoplay.seeds).
 */
export function queueSeeds(queue: readonly RecoSong[], usable: (s: RecoSong) => boolean): RecoSong[] {
  const last = queue.at(-1);
  if (!last || !usable(last)) return [];
  const picked = [last];
  const artists = new Set([artistOf(last)]);
  for (const song of queue.slice(0, -1).slice(-SEED_WINDOW).reverse()) {
    if (picked.length >= MAX_SEEDS) break;
    if (!usable(song) || picked.some((p) => p.videoId === song.videoId)) continue;
    if (!artists.has(artistOf(song))) {
      artists.add(artistOf(song));
      picked.push(song);
    }
  }
  return picked;
}

/**
 * The songs to base more radio on, the first counting most. Normally the
 * queue's last song and earlier ones by other artists (see queueSeeds); songs
 * the listener skipped this session make way for ones they played through.
 * After two or more of AutoPlay's songs skipped in a row, the last song they
 * played through leads instead, so the radio turns back towards what they wanted.
 */
export function seeds(queue: readonly RecoSong[], session: SessionSnapshot, usable: (s: RecoSong) => boolean): RecoSong[] {
  const base = queueSeeds(queue, usable);
  if (!base.length || !session.events.length) return base;
  const last = base[0]!;
  const liked = session.playedThrough.filter(usable);
  const others = distinctBy(
    [...base.slice(1).filter((s) => !session.skippedIds.has(s.videoId)), ...liked].filter((s) => s.videoId !== last.videoId),
    artistOf,
  ).filter((s) => artistOf(s) !== artistOf(last));
  const first = liked[0];
  const leader = first && session.autoplaySkipStreak >= 2 && first.videoId !== last.videoId ? first : null;
  if (leader) return [leader, last, ...others.filter((s) => s.videoId !== leader.videoId)].slice(0, MAX_SEEDS);
  return [last, ...others].slice(0, MAX_SEEDS);
}

/**
 * After a skip: AutoPlay's songs in [upcoming] (the songs after the next one,
 * which stays as it is: it may be loading or fading in already) put back in
 * order with what the listener just did taken in. Other songs keep their
 * places; AutoPlay's take the places AutoPlay's had. Null when nothing would move.
 */
export function steer(upcoming: readonly RecoSong[], taste: Taste, before: readonly RecoSong[]): RecoSong[] | null {
  const slots = upcoming.flatMap((s, i) => (s.tier === 'autoplay' ? [i] : []));
  if (slots.length < 2) return null;
  const auto = slots.map((i) => upcoming[i]!);
  const scored = auto.map((s, i) => [s, TasteModel.score(s, 1 - i / auto.length, taste)] as const);
  const order = sequence(scored, before, taste.profile.knows, taste.session.discoveryShare(), taste.traits, TasteModel.smoothness());
  if (order.every((s, i) => s.videoId === auto[i]!.videoId)) return null;
  const out = [...upcoming];
  slots.forEach((at, k) => {
    out[at] = order[k]!;
  });
  return out;
}

/** Fisher–Yates with [random]. */
function shuffledWith<T>(items: readonly T[], random: () => number): T[] {
  const out = [...items];
  for (let i = out.length - 1; i > 0; i--) {
    const j = Math.floor(random() * (i + 1));
    [out[i], out[j]] = [out[j]!, out[i]!];
  }
  return out;
}

/**
 * A shuffled order for [songs] that doesn't bunch artists: each artist's songs
 * are spread evenly through the list from a random start, with a little jitter
 * so it doesn't feel like a pattern. With a [profile], what the listener does
 * with each song moves it: songs heard in the last few hours and songs they
 * usually skip go further back, songs they play again and again come a little
 * sooner. Then, where how the songs sound is known, a song that would jar after
 * the one before swaps with its neighbour when that flows better. Different
 * every time, by [random].
 */
export function shuffle<T>(songs: readonly T[], random: () => number, profile: ListenerProfile | null, song: (item: T) => RecoSong): T[] {
  if (songs.length < 2) return [...songs];
  const push = (item: T): number => {
    if (!profile) return 0;
    const id = song(item).videoId;
    const affinity = profile.songAffinity(id);
    return profile.fatigue(id) * FATIGUE_PUSH + (affinity < 0 ? -affinity * SKIPPED_PUSH : -affinity * LOVED_PULL) - profile.repeats(id) * LOVED_PULL;
  };
  const groups = new Map<string, T[]>();
  for (const item of songs) {
    const k = artistOf(song(item));
    const g = groups.get(k);
    if (g) g.push(item);
    else groups.set(k, [item]);
  }
  const placed: [T, number][] = [];
  for (const group of groups.values()) {
    const n = group.length;
    const start = random() / n;
    shuffledWith(group, random)
      .map((item) => [item, push(item)] as const)
      .sort((a, b) => a[1] - b[1])
      .forEach(([item, p], i) => {
        const jitter = ((random() - 0.5) * 0.2) / n;
        placed.push([item, start + i / n + jitter + p]);
      });
  }
  const key = (item: T) => artistOf(song(item));
  const spread = spaced(
    placed.sort((a, b) => a[1] - b[1]).map(([item]) => item),
    key,
  );
  return profile ? smoothed(spread, key, (item) => profile.traits(song(item).videoId)) : spread;
}

/**
 * [ordered] with jarring steps eased: where going from one song to the next is
 * rough (see roughness) and swapping the second with the one after it makes
 * the three flow better, without putting an artist next to itself, they swap.
 * One pass, so the order stays mostly as it was.
 */
export function smoothed<T>(ordered: readonly T[], key: (item: T) => string, traits: (item: T) => SongTraits | null): T[] {
  if (ordered.length < 3) return [...ordered];
  const out = [...ordered];
  const rough = (a: number, b: number) => (a < 0 || b >= out.length ? 0 : roughness(traits(out[a]!), traits(out[b]!)));
  const sameArtist = (a: number, b: number) => a >= 0 && b < out.length && key(out[a]!) === key(out[b]!);
  const swap = (i: number) => {
    [out[i], out[i + 1]] = [out[i + 1]!, out[i]!];
  };
  for (let i = 1; i < out.length - 1; i++) {
    if (rough(i - 1, i) < JARRING) continue;
    const now = rough(i - 1, i) + rough(i, i + 1) + rough(i + 1, i + 2);
    swap(i);
    const swapped = rough(i - 1, i) + rough(i, i + 1) + rough(i + 1, i + 2);
    const clash = sameArtist(i - 1, i) || sameArtist(i, i + 1) || sameArtist(i + 1, i + 2);
    if (swapped >= now - 0.05 || clash) swap(i);
  }
  return out;
}

/** [ordered] with a song that would follow its own artist moved to the next place where it doesn't. */
export function spaced<T>(ordered: readonly T[], key: (item: T) => string): T[] {
  const out: T[] = [];
  const waiting: T[] = [];
  for (const item of ordered) {
    const k = key(item);
    if (out.length && key(out.at(-1)!) === k) waiting.push(item);
    else {
      out.push(item);
      const next = waiting.findIndex((w) => key(w) !== k);
      if (next >= 0) out.push(...waiting.splice(next, 1));
    }
  }
  // What's left goes where it breaks the fewest runs.
  for (const item of waiting) {
    const k = key(item);
    let at = out.length;
    for (let i = 0; i <= out.length; i++) {
      if ((i === 0 || key(out[i - 1]!) !== k) && (i === out.length || key(out[i]!) !== k)) {
        at = i;
        break;
      }
    }
    out.splice(at, 0, item);
  }
  return out;
}
