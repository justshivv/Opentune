import assert from 'node:assert/strict';
import { mkdtemp, mkdir, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import type { DiscordNowPlaying, DiscordPresenceOptions } from '@opentune/shared/bridge';
import { activityOf, cover, line, LOGO_URL } from './discord.ts';
import { DESKTOP_LYRIC_ORIGINS, extraLyricHeaders, isDesktopLyricOrigin, NO_GRANTS, withGranted, withRevoked } from './grants.ts';
import { ruleFor } from './netRules.ts';
import { resolveInside, serve } from './serve.ts';
import { parseCookie } from './youtube.ts';

test('network rules: InnerTube, media and scripts as YouTube; NepTune services; the rest untouched', () => {
  assert.deepEqual(ruleFor('https://music.youtube.com/youtubei/v1/browse'), { origin: 'https://music.youtube.com', xOrigin: true });
  assert.deepEqual(ruleFor('https://www.youtube.com/youtubei/v1/player'), { origin: 'https://www.youtube.com', xOrigin: true });
  assert.equal(ruleFor('https://www.youtube.com/s/player/abc/base.js'), 'cors-only');
  assert.deepEqual(ruleFor('https://rr1---sn-x.googlevideo.com/videoplayback?c=WEB_REMIX'), { origin: 'https://www.youtube.com', xOrigin: false });
  assert.deepEqual(ruleFor('https://rr1---sn-x.googlevideo.com/videoplayback?c=VISIONOS&x=1'), { origin: null, xOrigin: false });
  assert.equal(ruleFor('https://addon-opentune.rethinknow.in/manifest.json'), 'own-service');
  assert.equal(ruleFor('https://www.youtube.com/api/jnn/v1/Create'), null);
  assert.equal(ruleFor('http://music.youtube.com/youtubei/v1/browse'), null);
  assert.equal(ruleFor('https://evil.example/youtubei/'), null);
  assert.equal(ruleFor('https://googlevideo.com.evil.example/videoplayback'), null);
  assert.equal(ruleFor('not a url'), null);
});

test('serving: paths stay inside the app folder', () => {
  const root = join(tmpdir(), 'neptune-root');
  assert.equal(resolveInside(root, '/assets/app.js'), join(root, 'assets', 'app.js'));
  assert.equal(resolveInside(root, '/'), join(root, 'index.html'));
  // Above the root of an absolute path is the root itself: still inside.
  assert.equal(resolveInside(root, '/../secret'), join(root, 'secret'));
  for (const tricky of ['/%2e%2e/secret', '/assets/..%2f..%2fsecret', '/..\\..\\secret', '/a/../../../../etc/passwd']) {
    const resolved = resolveInside(root, tricky);
    assert.ok(resolved === null || resolved.startsWith(join(root, '/')), tricky);
  }
  assert.equal(resolveInside(root, '/a%00b'), null);
  assert.equal(resolveInside(root, '/%E0%A4%A'), null);
});

test('serving: files with their type and the CSP, and the page for an app route', async () => {
  const root = await mkdtemp(join(tmpdir(), 'neptune-serve-'));
  try {
    await mkdir(join(root, 'assets'));
    await writeFile(join(root, 'index.html'), '<!doctype html>');
    await writeFile(join(root, 'assets', 'app.js'), 'export {}');
    const js = await serve(root, new Request('app://neptune/assets/app.js'));
    assert.equal(js.status, 200);
    assert.match(js.headers.get('content-type') ?? '', /javascript/);
    assert.equal(js.headers.get('x-content-type-options'), 'nosniff');
    const route = await serve(root, new Request('app://neptune/settings/discord'));
    assert.equal(route.status, 200);
    assert.equal(await route.text(), '<!doctype html>');
    assert.ok(route.headers.get('content-security-policy'));
    const missing = await serve(root, new Request('app://neptune/assets/missing.js'));
    assert.equal(missing.status, 404);
  } finally {
    await rm(root, { recursive: true, force: true });
  }
});

test('grants: add-on hosts kept without repeats, and revoked', () => {
  const a = withGranted(NO_GRANTS, 'addons', ['https://a.example', 'https://b.example']);
  const b = withGranted(a, 'addons', ['https://a.example']);
  assert.deepEqual(b.addons, ['https://a.example', 'https://b.example']);
  assert.deepEqual(withRevoked(b, 'addons', 'https://a.example').addons, ['https://b.example']);
  assert.equal(withGranted(NO_GRANTS, 'addons', ['1', '2', '3'], 2).addons.length, 2);
});

test('lyric hosts: the extension’s providers and Apple Music, nothing else', () => {
  for (const origin of ['https://lyrics.kugou.com', 'https://genius.com', 'https://apic.musixmatch.com', 'https://music.apple.com', 'https://amp-api.music.apple.com']) {
    assert.ok(isDesktopLyricOrigin(origin), origin);
  }
  for (const origin of ['https://music.youtube.com', 'https://open.spotify.com', 'https://genius.com.evil.example', 'http://genius.com']) {
    assert.ok(!DESKTOP_LYRIC_ORIGINS.includes(origin), origin);
  }
});

test('lyric headers: Apple’s web player origin for its API, Musixmatch’s cookie, nothing for the rest', () => {
  assert.deepEqual(extraLyricHeaders(new URL('https://amp-api.music.apple.com/v1/catalog/us/search')), {
    Origin: 'https://music.apple.com',
    Referer: 'https://music.apple.com/',
  });
  assert.deepEqual(extraLyricHeaders(new URL('https://apic.musixmatch.com/ws/1.1/macro.subtitles.get')), { Cookie: 'mxm_bab=AB' });
  assert.deepEqual(extraLyricHeaders(new URL('https://www.musixmatch.com/lyrics/a/b')), { Cookie: 'mxm_bab=AB' });
  assert.deepEqual(extraLyricHeaders(new URL('https://lyrics.kugou.com/search')), {});
});

test('cookies: name=value pairs, later repeats win', () => {
  const map = parseCookie('SID=1; HSID=2;bad; =x; SID=3; SAPISID=a=b');
  assert.equal(map.get('SID'), '3');
  assert.equal(map.get('HSID'), '2');
  assert.equal(map.get('SAPISID'), 'a=b');
  assert.equal(map.size, 3);
});

const TRACK: DiscordNowPlaying = {
  videoId: 'dQw4w9WgXcQ',
  title: 'Song',
  artist: 'Artist',
  album: 'Album',
  artworkUrl: 'https://lh3.googleusercontent.com/abc=w120-h120-l90-rj',
  positionMs: 30_000,
  durationMs: 200_000,
  playbackRate: 1,
};
const OPTIONS: DiscordPresenceOptions = {
  activityType: 'listening',
  status: 'online',
  useDetails: false,
  activityName: '',
  button1Text: '',
  button1Visible: true,
  button2Text: '',
  button2Visible: true,
};

test('discord: the activity, its timestamps and buttons', () => {
  const now = 1_000_000;
  const a = activityOf(TRACK, OPTIONS, true, now) as Record<string, any>;
  assert.equal(a.type, 2);
  assert.equal(a.details, 'Song');
  assert.deepEqual(a.timestamps, { start: now - 30_000, end: now - 30_000 + 200_000 });
  assert.equal(a.name, 'NepTune');
  assert.equal(a.assets.large_image, 'https://lh3.googleusercontent.com/abc=w512-h512');
  // The app's mark on the cover's corner, and alone when there's no cover.
  assert.equal(a.assets.small_image, LOGO_URL);
  assert.equal(a.assets.small_text, 'NepTune');
  const bare = activityOf({ ...TRACK, artworkUrl: null }, OPTIONS, true, now) as Record<string, any>;
  assert.equal(bare.assets.large_image, LOGO_URL);
  assert.equal(bare.assets.small_image, undefined);
  assert.equal((activityOf(TRACK, { ...OPTIONS, activityName: 'My Music' }, true, now) as Record<string, any>).name, 'My Music');
  assert.deepEqual(
    a.buttons.map((b: { url: string }) => b.url),
    ['https://music.youtube.com/watch?v=dQw4w9WgXcQ', 'https://justshivv.github.io/Opentune/'],
  );
  const custom = activityOf({ ...TRACK, playbackRate: 2 }, { ...OPTIONS, button1Text: 'Hear {song_name}', button2Text: 'https://example.com/me' }, false, now) as Record<string, any>;
  assert.equal(custom.type, undefined);
  assert.equal(custom.name, undefined);
  assert.equal(custom.details, 'Song [2.00x]');
  assert.equal(custom.timestamps.start, now - 15_000);
  assert.equal(custom.buttons[0].label, 'Hear Song');
  assert.deepEqual(custom.buttons[1], { label: 'Visit NepTune', url: 'https://example.com/me' });
});

test('discord: lines fit Discord’s limits, covers stay https', () => {
  assert.equal(line('a').length, 2);
  assert.equal(line('x'.repeat(300)).length, 128);
  assert.equal(cover('http://insecure.example/a.jpg'), null);
  assert.equal(cover(null), null);
});
