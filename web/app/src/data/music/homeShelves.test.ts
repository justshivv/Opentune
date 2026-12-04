import { describe, expect, it } from 'vitest';
import { YTMusic } from 'youtubei.js';
import { mapHome } from './mappers';
import { tidyHomeResponse } from './homeShelves';

// A Home page in YouTube Music's own shape, cut down to what YouTube.js and mapHome read. (The
// captured fixtures are kept out of git, so this test carries its own.)
const playlist = (n: number) => ({ musicTwoRowItemRenderer: {
  title: { runs: [{ text: `Mix ${n}` }] },
  subtitle: { runs: [{ text: 'Artist' }] },
  thumbnailRenderer: { musicThumbnailRenderer: { thumbnail: { thumbnails: [{ url: `https://i.example.test/${n}=w226-h226`, width: 226, height: 226 }] } } },
  navigationEndpoint: { browseEndpoint: { browseId: `VLPL${n}`, browseEndpointContextSupportedConfigs: {
    browseEndpointContextMusicConfig: { pageType: 'MUSIC_PAGE_TYPE_PLAYLIST' } } } },
} });
const carousel = (title: string, from: number) => ({ musicCarouselShelfRenderer: {
  header: { musicCarouselShelfBasicHeaderRenderer: { title: { runs: [{ text: title }] } } },
  contents: [0, 1, 2, 3].map((i) => playlist(from + i)),
} });
const fixture = () => ({ contents: { singleColumnBrowseResultsRenderer: { tabs: [{ tabRenderer: { selected: true, content: {
  sectionListRenderer: { contents: [carousel('Mixed for you', 0), carousel('Trending', 10)] } } } }] } } });
const actions = { session: { context: { client: {} } } } as never;
const sections = (data: any) => data.contents.singleColumnBrowseResultsRenderer.tabs[0].tabRenderer.content.sectionListRenderer.contents;

// Home as signed-in YouTube Music sent it in December 2026: a shelf kind YouTube.js doesn't know
// among the carousels. Its inner shape isn't known here, so this one wraps ordinary items in a
// view-model-style shelf, and a second holds nothing readable at all.
function withNewShelves() {
  const data = fixture();
  const carousel = sections(data).find((s: any) => s.musicCarouselShelfRenderer).musicCarouselShelfRenderer;
  sections(data).splice(1, 0,
    { musicGridCarouselShelfViewModel: {
      header: { sectionHeaderViewModel: { title: { content: 'Listen again' } } },
      items: carousel.contents.slice(0, 4),
    } },
    { musicSomethingNewViewModel: { banner: { text: 'Nothing to play here' } } });
  return { success: true, status_code: 200, data } as never;
}

describe('Home with shelves YouTube.js does not know', () => {
  it('fails as it did before the tidying', () => {
    expect(() => new YTMusic.HomeFeed(withNewShelves(), actions)).toThrow(/Expected node of any type/);
  });

  it('loads: unknown shelves with items become ordinary rows, the rest are left out', () => {
    const before = sections(fixture()).length;
    const feed = new YTMusic.HomeFeed(tidyHomeResponse(withNewShelves() as { data: unknown }) as never, actions);
    const shelves = mapHome(feed);
    expect(feed.sections?.length).toBe(before + 1);
    const grid = shelves.find((s) => s.title === 'Listen again');
    expect(grid?.items.length).toBe(4);
  });

  it('leaves a page YouTube.js reads as it is', () => {
    const plain = { success: true, status_code: 200, data: fixture() };
    expect(JSON.stringify(tidyHomeResponse(plain))).toBe(JSON.stringify({ ...plain, data: fixture() }));
  });

  it('tidies the pages that follow too', () => {
    const data = { continuationContents: { sectionListContinuation: { contents: [
      { musicCarouselShelfRenderer: { contents: [] } }, { musicGridCarouselShelfViewModel: {} }] } } };
    tidyHomeResponse({ data });
    expect(data.continuationContents.sectionListContinuation.contents.map((s) => Object.keys(s)[0])).toEqual(['musicCarouselShelfRenderer']);
  });
});
