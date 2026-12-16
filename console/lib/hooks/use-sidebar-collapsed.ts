'use client';

import { usePersistedFlag } from './use-persisted-flag';

/** localStorage key holding '1' while the sidebar is collapsed. */
const SIDEBAR_COLLAPSED_KEY = 'homer:sidebar-collapsed';

/** Sidebar collapse state, persisted in localStorage. */
export function useSidebarCollapsed(): {
  collapsed: boolean;
  toggle: () => void;
} {
  const { value: collapsed, toggle } = usePersistedFlag(SIDEBAR_COLLAPSED_KEY, '1', '0');
  return { collapsed, toggle };
}