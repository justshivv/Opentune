// @vitest-environment happy-dom
import { beforeEach, expect, it, vi } from 'vitest';
import type { Track } from '@/data/music/types';
import type { Candidate } from '@/playback/queue/builder';

/*
 * The on-device engine (reco/) as the player uses it: AutoPlay's songs ranked
 * by what the listener lets play, the radio turned back after skips, a skip
 * steering what's still to come, and shuffle spreading artists.
 */

const fake = vi.hoisted(() => ({
  radios: [] as { seed: string; answer: (candidates: Candidate[]) => void }[],
  loads: [] as { videoId: string; answer: () => void }[],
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
const ids = (queue: { track: Track }[]) => queue.map((e) => e.track.videoId);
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

async function setup() {
  const { queryClient } = await import('@/lib/queryClient');
  const { extensionQueryKey } = await import('@/extension/useExtension');
  queryClient.setQueryData(extensionQueryKey, { info: { capabilities: ['yt'] } });
  const player = await import('./player');
  const reco = {
    ...(await import('@/reco/listenLog')),
    ...(await import('@/reco/session')),
    ...(await import('@/reco/song')),
    ...(await import('@/playback/queue/timeline')),
  };
  const stop = (await import('@/playback/listens')).startListenLearning();
  return { ...player, reco, stop };
}

/** A history where the listener lets Fav play and skips Skipper. */
function history(log: { add: (r: { videoId: string; artist: string; durationSec: number; playedAt: number; listenedMs: number }) => void }) {
  const day = 24 * 60 * 60_000;
  for (let i = 0; i < 10; i++) log.add({ videoId: `f${i}`, artist: 'Fav', durationSec: 200, playedAt: Date.now() - (i + 2) * day, listenedMs: 195_000 });
  for (let i = 0; i < 5; i++) log.add({ videoId: `x${i}`, artist: 'Skipper', durationSec: 200, playedAt: Date.now() - (i + 2) * day, listenedMs: 3_000 });
}

beforeEach(() => {
  localStorage.clear();
  vi.resetModules();
  fake.radios = [];
  fake.loads = [];
});

it('puts AutoPlay’s songs in the order the listener most likely lets them play', async () => {
  const { usePlayer, reco, stop } = await setup();
  history(reco.ListenLog);
  usePlayer.getState().playTrack(track('a', 'Someone'), { title: 'A', type: 'other' });
  (await pendingLoad('a')).answer();
  (await pendingRadio('a')).answer([
    { track: track('s0', 'Skipper'), isVideo: false },
    { track: track('o0', 'Other'), isVideo: false },
    { track: track('f0', 'Fav'), isVideo: false },
  ]);
  await vi.waitFor(() => expect(usePlayer.getState().queue).toHaveLength(4));
  const added = ids(usePlayer.getState().queue).slice(1);
  expect(added[0]).toBe('f0');
  expect(added.at(-1)).toBe('s0');
  stop();
});

it('asks the radio of the last song let play after two of AutoPlay’s are skipped', async () => {
  const { usePlayer, reco, stop } = await setup();
  const now = Date.now();
  reco.ListeningSession.record(reco.songOfTrack(track('p', 'Loved'), 'context'), 190_000, 200_000, true, now - 3_000);
  reco.ListeningSession.record(reco.songOfTrack(track('s1', 'Meh1'), 'autoplay'), 3_000, 200_000, false, now - 2_000);
  reco.ListeningSession.record(reco.songOfTrack(track('s2', 'Meh2'), 'autoplay'), 3_000, 200_000, false, now - 1_000);
  usePlayer.getState().playTrack(track('z', 'Zed'), { title: 'Z', type: 'other' });
  (await pendingLoad('z')).answer();
  (await pendingRadio('p')).answer([{ track: track('r0', 'R'), isVideo: false }]);
  await vi.waitFor(() => expect(ids(usePlayer.getState().queue)).toEqual(['z', 'r0']));
  expect(usePlayer.getState().queue[1]!.source?.id).toBe('RDAMVMp');
  stop();
});

it('steers AutoPlay’s songs after a skip, leaving the next one', async () => {
  const { usePlayer, reco, stop } = await setup();
  history(reco.ListenLog);
  usePlayer.getState().setAutoplay(false);
  const radio = { title: 'Radio', type: 'radio' as const };
  usePlayer.getState().playTrack(track('a', 'Someone'), { title: 'A', type: 'other' });
  (await pendingLoad('a')).answer();
  await settle();
  usePlayer.setState((s) => ({
    queue: [
      ...s.queue,
      ...[track('n', 'Next'), track('m', 'Then'), track('s0', 'Skipper'), track('o0', 'Other'), track('f0', 'Fav')].map((t) => reco.asEntry(t, 'autoplay', radio)),
    ],
  }));
  usePlayer.setState({ status: 'playing' });
  // Skipped five seconds in.
  const realNow = Date.now.bind(Date);
  const later = vi.spyOn(Date, 'now').mockImplementation(() => realNow() + 5_000);
  usePlayer.getState().next();
  await pendingLoad('n');
  await vi.waitFor(() => expect(ids(usePlayer.getState().queue).slice(3)[0]).toBe('f0'));
  later.mockRestore();
  const after = ids(usePlayer.getState().queue);
  expect(after.slice(0, 3)).toEqual(['a', 'n', 'm']);
  expect(after.at(-1)).toBe('s0');
  // The skip is in the session and the log.
  expect(reco.ListeningSession.snapshot().skippedIds.has('a')).toBe(true);
  expect(reco.ListenLog.records()[0]).toMatchObject({ videoId: 'a', artist: 'Someone' });
  stop();
});

it('spreads artists when shuffle is turned on', async () => {
  const { usePlayer, stop } = await setup();
  usePlayer.getState().setAutoplay(false);
  const list = Array.from({ length: 30 }, (_, i) => track(`t${i}`, `Artist ${i % 5}`));
  usePlayer.getState().playTracks(list, 0, { title: 'A Playlist', type: 'playlist' });
  (await pendingLoad('t0')).answer();
  usePlayer.getState().toggleShuffle();
  const queue = usePlayer.getState().queue;
  expect(new Set(ids(queue))).toEqual(new Set(ids(list.map((t) => ({ track: t })))));
  const upcoming = queue.slice(1).map((e) => e.track.artists[0]!.name);
  expect(upcoming.every((a, i) => i === 0 || upcoming[i - 1] !== a)).toBe(true);
  stop();
});

it('times a listen by the time it actually plays', async () => {
  const { reco } = await setup();
  const { ListenClock } = await import('@/playback/listens');
  const clock = new ListenClock();
  const a = reco.asEntry(track('a'), 'context', null);
  const b = reco.asEntry(track('b'), 'autoplay', null);
  expect(clock.observe(a, false, null, 0)).toBeNull();
  clock.observe(a, true, 180, 1_000);
  clock.observe(a, false, 180, 11_000); // paused for a minute
  clock.observe(a, true, 180, 71_000);
  const done = clock.observe(b, false, null, 81_000)!;
  expect(done).toMatchObject({ heardMs: 20_000, lengthMs: 180_000, startedAt: 1_000 });
  expect(done.song.videoId).toBe('a');
  // Never played: nothing to learn.
  expect(clock.observe(a, false, null, 90_000)).toBeNull();
});

it('counts the song playing before it ends, and keeps it when the app closes', async () => {
  const { usePlayer, reco, stop } = await setup();
  const { listenUnderWay } = await import('@/playback/listens');
  const clock = vi.spyOn(Date, 'now').mockReturnValue(1_000_000);
  usePlayer.setState({ queue: [reco.asEntry(track('a'), 'context', null)], index: 0, status: 'playing' });
  clock.mockReturnValue(1_045_000);
  // Replay counts it while it plays; the history has it only once it ends.
  expect(listenUnderWay()).toMatchObject({ heardMs: 45_000, startedAt: 1_000_000 });
  expect(reco.ListenLog.records()).toHaveLength(0);
  window.dispatchEvent(new Event('pagehide'));
  expect(reco.ListenLog.records()[0]).toMatchObject({ videoId: 'a', listenedMs: 45_000, playedAt: 1_000_000 });
  // Written at once: the app may be gone before a delayed save.
  expect(JSON.parse(localStorage.getItem('opentune:reco:listens')!)).toHaveLength(1);
  expect(listenUnderWay()).toBeNull();
  clock.mockRestore();
  stop();
});
