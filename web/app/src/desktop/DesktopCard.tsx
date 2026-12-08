import { LogoMark } from '@/components/icons/LogoMark';
import { useExtension } from '@/extension/useExtension';
import { useDesktopSignOut, useYtAuth } from '@/extension/useYtAuth';
import { openPhoneSignIn } from './PhoneSignIn';
import { useChooseVault, useVault, vaultText } from './vault';

/**
 * The top of Settings in the desktop app, in the extension card's place: the version, the
 * YouTube Music account and the one thing to do about it, and, on a Linux desktop without a
 * keyring, where to keep the sign-in.
 */
export function DesktopCard() {
  const extension = useExtension();
  const yt = useYtAuth();
  const vault = useVault();
  const choose = useChooseVault();
  const signOut = useDesktopSignOut();
  const version = extension.state === 'present' ? extension.extension.info.version : null;
  const signedIn = yt.state === 'ready' && yt.auth.browserSignedIn;
  const name = yt.state === 'ready' ? yt.auth.active?.name : null;
  const account = yt.state !== 'ready' ? 'Checking…' : !signedIn ? 'Not signed in' : (name ?? 'Couldn’t load your account');

  return (
    <section className="ot-set-hero" aria-label="NepTune for desktop">
      <LogoMark size={26} className="ot-set-mark" />
      <div className="ot-set-hero-text">
        <p className="type-title-3-emphasized">NepTune for desktop</p>
        <p className="type-body-tall text-secondary">
          {version ? `Version ${version} · ` : ''}YouTube Music: {account}
        </p>
        {signedIn && vault && <p className="type-callout text-secondary">{vaultText(vault)}</p>}
      </div>
      {signedIn ? (
        <button type="button" className="ot-set-hero-button ot-quiet" onClick={() => signOut.mutate()} disabled={signOut.isPending}>
          Sign out
        </button>
      ) : (
        <button type="button" className="ot-set-hero-button" onClick={openPhoneSignIn}>
          Sign in with your phone
        </button>
      )}
      {vault?.mode === 'undecided' && (
        <div className="flex basis-full flex-wrap items-center gap-2 border-t-[0.5px] border-divider pt-3">
          <p className="min-w-56 flex-1 type-callout text-secondary text-pretty">
            This computer has no keyring to seal your sign-in with. Keep it in a file only your user can read, or sign in again each time NepTune starts?
          </p>
          <button type="button" className="ot-set-hero-button ot-quiet" onClick={() => choose.mutate('session')} disabled={choose.isPending}>
            Sign in each time
          </button>
          <button type="button" className="ot-set-hero-button" onClick={() => choose.mutate('plain')} disabled={choose.isPending}>
            Keep in a file
          </button>
        </div>
      )}
    </section>
  );
}
