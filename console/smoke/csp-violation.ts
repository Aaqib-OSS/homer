/** The part of a Playwright console message the CSP guard reads. */
interface ConsoleMessageLike {
  type(): string;
  text(): string;
}

/** Whether a browser console message reports a Content-Security-Policy violation. */
export function isCspViolation(message: ConsoleMessageLike): boolean {
  return message.type() === 'error' && message.text().includes('Content Security Policy');
}
