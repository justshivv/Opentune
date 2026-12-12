import { fromBase64Url, shareOpen } from '@opentune/shared/share';
import { describe, expect, it } from 'vitest';
import type { NostrEvent } from '@/together/nostr';
import type { TransportFactory } from '@/together/session';
import { ConnectGroup } from './group';
import { ConnectDoors, ConnectInvite, groupKey, knock, type Knock } from './invite';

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

// Made by core's ConnectInviteTest's code (ConnectDoor.groupKey with the phone's P-256 key 0x2e…, ShareCrypto.seal):
// the invite 0x33…, the group 0x44…, ML-KEM's secret taken as 0x5a…, and WebShareTest's two P-256 keys.
const VECTOR = {
  extensionPrivate: {
    kty: 'EC',
    crv: 'P-256',
    d: 'Hx8fHx8fHx8fHx8fHx8fHx8fHx8fHx8fHx8fHx8fHx8',
    x: 'a_hdX-hFmLEMphmewJzNfTXc1xlf3R3Hc3oMZwBu8lE',
    y: 'uVLyXuwd7tH8oZGDiZBGY1fTFK37fpdguNmvyPOala0',
  } satisfies JsonWebKey,
  extensionPublic: 'BGv4XV_oRZixDKYZnsCczX013NcZX90dx3N6DGcAbvJRuVLyXuwd7tH8oZGDiZBGY1fTFK37fpdguNmvyPOala0',
  phonePublic: 'BAObhS22IkCKvlihjA8FZjGmykss_uwZiq4lAXytCdTo4gi2FuDcV3Wl2EB3XTja_UZ22jQQAhXovoV77SukrDA',
  tag: '395364973cdf8b2f4cde01a364693227',
  account: '03sN3gQ1upe3CuCw9m2ukEVJAljtCgzq5JGGWMnRXpA',
  groupSealed: 'ePqt1OI0WMMbbxq96ir6Xk1YEddLgAkWsb4-A4DUM34EUApoyo_QtFk-f7wAPAgCbOkZ25AKgX_ep-Va',
  doorSealed: 'uww903vB0Bt2O961EmZS5LGDzRlKYpyNho_TVBfudJUyjNroQZ8',
};

describe('invites, as the phone makes them', () => {
  it('derives the same door, account invite and group key', async () => {
    const invite = await ConnectInvite.of(new Uint8Array(32).fill(0x33));
    const group = await ConnectGroup.of(new Uint8Array(32).fill(0x44));
    expect(invite.tag).toBe(VECTOR.tag);
    expect((await ConnectInvite.forAccount(group)).encoded).toBe(VECTOR.account);
    expect(new TextDecoder().decode(await shareOpen(await invite.doorKey(), fromBase64Url(VECTOR.doorSealed), 'connect/knock'))).toBe('{"id":"x"}');
    const mine = await crypto.subtle.importKey('jwk', VECTOR.extensionPrivate, { name: 'ECDH', namedCurve: 'P-256' }, false, ['deriveBits']);
    const ext = fromBase64Url(VECTOR.extensionPublic);
    const phone = fromBase64Url(VECTOR.phonePublic);
    const key = await groupKey(mine, phone, ext, phone, new Uint8Array(32).fill(0x5a), invite);
    expect(await shareOpen(key, fromBase64Url(VECTOR.groupSealed), 'connect/group')).toEqual(group.secret);
  });

  it('reads its links, and a group link is not one', async () => {
    const invite = await ConnectInvite.generate();
    const group = await ConnectGroup.generate();
    expect(ConnectInvite.parse(invite.appLink)).toBe(invite.encoded);
    expect(ConnectInvite.parse(invite.webLink)).toBe(invite.encoded);
    expect(ConnectInvite.parse(group.webLink)).toBeNull();
    expect(ConnectGroup.parse(invite.webLink)).toBeNull();
    expect(ConnectGroup.parse(invite.appLink)).toBeNull();
  });
});

describe('knocking at the door', () => {
  const group = ConnectGroup.of(new Uint8Array(32).fill(0x44));

  it('lets a device with the invite in, and the secret never crosses in the clear', async () => {
    const { transport, kept } = hub();
    const invite = await ConnectInvite.generate();
    let asked: Knock | null = null;
    const doors = new ConnectDoors(() => [invite], () => group, () => 'Pixel 9', (_, k) => ((asked = k), true), transport);
    doors.open();
    const joined = await knock(invite, 'Laptop', transport, 10_000);
    doors.close();
    expect(joined?.by).toBe('Pixel 9');
    expect(joined?.group.encoded).toBe((await group).encoded);
    expect(asked!.name).toBe('Laptop');
    const secret = (await group).encoded;
    expect(kept.some((e) => e.content.includes(secret) || e.content.includes('Pixel 9'))).toBe(false);
  });

  it('a link lets one device in, and nobody after it', async () => {
    const { transport } = hub();
    const invite = await ConnectInvite.generate();
    let used: string | null = null;
    const doors = new ConnectDoors(() => [invite], () => group, () => 'Pixel 9', (_, k) => {
      if (used && used !== k.id) return false;
      used = k.id;
      return true;
    }, transport);
    doors.open();
    expect(await knock(invite, 'First', transport, 10_000)).not.toBeNull();
    expect(await knock(invite, 'Second', transport, 2_500)).toBeNull();
    doors.close();
  });

  it('a knock at another door is not answered', async () => {
    const { transport } = hub();
    const other = await ConnectInvite.generate();
    const doors = new ConnectDoors(() => [other], () => group, () => 'Pixel 9', () => true, transport);
    doors.open();
    expect(await knock(await ConnectInvite.generate(), 'Laptop', transport, 2_500)).toBeNull();
    doors.close();
  });
});
