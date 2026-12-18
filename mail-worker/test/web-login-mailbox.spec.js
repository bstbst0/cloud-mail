import { afterEach, beforeEach, describe, expect, it } from 'vitest';
import { fetchMock } from 'cloudflare:test';
import { setup, request } from './fixtures';

// Regression coverage for the web (Vue) client login and mailbox flow against
// the synthetic schema shared with the loopback HTTP fixture. These legacy
// routes must keep working without ad-hoc per-test schema patching.
beforeEach(async () => { await setup(); fetchMock.activate(); fetchMock.disableNetConnect(); });
afterEach(() => { fetchMock.assertNoPendingInterceptors(); fetchMock.deactivate(); });

describe('Web client login and mailbox API', () => {
 it('serves websiteConfig without authentication', async () => {
  const config = await request('/setting/websiteConfig');
  expect(config.code).toBe(200);
  expect(config.data.domainList).toContain('@example.com');
 });

 it('logs in over the legacy route and reads user info and mailbox', async () => {
  const login = await request('/login', null, 'POST', { email: 'user1@example.com', password: 'fixture-password' });
  expect(login.code).toBe(200);
  const token = login.data.token;
  expect(typeof token).toBe('string');

  const info = await request('/my/loginUserInfo', token);
  expect(info.code).toBe(200);
  expect(info.data.email).toBe('user1@example.com');
  expect(info.data.permKeys).toContain('email:send');
  expect(info.data.account.accountId).toBe(1);
  expect(info.data.oauthBindings).toEqual([]);

  const list = await request('/email/list?accountId=1&allReceive=0&emailId=0&timeSort=0&size=20&type=0', token);
  expect(list.code).toBe(200);
  const subjects = list.data.list.map(row => row.subject);
  expect(subjects).toContain('Project sunrise');
  expect(subjects).toContain('Lunch agenda');
  expect(subjects).not.toContain('Other private subject');
 });

 it('rejects wrong passwords and missing tokens', async () => {
  expect((await request('/login', null, 'POST', { email: 'user1@example.com', password: 'wrong' })).code).not.toBe(200);
  expect((await request('/my/loginUserInfo')).code).toBe(401);
 });
});
