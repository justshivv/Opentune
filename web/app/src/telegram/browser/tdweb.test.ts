import { ForbiddenTdlibCall, READ_ONLY_METHODS, type TdObject } from '@opentune/shared/telegram/tdjson';
import { describe, expect, it } from 'vitest';
import { BrowserTelegramClient } from './client';
import { createTdwebTransport, tdwebDatabases, withWorkerBase, type TdwebOptions } from './tdweb';

/** tdweb's TdClient, recording what reaches it. */
function fakeTdweb(answer: (query: TdObject) => TdObject = () => ({ '@type': 'ok' })) {
  const sent: TdObject[] = [];
  const made: { options: TdwebOptions | null; closed: number; instance: { close(): void } | null } = { options: null, closed: 0, instance: null };
  class FakeTdClient {
    constructor(options: TdwebOptions) {
      made.options = options;
      made.instance = this;
    }
    send(query: TdObject) {
      sent.push(query);
      return Promise.resolve(answer(query));
    }
    close() {
      made.closed++;
    }
  }
  return { Ctor: FakeTdClient, sent, made };
}

describe('the tdweb transport', () => {
  it('starts tdweb with its own database, without logs that could name what was typed', () => {
    const { Ctor, made } = fakeTdweb();
    createTdwebTransport(Ctor, 'neptune-tdlib');
    expect(made.options).toMatchObject({ instanceName: 'neptune-tdlib', useDatabase: true, jsLogVerbosityLevel: 'error', logVerbosityLevel: 0 });
    expect(tdwebDatabases('neptune-tdlib')).toEqual(['neptune-tdlib', '/neptune-tdlib/dbfs']);
  });

  it.each([
    ['sendMessage', { chat_id: 1, input_message_content: {} }],
    ['viewMessages', { chat_id: 1, message_ids: [1] }],
    ['openChat', { chat_id: 1 }],
    ['readAllChatMentions', { chat_id: 1 }],
    ['setOption', { name: 'online', value: { '@type': 'optionValueBoolean', value: true } }],
    ['acceptCall', {}],
    ['createPrivateChat', { user_id: 1, force: true }],
    ['deleteMessages', { chat_id: 1, message_ids: [1], revoke: true }],
    ['joinChat', { chat_id: 1 }],
  ])('refuses %s before anything reaches TDLib', async (method, fields) => {
    const { Ctor, sent } = fakeTdweb();
    const transport = createTdwebTransport(Ctor, 'x');
    expect(() => transport.invoke({ '@type': method, ...fields })).toThrow(ForbiddenTdlibCall);
    const client = new BrowserTelegramClient(transport);
    await expect((client as unknown as { call(q: TdObject): Promise<TdObject> }).call({ '@type': method, ...fields })).rejects.toThrow(ForbiddenTdlibCall);
    expect(sent).toEqual([]);
  });

  it('passes the read-only calls, as a copy tdweb may write into', async () => {
    const { Ctor, sent } = fakeTdweb();
    const transport = createTdwebTransport(Ctor, 'x');
    const query = { '@type': 'setOption', name: 'online', value: { '@type': 'optionValueBoolean', value: false } };
    await transport.invoke(query);
    expect(sent).toEqual([query]);
    expect(sent[0]).not.toBe(query);
    expect(READ_ONLY_METHODS).not.toContain('sendMessage');
  });

  it('reads file parts as tdweb hands them over, a Blob', async () => {
    const { Ctor, sent } = fakeTdweb((q) => (q['@type'] === 'readFilePart' ? { '@type': 'filePart', data: new Blob([new Uint8Array([1, 2, 3, 4])]) } : { '@type': 'ok' }));
    const client = new BrowserTelegramClient(createTdwebTransport(Ctor, 'x'));
    const blob = await client.readBlob(7);
    expect(blob.size).toBe(4);
    expect([...(await client.readPart(7, 1, 2))]).toEqual([1, 2, 3, 4]);
    expect(sent.map((q) => [q['@type'], q.file_id, q.offset, q.count])).toEqual([
      ['readFilePart', 7, 0, 0],
      ['readFilePart', 7, 1, 2],
    ]);
  });

  it('tells a close by another tab from TDLib closing itself', async () => {
    const { Ctor, made } = fakeTdweb();
    const transport = createTdwebTransport(Ctor, 'x');
    let closed = false;
    void transport.closed.then(() => (closed = true));
    made.options!.onUpdate({ '@type': 'updateAuthorizationState', authorization_state: { '@type': 'authorizationStateClosed' } });
    await Promise.resolve();
    expect(closed).toBe(true);
    expect(transport.closedElsewhere()).toBe(false);
    // tdweb calls close() on its own client only when another tab's starts on the same database.
    made.instance!.close();
    expect(made.closed).toBe(1);
    expect(transport.closedElsewhere()).toBe(true);
  });
});

describe('withWorkerBase', () => {
  it('starts tdweb’s worker beside tdweb.js, and puts Worker back', () => {
    const urls: string[] = [];
    const Native = class {
      constructor(url: string | URL) {
        urls.push(String(url));
      }
    };
    const saved = globalThis.Worker;
    globalThis.Worker = Native as unknown as typeof Worker;
    try {
      class Tdweb {
        worker: unknown;
        constructor() {
          this.worker = new Worker('abc.worker.js');
        }
      }
      const Rebased = withWorkerBase(Tdweb as never, 'https://example.github.io/Opentune/player/tdlib/');
      new Rebased({} as TdwebOptions);
      expect(urls).toEqual(['https://example.github.io/Opentune/player/tdlib/abc.worker.js']);
      expect(globalThis.Worker).toBe(Native);
    } finally {
      globalThis.Worker = saved;
    }
  });
});
