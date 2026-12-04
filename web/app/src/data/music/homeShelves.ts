// YouTube.js reads Home's sections strictly: one shelf of a kind it doesn't know (in December
// 2026, signed-in Home began sending "musicGridCarouselShelfViewModel") and the whole page fails
// with "Expected node of any type MusicCarouselShelf, MusicTasteBuilderShelf". So Home's
// responses are tidied before YouTube.js sees them: a shelf it reads is left as it is, an unknown
// one holding ordinary items (songs, albums, playlists) becomes an ordinary shelf, and anything
// else is left out, so the rest of the page still shows.

const KNOWN = new Set(['musicCarouselShelfRenderer', 'musicTastebuilderShelfRenderer']);
const ITEM_KINDS = ['musicTwoRowItemRenderer', 'musicResponsiveListItemRenderer'];

type Json = Record<string, unknown>;
const isObject = (value: unknown): value is Json => typeof value === 'object' && value !== null && !Array.isArray(value);

/** The first list, depth first, whose entries are all items a carousel holds. */
function findItems(node: unknown, depth = 0): Json[] | null {
  if (depth > 8) return null;
  if (Array.isArray(node)) {
    if (node.length && node.every((entry) => isObject(entry) && ITEM_KINDS.some((kind) => kind in entry))) return node as Json[];
    for (const entry of node) {
      const found = findItems(entry, depth + 1);
      if (found) return found;
    }
    return null;
  }
  if (!isObject(node)) return null;
  for (const value of Object.values(node)) {
    const found = findItems(value, depth + 1);
    if (found) return found;
  }
  return null;
}

/** A shelf title: the first text under a header or title key, as runs or as plain content. */
function findTitle(node: unknown, depth = 0, underTitle = false): string | null {
  if (depth > 6 || node === null || typeof node !== 'object') return null;
  if (Array.isArray(node)) return null; // the items' own titles are not the shelf's
  const json = node as Json;
  if (underTitle) {
    const runs = json.runs;
    if (Array.isArray(runs) && isObject(runs[0]) && typeof runs[0].text === 'string') return runs.map((r) => (isObject(r) ? String(r.text ?? '') : '')).join('');
    if (typeof json.content === 'string') return json.content;
    if (typeof json.text === 'string') return json.text;
  }
  for (const [key, value] of Object.entries(json)) {
    const found = findTitle(value, depth + 1, underTitle || /title|header/i.test(key));
    if (found?.trim()) return found.trim();
  }
  return null;
}

/** A section of Home as YouTube.js can read it, or null to leave it out. */
export function readableSection(section: unknown): Json | null {
  if (!isObject(section)) return null;
  const kind = Object.keys(section)[0];
  if (kind && KNOWN.has(kind)) return section;
  const items = findItems(section);
  if (!items) return null;
  const title = findTitle(section);
  return {
    musicCarouselShelfRenderer: {
      ...(title ? { header: { musicCarouselShelfBasicHeaderRenderer: { title: { runs: [{ text: title }] } } } } : {}),
      contents: items,
    },
  };
}

function tidyList(holder: unknown) {
  if (!isObject(holder) || !Array.isArray(holder.contents)) return;
  holder.contents = holder.contents.map(readableSection).filter((s): s is Json => s !== null);
}

/** Tidies a Home browse response (the first page or a continuation) in place, and returns it. */
export function tidyHomeResponse<T extends { data?: unknown }>(response: T): T {
  const data = response.data;
  if (!isObject(data)) return response;
  const tabs = (data.contents as Json | undefined)?.singleColumnBrowseResultsRenderer as Json | undefined;
  for (const tab of Array.isArray(tabs?.tabs) ? tabs.tabs : []) {
    const content = isObject(tab) && isObject(tab.tabRenderer) ? (tab.tabRenderer.content as Json | undefined) : undefined;
    tidyList(content?.sectionListRenderer);
  }
  tidyList((data.continuationContents as Json | undefined)?.sectionListContinuation);
  return response;
}
