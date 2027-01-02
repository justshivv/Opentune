import assert from 'node:assert/strict';
import { connect } from 'node:net';
import { after, test } from 'node:test';
import { classicIpv4, decodeExtras, homeIpv4, homeIpv6, isSession, linkOf, open, orderAddresses, PairingError, PairingReceiver, seal } from './pairing.ts';

PairingReceiver.allowLoopback = true;
after(() => {
  PairingReceiver.allowLoopback = false;
});

const HOME = () => [{ host: '192.168.1.20', name: 'wlan0' }];
const COOKIE = 'SID=a; __Secure-3PAPISID=b; HSID=c';

/** The phone's side (PairingWire.send): one sealed packet, then the answer. */
function phone(port: number, key: Buffer, cookie: string, purpose = 'session'): Promise<{ purpose: string; text: string } | null> {
  return new Promise((resolve, reject) => {
    const socket = connect({ host: '127.0.0.1', port }, () => {
      const packet = seal(key, Buffer.from(cookie, 'utf8'), purpose);
      const header = Buffer.alloc(4);
      header.writeInt32BE(packet.length, 0);
      socket.write(Buffer.concat([header, packet]));
    });
    let data = Buffer.alloc(0);
    socket.on('data', (chunk: Buffer) => (data = Buffer.concat([data, chunk])));
    socket.on('error', reject);
    socket.on('close', () => {
      if (data.length < 4) return resolve(null);
      const body = data.subarray(4, 4 + data.readInt32BE(0));
      for (const p of ['ack', 'nack']) {
        try {
          return resolve({ purpose: p, text: open(key, body, p).toString('utf8') });
        } catch {
          // The other purpose.
        }
      }
      resolve(null);
    });
  });
}

test('seal and open round-trip, and the purpose is bound', () => {
  const key = Buffer.alloc(32, 7);
  const packet = seal(key, Buffer.from('hello'), 'session');
  assert.equal(open(key, packet, 'session').toString(), 'hello');
  assert.throws(() => open(key, packet, 'ack'));
  assert.throws(() => open(Buffer.alloc(32, 8), packet, 'session'));
});

test('home network ranges', () => {
  assert.ok(homeIpv4('192.168.0.4'));
  assert.ok(homeIpv4('10.1.2.3'));
  assert.ok(homeIpv4('172.20.0.1'));
  assert.ok(homeIpv4('100.64.0.1'));
  assert.ok(!homeIpv4('169.254.169.254'));
  assert.ok(!homeIpv4('8.8.8.8'));
  assert.ok(!homeIpv4('192.168.01.4'));
  assert.ok(classicIpv4('192.168.0.4'));
  assert.ok(!classicIpv4('100.64.0.1'));
  assert.ok(homeIpv6('fe80::1%en0'));
  assert.ok(homeIpv6('fd12::1'));
  assert.ok(!homeIpv6('2001:db8::1'));
});

test('addresses: the home interface first, VPNs and containers last', () => {
  const ordered = orderAddresses([
    { host: '172.17.0.1', name: 'docker0' },
    { host: '10.0.0.5', name: 'wg0' },
    { host: '192.168.1.20', name: 'wlan0' },
    { host: '8.8.8.8', name: 'eth0' },
  ]);
  assert.deepEqual(ordered, ['192.168.1.20', '10.0.0.5', '172.17.0.1']);
});

test('the link carries host, port, expiry and key', () => {
  const link = linkOf({ host: '192.168.1.20', port: 4242, expires: 1700000000000, key: Buffer.alloc(32, 1), take: [], also: ['10.0.0.5'] });
  assert.match(link, /^opentune:\/\/pair\/\?also=10\.0\.0\.5#/);
  const asking = linkOf({ host: '192.168.1.20', port: 4242, expires: 1700000000000, key: Buffer.alloc(32, 1), take: ['lastfm'], also: ['10.0.0.5'] });
  assert.match(asking, /^opentune:\/\/pair\/\?take=lastfm&also=10\.0\.0\.5#/);
  const payload = Buffer.from(link.split('#')[1]!, 'base64url').toString('utf8').split('|');
  assert.deepEqual(payload.slice(0, 4), ['1', '192.168.1.20', '4242', '1700000000000']);
  assert.equal(Buffer.from(payload[4]!, 'base64url').length, 32);
});

test('a session needs a signing cookie and no header breaks', () => {
  assert.ok(isSession(COOKIE));
  assert.ok(!isSession('SID=a; HSID=c'));
  assert.ok(!isSession('SAPISID=a\r\nX-Evil: 1'));
});

test('no home network: no code', async () => {
  await assert.rejects(PairingReceiver.start(() => [{ host: '8.8.8.8', name: 'eth0' }]), (e: unknown) => e instanceof PairingError && e.reason === 'no-network');
});

test('a phone with the code signs in and hears "signed-in"', async () => {
  const receiver = await PairingReceiver.start(HOME);
  const key = Buffer.from(receiver.offer.key);
  let taken: string | null = null;
  const done = receiver.receive((cookie) => {
    taken = cookie;
    return true;
  });
  const answer = await phone(receiver.offer.port, key, COOKIE);
  await done;
  assert.deepEqual(answer, { purpose: 'ack', text: 'signed-in' });
  assert.equal(taken, COOKIE);
});

test('a session without a signing cookie is refused with "session"', async () => {
  const receiver = await PairingReceiver.start(HOME);
  const key = Buffer.from(receiver.offer.key);
  const done = receiver.receive(() => true);
  const answer = await phone(receiver.offer.port, key, 'SID=a');
  assert.deepEqual(answer, { purpose: 'nack', text: 'session' });
  receiver.close();
  await assert.rejects(done, (e: unknown) => e instanceof PairingError && e.reason === 'stopped');
});

test('a phone with another code gets nothing, and the code stays open', async () => {
  const receiver = await PairingReceiver.start(HOME);
  const key = Buffer.from(receiver.offer.key);
  const done = receiver.receive(() => true);
  assert.equal(await phone(receiver.offer.port, Buffer.alloc(32, 9), COOKIE), null);
  assert.deepEqual(await phone(receiver.offer.port, key, COOKIE), { purpose: 'ack', text: 'signed-in' });
  await done;
});

test('closing the code says "stopped"', async () => {
  const receiver = await PairingReceiver.start(HOME);
  const done = receiver.receive(() => true);
  receiver.close();
  await assert.rejects(done, (e: unknown) => e instanceof PairingError && e.reason === 'stopped');
});

/** The phone's side with its other sign-ins: the session, the ack, the extras, then their answer. */
function phoneWithExtras(port: number, key: Buffer, cookie: string, extras: object): Promise<string[]> {
  return new Promise((resolve, reject) => {
    const send = (socket: ReturnType<typeof connect>, bytes: Buffer, purpose: string) => {
      const packet = seal(key, bytes, purpose);
      const header = Buffer.alloc(4);
      header.writeInt32BE(packet.length, 0);
      socket.write(Buffer.concat([header, packet]));
    };
    const answers: string[] = [];
    let data = Buffer.alloc(0);
    const socket = connect({ host: '127.0.0.1', port }, () => send(socket, Buffer.from(cookie, 'utf8'), 'session'));
    socket.on('data', (chunk: Buffer) => {
      data = Buffer.concat([data, chunk]);
      while (data.length >= 4 && data.length >= 4 + data.readInt32BE(0)) {
        const body = data.subarray(4, 4 + data.readInt32BE(0));
        data = data.subarray(4 + body.length);
        if (answers.length === 0) {
          answers.push(open(key, body, 'ack').toString('utf8'));
          send(socket, Buffer.from(JSON.stringify(extras), 'utf8'), 'extras');
        } else {
          answers.push(open(key, body, 'extras-ack').toString('utf8'));
        }
      }
    });
    socket.on('error', reject);
    socket.on('close', () => resolve(answers));
  });
}

test('a code that asks for Last.fm takes the phone’s sign-in and says so', async () => {
  const receiver = await PairingReceiver.start(HOME, ['lastfm']);
  const key = Buffer.from(receiver.offer.key);
  let given: unknown = null;
  const done = receiver.receive(
    () => true,
    (extras) => {
      given = extras;
      return extras.lastfm ? ['lastfm'] : [];
    },
  );
  const answers = await phoneWithExtras(receiver.offer.port, key, COOKIE, {
    lastfm: { session: 'abc123', username: 'listener' },
    discord: { token: 'x'.repeat(40) },
  });
  await done;
  assert.deepEqual(answers, ['signed-in', 'lastfm']);
  assert.deepEqual(given, { lastfm: { session: 'abc123', username: 'listener', apiKey: null, secret: null } });
});

test('extras: only what the code asked for, and only well formed', () => {
  const bytes = (o: unknown) => Buffer.from(JSON.stringify(o), 'utf8');
  assert.deepEqual(decodeExtras(bytes({ lastfm: { session: 'abc', username: 'me' } }), []), {});
  assert.deepEqual(decodeExtras(bytes({ lastfm: { session: 'a b', username: 'me' } }), ['lastfm']), {});
  assert.deepEqual(decodeExtras(bytes({ lastfm: { session: 'abc', username: 'me\n' } }), ['lastfm']).lastfm?.username, 'me');
  assert.deepEqual(decodeExtras(bytes({ lastfm: { session: 'abc', username: 'a\u0007b' } }), ['lastfm']), {});
  assert.deepEqual(decodeExtras(bytes({ lastfm: { session: 'abc', username: 'x'.repeat(65) } }), ['lastfm']), {});
  assert.deepEqual(decodeExtras(bytes({ lastfm: { session: 'abc', username: 'me', apiKey: 'k1', secret: 'bad secret' } }), ['lastfm']), {
    lastfm: { session: 'abc', username: 'me', apiKey: 'k1', secret: null },
  });
  assert.deepEqual(decodeExtras(Buffer.from('not json'), ['lastfm']), {});
  assert.deepEqual(decodeExtras(bytes([1, 2]), ['lastfm']), {});
});

test('a code taken back takes nothing from a phone already connected', async () => {
  const receiver = await PairingReceiver.start(HOME, []);
  const took: string[] = [];
  const done = receiver.receive((cookie) => (took.push(cookie), true)).catch((e: PairingError) => e.reason);
  const held = connect({ host: '127.0.0.1', port: receiver.offer.port });
  held.on('error', () => undefined);
  await new Promise((r) => held.once('connect', r));
  await new Promise((r) => setTimeout(r, 50));
  receiver.close();
  // Closing blanks the key: a packet sealed with the blank one must not pass for the phone's.
  const packet = seal(Buffer.alloc(32), Buffer.from(COOKIE), 'session');
  const header = Buffer.alloc(4);
  header.writeInt32BE(packet.length, 0);
  held.write(Buffer.concat([header, packet]));
  await new Promise((r) => held.once('close', r).resume());
  assert.equal(await done, 'stopped');
  assert.deepEqual(took, []);
});
