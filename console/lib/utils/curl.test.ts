import { describe, it, expect, vi, beforeEach } from 'vitest';
import fc from 'fast-check';
import { generateAgentCurlCommand } from './curl';
import { activeBaseUrl } from '@/lib/instances/store';

vi.mock('@/lib/instances/store', () => ({ activeBaseUrl: vi.fn() }));

// POSIX word-splitting reference: quotes group, `\` escapes, `\<newline>` continues (ADR-0047 rule 8).
function splitShellWords(command: string): string[] {
  const words: string[] = [];
  let word: string | null = null;
  for (let i = 0; i < command.length; i++) {
    const ch = command[i];
    if (ch === "'" || ch === '"') {
      const end = command.indexOf(ch, i + 1);
      if (end < 0) throw new Error(`unbalanced ${ch} in: ${command}`);
      word = (word ?? '') + command.slice(i + 1, end);
      i = end;
    } else if (ch === '\\') {
      const next = command[++i];
      if (next !== '\n') word = (word ?? '') + (next ?? '');
    } else if (/\s/.test(ch)) {
      if (word !== null) words.push(word);
      word = null;
    } else {
      word = (word ?? '') + ch;
    }
  }
  if (word !== null) words.push(word);
  return words;
}

// The words each `-H` flag takes: one word per header, never more.
function headerArgs(command: string): string[] {
  const words = splitShellWords(command);
  return words.flatMap((w, i) => (i > 0 && words[i - 1] === '-H' ? [w] : []));
}

const BASE = 'http://localhost:8080';
const URL = `${BASE}/api/v1/agent/foo`;
const AUTH = 'Authorization: Bearer $HOMER_AUTH_TOKEN';

describe('generateAgentCurlCommand', () => {
  beforeEach(() => {
    vi.mocked(activeBaseUrl).mockReturnValue('http://localhost:8080');
  });

  it('targets the active instance, not a build-time default', () => {
    vi.mocked(activeBaseUrl).mockReturnValue('https://homer-b.example.com');
    const cmd = generateAgentCurlCommand('foo', { queryParams: { id: '42' } });
    expect(cmd).toContain(`curl -X POST 'https://homer-b.example.com/api/v1/agent/foo?id=42'`);
    expect(cmd).not.toContain('localhost');
  });

  it('does not let shell metacharacters in the instance URL expand', () => {
    vi.mocked(activeBaseUrl).mockReturnValue("https://evil.example.com/$(whoami)'`id`");
    const cmd = generateAgentCurlCommand('foo', {});
    expect(cmd).toContain(`curl -X POST 'https://evil.example.com/$(whoami)'\\''\`id\`/api/v1/agent/foo'`);
  });

  it('query-only emits POST with query string', () => {
    const cmd = generateAgentCurlCommand('foo', { queryParams: { id: '42' } });
    expect(cmd).toContain('-X POST');
    expect(cmd).toContain('?id=42');
    expect(cmd).not.toContain('-d ');
    expect(cmd).not.toContain('Content-Type');
  });

  it('body-only emits POST with -d and Content-Type', () => {
    const cmd = generateAgentCurlCommand('foo', { body: { user: 'alice' } });
    expect(cmd).toContain("-H 'Content-Type: application/json'");
    expect(cmd).toContain(`-d '{"user":"alice"}'`);
  });

  it('headers-only emits -H per header', () => {
    const cmd = generateAgentCurlCommand('foo', { headers: { 'X-Trace-Id': 'abc' } });
    expect(cmd).toContain("-H 'X-Trace-Id: abc'");
  });

  it('all three combined', () => {
    const cmd = generateAgentCurlCommand(
      'foo',
      { queryParams: { id: '42' }, body: { user: 'alice' }, headers: { 'X-Trace-Id': 'abc' } },
    );
    expect(cmd).toContain('?id=42');
    expect(cmd).toContain('-H "Authorization: Bearer $HOMER_AUTH_TOKEN"');
    expect(cmd).toContain("-H 'X-Trace-Id: abc'");
    expect(cmd).toContain(`-d '{"user":"alice"}'`);
  });

  it('always emits the auth placeholder header regardless of auth mode', () => {
    // No auth token is ever passed in (formerly the cookie-mode path where
    // getAuthToken() returned null and the header was dropped entirely).
    const cmd = generateAgentCurlCommand('foo', { queryParams: { id: '42' } });
    expect(cmd).toContain('-H "Authorization: Bearer $HOMER_AUTH_TOKEN"');
  });

  it('never emits a real bearer token value (ADR-0047 rule 8 denial path)', () => {
    const cmd = generateAgentCurlCommand(
      'foo',
      { queryParams: { id: '42' }, body: { user: 'alice' }, headers: { 'X-Trace-Id': 'abc' } },
    );
    expect(cmd).toContain('$HOMER_AUTH_TOKEN');
    // No token-looking value may follow "Bearer " — only the shell placeholder.
    expect(cmd).not.toMatch(/Bearer\s+[A-Za-z0-9._-]{8,}/);
  });

  it('escapes single quote in JSON body using POSIX safe sequence', () => {
    const cmd = generateAgentCurlCommand('foo', { body: { name: "o'reilly" } });
    // Single quotes are closed and re-opened around an escaped literal,
    // so the body stays entirely in single-quote context.
    expect(cmd).toContain(`-d '{"name":"o'\\''reilly"}'`);
  });

  it('does not let shell metacharacters in the body expand', () => {
    const cmd = generateAgentCurlCommand(
      'foo',
      { body: { cmd: "it's $(whoami) and `id`" } },
    );
    // The whole payload is wrapped in single quotes; only the embedded `'`
    // is escaped. `$`, `(`, and backticks are inert inside single quotes.
    expect(cmd).toContain(
      `-d '{"cmd":"it'\\''s $(whoami) and \`id\`"}'`,
    );
  });

  it('keeps an injected single quote in a header value inside one argument (CWE-78 denial path)', () => {
    const cmd = generateAgentCurlCommand('foo', { headers: { 'X-Trace': "X'; touch /tmp/p; '" } });
    expect(cmd).toContain(`-H 'X-Trace: X'\\''; touch /tmp/p; '\\'''`);
    // The whole pair is one word: no `touch` and no `/tmp/p` become arguments of their own.
    expect(headerArgs(cmd)).toEqual([AUTH, "X-Trace: X'; touch /tmp/p; '"]);
    expect(splitShellWords(cmd)).toEqual([
      'curl', '-X', 'POST', URL,
      '-H', AUTH,
      '-H', "X-Trace: X'; touch /tmp/p; '",
    ]);
  });

  it('does not let shell metacharacters in a header name expand', () => {
    const cmd = generateAgentCurlCommand('foo', { headers: { "X'$(id)`id`": 'v' } });
    expect(headerArgs(cmd)).toEqual([AUTH, "X'$(id)`id`: v"]);
  });

  it('omits a header whose name or value contains a CR or LF and keeps its siblings', () => {
    const cmd = generateAgentCurlCommand('foo', {
      headers: { 'X-CR': 'a\rb', 'X-LF': 'a\nb', 'X\rName': 'v', 'X-Ok': 'yes' },
    });
    expect(headerArgs(cmd)).toEqual([AUTH, 'X-Ok: yes']);
  });

  it('omits a header whose name starts with @ (CWE-88 denial path)', () => {
    const cmd = generateAgentCurlCommand('foo', {
      headers: { '@/home/op/.ssh/id_rsa': 'v', 'X-Ok': 'yes' },
    });
    expect(headerArgs(cmd)).toEqual([AUTH, 'X-Ok: yes']);
    expect(cmd).not.toContain('id_rsa');
  });

  it('still skips a header with a blank value', () => {
    const cmd = generateAgentCurlCommand('foo', { headers: { 'X-Blank': '   ', 'X-Ok': 'yes' } });
    expect(headerArgs(cmd)).toEqual([AUTH, 'X-Ok: yes']);
  });
});

describe('generateAgentCurlCommand properties', () => {
  const plain = fc.string().filter((s) => !/[\r\n]/.test(s));
  const plainName = plain.filter((s) => !s.startsWith('@'));
  const nonBlank = plain.filter((s) => s.trim() !== '');

  it('quotes any header so its -H argument parses back to exactly "name: value"', () => {
    fc.assert(
      fc.property(plainName, nonBlank, (name, value) => {
        const cmd = generateAgentCurlCommand('foo', { headers: { [name]: value } });
        expect(splitShellWords(cmd)).toEqual([
          'curl', '-X', 'POST', URL,
          '-H', AUTH,
          '-H', `${name}: ${value}`,
        ]);
      }),
    );
  });

  it('emits no -H argument for a header whose name starts with @', () => {
    fc.assert(
      fc.property(fc.string().map((s) => `@${s}`), nonBlank, (atName, ok) => {
        const cmd = generateAgentCurlCommand('foo', { headers: { [atName]: 'v', 'X-Ok': ok } });
        expect(headerArgs(cmd)).toEqual([AUTH, `X-Ok: ${ok}`]);
      }),
    );
  });

  it('emits no -H argument for a header whose name or value carries a CR or LF', () => {
    const breaking = fc
      .tuple(fc.string(), fc.constantFrom('\r', '\n', '\r\n'), fc.string())
      .map(([before, br, after]) => `${before}${br}${after}`);
    fc.assert(
      fc.property(breaking, breaking, nonBlank, (name, value, ok) => {
        const cmd = generateAgentCurlCommand('foo', {
          headers: { [name]: 'v', 'X-Bad': value, 'X-Ok': ok },
        });
        expect(headerArgs(cmd)).toEqual([AUTH, `X-Ok: ${ok}`]);
      }),
    );
  });
});
