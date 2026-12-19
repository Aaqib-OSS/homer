import { describe, expect, it } from 'vitest';
import { isCspViolation } from './csp-violation';

const message = (type: string, text: string) => ({ type: () => type, text: () => text });

describe('isCspViolation', () => {
  it('accepts an error that reports a Content Security Policy violation', () => {
    expect(
      isCspViolation(
        message('error', "Refused to execute inline script because it violates the following Content Security Policy directive"),
      ),
    ).toBe(true);
  });

  it('rejects a CSP report that is not an error', () => {
    expect(isCspViolation(message('warning', 'Content Security Policy directive ignored'))).toBe(false);
  });

  it('rejects an error unrelated to CSP', () => {
    expect(isCspViolation(message('error', 'Failed to load resource: 404'))).toBe(false);
  });
});
