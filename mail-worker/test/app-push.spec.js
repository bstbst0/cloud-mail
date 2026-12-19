import { env, fetchMock, createExecutionContext, waitOnExecutionContext } from 'cloudflare:test';
import { beforeEach, afterEach, describe, expect, it } from 'vitest';
import { setup, request, legacyToken } from './fixtures';
import worker from '../src/index';

let tokens;
let originalServiceAccount;

const TOKEN_1 = 'fcm-device-token-user1-abcdefghijklmnopqrstuvwxyz012345';
const TOKEN_2 = 'fcm-device-token-user2-abcdefghijklmnopqrstuvwxyz012345';
const TOKEN_ROTATED = 'fcm-device-token-rotated-abcdefghijklmnopqrstuvwxyz9876';

function arrayBufferToPem(buffer) {
	const bytes = new Uint8Array(buffer);
	let binary = '';
	for (let i = 0; i < bytes.length; i++) binary += String.fromCharCode(bytes[i]);
	const b64 = btoa(binary).match(/.{1,64}/g).join('\n');
	return `-----BEGIN PRIVATE KEY-----\n${b64}\n-----END PRIVATE KEY-----`;
}

async function createTestServiceAccount(projectId = 'test-proj') {
	const keyPair = await crypto.subtle.generateKey(
		{ name: 'RSASSA-PKCS1-v1_5', modulusLength: 2048, publicExponent: new Uint8Array([1, 0, 1]), hash: 'SHA-256' },
		true,
		['sign', 'verify']
	);
	const pkcs8 = await crypto.subtle.exportKey('pkcs8', keyPair.privateKey);
	return JSON.stringify({
		project_id: projectId,
		client_email: 'mail-push@test-proj.iam.gserviceaccount.com',
		private_key: arrayBufferToPem(pkcs8),
		token_uri: 'https://oauth2.googleapis.com/token',
	});
}

async function countTokens(userId) {
	const sql = userId
		? env.db.prepare('SELECT COUNT(*) AS n FROM app_push_token WHERE user_id = ?').bind(userId)
		: env.db.prepare('SELECT COUNT(*) AS n FROM app_push_token');
	return (await sql.first()).n;
}

beforeEach(async () => {
	originalServiceAccount = env.FCM_SERVICE_ACCOUNT;
	delete env.FCM_SERVICE_ACCOUNT;
	tokens = await setup();
	fetchMock.activate();
	fetchMock.disableNetConnect();
});

afterEach(() => {
	if (originalServiceAccount === undefined) delete env.FCM_SERVICE_ACCOUNT;
	else env.FCM_SERVICE_ACCOUNT = originalServiceAccount;
	fetchMock.assertNoPendingInterceptors();
	fetchMock.deactivate();
});

describe('Native FCM push token lifecycle and wake-up delivery', () => {
	it('requires native app session, validates token format, rotates per session and rebinds across users', async () => {
		expect((await request('/app/v1/push/fcm', null, 'PUT', { token: TOKEN_1 })).httpStatus).toBe(401);
		const legacy = await legacyToken(1);
		expect((await request('/app/v1/push/fcm', legacy, 'PUT', { token: TOKEN_1 })).httpStatus).toBe(403);
		expect((await request('/app/v1/push/fcm', legacy, 'DELETE', {})).httpStatus).toBe(403);
		expect((await request('/app/v1/push/fcm', tokens[1], 'PUT', { token: 'short' })).httpStatus).toBe(400);
		expect((await request('/app/v1/push/fcm', tokens[1], 'PUT', { token: 'bad token with spaces !!!!!!' })).httpStatus).toBe(400);

		expect((await request('/app/v1/push/fcm', tokens[1], 'PUT', { token: TOKEN_1 })).code).toBe(200);
		expect(await countTokens(1)).toBe(1);

		// Rotation replaces old token on the same session
		expect((await request('/app/v1/push/fcm', tokens[1], 'PUT', { token: TOKEN_ROTATED })).code).toBe(200);
		expect(await countTokens(1)).toBe(1);
		expect((await env.db.prepare('SELECT token FROM app_push_token WHERE user_id = 1').first()).token).toBe(TOKEN_ROTATED);

		// Same device token signed in under another user rebinds atomically
		expect((await request('/app/v1/push/fcm', tokens[2], 'PUT', { token: TOKEN_ROTATED })).code).toBe(200);
		expect(await countTokens(1)).toBe(0);
		expect(await countTokens(2)).toBe(1);

		// Unregister removes only the caller's session token
		expect((await request('/app/v1/push/fcm', tokens[2], 'DELETE', {})).code).toBe(200);
		expect(await countTokens()).toBe(0);
	});

	it('rate limits repeated push token registration requests', async () => {
		let last;
		for (let i = 0; i < 61; i++) {
			last = await request('/app/v1/push/fcm', tokens[1], 'PUT', { token: TOKEN_1 });
		}
		expect(last.httpStatus).toBe(429);
	});

	it('cleans up tokens on logout, session revocation, password change and ban via triggers', async () => {
		const secondLogin = await request('/app/v1/login', null, 'POST', { email: 'user1@example.com', password: 'fixture-password' });
		expect((await request('/app/v1/push/fcm', tokens[1], 'PUT', { token: TOKEN_1 })).code).toBe(200);
		expect((await request('/app/v1/push/fcm', secondLogin.data.token, 'PUT', { token: TOKEN_2 })).code).toBe(200);
		expect(await countTokens(1)).toBe(2);

		// Logout removes only current session token
		expect((await request('/app/v1/logout', tokens[1], 'DELETE')).code).toBe(200);
		expect(await countTokens(1)).toBe(1);

		// Session delete removes remaining token
		const sessions = (await request('/app/v1/sessions', secondLogin.data.token)).data;
		expect((await request(`/app/v1/sessions/${sessions[0].id}`, secondLogin.data.token, 'DELETE')).code).toBe(200);
		expect(await countTokens(1)).toBe(0);

		// Re-register under user1 and user2 to test user revoke trigger
		const relogin = await request('/app/v1/login', null, 'POST', { email: 'user1@example.com', password: 'fixture-password' });
		expect((await request('/app/v1/push/fcm', relogin.data.token, 'PUT', { token: TOKEN_1 })).code).toBe(200);
		expect((await request('/app/v1/push/fcm', tokens[2], 'PUT', { token: TOKEN_2 })).code).toBe(200);
		await env.db.prepare("UPDATE user SET password = 'changed-password' WHERE user_id = 1").run();
		expect(await countTokens(1)).toBe(0);
		expect(await countTokens(2)).toBe(1);
		await env.db.prepare('UPDATE user SET status = 1 WHERE user_id = 2').run();
		expect(await countTokens(2)).toBe(0);
	});

	it('makes zero outbound requests when FCM_SERVICE_ACCOUNT is unset', async () => {
		expect((await request('/app/v1/push/fcm', tokens[1], 'PUT', { token: TOKEN_1 })).code).toBe(200);
		const ctx = createExecutionContext();
		await worker.email({
			to: 'user1@example.com',
			raw: 'From: sender@outside.invalid\r\nTo: user1@example.com\r\nSubject: Quiet test\r\nMessage-ID: <quiet@invalid>\r\n\r\nNo push configured',
			setReject: () => { throw new Error('Should not reject'); },
			forward: async () => {},
		}, env, ctx);
		await waitOnExecutionContext(ctx);
		const row = await env.db.prepare("SELECT subject FROM email WHERE subject = 'Quiet test'").first();
		expect(row?.subject).toBe('Quiet test');
	});

	it('sends privacy-preserving wake-up on external receive, caches OAuth token, and removes UNREGISTERED tokens', async () => {
		env.FCM_SERVICE_ACCOUNT = await createTestServiceAccount('test-proj');
		expect((await request('/app/v1/push/fcm', tokens[1], 'PUT', { token: TOKEN_1 })).code).toBe(200);

		const sentPayloads = [];
		let oauthCalls = 0;

		fetchMock.get('https://oauth2.googleapis.com')
			.intercept({ path: '/token', method: 'POST' })
			.reply(() => {
				oauthCalls++;
				return {
					statusCode: 200,
					data: { access_token: 'oauth-test-token', expires_in: 3600 },
					responseOptions: { headers: { 'Content-Type': 'application/json' } },
				};
			});

		fetchMock.get('https://fcm.googleapis.com')
			.intercept({ path: '/v1/projects/test-proj/messages:send', method: 'POST' })
			.reply(opts => {
				sentPayloads.push(JSON.parse(opts.body));
				return {
					statusCode: 200,
					data: { name: 'projects/test-proj/messages/1' },
					responseOptions: { headers: { 'Content-Type': 'application/json' } },
				};
			});

		const ctx1 = createExecutionContext();
		await worker.email({
			to: 'user1@example.com',
			raw: 'From: private-sender@outside.invalid\r\nTo: user1@example.com\r\nSubject: Top Secret Subject\r\nMessage-ID: <m1@invalid>\r\n\r\nSensitive body content',
			setReject: () => { throw new Error('Should not reject'); },
			forward: async () => {},
		}, env, ctx1);
		await waitOnExecutionContext(ctx1);

		expect(oauthCalls).toBe(1);
		expect(sentPayloads).toHaveLength(1);
		expect(sentPayloads[0]).toEqual({
			message: {
				token: TOKEN_1,
				data: { type: 'new_mail' },
				android: {
					priority: 'high',
					collapse_key: 'cloud_mail_sync',
					ttl: '86400s',
				},
			},
		});
		const serialized = JSON.stringify(sentPayloads[0]);
		expect(serialized).not.toContain('Top Secret Subject');
		expect(serialized).not.toContain('private-sender');
		expect(serialized).not.toContain('Sensitive body content');

		// Second mail (internal send to user1) reuses cached OAuth token and cleans up UNREGISTERED token
		fetchMock.get('https://fcm.googleapis.com')
			.intercept({ path: '/v1/projects/test-proj/messages:send', method: 'POST' })
			.reply(() => ({
				statusCode: 404,
				data: {
					error: {
						code: 404,
						status: 'NOT_FOUND',
						message: 'Requested entity was not found.',
						details: [{ '@type': 'type.googleapis.com/google.firebase.fcm.v1.FcmError', errorCode: 'UNREGISTERED' }],
					},
				},
				responseOptions: { headers: { 'Content-Type': 'application/json' } },
			}));

		const sendResult = await request('/app/v1/send', tokens[2], 'POST', {
			operationId: 'internal-push-op',
			accountId: 2,
			to: ['user1@example.com'],
			cc: [],
			bcc: [],
			subject: 'Internal Secret',
			text: 'Internal body',
			html: '<p>Internal body</p>',
			attachments: [],
		});
		expect(sendResult.code).toBe(200);
		expect(oauthCalls).toBe(1);
		expect(await countTokens(1)).toBe(0);
	});

	it('keeps 0003_app_push.sql idempotent on explicit SQL replay', async () => {
		const pushMigration = env.TEST_MIGRATIONS.find(m => m.name === '0003_app_push.sql');
		expect(pushMigration).toBeDefined();
		expect((await request('/app/v1/push/fcm', tokens[1], 'PUT', { token: TOKEN_1 })).code).toBe(200);
		await env.db.batch(pushMigration.queries.map(sql => env.db.prepare(sql)));
		expect(await countTokens(1)).toBe(1);
	});
});
