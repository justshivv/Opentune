import type { TelegramChat, TelegramChatKind, TelegramInfo, TelegramSource } from '@opentune/shared/bridge';
import { useEffect, useMemo, useState, type FormEvent, type ReactNode } from 'react';
import { renderSVG } from 'uqr';
import { PageHeader } from '@/components/PageHeader';
import { PrefetchLink } from '@/components/PrefetchLink';
import { isDesktop } from '@/desktop/desktop';
import {
  telegramProblemText,
  useClearTelegramCache,
  useHasTelegram,
  useTelegram,
  useTelegramAction,
  useTelegramCacheSize,
  useTelegramChats,
} from '@/desktop/telegram';
import { useChooseVault, useVault, vaultText } from '@/desktop/vault';
import { PlainSkeleton } from '@/skeletons/PageSkeletons';
import { settingsUi } from './settingsStyles';

/**
 * Telegram in Settings (TelegramScreen on the phone), in the desktop app and in the browser: the
 * listener's own API ID and hash, signing in with a QR code or by phone, the chats music is read
 * from, and the cache. NepTune only reads: it never sends, marks anything read, or shows you
 * online. In the browser, Telegram's library (TDLib) is downloaded only once the keys are in.
 */

/** As the service checks them (@opentune/shared/telegram/auth validId, validHash). */
const validId = (text: string) => /^\d{1,10}$/.test(text.trim()) && Number(text.trim()) > 0 && Number(text.trim()) <= 2_147_483_647;
const validHash = (text: string) => /^[0-9a-f]{32}$/i.test(text.trim());

const LIMITS_MB = [512, 1024, 2048, 5120, 10240, 20480, 0];
const CLEAR_AFTER_DAYS = [0, 1, 7, 30, 90];

const limitText = (mb: number) => (mb === 0 ? 'No limit' : mb < 1024 ? `${mb} MB` : `${mb / 1024} GB`);
const daysText = (days: number) => (days === 0 ? 'Never' : days === 1 ? '1 day' : `${days} days`);
const sizeText = (bytes: number) =>
  bytes < 1024 * 1024 ? `${Math.round(bytes / 1024)} KB` : bytes < 1024 ** 3 ? `${(bytes / 1024 ** 2).toFixed(0)} MB` : `${(bytes / 1024 ** 3).toFixed(1)} GB`;

const KIND: Record<TelegramChatKind, string> = { saved: 'Saved Messages', private: 'Chat', group: 'Group', channel: 'Channel' };

const button = settingsUi.inlineButton;
const quietText = 'type-callout text-secondary';
/** Where things are kept, in this app's words. */
const HERE = isDesktop ? 'this computer' : 'this browser';

export default function TelegramSettingsPage() {
  const has = useHasTelegram();
  // Opening Telegram's settings starts it in the browser, if it was set up here.
  const info = useTelegram({ start: true });
  return (
    <div className={settingsUi.centered}>
      <PageHeader title="Telegram" back={{ to: '/settings', label: 'Settings' }} />
      <div className={settingsUi.body}>
        {has === null ? <PlainSkeleton /> : !has ? <p className={settingsUi.footer}>This version of NepTune doesn’t include Telegram.</p> : !info ? <PlainSkeleton /> : <Body info={info} />}
      </div>
    </div>
  );
}

function Body({ info }: { info: TelegramInfo }) {
  const state = info.state;
  return (
    <>
      {state.step === 'ready' ? <Ready info={info} /> : <SignIn info={info} />}
      {info.problem && (
        <p className={`${settingsUi.footer} text-red`} role="alert">
          {telegramProblemText(info.problem)}
        </p>
      )}
      <VaultChoice info={info} />
      {state.step !== 'keys' && state.step !== 'unavailable' && <KeysSection info={info} />}
    </>
  );
}

/** Before signing in: the keys, then a QR code or the phone number, a code and the password. */
function SignIn({ info }: { info: TelegramInfo }) {
  const state = info.state;
  const act = useTelegramAction();
  const busy = info.busy || act.isPending;
  switch (state.step) {
    case 'unavailable':
      return (
        <section className={settingsUi.group}>
          <div className={settingsUi.row}>
            <span className={settingsUi.rowText}>
              <span>Telegram isn’t available</span>
              <span className={settingsUi.rowDetail}>{state.reason}</span>
            </span>
          </div>
        </section>
      );
    case 'keys':
      return <KeysForm busy={busy} download={info.download ?? null} />;
    case 'starting':
    case 'signing-out':
      return (
        <section className={settingsUi.group}>
          <div className={settingsUi.row}>
            <span>
              {state.step === 'signing-out'
                ? 'Signing out…'
                : info.download?.loading
                  ? `Downloading Telegram’s library${info.download.bytes ? ` (${sizeText(info.download.bytes)})` : ''}…`
                  : 'Connecting to Telegram…'}
            </span>
          </div>
        </section>
      );
    case 'qr':
      return <QrStep link={state.link} busy={busy} />;
    case 'phone':
      return (
        <Field
          title="Your phone number"
          detail="With the country code, like +44 7700 900123. Telegram sends a code to your other Telegram apps or by SMS."
          placeholder="+44 7700 900123"
          inputMode="tel"
          autoComplete="tel"
          valid={(v) => v.replace(/\D/g, '').length >= 5}
          busy={busy}
          submit={(phone) => act.mutate({ method: 'telegram.submitPhone', phone })}
          after={
            <button className={button} onClick={() => act.mutate({ method: 'telegram.useQr' })} disabled={busy}>
              Use a QR code instead
            </button>
          }
        />
      );
    case 'code':
      return (
        <Field
          key="code"
          title="Enter the code"
          detail={state.viaTelegram ? 'Telegram sent it to your Telegram app on another device.' : 'Telegram sent it to your phone by SMS.'}
          placeholder={'0'.repeat(state.length || 5)}
          inputMode="numeric"
          autoComplete="one-time-code"
          valid={(v) => v.replace(/\D/g, '').length >= 3}
          busy={busy}
          submit={(code) => act.mutate({ method: 'telegram.submitCode', code })}
          after={
            <>
              {state.canResend && (
                <button className={button} onClick={() => act.mutate({ method: 'telegram.resendCode' })} disabled={busy}>
                  Send again{state.nextInSeconds > 0 ? ` (${state.nextInSeconds}s)` : ''}
                </button>
              )}
              <button className={button} onClick={() => act.mutate({ method: 'telegram.usePhone' })} disabled={busy}>
                Use another number
              </button>
            </>
          }
        />
      );
    case 'password':
      return (
        <Field
          key="password"
          title="Two-step verification"
          detail={state.hint ? `Your Telegram password. Hint: ${state.hint}` : 'Your Telegram password.'}
          placeholder="Password"
          type="password"
          autoComplete="current-password"
          valid={(v) => v.length > 0}
          busy={busy}
          trim={false}
          submit={(password) => act.mutate({ method: 'telegram.submitPassword', password })}
        />
      );
    case 'no-account':
    case 'finish-in-telegram':
      return (
        <section className={settingsUi.group}>
          <div className={settingsUi.row}>
            <span className={settingsUi.rowText}>
              <span>{state.step === 'no-account' ? 'No Telegram account' : 'Finish in Telegram'}</span>
              <span className={settingsUi.rowDetail}>
                {state.step === 'no-account'
                  ? 'This number has no Telegram account. NepTune doesn’t make one: sign up in Telegram first.'
                  : 'Telegram needs a step only its own apps can take. Sign in to Telegram there first, then come back.'}
              </span>
            </span>
            <button className={button} onClick={() => act.mutate({ method: 'telegram.usePhone' })} disabled={busy}>
              Start again
            </button>
          </div>
        </section>
      );
    case 'ready':
      return null;
  }
}

function KeysForm({ busy, download }: { busy: boolean; download: TelegramInfo['download'] }) {
  const act = useTelegramAction();
  const [apiId, setApiId] = useState('');
  const [apiHash, setApiHash] = useState('');
  const valid = validId(apiId) && validHash(apiHash);
  const submit = (e: FormEvent) => {
    e.preventDefault();
    if (valid) act.mutate({ method: 'telegram.connect', apiId: apiId.trim(), apiHash: apiHash.trim() });
  };
  return (
    <>
      <section className={settingsUi.group}>
        <div className={settingsUi.row}>
          <span className={settingsUi.rowText}>
            <span>Play music from your Telegram chats</span>
            <span className={settingsUi.rowDetail}>Songs in your Saved Messages, chats, groups and channels, in your library.</span>
          </span>
        </div>
      </section>
      <h2 className={settingsUi.sectionHeader}>Your API keys</h2>
      <form className={settingsUi.group} onSubmit={submit}>
        <label className={settingsUi.controlRow}>
          <span>api_id</span>
          <input
            className={settingsUi.input}
            inputMode="numeric"
            autoComplete="off"
            spellCheck={false}
            placeholder="1234567"
            value={apiId}
            onChange={(e) => setApiId(e.currentTarget.value)}
            aria-invalid={apiId !== '' && !validId(apiId)}
          />
        </label>
        <label className={settingsUi.controlRow}>
          <span>api_hash</span>
          <input
            className={settingsUi.input}
            type="password"
            autoComplete="off"
            spellCheck={false}
            placeholder="32 letters and numbers"
            value={apiHash}
            onChange={(e) => setApiHash(e.currentTarget.value)}
            aria-invalid={apiHash !== '' && !validHash(apiHash)}
          />
        </label>
        <div className={settingsUi.row}>
          <a className={settingsUi.inlineLink} href="https://my.telegram.org/apps" target="_blank" rel="noreferrer">
            Open my.telegram.org
          </a>
          <button type="submit" className={button} disabled={!valid || busy || act.isPending}>
            {download?.loading ? 'Downloading…' : 'Continue'}
          </button>
        </div>
      </form>
      <ol className={settingsUi.steps}>
        <li>Sign in at my.telegram.org with your phone number.</li>
        <li>Open API development tools and create an app. Any name works.</li>
        <li>Copy its api_id and api_hash here.</li>
      </ol>
      {download && (
        <p className={settingsUi.footer}>
          Telegram runs right here in your browser, with Telegram’s own library (TDLib). Continuing downloads it once
          {download.bytes ? `, about ${sizeText(download.bytes)}` : ''}; your browser keeps it for next time.
        </p>
      )}
      <p className={settingsUi.footer}>
        {isDesktop
          ? 'The keys are yours and stay on this computer, sealed by its keyring.'
          : 'The keys are yours and stay in this browser, encrypted with a key your browser keeps and won’t let out.'}{' '}
        NepTune only reads your chats: it never sends anything, never marks anything read, and never shows you online.
      </p>
    </>
  );
}

function QrStep({ link, busy }: { link: string; busy: boolean }) {
  const act = useTelegramAction();
  const qr = useMemo(() => renderSVG(link, { ecc: 'M', border: 0, pixelSize: 5, blackColor: '#000', whiteColor: '#fff' }), [link]);
  return (
    <>
      <section className={settingsUi.group}>
        <div className="flex flex-col items-center gap-4 px-4 py-5">
          <div className="grid size-[208px] place-items-center rounded-[18px] bg-white p-3.5">
            <div className="size-full [&>svg]:size-full" role="img" aria-label="QR code that signs NepTune in to Telegram" dangerouslySetInnerHTML={{ __html: qr }} />
          </div>
          <p className="type-title-3-emphasized">Scan with Telegram</p>
          <p className="max-w-[44ch] text-center type-body text-secondary text-pretty">
            On another device where Telegram is signed in: Settings › Devices › Link Desktop Device, then scan this code.
          </p>
        </div>
      </section>
      <div className="mx-4 mt-3 flex justify-end">
        <button className={button} onClick={() => act.mutate({ method: 'telegram.usePhone' })} disabled={busy}>
          Use phone number instead
        </button>
      </div>
    </>
  );
}

function Field({
  title,
  detail,
  placeholder,
  type = 'text',
  inputMode,
  autoComplete,
  valid,
  busy,
  trim = true,
  submit,
  after,
}: {
  title: string;
  detail: string;
  placeholder: string;
  type?: 'text' | 'password';
  inputMode?: 'tel' | 'numeric';
  autoComplete: string;
  valid: (value: string) => boolean;
  busy: boolean;
  trim?: boolean;
  submit: (value: string) => void;
  after?: ReactNode;
}) {
  const [value, setValue] = useState('');
  const ok = valid(trim ? value.trim() : value);
  return (
    <>
      <form
        className={settingsUi.group}
        onSubmit={(e) => {
          e.preventDefault();
          if (!ok || busy) return;
          submit(trim ? value.trim() : value);
          // A password isn't kept in the page once sent.
          if (type === 'password') setValue('');
        }}
      >
        <label className={settingsUi.controlRow}>
          <span className={settingsUi.rowText}>
            <span>{title}</span>
            <span className={settingsUi.rowDetail}>{detail}</span>
          </span>
          <input
            className={settingsUi.input}
            type={type}
            inputMode={inputMode}
            autoComplete={autoComplete}
            spellCheck={false}
            placeholder={placeholder}
            value={value}
            onChange={(e) => setValue(e.currentTarget.value)}
            autoFocus
          />
        </label>
        <div className={settingsUi.row}>
          <span />
          <button type="submit" className={button} disabled={!ok || busy}>
            {busy ? 'Checking…' : 'Continue'}
          </button>
        </div>
      </form>
      {after && <div className="mx-4 mt-3 flex flex-wrap justify-end gap-2">{after}</div>}
    </>
  );
}

/** Signed in: the account, the chats, reading them, and the cache. */
function Ready({ info }: { info: TelegramInfo }) {
  const act = useTelegramAction();
  const name = info.state.step === 'ready' ? info.state.name : '';
  const [picking, setPicking] = useState(info.sources.length === 0);
  return (
    <>
      <section className={settingsUi.group}>
        <div className={settingsUi.integrationPlain}>
          <span className={settingsUi.integrationName}>Account</span>
          <span className={settingsUi.value}>
            <span>{name || 'Signed in'}</span>
            <button className={button} onClick={() => act.mutate({ method: 'telegram.signOut' })} disabled={act.isPending}>
              Sign Out
            </button>
          </span>
        </div>
        {info.connection && info.connection !== 'ready' && (
          <div className={settingsUi.row}>
            <span className={quietText}>{info.connection === 'waiting-for-network' ? 'Waiting for the network…' : 'Connecting to Telegram…'}</span>
          </div>
        )}
      </section>

      <h2 className={settingsUi.sectionHeader}>Music from</h2>
      {picking ? <ChatPicker onDone={() => setPicking(false)} /> : <Sources info={info} onChoose={() => setPicking(true)} />}

      <CacheSection info={info} />
    </>
  );
}

function Sources({ info, onChoose }: { info: TelegramInfo; onChoose: () => void }) {
  const act = useTelegramAction();
  const progress = info.syncing;
  const last = info.lastSync;
  return (
    <>
      <section className={settingsUi.group}>
        {info.sources.map((s) => (
          <div key={s.chatId} className={settingsUi.row}>
            <span className={`${settingsUi.rowText} min-w-0`}>
              <span className="truncate">{s.title}</span>
              <span className={settingsUi.rowDetail}>{sourceText(s)}</span>
            </span>
          </div>
        ))}
        <div className={settingsUi.row}>
          <span className={quietText}>
            {progress
              ? `Reading ${progress.chat} (${progress.chatsDone + 1} of ${progress.chats}) · ${progress.newSongs} new`
              : `${info.songs.toLocaleString()} ${info.songs === 1 ? 'song' : 'songs'}${last && last.failed ? ` · ${last.failed} ${last.failed === 1 ? 'chat' : 'chats'} couldn’t be read` : ''}`}
          </span>
          <span className="flex flex-none gap-1">
            <button className={button} onClick={onChoose}>
              Choose chats
            </button>
            <button className={button} onClick={() => act.mutate({ method: 'telegram.sync', full: false })} disabled={!!progress || !info.sources.length}>
              Check now
            </button>
          </span>
        </div>
      </section>
      <p className={settingsUi.footer}>
        New songs posted in these chats appear as they arrive.{' '}
        <button className={settingsUi.inlineLink} onClick={() => act.mutate({ method: 'telegram.sync', full: true })} disabled={!!progress || !info.sources.length}>
          Read every chat again
        </button>{' '}
        to drop songs deleted while NepTune was closed. Your songs are in <PrefetchLink to="/telegram" className={settingsUi.inlineLink}>Library › Telegram</PrefetchLink>.
      </p>
    </>
  );
}

function sourceText(s: TelegramSource): string {
  const skipped = Object.entries(s.skipped);
  const unplayable = skipped.length
    ? ` · ${skipped.reduce((n, [, c]) => n + c, 0)} can’t play here (${skipped.map(([ext]) => ext.toUpperCase()).join(', ')})`
    : '';
  if (!s.scanned) return `${KIND[s.kind]} · not read to the end yet${unplayable}`;
  return `${KIND[s.kind]} · read ${new Date(s.syncedAt).toLocaleString(undefined, { dateStyle: 'medium', timeStyle: 'short' })}${unplayable}`;
}

function ChatPicker({ onDone }: { onDone: () => void }) {
  const chats = useTelegramChats(true);
  const act = useTelegramAction();
  const [picked, setPicked] = useState<Set<number> | null>(null);
  const [filter, setFilter] = useState('');
  useEffect(() => {
    if (chats.data && picked === null) setPicked(new Set(chats.data.filter((c) => c.picked).map((c) => c.id)));
  }, [chats.data, picked]);
  if (chats.isError) {
    return (
      <section className={settingsUi.group}>
        <div className={settingsUi.row}>
          <span className={quietText}>Couldn’t load your chats.</span>
          <button className={button} onClick={() => void chats.refetch()}>
            Try Again
          </button>
        </div>
      </section>
    );
  }
  if (!chats.data || !picked) {
    return (
      <section className={settingsUi.group}>
        <div className={settingsUi.row}>
          <span className={quietText}>Loading your chats…</span>
        </div>
      </section>
    );
  }
  const needle = filter.trim().toLowerCase();
  const shown: TelegramChat[] = chats.data.filter((c) => !needle || c.title.toLowerCase().includes(needle));
  const toggle = (id: number, on: boolean) => {
    const next = new Set(picked);
    if (on) next.add(id);
    else next.delete(id);
    setPicked(next);
  };
  return (
    <>
      <section className={settingsUi.group}>
        <div className={settingsUi.row}>
          <span className={settingsUi.rowText}>
            <span>Choose chats</span>
            <span className={settingsUi.rowDetail}>
              {picked.size === 1 ? '1 chosen' : `${picked.size} chosen`}. Secret chats aren’t listed.
            </span>
          </span>
          <input
            type="search"
            className={settingsUi.input}
            placeholder="Filter"
            aria-label="Filter chats"
            value={filter}
            onChange={(e) => setFilter(e.currentTarget.value)}
          />
        </div>
        <div className="max-h-[420px] overflow-y-auto">
          {shown.map((c) => (
            <label key={c.id} className={settingsUi.controlRow}>
              <span className={`${settingsUi.rowText} min-w-0`}>
                <span className="truncate">{c.title}</span>
                <span className={settingsUi.rowDetail}>{KIND[c.kind]}</span>
              </span>
              <input type="checkbox" className={settingsUi.switch} checked={picked.has(c.id)} onChange={(e) => toggle(c.id, e.currentTarget.checked)} />
            </label>
          ))}
          {!shown.length && (
            <div className={settingsUi.row}>
              <span className={quietText}>No chats match.</span>
            </div>
          )}
        </div>
        <div className={settingsUi.row}>
          <span />
          <span className="flex gap-1">
            <button className={button} onClick={onDone}>
              Cancel
            </button>
            <button
              className={button}
              disabled={act.isPending}
              onClick={() => act.mutate({ method: 'telegram.setSources', chatIds: [...picked] }, { onSuccess: onDone })}
            >
              Save
            </button>
          </span>
        </div>
      </section>
      <p className={settingsUi.footer}>Songs from a chat you take off are removed from your library. Nothing changes in Telegram.</p>
    </>
  );
}

function CacheSection({ info }: { info: TelegramInfo }) {
  const act = useTelegramAction();
  const size = useTelegramCacheSize(true);
  const clear = useClearTelegramCache();
  const cache = info.cache;
  return (
    <>
      <h2 className={settingsUi.sectionHeader}>Downloads</h2>
      <section className={settingsUi.group}>
        <label className={settingsUi.controlRow}>
          Storage limit
          <select
            className={settingsUi.select}
            value={cache.limitMb}
            onChange={(e) => act.mutate({ method: 'telegram.setCache', limitMb: Number(e.target.value), clearAfterDays: cache.clearAfterDays })}
          >
            {LIMITS_MB.map((mb) => (
              <option key={mb} value={mb}>
                {limitText(mb)}
              </option>
            ))}
          </select>
        </label>
        <label className={settingsUi.controlRow}>
          Clear songs not played for
          <select
            className={settingsUi.select}
            value={cache.clearAfterDays}
            onChange={(e) => act.mutate({ method: 'telegram.setCache', limitMb: cache.limitMb, clearAfterDays: Number(e.target.value) })}
          >
            {CLEAR_AFTER_DAYS.map((d) => (
              <option key={d} value={d}>
                {daysText(d)}
              </option>
            ))}
          </select>
        </label>
        <div className={settingsUi.row}>
          <span className={settingsUi.rowText}>
            <span>Clear cache now</span>
            <span className={settingsUi.rowDetail}>{size.data?.bytes != null ? `${sizeText(size.data.bytes)} in ${HERE}` : 'Checking…'}</span>
          </span>
          <button className={button} onClick={() => clear.mutate()} disabled={clear.isPending}>
            Clear
          </button>
        </div>
      </section>
      <p className={settingsUi.footer}>
        Songs download as they play and stay for next time, within the limit. The song playing and the ones queued are kept.
      </p>
    </>
  );
}

/** On a computer without a keyring: where sign-ins go, asked before the keys are kept anywhere. */
function VaultChoice({ info }: { info: TelegramInfo }) {
  const vault = useVault();
  const choose = useChooseVault();
  if (!vault) return null;
  if (vault.mode !== 'undecided') {
    return info.state.step === 'keys' ? null : <p className={settingsUi.footer}>{vaultText(vault)}</p>;
  }
  return (
    <>
      <h2 className={settingsUi.sectionHeader}>No keyring</h2>
      <section className={settingsUi.group}>
        <div className={settingsUi.row}>
          <span className={`${quietText} text-pretty`}>
            This computer has no keyring to seal your Telegram keys with. Keep them in a file only your user can read, or enter them again each time
            NepTune starts?
          </span>
        </div>
        <div className={settingsUi.row}>
          <span />
          <span className="flex gap-1">
            <button className={button} onClick={() => choose.mutate('session')} disabled={choose.isPending}>
              Enter each time
            </button>
            <button className={button} onClick={() => choose.mutate('plain')} disabled={choose.isPending}>
              Keep in a file
            </button>
          </span>
        </div>
      </section>
    </>
  );
}

/** Sign out keeps the keys; Forget Keys also takes them off this computer, with the songs read and the downloads. */
function KeysSection({ info }: { info: TelegramInfo }) {
  const act = useTelegramAction();
  const [sure, setSure] = useState(false);
  const signedIn = info.state.step === 'ready';
  return (
    <>
      <h2 className={settingsUi.sectionHeader}>API keys</h2>
      <section className={settingsUi.group}>
        <div className={settingsUi.row}>
          <span className={settingsUi.rowText}>
            <span>Forget keys</span>
            <span className={settingsUi.rowDetail}>
              {signedIn ? `Signs out, then removes your api_id, api_hash, songs and downloads from ${HERE}.` : `Removes your api_id, api_hash, songs and downloads from ${HERE}.`}
            </span>
          </span>
          {sure ? (
            <span className="flex flex-none gap-1">
              <button className={button} onClick={() => setSure(false)}>
                Cancel
              </button>
              <button className={`${button} text-red`} onClick={() => act.mutate({ method: 'telegram.forgetKeys' })} disabled={act.isPending}>
                Forget
              </button>
            </span>
          ) : (
            <button className={button} onClick={() => setSure(true)}>
              Forget Keys
            </button>
          )}
        </div>
      </section>
    </>
  );
}
