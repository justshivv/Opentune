import assert from 'node:assert/strict';
import { afterEach, test } from 'node:test';
import type { LastFmState } from '@opentune/shared/bridge';
import { isListen, LastFm, NO_LASTFM, primaryArtist, signature, type LastFmFile } from './lastfm.ts';

test('last.fm: the sorted parameters signed with the secret (as the Compose app and the phone)', () => {
  assert.equal(
    signature(
      { method: 'track.scrobble', api_key: 'abc', sk: 's3ss', 'artist[0]': 'Daft Punk', 'track[0]': 'Digital Love', 'timestamp[0]': '1700000000' },
      'sekret',
    ),
    'd5e55eb18d690865ef3a94b29d378d0a',
  );
  assert.equal(signature({ method: 'track.updateNowPlaying', api_key: 'k', track: 'Café del Mar', artist: 'Energy 52' }, 's'), 'b5497fe66732297478ddae8099fa4b07');
});

test('last.fm: a listen is half the song or four minutes, never under 30 s', () => {
  assert.ok(!isListen(89, 180));
  assert.ok(isListen(90, 180));
  assert.ok(isListen(240, 900));
  assert.ok(!isListen(25, 25));
  assert.ok(!isListen(120, 0));
  assert.equal(primaryArtist('Daft Punk, Pharrell Williams & Nile Rodgers'), 'Daft Punk');
  assert.equal(primaryArtist('Diljit Dosanjh x Sia'), 'Diljit Dosanjh');
  assert.equal(primaryArtist('Solo'), 'Solo');
});

function fakes(buildKeys: { key: string; secret: string } | null = null) {
  const secrets = new Map<string, string>();
  let file: LastFmFile = { ...NO_LASTFM };
  const states: LastFmState[] = [];
  const lastfm = new LastFm({
    buildKeys,
    secrets: {
      get: (name) => secrets.get(name) ?? null,
      set: async (name, value) => {
        if (value === null) secrets.delete(name);
        else secrets.set(name, value);
      },
    },
    file: {
      get: () => file,
      set: (change) => (file = { ...file, ...change }),
    },
    openInBrowser: () => undefined,
    changed: (state) => states.push(state),
    pollMs: 1,
  });
  return { lastfm, secrets, file: () => file, states };
}

const realFetch = globalThis.fetch;
afterEach(() => {
  globalThis.fetch = realFetch;
});

/** Last.fm's API as a stub: records each form and answers [answer]. */
function stubApi(answer: (form: URLSearchParams) => unknown): URLSearchParams[] {
  const forms: URLSearchParams[] = [];
  globalThis.fetch = (async (_url: RequestInfo | URL, init?: RequestInit) => {
    const form = new URLSearchParams(String(init?.body));
    forms.push(form);
    return new Response(JSON.stringify(answer(form)), { status: 200, headers: { 'content-type': 'application/json' } });
  }) as typeof fetch;
  return forms;
}

test('last.fm: the phone’s sign-in is kept only with the key that made it', async () => {
  stubApi(() => ({ scrobbles: {} }));
  const key = 'b'.repeat(32);
  const { lastfm, secrets } = fakes();
  // Another application's session, and no secret for it here: not kept.
  assert.equal(await lastfm.adopt({ session: 's3ss', username: 'shiv', apiKey: key, secret: null }), false);
  assert.equal(lastfm.state.signedIn, false);
  // The listener's own application, its secret with it: kept.
  assert.equal(await lastfm.adopt({ session: 's3ss', username: 'shiv', apiKey: key, secret: 'c'.repeat(32) }), true);
  assert.equal(lastfm.state.user, 'shiv');
  assert.deepEqual(JSON.parse(secrets.get('lastfm.session')!), { key: 's3ss', user: 'shiv', apiKey: key, secret: 'c'.repeat(32) });
  // This build's own application: its secret is the build's.
  const built = fakes({ key: 'a'.repeat(32), secret: 'd'.repeat(32) });
  assert.equal(await built.lastfm.adopt({ session: 's3ss', username: 'shiv', apiKey: null, secret: null }), true);
  assert.equal(JSON.parse(built.secrets.get('lastfm.session')!).secret, 'd'.repeat(32));
  await lastfm.signOut();
  assert.equal(lastfm.state.signedIn, false);
});

test('last.fm: scrobbles are queued, sent signed, and dropped from the queue once taken', async () => {
  const forms = stubApi(() => ({ scrobbles: {} }));
  const { lastfm, file } = fakes();
  await lastfm.adopt({ session: 's3ss', username: 'shiv', apiKey: 'k'.repeat(32), secret: 'c'.repeat(32) });
  lastfm.scrobble({ artist: 'Daft Punk, Pharrell Williams', track: 'Get Lucky', album: 'Random Access Memories', durationS: 369 }, 1_700_000_000);
  await lastfm.flush();
  const sent = forms.find((f) => f.get('method') === 'track.scrobble')!;
  assert.equal(sent.get('artist[0]'), 'Daft Punk');
  assert.equal(sent.get('timestamp[0]'), '1700000000');
  assert.equal(sent.get('sk'), 's3ss');
  const { api_sig: sig, format: _format, ...rest } = Object.fromEntries(sent);
  assert.equal(sig, signature(rest, 'c'.repeat(32)));
  assert.equal(file().queue.length, 0);
});

test('last.fm: a revoked session signs out and empties the queue', async () => {
  stubApi(() => ({ error: 9, message: 'Invalid session key' }));
  const { lastfm, file } = fakes();
  await lastfm.adopt({ session: 's3ss', username: 'shiv', apiKey: 'k'.repeat(32), secret: 'c'.repeat(32) });
  lastfm.scrobble({ artist: 'A', track: 'B', album: null, durationS: 200 }, 1_700_000_000);
  await lastfm.flush();
  assert.equal(lastfm.state.signedIn, false);
  assert.equal(file().queue.length, 0);
  assert.match(lastfm.state.problem ?? '', /Sign in again/);
});

test('last.fm: sign-in waits for approval, then keeps the session', async () => {
  let checks = 0;
  stubApi((form) => {
    if (form.get('method') === 'auth.getToken') return { token: 'tok' };
    if (form.get('method') === 'auth.getSession') return ++checks < 3 ? { error: 14, message: 'not authorised' } : { session: { key: 'sk1', name: 'shiv' } };
    return {};
  });
  const { lastfm } = fakes({ key: 'a'.repeat(32), secret: 'd'.repeat(32) });
  assert.equal(lastfm.signIn().waiting, true);
  for (let i = 0; i < 50 && lastfm.state.waiting; i++) await new Promise((r) => setTimeout(r, 5));
  assert.equal(lastfm.state.signedIn, true);
  assert.equal(lastfm.state.user, 'shiv');
  assert.equal(checks, 3);
});
