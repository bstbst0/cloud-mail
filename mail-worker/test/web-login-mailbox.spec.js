import { afterEach, beforeEach, describe, expect, it } from 'vitest';
import { env, fetchMock } from 'cloudflare:test';
import { setup, request } from './fixtures';

// Regression coverage for the web (Vue) client login and mailbox flow against
// the synthetic schema shared with the loopback HTTP fixture. These legacy
// routes must keep working without ad-hoc per-test schema patching.
beforeEach(async () => { await setup(); fetchMock.activate(); fetchMock.disableNetConnect(); });
afterEach(() => { fetchMock.assertNoPendingInterceptors(); fetchMock.deactivate(); });

describe('Web client login and mailbox API', () => {
 it('matches initialized Web defaults and registration, passkey and OAuth constraints', async () => {
  await env.db.prepare('INSERT INTO setting DEFAULT VALUES').run();
  const defaults = await env.db.prepare('SELECT notice_title,notice_type,notice_width,notice_position,login_domain,login_opacity FROM setting').first();
  expect(defaults).toEqual({
   notice_title: 'Cloud Mail', notice_type: 'none', notice_width: 340,
   notice_position: 'top-right', login_domain: 0, login_opacity: 0.88
  });
  await env.db.prepare("INSERT INTO verify_record(ip) VALUES ('0123')").run();
  expect(await env.db.prepare('SELECT ip FROM verify_record').first('ip')).toBe('0123');
  await env.db.prepare('INSERT INTO oauth DEFAULT VALUES').run();
  expect(await env.db.prepare('SELECT platform FROM oauth').first('platform')).toBe(0);
  await env.db.prepare("INSERT INTO reg_key(code) VALUES ('Sample')").run();
  await expect(env.db.prepare("INSERT INTO reg_key(code) VALUES ('sample')").run()).rejects.toThrow(/UNIQUE/);
  const addPasskey = env.db.prepare("INSERT INTO user_passkey(user_id,credential_id,public_key) VALUES (?, 'sample', 'fixture')");
  await addPasskey.bind(1).run();
  await expect(addPasskey.bind(2).run()).rejects.toThrow(/UNIQUE/);
  const bindOAuth = env.db.prepare("INSERT INTO user_oauth(user_id,provider,external_id) VALUES (?, 'fixture', ?)");
  await bindOAuth.bind(1, 'first').run();
  await expect(bindOAuth.bind(1, 'second').run()).rejects.toThrow(/UNIQUE/);
  await expect(bindOAuth.bind(2, 'first').run()).rejects.toThrow(/UNIQUE/);
 });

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
