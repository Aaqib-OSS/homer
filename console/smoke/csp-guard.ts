import { expect, test } from '@playwright/test';

/** Registers hooks that fail each test of the calling file on any CSP violation its page logs. */
export function failOnCspViolations(): void {
  let cspViolations: string[] = [];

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
}
