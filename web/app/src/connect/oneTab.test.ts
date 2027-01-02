import { expect, it } from 'vitest';
import { oneTab } from './oneTab';

/** Web Locks for one name: first come first served, and [steal]. */
function locks(): LockManager {
  interface Ask { run: () => Promise<unknown>; lose: (e: Error) => void }
  let holder: Ask | null = null;
  const queue: Ask[] = [];
  const next = () => {
    if (holder || !queue.length) return;
    holder = queue.shift()!;
    void holder.run();
  };
  return {
    request(_name: string, options: LockOptions, callback: () => Promise<unknown>) {
      return new Promise((_, reject) => {
        const ask: Ask = { run: () => callback(), lose: reject };
        options.signal?.addEventListener('abort', () => {
          const at = queue.indexOf(ask);
          if (at >= 0) queue.splice(at, 1);
          reject(new Error('AbortError'));
        });
        if (options.steal) {
          holder?.lose(new Error('AbortError'));
          holder = ask;
          void ask.run();
        } else {
          queue.push(ask);
          next();
        }
      });
    },
  } as unknown as LockManager;
}
const settle = () => new Promise((r) => setTimeout(r, 0));

it('has one tab on Connect at a time, and hands it over when another takes it', async () => {
  const shared = locks();
  const log: string[] = [];
  const open = (name: string) => oneTab('x', () => log.push(`${name} on`), () => log.push(`${name} off`), shared);
  const a = open('a');
  const b = open('b');
  await settle();
  expect([a.held(), b.held(), log]).toEqual([true, false, ['a on']]);
  // Music starts in b.
  b.take();
  b.take();
  await settle();
  expect([a.held(), b.held(), log]).toEqual([false, true, ['a on', 'b on', 'a off']]);
  a.take();
  await settle();
  expect([a.held(), b.held()]).toEqual([true, false]);
  expect(log.slice(3)).toEqual(['a on', 'b off']);
});

it('without Web Locks every tab takes part', async () => {
  let on = 0;
  const tab = oneTab('x', () => on++, () => undefined, null as unknown as undefined);
  await settle();
  expect([tab.held(), on]).toEqual([true, 1]);
});
