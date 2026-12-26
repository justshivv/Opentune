import assert from 'node:assert/strict';
import { test } from 'node:test';
import { placePopup, POPUP_GAP, POPUP_HEIGHT, POPUP_MARGIN, POPUP_WIDTH, taskbarEdge, type Rect } from './trayPopupLayout.ts';

const screen: Rect = { x: 0, y: 0, width: 1920, height: 1080 };
const W = POPUP_WIDTH + 2 * POPUP_MARGIN;
const H = POPUP_HEIGHT + 2 * POPUP_MARGIN;
/** Where the card itself (inside the window's margin) ends up. */
const card = (r: Rect): Rect => ({ x: r.x + POPUP_MARGIN, y: r.y + POPUP_MARGIN, width: POPUP_WIDTH, height: POPUP_HEIGHT });

test('a bottom taskbar puts the card above it, centred on the tray icon', () => {
  const work = { x: 0, y: 0, width: 1920, height: 1032 };
  assert.equal(taskbarEdge(screen, work), 'bottom');
  const r = placePopup(screen, work, { x: 1700, y: 1040, width: 24, height: 32 });
  assert.equal(r.width, W);
  assert.equal(r.height, H);
  assert.equal(card(r).y + POPUP_HEIGHT, 1032 - POPUP_GAP);
  assert.equal(card(r).x + POPUP_WIDTH / 2, 1712);
});

test('near the screen edge the card stays inside the work area', () => {
  const work = { x: 0, y: 0, width: 1920, height: 1032 };
  const r = placePopup(screen, work, { x: 1890, y: 1040, width: 24, height: 32 });
  assert.equal(card(r).x + POPUP_WIDTH, 1920 - POPUP_GAP);
});

test('a top taskbar puts it underneath', () => {
  const work = { x: 0, y: 48, width: 1920, height: 1032 };
  assert.equal(taskbarEdge(screen, work), 'top');
  const r = placePopup(screen, work, { x: 1700, y: 8, width: 24, height: 32 });
  assert.equal(card(r).y, 48 + POPUP_GAP);
});

test('a left taskbar puts it to the right of the bar, level with the icon', () => {
  const work = { x: 62, y: 0, width: 1858, height: 1080 };
  assert.equal(taskbarEdge(screen, work), 'left');
  const r = placePopup(screen, work, { x: 18, y: 1000, width: 24, height: 24 });
  assert.equal(card(r).x, 62 + POPUP_GAP);
  assert.equal(card(r).y + POPUP_HEIGHT, 1080 - POPUP_GAP);
});

test('a right taskbar puts it to the left of the bar', () => {
  const work = { x: 0, y: 0, width: 1858, height: 1080 };
  assert.equal(taskbarEdge(screen, work), 'right');
  const r = placePopup(screen, work, { x: 1880, y: 500, width: 24, height: 24 });
  assert.equal(card(r).x + POPUP_WIDTH, 1858 - POPUP_GAP);
  assert.equal(card(r).y + POPUP_HEIGHT / 2, 512);
});

test('a hidden taskbar, or no known tray icon, means the bottom-right corner', () => {
  assert.equal(taskbarEdge(screen, screen), 'bottom');
  const r = placePopup(screen, screen, null);
  assert.equal(card(r).x + POPUP_WIDTH, 1920 - POPUP_GAP);
  assert.equal(card(r).y + POPUP_HEIGHT, 1080 - POPUP_GAP);
});

test('a second screen to the left, at negative coordinates', () => {
  const left: Rect = { x: -1280, y: 0, width: 1280, height: 1024 };
  const work = { x: -1280, y: 0, width: 1280, height: 984 };
  const r = placePopup(left, work, { x: -100, y: 990, width: 24, height: 32 });
  assert.equal(card(r).x + POPUP_WIDTH, -POPUP_GAP);
  assert.equal(card(r).y + POPUP_HEIGHT, 984 - POPUP_GAP);
});
