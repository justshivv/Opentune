import { create } from 'zustand';
import { toast } from '@/components/toastStore';
import type { Track } from '@/data/music/types';
import { getAudio, loadingTrack, partyPlayer, refreshMediaSession, setConnectHooks, usePlayer, type RemoteMedia } from '@/state/player';
import { toRoomTrack } from '@/together/room';
import { qualityLabel } from '@/shell/quality';
import { useAppearance } from '@/state/appearance';
import { useLyricsSettings } from '@/lyrics/settings';
import { ConnectGroup } from './group';
import { ConnectDoors, ConnectInvite, knock, KEPT_MS, type Joined, type Knock, type KnockOffer, type KnockRequest } from './invite';
import type { CTrack } from './messages';
import { ConnectSession, controllingOf, DOORS, meant, positionAt, type ConnectPlayer, type ConnectView, type Device, type Snapshot } from './session';
import { oneTab, type Turn } from './oneTab';
import { PlayMail } from './playMail';
import { PlaysSync } from './playsSync';
import { AddonMail } from './addonMail';
import { AddonsSync, dropOldAddonSync, forgetAddonSync, type AddonSyncChoice } from './addonsSync';
import { fromPhone, isEmpty, withSources, type PhoneSettings, type WebSettings } from './sharedSettings';
import { deviceForm, savedName } from './deviceName';

/**
 * Connect on the web: this browser is one of the person's devices, sees what
 * the others play, controls it and hands playback between them. The same
 * group and messages as the Android app's Connect.
 */

const STORE_KEY = 'opentune:connect';
const MAX_FORMER = 3;
const SOURCE = { title: 'From your devices', type: 'queue' as const };

interface Saved {
  secret: string | null;
  id: string;
  name: string;
  enabled: boolean;
  /** May the key be kept in the YouTube account? null until asked, once, after signing in. */
  accountSync: boolean | null;
  /** Groups this browser was in before, listened to for their devices that missed a merge. */
  former: string[];
  /** Share plays with the other devices, for Replay (see playMail.ts). On unless turned off. */
  syncPlays: boolean;
  /** Share the audio add-on list with the other devices (see addonMail.ts). Off unless turned on. */
  syncAddons: boolean;
  /** Which of the account's invites the group uses (ConnectInvite.forAccount): a new one after newAccountInvite. */
  accountEpoch: number;
  /**
   * The tag of a group whose secret this browser found in the account in the clear (a device not updated
   * wrote it there): it's changed for a new one once every device heard knows invites with a code (see
   * secretSeen). Only for that group: in another one, there's nothing to change.
   */
  secretSeenTag: string | null;
  /** Groups the account names as left because their secret got out (their tags, newest last); written back with the invite. */
  leftTags: string[];
  /**
   * Groups other devices said were left (a presence's `left`, or the answer letting this browser in): they may
   * be anyone holding a leaked secret, so these only stop this browser telling those groups anything. They never
   * stop it joining or knocking, nor push out what the account or this browser's own change named.
   */
  heardLeft: string[];
  /** The group this browser first followed others out of, to get where it is: none once it joined one on purpose. */
  movedFrom: string | null;
}


type Stored = Partial<Saved> & { consent?: boolean | null };

function readStore(): Stored {
  try {
    return (JSON.parse(localStorage.getItem(STORE_KEY) ?? '{}') as Stored | null) ?? {};
  } catch {
    // A blocked or broken store starts fresh.
    return {};
  }
}

/** What's stored now; null when nothing usable is. */
function stored(): Saved | null {
  const saved = readStore();
  return typeof saved.id === 'string' ? load(saved) : null;
}

function load(saved: Stored = readStore()): Saved {
  return {
    secret: saved.secret ?? null,
    id: saved.id ?? crypto.randomUUID().replace(/-/g, '').slice(0, 12),
    name: savedName(saved.name),
    enabled: saved.enabled ?? true,
    // Asked for, never assumed (`accountSync` was a default-on switch before).
    accountSync: saved.consent ?? null,
    former: saved.former ?? [],
    syncPlays: saved.syncPlays ?? true,
    syncAddons: saved.syncAddons ?? false,
    accountEpoch: saved.accountEpoch ?? 0,
    secretSeenTag: saved.secretSeenTag ?? null,
    leftTags: Array.isArray(saved.leftTags) ? saved.leftTags.filter((t: unknown): t is string => typeof t === 'string') : [],
    heardLeft: Array.isArray(saved.heardLeft) ? saved.heardLeft.filter((t: unknown): t is string => typeof t === 'string') : [],
    movedFrom: typeof saved.movedFrom === 'string' ? saved.movedFrom : null,
  };
}

function save(s: Saved): void {
  try {
    const { accountSync, ...rest } = s;
    localStorage.setItem(STORE_KEY, JSON.stringify({ ...rest, consent: accountSync }));
  } catch {
    // Kept for this visit only.
  }
}

export interface ConnectNotice {
  text: string;
  at: number;
}

/** Another device's settings, waiting for the person here to take them or not. */
export interface SettingsOffer {
  from: string;
  id: string;
  /** The device's name; empty when it gave none. */
  name: string;
  settings: PhoneSettings;
}

export const useConnect = create<{
  saved: Saved;
  /** The group's link, for showing and sharing; null with no group yet. */
  link: { app: string; web: string } | null;
  view: ConnectView | null;
  notice: ConnectNotice | null;
  offer: SettingsOffer | null;
  /** Devices knocking at this browser's doors, waiting for the person to let them in. */
  knockRequests: KnockRequest[];
  /** While this browser knocks: the devices offering to let it in, with the code each shows. */
  knockOffers: KnockOffer[];
  /** Another tab of this browser is the one on Connect (see oneTab.ts). */
  elsewhere: boolean;
}>(() => ({ saved: load(), link: null, view: null, notice: null, offer: null, knockRequests: [], knockOffers: [], elsewhere: false }));


/** The other device this browser shows and controls, if any. */
export const useControlling = (): Device | null => useConnect((s) => controllingOf(s.view));

// ---- Tracks across the boundary -----------------------------------------------------------

const toCTrack = (t: Track | undefined | null): CTrack | null => toRoomTrack(t);

function fromCTrack(t: CTrack): Track {
  const parts = t.length?.split(':').map(Number) ?? [];
  const seconds = parts.length && parts.every(Number.isFinite) ? parts.reduce((a, b) => a * 60 + b, 0) : null;
  return {
    videoId: t.id,
    title: t.title,
    artists: t.artist ? [{ name: t.artist, id: null }] : [],
    album: t.album ? { name: t.album, id: null } : null,
    durationSec: seconds,
    explicit: false,
    thumbnail: t.thumb ?? null,
    index: null,
    plays: null,
  };
}

// ---- This browser's player, as Connect sees it ---------------------------------------------

/** True while a command from another device is carried out here: the player's buttons then act here. */
let applying = false;
function here(f: () => void): void {
  applying = true;
  try {
    f();
  } finally {
    applying = false;
  }
}

/** "3:45" or "1:02:03" in seconds; null when it isn't one. */
function lengthSec(text: string): number | null {
  const parts = text.split(':').map(Number);
  if (!parts.length || parts.some((n) => !Number.isFinite(n))) return null;
  return parts.reduce((a, b) => a * 60 + b, 0);
}

/** The queue row of entry [at] in Snapshot.queue (the shareable songs after this one), checked against [id]. */
/** The player's rows behind Snapshot.queue: what comes after the song playing, as other devices see it. */
function queuedRows(): number[] {
  const { queue, index } = usePlayer.getState();
  const rows: number[] = [];
  for (let i = index + 1; i < queue.length; i++) if (toCTrack(queue[i]!.track)) rows.push(i);
  return rows;
}

function queuedRow(at: number, id: string): number | null {
  const { queue } = usePlayer.getState();
  const rows = queuedRows();
  const exact = rows[at];
  if (exact !== undefined && queue[exact]!.track.videoId === id) return exact;
  return rows.find((r) => queue[r]!.track.videoId === id) ?? null;
}

export const webPlayer: ConnectPlayer = {
  snapshot(): Snapshot | null {
    const { queue, index, nowPlaying, volume, shuffle, repeat, status, autoplay } = usePlayer.getState();
    if (!nowPlaying) return null;
    const entry = queue[index];
    const track = toCTrack(entry?.track);
    const audio = getAudio();
    // A song loading (a skip, a handover): the audio element still holds the last song, its
    // time and its play state, which went out as the new song's. The others showed the old
    // song's place running on under the new one's name until it started; and a handover's
    // song, loading, read as paused, so the device that handed it over kept the music.
    const starting = loadingTrack();
    return {
      track,
      private: !track,
      // Moving, not just meant to: other devices run this one's clock on from its last report
      // while it says it's playing, so a stall said as playing ran their timestamp ahead of it.
      playing: !starting && !!audio && !audio.paused && !audio.seeking && audio.readyState >= HTMLMediaElement.HAVE_FUTURE_DATA,
      wants: starting ? starting.plays : !!audio && !audio.paused,
      pos: starting ? starting.startSec * 1000 : Math.max(0, (audio?.currentTime ?? 0) * 1000),
      queue: queue.slice(index + 1).map((e) => toCTrack(e.track)).filter((t): t is CTrack => !!t),
      volume,
      shuffle,
      repeat,
      autoplay,
      quality: nowPlaying.streamInfo ? qualityLabel(nowPlaying.streamInfo, false, status).text : null,
    };
  },
  play: () => {
    if (getAudio()) partyPlayer.play();
    else here(() => usePlayer.getState().togglePlay());
  },
  pause: () => partyPlayer.pause(),
  next: () => here(() => usePlayer.getState().next()),
  previous: () => here(() => usePlayer.getState().previous()),
  seekTo: (ms) => partyPlayer.seekTo(ms / 1000),
  setVolume: (v) => usePlayer.getState().setVolume(v),
  setShuffle: (on) => here(() => {
    if (usePlayer.getState().shuffle !== on) usePlayer.getState().toggleShuffle();
  }),
  // No smart shuffle here: plain shuffle stands in for it.
  setAutoplay: (on) => here(() => usePlayer.getState().setAutoplay(on)),
  setRepeat: (mode) => here(() => {
    // Repeat only cycles here; at most three steps reach any mode.
    for (let i = 0; i < 3 && usePlayer.getState().repeat !== mode; i++) usePlayer.getState().cycleRepeat();
  }),
  playTrack: (t) => here(() => {
    usePlayer.getState().playNext([fromCTrack(t)]);
    usePlayer.getState().next();
  }),
  addToQueue: (ts) => here(() => usePlayer.getState().addToQueue(ts.map(fromCTrack))),
  playNext: (ts) => here(() => usePlayer.getState().playNext(ts.map(fromCTrack))),
  playQueued: (at, id) => {
    const row = queuedRow(at, id);
    if (row === null) return false;
    usePlayer.getState().jumpTo(row);
    return true;
  },
  removeQueued: (at, id) => {
    const row = queuedRow(at, id);
    if (row === null) return false;
    usePlayer.getState().removeAt(row);
    return true;
  },
  moveQueued: (from, to, id) => {
    const row = queuedRow(from, id);
    const target = queuedRows()[to];
    if (row === null || target === undefined) return false;
    if (row !== target) usePlayer.getState().move(row, target);
    return true;
  },
  // A tab nobody has clicked in since it loaded may not start sound (the browser's autoplay rule).
  needsTap: () => navigator.userActivation ? !navigator.userActivation.hasBeenActive : false,
  load: (queue, index, pos, playing) => {
    if (!queue.length || index < 0 || index >= queue.length) return false;
    void partyPlayer.load(queue.map(fromCTrack), queue.map(() => 'user'), index, pos / 1000, playing, SOURCE);
    return true;
  },
};

// ---- Running -------------------------------------------------------------------------------

let session: ConnectSession | null = null;
let playsSync: PlaysSync | null = null;
let addonsSync: AddonsSync | null = null;
let unsubscribe: (() => void) | null = null;
let settle: ReturnType<typeof setTimeout> | null = null;
/** The audio element whose stalls are being listened to; the player swaps between two for crossfades. */
let heard: HTMLMediaElement | null = null;
const MEDIA_EVENTS = ['waiting', 'stalled', 'playing', 'seeked', 'canplay'] as const;
const onMedia = () => {
  if (settle) clearTimeout(settle);
  settle = setTimeout(() => session?.localChanged(), 150);
};
/** Listens to the audio element now playing: a stall starting or ending goes out as this device's state. */
function hearAudio(): void {
  const audio = getAudio() ?? null;
  if (audio === heard) return;
  for (const e of MEDIA_EVENTS) heard?.removeEventListener(e, onMedia);
  heard = audio;
  for (const e of MEDIA_EVENTS) audio?.addEventListener(e, onMedia);
}
let starting: Promise<void> = Promise.resolve();

const notice = (template: string, name: string) => useConnect.setState({ notice: { text: template.replace('{0}', name), at: Date.now() } });

/**
 * When this browser last took the music, kept across sessions: Connect
 * starting over (a group joined, the switch flipped) isn't taking it.
 * Counted as taking it, a paused browser became the device shown everywhere.
 */
let took = 0;

function stop(): void {
  playsSync?.stop();
  playsSync = null;
  addonsSync?.stop();
  addonsSync = null;
  if (session) took = session.tookAt;
  session?.stop();
  session = null;
  unsubscribe?.();
  unsubscribe = null;
  for (const e of MEDIA_EVENTS) heard?.removeEventListener(e, onMedia);
  heard = null;
  useConnect.setState({ view: null });
}

/** Devices heard this visit that don't know invites with a code (a presence's `doors`). */
const oldDevices = new Set<string>();
const SETTLE_MS = 60_000;

/**
 * The group's secret got into the account in the clear (a device not updated wrote it there): it's
 * changed for a new one once every device heard is new enough not to write it there again, a minute into
 * the session. Of the devices that found it there (each says so in its presence), the one whose id comes
 * first does it. As Connect.secretSeen on the phone.
 *
 * Whoever copied the old secret can read anything said under it, so the new one isn't: the old group is let
 * go of as with disconnectAll, and the account gets the new group's invite. The other devices find it there
 * and knock, and the person lets each in with its code.
 */
function secretSeen(view: ConnectView, startedAt: number, group: ConnectGroup): void {
  // What was heard in another group says nothing of this one.
  if (oldDevicesIn !== group.tag) {
    oldDevices.clear();
    oldDevicesIn = group.tag;
  }
  // A device counts as old once its presence says so, and new again once one says otherwise (updated); one
  // only heard in a state so far isn't counted either way.
  for (const d of view.devices) {
    if (d.doors === undefined) continue;
    if (d.doors < DOORS) oldDevices.add(d.id);
    else oldDevices.delete(d.id);
  }
  const { saved } = useConnect.getState();
  if (saved.secretSeenTag !== group.tag || saved.secret !== group.encoded) return;
  if (Date.now() - startedAt < SETTLE_MS || oldDevices.size) return;
  if (view.devices.some((d) => d.seen && d.id < saved.id)) return;
  if (rotating) return;
  rotating = true;
  void rotate(group).finally(() => { rotating = false; });
}

let rotating = false;
/** The group [oldDevices] were heard in. */
let oldDevicesIn: string | null = null;

/**
 * The heard tags this browser keeps on joining the group [joined]: only what the device letting it in named
 * ([known]). Tags heard in the group it comes from may be anyone's (a holder of that secret can name any tag), and
 * would be said again in the new one, where they'd stop its devices telling a group where the others went. As
 * LeftGroups.onJoin on the phone.
 */
export function carriedLeft(known: string[], trusted: string[], joined: string): string[] {
  return known.filter((t, i, a) => a.indexOf(t) === i && t !== joined && !trusted.includes(t)).slice(-8);
}

/**
 * The former groups to keep listening to on joining another: not one named as left (heard before, by the account, or
 * by the device letting this browser in). As LeftGroups.formerKept on the phone.
 */
async function formerKept(former: string[], heeded: string[]): Promise<string[]> {
  const tags = await Promise.all(former.map(async (f) => (await ConnectGroup.fromText(f))?.tag));
  return former.filter((_, i) => !tags[i] || !heeded.includes(tags[i]!));
}

/** Groups other devices said were left (see Saved.heardLeft). */
export function noteHeard(tags: string[]): void {
  if (!tags.length) return;
  const { leftTags, heardLeft } = useConnect.getState().saved;
  // Named again, a tag is the newest: what's said last can't push out what was just said too.
  const all = [...heardLeft.filter((t) => !tags.includes(t)), ...tags].filter((t, i, a) => a.indexOf(t) === i && !leftTags.includes(t)).slice(-8);
  if (all.length !== heardLeft.length || all.some((t, i) => t !== heardLeft[i])) update({ heardLeft: all });
}

/** Every group known to be left, to heed and say: what others said first, the account's and this browser's own last. */
export function heedLeft(): string[] {
  const { leftTags, heardLeft } = useConnect.getState().saved;
  return [...heardLeft.filter((t) => !leftTags.includes(t)), ...leftTags];
}

/**
 * Whether this browser's code to scan is an invite rather than the group's secret: once a group was left because
 * its secret got out. A device still in that group, too old to know, would scan the secret and tell the old group
 * where the new one is; an invite it can't use, and a new one knocks.
 */
const pairsByInvite = () => heedLeft().length > 0;

/**
 * Whether this browser's group, or the one it first followed others out of to get here, is among [left]. Former
 * groups among them aren't: the session tells those nothing anyway.
 */
async function cameFromLeft(left: string[]): Promise<boolean> {
  const { secret, movedFrom } = useConnect.getState().saved;
  const tag = (await ConnectGroup.fromText(secret))?.tag;
  return [tag, movedFrom].some((t) => !!t && left.includes(t));
}

/** The code to scan (pairsByInvite: an invite, the same one while it can still let a device in); null without a group. */
let codeInviteMade: { invite: ConnectInvite; at: number; group: string } | null = null;
const CODE_INVITE_MS = 30 * 60_000;
export async function codeLink(): Promise<string | null> {
  const group = await ConnectGroup.fromText(useConnect.getState().saved.secret);
  if (!group) return null;
  if (!pairsByInvite()) return group.appLink;
  const made = codeInviteMade;
  if (made && made.group === group.encoded && Date.now() - made.at < CODE_INVITE_MS && inviteOpen(made.invite)) return made.invite.appLink;
  const invite = await newInvite();
  codeInviteMade = { invite, at: Date.now(), group: group.encoded };
  return invite.appLink;
}

/** The tags of groups left because their secret got out, as the account named them (newest last). */
function noteLeft(tags: string[]): void {
  const { leftTags, secretSeenTag } = useConnect.getState().saved;
  const all = [...leftTags, ...tags].filter((t, i, a) => a.indexOf(t) === i).slice(-8);
  if (all.length === leftTags.length && all.every((t, i) => t === leftTags[i])) return;
  // This browser's group was left (another device changed the secret): it follows, and doesn't change it too.
  update({ leftTags: all, ...(secretSeenTag && all.includes(secretSeenTag) ? { secretSeenTag: null } : {}) });
  // A former group among them isn't listened to again (from the next session on): nothing more goes there.
  void (async () => {
    const { former } = useConnect.getState().saved;
    const tags = await Promise.all(former.map(async (f) => (await ConnectGroup.fromText(f))?.tag));
    const kept = former.filter((_, i) => !tags[i] || !all.includes(tags[i]!));
    if (kept.length !== former.length) update({ former: kept });
  })();
}

/**
 * Changes the secret of [group], which got into the account in the clear, as Connect.rotate on the phone. The
 * account is read first: when another device already left the group (it names it as left), this browser follows
 * that device's group rather than making one more. Otherwise the account gets the new group's invite and names
 * [group] as left before this browser goes, so a device of [group] that comes back (or wakes when this one
 * leaves) reads that and follows instead of changing it again.
 */
async function rotate(group: ConnectGroup): Promise<void> {
  const { read, write } = await import('./accountSync');
  const kept = await read().catch(() => undefined);
  if (kept === undefined) return;
  if (kept && !('secret' in kept)) noteLeft(kept.left);
  if (useConnect.getState().saved.leftTags.includes(group.tag)) {
    update({ secretSeenTag: null });
    void syncAccount();
    return;
  }
  if (useConnect.getState().saved.secret !== group.encoded) return;
  const fresh = await ConnectGroup.generate();
  const left = [...useConnect.getState().saved.leftTags, group.tag].filter((t, i, a) => a.indexOf(t) === i).slice(-8);
  // Not in the account (offline, signed out): tried again next session, rather than leaving the others no way to follow.
  try {
    await write(fresh, useConnect.getState().saved.accountEpoch, left);
  } catch {
    return;
  }
  if (useConnect.getState().saved.secret !== group.encoded) return;
  // Nobody is told where it went: the devices left behind find the new group's invite in the account.
  update({ leftTags: left, secretSeenTag: null, secret: fresh.encoded, former: [] });
  restart();
  notice('Your devices\' key was in your YouTube account in the clear, so it was changed. Let your other devices in again when they knock.', '');
}

/** (Re)starts Connect from what's saved: on load, and after any change to the group or the switch. */
let tab: Turn | null = null;
const myTurn = () => !tab || tab.held();
/** Makes this tab the one on Connect: music started here, or the devices looked at here. */
export const takeConnect = () => tab?.take();

function restart(): void {
  starting = starting.then(async () => {
    stop();
    void reopenDoors();
    const saved = useConnect.getState().saved;
    if (!saved.secret) return useConnect.setState({ link: null });
    const group = await ConnectGroup.fromText(saved.secret);
    if (!group) return;
    const former = (await Promise.all(saved.former.map((f) => ConnectGroup.fromText(f)))).filter((g): g is ConnectGroup => !!g && g.encoded !== group.encoded && !saved.leftTags.includes(g.tag));
    useConnect.setState({ link: { app: group.appLink, web: group.webLink } });
    if (!saved.enabled || !myTurn()) return;
    const startedAt = Date.now();
    const s = new ConnectSession(group, saved.id, saved.name, deviceForm(), webPlayer, (view) => {
      if (session !== s) return;
      useConnect.setState({ view });
      secretSeen(view, startedAt, group);
    }, notice, undefined, undefined, undefined, (secret) => joinGroup(secret, false, true, true), former, took);
    setTimeout(() => { const v = useConnect.getState().view; if (session === s && v) secretSeen(v, startedAt, group); }, SETTLE_MS + 1_000);
    s.onSettings = (msg, name) => offerSettings(msg.from, msg.id, name, msg.settings);
    s.secretSeen = () => useConnect.getState().saved.secretSeenTag === group.tag;
    s.left = heedLeft;
    s.heardLeft = noteHeard;
    s.bring = bringOld;
    bringOld = false;
    session = s;
    s.start();
    if (saved.syncPlays) {
      const mail = await PlayMail.of(group.secret);
      if (session === s) {
        playsSync = new PlaysSync(mail, saved.id);
        playsSync.start();
      }
    }
    if (saved.syncAddons) {
      const mail = await AddonMail.of(group.secret);
      if (session === s) {
        dropOldAddonSync();
        addonsSync = new AddonsSync(mail, saved.id, { myName: () => useConnect.getState().saved.name });
        addonsSync.start();
      }
    }
    // The player changing (a song, play/pause, the queue) goes out a moment after it settles.
    hearAudio();
    unsubscribe = usePlayer.subscribe((now, before) => {
      hearAudio();
      if (
        now.nowPlaying?.videoId === before.nowPlaying?.videoId && now.nowPlaying?.streamInfo === before.nowPlaying?.streamInfo &&
        now.status === before.status && now.queue === before.queue && now.volume === before.volume &&
        now.shuffle === before.shuffle && now.repeat === before.repeat && now.autoplay === before.autoplay
      ) return;
      if (settle) clearTimeout(settle);
      settle = setTimeout(() => session?.localChanged(), 300);
    });
  });
}

// ---- Settings sent from another device -----------------------------------------------------

function webSettings(): WebSettings {
  const { autoplay, crossfadeSec, normalize } = usePlayer.getState();
  const { order, disabled, preferSyllables } = useLyricsSettings.getState();
  return { appearance: useAppearance.getState(), player: { autoplay, crossfadeSec, normalize }, lyrics: { order, disabled, preferSyllables } };
}

/**
 * Another device's settings for this one: asked about when anything would
 * change, answered at once otherwise. A newer offer replaces one still asked.
 */
function offerSettings(from: string, id: string, name: string, doc: unknown): void {
  const settings = fromPhone(doc, webSettings());
  if (isEmpty(settings)) return session?.answer(from, id, false, 'unsupported');
  if (!settings.labels.length) {
    session?.answer(from, id, true);
    return notice('Your settings already match {0}’s', name || 'the other device');
  }
  useConnect.setState({ offer: { from, id, name, settings } });
}

/** Takes the settings offered, and says so to the device that sent them. */
export function acceptSettings(): void {
  const offer = useConnect.getState().offer;
  if (!offer) return;
  useConnect.setState({ offer: null });
  const { appearance, player, lyrics } = offer.settings;
  if (Object.keys(appearance).length) useAppearance.getState().update(appearance);
  const p = usePlayer.getState();
  if (player.autoplay !== undefined && player.autoplay !== p.autoplay) p.setAutoplay(player.autoplay);
  if (player.crossfadeSec !== undefined && player.crossfadeSec !== p.crossfadeSec) p.setCrossfade(player.crossfadeSec);
  if (player.normalize !== undefined && player.normalize !== p.normalize) p.setNormalize(player.normalize);
  const l = useLyricsSettings.getState();
  if (lyrics.preferSyllables !== undefined && lyrics.preferSyllables !== l.preferSyllables) l.setPreferSyllables(lyrics.preferSyllables);
  if (lyrics.sources) {
    const next = withSources(l.order, l.disabled, lyrics.sources);
    l.setSources(next.order, next.disabled);
  }
  session?.answer(offer.from, offer.id, true);
}

export function declineSettings(): void {
  const offer = useConnect.getState().offer;
  if (!offer) return;
  useConnect.setState({ offer: null });
  session?.answer(offer.from, offer.id, false, 'declined');
}

function update(part: Partial<Saved>): void {
  // On what's stored now, not what this tab last saw: another tab may have written since.
  const saved = { ...(stored() ?? useConnect.getState().saved), ...part };
  save(saved);
  useConnect.setState({ saved });
}

/**
 * Another tab changed what's saved (its group, a switch, the name): this one goes on from that. Kept to
 * itself, its next write would put everything back as it was when it opened, a pairing undone with it.
 */
function savedElsewhere(e: StorageEvent): void {
  if (e.key !== STORE_KEY) return;
  const saved = stored();
  if (!saved) return;
  const before = useConnect.getState().saved;
  useConnect.setState({ saved });
  const same = (['secret', 'id', 'enabled', 'syncPlays', 'syncAddons', 'accountEpoch', 'accountSync'] as const).every((k) => saved[k] === before[k]);
  if (!same) restart();
  else if (saved.name !== before.name) session?.rename(saved.name);
}

let started = false;
/** Starts Connect once, when the app shell mounts. */
export function initConnect(): void {
  if (started) return;
  started = true;
  update({});
  setConnectHooks({
    intercept: (control) => {
      const s = session;
      const target = controllingOf(useConnect.getState().view);
      if (!s || !target || applying) return false;
      switch (control.kind) {
        // By what it's meant to do: one stalled to load is playing, and Pause pauses it.
        case 'toggle': return s.intercept(meant(target.state) ? 'pause' : 'play');
        case 'next': return s.intercept('next');
        case 'previous': return s.intercept('previous');
        case 'seek': return s.intercept('seek', Math.round(control.ms));
        case 'shuffle': return s.intercept('shuffle', 0, target.state?.shuffle ? 0 : 1);
        case 'repeat': {
          const next = target.state?.repeat === 'off' ? 'all' : target.state?.repeat === 'all' ? 'one' : 'off';
          return s.intercept('repeat', 0, 0, next);
        }
      }
    },
    // The system's media controls show and act on the device playing elsewhere.
    remote: (): RemoteMedia | null => {
      const d = controllingOf(useConnect.getState().view);
      const t = d?.state?.track;
      if (!d || !t) return null;
      return {
        title: t.title,
        artist: t.artist ?? '',
        artworkUrl: t.thumb ?? null,
        playing: !!d.state?.playing,
        posSec: positionAt(d, Date.now()) / 1000,
        durationSec: t.length ? lengthSec(t.length) : null,
      };
    },
    // Music started, or queued, here while another device plays goes there.
    play: (tracks, startIndex, shuffle) => {
      const s = session;
      const target = controllingOf(useConnect.getState().view);
      if (!s || !target || applying) return false;
      const start = toCTrack(tracks[startIndex]);
      if (!start) return false;
      const before = tracks.slice(0, startIndex).map(toCTrack).filter((t): t is CTrack => !!t);
      const after = tracks.slice(startIndex + 1).map(toCTrack).filter((t): t is CTrack => !!t);
      if (shuffle) {
        const rest = [...before, ...after];
        for (let i = rest.length - 1; i > 0; i--) {
          const j = Math.floor(Math.random() * (i + 1));
          [rest[i], rest[j]] = [rest[j]!, rest[i]!];
        }
        s.playOn(target.id, [start, ...rest], 0);
      } else s.playOn(target.id, [...before, start, ...after], before.length);
      return true;
    },
    queue: (tracks, next) => {
      const s = session;
      const target = controllingOf(useConnect.getState().view);
      if (!s || !target || applying) return false;
      const shared = tracks.map(toCTrack).filter((t): t is CTrack => !!t);
      if (!shared.length) return false;
      if (next) s.playNextOn(target.id, shared);
      else s.addToQueueOn(target.id, shared);
      return true;
    },
    // Seeks and play/pause pressed here don't change the store's song or queue.
    onIntent: () => {
      if (settle) clearTimeout(settle);
      settle = setTimeout(() => session?.localChanged(), 150);
    },
  });
  addEventListener('pagehide', () => session?.stop());
  // Back from the browser's back-forward cache: the session stopped on the way out, and stayed stopped.
  addEventListener('pageshow', (e: PageTransitionEvent) => {
    if (e.persisted) restart();
  });
  addEventListener('storage', savedElsewhere);
  // Music started in this tab: this is the one the other devices should see.
  usePlayer.subscribe((now, before) => {
    if (now.status === 'playing' && before.status !== 'playing') takeConnect();
  });

  // The system's media controls follow the device playing elsewhere, and come back here after.
  let shownKey = '';
  useConnect.subscribe((s) => {
    const d = controllingOf(s.view);
    const st = d?.state;
    const key = d && st?.track ? `${d.id}|${st.track.id}|${st.playing}|${Math.round((st.pos ?? 0) / 1000)}` : '';
    if (key === shownKey) return;
    shownKey = key;
    refreshMediaSession();
  });
  useConnect.setState({ elsewhere: true });
  tab = oneTab('opentune:connect', () => {
    useConnect.setState({ elsewhere: false });
    restart();
  }, () => {
    useConnect.setState({ elsewhere: true });
    restart();
  });
  restart();
  void syncAccount();
}

export function setSyncPlays(on: boolean): void {
  update({ syncPlays: on });
  restart();
}

export function setSyncAddons(on: boolean): void {
  if (on === useConnect.getState().saved.syncAddons) return;
  // Turned on again, the lists are compared again: the group's may have changed meanwhile. Turned off, the
  // add-ons held only for the other devices go too, and stop counting against the 20.
  forgetAddonSync();
  update({ syncAddons: on });
  restart();
}

/** The person's pick when this browser's add-ons and the group's differed. */
export function answerAddons(choice: AddonSyncChoice): void {
  void addonsSync?.answer(choice);
}

export function setEnabled(on: boolean): void {
  update({ enabled: on });
  restart();
}

export function setDeviceName(name: string): void {
  const clean = name.trim().slice(0, 40);
  if (!clean) return;
  update({ name: clean });
  session?.rename(clean);
}

export function setAccountSync(on: boolean): void {
  update({ accountSync: on });
  // The account's door opens, or closes, with it.
  void reopenDoors();
  if (on) void syncAccount();
}

// ---- Invites ---------------------------------------------------------------------------------

/** How long an invite link lets a device in, and how long its door stays open after for a device that missed the answer. */
const INVITE_MS = 60 * 60_000;
const USED_MS = 5 * 60_000;
const MAX_INVITES = 5;

/** An invite link made here: its invite, when it runs out, and the knock it let in (and when). */
interface PendingInvite {
  invite: ConnectInvite;
  x: number;
  u?: string;
  t?: number;
}

/**
 * The invite links this browser made. Kept for this visit only, not in the browser's storage: a link
 * is answered only while the page is open, and what's in storage is anyone's who can read the disk.
 */
let pendingInvites: PendingInvite[] = [];

/** Whether [invite] can still let a device in: pending, not expired and not used yet. */
const inviteOpen = (invite: ConnectInvite) => pendingInvites.some((p) => p.invite.tag === invite.tag && p.x > Date.now() && !p.u);

const live = (p: PendingInvite, now = Date.now()) => p.x > now && (!p.u || now - (p.t ?? 0) <= USED_MS);

/** The doors this browser answers at: its invite links', and the account's when account sync is on. */
let doorInvites: ConnectInvite[] = [];
let doorTimer: ReturnType<typeof setTimeout> | null = null;
const doors = new ConnectDoors(
  () => doorInvites,
  () => ConnectGroup.fromText(useConnect.getState().saved.secret),
  () => useConnect.getState().saved.name,
  (_invite, request) => asked(request),
  allow,
  letIn,
);
doors.left = heedLeft;

/** A device knocking, put to the person until they decide or the offer runs out. */
function asked(request: KnockRequest): void {
  const drop = () => useConnect.setState((s) => ({ knockRequests: s.knockRequests.filter((r) => r.id !== request.id) }));
  const shown: KnockRequest = { ...request, decide: (yes) => { drop(); request.decide(yes); } };
  useConnect.setState((s) => ({ knockRequests: [...s.knockRequests.filter((r) => r.id !== request.id), shown] }));
  setTimeout(drop, KEPT_MS);
}

/** Whether [k] may still come in by [invite]: the account's door, or a link that hasn't run out nor let another device in. */
function allow(invite: ConnectInvite, k: Knock): boolean {
  if (invite.accountEpoch !== null) return true;
  const p = pendingInvites.find((i) => i.invite.tag === invite.tag && i.x > Date.now());
  return !!p && (!p.u || p.u === k.id);
}

/** The person let [k] in: a link is used, and lets nobody else in. */
function letIn(invite: ConnectInvite, k: Knock): void {
  const p = pendingInvites.find((i) => i.invite.tag === invite.tag);
  if (p && !p.u) {
    p.u = k.id;
    p.t = Date.now();
  }
  if (invite.accountEpoch !== null || p) notice('{0} is one of your devices now', k.name || 'A new device');
}

/** Listens at the doors there are now (on relay connections of their own), or closes them when there are none. */
async function reopenDoors(): Promise<void> {
  const { saved } = useConnect.getState();
  pendingInvites = pendingInvites.filter((p) => live(p));
  const group = saved.enabled && myTurn() ? await ConnectGroup.fromText(saved.secret) : null;
  const account = group && saved.accountSync === true ? await ConnectInvite.forAccount(group, saved.accountEpoch) : null;
  doorInvites = group ? [...(account ? [account] : []), ...pendingInvites.map((p) => p.invite)] : [];
  doors.open();
  if (doorTimer) clearTimeout(doorTimer);
  doorTimer = null;
  // Closed again once the soonest of the links runs out.
  const next = Math.min(...pendingInvites.map((p) => (p.u ? (p.t ?? 0) + USED_MS : p.x)));
  if (Number.isFinite(next)) doorTimer = setTimeout(() => void reopenDoors(), Math.max(0, next - Date.now()) + 1_000);
}

/**
 * A link for another device to join this browser's devices, made now: it lets one device in,
 * within an hour, once the person lets it in here (this page open). The group isn't in it.
 */
export async function newInvite(): Promise<ConnectInvite> {
  const group = await ensureGroup();
  const invite = await ConnectInvite.generate(group);
  pendingInvites = [...pendingInvites.filter((p) => live(p)), { invite, x: Date.now() + INVITE_MS }].slice(-MAX_INVITES);
  await reopenDoors();
  return invite;
}

/**
 * A new invite in the account, for when the old one may have got out: devices that find the
 * account's playlist from now on knock at the new one's door. The devices in stay in.
 */
export async function newAccountInvite(): Promise<void> {
  // Past the account's too: on a browser that missed an earlier change, its own number + 1 could be the account's,
  // and the "new" invite would be the same one.
  let there = 0;
  try {
    const kept = await (await import('./accountSync')).read();
    if (kept && !('secret' in kept)) there = kept.epoch;
  } catch {
    // Not read: this browser's own number goes on.
  }
  update({ accountEpoch: Math.max(useConnect.getState().saved.accountEpoch, there) + 1 });
  await reopenDoors();
  await syncAccount(true);
}

/** Knocks at [invite]'s door, the codes offered shown meanwhile (knockOffers). */
/**
 * Whether the last knock heard that its link leads to a group the device that made it is no longer in (the
 * group's secret changed since): a new link is needed, rather than another try.
 */
let linkOutdated = false;
export const lastLinkOutdated = () => linkOutdated;

async function knocking(invite: ConnectInvite, signal?: AbortSignal): Promise<Joined | null> {
  linkOutdated = false;
  try {
    const joined = await knock(invite, useConnect.getState().saved.name, (o) => useConnect.setState((s) => ({ knockOffers: [...s.knockOffers, o] })), undefined, undefined, signal, () => { linkOutdated = true; });
    // The groups the device letting this browser in knows were left: nothing is said under them on the way in.
    if (joined) noteHeard(joined.left);
    return joined;
  } finally {
    useConnect.setState({ knockOffers: [] });
  }
}

/** Joins the devices behind the invite link [text]: knocks until one of them lets this browser in. Who let it in, or null. */
export async function joinByInvite(text: string, signal?: AbortSignal): Promise<Joined | null> {
  const invite = await ConnectInvite.fromText(text);
  if (!invite) return null;
  const joined = await knocking(invite, signal);
  if (!joined) return null;
  // Refused (a group left because its secret got out): not joined, and not said to be.
  if (await joinGroup(joined.group.encoded, true, true, false, joined.left)) return joined;
  linkOutdated = true;
  return null;
}

/**
 * With account sync on: joins the group the YouTube account keeps the invite of (a device of the
 * group lets this browser in once the person says so there), or keeps this browser's group's
 * invite there when the account has none yet. [push] puts this browser's group there regardless
 * (a new secret after "Disconnect all"). Signed out or without the extension, it quietly does nothing.
 *
 * A secret kept there from before invites (which a device not updated writes back) is joined only by
 * a browser in no group yet; one in another group stays in its own, and the account gets this one's
 * invite again. Where it was this group's own secret, the secret is changed once every device heard
 * is new enough (see secretSeen).
 */
export async function syncAccount(push = false): Promise<void> {
  if (useConnect.getState().saved.accountSync !== true) return;
  try {
    // YouTube.js comes with it; loaded only when the account is used.
    const { afterOldSecret, read, write: writeToAccount } = await import('./accountSync');
    const accountKept = await read();
    // The groups the account names as left, as read this time: whether this browser leaves one is told from
    // them, not from what other devices said.
    const readLeft = accountKept && !('secret' in accountKept) ? accountKept.left : [];
    const mine = await ConnectGroup.fromText(useConnect.getState().saved.secret);
    // Which of the account's invites the group uses never goes down: a browser that just joined (by a link,
    // at 0) takes the group's, rather than putting an old one back.
    if (accountKept && !('secret' in accountKept) && mine && accountKept.epoch > useConnect.getState().saved.accountEpoch
      && (await ConnectInvite.forAccount(mine, accountKept.epoch)).bare === accountKept.invite) {
      update({ accountEpoch: accountKept.epoch });
      void reopenDoors();
    }
    if (accountKept && !('secret' in accountKept)) noteLeft(accountKept.left);
    const kept = push ? null : accountKept;
    const { accountEpoch, leftTags } = useConnect.getState().saved;
    if (kept && 'secret' in kept) {
      const theirs = await ConnectGroup.fromText(kept.secret);
      if (!theirs) return;
      const own = await ensureGroup();
      const step = afterOldSecret(own.encoded, theirs.encoded);
      // Kept for that group only: once this browser is in another, it's nothing to change.
      if (step.seen) update({ secretSeenTag: theirs.tag });
      // A group left because its secret got out doesn't go back in: this browser waits for the others' invite.
      if (!leftTags.includes(own.tag)) await writeToAccount(own, accountEpoch, leftTags);
      return;
    }
    if (kept) {
      // The invite of a group left because its secret got out (written by a device of it that missed the change):
      // not knocked at. This browser's own goes back, unless its group was left too (then it waits for the others').
      if (kept.group && useConnect.getState().saved.leftTags.includes(kept.group)) {
        if (mine && !useConnect.getState().saved.leftTags.includes(mine.tag)) await writeToAccount(mine, accountEpoch, useConnect.getState().saved.leftTags);
        return;
      }
      if (mine && (await ConnectInvite.forAccount(mine, kept.epoch)).bare === kept.invite) {
        // An older invite of this group's, put back by a device that missed the change (it may be the one that
        // got out): the newer one goes back.
        if (kept.epoch < accountEpoch) await writeToAccount(mine, accountEpoch, leftTags);
        return;
      }
      // Nobody letting it in (the others asleep) leaves this browser as it is, to knock next time.
      const invite = await ConnectInvite.ofAccount(kept.invite, kept.epoch);
      const joined = invite && (await knocking(invite));
      if (joined) {
        // Let in, it takes the group's invite number with the group.
        update({ accountEpoch: kept.epoch });
        // Away from a group left because its secret got out: nothing is said under it (whoever has that secret
        // would hear where everyone went), and it isn't listened to any more.
        // This group, or one it came from (where someone with a leaked secret may have moved it to a group of
        // their own): the devices there aren't brought along, and nothing goes back.
        const leaving = await cameFromLeft([...readLeft, ...useConnect.getState().saved.leftTags]);
        void joinGroup(joined.group.encoded, !leaving, !leaving, false, joined.left);
      }
      return;
    }
    const own = await ensureGroup();
    if (!leftTags.includes(own.tag)) await writeToAccount(own, accountEpoch, leftTags);
  } catch {
    // Not signed in, or YouTube said no: the devices can still be added by hand.
  }
}

/** The group, made now if this browser has none yet. */
export async function ensureGroup(): Promise<ConnectGroup> {
  const current = await ConnectGroup.fromText(useConnect.getState().saved.secret);
  if (current) return current;
  const fresh = await ConnectGroup.generate();
  // Nobody is told where it went: the devices left behind stay out.
  update({ secret: fresh.encoded, former: [] });
  restart();
  return fresh;
}

/**
 * Makes this browser one of the group in [text] (a link or the secret): whether it is now, once that's known
 * (false for anything else, or a group left because its secret got out). With [bring], the devices of its old
 * group come along: pairing only ever adds devices, it never leaves some behind.
 */
export function joinGroup(text: string, bring = true, remember = true, followed = false, knownLeft: string[] = []): Promise<boolean> {
  const raw = ConnectGroup.parse(text);
  if (!raw) return Promise.resolve(false);
  const done = joining.then(async () => {
    if (raw === useConnect.getState().saved.secret) return true;
    // A group left because its secret got out (an old link, or a device that missed the change): never again.
    const group = await ConnectGroup.fromText(raw);
    if (!group || useConnect.getState().saved.leftTags.includes(group.tag)) {
      notice('This link no longer works. Make a new one on your other device.', '');
      return false;
    }
    const { secret: old, former: before, movedFrom } = useConnect.getState().saved;
    // Coming from a group known to be left, now or where it first followed others from (a holder of the leaked
    // secret can move a device on to groups of their own with a "follow me"): nothing of the old ones is brought
    // or kept. What the device letting this browser in named is heeded at once.
    // What is heeded before this join changes it: the heard tags are dropped below, so the former groups they name are too.
    const heeded = [...heedLeft(), ...knownLeft];
    const tainted = await cameFromLeft(heeded);
    bring = bring && !tainted;
    remember = remember && !tainted;
    const former = tainted ? [] : before;
    // Followed there: where it first followed others from is remembered. Joined on purpose, it goes with the groups
    // reached by following while they're kept as former ones; once they aren't, it's behind it.
    const oldTag = old ? (await ConnectGroup.fromText(old))?.tag : undefined;
    const origin = followed && oldTag ? (movedFrom ?? oldTag) : remember ? movedFrom : null;
    // What was heard in the old group stays behind: only what the device letting this browser in named comes along.
    // The group it first followed others out of stays among them when it was heard left: the device still came from it
    // (see LeftGroups.onJoin).
    const heardLeft = carriedLeft([...knownLeft, ...(origin && heeded.includes(origin) ? [origin] : [])], useConnect.getState().saved.leftTags, group.tag);
    // The old group's devices are told where this browser went only once the new session hears another
    // device there (ConnectSession.bring): that one may know the old group was left because its secret got
    // out, and then nothing is said under it. Not remembered, it isn't listened to at all.
    bringOld = bring && remember && !!old;
    if (bring && session) {
      took = session.tookAt;
      session.stop();
      session = null;
    }
    // The old group is listened to for a while longer, for its devices that were off just now.
    // Not a former group named as left (see formerKept): the heard tags are dropped here, and one they name must not be told the new secret.
    const kept = remember ? await formerKept([...(old ? [old] : []), ...former].filter((f, i, all) => f !== raw && all.indexOf(f) === i), heeded) : [];
    forgetAddonSync();
    update({ secret: raw, movedFrom: origin, heardLeft, former: kept.slice(0, MAX_FORMER) });
    restart();
    return true;
  });
  joining = done.then(() => undefined, () => undefined);
  return done;
}

/** Joins one after another: each waits for the group's tag (to check it wasn't left) before it takes effect. */
let joining: Promise<void> = Promise.resolve();
/** [joinGroup] asked for the old group's devices to come along: taken by the next session started. */
let bringOld = false;

/** A new secret: every other device falls out until it's added again. */
export async function disconnectAll(): Promise<void> {
  const fresh = await ConnectGroup.generate();
  // No former group is kept either: it would tell anyone still there (or anyone with its secret) the new one.
  update({ secret: fresh.encoded, former: [], heardLeft: [], movedFrom: null });
  restart();
  await syncAccount(true);
}

export const transferTo = (deviceId: string) => session?.transferTo(deviceId);
/** Autoplay on or off on the device playing elsewhere. */
export function toggleRemoteAutoplay(): void {
  const target = controllingOf(useConnect.getState().view);
  const on = target?.state?.autoplay;
  if (target && typeof on === 'boolean') session?.intercept('autoplay', 0, on ? 0 : 1);
}
/** Plays, or takes out, entry [at] ([track]) of the Up Next on the device playing elsewhere. */
export function playQueuedRemote(at: number, track: CTrack): void {
  const target = controllingOf(useConnect.getState().view);
  if (target) session?.jumpOn(target.id, at, track);
}
export function removeQueuedRemote(at: number, track: CTrack): void {
  const target = controllingOf(useConnect.getState().view);
  if (target) session?.removeOn(target.id, at, track, () => toast(`Couldn’t remove it on ${target.name || 'the other device'}`));
}
/**
 * Moves entry [from] ([track]) of the Up Next on the device playing elsewhere
 * to [to]: shown at once, put back with a message if that device says no
 * (one too old to know `move` does).
 */
export function moveQueuedRemote(from: number, to: number, track: CTrack): void {
  const target = controllingOf(useConnect.getState().view);
  if (!target) return;
  session?.moveOn(target.id, from, to, track, () =>
    toast(`${target.name || 'The other device'} couldn’t reorder its Up Next. Updating NepTune there adds it.`),
  );
}
/** Seeks the device playing elsewhere to [ms]. */
export const seekRemote = (ms: number) => session?.intercept('seek', Math.round(ms)) ?? false;
export const sendVolume = (value: number) => session?.intercept('volume', 0, value) ?? false;
