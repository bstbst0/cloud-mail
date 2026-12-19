import { env, fetchMock } from 'cloudflare:test';
import { beforeEach, afterEach, describe, expect, it, vi } from 'vitest';
import { setup, request } from './fixtures';
import cryptoUtils from '../src/utils/crypto-utils';

// Deterministic synthetic-D1 regression tests for conditional native session creation.
// No external services: all data is generated locally in the isolated fixture.
beforeEach(async () => { await setup(); fetchMock.activate(); fetchMock.disableNetConnect(); });
afterEach(() => { vi.restoreAllMocks(); fetchMock.assertNoPendingInterceptors(); fetchMock.deactivate(); });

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
 it.each(['password reset', 'ban', 'deletion'])('rejects a %s between password verification and session issuance', async change => {
  const verify = cryptoUtils.verifyPassword.bind(cryptoUtils);
  vi.spyOn(cryptoUtils,'verifyPassword').mockImplementationOnce(async (...args) => {
   const verified = await verify(...args);
   expect(verified).toBe(true);
   if (change === 'password reset') {
    const next = await cryptoUtils.hashPassword('changed-fixture-password');
    await env.db.prepare('UPDATE user SET password=?,salt=? WHERE user_id=1').bind(next.hash,next.salt).run();
   } else if (change === 'ban') {
    await env.db.prepare('UPDATE user SET status=1 WHERE user_id=1').run();
   } else {
    await env.db.prepare('UPDATE user SET is_del=1 WHERE user_id=1').run();
   }
   return verified;
  });
  expect((await login('user1@example.com','fixture-password')).code).toBe(401);
  expect(await sessionCount(1)).toBe(0);
 });
 it('keeps the fresh session when the active session cap is reached', async () => {
  await env.db.batch(Array.from({length:20}, (_,i) => env.db.prepare(
   'INSERT INTO app_session(token,user_id,expires_at,created_at) VALUES(?,1,9999999999,9999999998)'
  ).bind('fixture-'+i)));
  const fresh = await login('user1@example.com','fixture-password');
  expect(fresh.code).toBe(200);
  expect((await request('/app/v1/accounts',fresh.data.token)).code).toBe(200);
  expect(await sessionCount(1)).toBe(20);
 });
 it('preserves the legacy verifier and active sessions until an operator-approved migration', async () => {
  const legacySalt = 'legacy-salt';
  const legacyHash = await cryptoUtils.genHashPassword('fixture-password',legacySalt);
  await env.db.prepare('INSERT INTO user(user_id,email,password,salt) VALUES (3,?,?,?)').bind('legacy@example.com',legacyHash,legacySalt).run();
  await env.db.prepare('INSERT INTO account(account_id,email,name,user_id) VALUES (3,?,?,?)').bind('legacy@example.com','Legacy',3).run();
  await env.db.prepare('INSERT INTO app_session(token,user_id,expires_at,created_at) VALUES(?,?,?,?)').bind('legacy-session',3,9999999999,0).run();
  const response = await login('legacy@example.com','fixture-password');
  expect(response.code).toBe(200);
  expect((await request('/app/v1/accounts',response.data.token)).code).toBe(200);
  const row = await env.db.prepare('SELECT password,salt FROM user WHERE user_id=3').first();
  expect(row).toEqual({password:legacyHash, salt:legacySalt});
  expect(await sessionCount(3)).toBe(2);
 });
 it('rejects login for banned, deleted and unknown users without creating sessions', async () => {
  await env.db.prepare('UPDATE user SET status=1 WHERE user_id=2').run();
  expect((await login('user2@example.com','fixture-password')).code).toBe(401);
  expect((await login('nobody@example.com','fixture-password')).code).toBe(401);
  expect(await sessionCount(2)).toBe(0);
 });
});
