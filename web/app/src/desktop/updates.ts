import type { DesktopUpdateState } from '@opentune/shared/bridge';
import { useMutation, useQuery } from '@tanstack/react-query';
import { useEffect, useRef } from 'react';
import { toast } from '@/components/toastStore';
import { getBridge } from '@/extension/bridge';
import { useExtension } from '@/extension/useExtension';
import { queryClient } from '@/lib/queryClient';

/**
 * The desktop app's own updates (web/desktop/src/main/updates.ts finds, checks and installs
 * them; docs/desktop-updates.md): their state for Settings, and a one-time note when a new
 * version turns up.
 */

const updateQueryKey = ['desktop', 'update'] as const;

function useUpdateBridge() {
  const extension = useExtension();
  return extension.state === 'present' && extension.extension.info.capabilities.includes('desktop.update') ? extension.extension.bridge : null;
}

export function useDesktopUpdate(): DesktopUpdateState | null {
  const bridge = useUpdateBridge();
  const query = useQuery({
    queryKey: updateQueryKey,
    queryFn: () => bridge!.call('desktop.update', {}),
    enabled: !!bridge,
    staleTime: 60_000,
  });
  useEffect(() => {
    if (!bridge) return;
    return bridge.subscribe((event) => {
      if (event.event === 'desktop.update') queryClient.setQueryData(updateQueryKey, event.data);
    });
  }, [bridge]);
  return query.data ?? null;
}

type UpdateCall = { method: 'desktop.checkUpdate' } | { method: 'desktop.installUpdate' } | { method: 'desktop.setAutoUpdate'; enabled: boolean };

export function useDesktopUpdateAction() {
  return useMutation({
    mutationFn: async (call: UpdateCall): Promise<DesktopUpdateState> => {
      const bridge = getBridge();
      if (!bridge) throw new Error('The desktop app is not answering');
      return call.method === 'desktop.setAutoUpdate' ? bridge.call(call.method, { enabled: call.enabled })
        // The answer comes once the installer is downloaded, which the app itself gives half an hour.
        : bridge.call(call.method, {}, { timeoutMs: call.method === 'desktop.installUpdate' ? 35 * 60_000 : 90_000 });
    },
    onSuccess: (state) => queryClient.setQueryData(updateQueryKey, state),
  });
}

export function megabytes(bytes: number): string {
  return `${(bytes / (1024 * 1024)).toFixed(bytes < 10 * 1024 * 1024 ? 1 : 0)} MB`;
}

/** One line for Settings. */
export function updateText(state: DesktopUpdateState | null): string {
  if (!state) return 'Checking…';
  switch (state.step) {
    case 'checking':
      return 'Checking…';
    case 'current':
      return 'Up to date';
    case 'available':
      return `Version ${state.latest} is out`;
    case 'downloading':
      return state.size ? `Downloading ${megabytes(state.received ?? 0)} of ${megabytes(state.size)}` : 'Downloading…';
    case 'opened':
      return `Installing ${state.latest}`;
    case 'failed':
      return 'Couldn’t check';
    default:
      return state.auto ? 'Checks by itself' : 'Not checked yet';
  }
}

/** Mounted once in the shell: says so, once per version, when a new one turns up. */
export function useUpdateAnnouncer(): void {
  const state = useDesktopUpdate();
  const told = useRef<string | null>(null);
  const latest = state?.step === 'available' ? (state.latest ?? null) : null;
  useEffect(() => {
    if (!latest || told.current === latest) return;
    told.current = latest;
    toast(`NepTune ${latest} is out. Update it from Settings, About.`);
  }, [latest]);
}
