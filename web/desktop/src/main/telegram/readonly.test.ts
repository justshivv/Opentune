import assert from 'node:assert/strict';
import { readdirSync, readFileSync } from 'node:fs';
import { join } from 'node:path';
import { test } from 'node:test';
import { TdlTelegramClient, type TdTransport } from '@opentune/shared/telegram/client';
import { tdFile } from './fixtures.test-util.ts';
import { assertReadOnly, EXECUTE_METHODS, ForbiddenTdlibCall, READ_ONLY_METHODS, td, typeOf, type TdObject } from '@opentune/shared/telegram/tdjson';

/**
 * The Telegram client is read-only, as on the phone: it never sends, edits, forwards or deletes
 * a message, never marks anything read or viewed, never joins or leaves, and stays offline.
 * These tests hold the list of TDLib methods it may call to exactly that.
 */

const EXPECTED = [
  'getAuthorizationState',
  'setTdlibParameters',
  'setAuthenticationPhoneNumber',
  'resendAuthenticationCode',
  'checkAuthenticationCode',
  'checkAuthenticationPassword',
  'requestQrCodeAuthentication',
  'logOut',
  'close',
  'getMe',
  'setOption',
  'loadChats',
  'getChats',
  'getChat',
  'createPrivateChat',
  'searchChatMessages',
  'getMessage',
  'getFile',
  'downloadFile',
  'getFileDownloadedPrefixSize',
  'readFilePart',
  'cancelDownloadFile',
  'deleteFile',
  'optimizeStorage',
  'getStorageStatisticsFast',
];

/** Methods that would change something on Telegram or tell anyone anything. */
const WRITES = [
  'sendMessage',
  'sendMessageAlbum',
  'forwardMessages',
  'editMessageText',
  'deleteMessages',
  'viewMessages',
  'openChat',
  'readAllChatMentions',
  'readAllChatReactions',
  'readChatList',
  'toggleChatIsMarkedAsUnread',
  'joinChat',
  'leaveChat',
  'addChatMember',
  'setMessageReaction',
  'addMessageReaction',
  'sendChatAction',
  'setChatDraftMessage',
  'deleteChatHistory',
  'setProfilePhoto',
  'setName',
  'setBio',
  'terminateSession',
  'terminateAllOtherSessions',
  'confirmQrCodeAuthentication',
  'setUsername',
];

test('telegram read-only: the allowed methods are exactly the reading ones', () => {
  assert.deepEqual([...READ_ONLY_METHODS].sort(), [...EXPECTED].sort());
  for (const method of WRITES) {
    assert.ok(!READ_ONLY_METHODS.includes(method), method);
    assert.throws(() => assertReadOnly({ '@type': method }), ForbiddenTdlibCall, method);
    assert.throws(() => assertReadOnly({ _: method }), ForbiddenTdlibCall, method);
  }
  assert.throws(() => assertReadOnly({}), ForbiddenTdlibCall);
  assert.deepEqual(EXECUTE_METHODS, ['setLogVerbosityLevel', 'setLogStream']);
});

test('telegram read-only: setOption only ever keeps the listener offline', () => {
  assertReadOnly(td.stayOffline());
  assert.throws(() => assertReadOnly({ '@type': 'setOption', name: 'online', value: { '@type': 'optionValueBoolean', value: true } }), ForbiddenTdlibCall);
  assert.throws(() => assertReadOnly({ '@type': 'setOption', name: 'use_storage_optimizer', value: { '@type': 'optionValueBoolean', value: false } }), ForbiddenTdlibCall);
  assert.throws(() => assertReadOnly({ '@type': 'setOption', name: 'online' }), ForbiddenTdlibCall);
  assert.throws(() => assertReadOnly({ '@type': 'createPrivateChat', user_id: 1, force: true }), ForbiddenTdlibCall);
});

/** A transport that records every request and answers what a TDLib would, enough for each call to finish. */
function recorder(): TdTransport & { sent: TdObject[] } {
  const sent: TdObject[] = [];
  return {
    sent,
    onUpdate: () => () => undefined,
    async invoke(request) {
      sent.push(request);
      switch (typeOf(request)) {
        case 'getMe':
          return { _: 'user', id: 42, first_name: 'Ada', last_name: '' };
        case 'getChats':
          return { _: 'chats', total_count: 2, chat_ids: [42, -100500] };
        case 'loadChats':
          throw Object.assign(new Error('Not Found'), { code: 404 });
        case 'createPrivateChat':
        case 'getChat': {
          const id = request.user_id ?? request.chat_id;
          return id === 42
            ? { _: 'chat', id: 42, title: 'Ada', type: { _: 'chatTypePrivate', user_id: 42 } }
            : { _: 'chat', id, title: 'Channel', type: { _: 'chatTypeSupergroup', supergroup_id: 500, is_channel: true } };
        }
        case 'searchChatMessages':
          return { _: 'foundChatMessages', total_count: 0, messages: [], next_from_message_id: 0 };
        case 'getMessage':
          return { _: 'message', id: 1, chat_id: 42, date: 1, content: { _: 'messageText' } };
        case 'getFile':
        case 'downloadFile':
          return tdFile(1, 'u', 10);
        case 'getFileDownloadedPrefixSize':
          return { _: 'fileDownloadedPrefixSize', size: 10 };
        case 'readFilePart':
          return { _: 'data', data: 'AAEC' };
        case 'optimizeStorage':
          return { _: 'storageStatistics', size: 0, count: 0, by_chat: [] };
        case 'getStorageStatisticsFast':
          return { _: 'storageStatisticsFast', files_size: 0, file_count: 0, database_size: 0 };
        case 'getAuthorizationState':
          return { _: 'authorizationStateWaitPhoneNumber' };
        default:
          return { _: 'ok' };
      }
    },
  };
}

test('telegram read-only: everything the client does sends only allowed methods', async () => {
  const transport = recorder();
  const client = new TdlTelegramClient(transport);
  await client.authorizationState();
  await client.setParameters({
    apiId: 1,
    apiHash: '0'.repeat(32),
    databaseDirectory: '/db',
    filesDirectory: '/files',
    databaseKey: new Uint8Array(32),
    systemLanguage: 'en',
    deviceModel: 'PC',
    systemVersion: 'Linux',
    appVersion: '1',
  });
  await client.setPhoneNumber('+447700900123');
  await client.resendCode();
  await client.checkCode('12345');
  await client.checkPassword('secret');
  await client.requestQrCode();
  await client.me();
  await client.stayOffline();
  const chats = await client.chats(100);
  assert.deepEqual(chats, [
    { id: 42, title: 'Saved Messages', kind: 'saved' },
    { id: -100500, title: 'Channel', kind: 'channel' },
  ]);
  await client.search(42, 0, 100, 'audio');
  await client.search(42, 0, 100, 'document');
  await client.message(42, 1);
  await client.file(1);
  await client.download(1, 0, 0, 32, false);
  await client.downloadedPrefix(1, 0);
  assert.deepEqual([...(await client.readPart(1, 0, 3))], [0, 1, 2]);
  await client.cancelDownload(1);
  await client.deleteFile(1);
  await client.optimizeStorage({ sizeBytes: 1, ttlSeconds: 1, count: 1, immunitySeconds: 1, fileTypes: ['audio'], excludeChatIds: [] });
  await client.storageSize();
  await client.logOut();
  await client.close();
  const methods = new Set(transport.sent.map(typeOf));
  for (const method of methods) assert.ok(READ_ONLY_METHODS.includes(method!), `${method} isn't read-only`);
  // And every allowed method is one the client actually uses.
  assert.deepEqual([...methods].sort(), [...READ_ONLY_METHODS].sort());
});

test('telegram read-only: a request outside the list never reaches TDLib', async () => {
  const transport = recorder();
  const client = new TdlTelegramClient(transport);
  // Reaching past the interface to the private sender: still refused before it's sent.
  const call = (client as unknown as { call(r: TdObject): Promise<TdObject> }).call.bind(client);
  await assert.rejects(call({ '@type': 'sendMessage', chat_id: 42 }), ForbiddenTdlibCall);
  await assert.rejects(call({ '@type': 'viewMessages', chat_id: 42, message_ids: [1] }), ForbiddenTdlibCall);
  assert.equal(transport.sent.length, 0);
});

/** Every Telegram source: the desktop app's, the shared modules, and the web player's (TDLib in the browser). */
function telegramSources(): string[] {
  const web = join(import.meta.dirname, '..', '..', '..', '..');
  const dirs = [import.meta.dirname, join(web, 'shared', 'src', 'telegram'), join(web, 'app', 'src', 'telegram')];
  const files: string[] = [];
  for (const dir of dirs) {
    for (const entry of readdirSync(dir, { recursive: true, withFileTypes: true })) {
      if (!entry.isFile() || !/\.tsx?$/.test(entry.name) || entry.name.includes('.test')) continue;
      files.push(join(entry.parentPath, entry.name));
    }
  }
  return files;
}

test('telegram read-only: the scan below reaches the shared modules and the web player', () => {
  const files = telegramSources().map((f) => f.replaceAll('\\', '/'));
  assert.ok(files.some((f) => f.endsWith('/shared/src/telegram/tdjson.ts')));
  assert.ok(files.some((f) => f.endsWith('/shared/src/telegram/client.ts')));
  assert.ok(files.some((f) => f.includes('/app/src/telegram/browser/')));
});

test('telegram read-only: no TDLib method outside the list is named anywhere in the Telegram code', () => {
  const named = new Set<string>();
  for (const file of telegramSources()) {
    const source = readFileSync(file, 'utf8');
    // request('method', …) and { '@type': 'method' } / { _: 'method' } with a lower-case (method) name.
    for (const m of source.matchAll(/request\('([a-zA-Z]+)'/g)) named.add(m[1]!);
    for (const m of source.matchAll(/(?:'@type'|\b_):\s*'([a-z][a-zA-Z]+)'/g)) named.add(m[1]!);
  }
  // Objects TDLib takes as values (not methods) are fine; the rest must be on the list.
  const values = new Set(['optionValueBoolean', 'chatListMain', 'chatListArchive', 'logStreamEmpty']);
  for (const method of named) {
    if (values.has(method)) continue;
    assert.ok(READ_ONLY_METHODS.includes(method) || EXECUTE_METHODS.includes(method), `${method} is named in the Telegram code`);
  }
});
