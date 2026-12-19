import { defineConfig, devices } from '@playwright/test';
import { API_URL, CONSOLE_URL, OIDC_API_URL } from './smoke/env';

const PLUGIN = '/plugins/smoke-html.js';

// Browser smoke of the production build (`npm run build` first) against a running backend; console/TESTING.md.
export default defineConfig({
  testDir: 'smoke',
  testMatch: '*.smoke.ts',
  forbidOnly: !!process.env.CI,
  retries: process.env.CI ? 1 : 0,
  workers: 1,
  reporter: process.env.CI ? [['list'], ['html', { open: 'never' }]] : 'list',
  use: {
    baseURL: CONSOLE_URL,
    trace: 'retain-on-failure',
  },
  projects: [{ name: 'chromium', use: { ...devices['Desktop Chrome'] } }],
  webServer: {
    command: `cp ../example/console-plugin-vanilla/plugin.js public${PLUGIN} && next start -H 127.0.0.1 -p ${new URL(CONSOLE_URL).port}`,
    url: `${CONSOLE_URL}/login`,
    reuseExistingServer: !process.env.CI,
    env: {
      CONSOLE_HOMER_API_URL: API_URL,
      CONSOLE_AUTH_ENABLED: 'true',
      CONSOLE_ALLOW_BEARER: 'true',
      CONSOLE_ALLOWED_API_ORIGINS: `${new URL(API_URL).origin},${new URL(OIDC_API_URL).origin}`,
      CONSOLE_PLUGINS: PLUGIN,
    },
  },
});
