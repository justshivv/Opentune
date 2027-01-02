import assert from 'node:assert/strict';
import { mkdtempSync, rmSync } from 'node:fs';
import { createServer, type Server, type Socket } from 'node:net';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import type { DiscordNowPlaying, DiscordPresenceOptions } from '@opentune/shared/bridge';
import { DiscordPresence } from './discord.ts';

type Card = { timestamps: { start: number } } | null;

/** The Discord app's side of the pipe: says it's ready, takes cards. */
function discordApp(path: string, cards: Card[]): Promise<{ server: Server; quit: () => void }> {
  const open = new Set<Socket>();
  const server = createServer((socket) => {
    open.add(socket);
    socket.on('error', () => undefined);
    let data = Buffer.alloc(0);
    socket.on('data', (chunk: Buffer) => {
      data = Buffer.concat([data, chunk]);
      while (data.length >= 8 && data.length >= 8 + data.readInt32LE(4)) {
        const op = data.readInt32LE(0);
        const end = 8 + data.readInt32LE(4);
        const body = JSON.parse(data.subarray(8, end).toString()) as { args?: { activity: Card } };
        data = data.subarray(end);
        const answer = Buffer.from(JSON.stringify(op === 0 ? { evt: 'READY' } : { evt: null }));
        const header = Buffer.alloc(8);
        header.writeInt32LE(1, 0);
        header.writeInt32LE(answer.length, 4);
        socket.write(Buffer.concat([header, answer]));
        if (op === 1) cards.push(body.args!.activity);
      }
    });
  });
  const quit = () => {
    server.close();
    open.forEach((s) => s.destroy());
  };
  return new Promise((resolve) => server.listen(path, () => resolve({ server, quit })));
}

const until = async (what: string, ok: () => boolean, ms: number) => {
  const end = Date.now() + ms;
  while (!ok() && Date.now() < end) await new Promise((r) => setTimeout(r, 50));
  assert.ok(ok(), `timed out waiting for ${what}`);
};

test('the card counts from when the song played, and comes back after Discord restarts', { skip: process.platform === 'win32', timeout: 60_000 }, async () => {
  const dir = mkdtempSync(join(tmpdir(), 'neptune-discord-'));
  const before = process.env.XDG_RUNTIME_DIR;
  process.env.XDG_RUNTIME_DIR = dir;
  const presence = new DiscordPresence(join(dir, 'discord.json'));
  const cards: Card[] = [];
  try {
    presence.setAppId('123456789012345678');
    const started = Date.now();
    const track: DiscordNowPlaying = { videoId: 'aaaaaaaaaaa', title: 'Song', artist: 'A', album: null, artworkUrl: null, positionMs: 0, durationMs: 240_000, playbackRate: 1 };
    presence.setPresence(track, { activityName: '', button1Visible: false, button2Visible: false, activityType: 'listening' } as DiscordPresenceOptions);
    // Discord opens a while after the song began.
    await new Promise((r) => setTimeout(r, 1_200));
    const first = await discordApp(join(dir, 'discord-ipc-0'), cards);
    await until('the first card', () => cards.length > 0, 25_000);
    assert.ok(Math.abs(cards[0]!.timestamps.start - started) < 600, `off by ${cards[0]!.timestamps.start - started} ms`);
    first.quit();
    cards.length = 0;
    const second = await discordApp(join(dir, 'discord-ipc-0'), cards);
    await until('the card after the restart', () => cards.length > 0, 25_000);
    second.quit();
  } finally {
    presence.setPresence(null, {} as DiscordPresenceOptions);
    if (before === undefined) delete process.env.XDG_RUNTIME_DIR;
    else process.env.XDG_RUNTIME_DIR = before;
    rmSync(dir, { recursive: true, force: true });
  }
});
