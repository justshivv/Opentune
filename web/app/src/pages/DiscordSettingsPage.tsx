import { PageHeader } from '@/components/PageHeader';
import { DesktopDiscordStatus } from '@/desktop/DesktopDiscord';
import { isDesktop } from '@/desktop/desktop';
import { useDiscord } from '@/extension/useDiscord';
import { DiscordPhoneSignIn } from './DiscordPhoneSignIn';
import { DiscordIntegration, DiscordSettings } from './IntegrationSettings';
import { settingsUi } from './settingsStyles';

/** Discord rich presence (DiscordScreen on the phone): the account, then how the card reads. */
export default function DiscordSettingsPage() {
  const status = useDiscord();
  const connected = status.state === 'ready' && status.discord.connected;
  return (
    <div className={settingsUi.centered}>
      <PageHeader title="Discord" back={{ to: '/settings', label: 'Settings' }} />
      <div className={settingsUi.body}>
        {isDesktop ? (
          // The desktop app goes through the Discord app on this computer: no account to connect.
          <DesktopDiscordStatus />
        ) : (
          <>
            <section className={settingsUi.group}>
              <div className={settingsUi.integrationPlain}>
                <span className={settingsUi.integrationName}>Account</span>
                <DiscordIntegration />
              </div>
            </section>
            {status.state === 'ready' && !status.discord.connected && (
              <>
                <p className={settingsUi.footer}>
                  Connect opens a page from the extension that reads your Discord session from a discord.com tab. The web player never
                  sees it. This uses your account’s own token, which Discord’s terms don’t allow.
                </p>
                {status.discord.available && <DiscordPhoneSignIn />}
              </>
            )}
          </>
        )}
        {connected && (
          <>
            <h2 className={settingsUi.sectionHeader}>Presence</h2>
            <DiscordSettings />
          </>
        )}
      </div>
    </div>
  );
}
