# NepTune beta

Betas are GitHub prereleases. The app offers them only to whoever turned on
Settings > "Get beta versions" (phones; the watch and TV apps stay on full
releases). The app's usual update check, the website and the desktop app skip
prereleases, so nobody else sees them.

## When a beta goes out

The **Beta** workflow (`.github/workflows/beta.yml`) publishes one:

1. **By hand:** Actions > Beta > Run workflow, at any time.
2. **On a mark:** a commit on the development branch has `[beta]` in its
   subject (or a merged pull request has it in its title or in one of its
   commits' subjects). When a beta went out less
   than a day before, it waits for the day to pass and takes everything that
   arrived meanwhile.
3. **Weekly:** a week after the last release, once ten changes have gathered.

A change is a merged pull request, or a commit pushed directly. Any beta,
also one made by hand, starts the day's pause and the week anew and uses up
the mark. A full release starts the count again. A commit whose beta failed to
build or to pass the tests is left until something new arrives. Runs started
by hand skip the tests; one still waiting for another to finish is cancelled by
the next push, so start it again.
`scripts/beta/due.mjs` decides; `node --test scripts/beta/due.test.mjs`.

## What it publishes

`<next version>-beta.<n>`, for example `v1.3.0-beta.2`: signed phone APKs,
`SHA256SUMS.txt`, and a list of the changes since the last release. The five
newest betas stay on the releases page. Betas are signed with the release key
and keep the release's versionCode, so a beta installs over the released app
and the next release over the beta. Turning the switch off keeps the installed
beta until a newer full release is out.

## Setting it up

The release signing secrets are all it needs. The hourly schedule and "Run
workflow" work once `beta.yml` is on the default branch (`main`). Optional: a
`DISCORD_BETA_WEBHOOK` secret to announce each beta in a channel, and a
`DISCORD_BETA_ROLE_ID` variable for a role to mention.
