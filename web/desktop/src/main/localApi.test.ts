import assert from 'node:assert/strict';
import { mkdtempSync, rmSync } from 'node:fs';
import { request as httpRequest } from 'node:http';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';
import { LocalApiService, NO_LOCAL_API, type LocalApiConfig, type LocalApiOp } from './localApi.ts';
import { JsonStore } from './store.ts';

function createFixture() {
  const dir = mkdtempSync(join(tmpdir(), 'neptune-local-api-'));
  const config = new JsonStore<LocalApiConfig>(join(dir, 'local-api.json'), NO_LOCAL_API);
  const secretsMap = new Map<string, string>();
  const ops: LocalApiOp[] = [];
  let copied = '';

  const service = new LocalApiService({
    config,
    secrets: {
      get: (name) => secretsMap.get(name) ?? null,
      set: async (name, value) => {
        if (value === null) secretsMap.delete(name);
        else secretsMap.set(name, value);
      },
    },
    copyToClipboard: (text) => {
      copied = text;
    },
    changed: () => undefined,
    dispatch: async (op) => {
      ops.push(op);
      switch (op.op) {
        case 'status':
          return { status: 200, body: { app: 'neptune', playing: true, track: { videoId: 'dQw4w9WgXcQ', title: 'Test' }, queue: [] } };
        case 'lyrics':
          return {
            status: 200,
            body: { videoId: 'dQw4w9WgXcQ', source: 'lrclib', label: 'LRCLIB', synced: true, wordSynced: false, lines: [{ timeMs: 1000, text: 'Hello' }] },
          };
        case 'search':
          return {
            status: 200,
            body: {
              query: op.query,
              results: [{ videoId: 'fJ9rUzIMcZQ', title: 'Bohemian Rhapsody', artist: 'Queen' }],
            },
          };
        case 'play':
          return { status: 200, body: { ok: true, track: { videoId: op.videoId ?? 'fJ9rUzIMcZQ', title: op.title ?? 'Bohemian Rhapsody' } } };
        case 'queue':
          return { status: 200, body: { ok: true, mode: op.mode, track: { videoId: op.videoId ?? 'fJ9rUzIMcZQ' } } };
        case 'control':
          return { status: 200, body: { ok: true, action: op.action, status: { app: 'neptune', playing: false } } };
      }
    },
  });

  return {
    service,
    ops,
    getToken: () => secretsMap.get('localApi.token') ?? '',
    getCopied: () => copied,
    cleanup: async () => {
      await service.stop();
      rmSync(dir, { recursive: true, force: true });
    },
  };
}

function send(
  port: number,
  method: string,
  path: string,
  headers: Record<string, string>,
  body?: string,
): Promise<{ status: number; headers: Record<string, string | string[] | undefined>; body: string }> {
  return new Promise((resolve, reject) => {
    const req = httpRequest({ host: '127.0.0.1', port, method, path, headers }, (res) => {
      const chunks: Buffer[] = [];
      res.on('data', (c: Buffer) => chunks.push(c));
      res.on('end', () => resolve({ status: res.statusCode ?? 0, headers: res.headers, body: Buffer.concat(chunks).toString('utf8') }));
    });
    req.on('error', reject);
    if (body !== undefined) req.write(body);
    req.end();
  });
}

test('LocalApiService is off by default and refuses unauthenticated / cross-origin / DNS-rebinding calls', async () => {
  const fx = createFixture();
  try {
    assert.equal(fx.service.state.enabled, false);
    assert.equal(fx.service.state.boundPort, null);

    const port = await fx.service.startOnPortForTest(0);
    assert.ok(port > 0);
    const token = fx.getToken();
    assert.ok(token.length >= 43);

    // Missing auth -> 401 and no CORS headers
    const noAuth = await send(port, 'GET', '/status', {});
    assert.equal(noAuth.status, 401);
    assert.equal(noAuth.headers['access-control-allow-origin'], undefined);

    // Wrong auth -> 401
    const badAuth = await send(port, 'GET', '/status', { Authorization: 'Bearer wrong' });
    assert.equal(badAuth.status, 401);

    // Origin header -> 403
    const withOrigin = await send(port, 'GET', '/status', { Authorization: `Bearer ${token}`, Origin: 'https://evil.example' });
    assert.equal(withOrigin.status, 403);
    assert.equal(JSON.parse(withOrigin.body).error, 'forbidden_origin');

    // DNS rebinding Host -> 403
    const badHost = await send(port, 'GET', '/status', { Authorization: `Bearer ${token}`, Host: 'evil.example' });
    assert.equal(badHost.status, 403);
    assert.equal(JSON.parse(badHost.body).error, 'forbidden_host');

    // Authorized GET /status -> 200
    const ok = await send(port, 'GET', '/status', { Authorization: `Bearer ${token}` });
    assert.equal(ok.status, 200);
    assert.equal(ok.headers['access-control-allow-origin'], undefined);
    assert.equal(ok.headers['cache-control'], 'no-store');
    assert.equal(JSON.parse(ok.body).app, 'neptune');
  } finally {
    await fx.cleanup();
  }
});

test('LocalApiService routes search, play, queue, control and enforces token rotation + size limits', async () => {
  const fx = createFixture();
  try {
    const port = await fx.service.startOnPortForTest(0);
    const token = fx.getToken();
    const auth = { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' };

    const search = await send(port, 'GET', '/search?q=bohemian+rhapsody&limit=5', { Authorization: `Bearer ${token}` });
    assert.equal(search.status, 200);
    assert.equal(JSON.parse(search.body).results[0].videoId, 'fJ9rUzIMcZQ');

    const play = await send(port, 'POST', '/play', auth, JSON.stringify({ query: 'queen', radio: true }));
    assert.equal(play.status, 200);
    assert.equal(fx.ops.at(-1)?.op, 'play');

    const playWithHttpsThumb = await send(
      port,
      'POST',
      '/play',
      auth,
      JSON.stringify({ videoId: 'fJ9rUzIMcZQ', title: 'Bohemian Rhapsody', thumbnailUrl: 'https://lh3.googleusercontent.com/cover.jpg' }),
    );
    assert.equal(playWithHttpsThumb.status, 200);

    // Non-https thumbnail URLs are rejected
    for (const badThumb of ['http://example.com/a.jpg', 'javascript:alert(1)', 'file:///etc/passwd', 'data:image/png;base64,AA']) {
      const bad = await send(
        port,
        'POST',
        '/play',
        auth,
        JSON.stringify({ videoId: 'fJ9rUzIMcZQ', title: 'Bohemian Rhapsody', thumbnailUrl: badThumb }),
      );
      assert.equal(bad.status, 400);
      assert.equal(JSON.parse(bad.body).error, 'invalid_thumbnail_url');
    }

    const queue = await send(port, 'POST', '/queue', auth, JSON.stringify({ videoId: 'fJ9rUzIMcZQ', mode: 'next' }));
    assert.equal(queue.status, 200);
    assert.equal(JSON.parse(queue.body).mode, 'next');

    const ctrl = await send(port, 'POST', '/control', auth, JSON.stringify({ action: 'pause' }));
    assert.equal(ctrl.status, 200);
    assert.equal(JSON.parse(ctrl.body).action, 'pause');

    const lyrics = await send(port, 'GET', '/lyrics', { Authorization: `Bearer ${token}` });
    assert.equal(lyrics.status, 200);
    assert.equal(JSON.parse(lyrics.body).synced, true);

    // Invalid videoId and oversized payload
    const badId = await send(port, 'POST', '/play', auth, JSON.stringify({ videoId: 'bad' }));
    assert.equal(badId.status, 400);
    const huge = await send(port, 'POST', '/play', auth, JSON.stringify({ query: 'x'.repeat(20_000) }));
    assert.equal(huge.status, 413);

    // Copy token stays inside main & rotating invalidates old token immediately
    assert.equal(fx.service.copyToken().copied, true);
    assert.equal(fx.getCopied(), token);

    await fx.service.regenerateToken();
    const nextToken = fx.getToken();
    assert.notEqual(nextToken, token);
    assert.equal((await send(port, 'GET', '/status', { Authorization: `Bearer ${token}` })).status, 401);
    assert.equal((await send(port, 'GET', '/status', { Authorization: `Bearer ${nextToken}` })).status, 200);
  } finally {
    await fx.cleanup();
  }
});

test('LocalApiService disabling while token is being saved does not leave the server listening', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'neptune-local-api-race-'));
  const config = new JsonStore<LocalApiConfig>(join(dir, 'local-api.json'), { enabled: false, port: 0 });
  const secretsMap = new Map<string, string>();
  let releaseSave!: () => void;
  const saveBlocked = new Promise<void>((resolve) => {
    releaseSave = resolve;
  });

  const service = new LocalApiService({
    config,
    secrets: {
      get: (name) => secretsMap.get(name) ?? null,
      set: async (name, value) => {
        await saveBlocked;
        if (value === null) secretsMap.delete(name);
        else secretsMap.set(name, value);
      },
    },
    copyToClipboard: () => undefined,
    changed: () => undefined,
    dispatch: async () => ({ status: 200, body: {} }),
  });

  try {
    const enabling = service.setEnabled(true);
    const disabling = service.setEnabled(false);
    releaseSave();
    await Promise.all([enabling, disabling]);
    assert.equal(service.state.enabled, false);
    assert.equal(service.state.boundPort, null);
  } finally {
    await service.stop();
    rmSync(dir, { recursive: true, force: true });
  }
});
