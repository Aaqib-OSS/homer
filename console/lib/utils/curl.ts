import { agentExecutionPath, type ExecuteAgentOptions } from '@/lib/api/client';
import { activeBaseUrl } from '@/lib/instances/store';

// Single-quotes a string for POSIX shell; an embedded `'` becomes `'\''`.
function shellSingleQuote(s: string): string {
  return `'${s.replace(/'/g, `'\\''`)}'`;
}

// A CR or LF would reach the request as an HTTP header injection via curl, so such a header is dropped
// (CWE-78, ADR-0047 rule 2).
function hasLineBreak(s: string): boolean {
  return /[\r\n]/.test(s);
}

export function generateAgentCurlCommand(
  agentName: string,
  opts: ExecuteAgentOptions,
): string {
  const url = `${activeBaseUrl()}${agentExecutionPath(agentName, opts.queryParams)}`;

  // The auth header stays double-quoted so bash expands $HOMER_AUTH_TOKEN at paste time;
  // the real token never enters generated text (ADR-0047 rule 7).
  const lines: string[] = [`curl -X POST ${shellSingleQuote(url)}`];
  lines.push('-H "Authorization: Bearer $HOMER_AUTH_TOKEN"');
  Object.entries(opts.headers ?? {}).forEach(([k, v]) => {
    // curl reads a -H argument starting with @ as a file of headers, so an @-named header is dropped too
    // (CWE-88, ADR-0047 rule 2).
    if (!v.trim() || k.startsWith('@') || hasLineBreak(k) || hasLineBreak(v)) return;
    lines.push(`-H ${shellSingleQuote(`${k}: ${v}`)}`);
  });

  const hasBody = opts.body && Object.keys(opts.body).length > 0;
  if (hasBody) {
    lines.push(`-H 'Content-Type: application/json'`);
    const json = JSON.stringify(opts.body);
    lines.push(`-d ${shellSingleQuote(json)}`);
  }

  return lines.join(' \\\n  ');
}

/**
 * Copies text to clipboard
 */
export async function copyToClipboard(text: string): Promise<boolean> {
  try {
    await navigator.clipboard.writeText(text);
    return true;
  } catch (error) {
    console.error('Failed to copy to clipboard:', error);
    return false;
  }
}
