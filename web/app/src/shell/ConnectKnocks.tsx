import { useState } from 'react';
import { createPortal } from 'react-dom';
import { useConnect } from '@/connect/connect';

const primary = 'flex-1 rounded-pill bg-key-bg px-5 py-2 type-body-emphasized text-white';
const secondary = 'flex-1 rounded-pill bg-quaternary px-4 py-2 type-body-emphasized text-primary';

const Code = ({ code }: { code: string }) => (
  <p className="mt-3 text-center font-mono text-[32px] font-semibold tracking-[0.12em] tabular-nums">{`${code.slice(0, 3)} ${code.slice(3)}`}</p>
);

function Dialog({ title, children }: { title: string; children: React.ReactNode }) {
  return createPortal(
    <div className="fixed inset-0 z-(--z-modal) grid animate-fade place-items-center bg-scrim p-4 [backdrop-filter:blur(6px)]">
      <div className="flex w-[min(440px,100%)] animate-zoom flex-col rounded-[18px] bg-page px-6 pt-6 pb-5 shadow-glass" role="dialog" aria-modal="true" aria-label={title}>
        <h2 className="type-title-2-emphasized text-pretty">{title}</h2>
        {children}
      </div>
    </div>,
    document.body,
  );
}

/**
 * Letting devices in: a device knocking at one of this browser's doors (a link it made, or the
 * account's) waits for the person here, with the code both screens show; and while this browser
 * knocks itself, the code to check on the device letting it in.
 */
export function ConnectKnocks() {
  const requests = useConnect((s) => s.knockRequests);
  const offers = useConnect((s) => s.knockOffers);
  const [hidden, setHidden] = useState<Set<string>>(new Set());
  const request = requests[0];
  if (request) {
    return (
      <Dialog title={`${request.name || 'A new device'} wants to join your devices`}>
        <p className="mt-1.5 type-body text-secondary text-pretty">Let it in only if it shows this code. If you didn’t ask a device to join, don’t.</p>
        <Code code={request.code} />
        <div className="mt-5 flex gap-2">
          <button type="button" className={secondary} onClick={() => request.decide(false)}>Don’t let in</button>
          <button type="button" className={primary} onClick={() => request.decide(true)}>Let in</button>
        </div>
      </Dialog>
    );
  }
  const shown = offers.filter((o) => !hidden.has(o.code));
  if (!shown.length) return null;
  return (
    <Dialog title="Your devices">
      {shown.map((o) => (
        <div key={o.code} className="mt-2">
          <p className="type-body text-secondary text-pretty">To let this device in, check that {o.by || 'your other device'} shows the same code:</p>
          <Code code={o.code} />
        </div>
      ))}
      <div className="mt-5 flex gap-2">
        <button type="button" className={primary} onClick={() => setHidden(new Set([...hidden, ...shown.map((o) => o.code)]))}>OK</button>
      </div>
    </Dialog>
  );
}
