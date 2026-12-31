import { useEffect, useMemo, useRef, useState } from 'react';
import { renderSVG } from 'uqr';
import { disconnectVerification, pollPairing, startPairing, verifiedAddonName, verifiedUntil, type Pairing } from '@/addons/verification';

/**
 * One-tap browser verification. The phone app still approves every request;
 * this page only removes the manual steps between asking and approving:
 * on a phone it opens the app's approval sheet directly, on a computer it
 * shows a QR of the same approval link to scan. Either path can be switched
 * to manually, and the confirmation code stays visible for matching.
 */
const isPhone = () =>
  typeof navigator !== 'undefined' &&
  (/Android|iPhone|iPad/i.test(navigator.userAgent) ||
    (window.matchMedia?.('(pointer: coarse)').matches && Math.min(screen.width, screen.height) < 820));

export function AddonVerification({ origin }: { origin: string }) {
  const name = verifiedAddonName(origin);
  const [pair, setPair] = useState<Pairing | null>(null), [until, setUntil] = useState(0), [message, setMessage] = useState(''), [busy, setBusy] = useState(false);
  const [mode, setMode] = useState<'phone' | 'qr'>(() => (isPhone() ? 'phone' : 'qr'));
  const autoOpened = useRef<string | null>(null);
  useEffect(() => { void verifiedUntil(origin).then(setUntil).catch(() => setMessage('Browser storage is unavailable. Enable storage to verify this browser.')); }, [origin]);
  useEffect(() => {
    if (!pair) return;
    let active = true, timer: ReturnType<typeof setTimeout>;
    const poll = async () => {
      try {
        const ready = await pollPairing(pair); if (!active) return;
        if (ready) { setUntil(await verifiedUntil(origin)); setPair(null); setMessage('Browser verified. The protected source is ready.'); }
        else timer = setTimeout(() => void poll(), 2000);
      } catch (e) { if (active) { setPair(null); setMessage(e instanceof Error ? e.message : 'Verification failed'); } }
    };
    timer = setTimeout(() => void poll(), 2000);
    return () => { active = false; clearTimeout(timer); };
  }, [pair, origin]);
  // Same-device path: hand straight over to the app's approval sheet. The
  // request started from the Verify tap, so this navigation rides that
  // gesture as closely as the async start allows; if the browser blocks it,
  // the button below is the same link, one tap away.
  useEffect(() => {
    if (!pair || mode !== 'phone' || autoOpened.current === pair.id) return;
    autoOpened.current = pair.id;
    window.location.href = pair.link;
  }, [pair, mode]);
  const qr = useMemo(
    () => (pair && mode === 'qr' ? renderSVG(pair.link, { ecc: 'M', border: 0, pixelSize: 4, blackColor: '#000', whiteColor: '#fff' }) : null),
    [pair, mode],
  );
  const button = 'rounded-pill bg-quinary px-4 py-2 disabled:opacity-45';
  const start = () => {
    setBusy(true); setMessage('');
    void startPairing(origin).then(setPair)
      .catch(e => setMessage(e instanceof Error ? e.message : 'Could not start verification'))
      .finally(() => setBusy(false));
  };
  return <section className="mx-4 mb-4 rounded-2xl bg-secondary/10 p-4" aria-label={`${name} source verification`}>
    <h2 className="font-semibold">Protected {name} source</h2>
    <p className="my-3 text-secondary">{name} protects its streams with this verification. Your public add-ons work independently. Approve this browser in the current official Android or TV app. Access lasts up to 12 hours.</p>
    {until > Date.now() && <p className="my-3">Verified until {new Date(until).toLocaleString()}</p>}
    {!pair && <button className={button} disabled={busy} onClick={start}>{busy ? 'Starting…' : until > Date.now() ? 'Verify again' : 'Verify browser'}</button>}
    {until > 0 && !pair && <button className={button} onClick={() => void disconnectVerification(origin).then(() => { setUntil(0); setMessage('This browser’s local key and session were removed.'); })}>Disconnect browser</button>}
    {pair && <div className="mt-3 space-y-3">
      {mode === 'phone' ? <>
        <p className="text-secondary">Opening NepTune to approve… If nothing happens, tap the button. Approve only when the app shows this same code.</p>
        <p>Confirmation code: <strong className="font-mono tracking-widest">{pair.code}</strong></p>
        <a className={button} href={pair.link}>Open NepTune to approve</a>{' '}
        <button className={button} onClick={() => setMode('qr')}>Use a QR code instead</button>
      </> : <>
        <p className="text-secondary">Scan this with your phone camera. NepTune opens with the approval sheet; approve only when it shows this same code.</p>
        {qr && <div className="size-44 rounded-[16px] bg-white p-3" role="img" aria-label="QR code that opens the NepTune approval sheet" dangerouslySetInnerHTML={{ __html: qr }} />}
        <p>Confirmation code: <strong className="font-mono tracking-widest">{pair.code}</strong></p>
        <button className={button} onClick={() => setMode('phone')}>This is my phone</button>{' '}
        <button className={button} onClick={() => void navigator.clipboard.writeText(pair.link).then(() => setMessage('Approval link copied. Open it on your verified device.')).catch(() => setMessage('Copy the approval link below.'))}>Copy approval link</button>
        <input aria-label="Browser approval link" readOnly value={pair.link} className="block w-full bg-quinary p-2 rounded-lg" onFocus={e => e.currentTarget.select()} />
      </>}
      <div>
        <button className={button} onClick={() => { setPair(null); setMessage('Request cancelled locally. It expires automatically in five minutes.'); }}>Cancel</button>
        <p className="mt-3 text-secondary">Waiting for your approval…</p>
      </div>
    </div>}
    <p className="mt-3 text-secondary" role="status">{message}</p>
  </section>;
}
