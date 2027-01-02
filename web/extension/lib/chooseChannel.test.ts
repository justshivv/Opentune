import assert from 'node:assert/strict';
import { it } from 'node:test';
import { chooseChannel } from './ytAuthCore.ts';

const channel = (authUser: string, pageId: string | null, name: string) => ({
  id: `${authUser}:${pageId ?? 'own'}`, name, handle: null, avatarUrl: null, brand: pageId !== null, authUser, pageId, selectedOnWeb: pageId === null,
});
const login = (authUser: string, email: string, pages: string[] = []) => ({
  authUser, name: email, email, avatarUrl: null, channels: [channel(authUser, null, email), ...pages.map((p) => channel(authUser, p, `${email}/${p}`))],
});
const pick = (list: ReturnType<typeof login>[], selectedChannelId: string, selectedEmail: string | null) =>
  chooseChannel({ list, webIndex: '0' }, { connected: true, selectedChannelId, selectedEmail })?.name;

it('follows the chosen login when its number in the browser changes', () => {
  const before = [login('0', 'me@example.com'), login('1', 'work@example.com', ['band'])];
  assert.equal(pick(before, '1:band', 'work@example.com'), 'work@example.com/band');
  // The first login signed out, and someone else signed in: the numbers moved.
  const after = [login('0', 'work@example.com', ['band']), login('1', 'guest@example.com')];
  assert.equal(pick(after, '1:band', 'work@example.com'), 'work@example.com/band');
  assert.equal(pick(after, '1:own', 'gone@example.com'), 'work@example.com');
  // Chosen before the address was kept.
  assert.equal(pick(after, '1:own', null), 'guest@example.com');
});
