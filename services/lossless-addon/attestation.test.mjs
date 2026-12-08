import test from 'node:test';
import assert from 'node:assert/strict';
import { X509Certificate, randomBytes, sign, createPrivateKey } from 'node:crypto';
import { mkdtempSync, readFileSync, writeFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { execFileSync } from 'node:child_process';
import { Buffer } from 'node:buffer';
import { createHash } from 'node:crypto';
import { AttestationFailure, GOOGLE_ROOT_KEYS, der, googleTrust, validateDescription, verifyAttestation } from './attestation.mjs';

const bytes = s => Buffer.from(s), concat = list => Buffer.concat(list);
function tlv(tag, data) {
  const n = data.length;
  return concat([Buffer.from(Array.isArray(tag) ? tag : [tag]), Buffer.from(n < 128 ? [n] : n < 256 ? [129, n] : [130, n >> 8, n & 255]), data]);
}
const seq = (...n) => tlv(48, concat(n)), set = (...n) => tlv(49, concat(n)), octet = n => tlv(4, n), int = n => tlv(2, Buffer.from([n])), en = n => tlv(10, Buffer.from([n]));
const tagged = (tag, value) => tlv(tag < 31 ? [160 + tag] : [191, 128 + (tag >> 7), tag & 127], value);
const challenge = randomBytes(32).toString('base64url'), signer = 'ab'.repeat(32);
const quiet = { log: () => {} }, DAY = 86400000;
function description({ security = 1, locked = true, boot = 0, packageName = 'com.opentune', digest = signer, c = challenge, origin = 0 } = {}) {
  return seq(int(100), en(security), int(100), en(security), octet(Buffer.from(c, 'base64url')), octet(Buffer.alloc(0)),
    seq(tagged(709, octet(seq(set(seq(octet(bytes(packageName)), int(44))), set(octet(Buffer.from(digest, 'hex'))))))),
    seq(tagged(1, set(int(2))), tagged(702, int(origin)), tagged(704, seq(octet(Buffer.alloc(32)), tlv(1, Buffer.from([locked ? 255 : 0])), en(boot), octet(Buffer.alloc(32))))));
}
test('description requires exact app/signer, fresh challenge, hardware key and locked verified boot', () => {
  validateDescription(description(), challenge, [signer]);
  for (const change of [{ security: 0 }, { locked: false }, { boot: 1 }, { boot: 2 }, { packageName: 'com.fake.opentune' }, { digest: 'cd'.repeat(32) }, { origin: 2 }, { c: randomBytes(32).toString('base64url') }]) {
    assert.throws(() => validateDescription(description(change), challenge, [signer]));
  }
  assert.throws(() => validateDescription(description(), challenge, []));
});
test('bounded DER rejects malformed/trailing/indefinite/truncated data', () => {
  for (const b of [[48, 128, 0, 0], [48, 3, 2, 1], [48, 0, 0], [191, 255, 255, 255, 255, 127, 0], [48, 255]]) assert.throws(() => der(Buffer.from(b)));
});
test('real certificate chain/proof checks reject wrong roots, revocation, expired certificates and altered signatures', () => {
  const dir = mkdtempSync(join(tmpdir(), 'opentune-attestation-test-'));
  const run = args => execFileSync('openssl', args, { cwd: dir, stdio: 'pipe' });
  try {
    run(['req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-keyout', 'root.key', '-out', 'root.pem', '-days', '2', '-subj', '/CN=Test only root', '-addext', 'basicConstraints=critical,CA:TRUE']);
    run(['req', '-new', '-newkey', 'ec', '-pkeyopt', 'ec_paramgen_curve:prime256v1', '-nodes', '-keyout', 'leaf.key', '-out', 'leaf.csr', '-subj', '/CN=Android Keystore Key']);
    writeFileSync(join(dir, 'extensions'), 'basicConstraints=critical,CA:FALSE\nkeyUsage=critical,digitalSignature\n1.3.6.1.4.1.11129.2.1.17=DER:' + description().toString('hex').match(/../g).join(':'));
    // A short serial keeps the leading-zero revocation case deterministic.
    run(['x509', '-req', '-in', 'leaf.csr', '-CA', 'root.pem', '-CAkey', 'root.key', '-set_serial', '0x0A', '-out', 'leaf.pem', '-days', '1', '-extfile', 'extensions']);
    const root = new X509Certificate(readFileSync(join(dir, 'root.pem'))), leaf = new X509Certificate(readFileSync(join(dir, 'leaf.pem')));
    const input = { challenge, chain: [leaf, root].map(c => c.raw.toString('base64')), proof: sign('sha256', bytes('OpenTune-Enrollment-v1\n' + challenge), createPrivateKey(readFileSync(join(dir, 'leaf.key')))).toString('base64url') };
    const trust = { roots: [root], revoked: {} };
    if (process.env.ATTESTATION_TEST_FIXTURE) writeFileSync(process.env.ATTESTATION_TEST_FIXTURE, JSON.stringify({ input, root: root.toString(), signer }));
    assert.match(verifyAttestation(input, trust, [signer]), /PUBLIC KEY/);
    assert.throws(() => verifyAttestation(input, { roots: [], revoked: {} }, [signer], Date.now(), quiet));
    assert.throws(() => verifyAttestation(input, { ...trust, revoked: { [leaf.serialNumber.toLowerCase()]: { status: 'REVOKED' } } }, [signer], Date.now(), quiet));
    assert.throws(() => verifyAttestation(input, trust, [signer], Date.now() + 3 * 86400000, quiet));
    assert.throws(() => verifyAttestation({ ...input, proof: randomBytes(64).toString('base64url') }, trust, [signer], Date.now(), quiet));
    assert.throws(() => verifyAttestation({ ...input, chain: [input.chain[0], input.chain[0]] }, trust, [signer], Date.now(), quiet));
    assert.throws(() => verifyAttestation({ ...input, challenge: randomBytes(32).toString('base64url') }, trust, [signer], Date.now(), quiet));
  } finally { rmSync(dir, { recursive: true, force: true }); }
});

// Builds leaf -> intermediate -> root chains the way Android Keystore returns them.
// Every certificate is generated here; none comes from a real device.
function pki() {
  const dir = mkdtempSync(join(tmpdir(), 'opentune-attestation-pki-'));
  const run = args => execFileSync('openssl', args, { cwd: dir, stdio: 'pipe' });
  const load = name => new X509Certificate(readFileSync(join(dir, name)));
  let n = 0;
  writeFileSync(join(dir, 'ca.ext'), 'basicConstraints=critical,CA:TRUE\nkeyUsage=critical,keyCertSign,cRLSign\n');
  return {
    key(name, curve = 'secp384r1') { run(['genpkey', '-algorithm', 'EC', '-pkeyopt', 'ec_paramgen_curve:' + curve, '-out', name + '.key']); return name; },
    // A self-signed root for `key`; several roots may share one key, as Google's RSA roots do.
    root(name, key, subject, days) {
      run(['req', '-x509', '-key', key + '.key', '-out', name + '.pem', '-days', String(days), '-subj', subject, '-set_serial', String(++n + 100),
        '-addext', 'basicConstraints=critical,CA:TRUE', '-addext', 'keyUsage=critical,keyCertSign,cRLSign']);
      return { cert: load(name + '.pem'), key };
    },
    issue(name, parent, parentPem, { days, ca, subject, extension }) {
      const key = this.key(name, 'prime256v1');
      run(['req', '-new', '-key', key + '.key', '-out', name + '.csr', '-subj', subject]);
      let ext = 'ca.ext';
      if (!ca) {
        ext = name + '.ext';
        writeFileSync(join(dir, ext), 'basicConstraints=critical,CA:FALSE\nkeyUsage=critical,digitalSignature\n1.3.6.1.4.1.11129.2.1.17=DER:' + extension.toString('hex').match(/../g).join(':') + '\n');
      }
      run(['x509', '-req', '-in', name + '.csr', '-CA', parentPem, '-CAkey', parent + '.key', '-set_serial', String(++n + 100), '-out', name + '.pem', '-days', String(days), '-extfile', ext]);
      return { cert: load(name + '.pem'), key };
    },
    proof(key) { return sign('sha256', bytes('OpenTune-Enrollment-v1\n' + challenge), createPrivateKey(readFileSync(join(dir, key + '.key')))).toString('base64url'); },
    done() { rmSync(dir, { recursive: true, force: true }); },
  };
}
const codeOf = fn => { try { fn(); } catch (e) { assert.ok(e instanceof AttestationFailure, String(e)); return e.code; } assert.fail('accepted'); };
const enrollment = (p, leaf, ...rest) => ({ challenge, chain: [leaf, ...rest].map(c => c.cert.raw.toString('base64')), proof: p.proof(leaf.key) });
const spkiOf = cert => cert.publicKey.export({ type: 'spki', format: 'der' }).toString('base64');
const revoke = cert => ({ [cert.serialNumber.toLowerCase().replace(/^0+/, '')]: { status: 'REVOKED', reason: 'KEY_COMPROMISE' } });

test('a chain ending in an expired, re-issued certificate for a trusted root key is accepted, with every other check kept', () => {
  const p = pki();
  try {
    // The fetched list holds the current certificate; the phone's keybox ends in an
    // older certificate for the same key that has since expired (as Google's 2016 RSA root did).
    const key = p.key('google-root');
    const current = p.root('current', key, '/serialNumber=f92009e853b6b045', 400);
    const old = p.root('old', key, '/serialNumber=f92009e853b6b045', 1);
    assert.ok(!current.cert.raw.equals(old.cert.raw));
    const intermediate = p.issue('intermediate', key, 'old.pem', { days: 30, ca: true, subject: '/serialNumber=0123456789abcdef/title=TEE' });
    const leaf = p.issue('leaf', 'intermediate', 'intermediate.pem', { days: 30, subject: '/CN=Android Keystore Key', extension: description() });
    const input = enrollment(p, leaf, intermediate, old);
    const later = Date.now() + 3 * DAY; // the old root has expired by then; the rest has not
    const trust = { roots: [current.cert], revoked: {} };
    assert.match(verifyAttestation(input, trust, [signer], later, quiet), /PUBLIC KEY/);
    // Pinned keys alone (when the root list cannot be fetched) recognise it too.
    assert.match(verifyAttestation(input, { roots: [], rootKeys: [spkiOf(current.cert)], revoked: {} }, [signer], later, quiet), /PUBLIC KEY/);
    // Still enforced: revocation of every certificate, the anchor included.
    for (const c of [old, intermediate, leaf]) assert.equal(codeOf(() => verifyAttestation(input, { ...trust, revoked: revoke(c.cert) }, [signer], later, quiet)), 'ATTESTATION_CERTIFICATE_REVOKED');
    // Leaf and intermediate dates.
    assert.equal(codeOf(() => verifyAttestation(input, trust, [signer], Date.now() + 31 * DAY, quiet)), 'ATTESTATION_CERTIFICATE_EXPIRED');
    // App signer, challenge, proof and the signatures up the chain.
    assert.equal(codeOf(() => verifyAttestation(input, trust, ['cd'.repeat(32)], later, quiet)), 'APP_SIGNER_MISMATCH');
    assert.equal(codeOf(() => verifyAttestation({ ...input, challenge: randomBytes(32).toString('base64url') }, trust, [signer], later, quiet)), 'CHALLENGE_MISMATCH');
    assert.throws(() => verifyAttestation({ ...input, proof: randomBytes(64).toString('base64url') }, trust, [signer], later, quiet), AttestationFailure);
    assert.throws(() => verifyAttestation({ ...input, chain: [input.chain[0], input.chain[2]] }, trust, [signer], later, quiet), AttestationFailure);
    // An intermediate signed by another key, under the same name, does not pass.
    const otherKey = p.key('other-root'); p.root('other', otherKey, '/serialNumber=f92009e853b6b045', 400);
    const forged = p.issue('forged', otherKey, 'other.pem', { days: 30, ca: true, subject: '/serialNumber=0123456789abcdef/title=TEE' });
    const forgedLeaf = p.issue('forged-leaf', 'forged', 'forged.pem', { days: 30, subject: '/CN=Android Keystore Key', extension: description() });
    assert.throws(() => verifyAttestation(enrollment(p, forgedLeaf, forged, old), trust, [signer], later, quiet), AttestationFailure);
  } finally { p.done(); }
});

test('unknown and software roots are told apart, and only the anchor is logged', () => {
  const p = pki();
  try {
    const google = p.root('google', p.key('google-root'), '/serialNumber=f92009e853b6b045', 30);
    const trust = { roots: [google.cert], rootKeys: GOOGLE_ROOT_KEYS, revoked: {} };
    const unknown = p.root('unknown', p.key('unknown-root'), '/CN=Some OEM Root', 30);
    const leaf = p.issue('leaf', 'unknown-root', 'unknown.pem', { days: 30, subject: '/CN=Android Keystore Key', extension: description() });
    const lines = [];
    assert.equal(codeOf(() => verifyAttestation(enrollment(p, leaf, unknown), trust, [signer], Date.now(), { log: l => lines.push(l) })), 'UNKNOWN_ROOT_KEY');
    assert.equal(lines.length, 1);
    assert.ok(lines[0].includes('UNKNOWN_ROOT_KEY'));
    assert.ok(lines[0].includes(createHash('sha256').update(unknown.cert.raw).digest('hex')));
    assert.ok(lines[0].includes('serial=' + unknown.cert.serialNumber + ' ') && lines[0].includes('Some OEM Root'));
    assert.ok(!lines[0].includes('Android Keystore Key') && !lines[0].includes('serial=' + leaf.cert.serialNumber + ' '), 'nothing from the leaf is logged');

    const software = p.root('software', p.key('software-root', 'prime256v1'), '/C=US/ST=California/L=Mountain View/O=Google, Inc./OU=Android/CN=Android Keystore Software Attestation Root', 30);
    const softLeaf = p.issue('soft-leaf', 'software-root', 'software.pem', { days: 30, subject: '/CN=Android Keystore Key', extension: description({ security: 0 }) });
    assert.equal(codeOf(() => verifyAttestation(enrollment(p, softLeaf, software), trust, [signer], Date.now(), quiet)), 'SOFTWARE_ATTESTATION');
  } finally { p.done(); }
});

test('an expired intermediate, a revoked serial and an unlocked bootloader are refused under a trusted root', () => {
  const p = pki();
  try {
    const key = p.key('google-root');
    const root = p.root('root', key, '/serialNumber=f92009e853b6b045', 400);
    const trust = { roots: [root.cert], revoked: {} };
    const intermediate = p.issue('intermediate', key, 'root.pem', { days: 1, ca: true, subject: '/serialNumber=0123456789abcdef/title=TEE' });
    const leaf = p.issue('leaf', 'intermediate', 'intermediate.pem', { days: 30, subject: '/CN=Android Keystore Key', extension: description() });
    const input = enrollment(p, leaf, intermediate, root);
    assert.match(verifyAttestation(input, trust, [signer], Date.now(), quiet), /PUBLIC KEY/);
    assert.equal(codeOf(() => verifyAttestation(input, trust, [signer], Date.now() + 3 * DAY, quiet)), 'ATTESTATION_CERTIFICATE_EXPIRED');
    // Google's status list names serials in lowercase hex without leading zeros.
    assert.equal(codeOf(() => verifyAttestation(input, { ...trust, revoked: revoke(intermediate.cert) }, [signer], Date.now(), quiet)), 'ATTESTATION_CERTIFICATE_REVOKED');
    const unlocked = p.issue('unlocked', 'intermediate', 'intermediate.pem', { days: 30, subject: '/CN=Android Keystore Key', extension: description({ locked: false, boot: 2 }) });
    assert.equal(codeOf(() => verifyAttestation(enrollment(p, unlocked, intermediate, root), trust, [signer], Date.now(), quiet)), 'LOCKED_VERIFIED_BOOT_REQUIRED');
    const softwareLevel = p.issue('software-level', 'intermediate', 'intermediate.pem', { days: 30, subject: '/CN=Android Keystore Key', extension: description({ security: 0 }) });
    assert.equal(codeOf(() => verifyAttestation(enrollment(p, softwareLevel, intermediate, root), trust, [signer], Date.now(), quiet)), 'HARDWARE_KEY_REQUIRED');
  } finally { p.done(); }
});

test('pinned Google root keys are the published RSA and P-384 keys and stand in only for the root list', async () => {
  const fingerprints = GOOGLE_ROOT_KEYS.map(k => createHash('sha256').update(Buffer.from(k, 'base64')).digest('hex'));
  assert.deepEqual(fingerprints, ['feb2ea7551ee316ed4bb443c8293b884dbfdea40b603ee3e4f4a897e4580fbae', '3ee44512a1af2beb39c889490c60ea3f82e43f5d5a5532f5ab9419f676cd07ec']);
  const body = value => new Response(JSON.stringify(value));
  const lines = [];
  const fallback = await googleTrust(async url => { if (url.endsWith('/root')) throw new Error('offline'); return body({ entries: { abc: { status: 'REVOKED' } } }); }, { fresh: true, log: l => lines.push(l) });
  assert.deepEqual(fallback.rootKeys, GOOGLE_ROOT_KEYS);
  assert.deepEqual(fallback.revoked, { abc: { status: 'REVOKED' } });
  assert.ok(lines[0].includes('pinned'));
  // The revocation list is never skipped.
  await assert.rejects(googleTrust(async url => url.endsWith('/root') ? body([]) : new Response('no', { status: 500 }), { fresh: true, log: () => {} }), /ATTESTATION_REVOCATIONS_HTTP_500/);
  const p = pki();
  try {
    const root = p.root('root', p.key('k'), '/CN=Test only root', 2);
    const fetched = await googleTrust(async url => url.endsWith('/root') ? body([root.cert.toString()]) : body({ entries: {} }), { fresh: true, log: () => {} });
    assert.equal(fetched.rootKeys, undefined);
    assert.ok(fetched.roots[0].raw.equals(root.cert.raw));
  } finally { p.done(); }
});
