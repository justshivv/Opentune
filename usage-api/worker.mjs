import { catalog, publishCatalog, readCatalogBody } from './addons.mjs';
import { authorized, locked, privateHeaders, authRoute } from './auth.mjs';
const UUID = /^[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}$/i;
const VERSION = /^\d+\.\d+\.\d+(?:-[a-zA-Z0-9.-]{1,32})?$/;
const DAY = 86400000;
// Older apps report today's plays so far, and each saved change costs a row written
// (daily_totals is recounted nightly, not by a trigger): D1's free plan allows 100,000 a day.
// ingest() writes today's row only when it first arrives (see there); this cutoff, a day that's
// still going saved at most once every SAVE_TODAY_EVERY_MS, is only a backstop under it. Days that
// are over always are saved. The last binds are the reporting zone's today and that cutoff.
export const SAVE_TODAY_EVERY_MS = 2 * 3600000;
export const activitySql = `INSERT INTO activity(installation,day,version,plays,received_at) VALUES(?,?,?,?,?)
 ON CONFLICT(installation,day,version) DO UPDATE SET plays=excluded.plays,received_at=excluded.received_at
 WHERE excluded.plays > activity.plays AND (excluded.day < ? OR activity.received_at <= ?)`;
const istActivitySql = activitySql.replaceAll('activity', 'activity_ist');
export function calendarDay(now, timeZone = 'UTC') {
  return new Intl.DateTimeFormat('en-CA', {timeZone,year:'numeric',month:'2-digit',day:'2-digit'}).format(now);
}
function reportZone(value = 'UTC') {
  if (!['UTC','Asia/Kolkata'].includes(value)) throw new Error('Unsupported reporting time zone');
  return value;
}
const activityTable = zone => reportZone(zone) === 'Asia/Kolkata' ? 'activity_ist' : 'activity';
export const downloadSql = 'INSERT OR IGNORE INTO downloads(browser,release,first_requested_at) VALUES(?,?,?)';
const currentVersionSql = `INSERT INTO installation_versions(installation,version,revision,received_at) VALUES(?,?,?,?)
 ON CONFLICT(installation) DO UPDATE SET version=excluded.version,revision=excluded.revision,received_at=excluded.received_at
 WHERE excluded.revision > installation_versions.revision`;
// Old clients report daily history only. Use their newest activity day, then
// numeric version order for same-day upgrades (0.4.13 must sort after 0.4.9).
// Explicit version revisions from newer clients also support downgrades and
// cannot be rolled back by delayed reports or retries.
// Only each legacy installation's newest day can rank first, so only that day's rows are read
// (found through the primary key), never the whole history.
export const currentVersionsSql = `WITH legacy AS MATERIALIZED (
 SELECT i.installation,MAX(COALESCE((SELECT MAX(day) FROM activity a WHERE a.installation=i.installation),''),
 COALESCE((SELECT MAX(day) FROM activity_ist a WHERE a.installation=i.installation),'')) AS day
 FROM installations i WHERE NOT EXISTS (SELECT 1 FROM installation_versions v WHERE v.installation=i.installation)
), parts AS (
 SELECT a.installation,a.day,a.version,substr(a.version,instr(a.version,'.')+1) AS tail FROM legacy l
 CROSS JOIN activity a ON a.installation=l.installation AND a.day=l.day
 UNION ALL SELECT a.installation,a.day,a.version,substr(a.version,instr(a.version,'.')+1) AS tail FROM legacy l
 CROSS JOIN activity_ist a ON a.installation=l.installation AND a.day=l.day
), ranked AS (
 SELECT installation,version,ROW_NUMBER() OVER (PARTITION BY installation ORDER BY day DESC,
 CAST(version AS INTEGER) DESC,CAST(tail AS INTEGER) DESC,
 CAST(substr(tail,instr(tail,'.')+1) AS INTEGER) DESC,
 CASE WHEN instr(version,'-')=0 THEN 1 ELSE 0 END DESC,version DESC) AS rank FROM parts
), current AS (
 SELECT version,0 AS inferred FROM installation_versions
 UNION ALL SELECT version,1 AS inferred FROM ranked WHERE rank=1
)
 SELECT version,COUNT(*) AS installations,SUM(inferred) AS inferred FROM current GROUP BY version
 ORDER BY installations DESC,version DESC`;

export function validateActivity(body, now = new Date()) {
  if (!UUID.test(body?.installationId) || !Array.isArray(body.days) || body.days.length < 1 || body.days.length > 64) throw new Error('Invalid installation or batch');
  if (body.currentVersion !== undefined || body.versionRevision !== undefined) {
    if (!VERSION.test(body.currentVersion || '') || !Number.isSafeInteger(body.versionRevision) || body.versionRevision < 1)
      throw new Error('Invalid current version');
  }
  const rows = body.days.map(row => {
    const zone = reportZone(row.timeZone);
    const today = calendarDay(now,zone), earliest = calendarDay(new Date(now.getTime()-30*DAY),zone);
    if (!/^\d{4}-\d{2}-\d{2}$/.test(row.day) || !Number.isFinite(Date.parse(row.day)) ||
        new Date(row.day).toISOString().slice(0,10) !== row.day || row.day > today || row.day < earliest ||
        !VERSION.test(row.version) || !Number.isInteger(row.plays) || row.plays < 0 || row.plays > 10000) throw new Error('Invalid daily aggregate');
    return [body.installationId.toLowerCase(), row.day, row.version, row.plays, now.toISOString(),
      today, new Date(now.getTime() - SAVE_TODAY_EVERY_MS).toISOString()];
  });
  return rows;
}

// Today's count is written once when it first arrives, so a new installation and an active day
// show at once, and again when the day is over. In between, a higher count is turned down
// (deferred: the route answers 429) rather than written: every app version keeps a day the
// server didn't take and sends it again later, so the day's full count arrives once it's over.
// 1.1.0 sends today's count every four hours, and each of those saves was a row written: about
// 19,000 of D1's 100,000 a day (2026-12). A count that hasn't grown is taken as it is (nothing
// to write), so the app stops sending it rather than trying again every few hours.
export async function ingest(db, body, now = new Date()) {
  const rows = validateActivity(body, now);
  const tables = body.days.map(d => d.timeZone === 'Asia/Kolkata' ? 'activity_ist' : 'activity');
  const today = rows.map((row, i) => row[1] === row[5] ? i : -1).filter(i => i >= 0);
  const stored = new Map();
  if (today.length) {
    const found = await db.batch(today.map(i => db.prepare(`SELECT plays FROM ${tables[i]} WHERE installation=? AND day=? AND version=?`)
      .bind(rows[i][0], rows[i][1], rows[i][2])));
    today.forEach((i, k) => { const row = found[k].results[0]; if (row) stored.set(i, row.plays); });
  }
  const deferred = rows.filter((row, i) => stored.has(i) && row[3] > stored.get(i)).length;
  const statements = rows.flatMap((row, i) => stored.has(i) ? [] : [db.prepare(tables[i] === 'activity_ist' ? istActivitySql : activitySql).bind(...row)]);
  if (body.currentVersion !== undefined) statements.push(db.prepare(currentVersionSql)
    .bind(body.installationId.toLowerCase(),body.currentVersion,body.versionRevision,now.toISOString()));
  if (statements.length) await db.batch(statements);
  return deferred ? { accepted: rows.length - deferred, deferred } : { accepted: rows.length };
}

// ---------------------------------------------------------------------------
// The owner's dashboard. Counted straight from the activity rows, opening it (/v1/summary and
// /v1/analytics for the last 30 days) read about a million rows, and D1's free plan allows 5
// million a day. So nothing on that path reads the activity history any more:
//  * Each night the cron counts each reporting zone into one saved row: how many installations
//    were last active, and first seen, on each day of the last KEEP_DAYS, and for the last
//    WINDOW_DAYS also each day's listeners, new installations' plays and versions. Any range that
//    runs up to the count reads no activity rows before it, however long it is; one that starts
//    before the window has no versions and no split of the plays (`long`).
//  * A range that ended earlier is counted directly only while it is small (DIRECT_ROWS), and only
//    so much of that in a day (DIRECT_ROWS_A_DAY). A longer one has its daily figures alone: on
//    2 January 2027 more rows than a night's count were read between 08:30 and 09:30 India time,
//    most likely by one long range, and D1 refused everything, the apps' reports included, for
//    the rest of the day.
//  * Reports since the count (today's, mostly) are read live: one row per installation and
//    version active since, plus that installation's first day and its last day active before.
//  * Days before the window can no longer change (apps send at most 30 days back); each one's
//    new/returning row is kept for good in daily_cohorts.
//  * Lifetime figures are counted nightly as well. The tables that only grow (versions seen,
//    downloads, updates) are then read past that count by rowid, so those stay exact; current
//    versions are as of the nightly count (currentVersionsAsOf).
//  * The Worker keeps whole responses for REPORT_TTL_MS (report_cache and memory), so opening the
//    dashboard again reads one row.
// Every copy kept is a write that D1 may refuse (the free plan's daily limit): the answer is still
// returned, and kept in this instance's memory. Before schema.sql has created the tables, the
// same figures are counted from the activity rows, and kept in memory.
export const REPORT_TTL_MS = 30 * 60_000;
export const WINDOW_DAYS = 31;
const KEPT = 'dash2:';   // changed whenever a kept copy changes shape, so a deploy never reads the old one
const addDays = (day, n) => new Date(Date.parse(day + 'T00:00:00Z') + n * DAY).toISOString().slice(0, 10);
const mondayOf = day => addDays(day, -((new Date(day + 'T00:00:00Z').getUTCDay() + 6) % 7));
const monthOf = day => day.slice(0, 7) + '-01';
const before = (counts, day) => Object.entries(counts).reduce((n, [d, v]) => d < day ? n + v : n, 0);
const onOrAfter = (counts, day) => Object.entries(counts).reduce((n, [d, v]) => d >= day ? n + v : n, 0);
const tally = (counts, key, n = 1) => { counts[key] = (counts[key] || 0) + n; };
const descending = (a, b) => a < b ? 1 : a > b ? -1 : 0;

const memo = new WeakMap();
const mapOf = (store, db) => store.get(db) || store.set(db, new Map()).get(db);
async function keptCopy(db, key) { return (await keptCopies(db, key)).copy; }
/** The copy kept under [key], and when counting it last failed (see [reuse]): one read for both. */
async function keptCopies(db, key) {
  try {
    const [{results}] = await db.batch([db.prepare('SELECT key,payload,computed_at FROM report_cache WHERE key IN (?1,?2)').bind(KEPT + key, KEPT + FAILED + key)]);
    const of = name => { const row = results.find(row => row.key === KEPT + name); return row ? {at: Number(row.computed_at), value: JSON.parse(row.payload)} : null; };
    return {copy: of(key), failed: of(FAILED + key)};
  } catch { return {copy: null, failed: null}; }   // no table yet
}
// A heavy count that failed isn't tried again by every visit: each try can read over a million rows
// of D1's 5 million a day before it fails, and past that limit D1 also refuses the apps' reports
// (30 December 2026). The nightly run tries again whatever happened before it.
export const RETRY_AFTER_MS = 6 * 60 * 60_000;
// Refused before anything was read, so asking again costs nothing and works once the day is over.
const overLimit = error => /daily row (read|write) limit/i.test(String(error?.message || error));
const FAILED = 'failed:';
/** One line for Workers Logs saying what failed and why. Only the error's own words: no request data. */
function logFailure(what, error) {
  console.error(JSON.stringify({ failed: what, error: String(error?.message || error).slice(0, 400) }));
}
async function keepCopy(db, key, value, at) {
  try {
    await db.prepare(`INSERT INTO report_cache(key,payload,computed_at) VALUES(?1,?2,?3)
      ON CONFLICT(key) DO UPDATE SET payload=excluded.payload,computed_at=excluded.computed_at`).bind(KEPT + key, JSON.stringify(value), at).run();
  } catch { /* refused, or no table yet: kept in memory by the caller */ }
}
function hold(db, key, entry, now) {
  const mem = mapOf(memo, db);
  if (mem.size > 100) mem.clear();
  mem.set(key, {...entry, held: now});
}
/**
 * The value kept under [key] while [fresh] says so: from this instance's memory (for at most
 * [memoryMs]), else from report_cache, else [compute]d and kept in both. Callers with the same [busy]
 * share one computation: it holds one request's unfinished work, and is never shared between
 * requests. Cloudflare drops a request's work when the request ends, so another one waiting for it
 * waited for ever, and so did every later visit to that instance (1 January 2027). With [shared]
 * false only memory is used. With [retryMs], a [compute] that failed
 * less than that ago (in any instance) fails again at once. With [stale], a failure is answered with
 * the last copy kept, however old, passed through it.
 */
export async function reuse(db, key, isFresh, compute, {now = Date.now(), shared = true, memoryMs = Infinity, retryMs = 0, stale = null, busy = new Map()} = {}) {
  const fresh = entry => entry.at <= now + 60_000 && isFresh(entry);   // never one dated ahead of the clock
  const hit = mapOf(memo, db).get(key);
  if (hit && fresh(hit) && now - hit.held < memoryMs) return hit.value;
  if (!busy.has(key)) busy.set(key, (async () => {
    const {copy, failed} = shared ? await keptCopies(db, key) : {copy: null, failed: null};
    let entry = copy && fresh(copy) ? copy : null;
    if (!entry) {
      try {
        const lately = [failed, mapOf(memo, db).get(FAILED + key)].find(f => f && now - f.at >= 0 && now - f.at < retryMs);
        if (lately) throw Object.assign(new Error(lately.value.error), { again: true });
        entry = {at: now, value: await compute()};
      } catch (error) {
        if (retryMs && !error.again) logFailure(key, error);
        if (retryMs && !error.again && !overLimit(error)) {
          const value = { error: String(error?.message || error).slice(0, 400) };
          hold(db, FAILED + key, {at: now, value}, now);
          if (shared) await keepCopy(db, FAILED + key, value, now);
        }
        if (stale && copy) return stale(copy.value);
        throw error;
      }
    }
    if (shared && entry !== copy) await keepCopy(db, key, entry.value, now);
    hold(db, key, entry, now);
    return entry.value;
  })().finally(() => busy.delete(key)));
  return busy.get(key);
}

// Installations seen for the first time in [?1, ?2], with their plays up to ?3, and how many of those were active, and their plays, on that first day itself.
const newSql = table => `SELECT i.first_day AS day,COUNT(DISTINCT i.installation) AS installs,COALESCE(SUM(a.plays),0) AS plays,
 COUNT(DISTINCT CASE WHEN a.day=i.first_day THEN i.installation END) AS firstDay,
 COALESCE(SUM(CASE WHEN a.day=i.first_day THEN a.plays END),0) AS firstDayPlays
 FROM installations i CROSS JOIN ${table} a ON a.installation=i.installation AND a.day BETWEEN i.first_day AND ?3
 WHERE i.first_day BETWEEN ?1 AND ?2 GROUP BY i.first_day`;   // CROSS JOIN: the new installations first, then each one's rows

// D1 runs one statement at a time and gives a database only so much work in ten seconds: past that
// it answers everything, the apps' reports included, with "D1 DB is overloaded" (seen in the log on
// 31 December 2026; the nightly count had failed that way since the 11th). So the window is counted
// in pieces of well under a second each, with pauses between them (see housekeeping).
// Nor is any COUNT(DISTINCT) kept over many days. Each installation is counted on its last active
// day instead: active since a day is every installation whose last day is that one or later.
/**
 * How many installations were last active on each day of [from, through] (kind 'last'), and how
 * many of those were first seen on each of its days before [start] (kind 'first').
 */
async function lastDays(db, table, from, through, start) {
  const [{results}] = await db.batch([db.prepare(`WITH latest AS MATERIALIZED (
    SELECT i.first_day AS first,(SELECT a.day FROM ${table} a WHERE a.installation=i.installation AND a.day BETWEEN ?1 AND ?2 ORDER BY a.day DESC LIMIT 1) AS day FROM installations i)
    SELECT 'last' AS kind,day,COUNT(*) AS n FROM latest WHERE day IS NOT NULL GROUP BY day
    UNION ALL SELECT 'first',first,COUNT(*) FROM latest WHERE day IS NOT NULL AND first>=?1 AND first<?3 GROUP BY first`).bind(from, through, start)]);
  return results;
}
// D1 allows 100 columns: the day, its installations, plays and listeners, and two per version.
const VERSION_COLUMNS = 48;
/**
 * Each day of [from, through]: its listeners, and per version its plays and the installations whose
 * last day on that version it is. One pass in the day index's order, so only one day's listeners
 * are held at a time.
 */
async function dayRows(db, table, from, through, until = through) {
  const [{results: seen}] = await db.batch([db.prepare('SELECT version FROM versions_seen WHERE last_day>=?1').bind(from)]);
  const last = `NOT EXISTS (SELECT 1 FROM ${table} b WHERE b.installation=a.installation AND b.day>a.day AND b.day<=?3 AND b.version=a.version)`;
  const listed = seen.length <= VERSION_COLUMNS;
  const columns = listed ? seen.map((_, i) => `,SUM(CASE WHEN a.version=?${i + 4} THEN a.plays END) AS p${i},COUNT(CASE WHEN a.version=?${i + 4} AND ${last} THEN 1 END) AS l${i}`) : [];
  const [{results: rows}] = await db.batch([db.prepare(`SELECT a.day,COUNT(DISTINCT a.installation) AS installs,SUM(a.plays) AS plays,COUNT(DISTINCT CASE WHEN a.plays>0 THEN a.installation END) AS listeners${columns.join('')}
    FROM ${table} a WHERE a.day BETWEEN ?1 AND ?2 AND ?3>='' GROUP BY a.day`).bind(from, through, until, ...(listed ? seen.map(v => v.version) : []))]);
  const listeners = Object.fromEntries(rows.map(row => [row.day, row.listeners]));
  const totals = rows.map(row => [row.day, row.installs, row.plays]);
  if (listed) return { listeners, totals, versions: seen.map(({version}, i) => ({ version, rows: rows.map(row => ({ day: row.day, plays: row[`p${i}`], last: row[`l${i}`] })) })) };
  // More versions than fit in columns: a sort by version instead.
  const [{results: sorted}] = await db.batch([db.prepare(`SELECT a.version,a.day,SUM(a.plays) AS plays,COUNT(CASE WHEN ${last} THEN 1 END) AS last
    FROM ${table} a WHERE a.day BETWEEN ?1 AND ?2 GROUP BY a.version,a.day`).bind(from, through, until)]);
  const versions = new Map();
  for (const row of sorted) versions.set(row.version, [...(versions.get(row.version) || []), row]);
  return { listeners, totals, versions: [...versions].map(([version, rows]) => ({ version, rows })) };
}

/**
 * The nightly count of [zone]'s last WINDOW_DAYS days, up to and including [through], as pieces
 * to run one by one. The day pieces also bring daily_totals up to date: the same rows are read.
 */
function windowPieces(db, zone, through) {
  const table = activityTable(zone), start = addDays(through, 1 - WINDOW_DAYS);
  const spans = n => { const out = []; for (let day = start; day <= through; day = addDays(day, n)) out.push([day, [addDays(day, n - 1), through].sort()[0]]); return out; };
  // The UTC table holds only what the oldest apps still send: a few hundred rows.
  const [days, firsts] = zone === 'UTC' ? [WINDOW_DAYS, WINDOW_DAYS] : [4, 8];
  return [
    // Over every day kept, not only the window: still one index lookup per installation.
    { name: 'all lasts', run: () => lastDays(db, table, oldestFor(through), through, start) },
    ...spans(days).map(([from, to]) => ({ name: 'days:' + from, run: async () => {
      const { totals, ...rows } = await dayRows(db, table, from, to, through);
      return { ...rows, written: await keepTotals(db, zone, totals) };
    } })),
    ...spans(firsts).map(([from, to]) => ({ name: 'firsts:' + from,
      run: async () => (await db.batch([db.prepare(newSql(table)).bind(from, to, through)]))[0].results })),
  ];
}
// The first day the nightly count looks back to: before any range the dashboard allows (366 days).
const oldestFor = through => addDays(through, 1 - KEEP_DAYS);
function fromPieces(zone, through, pieces) {
  const start = addDays(through, 1 - WINDOW_DAYS), days = [];
  for (let day = start; day <= through; day = addDays(day, 1)) days.push(day);
  const of = kind => Object.entries(pieces).filter(([name]) => name.startsWith(kind)).map(([, value]) => value);
  const ends = kind => Object.fromEntries(pieces['all lasts'].filter(row => row.kind === kind).map(row => [row.day, row.n]));
  const listeners = Object.assign({}, ...of('days:').map(p => p.listeners)), versions = {};
  // Per version, each day's plays and the installations whose last day on that version it is.
  for (const { version, rows } of of('days:').flatMap(p => p.versions))
    for (const row of rows) if (row.last || row.plays) (versions[version] ??= {})[row.day] = [row.last ?? 0, row.plays ?? 0];
  return { zone, oldest: oldestFor(through), start, through, lasts: ends('last'), olderFirsts: ends('first'), versions,
    listeners: Object.fromEntries(days.map(day => [day, listeners[day] ?? 0])),
    firsts: Object.fromEntries(of('firsts:').flat().map(row => [row.day, [row.installs, row.plays, row.firstDay, row.firstDayPlays]])) };
}
/** Every piece at once: for tests and small databases, never from a request. */
export async function countWindow(db, zone, through) {
  const pieces = {};
  for (const piece of windowPieces(db, zone, through)) pieces[piece.name] = await piece.run();
  return fromPieces(zone, through, pieces);
}
const nothing = { active: 0, new: 0, newPlays: 0, versions: [] };
/** From [from] up to the count. Before the window there are no versions and no plays of the new ones: null. */
function fromWindow(window, from) {
  let installs = onOrAfter(window.olderFirsts, from), plays = 0;
  for (const [day, [n, p]] of Object.entries(window.firsts)) if (day >= from) { installs += n; plays += p; }
  const active = onOrAfter(window.lasts, from);
  if (from < window.start) return { active, new: installs, newPlays: null, versions: null };
  const versions = Object.entries(window.versions).map(([version, days]) => {
    const since = Object.entries(days).filter(([day]) => day >= from).map(([, counts]) => counts);
    return { version, installations: since.reduce((n, [last]) => n + last, 0), plays: since.reduce((n, [, p]) => n + p, 0) };
  }).filter(v => v.installations > 0);
  return { active, new: installs, newPlays: plays, versions };
}
function windowDay(window, day, live) {
  const [, , n = 0, p = 0] = window.firsts[day] || [];
  return { day, newInstallations: n, returningInstallations: Math.max(0, live.active - n), newPlays: p,
    returningPlays: Math.max(0, live.plays - p), listeners: window.listeners[day] ?? 0 };
}
// Not 'window:', the name of the count kept before it covered every range: that one has another shape.
const WINDOW = 'window2:';
// The kept count for [zone], made last night, or null: a request never makes it (it is over a
// million rows, and D1 would refuse the apps' reports meanwhile). From midnight until the nightly
// run it is a day old, and the day between is read live with today.
async function windowCount(db, zone, now) {
  const today = calendarDay(new Date(now), zone), oldest = addDays(today, -2), key = WINDOW + zone;
  const fresh = entry => entry && entry.value.through >= oldest && entry.value.through < today;
  const hit = mapOf(memo, db).get(key);
  if (fresh(hit) && now - hit.held < 60 * 60_000) return hit.value;
  const copy = await keptCopy(db, key);
  if (!fresh(copy)) return fresh(hit) ? hit.value : null;   // counted here, but D1 refused to keep it
  hold(db, key, copy, now);
  return copy.value;
}

// The most activity rows a page may have counted for it, for one range and in one day (UTC, as D1's
// limit). Each is read about three times over: for the unique count, the new ones and the versions.
export const DIRECT_ROWS = 60_000, DIRECT_ROWS_A_DAY = 200_000;
/** Whether [rows] more may be counted today; if so they are noted as spent. */
async function spend({ db, now }, rows) {
  if (rows > DIRECT_ROWS) return false;
  const key = 'spent:' + calendarDay(new Date(now), 'UTC');
  const spent = Math.max(mapOf(memo, db).get(key)?.value ?? 0, (await keptCopy(db, key))?.value ?? 0) + rows;
  if (spent > DIRECT_ROWS_A_DAY) return false;
  hold(db, key, { at: now, value: spent }, now);
  await keepCopy(db, key, spent, now);
  return true;
}
/** Unique installations, new ones and their plays, and versions, over [from, through], counted directly: for a few rows only. */
async function countRange(db, zone, from, through) {
  const table = activityTable(zone);
  // Every version seen on or after [from] (versions_seen, a few rows) gets two columns, so the
  // unique count and the versions come from one pass over the rows instead of a pass and a sort.
  const [{results: seen}] = await db.batch([db.prepare('SELECT version FROM versions_seen WHERE last_day>=?1').bind(from)]);
  if (seen.length <= 40) {
    const columns = seen.map((_, i) => `COUNT(DISTINCT CASE WHEN version=?${i + 3} THEN installation END) AS i${i},COALESCE(SUM(CASE WHEN version=?${i + 3} THEN plays END),0) AS p${i}`);
    const [[unique], [added]] = (await db.batch([
      db.prepare(`SELECT ${['COUNT(DISTINCT installation) AS active', ...columns].join(',')} FROM ${table} WHERE day BETWEEN ?1 AND ?2`).bind(from, through, ...seen.map(v => v.version)),
      db.prepare(`SELECT COALESCE(SUM(installs),0) AS installs,COALESCE(SUM(plays),0) AS plays FROM (${newSql(table)})`).bind(from, through, through),
    ])).map(result => result.results);
    return { active: unique.active, new: added.installs, newPlays: added.plays,
      versions: seen.map(({version}, i) => ({ version, installations: unique[`i${i}`], plays: unique[`p${i}`] })).filter(v => v.installations > 0) };
  }
  const [[unique], versions, [added]] = (await db.batch([
    db.prepare(`SELECT COUNT(DISTINCT installation) AS active FROM ${table} WHERE day BETWEEN ?1 AND ?2`).bind(from, through),
    db.prepare(`SELECT version,COUNT(DISTINCT installation) AS installations,SUM(plays) AS plays FROM ${table} WHERE day BETWEEN ?1 AND ?2 GROUP BY version`).bind(from, through),
    db.prepare(`SELECT COALESCE(SUM(installs),0) AS installs,COALESCE(SUM(plays),0) AS plays FROM (${newSql(table)})`).bind(from, through, through),
  ])).map(result => result.results);
  return { active: unique.active, new: added.installs, newPlays: added.plays, versions };
}

/**
 * Activity from [r0] to [to], with each installation's first day and its last active day in
 * [lo, r0): what a count up to the day before r0 needs to cover a range [from, to], lo <= from <= r0.
 * One row per installation and version active since; nothing per installation is kept.
 */
async function countRecent(db, zone, r0, to, lo) {
  const table = activityTable(zone);
  const [{results}] = await db.batch([db.prepare(`SELECT a.installation,a.day,a.version,a.plays,
    (SELECT i.first_day FROM installations i WHERE i.installation=a.installation) AS first,
    (SELECT p.day FROM ${table} p WHERE p.installation=a.installation AND p.day>=?3 AND p.day<?1 ORDER BY p.day DESC LIMIT 1) AS prev,
    (SELECT p.day FROM ${table} p WHERE p.installation=a.installation AND p.version=a.version AND p.day>=?3 AND p.day<?1 ORDER BY p.day DESC LIMIT 1) AS prevVersion
    FROM ${table} a WHERE a.day BETWEEN ?1 AND ?2`).bind(r0, to, lo)]);
  // Keyed by day: '' is "not active in [lo, r0)".
  const out = { r0, to, lo, lastBefore: {}, firstSeen: {}, firstPlays: {}, versions: {}, days: {} };
  const installs = new Set(), pairs = new Set(), byDay = {};
  for (const row of results) {
    if (!installs.has(row.installation)) {
      installs.add(row.installation);
      tally(out.lastBefore, row.prev || '');
      if (!row.prev && row.first >= lo) tally(out.firstSeen, row.first);
    }
    if (row.first >= lo) tally(out.firstPlays, row.first, row.plays);
    const version = out.versions[row.version] ??= { plays: 0, lastBefore: {} };
    version.plays += row.plays;
    if (!pairs.has(row.installation + ' ' + row.version)) {
      pairs.add(row.installation + ' ' + row.version);
      tally(version.lastBefore, row.prevVersion || '');
    }
    const day = byDay[row.day] ??= new Map(), seen = day.get(row.installation) || { first: row.first, plays: 0 };
    seen.plays += row.plays; day.set(row.installation, seen);
  }
  for (const [day, seen] of Object.entries(byDay)) {
    const row = { day, newInstallations: 0, returningInstallations: 0, newPlays: 0, returningPlays: 0, listeners: 0 };
    for (const { first, plays } of seen.values()) {
      if (first == null) continue;   // as cohorts() did: counted with its first day only
      if (first === day) { row.newInstallations++; row.newPlays += plays; }
      else { row.returningInstallations++; row.returningPlays += plays; }
      if (plays > 0) row.listeners++;
    }
    out.days[day] = row;
  }
  return out;
}
function withRecent(base, recent, from) {
  if (!recent) return { ...base };
  const versions = new Map((base.versions ?? []).map(v => [v.version, { ...v }]));
  if (base.versions) for (const [version, v] of Object.entries(recent.versions)) {
    const row = versions.get(version) || { version, installations: 0, plays: 0 };
    row.installations += before(v.lastBefore, from); row.plays += v.plays;
    versions.set(version, row);
  }
  return { active: base.active + before(recent.lastBefore, from), new: base.new + onOrAfter(recent.firstSeen, from),
    newPlays: base.newPlays == null ? null : base.newPlays + onOrAfter(recent.firstPlays, from),
    versions: base.versions && [...versions.values()].filter(v => v.installations > 0) };
}

// A range starting this few days back is counted directly too, if it may be: reports for those days
// are still coming in since the nightly count, and show in the daily figures beside it.
const LATELY = 2;
/**
 * Unique installations, new ones and their plays, and versions in [zone] over [from, to]: the
 * nightly count and the days since read live, or, for a range that ended before it, a direct count
 * of its activity rows (as many as the [daily] figures say), kept until the next night. Null when
 * those are too many to count.
 */
async function rangeCount(c, from, to, daily = null) {
  const { db, zone, window, today, now } = c, yesterday = addDays(today, -1);
  const through = to < yesterday ? to : yesterday, past = to < window.through;
  let base = null;
  if (daily && from <= through && (past || from >= addDays(today, -LATELY))) {
    const final = through < addDays(today, -WINDOW_DAYS), rows = daily.reduce((n, row) => row.day <= through ? n + row.active : n, 0);
    try {
      base = await reuse(db, `range:${zone}:${from}:${through}`, entry => now - entry.at < (final ? 7 * DAY : 12 * 60 * 60_000), async () => {
        if (!await spend(c, rows)) throw Object.assign(new Error('too many rows'), { again: true, tooMany: true });
        return countRange(db, zone, from, through);
      }, { now, retryMs: RETRY_AFTER_MS, busy: c.busy });
    } catch (error) { if (!error.tooMany) throw error; }
  }
  if (past && !base) return null;
  const counted = base ? through : window.through, r0 = from > counted ? from : addDays(counted, 1), lo = window.oldest;
  base ??= from > counted ? nothing : fromWindow(window, from);
  // The live part is shared by every range and page that needs the same days (and, through
  // report_cache, by the summary and analytics requests of one dashboard load).
  const key = `recent:${zone}:${r0}:${to}:${lo}`, count = async () => ({ ...await countRecent(db, zone, r0, to, lo), at: now });
  if (r0 <= to && !c.recents.has(key))
    c.recents.set(key, c.shared ? reuse(db, key, entry => now - entry.at < REPORT_TTL_MS, count, { now, busy: c.busy }) : count());
  const recent = r0 <= to ? await c.recents.get(key) : null;
  return { ...withRecent(base, recent, from), recent };
}
async function dashboardContext(db, zone, now, shared, busy) {
  const at = now.getTime();
  return { db, zone, now: at, today: calendarDay(now, zone), shared, busy, recents: new Map(), window: await windowCount(db, zone, at) };
}

const cohortColumns = 'day,new_installations AS newInstallations,returning_installations AS returningInstallations,new_plays AS newPlays,returning_plays AS returningPlays,listeners';
async function keepCohorts(db, zone, rows) {
  if (!rows.length) return;
  try {
    // One statement for all of them: a Worker on the free plan gets 50 a run.
    await db.prepare(`INSERT OR IGNORE INTO daily_cohorts(zone,day,new_installations,returning_installations,new_plays,returning_plays,listeners)
      SELECT ?1,json_extract(value,'$[0]'),json_extract(value,'$[1]'),json_extract(value,'$[2]'),json_extract(value,'$[3]'),json_extract(value,'$[4]'),json_extract(value,'$[5]') FROM json_each(?2)`)
      .bind(zone, JSON.stringify(rows.map(r => [r.day, r.newInstallations, r.returningInstallations, r.newPlays, r.returningPlays, r.listeners]))).run();
  } catch { /* refused, or no table yet: counted again next time */ }
}
/** Each of [days]' new and returning installations and listeners, counted from its rows. Those before [final] can't change any more, and are kept for good. */
async function countCohorts(db, zone, days, final) {
  const table = activityTable(zone), list = JSON.stringify(days.map(row => row.day));
  const [heard, firsts] = (await db.batch([
    db.prepare(`SELECT day,COUNT(DISTINCT CASE WHEN plays>0 THEN installation END) AS listeners FROM ${table} WHERE day IN (SELECT value FROM json_each(?1)) GROUP BY day`).bind(list),
    db.prepare(`SELECT i.first_day AS day,COUNT(DISTINCT i.installation) AS installs,COALESCE(SUM(a.plays),0) AS plays FROM installations i
      CROSS JOIN ${table} a ON a.installation=i.installation AND a.day=i.first_day WHERE i.first_day IN (SELECT value FROM json_each(?1)) GROUP BY i.first_day`).bind(list),
  ])).map(result => result.results);
  const listeners = new Map(heard.map(row => [row.day, row.listeners])), added = new Map(firsts.map(row => [row.day, row]));
  const counted = days.map(live => {
    const n = added.get(live.day)?.installs ?? 0, p = added.get(live.day)?.plays ?? 0;
    return { day: live.day, newInstallations: n, returningInstallations: Math.max(0, live.active - n), newPlays: p,
      returningPlays: Math.max(0, live.plays - p), listeners: listeners.get(live.day) ?? 0 };
  });
  await keepCohorts(db, zone, counted.filter(row => row.day < final));
  return counted;
}
/** Nightly: the newest days before the window without a daily_cohorts row, as many as one direct count may read. */
async function olderDays(db, zone, through) {
  const [{results: missing}] = await db.batch([db.prepare(`SELECT day,installations AS active,plays FROM daily_totals t WHERE zone=?1 AND day>=?2 AND day<?3
    AND NOT EXISTS (SELECT 1 FROM daily_cohorts c WHERE c.zone=t.zone AND c.day=t.day) ORDER BY day DESC`).bind(zone, oldestFor(through), addDays(through, 1 - WINDOW_DAYS))]);
  let rows = 0;
  const some = missing.filter((row, i) => (rows += row.active) <= DIRECT_ROWS || !i);
  if (some.length) await countCohorts(db, zone, some, addDays(through, 1 - WINDOW_DAYS));
  return some.length;
}
/** Each day's new and returning installations and listeners, for the [daily] days with activity. */
async function cohortRows(c, daily, recent) {
  const { db, zone, window } = c;
  if (!daily.length) return [];
  const rows = new Map(), missing = [];
  let kept = [];
  const oldest = daily[0].day;
  if (oldest < window.start) {
    try {
      [{results: kept}] = await db.batch([db.prepare(`SELECT ${cohortColumns} FROM daily_cohorts WHERE zone=?1 AND day BETWEEN ?2 AND ?3`)
        .bind(zone, oldest, addDays(window.start, -1))]);
    } catch { /* no table yet */ }
  }
  const stored = new Map(kept.map(row => [row.day, row]));
  for (const live of daily) {
    const { day } = live;
    if (recent && day >= recent.r0) rows.set(day, recent.days[day]);
    else if (day >= window.start && day <= window.through) rows.set(day, windowDay(window, day, live));
    else if (stored.has(day)) rows.set(day, { ...stored.get(day) });
    else missing.push(live);
  }
  // Days not counted yet are few, or left out until a night has counted them (see olderDays).
  if (missing.length && await spend(c, missing.reduce((n, live) => n + live.active, 0)))
    for (const row of await countCohorts(db, zone, missing, addDays(c.today, -WINDOW_DAYS))) rows.set(row.day, row);
  return daily.map(live => rows.get(live.day)).filter(Boolean);
}

// Each day's active installations and plays per zone (daily_totals, see schema.sql). No trigger keeps
// it: that cost a row written on every report. The cron recounts each zone's last RECOUNT_DAYS days
// and today, and the dashboard reads the days since that recount may have missed (yesterday, as a
// report for it can still come in after the count, and today) straight from the activity rows.
// A late report for an older day (apps send up to 30 days back) shows once the next nightly
// recount has run; until then that day's row in daily_totals is short of it. Reports for a day
// are accepted until it is 30 days old, so the recount on the night it is 31 days old sees it final;
// two more nights of recounts cover a night whose recount failed (about 2,700 rows read a day each,
// nothing written unless something changed).
export const RECOUNT_DAYS = 33;
/**
 * Recounts each zone's days from today-RECOUNT_DAYS to today: one grouped pass over the day index,
 * writing only the days whose figures changed. Counted as the triggers did: an installation that
 * reported a day under two versions (an update mid-day) is one installation, with both rows' plays.
 */
export async function recountDailyTotals(db, now = new Date()) {
  let written = 0;
  for (const zone of ['Asia/Kolkata', 'UTC']) {
    const today = calendarDay(now, zone);
    written += await recountDays(db, zone, addDays(today, -RECOUNT_DAYS), today);
  }
  return written;
}
async function recountDays(db, zone, from, to) {
  const done = await db.prepare(`INSERT INTO daily_totals(zone,day,installations,plays)
    SELECT ?1,day,COUNT(DISTINCT installation),SUM(plays) FROM ${activityTable(zone)} WHERE day BETWEEN ?2 AND ?3 GROUP BY day
    ON CONFLICT(zone,day) DO UPDATE SET installations=excluded.installations,plays=excluded.plays
    WHERE daily_totals.installations<>excluded.installations OR daily_totals.plays<>excluded.plays`).bind(zone, from, to).run();
  return done?.meta?.changes ?? done?.changes ?? 0;
}
/** [totals] ([day, installations, plays] each) into daily_totals, writing only the days that changed. */
async function keepTotals(db, zone, totals) {
  if (!totals.length) return 0;
  try {
    const done = await db.prepare(`INSERT INTO daily_totals(zone,day,installations,plays)
      SELECT ?1,json_extract(value,'$[0]'),json_extract(value,'$[1]'),json_extract(value,'$[2]') FROM json_each(?2) WHERE true
      ON CONFLICT(zone,day) DO UPDATE SET installations=excluded.installations,plays=excluded.plays
      WHERE daily_totals.installations<>excluded.installations OR daily_totals.plays<>excluded.plays`).bind(zone, JSON.stringify(totals)).run();
    return done?.meta?.changes ?? done?.changes ?? 0;
  } catch (error) { logFailure('nightly day totals', error); return 0; }
}
// The live days of [zone] (yesterday on, so also a day ahead of this clock), as daily_totals rows.
const liveSql = table => `SELECT day,COUNT(DISTINCT installation) AS active,SUM(plays) AS plays FROM ${table} WHERE day>=?1 GROUP BY day ORDER BY day`;
function liveDays(db, zone, now, shared, busy) {
  const from = addDays(calendarDay(new Date(now), zone), -1);
  const count = async () => ({ from, rows: (await db.batch([db.prepare(liveSql(activityTable(zone))).bind(from)]))[0].results });
  // Kept in this instance's memory for a dashboard load's other request; never
  // written to report_cache, which would cost a row written for a few thousand rows read.
  return shared ? reuse(db, `days:${zone}:${from}`, entry => now - entry.at < REPORT_TTL_MS, count, { now, shared: false, busy }) : count();
}
/** daily_totals [rows] before the live days, then the live days in [from, to]. */
const withLiveDays = (rows, live, from, to) =>
  [...rows.filter(row => row.day < live.from), ...live.rows.filter(row => row.day >= from && row.day <= to)];

// Lifetime figures, counted nightly. Rows only ever get added to version_installs, downloads and
// version_transitions, so each count goes on from the last one by rowid (from scratch once a week).
function growth(db, ids) {
  return [
    db.prepare('SELECT version,COUNT(*) AS n,MAX(rowid) AS id FROM version_installs NOT INDEXED WHERE rowid>?1 GROUP BY version').bind(ids.installs),
    db.prepare('SELECT release,COUNT(*) AS n,MAX(first_requested_at) AS last,MAX(rowid) AS id FROM downloads NOT INDEXED WHERE rowid>?1 GROUP BY release').bind(ids.downloads),
    db.prepare('SELECT COUNT(DISTINCT browser) AS n FROM downloads d NOT INDEXED WHERE rowid>?1 AND (?1=0 OR NOT EXISTS (SELECT 1 FROM downloads o WHERE o.browser=d.browser AND o.rowid<=?1))').bind(ids.downloads),
    db.prepare('SELECT to_version AS version,COUNT(*) AS n,MAX(rowid) AS id FROM version_transitions NOT INDEXED WHERE rowid>?1 GROUP BY to_version').bind(ids.moves),
  ];
}
function grown(life, [installs, releases, [browsers], moves]) {
  const ids = { ...life.ids }, versions = { ...life.versions }, downloads = {}, updates = { ...life.updates };
  for (const [release, d] of Object.entries(life.downloads)) downloads[release] = { ...d };
  for (const r of installs) { tally(versions, r.version, r.n); ids.installs = Math.max(ids.installs, r.id); }
  for (const r of releases) {
    const d = downloads[r.release] ??= { browsers: 0, last: '' };
    d.browsers += r.n; if (r.last > d.last) d.last = r.last;
    ids.downloads = Math.max(ids.downloads, r.id);
  }
  for (const r of moves) { tally(updates, r.version, r.n); ids.moves = Math.max(ids.moves, r.id); }
  return { ...life, ids, versions, downloads, browsers: life.browsers + (browsers?.n ?? 0), updates };
}
export async function countLifetime(db, now = Date.now(), previous = null) {
  const fresh = !previous || now - previous.full >= 7 * DAY;
  const last = fresh ? { full: now, ids: { installs: 0, downloads: 0, moves: 0 }, versions: {}, downloads: {}, browsers: 0, updates: {}, cutoff: '', plays: 0 } : previous;
  // Days older than the recount window can't change any more: their plays are added up once. Each
  // was last recounted the night it was RECOUNT_DAYS old, with every report it can get.
  const cutoff = calendarDay(new Date(now - (RECOUNT_DAYS + 1) * DAY), 'UTC');
  const [current, ...rest] = (await db.batch([
    db.prepare(currentVersionsSql),
    ...growth(db, last.ids),
    db.prepare("SELECT COALESCE(SUM(plays),0) AS plays FROM daily_totals WHERE zone IN ('UTC','Asia/Kolkata') AND day>=?1 AND day<?2").bind(last.cutoff, cutoff),
  ])).map(result => result.results);
  const plays = rest.pop()[0].plays;
  return { ...grown(last, rest), currentVersions: current, cutoff, plays: last.plays + plays, at: now };
}
// Any kept copy will do, however old: what has been added since is read past it, and the page dates
// its current versions. Only before the very first one does a request count.
function lifetime(db, now, busy) {
  return reuse(db, 'lifetime', () => true, () => countLifetime(db, now), { now, memoryMs: 60 * 60_000, retryMs: RETRY_AFTER_MS, busy });
}

export async function summary(db, now = new Date(), timeZone = 'UTC', { shared = false, busy = new Map() } = {}) {
  const zone = reportZone(timeZone), at = now.getTime();
  const day = calendarDay(now, zone), from = addDays(day, -29);
  const [life, c, ist, utc] = await Promise.all([lifetime(db, at, busy), dashboardContext(db, zone, now, shared, busy),
    liveDays(db, 'Asia/Kolkata', at, shared, busy), liveDays(db, 'UTC', at, shared, busy)]);
  const live = zone === 'UTC' ? utc : ist;
  const [[{installs}], [{plays}], [{since}], counted, seen, ...added] = (await db.batch([
    // Lifetime installations come from the count a trigger keeps; lifetime plays are the nightly
    // sum of the days that can't change any more, the last few days' rows of daily_totals up to
    // each zone's live days, and those days themselves (added below).
    db.prepare('SELECT installations AS installs FROM totals WHERE id=1'),
    db.prepare(`SELECT (SELECT COALESCE(SUM(plays),0) FROM daily_totals WHERE zone='UTC' AND day>=?1 AND day<?2)
      + (SELECT COALESCE(SUM(plays),0) FROM daily_totals WHERE zone='Asia/Kolkata' AND day>=?1 AND day<?3) AS plays`).bind(life.cutoff, utc.from, ist.from),
    // The first day of each table, through its day index (one row each): a day not recounted yet counts too.
    db.prepare(`SELECT MIN(day) AS since FROM (SELECT MIN(day) AS day FROM daily_totals WHERE zone='UTC' UNION ALL SELECT MIN(day) FROM daily_totals WHERE zone='Asia/Kolkata'
      UNION ALL SELECT MIN(day) FROM activity UNION ALL SELECT MIN(day) FROM activity_ist)`),
    // A day's figures are one row of daily_totals (see schema.sql), not every report that day.
    db.prepare('SELECT day,installations AS active,plays FROM daily_totals WHERE zone=?1 AND day>=?2 AND day<=?3 AND day<?4 ORDER BY day').bind(zone, from, day, live.from),
    db.prepare('SELECT version FROM versions_seen ORDER BY last_day DESC'),
    ...growth(db, life.ids),
  ])).map(result => result.results);
  const sofar = grown(life, added);
  const daily = withLiveDays(counted, live, from, day);
  const livePlays = [...ist.rows, ...utc.rows].reduce((n, row) => n + row.plays, 0);
  const today = daily.at(-1)?.day === day ? daily.at(-1) : { active: 0, plays: 0 };
  // Without the nightly count, this week and month as the public page has them, and no new/returning split.
  const limited = !c.window, shown = limited ? await sharedCounts(db, 'Asia/Kolkata', at).catch(() => null) : null;
  const weekly = limited ? { active: shown?.weekly ?? null } : await rangeCount(c, mondayOf(day), day);
  const monthly = limited ? { active: shown?.monthly ?? null } : await rangeCount(c, monthOf(day), day);
  const recent = [weekly.recent, monthly.recent].filter(Boolean).sort((a, b) => a.r0 < b.r0 ? -1 : 1)[0];
  return { asOf: new Date(recent?.at ?? at).toISOString(), timeZone,
    totals: { installs, plays: life.plays + plays + livePlays, since }, today: { active: today.active, plays: today.plays },
    week: weekly.active, month: monthly.active,
    daily, ...(limited ? { limited } : { cohorts: await cohortRows(c, daily, recent) }),
    versions: seen.map(({version}) => ({ version, installations: sofar.versions[version] || 0 })),
    downloads: Object.entries(sofar.downloads).sort((a, b) => descending(a[1].last, b[1].last)).map(([release, d]) => ({ release, browsers: d.browsers })),
    downloadBrowsers: sofar.browsers,
    // Each installation under its latest version, as of the nightly count.
    currentVersions: life.currentVersions, currentVersionsAsOf: new Date(life.at).toISOString(),
    // Version moves (updates, and the occasional downgrade): counted, not mistaken for new installs.
    updates: { total: Object.values(sofar.updates).reduce((n, v) => n + v, 0),
      byVersion: Object.entries(sofar.updates).map(([version, updates]) => ({ version, updates }))
        .sort((a, b) => b.updates - a.updates || descending(a.version, b.version)) } };
}

// Inclusive calendar dates in the requested reporting zone; bounded to keep dashboard queries predictable.
export function validateRange(params, now = new Date(), timeZone = 'UTC') {
  reportZone(timeZone);
  const from = params.get('from'), to = params.get('to');
  const valid = value => /^\d{4}-\d{2}-\d{2}$/.test(value || '') &&
    Number.isFinite(Date.parse(value)) && new Date(value).toISOString().slice(0,10) === value;
  if (!valid(from) || !valid(to) || from > to || to > calendarDay(now,timeZone) ||
      (Date.parse(to) - Date.parse(from)) / DAY >= 366) {
    throw new Error('Choose valid reporting dates, up to 366 days, ending today or earlier');
  }
  return { from, to };
}

export async function analytics(db, range, now = new Date(), timeZone = 'UTC', { shared = false, busy = new Map() } = {}) {
  const { from, to } = range, zone = reportZone(timeZone);
  const liveFrom = addDays(calendarDay(now, zone), -1);
  const [c, live] = await Promise.all([dashboardContext(db, zone, now, shared, busy),
    to >= liveFrom ? liveDays(db, zone, now.getTime(), shared, busy) : { from: liveFrom, rows: [] }]);
  const [stored, [{since}]] = (await db.batch([
    // daily_totals up to the live days (yesterday and today), which are read from the activity rows.
    db.prepare('SELECT day,installations AS active,plays FROM daily_totals WHERE zone=?1 AND day BETWEEN ?2 AND ?3 AND day<?4 ORDER BY day').bind(zone, from, to, live.from),
    db.prepare(`SELECT MIN(day) AS since FROM (SELECT MIN(day) AS day FROM daily_totals WHERE zone=?1 UNION ALL SELECT MIN(day) FROM ${activityTable(zone)})`).bind(zone),
  ])).map(result => result.results);
  const daily = withLiveDays(stored, live, from, to);
  const plays = daily.reduce((n, row) => n + row.plays, 0);
  // The daily figures stand on their own: without the nightly count, or when this range's count
  // fails, they are shown and the period's unique, new and returning counts are left out.
  const limited = { asOf: new Date(c.now).toISOString(), range, timeZone, limited: true, daily, coverageSince: since,
    totals: { active: from === to ? daily[0]?.active ?? 0 : null, plays } };
  if (!c.window) return limited;
  let counted;
  try { counted = await rangeCount(c, from, to, daily); } catch (error) { logFailure('range', error); return limited; }
  // A long range that ended in the past: its days, without counts over the whole of it.
  if (!counted) { const { limited: _, ...days } = limited; return { ...days, long: 'past', cohorts: await cohortRows(c, daily, null) }; }
  return { asOf: new Date(counted.recent?.at ?? c.now).toISOString(), range, timeZone, ...(counted.versions ? {} : { long: true }), totals: { active: counted.active, plays },
    // The period as a whole, split by when each installation was first seen: new ones were first
    // seen within [from, to], returning ones before it. Together they make the period's unique
    // active installations, each counted once.
    split: { newInstallations: counted.new, returningInstallations: counted.active - counted.new,
      ...(counted.newPlays == null ? {} : { newPlays: counted.newPlays, returningPlays: plays - counted.newPlays }) },
    daily, cohorts: await cohortRows(c, daily, counted.recent),
    ...(counted.versions ? { versions: counted.versions.sort((a, b) => b.installations - a.installations || descending(a.version, b.version)) } : {}),
    coverageSince: since };
}

// Aggregate-only, no version breakdown or per-day series: safe to serve without
// a sign-in, for the README badge and a public "active this month" count.
// Counted across both tables: current apps report their days in India time
// (activity_ist), older ones in UTC (activity), and an installation is
// active if either has it. The windows follow [timeZone]'s calendar, the
// app's own by default; an old client's UTC day is at most 5.5 hours off it.
// Each figure reads only the rows it counts: the lifetime total is one row, and the week and
// month are the installations listed under them (kept by triggers as reports arrive).
export async function publicCounts(db, now = new Date(), timeZone = 'Asia/Kolkata') {
  reportZone(timeZone);
  const day = calendarDay(now, timeZone), yesterday = calendarDay(new Date(now.getTime() - DAY), timeZone);
  const week = new Date(day + 'T00:00:00Z');
  week.setUTCDate(week.getUTCDate() - ((week.getUTCDay() + 6) % 7));
  const activeOn = 'SELECT COUNT(*) AS n FROM (SELECT installation FROM activity WHERE day=? UNION SELECT installation FROM activity_ist WHERE day=?)';
  const results = await db.batch([
    db.prepare('SELECT installations AS n FROM totals WHERE id=1').bind(),
    db.prepare(activeOn).bind(day, day),
    db.prepare(activeOn).bind(yesterday, yesterday),
    db.prepare('SELECT COUNT(*) AS n FROM active_weeks WHERE week=?').bind(week.toISOString().slice(0, 10)),
    db.prepare('SELECT COUNT(*) AS n FROM active_months WHERE month=?').bind(day.slice(0, 7)),
  ]);
  return { asOf: now.toISOString(), timeZone,
    installations: results[0].results[0].n, daily: results[1].results[0].n, yesterday: results[2].results[0].n,
    weekly: results[3].results[0].n, monthly: results[4].results[0].n };
}

// 1234 -> "1.2k", 1200000 -> "1.2M": short enough for a badge.
export function shortCount(value) {
  const n = Number(value) || 0;
  if (n < 1000) return String(n);
  if (n < 1e6) return (n / 1e3).toFixed(n < 1e4 ? 1 : 0).replace(/\.0$/, '') + 'k';
  return (n / 1e6).toFixed(1).replace(/\.0$/, '') + 'M';
}

// A Shields.io "endpoint" badge: https://shields.io/badges/endpoint-badge
export function badge(counts, params = new URLSearchParams()) {
  const metric = params.get('metric');
  const value = metric === 'installations' ? counts.installations
    : metric === 'daily' ? counts.daily
    // The whole of yesterday: a day's count is complete once it's over.
    : metric === 'yesterday' ? counts.yesterday
    : metric === 'weekly' ? counts.weekly
    : counts.monthly;
  const label = params.get('label') || (metric === 'installations' ? 'installs' : 'active');
  return { schemaVersion: 1, label, message: shortCount(value), color: '1db954', cacheSeconds: 3600 };
}

// Kept in this isolate's memory (one copy per Cloudflare location, gone when it
// restarts), keyed by the database binding. Public reads within [ttl] are
// answered without touching D1: the README badge alone was asking for full
// table counts every few minutes.
const remembered = new WeakMap();
export async function rememberFor(db, key, ttl, read, now = Date.now()) {
  if (!remembered.has(db)) remembered.set(db, new Map());
  const memo = remembered.get(db), hit = memo.get(key);
  if (hit && now - hit.at < ttl) return hit.value;
  const value = await read();
  memo.set(key, {at: now, value});
  return value;
}
export function forget(db, key) { remembered.get(db)?.delete(key); }

// The memory above is per instance, and Cloudflare starts new ones all the time, so on
// its own it let nearly every badge request count again. This copy lives in D1 and is
// shared by every instance: a request reads one row, and once a day one instance claims the
// refresh and counts again while the rest serve the copy. The day turns at 06:00 in [zone],
// not midnight, so the apps have sent in the evening's listening before yesterday is counted.
export const REFRESH_AFTER_MS = 6 * 60 * 60_000;
export const countDay = (at, zone) => calendarDay(new Date(at - REFRESH_AFTER_MS), zone);
// How long an instance keeps the copy in memory before reading the row again (one row).
export const PUBLIC_MEMORY_MS = 60 * 60_000;
const changed = result => (result?.meta?.changes ?? result?.changes ?? 0) > 0;
export async function sharedCounts(db, zone, now = Date.now()) {
  const [{results: [row]}] = await db.batch([db.prepare('SELECT payload, computed_at FROM public_snapshot WHERE zone=?').bind(zone)]);
  const saved = row?.payload ? JSON.parse(row.payload) : null;
  // A copy saved before yesterday's count existed is counted again.
  if (saved && 'yesterday' in saved && countDay(row.computed_at, zone) === countDay(now, zone)) return saved;
  // Claiming the recount is a write. When D1 refuses writes (the free plan's daily limit), the
  // last copy is still right to within a day: serve it rather than fail every badge until the reset.
  let claim;
  try {
    claim = row
      ? await db.prepare('UPDATE public_snapshot SET computed_at=? WHERE zone=? AND computed_at=?').bind(now, zone, row.computed_at).run()
      : await db.prepare("INSERT OR IGNORE INTO public_snapshot(zone,payload,computed_at) VALUES(?,'',?)").bind(zone, now).run();
  } catch (e) {
    if (saved) return saved;
    throw e;
  }
  if (!changed(claim) && saved) return saved;
  const counts = await publicCounts(db, new Date(now), zone);
  // Counted but not kept: still the right answer for this request.
  try { await db.prepare('UPDATE public_snapshot SET payload=?, computed_at=? WHERE zone=?').bind(JSON.stringify(counts), now, zone).run(); }
  catch { /* kept in this instance's memory by the caller, and counted again later */ }
  return counts;
}

// Each installation's day-by-day rows are kept for [KEEP_DAYS] (past the dashboard's longest range
// of 366 days); the lifetime figures and daily_totals keep everything. Run nightly by the cron in
// wrangler.jsonc, a few thousand rows at a time so a first clean-up of a long history spreads over
// some nights instead of spending a day's writes at once. Then the public counts, the last month
// of daily_totals and the dashboard's counts are worked out for the new day, so no visitor's
// request has to. Each step runs even if one before it failed (a clean-up is a write D1 may refuse).
export const KEEP_DAYS = 400;
const PRUNE_ROWS = 5000, PRUNE_ROUNDS = 2;
async function prune(db, cutoff) {
  let removed = 0;
  for (const table of ['activity', 'activity_ist']) {
    // One row through the day index. The clean-up itself reads the whole table (588,000 rows on
    // 30 December 2026), and until the history is KEEP_DAYS long there is nothing to remove.
    const [{results: old}] = await db.batch([db.prepare(`SELECT day FROM ${table} WHERE day<?1 LIMIT 1`).bind(cutoff)]);
    for (let round = 0; old.length && round < PRUNE_ROUNDS; round++) {
      // By primary key, not rowid: the activity tables are WITHOUT ROWID (see schema.sql).
      const done = await db.prepare(`DELETE FROM ${table} WHERE (installation,day,version) IN
        (SELECT installation,day,version FROM ${table} WHERE day < ? LIMIT ${PRUNE_ROWS})`).bind(cutoff).run();
      const n = done?.meta?.changes ?? done?.changes ?? 0;
      removed += n;
      if (n < PRUNE_ROWS) break;
    }
  }
  await db.batch([
    db.prepare('DELETE FROM active_weeks WHERE week < ?').bind(cutoff),
    db.prepare('DELETE FROM active_months WHERE month < ?').bind(cutoff.slice(0, 7)),
  ]);
  return removed;
}

// The nightly work as a list of pieces, the big India-time window last. The cron starts it several times, a few
// minutes apart (wrangler.jsonc). Each start does up to [pieces] of what is left with [pauseMs]
// between them, and keeps each one's result in report_cache, so a start that is cut off or a piece
// D1 refuses costs that piece alone, and the next start goes on from there. One start stays inside
// the free plan's 50 queries and small CPU allowance. Without [resume], everything runs, at once.
export const NIGHT = { resume: true, pieces: 7, pauseMs: 6000 };
export async function housekeeping(db, now = new Date(), { resume = false, pieces = Infinity, pauseMs = 0 } = {}) {
  const at = now.getTime(), cutoff = calendarDay(new Date(at - KEEP_DAYS * DAY), 'UTC');
  const zones = ['Asia/Kolkata', 'UTC'], through = zone => addDays(calendarDay(now, zone), -1);
  const night = `night:${calendarDay(now, 'Asia/Kolkata')}:`, done = resume ? await kept(db, night) : {};
  const partsOf = zone => Object.fromEntries(Object.entries(done).filter(([name]) => name.startsWith(zone + '/')).map(([name, value]) => [name.slice(zone.length + 1), value]));
  const jobs = [
    { name: 'public counts', run: async () => { await sharedCounts(db, 'Asia/Kolkata', at); return 1; } },
    // Today, and the two days just out of the window (their reports may have come in on the last
    // night they were accepted): the window's own days are written as they are counted.
    { name: 'day totals', run: async () => {
      let n = 0;
      for (const zone of zones) { const today = calendarDay(now, zone); n += await recountDays(db, zone, today, today) + await recountDays(db, zone, addDays(today, -RECOUNT_DAYS), addDays(today, -WINDOW_DAYS - 1)); }
      return n;
    } },
    { name: 'lifetime', run: async () => {
      const life = await countLifetime(db, at, (await keptCopy(db, 'lifetime'))?.value);
      await keepCopy(db, 'lifetime', life, at);
      hold(db, 'lifetime', { at, value: life }, at);
      return 1;
    } },
    ...['UTC', 'Asia/Kolkata'].flatMap(zone => [
      ...windowPieces(db, zone, through(zone)).map(piece => ({ name: `${zone}/${piece.name}`, run: piece.run })),
      { name: WINDOW + zone, needs: windowPieces(db, zone, through(zone)).map(piece => `${zone}/${piece.name}`), run: async () => {
        const window = fromPieces(zone, through(zone), partsOf(zone));
        await keepCopy(db, WINDOW + zone, window, at);
        hold(db, WINDOW + zone, { at, value: window }, at);
        // Reports for the window's first day are no longer accepted: its row is final.
        const [{results: [live]}] = await db.batch([db.prepare(`SELECT day,COUNT(DISTINCT installation) AS active,SUM(plays) AS plays
          FROM ${activityTable(zone)} WHERE day=?1 GROUP BY day`).bind(window.start)]);
        if (live) await keepCohorts(db, zone, [windowDay(window, window.start, live)]);
        return 1;
      } },
    ]),
    { name: 'older days', run: async () => { let n = 0; for (const zone of zones) n += await olderDays(db, zone, through(zone)); return n; } },
    { name: 'clean-up', run: async () => {
      const removed = await prune(db, cutoff);
      // Copies of earlier days' ranges and nights. The last summaries and presets stay: a failed page falls back on them.
      try { await db.prepare("DELETE FROM report_cache WHERE computed_at<?1 AND key NOT IN (?2,?3) AND key NOT LIKE ?4").bind(at - 2 * DAY, KEPT + 'summary:Asia/Kolkata', KEPT + 'summary:UTC', KEPT + 'analytics:%:last%').run(); } catch { /* no table yet, or refused */ }
      return removed;
    } },
  ];
  let ran = 0;
  for (const job of jobs) {
    if (job.name in done || job.needs?.some(name => !(name in done))) continue;
    if (ran >= pieces) break;
    if (ran++ && pauseMs) await new Promise(resolve => setTimeout(resolve, pauseMs));
    try {
      done[job.name] = await job.run();
      if (resume) { await keepCopy(db, night + job.name, done[job.name], at); hold(db, night + job.name, { at, value: done[job.name] }, at); }
    } catch (error) {
      logFailure('nightly ' + job.name, error);
      // D1 has had enough for now, or for today: leave the rest to the next start.
      if (resume && (overLimit(error) || /overloaded/i.test(String(error?.message || error)))) break;
    }
  }
  const sum = (name, value) => name.includes('/days:') ? value.written : name === 'day totals' ? value : 0;
  return { removed: done['clean-up'] ?? 0, cutoff, recounted: Object.entries(done).reduce((n, [name, value]) => n + sum(name, value), 0),
    left: jobs.filter(job => !(job.name in done)).map(job => job.name) };
}
/** Everything kept under [prefix], by the rest of its key: one read, with this instance's own copies on top. */
async function kept(db, prefix) {
  const out = {};
  try {
    const [{results}] = await db.batch([db.prepare('SELECT key,payload FROM report_cache WHERE key>=?1 AND key<?2').bind(KEPT + prefix, KEPT + prefix + '~')]);
    for (const row of results) out[row.key.slice(KEPT.length + prefix.length)] = JSON.parse(row.payload);
  } catch { /* no table yet */ }
  for (const [key, entry] of mapOf(memo, db)) if (key.startsWith(prefix)) out[key.slice(prefix.length)] = entry.value;
  return out;
}

// Apps before 1.0.x send their totals after every song. The totals are
// cumulative, so a report that comes soon after the last one from the same
// installation is turned away unwritten: the app keeps it and sends it, with
// any newer plays, a little later. Each location remembers only its own.
export const REPORT_GAP_MS = 20 * 60_000;
const lastReport = new WeakMap();
export function tooSoon(db, installation, now = Date.now()) {
  if (!lastReport.has(db)) lastReport.set(db, new Map());
  const seen = lastReport.get(db), at = seen.get(installation);
  if (at !== undefined && now - at < REPORT_GAP_MS) return true;
  if (seen.size > 20000) seen.clear();
  seen.set(installation, now);
  return false;
}

// An answer without the period's counts is kept only briefly, so they show soon after they can be had.
export const LIMITED_TTL_MS = 2 * 60_000;
const ttl = entry => entry.value.limited ? LIMITED_TTL_MS : REPORT_TTL_MS;
/** A page kept from before, answered because the new count failed: the dashboard says so. */
const stale = page => ({ ...page, stale: true });

export default {
  async scheduled(event, env) {
    // Awaited, not waitUntil: the pauses make it longer than the time given to work left behind.
    const { left } = await housekeeping(env.DB, new Date(event.scheduledTime), NIGHT);
    console.log(JSON.stringify({ nightly: left.length ? 'left for the next start' : 'done', left }));
  },
  async fetch(request, env, ctx) {
    const url = new URL(request.url);
    const path = url.pathname.replace(/^\/usage\/v1\/(summary|analytics|addons)$/, '/v1/$1');
    const origin = request.headers.get('Origin');
    const allowed = (env.ALLOWED_ORIGINS || 'https://justshivv.github.io').split(',');
    const headers = { ...privateHeaders, 'Content-Type':'application/json' };
    if (origin && origin !== url.origin && !allowed.includes(origin)) return new Response('{}', {status:403,headers});
    if (origin) headers['Access-Control-Allow-Origin']=origin;
    headers['Access-Control-Allow-Methods']='GET, POST, OPTIONS';
    headers['Access-Control-Allow-Headers']='Content-Type, Authorization, Accept';
    const cors = response => {
      const result = new Response(response.body,response);
      if(origin) result.headers.set('Access-Control-Allow-Origin',origin);
      return result;
    };
    // Finished and kept even when the page is closed or reloaded meanwhile: the next visit finds it.
    const finish = work => { ctx?.waitUntil?.(work.catch(() => {})); return work; };
    const json = (body,status=200) => new Response(JSON.stringify(body),{status,headers});
    if(request.method==='OPTIONS' && ['/auth/login','/auth/logout','/v1/activity','/v1/download','/v1/summary','/v1/analytics','/v1/addons','/v1/public','/v1/badge'].includes(path)) return new Response(null,{status:204,headers});
    // Only this catalog is public. Usage analytics and catalog writes remain owner-only.
    if (request.method === 'GET' && path === '/v1/addons') {
      // A minute at most, so an add-on the owner turns off stops being asked soon after.
      try { const result = json(await rememberFor(env.DB, 'addons', 60_000, () => catalog(env.DB))); result.headers.set('Cache-Control','public, max-age=60'); return result; }
      catch { return json({error:'Catalog unavailable'},503); }
    }
    const authentication = await authRoute(request, env);
    if (authentication) return cors(authentication);
    const reporting = ['/v1/activity', '/v1/download'].includes(path) && request.method==='POST';
    // Aggregate counts for the README badge and a public total; no sign-in needed.
    const publicRead = ['/v1/public', '/v1/badge'].includes(path) && request.method==='GET';
    // Static Pages contains no private data; every read is authorized here.
    if (!reporting && !publicRead && !(await authorized(request, env))) return cors(locked(request));
    // One line per signed-in dashboard read, for Workers Logs (wrangler.jsonc keeps only console
    // lines): who asked, never the token, cookie or address.
    if (request.method === 'GET' && ['/v1/summary', '/v1/analytics'].includes(path))
      console.log(JSON.stringify({ dashboard: path, query: url.search, origin: origin || '', userAgent: request.headers.get('User-Agent') || '',
        country: request.cf?.country || '', auth: request.headers.get('Authorization')?.startsWith('Bearer ') ? 'bearer' : 'cookie' }));
    try {
      if (request.method === 'POST' && path === '/v1/addons') {
        try { const published = await publishCatalog(env.DB, await readCatalogBody(request)); forget(env.DB, 'addons'); return json(published); }
        catch (e) { return json({error:e.message},400); }
      }
      if (['GET', 'HEAD'].includes(request.method) && !path.startsWith('/v1/')) {
        if (path === '/') return new Response(null, {status:302, headers:{...privateHeaders, Location:'/usage/'}});
        if (!env.ASSETS) return json({error:'Dashboard unavailable'},503);
        const asset = await env.ASSETS.fetch(request);
        const secured = new Response(asset.body, asset);
        for (const [name,value] of Object.entries(privateHeaders)) secured.headers.set(name,value);
        return secured;
      }
      if (request.method==='GET' && path==='/v1/analytics') {
        let range,zone;
        try { zone=reportZone(url.searchParams.get('timeZone') || 'UTC'); range = validateRange(url.searchParams,new Date(),zone); } catch(e) { return json({error:e.message},400); }
        // ?probe=1: signed in, the route and its parameters are fine; nothing is counted (the deploy check).
        if (url.searchParams.get('probe')==='1') return json({probe:true,range,timeZone:zone});
        const now=new Date();
        // A range ending today is kept under its length, so tomorrow a failed count still has today's to show.
        const name=range.to===calendarDay(now,zone) ? `last${(Date.parse(range.to)-Date.parse(range.from))/DAY+1}` : `${range.from}:${range.to}`;
        return json(await finish(reuse(env.DB,`analytics:${zone}:${name}`,entry=>now-entry.at<ttl(entry) && entry.value.range.from===range.from && entry.value.range.to===range.to,
          ()=>analytics(env.DB,range,now,zone,{shared:true}),{now:now.getTime(),stale})));
      }
      if (request.method==='GET' && path==='/v1/summary') {
        let zone;try { zone=reportZone(url.searchParams.get('timeZone') || 'UTC'); } catch(e) {return json({error:e.message},400);}
        if (url.searchParams.get('probe')==='1') return json({probe:true,timeZone:zone});
        // Kept for REPORT_TTL_MS, and only for this calendar day: opening the dashboard again reads one row.
        const now=new Date();
        return json(await finish(reuse(env.DB,`summary:${zone}`,entry=>now-entry.at<ttl(entry) && calendarDay(new Date(entry.at),zone)===calendarDay(now,zone),
          ()=>summary(env.DB,now,zone,{shared:true}),{now:now.getTime(),stale})));
      }
      if (request.method==='GET' && path==='/v1/public') {
        let zone;try { zone=reportZone(url.searchParams.get('timeZone') || 'Asia/Kolkata'); } catch(e) {return json({error:e.message},400);}
        return json(await rememberFor(env.DB, 'public:'+zone, PUBLIC_MEMORY_MS, () => sharedCounts(env.DB,zone)));
      }
      if (request.method==='GET' && path==='/v1/badge') {
        return json(badge(await rememberFor(env.DB, 'public:Asia/Kolkata', PUBLIC_MEMORY_MS, () => sharedCounts(env.DB,'Asia/Kolkata')),url.searchParams));
      }
      if (request.method!=='POST' || !['/v1/activity','/v1/download'].includes(path)) return json({error:'Not found'},404);
      if (!request.headers.get('Content-Type')?.startsWith('application/json')) return json({error:'JSON required'},415);
      // Bounded streaming read: don't trust Content-Length from public clients.
      const reader = request.body?.getReader();
      if (!reader) return json({error:'Body required'},400);
      let size=0, chunks=[];
      while (true) { const {done,value}=await reader.read(); if(done) break; size+=value.length;
        if(size>16384) { await reader.cancel(); return json({error:'Too large'},413); } chunks.push(value); }
      const bytes = new Uint8Array(size); let offset=0;
      for(const chunk of chunks) { bytes.set(chunk,offset); offset+=chunk.length; }
      let body;
      try { body=JSON.parse(new TextDecoder().decode(bytes)); } catch { return json({error:'Invalid JSON'},400); }
      if (path==='/v1/activity') {
        try { validateActivity(body); } catch(e) { return json({error:e.message},400); }
        if (tooSoon(env.DB, body.installationId.toLowerCase())) {
          const later = json({error:'Reported moments ago; send the totals later'},429);
          later.headers.set('Retry-After', String(REPORT_GAP_MS / 1000));
          return later;
        }
        const taken = await ingest(env.DB,body);
        if (taken.deferred) {
          // The app keeps what wasn't taken and sends it with its next report, after the day is over.
          const later = json({...taken, error:"Today's count is taken once the day is over; send it again then"},429);
          later.headers.set('Retry-After', String(4 * 3600));
          return later;
        }
        return json(taken);
      }
      if(!UUID.test(body?.browserId) || !VERSION.test(body?.release)) return json({error:'Invalid browser or release'},400);
      await env.DB.prepare(downloadSql).bind(body.browserId.toLowerCase(),body.release,new Date().toISOString()).run();
      return json({accepted:true});
    } catch (error) {
      logFailure(path, error);
      // The dashboard is the owner's own: it says why. Anyone else gets the plain line.
      const reason = ['/v1/summary','/v1/analytics'].includes(path) ? { reason: String(error?.message || error).slice(0, 200) } : {};
      return json({error:'Temporarily unavailable; retry the same payload',...reason},503);
    }
  }
};

