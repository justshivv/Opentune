import { Download } from 'lucide-react';
import { Toggle } from '@/pages/IntegrationSettings';
import { settingsUi } from '@/pages/settingsStyles';
import { megabytes, updateText, useDesktopUpdate, useDesktopUpdateAction } from './updates';

/**
 * The desktop app's updates, in Settings → About: the version it runs, what's new, and the
 * one button that fits. It installs only what passed the app's signature and checksum
 * checks; anything else opens the release page in the browser.
 */
export function DesktopUpdateSection() {
  const state = useDesktopUpdate();
  const act = useDesktopUpdateAction();
  if (!state) return null;
  const busy = act.isPending;
  // Install what passed the checks; look again while there's nothing to install; nothing while it works.
  const button =
    state.step === 'available'
      ? state.installable
        ? { label: `Install${state.size ? ` (${megabytes(state.size)})` : ''}`, run: () => act.mutate({ method: 'desktop.installUpdate' }) }
        : null
      : state.step === 'idle' || state.step === 'current' || state.step === 'failed'
        ? { label: state.step === 'failed' ? 'Try again' : 'Check now', run: () => act.mutate({ method: 'desktop.checkUpdate' }) }
        : null;
  const page = state.step === 'available' && !state.installable ? state.page : undefined;
  const note = act.error instanceof Error ? act.error.message : state.note;
  const progress = state.step === 'downloading' && state.size ? Math.min(1, (state.received ?? 0) / state.size) : null;
  return (
    <>
      <section className={settingsUi.group}>
        <div className={settingsUi.integration}>
          <span className={settingsUi.integrationIcon} style={{ backgroundColor: '#3478f6' }}>
            <Download size={15} />
          </span>
          <span className={settingsUi.integrationName}>NepTune {state.current}</span>
          <span className={settingsUi.value}>
            <span role="status">{updateText(state)}</span>
            {button && (
              <button className={settingsUi.inlineButton} onClick={button.run} disabled={busy}>
                {button.label}
              </button>
            )}
            {page && (
              <a className={settingsUi.inlineButton} href={page} target="_blank" rel="noreferrer">
                Release page
              </a>
            )}
          </span>
        </div>
        {progress !== null && (
          <div className="mx-4 mb-3 h-1 overflow-hidden rounded-full bg-quaternary" aria-hidden>
            <div className="h-full rounded-full bg-key transition-[width] duration-300 ease-out" style={{ width: `${Math.round(progress * 100)}%` }} />
          </div>
        )}
        <Toggle
          label="Check for updates automatically"
          detail="When NepTune starts and every six hours. It asks GitHub for the newest release and sends nothing about you."
          checked={state.auto}
          onChange={(enabled) => act.mutate({ method: 'desktop.setAutoUpdate', enabled })}
        />
      </section>
      <p className={settingsUi.footer}>
        {note ? `${note} ` : ''}
        Updates install only after their signature and checksum match the key built into NepTune.
      </p>
    </>
  );
}
