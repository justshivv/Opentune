import assert from 'node:assert/strict';
import { test } from 'node:test';
import { changes, decide, lastReleases, nextVersion } from './due.mjs';

const HOUR = 3600e3;
const NOW = Date.parse('2027-01-20T12:00:00Z');
const ago = (hours) => new Date(NOW - hours * HOUR).toISOString();
const release = (tag, hours, extra = {}) => ({ tag_name: tag, published_at: ago(hours), prerelease: tag.includes('-beta'), draft: false, ...extra });
const commit = (sha, parents, subject, body = '') => ({ sha, parents, subject, body });
/** n plain commits on one line, newest first. */
const line = (n, subject = 'Fix') => Array.from({ length: n }, (_, i) => commit(`c${n - i}`, [`c${n - i - 1}`], `${subject} ${n - i}`));

const due = (over) => decide({ event: 'push', now: NOW, releases: [release('v1.2.0', 30 * 24)], commits: line(1), head: 'c1', failedBefore: false, ...over });

test('a marked commit goes out, unless a beta did in the last day', () => {
  assert.equal(due({ commits: line(1, '[beta] Rooms') }).release, true);
  const releases = [release('v1.3.0-beta.1', 23), release('v1.2.0', 30 * 24)];
  assert.equal(due({ commits: line(1, '[beta] Rooms'), releases }).release, false);
  releases[0] = release('v1.3.0-beta.1', 24);
  assert.equal(due({ commits: line(1, '[beta] Rooms'), releases, event: 'schedule' }).release, true);
});

test('by hand it goes out whenever it is asked for', () => {
  const releases = [release('v1.3.0-beta.1', 1)];
  assert.equal(due({ event: 'workflow_dispatch', releases, commits: [] }).release, true);
});

test('without a mark it takes a week and ten changes', () => {
  const releases = [release('v1.3.0-beta.1', 7 * 24)];
  const at = (n, r = releases) => due({ commits: line(n), head: `c${n}`, releases: r }).release;
  assert.equal(at(9), false);
  assert.equal(at(10), true);
  assert.equal(at(10, [release('v1.3.0-beta.1', 7 * 24 - 1)]), false);
});

test('a full release starts the count again, without a pause of its own', () => {
  const releases = [release('v1.3.0', 1), release('v1.3.0-beta.1', 30 * 24)];
  assert.deepEqual(lastReleases(releases).since, ['v1.3.0', 'v1.3.0-beta.1']);
  assert.equal(due({ releases, commits: line(20) , head: 'c20' }).release, false);
  assert.equal(due({ releases, commits: line(1, '[beta] Fix') }).release, true);
});

test('releases that are no version count for nothing', () => {
  const releases = [release('ios', 1, { prerelease: true }), release('v1.3.0-beta.2', 50, { draft: true }), release('v1.2.0', 30 * 24)];
  assert.deepEqual(lastReleases(releases).since, ['v1.2.0']);
});

test('a build that already failed is left until something new arrives', () => {
  assert.equal(due({ commits: line(1, '[beta] Rooms'), failedBefore: true }).release, false);
  assert.equal(due({ commits: line(1, '[beta] Rooms'), failedBefore: true, event: 'workflow_dispatch' }).release, true);
});

test('a pull request is one change, and a merge that only syncs is none', () => {
  const commits = [
    commit('sync', ['mine', 'theirs'], "Merge branch 'dev' of github.com:x/y into dev"),
    commit('mine', ['pr'], 'Search: fix'),
    commit('theirs', ['base'], 'Web: fix'),
    commit('pr', ['base', 'b'], 'Merge pull request #7 from x/rooms', 'Rooms in the player'),
    commit('b', ['a'], '[beta] Rooms: more'),
    commit('a', ['base'], 'Rooms'),
  ];
  assert.deepEqual(changes(commits, 'sync').sort(), ['Rooms in the player', 'Search: fix', 'Web: fix']);
  // The mark counts from inside a pull request too.
  assert.equal(due({ commits, head: 'sync' }).release, true);
});

test('a merge without the title says what its last commit did', () => {
  const commits = [commit('m', ['base', 'b'], 'Merge pull request #7 from x/rooms'), commit('b', ['base'], 'Rooms: faster')];
  assert.deepEqual(changes(commits, 'm'), ['Rooms: faster']);
});

test('a marked pull request title counts, a body that only mentions the mark does not', () => {
  const merge = (body) => [commit('m', ['base', 'b'], 'Merge pull request #7 from x/rooms', body), commit('b', ['base'], 'Rooms')];
  assert.equal(due({ commits: merge('[beta] Rooms'), head: 'm' }).release, true);
  assert.equal(due({ commits: [commit('a', ['base'], 'Docs', 'Say what [beta] does')], head: 'a' }).release, false);
});

test('the version is the next one, numbered after the betas already tagged', () => {
  assert.equal(nextVersion('1.2.0', ['v1.2.0']), '1.3.0-beta.1');
  assert.equal(nextVersion('1.2.0', ['v1.2.0', 'v1.3.0-beta.1', 'v1.3.0-beta.10']), '1.3.0-beta.11');
  assert.equal(nextVersion('1.4.0', ['v1.3.0']), '1.4.0-beta.1');
  assert.equal(nextVersion('1.2.0', ['v1.3.0']), '1.4.0-beta.1');
  assert.equal(nextVersion('1.2.0', ['v1.2.0'], '2.0.0'), '2.0.0-beta.1');
  assert.throws(() => nextVersion('1.2.0', ['v1.2.0'], '1.2.0'), /older/);
});
