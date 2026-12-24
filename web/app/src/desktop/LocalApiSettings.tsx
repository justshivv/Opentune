import { Code2 } from 'lucide-react';
import { useEffect, useState } from 'react';
import { Toggle } from '@/pages/IntegrationSettings';
import { settingsUi } from '@/pages/settingsStyles';
import { copyLocalApiToken, useLocalApi, useLocalApiAction } from './localApi';

const MIN_PORT = 1024;
const MAX_PORT = 65535;

/**
 * Local API in the desktop app's Settings: opt-in HTTP control API bound strictly to 127.0.0.1
 * with a sealed Bearer token for MCP servers, scripts, and voice assistants.
 */
export function LocalApiSection() {
  const state = useLocalApi();
  const act = useLocalApiAction();
  const [portDraft, setPortDraft] = useState('27842');
  const [copiedToken, setCopiedToken] = useState(false);
  const [copiedUrl, setCopiedUrl] = useState(false);

  useEffect(() => {
    if (state) setPortDraft(String(state.port));
  }, [state?.port]);

  if (!state) return null;

  const parsedPort = Number.parseInt(portDraft.trim(), 10);
  const portValid = Number.isInteger(parsedPort) && parsedPort >= MIN_PORT && parsedPort <= MAX_PORT;
  const activePort = state.boundPort ?? state.port;
  const endpoint = `http://127.0.0.1:${activePort}`;
  const statusText = !state.enabled ? 'Off' : state.error ? 'Error' : state.boundPort ? `127.0.0.1:${state.boundPort}` : 'Starting…';

  return (
    <>
      <section className={`${settingsUi.group} mt-3`}>
        <div className={settingsUi.integration}>
          <span className={settingsUi.integrationIcon} style={{ backgroundColor: '#2fa84f' }}>
            <Code2 size={15} />
          </span>
          <span className={settingsUi.integrationName}>Local API</span>
          <span className={settingsUi.value}>
            <span>{statusText}</span>
          </span>
        </div>
        <Toggle
          label="Enable local control API"
          detail="Allows local MCP servers, scripts and voice assistants on this computer to search, play, queue and control music."
          checked={state.enabled}
          onChange={(enabled) => act.mutate({ method: 'desktop.localApiSetEnabled', enabled })}
        />
        {state.enabled && (
          <>
            <form
              className={settingsUi.controlRow}
              onSubmit={(e) => {
                e.preventDefault();
                if (portValid && parsedPort !== state.port) act.mutate({ method: 'desktop.localApiSetPort', port: parsedPort });
              }}
            >
              <span className={settingsUi.rowText}>
                <span>Port</span>
                <span className={settingsUi.rowDetail}>
                  {portValid ? `Listens strictly on 127.0.0.1:${parsedPort}` : `Choose a port from ${MIN_PORT} to ${MAX_PORT}.`}
                </span>
              </span>
              <span className="flex items-center gap-2">
                <input
                  className={settingsUi.input}
                  inputMode="numeric"
                  style={{ width: '96px' }}
                  value={portDraft}
                  onChange={(e) => setPortDraft(e.currentTarget.value.replace(/\D/g, '').slice(0, 5))}
                  aria-invalid={!portValid}
                />
                <button type="submit" className={settingsUi.inlineButton} disabled={!portValid || parsedPort === state.port || act.isPending}>
                  Save
                </button>
              </span>
            </form>
            <div className={settingsUi.controlRow}>
              <span className={settingsUi.rowText}>
                <span>Bearer token</span>
                <span className={settingsUi.rowDetail}>{state.tokenPreview ?? 'Not generated yet'}</span>
              </span>
              <span className="flex flex-wrap items-center justify-end gap-2">
                <button
                  type="button"
                  className={settingsUi.inlineButton}
                  disabled={!state.tokenPreview}
                  onClick={() => {
                    void copyLocalApiToken().then((ok) => {
                      if (ok) {
                        setCopiedToken(true);
                        setTimeout(() => setCopiedToken(false), 2500);
                      }
                    });
                  }}
                >
                  {copiedToken ? 'Copied' : 'Copy token'}
                </button>
                <button
                  type="button"
                  className={settingsUi.inlineButton}
                  onClick={() => {
                    void navigator.clipboard.writeText(endpoint).then(() => {
                      setCopiedUrl(true);
                      setTimeout(() => setCopiedUrl(false), 2500);
                    });
                  }}
                >
                  {copiedUrl ? 'Copied' : 'Copy URL'}
                </button>
                <button
                  type="button"
                  className={settingsUi.inlineButton}
                  disabled={act.isPending}
                  onClick={() => {
                    setCopiedToken(false);
                    act.mutate({ method: 'desktop.localApiRegenerateToken' });
                  }}
                >
                  Regenerate
                </button>
              </span>
            </div>
          </>
        )}
      </section>
      <p className={settingsUi.footer}>
        {state.error ? `${state.error} ` : ''}
        Off by default. Binds only to 127.0.0.1, requires Authorization: Bearer token, and rejects cross-origin browser requests.
      </p>
    </>
  );
}
