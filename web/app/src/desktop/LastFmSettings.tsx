import { useState } from 'react';
import { Toggle } from '@/pages/IntegrationSettings';
import { settingsUi } from '@/pages/settingsStyles';
import { lastFmText, useLastFm, useLastFmAction } from './lastfm';

/**
 * Last.fm in the desktop app's Settings: sign in through last.fm in the browser (or have the
 * phone hand its sign-in over), scrobbling on or off, and, for a build without NepTune's own
 * Last.fm application, the listener's own API key and secret.
 */

const KEY = /^[A-Za-z0-9]{16,64}$/;

/** The value side of the Last.fm row: what it's doing, and the one button that fits. */
export function LastFmIntegration() {
  const state = useLastFm();
  const act = useLastFmAction();
  const button = !state
    ? null
    : state.waiting
      ? { label: 'Cancel', run: () => act.mutate({ method: 'lastfm.cancelSignIn' }) }
      : state.signedIn
        ? { label: 'Sign Out', run: () => act.mutate({ method: 'lastfm.signOut' }) }
        : state.canSignIn
          ? { label: 'Sign In', run: () => act.mutate({ method: 'lastfm.signIn' }) }
          : null;
  return (
    <span className={settingsUi.value}>
      <span title={state?.problem ?? undefined}>{lastFmText(state)}</span>
      {button && (
        <button className={settingsUi.inlineButton} onClick={button.run} disabled={act.isPending}>
          {button.label}
        </button>
      )}
    </span>
  );
}

/** Below the row: the scrobbling switch, the listener's own keys where needed, and what went wrong. */
export function LastFmDetails() {
  const state = useLastFm();
  const act = useLastFmAction();
  const [apiKey, setApiKey] = useState('');
  const [secret, setSecret] = useState('');
  if (!state) return null;
  const valid = KEY.test(apiKey.trim()) && KEY.test(secret.trim());
  const askKeys = !state.buildHasKeys && !state.signedIn;
  return (
    <>
      {state.signedIn && (
        <Toggle
          label="Scrobble to Last.fm"
          detail={
            state.queued
              ? `${state.queued} waiting to send. Songs count once half has played, or four minutes.`
              : 'Songs count once half has played, or four minutes. Not songs under 30 seconds.'
          }
          checked={state.scrobbling}
          onChange={(enabled) => act.mutate({ method: 'lastfm.setScrobbling', enabled })}
        />
      )}
      {askKeys && (
        <form
          className={settingsUi.controlRow}
          onSubmit={(e) => {
            e.preventDefault();
            if (valid) act.mutate({ method: 'lastfm.setKeys', apiKey: apiKey.trim(), secret: secret.trim() });
            setSecret('');
          }}
        >
          <span className={settingsUi.rowText}>
            <span>Your Last.fm API key</span>
            <span className={settingsUi.rowDetail}>{state.ownKey ? `Using ${state.ownKey.slice(0, 6)}…` : 'From last.fm/api/account/create'}</span>
          </span>
          <span className="flex flex-wrap items-center justify-end gap-2">
            <input
              className={settingsUi.input}
              placeholder="API key"
              autoComplete="off"
              spellCheck={false}
              value={apiKey}
              onChange={(e) => setApiKey(e.currentTarget.value)}
              aria-invalid={apiKey !== '' && !KEY.test(apiKey.trim())}
            />
            <input
              className={settingsUi.input}
              type="password"
              placeholder="Shared secret"
              autoComplete="off"
              value={secret}
              onChange={(e) => setSecret(e.currentTarget.value)}
              aria-invalid={secret !== '' && !KEY.test(secret.trim())}
            />
            <button type="submit" className={settingsUi.inlineButton} disabled={!valid || act.isPending}>
              Save
            </button>
          </span>
        </form>
      )}
    </>
  );
}

export function lastFmFooter(buildHasKeys: boolean): string {
  return buildHasKeys
    ? 'Sign in on last.fm in your browser, or tick Last.fm on your phone when you sign this computer in. NepTune never sees your password.'
    : 'This build has no Last.fm application of its own: make one at last.fm/api/account/create and add its key and secret above, or tick Last.fm on your phone when you sign this computer in. NepTune never sees your password.';
}
