import type { DiscordState } from '@opentune/shared/bridge';
import { useMutation } from '@tanstack/react-query';
import { useState } from 'react';
import { discordQueryKey, useDiscord } from '@/extension/useDiscord';
import { getBridge } from '@/extension/bridge';
import { queryClient } from '@/lib/queryClient';
import { settingsUi } from '@/pages/settingsStyles';

/**
 * Discord in the desktop app: the card goes through the Discord app on this computer, over
 * its local connection, as a Discord application would. No account and no token: Discord
 * shows the card on whatever account its app is signed in to. A build made without an
 * application id of its own asks for one (made at discord.com/developers) before it can.
 */

function statusText(discord: DiscordState): string {
  if (!discord.connected) return 'Not set up';
  if (!discord.enabled) return 'Off';
  if (discord.gateway === 'ready') return 'Showing what you play';
  if (discord.gateway === 'connecting') return 'Connecting to Discord…';
  if (discord.gateway === 'error') return discord.problem ?? 'Couldn’t reach Discord';
  return 'On · shows when music plays';
}

function useSetAppId() {
  return useMutation({
    mutationFn: async (appId: string) => {
      const bridge = getBridge();
      if (!bridge) throw new Error('The desktop app is not answering');
      return bridge.call('discord.setAppId', { appId });
    },
    onSuccess: (state) => queryClient.setQueryData(discordQueryKey, state),
  });
}

export function DesktopDiscordStatus() {
  const status = useDiscord();
  const [appId, setAppId] = useState('');
  const save = useSetAppId();
  if (status.state !== 'ready') return null;
  const { discord } = status;
  const valid = /^\d{17,20}$/.test(appId.trim());
  return (
    <>
      <section className={settingsUi.group}>
        <div className={settingsUi.integrationPlain}>
          <span className={settingsUi.integrationName}>Discord app</span>
          <span className={settingsUi.value} title={discord.problem ?? undefined}>
            {statusText(discord)}
          </span>
        </div>
        {!discord.connected && (
          <form
            className={settingsUi.controlRow}
            onSubmit={(e) => {
              e.preventDefault();
              if (valid) save.mutate(appId.trim());
            }}
          >
            <span>Application ID</span>
            <span className="flex items-center gap-2">
              <input
                className={settingsUi.input}
                inputMode="numeric"
                placeholder="17 to 20 digits"
                value={appId}
                onChange={(e) => setAppId(e.currentTarget.value)}
                aria-invalid={appId !== '' && !valid}
              />
              <button type="submit" className={settingsUi.inlineButton} disabled={!valid || save.isPending}>
                Save
              </button>
            </span>
          </form>
        )}
      </section>
      <p className={settingsUi.footer}>
        {discord.connected
          ? 'The card goes through the Discord app on this computer and shows on the account it’s signed in to. NepTune never sees your Discord account.'
          : 'This build has no Discord application of its own. Make one at discord.com/developers, name it what the card should say, and paste its Application ID here. NepTune never sees your Discord account.'}
        {save.isError && ` ${save.error instanceof Error ? save.error.message : 'That ID wasn’t saved.'}`}
      </p>
    </>
  );
}
