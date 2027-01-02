// @vitest-environment happy-dom
import { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { MemoryRouter } from 'react-router';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { usePlayer } from '@/state/player';
import { useKeyboardShortcuts } from './useKeyboardShortcuts';

(globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true;

const togglePlay = vi.fn();
const before = usePlayer.getState().togglePlay;
let root: Root;

function Page() {
  useKeyboardShortcuts();
  return (
    <>
      <button id="next">Next</button>
      <input id="seek" type="range" />
      <input id="switch" type="checkbox" />
      <input id="text" type="text" />
      <div role="dialog"><button id="in-dialog">Done</button></div>
      <div role="dialog" data-full-screen=""><button id="in-player">Next</button></div>
      <div role="menu"><button id="in-menu" role="menuitem">Play next</button></div>
    </>
  );
}

const get = (id: string) => document.getElementById(id)!;
const click = (id: string) => {
  get(id).dispatchEvent(new Event('pointerdown', { bubbles: true }));
  get(id).focus();
};
const press = (target: EventTarget, key: string, init: KeyboardEventInit = {}, type = 'keydown') => {
  const event = new KeyboardEvent(type, { key, bubbles: true, cancelable: true, ...init });
  target.dispatchEvent(event);
  return event;
};

beforeEach(() => {
  togglePlay.mockClear();
  usePlayer.setState({ togglePlay });
  const host = document.body.appendChild(document.createElement('div'));
  root = createRoot(host);
  act(() => root.render(<MemoryRouter><Page /></MemoryRouter>));
});

afterEach(() => {
  act(() => root.unmount());
  document.body.replaceChildren();
  usePlayer.setState({ togglePlay: before });
});

it.each(['next', 'seek', 'switch', 'in-player'])('Space plays or pauses after a click on %s, and does not press it', (id) => {
  click(id);
  expect(press(get(id), ' ').defaultPrevented).toBe(true);
  expect(press(get(id), ' ', {}, 'keyup').defaultPrevented).toBe(true);
  expect(togglePlay).toHaveBeenCalledTimes(1);
});

it('Space presses a button reached with Tab', () => {
  click('text');
  press(get('text'), 'Tab');
  get('next').focus();
  expect(press(get('next'), ' ').defaultPrevented).toBe(false);
  expect(press(get('next'), ' ', {}, 'keyup').defaultPrevented).toBe(false);
  expect(togglePlay).not.toHaveBeenCalled();
});

it.each(['text', 'in-dialog', 'in-menu'])('Space stays with %s, clicked or not', (id) => {
  click(id);
  expect(press(get(id), ' ').defaultPrevented).toBe(false);
  expect(togglePlay).not.toHaveBeenCalled();
});

it('holding Space down counts once', () => {
  press(document.body, ' ');
  press(document.body, ' ', { repeat: true });
  expect(togglePlay).toHaveBeenCalledTimes(1);
});
