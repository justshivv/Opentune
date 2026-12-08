import type { VaultInfo } from '@opentune/shared/bridge';
import { useMutation, useQuery } from '@tanstack/react-query';
import { useEffect } from 'react';
import { getBridge } from '@/extension/bridge';
import { useExtension } from '@/extension/useExtension';
import { queryClient } from '@/lib/queryClient';

/**
 * Where the desktop app keeps sign-ins (web/desktop, vault.ts): sealed by the system's keyring,
 * or, on a Linux desktop without one, as the listener chooses. Until they choose, sign-ins are
 * kept in memory only and asked about here.
 */

const vaultQueryKey = ['desktop', 'vault'] as const;

export function useVault(): VaultInfo | null {
  const extension = useExtension();
  const bridge = extension.state === 'present' && extension.extension.info.capabilities.includes('desktop.vault') ? extension.extension.bridge : null;
  const query = useQuery({
    queryKey: vaultQueryKey,
    queryFn: () => bridge!.call('desktop.vault', {}),
    enabled: !!bridge,
    staleTime: Infinity,
  });
  useEffect(() => {
    if (!bridge) return;
    return bridge.subscribe((event) => {
      if (event.event === 'desktop.vault') queryClient.setQueryData(vaultQueryKey, event.data);
    });
  }, [bridge]);
  return query.data ?? null;
}

export function useChooseVault() {
  return useMutation({
    mutationFn: async (choice: 'plain' | 'session') => {
      const bridge = getBridge();
      if (!bridge) throw new Error('The desktop app is not answering');
      return bridge.call('desktop.chooseVault', { choice });
    },
    onSuccess: (info) => queryClient.setQueryData(vaultQueryKey, info),
  });
}

/** One line for Settings: where the sign-in is kept. */
export function vaultText(info: VaultInfo | null): string | null {
  if (!info) return null;
  switch (info.mode) {
    case 'keystore':
      return 'Sign-ins are sealed by this computer’s keyring.';
    case 'plain':
      return 'No keyring: sign-ins are kept in a file only your user can read.';
    case 'session':
      return 'No keyring: sign-ins last until NepTune quits.';
    case 'undecided':
      return 'No keyring: sign-ins last until NepTune quits, until you choose below.';
  }
}
