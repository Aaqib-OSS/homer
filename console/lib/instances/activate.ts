import type { Instance, InstanceMode } from './store';
import { instanceIdFromUrl, labelFromUrl } from './url';

/** The slice of the instances store {@link activateInstance} needs. */
export interface ActivatableInstances {
  instances: Instance[];
  upsertInstance: (instance: Instance) => void;
  setActiveInstance: (id: string) => void;
}

/**
 * Reuse a saved instance at `baseUrl` (including the seeded default) or mint
 * one, then make it active.
 */
export function activateInstance(
  store: ActivatableInstances,
  baseUrl: string,
  mode: InstanceMode,
): void {
  const existing = store.instances.find((i) => i.baseUrl === baseUrl);
  const id = existing?.id ?? instanceIdFromUrl(baseUrl);
  store.upsertInstance({ id, label: existing?.label ?? labelFromUrl(baseUrl), baseUrl, mode });
  store.setActiveInstance(id);
}
