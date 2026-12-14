import { fromBase64Url, toBase64Url } from '@opentune/shared/share';
import { describe, expect, it } from 'vitest';
import { AdmitKem, newPrivateKey } from '@/together/crypto';
import { signedEvent, type NostrEvent } from '@/together/nostr';
import type { TransportFactory } from '@/together/session';
import { afterOldSecret, description, keptIn } from './accountSync';
import { ConnectGroup } from './group';
import {
  ConnectDoors, ConnectInvite, groupKey, knock, knocking, MAX_WAITING, NEW_EVERY_MS, offer, readAnswer, readKnock, readOffer,
  type Knock, type KnockOffer, type KnockRequest,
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

/** A door of [g] at [invite]'s, answering each knock put to the person with [decide] (yes by default; null: not yet). */
function door(transport: TransportFactory, invite: ConnectInvite, g: ConnectGroup, asked: KnockRequest[] = [], decide: (r: KnockRequest) => boolean | null = () => true) {
  const doors = new ConnectDoors(() => [invite], async () => g, () => 'Pixel 9', (_i, r) => {
    asked.push(r);
    const yes = decide(r);
    if (yes !== null) r.decide(yes);
  }, undefined, undefined, transport);
  doors.open();
  return doors;
}

/** The knocker's keys from the vector, as the app's test made them. */
async function vectorKnocking(invite: ConnectInvite) {
  const pub = fromBase64Url(VECTOR.e);
  const jwk: JsonWebKey = { kty: 'EC', crv: 'P-256', d: VECTOR.d, x: toBase64Url(pub.slice(1, 33)), y: toBase64Url(pub.slice(33)) };
  const priv = await crypto.subtle.importKey('jwk', jwk, { name: 'ECDH', namedCurve: 'P-256' }, false, ['deriveBits']);
  return knocking(invite, 'Laptop', { pair: { privateKey: priv, publicKey: priv }, pub, kem: AdmitKem.generate(fromBase64Url(VECTOR.kemSeed)), id: VECTOR.id });
}

describe('invites, as the app makes them', () => {
  it('opens the offer and the answer the app made, with the same code', async () => {
    const invite = (await ConnectInvite.fromText(`opentune://connect/invite#${VECTOR.invite}`))!;
    const group = (await ConnectGroup.fromText(VECTOR.group))!;
    expect(invite.tag).toBe(VECTOR.tag);
    expect(await invite.leadsTo(group)).toBe(true);
    expect((await ConnectInvite.forAccount(group)).bare).toBe(VECTOR.account);
    expect((await ConnectInvite.forAccount(group, 3)).bare).toBe(VECTOR.account3);
    const made = await vectorKnocking(invite);
    expect(await readOffer(invite, made, VECTOR.offer)).toEqual({ by: VECTOR.by, code: VECTOR.code });
    const joined = await readAnswer(invite, made, VECTOR.answer);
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
      const doors = door(transport, invite, theirs);
      expect(await knock(invite, 'Laptop', undefined, transport, 1_500)).toBeNull();
      doors.close();
      expect(kept.some((e) => e.content.includes('"a"'))).toBe(true);
    }
  });

  it('turns down an answer whose code it never showed', async () => {
    const group = await ConnectGroup.generate();
    const invite = await ConnectInvite.generate(group);
    const made = await knocking(invite, 'Laptop');
    const k = (await readKnock(invite, made.content)) as Knock;
    const o = (await offer(invite, k, group, 'Pixel 9', newPrivateKey()))!;
    const answer = (await o.answer())!;
    expect(await readAnswer(invite, made, answer.content)).toBeNull();
    expect((await readOffer(invite, made, o.offer.content))?.code).toBe(o.code);
    expect((await readAnswer(invite, made, answer.content))?.group.encoded).toBe(group.encoded);
  });

  it('limits the knocks', async () => {
    const group = await ConnectGroup.generate();
    const invite = await ConnectInvite.generate(group);
    const { transport } = hub();
    let now = 1_000_000;
    const asked: KnockRequest[] = [];
    const doors = new ConnectDoors(() => [invite], async () => group, () => 'Pixel 9', (_i, r) => void asked.push(r), undefined, undefined, transport, () => now);
    doors.open();
    const signer = newPrivateKey();
    const pool = transport({}, () => {}, () => {});
    const send = async () => pool.publish(await signedEvent(signer, 21421, [['t', invite.tag]], (await knocking(invite, 'Someone')).content));
    for (let i = 0; i < 5; i++) await send();
    await sleep(300);
    expect(asked).toHaveLength(1);
    for (let i = 0; i < 5; i++) {
      now += NEW_EVERY_MS;
      await send();
      await sleep(100);
    }
    expect(asked).toHaveLength(MAX_WAITING);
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
    expect(keptIn(await description(group, 4))).toEqual({ invite: (await ConnectInvite.forAccount(group, 4)).bare, epoch: 4 });
    expect(keptIn(await description(group))).toEqual({ invite: (await ConnectInvite.forAccount(group)).bare, epoch: 0 });
    expect(keptIn(`opentune-connect:v1:${group.encoded}`)).toEqual({ secret: group.encoded });
    const other = (await ConnectGroup.generate()).encoded;
    expect(afterOldSecret(group.encoded, group.encoded)).toEqual({ write: group.encoded, join: null, seen: true });
    expect(afterOldSecret(other, group.encoded)).toEqual({ write: other, join: null, seen: false });
    expect(afterOldSecret(null, group.encoded)).toEqual({ write: group.encoded, join: group.encoded, seen: true });
  });
});
