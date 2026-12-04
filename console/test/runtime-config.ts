/** The backend origin and bearer token the integration suites sign in with. */
export const API_ORIGIN = 'http://homer.test';
export const TEST_TOKEN = 'test-token';

/** Turns bearer auth on as the root layout injects it; must run before `lib/config/app-config` first loads. */
export function injectBearerConfig(): void {
  Object.assign(window, { __HOMER_CONFIG__: { apiBaseUrl: API_ORIGIN, authEnabled: true, authMode: 'bearer' } });
}
