import { describe, expect, it, vi } from 'vitest';
import { unison } from './providers';

const answer = vi.hoisted(() => ({ body: '' }));
vi.mock('./http', () => ({ lyricsGet: async () => answer.body, urlWith: (url: string) => url }));

const query = { videoId: 'playingvid0', title: 'Explorer', artist: 'Justice', durationMs: 0, album: null };
const body = (data: object) => JSON.stringify({ success: true, data: { lyrics: '[00:01.00] One', format: 'lrc', ...data } });

describe('unison', () => {
  it('links the entry and whoever submitted it', async () => {
    answer.body = body({ videoId: 'Ugr4KKK_SqY', submitter: { keyId: 'a80e', displayName: 'boidu' } });
    expect((await unison(query as never))?.credit).toEqual({
      songUrl: 'https://unison.betterlyrics.org/song/Ugr4KKK_SqY',
      submitter: 'boidu',
      submitterUrl: 'https://unison.betterlyrics.org/curator/a80e',
    });
  });

  it('links the song alone when nobody is named', async () => {
    answer.body = body({ videoId: 'Ugr4KKK_SqY' });
    expect((await unison(query as never))?.credit).toEqual({
      songUrl: 'https://unison.betterlyrics.org/song/Ugr4KKK_SqY',
      submitter: null,
      submitterUrl: null,
    });
  });
});
