// Checks the iOS Connect session against the web app's, through a relay on this computer.
// Needs esbuild, ws and @noble/curves: node scripts/connect-interop.mjs <folder with node_modules>
import assert from 'node:assert';
import { spawn } from 'node:child_process';
import { createRequire } from 'node:module';
import { randomBytes } from 'node:crypto';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { join, resolve } from 'node:path';

const root = fileURLToPath(new URL('..', import.meta.url));
const deps = resolve(process.argv[2] ?? join(root, 'web/app'));
const require = createRequire(join(deps, 'x.js'));
const { build } = require('esbuild');
const { WebSocketServer } = require('ws');
const { schnorr } = await import(pathToFileURL(require.resolve('@noble/curves/secp256k1.js')));

// A relay that, like the public ones, refuses an event whose id or signature is wrong.
const relay = new WebSocketServer({ port: 0, host: '127.0.0.1' });
const subscribers = new Set();
let refused = 0;
relay.on('connection', (ws) => {
  ws.on('message', async (data) => {
    const [kind, e] = JSON.parse(data);
    if (kind === 'REQ') { subscribers.add(ws); return ws.send(JSON.stringify(['EOSE', 'room'])); }
    const hash = Buffer.from(await crypto.subtle.digest('SHA-256', new TextEncoder().encode(JSON.stringify([0, e.pubkey, e.created_at, e.kind, e.tags, e.content]))));
    if (hash.toString('hex') !== e.id || !schnorr.verify(Buffer.from(e.sig, 'hex'), hash, Buffer.from(e.pubkey, 'hex'))) return void refused++;
    for (const s of subscribers) if (s !== ws && s.readyState === 1) s.send(JSON.stringify(['EVENT', 'room', e]));
  });
  ws.on('close', () => subscribers.delete(ws));
});
await new Promise((r) => relay.on('listening', r));
const url = `ws://127.0.0.1:${relay.address().port}`;

const bundle = await build({
  stdin: { contents: `export { ConnectSession } from './connect/session'; export { ConnectGroup } from './connect/group'; export { RelayPool } from './together/nostr';`, resolveDir: join(root, 'web/app/src'), loader: 'ts' },
  bundle: true, write: false, format: 'esm', platform: 'node', alias: { '@': join(root, 'web/app/src') }, nodePaths: [join(deps, 'node_modules')],
});
const web = await import(`data:text/javascript;base64,${Buffer.from(bundle.outputFiles[0].text).toString('base64')}`);

const secret = randomBytes(32).toString('base64url');
let track = null, playing = false, position = 0, handedOver = false;
const player = {
  snapshot: () => ({ track, private: false, playing, wants: playing, pos: position, queue: [], volume: 1, shuffle: false, repeat: 'off' }),
  play() { playing = true; }, pause() { playing = false; }, next() {}, previous() {}, seekTo() {}, setVolume() {}, setShuffle() {}, setAutoplay() {}, setRepeat() {},
  playTrack() {}, addToQueue() {}, playNext() {}, playQueued: () => false, removeQueued: () => false,
  load(queue, index, pos, play) { track = queue[index]; position = pos; playing = play; return true; },
};
let view;
const session = new web.ConnectSession(await web.ConnectGroup.of(Buffer.from(secret, 'base64url')), 'webmac000001', 'Test Mac', 'desktop', player,
  (v) => { view = v; }, () => {}, undefined, (filter, onEvent, onConnected) => new web.RelayPool([url], filter, onEvent, onConnected));
session.start();

const test = spawn('swift', ['test', '--filter', 'ConnectTests'], { cwd: join(root, 'ios/OpenTuneCore'), env: { ...process.env, CONNECT_RELAY: url, CONNECT_SECRET: secret }, stdio: 'inherit' });
const timer = setInterval(() => {
  if (handedOver || !playing) return;
  handedOver = true;
  // The Mac has the iPhone's song; a moment later, send it back.
  setTimeout(() => { session.localChanged(); setTimeout(() => session.transferTo('swiftphone01'), 500); }, 1500);
}, 100);
const code = await new Promise((r) => test.on('exit', r));
clearInterval(timer);
session.stop();
relay.close();
assert.equal(code, 0, 'swift test failed');
assert.equal(refused, 0, 'the relay refused events with a bad id or signature');
assert.ok(handedOver, 'the web device never received the song');
assert.equal(track.title, 'From iPhone / test');
assert.ok(position >= 42_000, `position carried over, got ${position}`);
assert.equal(playing, false, 'the web device paused after handing the song back');
console.log('Connect interop OK');
process.exit(0);
