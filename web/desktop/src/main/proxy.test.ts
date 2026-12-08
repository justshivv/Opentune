import assert from 'node:assert/strict';
import { test } from 'node:test';
import { chromeAgent, routeOf } from './proxy.ts';

test('proxy: the first usable entry of the system’s answer', () => {
  assert.deepEqual(routeOf('DIRECT'), { direct: true });
  assert.deepEqual(routeOf('PROXY 127.0.0.1:8080'), { direct: false, proxy: 'http://127.0.0.1:8080' });
  assert.deepEqual(routeOf('PROXY proxy.corp.example:3128; DIRECT'), { direct: false, proxy: 'http://proxy.corp.example:3128' });
  assert.deepEqual(routeOf('HTTPS secure.example:443'), { direct: false, proxy: 'https://secure.example:443' });
  assert.deepEqual(routeOf('PROXY [::1]:8080'), { direct: false, proxy: 'http://[::1]:8080' });
  // SOCKS can't be spoken by Node's fetch: the next entry, or direct.
  assert.deepEqual(routeOf('SOCKS5 127.0.0.1:1080; PROXY p.example:80'), { direct: false, proxy: 'http://p.example:80' });
  assert.deepEqual(routeOf('SOCKS5 127.0.0.1:1080'), { direct: true });
  for (const odd of ['', 'PROXY', 'PROXY host', 'PROXY user@host:80', 'PROXY http://host:80', 'nonsense']) {
    assert.deepEqual(routeOf(odd), { direct: true }, odd);
  }
});

test('user agent: Electron’s and the app’s tokens taken out', () => {
  const electron =
    'Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) NepTune/1.1.0 Chrome/142.0.7444.59 Electron/45.4.1 Safari/537.36';
  assert.equal(chromeAgent(electron), 'Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/142.0.7444.59 Safari/537.36');
});
