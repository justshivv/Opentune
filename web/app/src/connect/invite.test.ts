import { fromBase64Url, toBase64Url } from '@opentune/shared/share';
import { describe, expect, it } from 'vitest';
import { AdmitKem, newPrivateKey, publicKeyOf } from '@/together/crypto';
import { signedEvent, type NostrEvent } from '@/together/nostr';
import type { TransportFactory } from '@/together/session';
import { afterOldSecret, description, keptIn } from './accountSync';
import { ConnectGroup } from './group';
import {
  ConnectDoors, ConnectInvite, groupKey, knock, knocking, MAX_OFFERS, MAX_WAITING, NEW_EVERY_MS, NONCE_SIZE, offer, readAnswer, readKnock, readNonce, readOffer,
  readReveal, type Joined, type Knock, type KnockOffer, type KnockRequest,
} from './invite';
import VECTOR from './inviteVector.json';

/** An in-memory relay: every transport hears what any of them publishes, as relays pass it on. */
function hub() {
  const kept: NostrEvent[] = [];
  const listeners = new Set<(e: NostrEvent) => void>();
  const transport: TransportFactory = (_filter, onEvent) => ({
    start: () => void listeners.add(onEvent),
    publish: (e) => {
      kept.push(e);
      for (const l of [...listeners]) setTimeout(() => l(e), 0);
      return true;
    },
    close: () => void listeners.delete(onEvent),
  });
  return { transport, kept };
}

const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms));

/** One-use keys for a knock, for tests that give its id. */
async function freshKeys() {
  const pair = await crypto.subtle.generateKey({ name: 'ECDH', namedCurve: 'P-256' }, false, ['deriveBits']);
  const pub = new Uint8Array(await crypto.subtle.exportKey('raw', pair.publicKey));
  return { pair, pub, kem: AdmitKem.generate() };
}

/** A door of [g] at [invite]'s, answering each knock put to the person with [decide] (yes by default; null: not yet). */
function door(
  transport: TransportFactory, invite: ConnectInvite, g: ConnectGroup, asked: KnockRequest[] = [], decide: (r: KnockRequest) => boolean | null = () => true,
  /** Someone else's door: it answers with [g] whatever the invite leads to. */
  rogue = false, clock: () => number = Date.now,
) {
  const doors = new ConnectDoors(() => [invite], async () => g, () => 'Pixel 9', (_i, r) => {
    asked.push(r);
    const yes = decide(r);
    if (yes !== null) r.decide(yes);
  }, undefined, undefined, transport, clock, !rogue);
  doors.open();
  return doors;
}

/** The knocker's keys from the vector, as the app's test made them. */
async function vectorKnocking(invite: ConnectInvite) {
  const pub = fromBase64Url(VECTOR.e);
  const jwk: JsonWebKey = { kty: 'EC', crv: 'P-256', d: VECTOR.d, x: toBase64Url(pub.slice(1, 33)), y: toBase64Url(pub.slice(33)) };
  const priv = await crypto.subtle.importKey('jwk', jwk, { name: 'ECDH', namedCurve: 'P-256' }, false, ['deriveBits']);
  const nonce = fromBase64Url(VECTOR.nonce);
  return knocking(invite, 'Laptop', { pair: { privateKey: priv, publicKey: priv }, pub, kem: AdmitKem.generate(fromBase64Url(VECTOR.kemSeed)), id: VECTOR.id, nonces: () => nonce.slice() });
}

/** An event as the relays pass it on, signed by [pubkey]. */
const eventOf = (content: string, pubkey: string, tag: string): NostrEvent => ({ id: '', pubkey, created_at: 0, kind: 21421, tags: [['t', tag]], content, sig: '' });
/** The offers a door made, each once. */
const offersIn = (kept: NostrEvent[]) => new Set(kept.filter((e) => e.content.includes('"o"')).map((e) => e.id)).size;
const pubOf = (key: Uint8Array) => publicKeyOf(key);

describe('invites, as the app makes them', () => {
  it('opens the offer and the answer the app made, with the same code', async () => {
    const invite = (await ConnectInvite.fromText(`opentune://connect/invite#${VECTOR.invite}`))!;
    const group = (await ConnectGroup.fromText(VECTOR.group))!;
    expect(invite.tag).toBe(VECTOR.tag);
    expect(await invite.leadsTo(group)).toBe(true);
    expect((await ConnectInvite.forAccount(group)).bare).toBe(VECTOR.account);
    expect((await ConnectInvite.forAccount(group, 3)).bare).toBe(VECTOR.account3);
    const made = await vectorKnocking(invite);
    // The offer: this browser's nonce goes back for it.
    const sent = await readOffer(invite, made, eventOf(VECTOR.offer, VECTOR.pubkey, invite.tag), newPrivateKey());
    expect(toBase64Url((await readNonce(invite, sent!.content))!.n)).toBe(VECTOR.nonce);
    expect(await readReveal(invite, made, eventOf(VECTOR.reveal, VECTOR.pubkey, invite.tag))).toEqual({ by: VECTOR.by, code: VECTOR.code });
    const joined = await readAnswer(invite, made, eventOf(VECTOR.answer, VECTOR.pubkey, invite.tag));
    expect(joined?.group.encoded).toBe(group.encoded);
    expect(joined?.by).toBe(VECTOR.by);
  });

  it('reads its links: a group link, or one without its commitment, is not one', async () => {
    const group = await ConnectGroup.generate();
    const invite = await ConnectInvite.generate(group);
    expect(ConnectInvite.parse(invite.appLink)).toBe(invite.encoded);
    expect(ConnectInvite.parse(invite.webLink)).toBe(invite.encoded);
    expect(await (await ConnectInvite.fromText(invite.webLink))!.leadsTo(group)).toBe(true);
    expect(await invite.leadsTo(await ConnectGroup.generate())).toBe(false);
    expect(ConnectInvite.parse(`opentune://connect/invite#${invite.bare}`)).toBeNull();
    expect(ConnectInvite.parse(group.appLink)).toBeNull();
    expect(ConnectInvite.parse(group.webLink)).toBeNull();
    expect((await ConnectInvite.forAccount(group)).bare).not.toBe((await ConnectInvite.forAccount(group, 1)).bare);
  });

  it('binds the key to the exchange', async () => {
    const group = await ConnectGroup.generate();
    const invite = await ConnectInvite.generate(group);
    const ecdh = { name: 'ECDH', namedCurve: 'P-256' } as const;
    const a = await crypto.subtle.generateKey(ecdh, true, ['deriveBits']);
    const b = await crypto.subtle.generateKey(ecdh, true, ['deriveBits']);
    const ka = new Uint8Array(await crypto.subtle.exportKey('raw', a.publicKey));
    const kb = new Uint8Array(await crypto.subtle.exportKey('raw', b.publicKey));
    const kem = new Uint8Array(32).fill(7);
    const m = new Uint8Array(AdmitKem.PUBLIC_SIZE).fill(1);
    const c = new Uint8Array(AdmitKem.CIPHERTEXT_SIZE).fill(2);
    const seal = async (key: CryptoKey) => new Uint8Array(await crypto.subtle.encrypt({ name: 'AES-GCM', iv: new Uint8Array(12) }, key, new Uint8Array(4)));
    const one = await seal(await groupKey(a.privateKey, kb, ka, kb, kem, m, c, 'id-0123456789abcdef', invite));
    expect(await seal(await groupKey(b.privateKey, ka, ka, kb, kem, m, c, 'id-0123456789abcdef', invite))).toEqual(one);
    const c2 = c.slice();
    c2[0] = 9;
    expect(await seal(await groupKey(a.privateKey, kb, ka, kb, kem, m, c2, 'id-0123456789abcdef', invite))).not.toEqual(one);
    expect(await seal(await groupKey(a.privateKey, kb, ka, kb, kem, m, c, 'id-0123456789abcdeX', invite))).not.toEqual(one);
  });
});

describe('knocking at the door', () => {
  it('lets a device in once the person says so, both showing the same code', async () => {
    const group = await ConnectGroup.generate();
    const invite = await ConnectInvite.generate(group);
    const { transport, kept } = hub();
    const asked: KnockRequest[] = [];
    const offers: KnockOffer[] = [];
    const doors = door(transport, invite, group, asked, () => null);
    const joining = knock(invite, 'Laptop', (o) => offers.push(o), transport, 10_000);
    for (let i = 0; i < 100 && (!asked.length || !offers.length); i++) await sleep(20);
    expect(asked).toHaveLength(1);
    expect(asked[0]!.name).toBe('Laptop');
    expect(offers[0]).toEqual({ by: 'Pixel 9', code: asked[0]!.code });
    expect(asked[0]!.code).toMatch(/^[0-9]{6}$/);
    expect(kept.some((e) => e.content.includes('"a"'))).toBe(false);
    asked[0]!.decide(true);
    const joined = await joining;
    doors.close();
    expect(joined?.group.encoded).toBe(group.encoded);
    expect(kept.some((e) => e.content.includes(group.encoded))).toBe(false);
  });

  it('the answer says which groups were left', async () => {
    const group = await ConnectGroup.generate();
    const gone = (await ConnectGroup.generate()).tag;
    const invite = await ConnectInvite.generate(group);
    const { transport, kept } = hub();
    const doors = door(transport, invite, group);
    // The group's own tag, and anything that isn't a tag, aren't passed on.
    doors.left = () => [gone, group.tag, 'not a tag'];
    const joined = await knock(invite, 'Laptop', undefined, transport, 10_000);
    doors.close();
    expect(joined?.group.encoded).toBe(group.encoded);
    expect(joined?.left).toEqual([gone]);
    // Sealed at the door like the rest: nothing on the relay names it.
    expect(kept.some((e) => e.content.includes(gone))).toBe(false);
  });

  it('a device they don’t let in stays out', async () => {
    const group = await ConnectGroup.generate();
    const invite = await ConnectInvite.generate(group);
    const { transport, kept } = hub();
    const doors = door(transport, invite, group, [], () => false);
    expect(await knock(invite, 'Laptop', undefined, transport, 1_500)).toBeNull();
    doors.close();
    expect(kept.some((e) => e.content.includes('"a"'))).toBe(false);
  });

  it('turns down an answer from someone else with the invite', async () => {
    const group = await ConnectGroup.generate();
    const theirs = await ConnectGroup.generate();
    for (const invite of [await ConnectInvite.generate(group), await ConnectInvite.forAccount(group), await ConnectInvite.forAccount(group, 2)]) {
      const { transport, kept } = hub();
      const doors = door(transport, invite, theirs, [], () => true, true);
      expect(await knock(invite, 'Laptop', undefined, transport, 1_500)).toBeNull();
      doors.close();
      expect(kept.some((e) => e.content.includes('"a"'))).toBe(true);
    }
  });

  it('shows a code only once both nonces are in, and takes the answer only after it', async () => {
    const group = await ConnectGroup.generate();
    const invite = await ConnectInvite.generate(group);
    const made = await knocking(invite, 'Laptop');
    const k = (await readKnock(invite, made.content)) as Knock;
    const o = (await offer(invite, k, group, 'Pixel 9', newPrivateKey()))!;
    // Before the knocking browser's nonce, the door has no code to show and no answer to give.
    expect(o.code()).toBeNull();
    expect(await o.answer()).toBeNull();
    const n = (await readNonce(invite, (await readOffer(invite, made, o.offer, newPrivateKey()))!.content))!;
    expect(n.id).toBe(k.id);
    const revealed = (await o.reveal(n.n))!;
    expect(revealed.first).toBe(true);
    // The same nonce again gets the same reveal; another one, nothing: the code is made once.
    expect((await o.reveal(n.n))?.code).toBe(revealed.code);
    expect(await o.reveal(new Uint8Array(NONCE_SIZE))).toBeNull();
    const answer = (await o.answer())!;
    expect(await readAnswer(invite, made, answer)).toBeNull();
    expect(await readReveal(invite, made, { ...revealed.event, pubkey: pubOf(newPrivateKey()) })).toBeNull();
    expect(await readReveal(invite, made, revealed.event)).toEqual({ by: 'Pixel 9', code: revealed.code });
    expect((await readAnswer(invite, made, answer))?.group.encoded).toBe(group.encoded);
    expect(await readAnswer(invite, made, { ...answer, pubkey: pubOf(newPrivateKey()) })).toBeNull();
  });

  it('answers only a few offers to one knock', async () => {
    // Someone with the invite sends offer after offer, to reveal only the one whose code matches.
    const group = await ConnectGroup.generate();
    const invite = await ConnectInvite.generate(group);
    const made = await knocking(invite, 'Laptop');
    const k = (await readKnock(invite, made.content))!;
    const offers = [];
    for (let i = 0; i < MAX_OFFERS + 2; i++) offers.push((await offer(invite, k, await ConnectGroup.generate(), 'Pixel 9', newPrivateKey()))!);
    const nonces = [];
    for (const o of offers) nonces.push(await readOffer(invite, made, o.offer, newPrivateKey()));
    expect(nonces.filter(Boolean)).toHaveLength(MAX_OFFERS);
    expect(nonces.slice(MAX_OFFERS).every((n) => n === null)).toBe(true);
    // One already answered is answered again (a nonce lost on the way).
    expect(await readOffer(invite, made, offers[0]!.offer, newPrivateKey())).not.toBeNull();
  });

  it('someone with the invite can’t make the codes match', async () => {
    // An onlooker knocks under the device's id with keys of its own and offers the device keys of its own:
    // it offers before it knows the device's nonce, and the door's code hangs on the door's nonce.
    const group = await ConnectGroup.generate();
    const invite = await ConnectInvite.generate(group);
    const device = await knocking(invite, 'Laptop');
    const seen = (await readKnock(invite, device.content))!;
    const onlooker = await knocking(invite, 'Laptop', { ...(await freshKeys()), id: seen.id });
    const doorOffer = (await offer(invite, (await readKnock(invite, onlooker.content))!, group, 'Pixel 9', newPrivateKey()))!;
    const toDoor = (await readOffer(invite, onlooker, doorOffer.offer, newPrivateKey()))!;
    const doorCode = (await doorOffer.reveal((await readNonce(invite, toDoor.content))!.n))!.code;
    const fake = (await offer(invite, seen, await ConnectGroup.generate(), 'Pixel 9', newPrivateKey()))!;
    const toFake = (await readOffer(invite, device, fake.offer, newPrivateKey()))!;
    const deviceCode = (await readReveal(invite, device, (await fake.reveal((await readNonce(invite, toFake.content))!.n))!.event))!.code;
    expect(deviceCode).not.toBe(doorCode);
  });

  it('a knock under another device’s id is another knock', async () => {
    const group = await ConnectGroup.generate();
    const invite = await ConnectInvite.generate(group);
    const { transport, kept } = hub();
    let now = 1_000_000;
    const asked: KnockRequest[] = [];
    const doors = door(transport, invite, group, asked, () => true, false, () => now);
    const pool = transport({}, () => {}, () => {});
    // Someone knocks first under an id, with keys of its own, and says no more.
    const first = await knocking(invite, 'Laptop', { ...(await freshKeys()), id: 'the-device-id-0123' });
    pool.publish(await signedEvent(newPrivateKey(), 21421, [['t', invite.tag]], first.content));
    // Until the door has answered it (an offer is out), not for a guessed while: on a busy machine the
    // KEM can take longer than any fixed sleep, and the clock moving first makes the two knocks one.
    for (let i = 0; i < 1500 && offersIn(kept) < 1; i++) await sleep(20);
    expect(offersIn(kept)).toBe(1);
    now += NEW_EVERY_MS;
    // The device's own knock under that id: an offer of its own, and in.
    const made = await knocking(invite, 'Laptop', { ...(await freshKeys()), id: 'the-device-id-0123' });
    const signer = newPrivateKey();
    let joined: Joined | null = null;
    // One event at a time, in the order they came: the answer is read with what the reveal before it left,
    // and handled alongside the reveal (as it was) it is sometimes read first, found unreadable, and lost.
    let queue: Promise<unknown> = Promise.resolve();
    const mine = transport({}, (e) => {
      queue = queue.then(async () => {
        const n = await readOffer(invite, made, e, signer);
        if (n) return void mine.publish(n);
        await readReveal(invite, made, e);
        joined ??= await readAnswer(invite, made, e);
      });
    }, () => {});
    mine.start();
    mine.publish(await signedEvent(signer, 21421, [['t', invite.tag]], made.content));
    // Generous: the whole exchange (KEM and ECDH both ways) is slow while the rest of the suite runs.
    for (let i = 0; i < 1500 && !joined; i++) await sleep(20);
    expect((joined as Joined | null)?.group.encoded).toBe(group.encoded);
    expect(asked).toHaveLength(1);
    doors.close();
    mine.close();
  }, 60_000);

  it('limits the knocks, one waiting at a time from one key', async () => {
    const group = await ConnectGroup.generate();
    const invite = await ConnectInvite.generate(group);
    const { transport, kept } = hub();
    let now = 1_000_000;
    const doors = door(transport, invite, group, [], () => null, false, () => now);
    const pool = transport({}, () => {}, () => {});
    const send = async (key: Uint8Array) => pool.publish(await signedEvent(key, 21421, [['t', invite.tag]], (await knocking(invite, 'Someone')).content));
    for (let i = 0; i < 5; i++) await send(newPrivateKey());
    await sleep(300);
    expect(offersIn(kept)).toBe(1);
    const one = newPrivateKey();
    now += NEW_EVERY_MS;
    await send(one);
    await sleep(150);
    now += NEW_EVERY_MS;
    await send(one);
    await sleep(150);
    expect(offersIn(kept)).toBe(2);
    for (let i = 0; i < 5; i++) {
      now += NEW_EVERY_MS;
      await send(newPrivateKey());
      await sleep(100);
    }
    expect(offersIn(kept)).toBe(MAX_WAITING);
    doors.close();
  });

  it('says so when a link was made before the secret changed', async () => {
    const group = await ConnectGroup.generate();
    const invite = await ConnectInvite.generate(group);
    const { transport, kept } = hub();
    const doors = door(transport, invite, await ConnectGroup.generate());
    let outdated = false;
    expect(await knock(invite, 'Laptop', undefined, transport, 1_000, undefined, () => { outdated = true; })).toBeNull();
    expect(outdated).toBe(true);
    expect(kept.some((e) => e.content.includes('"o"') || e.content.includes('"a"'))).toBe(false);
    doors.close();
  });

  it('a knock at another door is not answered', async () => {
    const group = await ConnectGroup.generate();
    const { transport } = hub();
    const doors = door(transport, await ConnectInvite.generate(group), group);
    expect(await knock(await ConnectInvite.generate(group), 'Laptop', undefined, transport, 1_000)).toBeNull();
    doors.close();
  });
});

describe('the account', () => {
  it('keeps which invite, and an old device doesn’t win it', async () => {
    const group = await ConnectGroup.generate();
    // The invite's group is named beside it, so a device that knows it was left doesn't knock there.
    expect(keptIn(await description(group, 4))).toEqual({ invite: (await ConnectInvite.forAccount(group, 4)).bare, epoch: 4, left: [], group: group.tag });
    expect(keptIn(await description(group))).toEqual({ invite: (await ConnectInvite.forAccount(group)).bare, epoch: 0, left: [], group: group.tag });
    expect(keptIn(`opentune-connect:v2:${(await ConnectInvite.forAccount(group)).bare}`)).toEqual({ invite: (await ConnectInvite.forAccount(group)).bare, epoch: 0, left: [] });
    // Groups left because their secret got out are named beside the invite; anything that isn't a tag is dropped.
    const gone = (await ConnectGroup.generate()).tag;
    expect(keptIn(await description(group, 2, [gone, 'not a tag', gone]))).toEqual({ invite: (await ConnectInvite.forAccount(group, 2)).bare, epoch: 2, left: [gone], group: group.tag });
    expect(keptIn(`opentune-connect:v1:${group.encoded}`)).toEqual({ secret: group.encoded });
    const other = (await ConnectGroup.generate()).encoded;
    // The secret found is never joined: this browser's own group's invite goes back.
    expect(afterOldSecret(group.encoded, group.encoded)).toEqual({ write: group.encoded, seen: true });
    expect(afterOldSecret(other, group.encoded)).toEqual({ write: other, seen: false });
  });
});
