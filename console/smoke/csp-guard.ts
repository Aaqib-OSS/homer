import { expect, test } from '@playwright/test';
import { isCspViolation } from './csp-violation';

/** Registers hooks that fail each test of the calling file on any CSP violation its page logs. */
export function failOnCspViolations(): void {
  let cspViolations: string[] = [];

  test.beforeEach(({ page }) => {
    cspViolations = [];
    page.on('console', (message) => {
      if (isCspViolation(message)) cspViolations.push(message.text());
    });
  });

  test.afterEach(() => {
    expect(cspViolations).toEqual([]);
  });
}
