import { expect, test, type Page } from '@playwright/test';
import { API_URL, TOKEN } from './env';

let processId: number;
let cspViolations: string[];

test.beforeAll(async ({ request }) => {
  const response = await request.post(`${API_URL}/api/v1/agent/echo?message=smoke`, {
    headers: { Authorization: `Bearer ${TOKEN}` },
  });
  expect(response.ok()).toBe(true);
  processId = (await response.json()).processId;
});

test.beforeEach(({ page }) => {
  cspViolations = [];
  page.on('console', (message) => {
    if (message.type() === 'error' && message.text().includes('Content Security Policy')) {
      cspViolations.push(message.text());
    }
  });
});

test.afterEach(() => {
  expect(cspViolations).toEqual([]);
});

async function signIn(page: Page) {
  await page.goto('/login');
  await page.getByLabel('Token').fill(TOKEN);
  await page.getByRole('button', { name: 'Login' }).click();
  await expect(page).toHaveURL(/\/processes$/);
}

async function expectNoncedCsp(page: Page, path: string) {
  const response = await page.goto(path);
  const csp = response?.headers()['content-security-policy'] ?? '';
  const nonce = /'nonce-([^']+)'/.exec(csp)?.[1];
  expect(nonce, path).toBeTruthy();
  expect(csp, path).toContain(`connect-src 'self' ${new URL(API_URL).origin}`);
  const nonced = await page.evaluate((n) => [...document.scripts].some((s) => s.nonce === n), nonce);
  expect(nonced, path).toBe(true);
}

test('every page carries a nonced CSP, and the inline config script holds its nonce', async ({ page }) => {
  await expectNoncedCsp(page, '/login');
  await signIn(page);
  for (const path of ['/processes', `/processes/${processId}`, '/pluginhtml']) {
    await expectNoncedCsp(page, path);
  }
});

test('a bearer sign-in reaches the process list with the started run', async ({ page }) => {
  await signIn(page);
  await expect(page.getByRole('link', { name: `Open process ${processId} details` })).toBeVisible();
});

test('the process detail page shows the run', async ({ page }) => {
  await signIn(page);
  await page.getByRole('link', { name: `Open process ${processId} details` }).click();
  await expect(page).toHaveURL(new RegExp(`/processes/${processId}$`));
  await expect(page.getByRole('heading', { name: `Process ${processId}` })).toBeVisible();
  await expect(page.getByText('Status Timeline')).toBeVisible();
  await expect(page.getByText('Executions', { exact: true })).toBeVisible();
});

test('a runtime plugin route mounts the plugin, which calls the API through the host client', async ({ page }) => {
  await signIn(page);
  await page.getByRole('link', { name: 'Plain HTML' }).click();
  await expect(page).toHaveURL(/\/pluginhtml$/);
  await expect(page.getByRole('heading', { name: 'Plain HTML' })).toBeVisible();
  await expect(page.getByRole('cell', { name: 'echo', exact: true })).toBeVisible();
});
