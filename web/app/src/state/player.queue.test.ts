// @vitest-environment happy-dom
import { beforeEach, expect, it, vi } from 'vitest';
import type { Track } from '@/data/music/types';
import type { Candidate } from '@/playback/queue/builder';

/*
 * The queue follows the song that plays: a radio or a crossfade that was
 * asked for one song and answers once another has started doesn't land on it.
 */

const fake = vi.hoisted(() => ({
  /** Each fetchRadio call, by seed, answered when the test says so. */
  radios: [] as { seed: string; answer: (candidates: Candidate[]) => void }[],
  /** Each engine load, answered when the test says so. */
  loads: [] as { videoId: string; answer: () => void }[],
  /** What the engine was told about a song still loading. */
  wants: [] as { playing?: boolean }[],
}));

vi.mock('@/data/music/api', () => ({
  fetchRadio: (seed: string) => new Promise<Candidate[]>((answer) => fake.radios.push({ seed, answer })),
}));
vi.mock('@/playback/youtube/videoDeck', () => ({ followVideo: () => {} }));
vi.mock('@/playback/youtube/engine', () => ({
  YouTubeEngine: class {
    onFatal = () => {};
    onRecovered = () => {};
    load(videoId: string) {
      return new Promise((resolve) =>
        fake.loads.push({
          videoId,
          answer: () => resolve({ videoId, title: videoId, author: 'An Artist', durationSec: 200, thumbnails: [], client: 'WEB_REMIX', format: '251 opus', loudnessDb: null }),
        }),
      );
    }
    pending = null;
    want(change: { playing?: boolean }) {
      fake.wants.push(change);
    }
    hold() {}
    begin() {}
    stop() {
      return Promise.resolve();
    }
  },
}));

const track = (id: string, artist = 'An Artist'): Track => ({
  videoId: id,
  title: `Song ${id}`,
  artists: [{ name: artist, id: null }],
  album: null,
  durationSec: 200,
  explicit: false,
  thumbnail: null,
  index: null,
  plays: null,
});
/** A radio of [count] songs by different artists, so the per-artist caps keep them all. */
const radio = (prefix: string, count = 3): Candidate[] =>
  Array.from({ length: count }, (_, i) => ({ track: track(`${prefix}${i}`, `${prefix} artist ${i}`), isVideo: false }));

async function player() {
  const { queryClient } = await import('@/lib/queryClient');
  const { extensionQueryKey } = await import('@/extension/useExtension');
  queryClient.setQueryData(extensionQueryKey, { info: { capabilities: ['yt'] } });
  return import('./player');
}

const ids = (queue: { track: Track }[]) => queue.map((e) => e.track.videoId);
/** Lets the awaited loads and imports settle. */
const settle = async () => {
  for (let i = 0; i < 10; i++) await new Promise((resolve) => setTimeout(resolve, 0));
};
function found<T>(list: () => T[], test: (item: T) => boolean, what: string): Promise<T> {
  return vi.waitFor(() => {
    const item = list().find(test);
    if (!item) throw new Error(`nothing yet: ${what}`);
    return item;
  });
}
const pendingLoad = (videoId: string) => found(() => fake.loads, (l) => l.videoId === videoId, `load of ${videoId}`);
const pendingRadio = (seed: string) => found(() => fake.radios, (r) => r.seed === seed, `radio for ${seed}`);

beforeEach(() => {
  localStorage.clear();
  vi.resetModules();
  fake.radios = [];
  fake.loads = [];
  fake.wants = [];
});

it('gives a song started while the last one’s radio still loads a radio of its own', async () => {
  const { usePlayer } = await player();
  usePlayer.getState().playTrack(track('a'), { title: 'A', type: 'other' });
  (await pendingLoad('a')).answer();
  const forA = await pendingRadio('a');

  // B starts before A's radio has answered.
  usePlayer.getState().playTrack(track('b'), { title: 'B', type: 'other' });
  (await pendingLoad('b')).answer();
  const forB = await pendingRadio('b');

  // A's radio comes late: it is not B's up next.
  forA.answer(radio('ra'));
  await settle();
  expect(ids(usePlayer.getState().queue)).toEqual(['b']);

  forB.answer(radio('rb'));
  await vi.waitFor(() => expect(ids(usePlayer.getState().queue)).toEqual(['b', 'rb0', 'rb1', 'rb2']));
  const { queue, index } = usePlayer.getState();
  expect(queue[index]!.track.videoId).toBe('b');
  expect(queue.slice(1).every((e) => e.tier === 'autoplay' && e.source?.id === 'RDAMVMb')).toBe(true);
});

it('does not move on from a song started while Next waited for the radio', async () => {
  const { usePlayer } = await player();
  usePlayer.getState().playTrack(track('a'), { title: 'A', type: 'other' });
  (await pendingLoad('a')).answer();
  const forA = await pendingRadio('a');

  // Next at the end of the queue waits for A's radio; meanwhile an album is started from its second song.
  usePlayer.getState().next();
  usePlayer.getState().playTracks([track('c1'), track('c2'), track('c3')], 1, { title: 'An Album', type: 'album' });
  forA.answer(radio('ra'));
  await settle();

  const { queue, index, nowPlaying } = usePlayer.getState();
  expect(nowPlaying?.videoId).toBe('c2');
  expect(queue[index]!.track.videoId).toBe('c2');
  expect(fake.loads.map((l) => l.videoId)).toEqual(['a', 'c2']);
});

it('crossfades only into what still comes next once the next song has loaded', async () => {
  const { usePlayer, getAudio } = await player();
  usePlayer.getState().setAutoplay(false);
  usePlayer.getState().setCrossfade(6);
  usePlayer.getState().playTracks([track('a'), track('b'), track('c')], 0, { title: 'An Album', type: 'album' });
  (await pendingLoad('a')).answer();
  await settle();
  usePlayer.setState({ status: 'playing' });

  // Four seconds left of A: B starts loading underneath it.
  const audio = getAudio()!;
  Object.defineProperty(audio, 'duration', { value: 200, configurable: true });
  Object.defineProperty(audio, 'currentTime', { value: 196, configurable: true, writable: true });
  audio.dispatchEvent(new Event('timeupdate'));
  const forB = await pendingLoad('b');

  // B is taken out of Up Next before it has loaded.
  const { queue } = usePlayer.getState();
  usePlayer.getState().removeAt(queue.findIndex((e) => e.track.videoId === 'b'));
  forB.answer();
  await settle();

  // A still plays and C is next; B didn't come back.
  const after = usePlayer.getState();
  expect(after.queue[after.index]!.track.videoId).toBe('a');
  expect(ids(after.queue)).toEqual(['a', 'c']);
  expect(after.nowPlaying?.videoId).toBe('a');
});

it('crossfades into the next song in the queue as it is now, not as it was when the fade began', async () => {
  const { usePlayer, getAudio } = await player();
  usePlayer.getState().setAutoplay(false);
  usePlayer.getState().setCrossfade(6);
  usePlayer.getState().playTracks([track('a'), track('b'), track('c')], 0, { title: 'An Album', type: 'album' });
  (await pendingLoad('a')).answer();
  await settle();
  usePlayer.setState({ status: 'playing' });

  const audio = getAudio()!;
  Object.defineProperty(audio, 'duration', { value: 200, configurable: true });
  Object.defineProperty(audio, 'currentTime', { value: 196, configurable: true, writable: true });
  audio.dispatchEvent(new Event('timeupdate'));
  const forB = await pendingLoad('b');

  // C is taken out while B loads; B is still next.
  const { queue } = usePlayer.getState();
  usePlayer.getState().removeAt(queue.findIndex((e) => e.track.videoId === 'c'));
  forB.answer();
  await vi.waitFor(() => expect(usePlayer.getState().nowPlaying?.videoId).toBe('b'));

  const after = usePlayer.getState();
  expect(after.queue[after.index]!.track.videoId).toBe('b');
  expect(ids(after.queue)).toEqual(['a', 'b']);
});

it('Repeat All goes round a queue put together by hand', async () => {
  const { usePlayer, getAudio } = await player();
  usePlayer.getState().setAutoplay(false);
  usePlayer.getState().addToQueue([track('a'), track('b')]);
  (await pendingLoad('a')).answer(); await settle();
  usePlayer.getState().cycleRepeat();
  usePlayer.getState().next(); (await pendingLoad('b')).answer(); await settle();
  usePlayer.setState({status:'playing'});
  getAudio()!.dispatchEvent(new Event('ended')); await settle();
  const s = usePlayer.getState();
  expect({ repeat: s.repeat, now: s.nowPlaying?.videoId, status: s.status, loads: fake.loads.map((l) => l.videoId) }).toEqual({ repeat: 'all', now: 'a', status: 'loading', loads: ['a', 'b', 'a'] });
});
it('Repeat All goes round a queue handed over from the phone', async () => {
  const { usePlayer, getAudio, partyPlayer } = await player();
  usePlayer.setState({ repeat: 'all' });
  void partyPlayer.load([track('a'), track('b')], ['user', 'user'], 1, 0, true);
  (await pendingLoad('b')).answer(); await settle();
  getAudio()!.dispatchEvent(new Event('ended')); await settle();
  expect(usePlayer.getState().nowPlaying?.videoId).toBe('a');
});
it('a sleep timer running out while the next song loads keeps it from starting', async () => {
  const { usePlayer, getAudio } = await player();
  const { useSleepTimer } = await import('@/state/sleepTimer');
  usePlayer.getState().setAutoplay(false);
  usePlayer.getState().playTracks([track('a'), track('b')], 0, { title: 'x', type: 'album' });
  (await pendingLoad('a')).answer(); await settle();
  usePlayer.getState().next(); const b = await pendingLoad('b');
  expect(usePlayer.getState().status).toBe('loading');
  useSleepTimer.getState().set(0.001); await new Promise((r) => setTimeout(r, 150));
  // The engine is told not to start the song, and the player shows it paused once it's there.
  expect(fake.wants).toEqual([{ playing: false }]);
  b.answer(); await settle();
  expect(getAudio()!.paused).toBe(true);
  expect({ timer: useSleepTimer.getState().endsAt, status: usePlayer.getState().status }).toEqual({ timer: null, status: 'paused' });
});
it('Shuffle turned off after a reload gives the list its order back', async () => {
  const { usePlayer } = await player();
  usePlayer.getState().setAutoplay(false);
  const all = Array.from({ length: 12 }, (_, i) => track(`s${i}`, `artist ${i}`));
  usePlayer.getState().playTracks(all, 0, { title: 'x', type: 'album' });
  (await pendingLoad('s0')).answer(); await settle();
  usePlayer.getState().toggleShuffle();
  window.dispatchEvent(new Event('pagehide'));
  vi.resetModules();
  const again = await player();
  expect(again.usePlayer.getState().shuffle).toBe(true);
  again.usePlayer.getState().toggleShuffle();
  expect(ids(again.usePlayer.getState().queue)).toEqual(all.map((t) => t.videoId));
});
