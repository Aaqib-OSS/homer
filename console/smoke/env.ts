/** The E2E stack's backend (`docker-compose.e2e.yml`) and the admin token of its fixture config, a test value. */
export const API_URL = process.env.SMOKE_API_URL ?? 'http://127.0.0.1:18080';
export const TOKEN = 'e2e-token-0123456789abcdef0123456789';
export const CONSOLE_URL = `http://127.0.0.1:${process.env.SMOKE_CONSOLE_PORT ?? '3100'}`;
