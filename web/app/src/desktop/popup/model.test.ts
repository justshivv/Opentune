import { describe, expect, it } from 'vitest';
import { activeLine, clock, modeOf, nextMode, stepsTo, wordFill } from './model';

describe('tray mini player model', () => {
  it('cycles the mode button through repeat all, repeat one and shuffle', () => {
    expect(nextMode('off')).toBe('all');
    expect(nextMode('all')).toBe('one');
    expect(nextMode('one')).toBe('shuffle');
    expect(nextMode('shuffle')).toBe('all');
    expect(modeOf('one', true)).toBe('shuffle');
    expect(modeOf('one', false)).toBe('one');
    expect(stepsTo('one', 'all')).toBe(2);
    expect(stepsTo('all', 'one')).toBe(1);
    expect(stepsTo('off', 'off')).toBe(0);
  });

  it('finds the line being sung', () => {
    const lines = [0, 1000, 2500].map((timeMs) => ({ timeMs, text: String(timeMs), words: [] }));
    expect(activeLine(lines, -1)).toBe(-1);
    expect(activeLine(lines, 0)).toBe(0);
    expect(activeLine(lines, 2499)).toBe(1);
    expect(activeLine(lines, 9000)).toBe(2);
  });

  it('fills a word across its time', () => {
    expect(wordFill(100, 200, 400)).toBe(0);
    expect(wordFill(300, 200, 400)).toBe(0.5);
    expect(wordFill(500, 200, 400)).toBe(1);
  });

  it('writes times as the player does', () => {
    expect(clock(0)).toBe('0:00');
    expect(clock(187.9)).toBe('3:07');
    expect(clock(3723)).toBe('1:02:03');
  });
});
