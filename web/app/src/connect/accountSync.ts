import { createPlaylist } from '@/data/music/api';
import { CONNECT_PLAYLIST_TITLE, isConnectPlaylistTitle } from '@/data/music/library';
import { getSignedInnertube } from '@/playback/youtube/innertube';
import { ConnectGroup } from './group';
import { ConnectInvite } from './invite';

/**
 * Lets every device signed in to the person's YouTube account join their group by
 * itself, as ConnectAccountSync.kt does on the phone: the description of a private,
 * empty playlist named [TITLE] keeps the group's account invite. Not the secret: a
 * device that finds the invite knocks, and a device of the group lets it in. Playlists
 * from before kept the secret itself (`v1`); those are still read, and the invite
 * replaces the secret.
 */
export const TITLE = CONNECT_PLAYLIST_TITLE;
const PREFIX = 'opentune-connect:v2:';
/** The invite's bytes, and after a colon which of the account's invites it is (none: the first). */
const INVITE = /opentune-connect:v2:([A-Za-z0-9_-]{43})(?::([0-9]{1,6}))?/;
const SECRET = /opentune-connect:v1:([A-Za-z0-9_-]{43})/;
/**
 * Groups left because their secret got out (their tags, which say nothing of the secret): their devices that
 * come back follow without telling anyone under them, and don't change them again. Older versions read only
 * the lines above, and ignore this one. As ConnectAccountSync.kt.
 */
const LEFT_PREFIX = 'opentune-connect:left:';
const LEFT = /opentune-connect:left:([0-9a-f]{32}(?:,[0-9a-f]{32}){0,7})/;
const TAG = /^[0-9a-f]{32}$/;
/**
 * The tag of the group whose invite it is, on a line of its own (older versions read only the invite's line):
 * a device that knows that group was left doesn't knock there, and a device of a group left behind can't lead
 * the others back into it through the account.
 */
const GROUP_PREFIX = 'opentune-connect:group:';
const GROUP = /opentune-connect:group:([0-9a-f]{32})/;
/** How many left groups the account names (the newest). */
export const MAX_LEFT = 8;

/** What the account keeps: the invite (and which), or (from before invites) the group's secret itself, each base64url. */
export type Kept = { invite: string; epoch: number; left: string[]; group?: string } | { secret: string };

export async function description(group: ConnectGroup, epoch = 0, left: string[] = []): Promise<string> {
  const named = left.filter((t, i) => TAG.test(t) && left.indexOf(t) === i).slice(-MAX_LEFT);
  return `Lets your NepTune devices find each other. Keep it private; deleting it only stops them joining by themselves.\n${PREFIX}${(await ConnectInvite.forAccount(group, epoch)).bare}${epoch > 0 ? `:${epoch}` : ''}`
    + `\n${GROUP_PREFIX}${group.tag}`
    + (named.length ? `\n${LEFT_PREFIX}${named.join(',')}` : '');
}

/** What any text from the playlist's page keeps, or null. */
export function keptIn(text: string): Kept | null {
  const m = INVITE.exec(text);
  if (m) {
    const group = GROUP.exec(text)?.[1];
    return { invite: m[1]!, epoch: Number(m[2] ?? 0), left: LEFT.exec(text)?.[1]?.split(',') ?? [], ...(group ? { group } : {}) };
  }
  const secret = SECRET.exec(text)?.[1];
  return secret ? { secret } : null;
}

/**
 * What a browser does on finding a secret from before invites ([kept], which a device not updated yet
 * writes back) where its own group is [mine] (made first if it had none), as ConnectAccountSync.afterOldSecret:
 * its own group's invite goes back in the account, and whether this group's secret was in the account in the
 * clear (to be changed). The secret found is never joined: it was in the clear, and may be one left because of
 * that, written back by a device that missed the change.
 */
export const afterOldSecret = (mine: string, kept: string) => ({ write: mine, seen: mine === kept });

type Json = Record<string, unknown>;
const textOf = (v: unknown): string => {
  const runs = (v as { runs?: { text?: string }[] } | undefined)?.runs;
  return runs?.map((r) => r.text ?? '').join('') ?? '';
};
const browseIdOf = (v: unknown): string | null => {
  const id = (v as { navigationEndpoint?: { browseEndpoint?: { browseId?: string } } } | undefined)?.navigationEndpoint?.browseEndpoint?.browseId;
  return typeof id === 'string' ? id : null;
};

/** The id of the playlist named [TITLE] (or its post-rename name) in a library page's JSON, or null. */
export function pick(page: unknown): string | null {
  const stack: unknown[] = [page];
  while (stack.length) {
    const node = stack.pop();
    if (!node || typeof node !== 'object') continue;
    const o = node as Json;
    if (o.title && isConnectPlaylistTitle(textOf(o.title))) {
      const runs = (o.title as { runs?: unknown[] }).runs ?? [];
      const id = browseIdOf(o) ?? runs.map(browseIdOf).find(Boolean) ?? null;
      if (id) return id;
    }
    for (const value of Object.values(o)) if (value && typeof value === 'object') stack.push(value);
  }
  return null;
}

/** What to ask for the library's next page with, or null on its last. */
export function morePlaylists(page: unknown): string | null {
  const stack: unknown[] = [page];
  while (stack.length) {
    const node = stack.pop();
    if (!node || typeof node !== 'object') continue;
    const o = node as Json;
    const token = (o.nextContinuationData as Json | undefined)?.continuation
      ?? ((o.continuationItemRenderer as { continuationEndpoint?: { continuationCommand?: { token?: unknown } } } | undefined)?.continuationEndpoint?.continuationCommand?.token);
    if (typeof token === 'string' && token) return token;
    for (const value of Object.values(o)) if (value && typeof value === 'object') stack.push(value);
  }
  return null;
}

/** As far as the library is looked through: 20 pages is some 500 playlists. */
const MAX_PAGES = 20;

async function find(): Promise<string | null> {
  const yt = await getSignedInnertube();
  let page: unknown = (await yt.actions.execute('/browse', { browseId: 'FEmusic_liked_playlists', client: 'YTMUSIC' })).data;
  // A library is listed a page at a time: with many playlists, this one is further down.
  for (let pages = 1; ; pages++) {
    const id = pick(page);
    if (id) return id;
    const more = pages < MAX_PAGES ? morePlaylists(page) : null;
    if (!more) return null;
    page = (await yt.actions.execute('/browse', { continuation: more, client: 'YTMUSIC' })).data;
  }
}

/** What the account keeps, or null when there's nothing yet. */
export async function read(): Promise<Kept | null> {
  const id = await find();
  if (!id) return null;
  const yt = await getSignedInnertube();
  const page = await yt.actions.execute('/browse', { browseId: id.startsWith('VL') ? id : `VL${id}`, client: 'YTMUSIC' });
  return keptIn(JSON.stringify(page.data));
}

/** Puts [group]'s invite in the account: the playlist made if it isn't there, its description changed if it is. */
export async function write(group: ConnectGroup, epoch = 0, left: string[] = []): Promise<void> {
  const id = await find();
  const text = await description(group, epoch, left);
  if (!id) {
    await createPlaylist(TITLE, [], text);
    return;
  }
  const yt = await getSignedInnertube();
  await yt.actions.execute('/browse/edit_playlist', {
    playlistId: id.replace(/^VL/, ''),
    actions: [{ action: 'ACTION_SET_PLAYLIST_DESCRIPTION', playlistDescription: text }],
    client: 'YTMUSIC',
  });
}
