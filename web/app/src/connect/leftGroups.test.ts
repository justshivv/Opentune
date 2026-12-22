// @vitest-environment happy-dom
import { beforeEach, describe, expect, it } from 'vitest';
import { carriedLeft, heedLeft, joinGroup, noteHeard, useConnect } from './connect';
import { ConnectGroup } from './group';

/** The glue that decides what a browser does with the groups it was told were left (see LeftGroupsTest on the phone). */
const tag = (n: number) => n.toString(16).padStart(32, '0');
const saved = () => useConnect.getState().saved;
/** A browser with no group and Connect off: joining only changes what it keeps, nothing goes to a relay. */
const reset = (part: Partial<ReturnType<typeof saved>> = {}) =>
  useConnect.setState({ saved: { ...saved(), secret: null, former: [], leftTags: [], heardLeft: [], movedFrom: null, enabled: false, accountSync: false, ...part } });

describe('groups told to be left', () => {
  beforeEach(() => reset());

  it('a flood of heard tags never pushes out one the account named', () => {
    reset({ leftTags: [tag(1)] });
    noteHeard(Array.from({ length: 20 }, (_, i) => tag(100 + i)));
    expect(saved().heardLeft).toHaveLength(8);
    // A presence says the newest, so the account's is last and always said.
    expect(heedLeft()).toContain(tag(1));
    expect(heedLeft().at(-1)).toBe(tag(1));
    // Named again by someone else, it isn't kept as heard too.
    noteHeard([tag(1)]);
    expect(saved().heardLeft).not.toContain(tag(1));
  });

  it('naming the group a browser goes to doesn\'t keep it out; only the account does', async () => {
    const g = await ConnectGroup.generate();
    reset({ heardLeft: [g.tag] });
    expect(await joinGroup(g.encoded)).toBe(true);
    expect(saved().secret).toBe(g.encoded);
    expect(saved().heardLeft).not.toContain(g.tag);
    // Named by the account, a group is refused.
    const h = await ConnectGroup.generate();
    reset({ leftTags: [h.tag] });
    expect(await joinGroup(h.encoded)).toBe(false);
    expect(saved().secret).toBeNull();
  });

  it('a chain of moves by someone holding the old secret never gets the new one', async () => {
    const [s0, x1, x2, s1] = await Promise.all([0, 1, 2, 3].map(() => ConnectGroup.generate()));
    reset({ secret: s0!.encoded });
    // Old, X1, X2: each a "follow me" from the group before.
    expect(await joinGroup(x1!.encoded, false, true, true)).toBe(true);
    expect(await joinGroup(x2!.encoded, false, true, true)).toBe(true);
    // Where it first followed others from, not the step before.
    expect(saved().movedFrom).toBe(s0!.tag);
    // A real invite back, which says the old group was left: nothing of the groups on the way is kept.
    expect(await joinGroup(s1!.encoded, true, true, false, [s0!.tag])).toBe(true);
    expect(saved().secret).toBe(s1!.encoded);
    expect(saved().former).toEqual([]);
    expect(saved().movedFrom).toBeNull();
  });

  it('after two moves, the group first followed out of keeps counting as left, so the old groups never get the next secret', async () => {
    const [f, g1, g2, g3] = await Promise.all([0, 1, 2, 3].map(() => ConnectGroup.generate()));
    reset({ secret: f!.encoded });
    // Followed out of F to G1, and there heard that F was left.
    expect(await joinGroup(g1!.encoded, false, true, true)).toBe(true);
    noteHeard([f!.tag]);
    // Moved on to G2: the heard tags stay behind, but F, where it first came from, is still named.
    expect(await joinGroup(g2!.encoded, false, true, true)).toBe(true);
    expect(saved().movedFrom).toBe(f!.tag);
    expect(saved().heardLeft).toEqual([f!.tag]);
    // A code that names nothing: G2 may be a holder of F's secret's own, so it isn't kept and told G3's secret.
    expect(await joinGroup(g3!.encoded)).toBe(true);
    expect(saved().secret).toBe(g3!.encoded);
    expect(saved().former).toEqual([]);
  });

  it('what was heard in the old group stays behind; only what the device letting this one in named comes along', async () => {
    const g = await ConnectGroup.generate();
    reset({ heardLeft: [tag(50), tag(51)] });
    expect(await joinGroup(g.encoded, true, true, false, [tag(7)])).toBe(true);
    expect(saved().heardLeft).toEqual([tag(7)]);
    // Nothing named: nothing comes along.
    const h = await ConnectGroup.generate();
    reset({ heardLeft: [tag(50)] });
    expect(await joinGroup(h.encoded)).toBe(true);
    expect(saved().heardLeft).toEqual([]);
    // Said twice, the group joined, or one the account named too: once, or not at all.
    expect(carriedLeft([tag(1), tag(1), g.tag, tag(2)], [tag(2)], g.tag)).toEqual([tag(1)]);
  });
});
