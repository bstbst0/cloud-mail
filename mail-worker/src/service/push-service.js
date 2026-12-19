import BizError from '../error/biz-error';

const PUSH_TOKEN_RE = /^[A-Za-z0-9_:\-.~]+$/;
const FCM_SCOPE = 'https://www.googleapis.com/auth/firebase.messaging';
const DEFAULT_TOKEN_URI = 'https://oauth2.googleapis.com/token';
const MAX_TOKENS_PER_USER = 20;
const encoder = new TextEncoder();

const now = () => Math.floor(Date.now() / 1000);

function base64url(bytes) {
	const arr = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
	let binary = '';
	for (let i = 0; i < arr.length; i++) binary += String.fromCharCode(arr[i]);
	return btoa(binary).replace(/=/g, '').replace(/\+/g, '-').replace(/\//g, '_');
}

function pemToDer(pem) {
	const body = pem
		.replace(/-----BEGIN [^-]+-----/g, '')
		.replace(/-----END [^-]+-----/g, '')
		.replace(/\s+/g, '');
	const binary = atob(body);
	const out = new Uint8Array(binary.length);
	for (let i = 0; i < binary.length; i++) out[i] = binary.charCodeAt(i);
	return out.buffer;
}

function validateToken(value) {
	if (typeof value !== 'string' || value.length < 20 || value.length > 512 || !PUSH_TOKEN_RE.test(value)) {
		throw new BizError('Invalid push token', 400);
	}
	return value;
}

async function rate(c, bucket, max, seconds) {
	const window = Math.floor(now() / seconds);
	const row = await c.env.db
		.prepare('INSERT INTO app_rate_limit(bucket,attempts,expires_at) VALUES(?,1,?) ON CONFLICT(bucket) DO UPDATE SET attempts=attempts+1 RETURNING attempts')
		.bind(`${bucket}:${window}`, now() + seconds)
		.first();
	if (row.attempts > max) {
		c.header('Retry-After', String(Math.max(1, (window + 1) * seconds - now())));
		throw new BizError('Too many requests', 429);
	}
	await c.env.db
		.prepare('DELETE FROM app_rate_limit WHERE bucket IN (SELECT bucket FROM app_rate_limit WHERE expires_at<? LIMIT 100)')
		.bind(now())
		.run();
}

function parseServiceAccount(raw) {
	if (!raw) return null;
	const parsed = typeof raw === 'string' ? JSON.parse(raw) : raw;
	if (
		!parsed ||
		typeof parsed.client_email !== 'string' || !parsed.client_email ||
		typeof parsed.private_key !== 'string' || !parsed.private_key ||
		typeof parsed.project_id !== 'string' || !parsed.project_id
	) {
		return null;
	}
	return parsed;
}

async function tokenCacheKey(sa) {
	const digest = await crypto.subtle.digest('SHA-256', encoder.encode(`${sa.client_email}:${sa.project_id}`));
	const hex = Array.from(new Uint8Array(digest), b => b.toString(16).padStart(2, '0')).join('');
	return `fcm-oauth-token:${hex.slice(0, 16)}`;
}

async function fetchAccessToken(c, sa) {
	const kv = c?.env?.kv;
	const cacheKey = await tokenCacheKey(sa);
	if (kv) {
		const cached = await kv.get(cacheKey);
		if (cached) return cached;
	}

	const issuedAt = now();
	const tokenUri = typeof sa.token_uri === 'string' && sa.token_uri.startsWith('https://') ? sa.token_uri : DEFAULT_TOKEN_URI;
	const header = base64url(encoder.encode(JSON.stringify({ alg: 'RS256', typ: 'JWT' })));
	const payload = base64url(encoder.encode(JSON.stringify({
		iss: sa.client_email,
		scope: FCM_SCOPE,
		aud: tokenUri,
		iat: issuedAt,
		exp: issuedAt + 3600,
	})));
	const signingInput = `${header}.${payload}`;
	const key = await crypto.subtle.importKey(
		'pkcs8',
		pemToDer(sa.private_key),
		{ name: 'RSASSA-PKCS1-v1_5', hash: 'SHA-256' },
		false,
		['sign']
	);
	const signature = await crypto.subtle.sign('RSASSA-PKCS1-v1_5', key, encoder.encode(signingInput));
	const assertion = `${signingInput}.${base64url(signature)}`;

	const response = await fetch(tokenUri, {
		method: 'POST',
		headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
		body: new URLSearchParams({
			grant_type: 'urn:ietf:params:oauth:grant-type:jwt-bearer',
			assertion,
		}).toString(),
	});

	if (!response.ok) {
		await response.body?.cancel();
		throw new Error(`oauth_status_${response.status}`);
	}

	const data = await response.json();
	if (!data || typeof data.access_token !== 'string' || !data.access_token) {
		throw new Error('oauth_missing_token');
	}

	if (kv) {
		const ttl = Math.max(60, Math.min(3300, Number(data.expires_in || 3600) - 300));
		await kv.put(cacheKey, data.access_token, { expirationTtl: ttl });
	}
	return data.access_token;
}

function isUnregisteredFcmError(status, payload) {
	if (status === 404) return true;
	const err = payload?.error;
	if (!err) return false;
	if (err.status === 'NOT_FOUND') return true;
	if (Array.isArray(err.details) && err.details.some(d => d?.errorCode === 'UNREGISTERED')) return true;
	if (status === 400 && typeof err.message === 'string' && /registration token|not a valid FCM registration token/i.test(err.message)) {
		return true;
	}
	return false;
}

async function sendWakeUp(c, projectId, accessToken, deviceToken) {
	const url = `https://fcm.googleapis.com/v1/projects/${encodeURIComponent(projectId)}/messages:send`;
	const response = await fetch(url, {
		method: 'POST',
		headers: {
			'Authorization': `Bearer ${accessToken}`,
			'Content-Type': 'application/json',
		},
		body: JSON.stringify({
			message: {
				token: deviceToken,
				data: { type: 'new_mail' },
				android: {
					priority: 'high',
					collapse_key: 'cloud_mail_sync',
					ttl: '86400s',
				},
			},
		}),
	});

	if (response.ok) {
		await response.body?.cancel();
		return { ok: true };
	}

	let errorBody = null;
	try {
		errorBody = await response.json();
	} catch {
		await response.body?.cancel();
	}

	if (isUnregisteredFcmError(response.status, errorBody)) {
		await c.env.db.prepare('DELETE FROM app_push_token WHERE token = ?').bind(deviceToken).run();
		return { ok: false, removed: true, status: response.status };
	}

	console.error(JSON.stringify({ event: 'fcm_send_failed', status: response.status }));
	return { ok: false, status: response.status };
}

const pushService = {
	async registerToken(c, userId, sessionToken, body) {
		if (!sessionToken) throw new BizError('Native app session required', 403);
		await rate(c, `push-reg:${userId}`, 60, 300);
		const token = validateToken(body?.token);
		const ts = now();
		const [, inserted] = await c.env.db.batch([
			c.env.db.prepare('DELETE FROM app_push_token WHERE session_token = ? AND token != ?').bind(sessionToken, token),
			c.env.db.prepare(`
				INSERT INTO app_push_token(token, session_token, user_id, platform, updated_at)
				SELECT ?, s.token, s.user_id, 'android', ?
				FROM app_session s
				WHERE s.token = ? AND s.user_id = ? AND s.expires_at > ?
				ON CONFLICT(token) DO UPDATE SET
					session_token = excluded.session_token,
					user_id = excluded.user_id,
					platform = excluded.platform,
					updated_at = excluded.updated_at
			`).bind(token, ts, sessionToken, userId, ts),
			c.env.db.prepare(`
				DELETE FROM app_push_token
				WHERE token IN (
					SELECT p.token FROM app_push_token p
					WHERE p.session_token NOT IN (SELECT token FROM app_session WHERE expires_at > ?)
					LIMIT 100
				)
			`).bind(ts),
		]);
		if (!inserted?.meta?.changes) throw new BizError('Session expired', 401);
		return { registered: true };
	},

	async unregisterToken(c, userId, sessionToken, body) {
		if (!sessionToken) throw new BizError('Native app session required', 403);
		if (body && typeof body === 'object' && body.token !== undefined && body.token !== null && body.token !== '') {
			const token = validateToken(body.token);
			await c.env.db
				.prepare('DELETE FROM app_push_token WHERE session_token = ? AND user_id = ? AND token = ?')
				.bind(sessionToken, userId, token)
				.run();
		} else {
			await c.env.db
				.prepare('DELETE FROM app_push_token WHERE session_token = ? AND user_id = ?')
				.bind(sessionToken, userId)
				.run();
		}
		return { registered: false };
	},

	async notifyNewMail(c, userId) {
		if (!userId || userId <= 0) return;
		const raw = c?.env?.FCM_SERVICE_ACCOUNT || c?.env?.fcm_service_account;
		if (!raw) return;
		try {
			const sa = parseServiceAccount(raw);
			if (!sa) {
				console.error(JSON.stringify({ event: 'fcm_config_invalid' }));
				return;
			}
			let results;
			try {
				({ results } = await c.env.db
					.prepare(`
						SELECT p.token FROM app_push_token p
						JOIN app_session s ON s.token = p.session_token AND s.user_id = p.user_id
						WHERE p.user_id = ? AND s.expires_at > ?
						ORDER BY p.updated_at DESC
						LIMIT ?
					`)
					.bind(userId, now(), MAX_TOKENS_PER_USER)
					.all());
			} catch (err) {
				if (/no such table/i.test(String(err?.message || ''))) return;
				throw err;
			}
			if (!results || !results.length) return;
			const accessToken = await fetchAccessToken(c, sa);
			await Promise.allSettled(results.map(row => sendWakeUp(c, sa.project_id, accessToken, row.token)));
		} catch (err) {
			console.error(JSON.stringify({ event: 'fcm_notify_error', reason: String(err?.message || 'unknown').slice(0, 64) }));
		}
	},
};

export default pushService;
