import type { PhoneSignInState } from '@opentune/shared/bridge';
import { useEffect, useMemo, useState } from 'react';
import { createPortal } from 'react-dom';
import { renderSVG } from 'uqr';
import { create } from 'zustand';
import { useExtension } from '@/extension/useExtension';

/**
 * "Sign in with your phone", the desktop app's only YouTube Music sign-in: a code the phone
 * scans, after which the phone hands this computer its session over the home network,
 * sealed with the key in the code. The main process does the work (web/desktop, pairing.ts);
 * this shows the code and what happened. The words are the Compose app's (desktop/Account.kt).
 */

const useDialog = create<{ open: boolean }>(() => ({ open: false }));

export function openPhoneSignIn() {
  useDialog.setState({ open: true });
}

const primary = 'rounded-pill bg-key-bg px-5 py-2 type-body-emphasized text-white hover:brightness-110 disabled:opacity-45';
const secondary = 'rounded-pill bg-quaternary px-4 py-2 type-body-emphasized text-primary hover:brightness-95 disabled:opacity-45';

const FAILED: Record<Extract<PhoneSignInState, { step: 'failed' }>['reason'], string> = {
  'no-network': 'This computer isn’t on a home network. Connect it to Wi-Fi or Ethernet, then make a new code.',
  'wrong-code': 'A phone reached this computer, but with an older code. Make a new code and scan the one on the screen.',
  'bad-session': 'A phone reached this computer, but its YouTube Music sign-in wasn’t complete. Sign out and in again on the phone, then make a new code.',
  'too-many-tries': 'Too many connections that weren’t your phone. The code was closed to be safe. Make a new one.',
  stopped: 'The code was closed. Make a new one.',
  expired:
    'No phone reached this computer in two minutes. Make a new code. If the phone said it couldn’t reach the computer, connect both to the same network, and allow NepTune through this computer’s firewall for private networks.',
  internal: 'Something went wrong making the code. Try again.',
};

/** Mounted once in the shell; shows while open. */
export function PhoneSignInDialog() {
  const open = useDialog((s) => s.open);
  return open ? <Dialog /> : null;
}

function Dialog() {
  const extension = useExtension();
  const bridge = extension.state === 'present' && extension.extension.info.capabilities.includes('desktop.phone') ? extension.extension.bridge : null;
  const [state, setState] = useState<PhoneSignInState | null>(null);
  const [attempt, setAttempt] = useState(0);

  useEffect(() => {
    if (!bridge) return;
    let live = true;
    const unsubscribe = bridge.subscribe((event) => {
      if (live && event.event === 'desktop.phoneSignIn') setState(event.data);
    });
    setState(null);
    bridge.call('desktop.phoneSignIn', {}).then(
      (first) => live && setState((now) => (now ? now : first)),
      () => live && setState({ step: 'failed', reason: 'internal' }),
    );
    return () => {
      live = false;
      unsubscribe();
      void bridge.call('desktop.cancelPhoneSignIn', {}).catch(() => undefined);
    };
  }, [bridge, attempt]);

  const close = () => useDialog.setState({ open: false });
  useEffect(() => {
    if (state?.step !== 'done') return;
    const timer = setTimeout(close, 1600);
    return () => clearTimeout(timer);
  }, [state]);
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => e.key === 'Escape' && close();
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, []);

  const link = state?.step === 'code' ? state.link : null;
  const qr = useMemo(() => (link ? renderSVG(link, { ecc: 'M', border: 0, pixelSize: 5, blackColor: '#000', whiteColor: '#fff' }) : null), [link]);

  return createPortal(
    <div className="fixed inset-0 z-(--z-modal) grid animate-fade place-items-center bg-scrim p-4 [backdrop-filter:blur(6px)]" onClick={(e) => e.target === e.currentTarget && close()}>
      <div
        className="flex w-[min(460px,100%)] animate-zoom flex-col items-center rounded-[18px] bg-page px-6 pt-6 pb-5 shadow-glass"
        role="dialog"
        aria-modal="true"
        aria-labelledby="phone-sign-in-title"
        data-phone-sign-in={state?.step ?? 'starting'}
      >
        <h2 id="phone-sign-in-title" className="self-start type-title-2-emphasized">
          Sign in with your phone
        </h2>
        <div className="mt-4 grid size-[208px] place-items-center rounded-[18px] bg-white p-3.5" aria-live="polite">
          {qr ? (
            <div className="size-full [&>svg]:size-full" role="img" aria-label="QR code that signs this computer in with your phone" dangerouslySetInnerHTML={{ __html: qr }} />
          ) : (
            <span className="type-callout text-[#6e6e73]">{state?.step === 'done' ? 'Signed in' : state?.step === 'failed' ? 'No code' : 'Making a code…'}</span>
          )}
        </div>
        <p className="mt-4 self-stretch type-body text-secondary text-pretty" role="status">
          {!bridge && 'This window can’t make a code right now. Close it and try again in a moment.'}
          {bridge && (state === null || state.step === 'idle') && 'Making a code…'}
          {state?.step === 'code' &&
            `On your Android phone, open NepTune, go to Settings, then Link a device, then Computer, and scan this code. Approve it on the phone, and tick Last.fm there to bring that sign-in too. Both must be on the same network; the code lasts two minutes. This computer is at ${state.host}. NepTune on iPhone can’t scan this code yet.`}
          {state?.step === 'done' &&
            (state.lastfm
              ? 'Signed in. Your YouTube Music account and your Last.fm sign-in are on this computer.'
              : 'Signed in. Your YouTube Music account is on this computer.')}
          {state?.step === 'failed' && FAILED[state.reason]}
        </p>
        <div className="mt-5 flex gap-2 self-end">
          {state?.step === 'failed' && (
            <button type="button" className={primary} onClick={() => setAttempt((n) => n + 1)} autoFocus>
              New code
            </button>
          )}
          <button type="button" className={secondary} onClick={close}>
            {state?.step === 'done' ? 'Done' : 'Cancel'}
          </button>
        </div>
      </div>
    </div>,
    document.body,
  );
}
