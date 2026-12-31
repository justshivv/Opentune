import { expect, it } from 'vitest';
import { parseManifest } from './manifest';

const good = {
  tdlib: '1.8.70',
  commit: '23383aef218a3123f02b744bfa91bde21056a814',
  entry: 'tdweb.js',
  bytes: 9_000_000,
  files: [{ name: 'tdweb.js', bytes: 100, sha256: 'ab' }],
};

it('reads the manifest build-web.sh writes', () => {
  expect(parseManifest(good)).toEqual(good);
});

it('refuses anything that would load a script from elsewhere, or isn’t a manifest', () => {
  expect(parseManifest(null)).toBeNull();
  expect(parseManifest('tdweb.js')).toBeNull();
  expect(parseManifest({ ...good, entry: 'https://evil.example/x.js' })).toBeNull();
  expect(parseManifest({ ...good, entry: '../x.js' })).toBeNull();
  expect(parseManifest({ ...good, entry: 'tdweb.wasm' })).toBeNull();
  expect(parseManifest({ ...good, bytes: 'big' })).toBeNull();
  expect(parseManifest({ ...good, files: undefined })).toBeNull();
});
