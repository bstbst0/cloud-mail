import BizError from '../error/biz-error';
import constant from '../const/constant';
import jwtUtils from '../utils/jwt-utils';
import KvConst from '../const/kv-const';
import dayjs from 'dayjs';
import userService from '../service/user-service';
import permService from '../service/perm-service';
import { t } from '../i18n/i18n'
import app from '../hono/hono';

// Public routes are exact method/path matches; no authentication prefix exemptions.
const publicRoute = (method, path) =>
 (method === 'POST' && ['/login','/register','/public/genToken','/webhooks','/passkey/login/options','/passkey/login/verify','/app/v1/login'].includes(path)) ||
 (method === 'GET' && path === '/setting/websiteConfig') ||
 (method === 'GET' && /^\/init\/[^/]+$/.test(path)) ||
 (method === 'GET' && /^\/oauth\/[^/]+\/authorize$/.test(path)) ||
 (method === 'POST' && /^\/oauth\/[^/]+\/callback$/.test(path)) ||
 (method === 'GET' && /^\/telegram\/getEmail\/[^/]+$/.test(path));

const draftsPath = '/app/v1/drafts';
const releaseSendPath = '/app/v1/send/release';
const requirePerms = [
	draftsPath,
	releaseSendPath,
	'/email/send',
	'/email/delete',
	'/account/list',
	'/account/delete',
	'/account/add',
	'/my/delete',
	'/role/add',
	'/role/list',
	'/role/permTree',
	'/role/selectUse',
	'/role/delete',
	'/role/set',
	'/role/setDefault',
	'/allEmail/list',
	'/allEmail/latest',
	'/allEmail/delete',
	'/allEmail/batchDelete',
	'/setting/setBackground',
	'/setting/deleteBackground',
	'/setting/set',
	'/setting/query',
	'/user/delete',
	'/user/setPwd',
	'/user/setStatus',
	'/user/setType',
	'/user/list',
	'/user/resetSendCount',
	'/user/add',
	'/user/restore',
	'/user/deleteAccount',
	'/user/allAccount',
	'/regKey/add',
	'/regKey/list',
	'/regKey/delete',
	'/regKey/clearNotUse',
	'/regKey/history',
	'/analysis/echarts'
];

const premKey = {
	'email:delete': ['/email/delete'],
	'email:send': ['/email/send', draftsPath, releaseSendPath],
	'account:add': ['/account/add'],
	'account:query': ['/account/list', draftsPath],
	'account:delete': ['/account/delete'],
	'my:delete': ['/my/delete'],
	'role:add': ['/role/add'],
	'role:set': ['/role/set', '/role/setDefault'],
	'role:query': ['/role/list', '/role/permTree', '/role/selectUse'],
	'role:delete': ['/role/delete'],
	'user:query': ['/user/list', '/user/allAccount'],
	'user:add': ['/user/add'],
	'user:reset-send': ['/user/resetSendCount'],
	'user:set-pwd': ['/user/setPwd'],
	'user:set-status': ['/user/setStatus'],
	'user:set-type': ['/user/setType'],
	'user:delete': ['/user/delete', '/user/deleteAccount', '/user/restore'],
	'all-email:query': ['/allEmail/list', '/allEmail/latest'],
	'all-email:delete': ['/allEmail/delete', '/allEmail/batchDelete'],
	'setting:query': ['/setting/query'],
	'setting:set': ['/setting/set', '/setting/setBackground', '/setting/deleteBackground'],
	'analysis:query': ['/analysis/echarts'],
	'reg-key:add': ['/regKey/add'],
	'reg-key:query': ['/regKey/list', '/regKey/history'],
	'reg-key:delete': ['/regKey/delete', '/regKey/clearNotUse'],
};

async function checkPermissions(c, path, user) {
	const route = path.startsWith(draftsPath + '/') ? draftsPath : path;
	if (!requirePerms.includes(route)) return;
	if (!c.env.admin || user.email !== c.env.admin) {
		const keys = await permService.userPermKeys(c, user.userId);
		const allowed = route === draftsPath
			? Object.entries(premKey).every(([key, routes]) => !routes.includes(route) || keys.includes(key))
			: permKeyToPaths(keys).includes(route);
		if (!allowed) throw new BizError(t('unauthorized'), 403);
	}
	if (route === draftsPath) c.set('draftAccess', true);
}

app.use('*', async (c, next) => {

	const path = c.req.path;

	if (publicRoute(c.req.method, path)) return next();

	if (path.startsWith('/public/')) {

		const userPublicToken = await c.env.kv.get(KvConst.PUBLIC_KEY);
		const publicToken = c.req.header(constant.TOKEN_HEADER);
		if (publicToken !== userPublicToken) {
			throw new BizError(t('publicTokenFail'), 401);
		}
		return await next();
	}


	const jwt = c.req.header(constant.TOKEN_HEADER);

	const result = await jwtUtils.verifyToken(c, jwt);

	if (!result) {
		throw new BizError(t('authExpired'), 401);
	}

	const { userId, token } = result;
 if (result.scope === 'app-v1') {
  const session = await c.env.db.prepare('SELECT s.user_id,u.email,u.type,u.is_del,u.status FROM app_session s JOIN user u ON u.user_id=s.user_id WHERE s.token=? AND s.user_id=? AND s.expires_at>?').bind(token,userId,Math.floor(Date.now()/1000)).first();
  if (!session || session.is_del || session.status) throw new BizError(t('authExpired'),401);
  c.set('user',{userId:session.user_id,email:session.email,type:session.type});
  c.set('appSessionToken', token);
  // Apply the same legacy role gates when app sessions call existing routes.
  await checkPermissions(c, path, c.get('user'));
  return next();
 }
 if (result.scope) throw new BizError(t('authExpired'),401);
	const authInfo = await c.env.kv.get(KvConst.AUTH_INFO + userId, { type: 'json' });

	if (!authInfo) {
		throw new BizError(t('authExpired'), 401);
	}

	if (!authInfo.tokens.includes(token)) {
		throw new BizError(t('authExpired'), 401);
	}

	await checkPermissions(c, path, authInfo.user);

	const refreshTime = dayjs(authInfo.refreshTime).startOf('day');
	const nowTime = dayjs().startOf('day')

	if (!nowTime.isSame(refreshTime)) {
		authInfo.refreshTime = dayjs().toISOString();
		await userService.updateUserInfo(c, authInfo.user.userId);
		await c.env.kv.put(KvConst.AUTH_INFO + userId, JSON.stringify(authInfo), { expirationTtl: constant.TOKEN_EXPIRE });
	}

	c.set('user', authInfo.user)

	return await next();
});

function permKeyToPaths(permKeys) {
	const paths = [];
	for (const key of permKeys) {
		const routeList = premKey[key];
		if (routeList && Array.isArray(routeList)) {
			paths.push(...routeList);
		}
	}
	return paths;
}
