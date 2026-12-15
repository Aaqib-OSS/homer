'use client';

import { usePersistedFlag } from './use-persisted-flag';

/** localStorage key holding 'true' while a viewer wants every route at full weight. */
const SHOW_ALL_ROUTES_KEY = 'homer:show-all-routes';

/** The per-viewer "show all routes" choice, persisted in localStorage. */
export function useShowAllRoutes(): {
  showAllRoutes: boolean;
  toggle: () => void;
} {
  const { value: showAllRoutes, toggle } = usePersistedFlag(SHOW_ALL_ROUTES_KEY, 'true', 'false');
  return { showAllRoutes, toggle };
}