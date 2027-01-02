// @vitest-environment happy-dom
import { beforeEach, expect, it, vi } from 'vitest';
import type { RoomView } from './session';

/** Each room opened: who as, and whether it said goodbye. */
const rooms = vi.hoisted(() => [] as { name: string; hosting: boolean; stopped: boolean; view: object }[]);
vi.mock('./session', () => ({
  RoomSession: class {
    stopped = false;
    view: Partial<RoomView>;
    constructor(
      code: { raw?: string },
      public name: string,
      public hosting: boolean,
    ) {
      this.view = { code: code.raw ?? 'K7QXM2PA9DTE', myName: name, phase: 'live' };
      rooms.push(this as never);
    }
    start = async () => undefined;
    stop() {
      this.stopped = true;
    }
  },
}));
vi.mock('@/state/player', () => ({ getAudio: () => null, loadingTrack: () => null, positionNow: () => 0, partyPlayer: { setRate: () => undefined }, setPartyHooks: () => undefined, usePlayer: { getState: () => ({ queue: [], index: -1 }), subscribe: () => () => undefined } }));

const restored = (persisted: boolean) => dispatchEvent(Object.assign(new Event('pageshow'), { persisted }));
beforeEach(() => {
  rooms.length = 0;
});

it('a guest coming back to the page with the browser’s Back is in the room again', async () => {
  const { joinRoom, leaveRoom } = await import('./room');
  await joinRoom('K7QXM2PA9DTE', 'Guest');
  dispatchEvent(new Event('pagehide'));
  expect(rooms[0]!.stopped).toBe(true);
  restored(false);
  expect(rooms).toHaveLength(1);
  restored(true);
  await vi.waitFor(() => expect(rooms).toHaveLength(2));
  expect(rooms[1]).toMatchObject({ name: 'Guest', hosting: false, stopped: false });
  leaveRoom();
});

it('a host coming back sees that the room is over', async () => {
  const { createRoom, leaveRoom, useRoom } = await import('./room');
  await createRoom('Host');
  dispatchEvent(new Event('pagehide'));
  restored(true);
  expect(useRoom.getState().view).toMatchObject({ phase: 'ended' });
  expect(rooms).toHaveLength(1);
  leaveRoom();
});
