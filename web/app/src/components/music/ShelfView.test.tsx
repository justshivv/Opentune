// @vitest-environment happy-dom
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act } from 'react';
import { createRoot } from 'react-dom/client';
import { MemoryRouter } from 'react-router';
import { afterEach, expect, it } from 'vitest';
import type { Track } from '@/data/music/types';
import { usePlayer } from '@/state/player';
import { TrackShelf } from './ShelfView';

(globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true;

const track = (id: string, title: string): Track => ({
  videoId: id,
  title,
  artists: [{ name: 'An Artist', id: null }],
  album: null,
  durationSec: 200,
  explicit: false,
  thumbnail: null,
  index: null,
  plays: null,
});
const tracks = [track('song00000001', 'First'), track('song00000002', 'Second'), track('song00000003', 'Third')];

let root: ReturnType<typeof createRoot> | null = null;
afterEach(() => {
  act(() => root?.unmount());
  root = null;
  document.body.innerHTML = '';
});

function render(radio: boolean) {
  const host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
  const client = new QueryClient({ defaultOptions: { queries: { retry: false, enabled: false } } });
  act(() =>
    root!.render(
      <QueryClientProvider client={client}>
        <MemoryRouter>
          <TrackShelf title="A Shelf" tracks={tracks} source={{ title: 'A Shelf', type: 'home' }} radio={radio} />
        </MemoryRouter>
      </QueryClientProvider>,
    ),
  );
}

const play = (title: string) => document.querySelector<HTMLButtonElement>(`button[aria-label="Play ${title}"]`)!;
const playing = () => {
  const { queue, index } = usePlayer.getState();
  return { now: queue[index]?.track.videoId, upNext: queue.slice(index + 1).map((e) => e.track.videoId) };
};

it('plays a song from Recently Played on its own, for AutoPlay to follow with its radio', () => {
  usePlayer.setState({ queue: [], index: -1 });
  render(true);
  act(() => play('Second').click());
  // Not the rest of the shelf: those songs have nothing to do with this one.
  expect(playing()).toEqual({ now: 'song00000002', upNext: [] });
});

it("plays an artist's Top Songs as a list, from the song picked", () => {
  usePlayer.setState({ queue: [], index: -1 });
  render(false);
  act(() => play('Second').click());
  expect(playing()).toEqual({ now: 'song00000002', upNext: ['song00000003'] });
});
