import { describe, expect, it } from 'vitest';
import nextConfig from './next.config';

/** The headers `headers()` emits for one source, as a name → value map. */
async function headersFor(source: string): Promise<Map<string, string>> {
  const entry = (await nextConfig.headers!()).find((e) => e.source === source);
  if (!entry) throw new Error(`no headers entry for ${source}`);
  return new Map(entry.headers.map((h) => [h.key, h.value]));
}

describe('next.config security headers', () => {
  it('sends the static hardening headers on every route and asset', async () => {
    const headers = await headersFor('/:path*');

    expect(headers.get('X-Frame-Options')).toBe('DENY');
    expect(headers.get('X-Content-Type-Options')).toBe('nosniff');
    expect(headers.get('Referrer-Policy')).toBe('strict-origin-when-cross-origin');
    expect(headers.get('Cross-Origin-Opener-Policy')).toBe('same-origin');
  });

  it('denies the browser features the console never uses', async () => {
    const policy = (await headersFor('/:path*')).get('Permissions-Policy') ?? '';

    expect(policy).toContain('camera=()');
    expect(policy).toContain('microphone=()');
    expect(policy).toContain('geolocation=()');
    expect(policy).not.toContain('clipboard-write');
  });
});
