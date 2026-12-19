import { expect, test, type Page } from '@playwright/test';
import { failOnCspViolations } from './csp-guard';
import { CONSOLE_URL, OIDC_API_URL } from './env';

test.skip(new URL(CONSOLE_URL).port !== '3100', 'the SSO smoke needs console port 3100, the only returnTo origin app/e2e/fixtures/config-oidc allows (SMOKE_CONSOLE_PORT)');

failOnCspViolations();

async function signInWithSso(page: Page, username: string, groups: string[]) {
  await page.goto('/login');
  await page.getByRole('button', { name: 'Change instance endpoint' }).click();
  await page.getByLabel('Instance endpoint').fill(OIDC_API_URL);
  await page.getByRole('button', { name: 'Sign in with SSO' }).click();
  await page.locator('input[name="username"]').fill(username);
  await page.locator('textarea[name="claims"]').fill(JSON.stringify({ groups }));
  await page.getByRole('button', { name: 'Sign-in' }).click();
}

test('signs in with SSO and lands on the processes page', async ({ page }) => {
  const me = page.waitForResponse((r) => r.url() === `${OIDC_API_URL}/api/v1/auth/me` && r.status() === 200);
  await signInWithSso(page, 'alice', ['homer-smoke']);
  await expect(page).toHaveURL(/\/processes$/);
  await me;
});

test('a user outside the group sees the not-allowed message', async ({ page }) => {
  await signInWithSso(page, 'mallory', ['other']);
  await expect(page.getByText("Your account isn't allowed on this instance.")).toBeVisible();
  await expect(page).toHaveURL(/\/login(\?|$)/);
});
