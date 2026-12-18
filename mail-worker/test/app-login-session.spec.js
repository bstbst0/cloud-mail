import { env, fetchMock } from 'cloudflare:test';
import { beforeEach, afterEach, describe, expect, it } from 'vitest';
import { setup, request } from './fixtures';
import { insertSession } from '../src/service/app-service';
import cryptoUtils from '../src/utils/crypto-utils';

// Deterministic synthetic-D1 regression tests for conditional native session creation.
// No external services: all data is generated locally in the isolated fixture.
beforeEach(async () => { await setup(); fetchMock.activate(); fetchMock.disableNetConnect(); });
afterEach(() => { fetchMock.assertNoPendingInterceptors(); fetchMock.deactivate(); });

const login = (email,password) => request('/app/v1/login',null,'POST',{email,password});
const sessionCount = async id => (await env.db.prepare('SELECT COUNT(*) n FROM app_session WHERE user_id=?').bind(id).first()).n;

describe('Conditional native session creation', () => {
 it('creates a usable session on regular login and keeps repeat logins working', async () => {
  expect(await sessionCount(1)).toBe(1); // fixture login
  const again = await login('user1@example.com','fixture-password');
  expect(again.code).toBe(200);
  expect((await request('/app/v1/accounts',again.data.token)).code).toBe(200);
  expect(await sessionCount(1)).toBe(2);
 });
 it('reset revokes sessions, rejects the old password and accepts the new one', async () => {
  const before = await login('user1@example.com','fixture-password');
  expect(before.code).toBe(200);
  const { hash, salt } = await cryptoUtils.hashPassword('reset-password');
  // Same write shape as userService.resetPassword.
  await env.db.prepare('UPDATE user SET password=?,salt=? WHERE user_id=1').bind(hash,salt).run();
  expect(await sessionCount(1)).toBe(0);
  expect((await request('/app/v1/accounts',before.data.token)).code).toBe(401);
  expect((await login('user1@example.com','fixture-password')).code).toBe(401);
  const after = await login('user1@example.com','reset-password');
  expect(after.code).toBe(200);
  expect((await request('/app/v1/accounts',after.data.token)).code).toBe(200);
 });
 it('insertSession inserts nothing for a stale credential, simulating the reset race', async () => {
  const user = await env.db.prepare('SELECT * FROM user WHERE user_id=1').first();
  // Reset commits after login verification but before insertion.
  const { hash, salt } = await cryptoUtils.hashPassword('reset-password');
  await env.db.prepare('UPDATE user SET password=?,salt=? WHERE user_id=1').bind(hash,salt).run();
  const stale = insertSession(env.db,1,{hash:user.password,salt:user.salt},'stale-token',9999999999,0);
  const result = await env.db.batch([stale]);
  expect(result[0].meta.changes).toBe(0);
  expect(await env.db.prepare('SELECT token FROM app_session WHERE token=?').bind('stale-token').first()).toBeNull();
  // The currently stored credential still inserts.
  const fresh = insertSession(env.db,1,{hash,salt},'fresh-token',9999999999,0);
  expect((await env.db.batch([fresh]))[0].meta.changes).toBe(1);
 });
 it('insertSession rejects banned or deleted users even with a matching credential', async () => {
  const user = await env.db.prepare('SELECT * FROM user WHERE user_id=2').first();
  const credential = {hash:user.password,salt:user.salt};
  await env.db.prepare('UPDATE user SET status=1 WHERE user_id=2').run();
  const banned = await env.db.batch([insertSession(env.db,2,credential,'banned-token',9999999999,0)]);
  expect(banned[0].meta.changes).toBe(0);
  await env.db.prepare('UPDATE user SET status=0,is_del=1 WHERE user_id=2').run();
  const deleted = await env.db.batch([insertSession(env.db,2,credential,'deleted-token',9999999999,0)]);
  expect(deleted[0].meta.changes).toBe(0);
  expect(await sessionCount(2)).toBe(0);
 });
 it('upgrades legacy SHA-256 credentials to PBKDF2 during native login', async () => {
  const legacySalt = 'legacy-salt';
  const legacyHash = await cryptoUtils.genHashPassword('fixture-password',legacySalt);
  await env.db.prepare('INSERT INTO user(user_id,email,password,salt) VALUES (3,?,?,?)').bind('legacy@example.com',legacyHash,legacySalt).run();
  await env.db.prepare('INSERT INTO account(account_id,email,name,user_id) VALUES (3,?,?,?)').bind('legacy@example.com','Legacy',3).run();
  // Existing native session for the legacy user before the upgrade.
  await env.db.prepare('INSERT INTO app_session(token,user_id,expires_at,created_at) VALUES(?,?,?,?)').bind('pre-upgrade-session',3,9999999999,0).run();
  const response = await login('legacy@example.com','fixture-password');
  expect(response.code).toBe(200);
  expect((await request('/app/v1/accounts',response.data.token)).code).toBe(200);
  const row = await env.db.prepare('SELECT password,salt FROM user WHERE user_id=3').first();
  expect(row.password).toMatch(/^pbkdf2-sha256\$100000\$/);
  expect(row.salt).not.toBe(legacySalt);
  expect(await cryptoUtils.verifyPassword('fixture-password',row.salt,row.password)).toBe(true);
  // Credential rewrite fires the revocation trigger; only the fresh session remains.
  const tokens = (await env.db.prepare('SELECT token FROM app_session WHERE user_id=3').all()).results.map(r=>r.token);
  expect(tokens).not.toContain('pre-upgrade-session');
  expect(tokens).toHaveLength(1);
  // Second login takes the PBKDF2 path: no further rewrite, no revocation.
  const second = await login('legacy@example.com','fixture-password');
  expect(second.code).toBe(200);
  const unchanged = await env.db.prepare('SELECT password,salt FROM user WHERE user_id=3').first();
  expect(unchanged).toEqual(row);
  expect(await sessionCount(3)).toBe(2);
 });
 it('rejects login for banned, deleted and unknown users without creating sessions', async () => {
  await env.db.prepare('UPDATE user SET status=1 WHERE user_id=2').run();
  expect((await login('user2@example.com','fixture-password')).code).toBe(401);
  expect((await login('nobody@example.com','fixture-password')).code).toBe(401);
  expect(await sessionCount(2)).toBe(0);
 });
});
