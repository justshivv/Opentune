import { AudioLines, Check, Copy } from 'lucide-react';
import { useEffect, useMemo, useState } from 'react';
import { useNavigate, useSearchParams } from 'react-router';
import { renderSVG } from 'uqr';
import { PageHeader } from '@/components/PageHeader';
import { codeLink, disconnectAll, ensureGroup, joinByInvite, joinGroup, lastLinkOutdated, newAccountInvite, newInvite, setAccountSync, setDeviceName, setEnabled, setSyncAddons, setSyncPlays, takeConnect, transferTo, answerAddons, useConnect } from '@/connect/connect';
import { ConnectGroup } from '@/connect/group';
import { useAddonQuestion } from '@/connect/addonsSync';
import { DeviceIcon, doing } from '@/connect/parts';
import { deviceForm } from '@/connect/deviceName';
import { isDesktop } from '@/desktop/desktop';

/** This device, as the page names it: the desktop app is a computer, not a browser. */
const THIS = isDesktop ? 'this computer' : 'this browser';
import { Toggle } from './IntegrationSettings';
import { settingsUi } from './settingsStyles';

const primary = 'flex-none rounded-pill bg-key-bg px-5 py-2 type-body-emphasized text-white disabled:opacity-45';
const secondary = 'flex-none rounded-pill bg-quaternary px-4 py-2 type-body-emphasized text-primary disabled:opacity-45';
const field = 'min-w-0 flex-1 rounded-[12px] border-0 bg-quaternary px-3 py-2.5 type-body text-primary';
// A device, as in the player's Devices panel: its icon on a tile, its name over what it's doing,
// the playing mark at the end. A click moves the music there.
const deviceRow = 'relative grid w-full grid-cols-[40px_minmax(0,1fr)_24px] items-center gap-x-3 px-4 py-3 text-left transition-colors duration-150 hover:bg-quaternary hairline-[68px]';
const deviceTile = 'grid size-10 place-items-center rounded-[10px] bg-quaternary text-secondary';

/**
 * Settings › Your devices: this browser among the person's phones and
 * computers. Adding the phone is scanning the code here with it; a link from
 * the phone (/settings/devices?join=…) adds this browser.
 */
export default function ConnectSettingsPage() {
  const saved = useConnect((s) => s.saved);
  const addonQuestion = useAddonQuestion((s) => s.question);
  const link = useConnect((s) => s.link);
  const view = useConnect((s) => s.view);
  const [params] = useSearchParams();
  const navigate = useNavigate();
  const [paste, setPaste] = useState('');
  const [error, setError] = useState('');
  const [name, setName] = useState(saved.name);
  const [copied, setCopied] = useState(false);
  const [confirmReset, setConfirmReset] = useState(false);
  const [knocking, setKnocking] = useState(false);
  const [inviteChanged, setInviteChanged] = useState(false);

  /** An invite link: this browser knocks, and one of the other devices lets it in. */
  const knock = (text: string) => {
    setKnocking(true);
    setError('');
    void joinByInvite(text).then((joined) => {
      setKnocking(false);
      if (!joined) setError(lastLinkOutdated() ? 'This link no longer works. Make a new one on your other device.' : 'Nobody answered. Open NepTune on the device that made the link.');
    });
  };

  // A link from another device: straight in. This browser's other devices come along.
  useEffect(() => {
    const join = params.get('join');
    const invite = params.get('invite');
    if (!join && !invite) return;
    navigate('/settings/devices', { replace: true });
    if (join) void joinGroup(join);
    else knock(`opentune://connect/invite#${invite}`);
  }, [params, navigate]);

  // Links made and devices let in here are this tab's to handle.
  useEffect(takeConnect, []);

  // Every visit to this page has a group to show: made here if this is the first device.
  useEffect(() => {
    if (!saved.secret) void ensureGroup();
  }, [saved.secret]);

  // The code to scan: the group's, or once a group was left because its secret got out, an invite (made here, when shown).
  const [code, setCode] = useState<string | null>(null);
  useEffect(() => {
    let live = true;
    setCode(null);
    if (link) void codeLink().then((c) => { if (live) setCode(c); });
    return () => { live = false; };
  }, [link]);
  const qr = useMemo(() => (code ? renderSVG(code, { ecc: 'M', border: 0, pixelSize: 4, blackColor: '#000', whiteColor: '#fff' }) : null), [code]);

  const add = () => {
    if (/[#?&]invite=|^opentune:\/\/connect\/invite#/.test(paste.trim())) {
      setPaste('');
      return knock(paste.trim());
    }
    if (!ConnectGroup.parse(paste)) return setError('That isn’t a devices link. Copy it from NepTune on your phone: Settings › Link a device › Your devices.');
    setError('');
    // Refused (a group left because its secret got out): kept, with the notice saying why.
    void joinGroup(paste).then((ok) => { if (ok) setPaste(''); });
  };
  // An invite, not the group: one device, within an hour. The secret stays off the clipboard.
  const copy = () => {
    void newInvite().then((invite) => navigator.clipboard.writeText(invite.webLink)).then(() => {
      setCopied(true);
      setTimeout(() => setCopied(false), 1600);
    });
  };

  return (
    <div className={settingsUi.centered}>
      <PageHeader title="Your devices" back={{ to: '/settings', label: 'Settings' }} />
      <div className={settingsUi.body}>
        <p className="mx-4 mb-5 type-body-tall text-secondary">
          See what plays on your phone from here and control it, or move the music from one to the other. Only your own devices can read what they say to each other.
        </p>

        <section className={settingsUi.group}>
          <Toggle label="Connect to your devices" checked={saved.enabled} onChange={setEnabled} />
          <div className={`${settingsUi.controlRow} gap-3`}>
            <span className={settingsUi.rowText}>{isDesktop ? 'This computer’s name' : 'This browser’s name'}</span>
            <input
              className={`${field} max-w-60`}
              aria-label={isDesktop ? 'This computer’s name' : 'This browser’s name'}
              value={name}
              maxLength={40}
              onChange={(e) => setName(e.currentTarget.value)}
              onBlur={() => setDeviceName(name)}
              onKeyDown={(e) => { if (e.key === 'Enter') e.currentTarget.blur(); }}
            />
          </div>
        </section>

        <h3 className={settingsUi.sectionHeader}>Add your phone</h3>
        <section className={`${settingsUi.group} flex flex-wrap items-center gap-5 p-4`}>
          {qr && <div className="size-36 flex-none rounded-[16px] bg-white p-3" role="img" aria-label="QR code that adds a phone" dangerouslySetInnerHTML={{ __html: qr }} />}
          <div className="min-w-56 flex-1">
            <p className="type-body-emphasized text-primary">Scan this with your phone</p>
            <p className="mt-1 type-callout text-secondary">
              With the phone’s camera, or in NepTune: Settings › Link a device › In your browser › Your devices › Scan a code.
            </p>
            <button className={`${secondary} mt-3 inline-flex items-center gap-2`} onClick={copy} disabled={!link}>
              {copied ? <Check size={16} /> : <Copy size={16} />}
              {copied ? 'Copied' : 'Copy link'}
            </button>
            <p className="mt-2 type-callout text-secondary">A link lets one device in, within an hour, once you let it in here (keep {THIS} open).</p>
          </div>
        </section>

        <h3 className={settingsUi.sectionHeader}>Or paste a link from your phone</h3>
        <section className={`${settingsUi.group} p-4`}>
          <div className="flex gap-2">
            <input className={field} aria-label="Link from your phone" value={paste} placeholder="https://justshivv.github.io/Opentune/player/#/settings/devices?join=…" onChange={(e) => setPaste(e.currentTarget.value)} onKeyDown={(e) => { if (e.key === 'Enter') add(); }} />
            <button className={primary} onClick={add} disabled={!paste.trim()}>Add</button>
          </div>
          {knocking && <p className="mt-2 type-callout text-secondary">Waiting for your other device to let this one in…</p>}
          {error && <p className="mt-2 type-callout text-[var(--systemRed)]">{error}</p>}
        </section>

        <section className={`${settingsUi.group} mt-5`}>
          <Toggle
            label="Sync through my YouTube account"
            detail="Devices signed in to the same account join by themselves. Keeps a private, empty playlist named OpenTune Connect in your library."
            checked={saved.accountSync === true}
            onChange={setAccountSync}
          />
          {saved.accountSync === true && (
            <div className="px-4 py-3">
              <button className={secondary} onClick={() => void newAccountInvite().then(() => setInviteChanged(true))}>Change the account's invite</button>
              <p className="mt-2 type-callout text-secondary">
                {inviteChanged ? 'The account has a new invite' : 'If someone else may have seen the NepTune Connect playlist. Your devices stay connected; new ones need you to let them in either way.'}
              </p>
            </div>
          )}
          <Toggle
            label="Share plays between my devices"
            detail="Replay counts what you play on your phone too, and your phone counts what you play here. Plays are encrypted with your devices' key before they reach the relays."
            checked={saved.syncPlays}
            onChange={setSyncPlays}
          />
          <Toggle
            label="Sync audio add-ons"
            detail="Your devices keep the same add-ons, in the same order, turned on and off alike. Their addresses, with any keys in them, are encrypted with your devices' key before they reach the relays."
            checked={saved.syncAddons}
            onChange={setSyncAddons}
          />
        </section>
        {addonQuestion && (
          <section className={`${settingsUi.group} mt-3 p-4`}>
            <p className="type-body-emphasized text-primary">Which audio add-ons should your devices use?</p>
            <p className="mt-1 type-callout text-secondary">
              {`Add-ons on your other devices: ${addonQuestion.theirs}. On this one: ${addonQuestion.mine}. From now on, a change on one of them reaches the others.`}
              {addonQuestion.canCombine ? '' : " Together they'd be more than 20 add-ons, so they can't be combined."}
            </p>
            <div className="mt-3 flex flex-wrap gap-2">
              {addonQuestion.canCombine && <button className={primary} onClick={() => answerAddons('both')}>Combine both</button>}
              <button className={secondary} onClick={() => answerAddons('theirs')}>Use my other devices' add-ons</button>
              <button className={secondary} onClick={() => answerAddons('mine')}>Use this device's add-ons everywhere</button>
            </div>
          </section>
        )}

        <h3 className={settingsUi.sectionHeader}>Here now</h3>
        {view ? (
          <section className={settingsUi.group}>
            {[{ id: view.myId, name: `${saved.name || (isDesktop ? 'This computer' : 'This browser')} (${THIS})`, form: deviceForm(), line: null }, ...view.devices.map((d) => ({ id: d.id, name: d.name || 'Another device', form: d.form, line: doing(d) }))].map((d) => {
              const active = view.activeId === d.id;
              return (
                <button key={d.id} className={deviceRow} onClick={() => transferTo(d.id)} title={active ? 'Playing here' : 'Play here'}>
                  <span className={deviceTile}><DeviceIcon form={d.form} /></span>
                  <span className="min-w-0">
                    <span className={`block truncate type-body-emphasized ${active ? 'text-key' : 'text-primary'}`}>{d.name}</span>
                    <span className={`block truncate type-callout ${active ? 'text-key' : 'text-secondary'}`}>{d.line ?? (active ? 'Playing here' : 'Ready to play')}</span>
                  </span>
                  {active ? <AudioLines size={18} className="text-key" /> : <span />}
                </button>
              );
            })}
          </section>
        ) : null}
        {view && !view.devices.length && (
          <p className={settingsUi.footer}>{view.relays ? 'Open NepTune on your phone and it shows up here.' : 'Connecting…'}</p>
        )}

        <section className={`${settingsUi.group} mt-5 p-4`}>
          {confirmReset ? (
            <>
              <p className="type-body-emphasized text-primary">Disconnect all devices?</p>
              <p className="mt-1 type-callout text-secondary">Every other device stops seeing this one until you add it again.</p>
              <div className="mt-3 flex gap-2">
                <button className={primary} onClick={() => { void disconnectAll(); setConfirmReset(false); }}>Disconnect</button>
                <button className={secondary} onClick={() => setConfirmReset(false)}>Cancel</button>
              </div>
            </>
          ) : (
            <button className={secondary} onClick={() => setConfirmReset(true)}>Disconnect all devices</button>
          )}
        </section>
      </div>
    </div>
  );
}
