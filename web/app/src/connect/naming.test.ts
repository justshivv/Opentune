import { describe, expect, it } from 'vitest';
import { defaultName, deviceForm, savedName } from './deviceName';

describe('how the desktop app names itself', () => {
  const chromeOnWindows = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36';
  it('is NepTune Desktop in the app and the browser elsewhere', () => {
    expect(defaultName(chromeOnWindows, true)).toBe('NepTune Desktop on Windows');
    expect(defaultName(chromeOnWindows, false)).toBe('Chrome on Windows');
    expect(deviceForm(true)).toBe('desktop');
    expect(deviceForm(false)).toBe('web');
  });
  it('renames an app that called itself Chrome, but keeps a name the listener chose', () => {
    expect(savedName('Chrome on Windows', chromeOnWindows, true)).toBe('NepTune Desktop on Windows');
    expect(savedName('Study PC', chromeOnWindows, true)).toBe('Study PC');
    expect(savedName('Chrome on Windows', chromeOnWindows, false)).toBe('Chrome on Windows');
    expect(savedName(undefined, chromeOnWindows, true)).toBe('NepTune Desktop on Windows');
  });
});
