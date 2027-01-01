# NepTune beta

Beta builds go only to testers in a private Discord channel. They are never
put on GitHub Releases, so the app's update check doesn't offer them to anyone
else.

## How a beta goes out

1. Actions › **Beta** › Run workflow. Pick the branch (the development branch
   by default), and add a line about what testers should try.
2. The workflow builds signed phone APKs named `<next version>-beta.<n>`,
   for example `1.3.0-beta.1`, then `1.3.0-beta.2`. With the version left
   empty it's the version after the latest release. It tags the commit
   `beta/1.3.0-beta.1`.
3. The APKs go to the `neptune-beta` R2 bucket under a new random link. The
   `neptune-beta` Worker (in `beta-downloads/`) serves only exact file links,
   lists nothing, and refuses files older than 30 days. The bucket deletes
   them after 30 days as well.
4. The links are posted to the beta channel through its webhook, mentioning
   the beta role if one is set. The link is masked in the Actions log.

Betas are signed with the release key and keep the release's versionCode, so a
beta installs over the released app and the next release installs over the
beta. A tester on a beta is offered that release in the app once it's out.

## Setting it up, once

1. **Cloudflare:** turn on R2 in the dashboard (R2 Object Storage). The free
   tier covers this; Cloudflare asks for a card to turn it on.
2. **API token:** the `CLOUDFLARE_API_TOKEN` secret needs *Workers R2
   Storage: Edit* and *Workers Scripts: Edit*. Add the R2 permission to the
   token the usage API already uses, or make a new token and save it under
   the same name.
3. **Discord:** make a private channel that only the beta role can see. In
   the channel's settings › Integrations › Webhooks, make a webhook and copy
   its URL.
4. **GitHub:** Settings › Secrets and variables › Actions:
   - secret `DISCORD_BETA_WEBHOOK`: the webhook URL
   - variable `DISCORD_BETA_ROLE_ID` (optional): the beta role's ID, so each
     post pings testers. In Discord, turn on Developer Mode, then right-click
     the role › Copy Role ID.
   - variable `BETA_DOWNLOAD_URL` (optional): a custom domain for the
     downloads, if the Worker is given one.
5. The **Beta** workflow shows in the Actions tab once `beta.yml` is on the
   default branch (`main`). GitHub only offers "Run workflow" for workflows
   on the default branch, though the run can build any branch.

Adding or removing testers is just giving or taking away the role. Links
already posted keep working for their 30 days, so post a new beta to cut
someone off sooner.
