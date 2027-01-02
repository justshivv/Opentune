import { beforeEach, expect, it, vi } from 'vitest';

/** The extension's Discord card (extension/lib/discord.ts), against a pretend Discord. Tested from here, where its imports resolve. */
const store: Record<string, unknown> = {};
const shown: string[] = [];
/** How long Discord takes with each cover. */
let coverMs: Record<string, number> = {};

class Gateway {
  static CONNECTING = 0;
  static OPEN = 1;
  static CLOSING = 2;
  static CLOSED = 3;
  readyState = 0;
  onopen?: () => void;
  onmessage?: (e: { data: string }) => void;
  onclose?: (e: { code: number }) => void;
  constructor() {
    setTimeout(() => {
      this.readyState = 1;
      this.onopen?.();
      this.say({ op: 10, d: { heartbeat_interval: 41_250 } });
    }, 5);
  }
  say(message: object) {
    this.onmessage?.({ data: JSON.stringify(message) });
  }
  send(text: string) {
    const m = JSON.parse(text) as { op: number; d: { activities: { details?: string }[] } };
    if (m.op === 2) setTimeout(() => this.say({ op: 0, t: 'READY', s: 1, d: { session_id: 's', resume_gateway_url: 'wss://r' } }), 5);
    if (m.op === 1) this.say({ op: 11 });
    if (m.op === 3) shown.push(m.d.activities[0]?.details ?? 'none');
  }
  close() {
    this.readyState = 3;
    setTimeout(() => this.onclose?.({ code: 1000 }), 1);
  }
}

const options = { activityName: '', activityType: 'listening', useDetails: false, status: 'online', button1Visible: false, button2Visible: false, button1Text: '', button2Text: '' } as never;
const song = (n: string) => ({ videoId: n, title: n, artist: 'x', album: null, artworkUrl: `https://img/${n}`, positionMs: 0, durationMs: 200_000, playbackRate: 1 });

async function card() {
  vi.resetModules();
  return (await import('../../../extension/lib/discord')) as unknown as {
    setPresence: (track: object | null, options: never, tab?: number) => Promise<void>;
    pageClosed: (tab: number | undefined) => void;
  };
}

beforeEach(() => {
  vi.useFakeTimers();
  shown.length = 0;
  coverMs = {};
  for (const k of Object.keys(store)) delete store[k];
  vi.stubGlobal('__DISCORD_PRESENCE__', true);
  vi.stubGlobal('__DISCORD_APP_ID__', '123456789012345678');
  vi.stubGlobal('WebSocket', Gateway);
  vi.stubGlobal('fetch', async (_url: string, init: { body: string }) => {
    const image = (JSON.parse(init.body) as { urls: string[] }).urls[0]!;
    await new Promise((r) => setTimeout(r, coverMs[image.split('/').pop()!] ?? 5));
    return new Response(JSON.stringify([{ external_asset_path: image }]), { status: 200, headers: { 'content-type': 'application/json' } });
  });
  vi.stubGlobal('browser', {
    declarativeNetRequest: new Proxy({}, { get: () => async () => [] }),
    storage: {
      local: {
        // Connected and on, whatever the names they're kept under.
        get: async (k: string) => ({ [k]: store[k] ?? (/enabled/i.test(k) ? true : /account|session/i.test(k) ? { token: 't', user: { name: 'n', username: 'u', avatarUrl: null } } : undefined) }),
        set: async (o: object) => void Object.assign(store, o),
        remove: async () => undefined,
      },
    },
    runtime: { getPlatformInfo: async () => ({}), getURL: (x: string) => x },
  });
  return () => {
    vi.useRealTimers();
    vi.unstubAllGlobals();
  };
});

it('shows the last song named, however long an earlier cover takes', async () => {
  coverMs = { slow: 900 };
  const { setPresence } = await card();
  void setPresence(song('first'), options, 1);
  await vi.advanceTimersByTimeAsync(1_000);
  void setPresence(song('slow'), options, 1);
  await vi.advanceTimersByTimeAsync(500);
  void setPresence(song('quick'), options, 1);
  await vi.advanceTimersByTimeAsync(30_000);
  expect(shown[0]).toBe('first');
  expect(shown.at(-1)).toBe('quick');
});

it('a second, quiet tab leaves the playing tab’s card alone; closing the playing one takes it down', async () => {
  const { setPresence, pageClosed } = await card();
  void setPresence(song('playing'), options, 1);
  await vi.advanceTimersByTimeAsync(2_000);
  void setPresence(null, options, 2);
  await vi.advanceTimersByTimeAsync(30_000);
  pageClosed(2);
  await vi.advanceTimersByTimeAsync(30_000);
  expect(shown.at(-1)).toBe('playing');
  pageClosed(1);
  await vi.advanceTimersByTimeAsync(30_000);
  expect(shown.at(-1)).toBe('none');
});
