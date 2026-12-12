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
const INVITE = /opentune-connect:v2:([A-Za-z0-9_-]{43})/;
const SECRET = /opentune-connect:v1:([A-Za-z0-9_-]{43})/;

/** What the account keeps: the invite, or (from before invites) the group's secret itself, each base64url. */
export type Kept = { invite: string } | { secret: string };

export const description = async (group: ConnectGroup) =>
  `Lets your NepTune devices find each other. Keep it private; deleting it only stops them joining by themselves.\n${PREFIX}${(await ConnectInvite.forAccount(group)).encoded}`;

/** What any text from the playlist's page keeps, or null. */
export function keptIn(text: string): Kept | null {
  const invite = INVITE.exec(text)?.[1];
  if (invite) return { invite };
  const secret = SECRET.exec(text)?.[1];
  return secret ? { secret } : null;
}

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

async function find(): Promise<string | null> {
  const yt = await getSignedInnertube();
  const page = await yt.actions.execute('/browse', { browseId: 'FEmusic_liked_playlists', client: 'YTMUSIC' });
  return pick(page.data);
}

/** What the account keeps, or null when there's nothing yet. */
export async function read(): Promise<Kept | null> {
  const id = await find();
  if (!id) return null;
  const yt = await getSignedInnertube();
  const page = await yt.actions.execute('/browse', { browseId: id.startsWith('VL') ? id : `VL${id}`, client: 'YTMUSIC' });
  return keptIn(JSON.stringify(page.data));
}

/** Puts [group] in the account: the playlist made if it isn't there, its description changed if it is. */
export async function write(group: ConnectGroup): Promise<void> {
  const id = await find();
  const text = await description(group);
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
