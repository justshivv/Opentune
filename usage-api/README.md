# Private usage analytics with username and password

Open https://justshivv.github.io/Opentune/usage/ to sign in. Login, analytics and sign-out all stay at this URL.
Google sign-in and Cloudflare Access are no longer used. Both the dashboard and read APIs
require an owner session; anonymous app reporting continues to work.

## Set your username and password

1. Open [GitHub repository secrets](https://github.com/justshivv/Opentune/settings/secrets/actions).
2. Add two **Repository secrets**:
   - `USAGE_ADMIN_USERNAME`: your chosen username (for example `owner`; 3–128 letters, numbers or ._@+- characters; email addresses work too).
   - `USAGE_ADMIN_PASSWORD`: a unique password or passphrase, 16–256 characters long.
3. Open **Actions → Usage API → Run workflow**, select **main**, and run it.
4. Open the dashboard and enter those credentials.

The workflow stores credentials in Cloudflare Worker secrets and creates the signing key automatically.
Do not put passwords in source code or chat. Missing credentials keep data locked.
If you already created a Cloudflare Access application for this dashboard, remove that application
so it does not intercept the normal login page. The Worker now handles authentication itself.
The old `ACCESS_*` secrets are unused and may be deleted.

## Sessions and password changes

Sessions expire after eight hours. GitHub Pages keeps the signed session token in sessionStorage for the current tab, so refresh works without third-party cookies. Passwords are never stored. The interface is static/public; the Worker authenticates every request for private data. A strict content security policy limits scripts and connections. The legacy Worker URL still uses Secure, HttpOnly, SameSite=Strict cookies. Login attempts are limited to five per minute per IP.
Use **Sign out** to clear the session from this browser. A copied session token remains valid until
expiry or credential rotation, so rotate credentials if a session is compromised.
To change or reset credentials, update the two repository secrets and rerun **Usage API**.
Each run that configures credentials rotates the session key, requiring browsers to sign in again.
Existing data is preserved. The workflow applies additive CREATE TABLE IF NOT EXISTS statements; it never recreates or clears the database.

The workflow checks login and logout when credentials are supplied, and always checks that anonymous
requests cannot read analytics. Build with `python scripts/prepare-usage-assets.py` and run
`node --test usage-api/worker.test.mjs usage-api/dashboard/model.test.mjs`.

## Reporting and aggregation reference

# Free usage backend

This Worker + D1 database replaces Abacus increment counters. The website remains on GitHub Pages.
Deployed on Cloudflare's Free plan at `https://opentune-usage.create-a-new-site-with-sites.workers.dev`.
The public API URL and D1 binding are configured in this repository; credentials are kept outside it.

## Deploy the existing backend

Use **Actions → Usage API → Run workflow** on main. It builds private assets and deploys the existing
Worker and D1 binding, applying the additive schema first, using `CLOUDFLARE_API_TOKEN` and `CLOUDFLARE_ACCOUNT_ID`. Do not recreate the
production database. For local tests, use a separate SQLite database rather than fabricated production reports.
Android release builds honor Settings → About → Count this phone in usage numbers; debug builds do not upload.
The public ingestion URL stays in `site/usage-config.json`; no authentication credential is shipped in the APK.

## What the metrics actually mean

* **Unique installations reported:** distinct random UUIDs, generated once in private app storage.
  App upgrades preserve them. Reinstalling/clearing app data creates a new ID. Backups and transfers exclude IDs.
* **Daily/weekly/monthly active:** distinct installation IDs in the selected reporting calendar (IST by default; legacy UTC history is separate),
  across versions and days. Week starts Monday. Not a sum of daily counts.
* **Current versions:** each installation appears once under its latest reported version. New clients send a persisted version revision, so updates/downgrades move one count and delayed retries cannot undo the move. Older clients are inferred from their latest activity day, using numeric version order for same-day upgrades. These estimates cannot identify same-day legacy downgrades. Offline or uninstalled apps remain at their last report. Historical version activity is retained separately.
* **Plays:** cumulative totals per installation/day/version, persisted before upload.
  Database upsert takes `MAX`, so repeat or reordered requests cannot add plays twice.
  Up to 30 days of pending reports retry on subsequent app use. Lost app storage loses undelivered reports.
* **Unique download browsers per release:** separate browser UUID, unique `(browser, release)` constraint.
  Counts requests through website APK links, not completed downloads. Direct GitHub downloads and
  blocked/disabled browser storage or tracking are not captured. Private windows/cleared storage yield new IDs.
* **GitHub APK download events:** original GitHub counters, including repeated downloads and updates.
  These are kept separate. Historical events cannot be converted to unique people.

There is no account-based identity, hardware identifier, listening history, song title or stored IP in these tables.
Hosting infrastructure still handles IPs for network requests. The private owner dashboard returns aggregate data only.
The write API is an anonymous reporting endpoint: input validation and deduplication prevent accidental inflation,
but a modified client can invent IDs or reports. These are measured reports, not fraud-proof human counts.
Cloudflare WAF/rate limiting can mitigate abuse if needed; never claim precise unique people without sign-in.
Do not combine legacy Abacus data with these new unique metrics.

## Free-tier limits and operations

Cloudflare currently documents 100,000 Worker requests/day, 5 million D1 rows read/day,
100,000 rows written/day and 5 GB total D1 storage on Free. Index updates count toward writes.
Stay on Free; do not enable a paid plan automatically. A limit/error is shown as unavailable, never as zero;
Android retains pending aggregates and retries during later use. This is not unlimited hosting.
Database data is retained until the owner deletes it; monitor storage as the app grows.

Sources: https://developers.cloudflare.com/workers/platform/pricing/
and https://developers.cloudflare.com/d1/platform/pricing/

## Validation

```sh
node --test worker.test.mjs
```

Tests run the actual schema and queries against SQLite, covering retries, out-of-order reports,
updates, unique periods, repeated downloads, invalid input and request-size/origin checks.


## Date-range dashboard

`GET /v1/analytics?from=2026-10-01&to=2026-10-09&timeZone=Asia%2FKolkata` returns inclusive IST
activity totals, daily counts, version counts and the first recorded activity date.
Ranges may cover up to 366 days and cannot end in the future. Unique installations
are deduplicated across the entire period; they are not the sum of daily counts.
Read endpoints require owner authentication. Omitting `timeZone` preserves UTC API compatibility. The dashboard defaults to IST; the UTC history selector preserves older reports. Existing daily totals have no event times, so they are never relabelled as IST. New app daily rows send `timeZone: "Asia/Kolkata"` and are stored separately; absent/UTC rows keep their original table. All-time totals combine both and deduplicate installations. The public counts and the README badge (`/v1/public`, `/v1/badge`) also combine both tables, on the IST calendar by default, so installations still on older UTC-reporting versions are counted along with current ones, each once.

New activity payloads also include `currentVersion` and `versionRevision` (a persisted increasing integer). Current version updates and daily aggregates commit atomically. `/v1/summary` adds `currentVersions`, with `version`, `installations` and `inferred` counts; identifiers are never returned. A version revision changes only when the installed version changes, so retries and an offline backlog cannot move a device back to an older version.

Build assets first with `python scripts/prepare-usage-assets.py` from the repository root, then deploy
with `npx wrangler@4 d1 execute opentune-usage --remote --file=schema.sql` followed by `npx wrangler@4 deploy` from this directory; do not
recreate the production D1 database. The Usage API workflow can do this with repository
secrets `CLOUDFLARE_API_TOKEN` and `CLOUDFLARE_ACCOUNT_ID`. The token needs permission
to deploy this Worker and access its existing D1 binding. It must not be committed.
Until the Worker update is deployed, the UTC history view can use the existing last-30-day
summary; IST stays unavailable until the updated API is deployed. Older ranges and period-wide unique counts are explicitly unavailable in
that mode. Download totals remain all-time because GitHub provides no daily history.

## Community audio sources

The owner dashboard can publish a catalog under `GET /v1/addons`. Only the authenticated owner can POST updates to that endpoint. Run the updated `schema.sql` migration when deploying; it creates `addon_catalog` without changing usage data. Load the current revision, add/edit the draft, and publish it. Concurrent edits use a revision check.

Apps read the list each time they come to the front (at most every 10 minutes) and when Sources opens. Each source has an on/off switch in the dashboard; turning one off publishes at once, and apps then show it as turned off by the admin and send it nothing, not even a manifest request, until it is turned back on. Existing enabled choices and order are preserved, withdrawn community entries disappear, and personal URLs remain untouched. Community sources display “Added by admin” and an alias, with no URL in the app UI. **Endpoints are public network data, not hidden credentials.** Real URL secrecy would require a separately operated proxy; no audio relay is introduced here. Worker deployment is separate from the APK/site build.

## Keeping within the free plan

Apps keep each day's play count in a queue and every two days send the days that are over (India time), each once and with the whole day's number; a new installation is counted at once. Up to 1.2.0 they do so every day, so as people update, yesterday's count is complete a day later than before. The Worker keeps the larger number for a day, so a retry never counts a day twice. Apps from before this change still send after every song; the Worker answers a report that comes within 20 minutes of the last one from the same installation with `429` and writes nothing, and those apps keep the totals and send them later. A report whose play count hasn't grown writes no rows. The public count and the badges are counted once a day, at the first request after 06:00 India time, so apps that send daily have had the morning to report the day before; the "listening yesterday" badge is what has come in by then. The result is saved in D1 and shared by every Worker instance, and each instance reads that one row at most hourly. The schema's backfill of the summary tables runs once; later deploys read nothing for it. The add-on list is kept in the Worker's memory for a minute; apps ask for it once a day, or when Refresh is tapped. Summary tables kept by triggers mean none of these scan the activity history, and the dashboard's day-by-day figures come from one `daily_totals` row per day. No trigger writes `daily_totals` (that was a row written on every report): the nightly cron recounts it, and the dashboard reads yesterday and today from the activity rows, so those are always up to date. A late report for an older day shows after the next night's recount.

A cron (`wrangler.jsonc`, from 06:05 India time) deletes each installation's day rows older than 400 days, at most a few thousand a night (it looks for one first: the clean-up reads the whole table), works out the day's public counts, and recounts the last 31 days of `daily_totals` from the activity rows (about 450,000 rows read in December 2026, and only the days whose figures changed written). The lifetime totals and `daily_totals` keep everything, so the daily chart and the totals go back to the start; per-range breakdowns (versions, new and returning) cover the last 400 days.

D1 allows a database only so much work in ten seconds; past that it answers everything, the apps' reports included, with "D1 DB is overloaded". So the nightly work is a list of small pieces (`housekeeping`, `windowPieces`). The cron starts eight times, three minutes apart; each start does up to seven of the pieces that are left, six seconds apart, and saves each result in `report_cache`. A start that is cut off loses one piece, and the next goes on from there; about four starts do a whole night, and the rest find nothing to do and read the saved pieces only. Each start logs what is left.

The owner's dashboard no longer counts from the activity rows on each load (that read about a million rows per load). The same cron counts, per reporting calendar, the last 31 days into one saved row: how many installations were last active and first seen on each day it keeps (400), and for the last 31 days also each day's listeners, new installations' plays and versions. A load then reads that row and today's reports (a few rows per installation active today, about 13,000 rows on a busy evening), and the whole response is kept for 30 minutes in `report_cache` and in memory, so opening the dashboard again reads one row. Days older than the window can't change any more; each one's new/returning row is kept in `daily_cohorts`. Lifetime figures are counted nightly too; versions seen, downloads and updates add the rows since by rowid, so they stay exact, while **current versions are as of the nightly count**. Reports that arrive late for earlier days show in the daily chart at once, and in the unique and new/returning counts after the next nightly count. Any range that runs up to today is answered from that row, 90 days or a year included; one that starts before the last 31 days leaves out the versions (`long`). A range that ended earlier is counted directly once and kept until the next night, but only if it has at most 60,000 activity rows, and at most 200,000 a day in all; past that it shows its daily figures without the unique count (`long: 'past'`). On 2 January 2027 3.1 million rows were read within an hour, most likely by one long range, and D1 refused the apps' reports for the rest of the day. Older days without a `daily_cohorts` row are filled in by the cron, at most 60,000 rows a night per calendar. If D1 refuses writes, every page is still answered (and kept in memory); before `schema.sql` adds the two tables, the same figures are counted directly. `?probe=1` on `/v1/summary` or `/v1/analytics` checks the sign-in and parameters without reading anything; the deploy check uses it. A visit never starts the nightly count. Without one, the pages show the daily figures, totals and this week and month, and leave out the period's unique, new and returning counts and versions (`limited`). A custom range whose own count fails is shown the same way, and visits don't start that count again for six hours (each try can read over a million rows; D1's free plan allows 5 million a day, and past that it refuses the apps' reports too). If a page can't be made at all, the last saved one is shown and says so, or, with none saved, the reason. Errors are logged. Each signed-in dashboard read logs one line (path, origin, user agent, country, cookie or bearer; never the token or address) to Workers Logs, which keeps console lines only.

### Four-hour batches and listener cohorts

Updated Android clients durably retain cumulative daily counts and upload at most once every four hours (including across midnight and restarts), with Android background scheduling when connected. The initial installation report can be immediate. Failures retain totals for a later batch; offline history is bounded to 30 days. Sync-history pause does not stop consented usage counting.

Daily cohort rows separate first-observed installations and their plays from returning installations and their plays. Multiple app versions on the same day count one installation. These are reporting identities, not verified unique humans or APK downloads; a reinstall/data clear creates a new identity. Recent days can lag by at least four hours and are not final while offline reports remain outstanding.

The Hostinger package can serve this same API with SQLite; see `services/lossless-addon/vps/README.md` for D1 export, migration and the website configuration cutover.
