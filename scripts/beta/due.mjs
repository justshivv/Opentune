// Whether a beta is due, which version it is and what it says (docs/beta.md).
//
//   node scripts/beta/due.mjs
//
// Run from the branch a beta would be built from, with the whole history and
// the tags. Reads EVENT, FAILED_BEFORE, VERSION and NOTES from the environment
// and the releases from RELEASES (the JSON of GitHub's releases API). Writes
// release, version and notes to GITHUB_OUTPUT.
import { execFileSync } from 'node:child_process';
import { appendFileSync, readFileSync, writeFileSync } from 'node:fs';
import { pathToFileURL } from 'node:url';

const STABLE = /^v(\d+)\.(\d+)\.(\d+)$/;
const BETA = /^v(\d+\.\d+\.\d+)-beta\.(\d+)$/;
const DAY = 24 * 3600e3;
const WEEK = 7 * DAY;
const ENOUGH = 10;
const MARK = /\[beta\]/i;
const PULL_REQUEST = /^Merge pull request #\d+/;
const REPORT = 'Found a bug? Tell us on Discord (https://discord.gg/aqGA9ekG2H) and attach the app\'s log.';

/** The newest beta and full release: their tags and when they came out. */
export function lastReleases(releases) {
  const newest = (pattern) => releases
    .filter((r) => !r.draft && pattern.test(r.tag_name))
    .sort((a, b) => Date.parse(b.published_at) - Date.parse(a.published_at))[0];
  const stable = newest(STABLE);
  const beta = newest(BETA);
  const both = [stable, beta].filter(Boolean).sort((a, b) => Date.parse(b.published_at) - Date.parse(a.published_at));
  return {
    since: both.map((r) => r.tag_name),
    at: both.length ? Date.parse(both[0].published_at) : 0,
    betaAt: beta ? Date.parse(beta.published_at) : 0,
  };
}

/**
 * The changes among [commits] (all those since the last release), from [head]:
 * a merged pull request is one, told by its title, and any other commit one
 * each. A merge that only brings a branch up to date is none itself.
 */
export function changes(commits, head) {
  const bySha = new Map(commits.map((c) => [c.sha, c]));
  const seen = new Set();
  const found = [];
  const queue = [head];
  while (queue.length) {
    const commit = bySha.get(queue.shift());
    if (!commit || seen.has(commit.sha)) continue;
    seen.add(commit.sha);
    if (commit.parents.length > 1 && PULL_REQUEST.test(commit.subject)) {
      // GitHub writes the title under the subject; a merge made by hand may not.
      found.push(commit.body.split('\n')[0].trim() || bySha.get(commit.parents[1])?.subject || commit.subject);
      queue.push(commit.parents[0]);
    } else {
      if (commit.parents.length === 1) found.push(commit.subject);
      queue.push(...commit.parents);
    }
  }
  return found;
}

export function decide({ event, now, releases, commits, head, failedBefore }) {
  if (event === 'workflow_dispatch') return { release: true, why: 'asked for by hand' };
  const last = lastReleases(releases);
  const no = (why) => ({ release: false, why });
  if (failedBefore) return no('this commit failed before; the next change tries again');
  if (now - last.betaAt < DAY) return no('a beta went out less than a day ago');
  // GitHub puts a pull request's title under the merge's subject. Other bodies may only mention the mark.
  const marked = (c) => MARK.test(c.subject) || (PULL_REQUEST.test(c.subject) && MARK.test(c.body.split('\n')[0]));
  if (commits.some(marked)) return { release: true, why: 'a commit asks for a beta' };
  const count = changes(commits, head).length;
  if (now - last.at >= WEEK && count >= ENOUGH) return { release: true, why: `a week and ${count} changes` };
  return no(`nothing asks for one yet (${count} changes)`);
}

/** <next version>-beta.<n>, n one more than the last tagged beta of that version. */
export function nextVersion(current, tags, wanted) {
  const numbers = (v) => v.split('.').map(Number);
  const after = (a, b) => {
    const [x, y] = [numbers(a), numbers(b)];
    for (let i = 0; i < 3; i++) if (x[i] !== y[i]) return x[i] > y[i];
    return false;
  };
  const released = tags.filter((t) => STABLE.test(t)).map((t) => t.slice(1));
  const latest = released.reduce((a, b) => (after(b, a) ? b : a), '0.0.0');
  let base = wanted || current;
  if (!/^\d+\.\d+\.\d+$/.test(base)) throw new Error(`Version must look like 1.3.0, not '${base}'.`);
  if (!after(base, latest)) {
    if (wanted) throw new Error(`${wanted} is not after ${latest}: its beta would count as older than the release.`);
    const [major, minor] = numbers(latest);
    base = `${major}.${minor + 1}.0`;
  }
  const last = Math.max(0, ...tags.map((t) => BETA.exec(t)).filter((m) => m && m[1] === base).map((m) => Number(m[2])));
  return `${base}-beta.${last + 1}`;
}

function main() {
  const git = (...args) => execFileSync('git', args, { encoding: 'utf8', maxBuffer: 64 * 1024 * 1024 });
  const releases = JSON.parse(readFileSync(process.env.RELEASES, 'utf8'));
  const tags = git('tag', '-l', 'v*').split('\n').filter(Boolean);
  const head = git('rev-parse', 'HEAD').trim();
  const since = lastReleases(releases).since.filter((t) => tags.includes(t));
  // Before the first release there is nothing to count from: the last hundred will do.
  const range = since.length ? ['HEAD', ...since.map((t) => `^${t}`)] : ['-n', '100', 'HEAD'];
  const commits = git('log', '--format=%H%x00%P%x00%s%x00%b%x01', ...range).split('\x01')
    .map((entry) => entry.replace(/^\n/, '').split('\x00'))
    .filter((fields) => fields.length === 4)
    .map(([sha, parents, subject, body]) => ({ sha, parents: parents.split(' ').filter(Boolean), subject, body }));

  const result = decide({
    event: process.env.EVENT, now: Date.now(), releases, commits, head,
    failedBefore: process.env.FAILED_BEFORE === 'true',
  });
  const out = [`release=${result.release}`, `sha=${head}`];
  console.log(`${result.release ? 'A beta is due' : 'No beta'}: ${result.why}.`);
  if (result.release) {
    const current = /versionName = "([^"]*)"/.exec(readFileSync('app/build.gradle.kts', 'utf8'))[1];
    const version = nextVersion(current.split('-')[0], tags, process.env.VERSION);
    const listed = changes(commits, head).map((s) => `- ${s.replace(MARK, '').trim()}`);
    const rest = listed.length > 30 ? [`- and ${listed.length - 30} more`] : [];
    const notes = [process.env.NOTES, [...listed.slice(0, 30), ...rest].join('\n'), REPORT].filter(Boolean).join('\n\n');
    writeFileSync('beta-notes.md', `${notes}\n`);
    out.push(`version=${version}`);
    console.log(`NepTune ${version}\n${notes}`);
  }
  if (process.env.GITHUB_OUTPUT) appendFileSync(process.env.GITHUB_OUTPUT, `${out.join('\n')}\n`);
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? '').href) main();
