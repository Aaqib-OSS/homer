import { expect, onTestFinished } from 'vitest';
import { setActiveToken } from '@/lib/instances/store';
import { fakeApi, type Routes } from './fake-api';
import { admin } from './fixtures';
import { TEST_TOKEN } from './runtime-config';

/**
 * `fakeApi(routes)` for a caller holding the bearer token, whom `GET /api/v1/auth/me` reports as an admin
 * unless `routes` answers that route itself. The test fails if any request matched no route.
 */
export function signedInApi(routes: Routes) {
  setActiveToken(TEST_TOKEN);
  const api = fakeApi({ 'GET /api/v1/auth/me': admin(), ...routes });
  onTestFinished(() => {
    expect(api.unhandled).toEqual([]);
  });
  return api;
}
