import type { ConnectGroup } from './group';

/** A song as Connect passes it between devices, as CTrack on the phone. */
export interface CTrack {
  id: string;
  title: string;
  artist?: string;
  thumb?: string | null;
  length?: string | null;
  album?: string | null;
}

interface Base {
  from: string;
  seq: number;
  at: number;
}

/** Everything a device says to the others; the same JSON as ConnectMsg.kt. */
export type ConnectMsg =
  // [lite]: takes a state that leaves its queue out ([kept]); devices too old to say need it in every one.
  // [hears]: the relays it hears on now; a state goes only to some of them (see route in session.ts).
  // [doors]: 2 for a device that knows invites with a code to check (older ones say nothing); [seen]: it
  // found the group's secret in the account in the clear.
  | (Base & { type: 'presence'; name: string; form: string; active?: boolean; lite?: boolean; hears?: string[] | null; inbox?: string | null; doors?: number; seen?: boolean; left?: string[] })
  | (Base & {
      type: 'state';
      track?: CTrack | null;
      private?: boolean;
      playing?: boolean;
      pos?: number;
      queue?: CTrack[];
      volume?: number;
      shuffle?: boolean;
      // Smart shuffle (similar songs mixed in) is what [shuffle] is; only the app does it.
      smart?: boolean;
      // Smart shuffle can be turned on there (a queue from a list).
      canSmart?: boolean;
      repeat?: string;
      // Similar music keeps playing after the queue there; absent from a device that doesn't say.
      autoplay?: boolean | null;
      // When this device took the music (started it, changed the song, was handed it), on its own clock; pausing doesn't count.
      since?: number | null;
      // How it sounds there, in that device's words ("Lossless", "Good Quality").
      quality?: string | null;
      // Meant to play, stalled or not; [playing] is whether it moves. Missing from devices too old to say.
      wants?: boolean | null;
      // The queue is left out: it's the one this device sent last. Only to devices that said they take it ([lite]).
      kept?: boolean;
      // With [kept]: which queue was left out (queueId of it). A device whose last whole queue from
      // this one doesn't match (it restarted, or dropped this one a while) asks for it whole.
      qid?: string;
    })
  // [mode], for repeat: "off", "all" or "one"; for shuffle, "smart" for smart shuffle.
  // [index], for move: the place in Up Next the entry at [pos] goes to.
  | (Base & { type: 'command'; to: string; id: string; action: string; pos?: number; value?: number; track?: CTrack | null; tracks?: CTrack[]; mode?: string | null; index?: number | null })
  | (Base & { type: 'ack'; to: string; id: string; ok?: boolean; reason?: string | null })
  | (Base & { type: 'transfer'; to: string; id: string; queue?: CTrack[]; index?: number; pos?: number; playing?: boolean })
  // [next]: the secret of the group the device moved to; the devices here follow it.
  // Another device's settings offered to [to], for the person there to take or leave; answered with an ack.
  // [settings] is the phone's SettingsState as it saves it; it's read field by field (sharedSettings.ts).
  | (Base & { type: 'settings'; to: string; id: string; name?: string; settings: object })
  | (Base & { type: 'leave'; next?: string })
  // [full]: also asks [to] for its state with the queue whole (see the state's qid); older devices ignore it.
  | (Base & { type: 'ping'; to: string; c: number; full?: boolean })
  | (Base & { type: 'pong'; to: string; c: number; h: number });

export type StateMsg = Extract<ConnectMsg, { type: 'state' }>;
export type Command = Extract<ConnectMsg, { type: 'command' }>;
export type Ack = Extract<ConnectMsg, { type: 'ack' }>;
export type Transfer = Extract<ConnectMsg, { type: 'transfer' }>;
export type SettingsMsg = Extract<ConnectMsg, { type: 'settings' }>;

export const MAX_QUEUE = 100;
export const MAX_SEALED = 48_000;
const TYPES = new Set(['presence', 'state', 'command', 'ack', 'transfer', 'settings', 'leave', 'ping', 'pong']);

export const encode = (m: ConnectMsg) => JSON.stringify(m);

export function decode(text: string): ConnectMsg | null {
  try {
    const m = JSON.parse(text) as ConnectMsg;
    if (!m || typeof m !== 'object' || !TYPES.has(m.type) || typeof m.from !== 'string' || typeof m.seq !== 'number') return null;
    return { ...m, at: typeof m.at === 'number' ? m.at : 0 };
  } catch {
    return null;
  }
}

function trimmed(m: ConnectMsg, max: number): ConnectMsg {
  if (m.type === 'state' && (m.queue?.length ?? 0) > max) return { ...m, queue: m.queue!.slice(0, max) };
  if (m.type === 'transfer' && (m.queue?.length ?? 0) > max) {
    const index = m.index ?? 0;
    return { ...m, queue: m.queue!.slice(index, index + Math.max(max, 1)), index: 0 };
  }
  if (m.type === 'command' && (m.tracks?.length ?? 0) > max) return { ...m, tracks: m.tracks!.slice(0, Math.max(max, 1)) };
  return m;
}

const queueSize = (m: ConnectMsg) => (m.type === 'state' || m.type === 'transfer' ? (m.queue?.length ?? 0) : m.type === 'command' ? (m.tracks?.length ?? 0) : 0);

/** [msg] sealed for [group], its queue cut from the end until it fits a relay's limit. */
export async function fit(msg: ConnectMsg, group: ConnectGroup, limit = MAX_SEALED): Promise<string> {
  return (await fitted(msg, group, limit)).sealed;
}

/** As [fit], with the message as it was sealed: its queue, cut to fit, is what the receiver gets. */
export async function fitted(msg: ConnectMsg, group: ConnectGroup, limit = MAX_SEALED): Promise<{ sealed: string; msg: ConnectMsg }> {
  let m = trimmed(msg, MAX_QUEUE);
  let sealed = await group.seal(encode(m));
  while (sealed.length > limit) {
    const size = queueSize(m);
    if (!size) break;
    m = trimmed(m, Math.floor((size * 3) / 4));
    sealed = await group.seal(encode(m));
  }
  return { sealed, msg: m };
}

/** A short id of [queue] (FNV-1a over its ids), for the state's qid; the app works it out the same way. */
export function queueId(queue: readonly CTrack[]): string {
  let h = 0x811c9dc5;
  for (const b of new TextEncoder().encode(queue.map((t) => t.id).join('\n'))) {
    h ^= b;
    h = Math.imul(h, 0x01000193);
  }
  return (h >>> 0).toString(16).padStart(8, '0');
}
