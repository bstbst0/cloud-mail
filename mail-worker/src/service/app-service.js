import BizError from '../error/biz-error';
import jwtUtils from '../utils/jwt-utils';
import cryptoUtils from '../utils/crypto-utils';
import userService from './user-service';
import emailService from './email-service';
import permService from './perm-service';
import attachmentAccess from './attachment-access-service';
import base64Utils from '../utils/base64-utils';
import {parseHTML} from 'linkedom';

const TTL = 30 * 24 * 60 * 60;
const now = () => Math.floor(Date.now() / 1000);
const numberId = v => { const n = Number(v); if (!Number.isSafeInteger(n) || n <= 0) throw new BizError('Invalid resource ID', 400); return n; };
const limitOf = v => { if(v===undefined||v==='')return 10;const n=Number(v);if(!Number.isSafeInteger(n)||n<1)throw new BizError('Invalid page limit',400);return Math.min(10,n); };
// Opt-in sync batches: metadata decides how many complete DTOs fit before any body is read.
// 90 IDs keep the shared IN(...) lookups below D1's 100 bound-parameter limit.
const SYNC_BATCH_MAX = 90, SYNC_WARMUP_PAGES = 2;
const SYNC_SMALL_BYTES = 16 * 1024, SYNC_BATCH_BYTES = 256 * 1024;
// Allow a 4096-byte signed cursor and the surrounding response envelope.
const SYNC_ENVELOPE_BYTES = 5 * 1024;
const encoder = new TextEncoder();
const jsonBytes = value => encoder.encode(JSON.stringify(value)).byteLength;
const batchOf = v => { if(v===undefined||v==='')return 0;const n=Number(v);if(!Number.isSafeInteger(n)||n<1)throw new BizError('Invalid batch limit',400);return Math.min(SYNC_BATCH_MAX,n); };
const syncFields = ['subject','text','content','recipient','cc','bcc','name','send_email'];
const syncBytes = `CASE WHEN e.email_id IS NULL THEN 0 ELSE ${syncFields.map(f=>`COALESCE(octet_length(e.${f}),0)`).join('+')}
 +COALESCE((SELECT SUM(512 + COALESCE(octet_length(x.filename),0) + COALESCE(octet_length(x.mime_type),0)
   + COALESCE(octet_length(x.key),0) + COALESCE(octet_length(x.content_id),0))
   FROM attachments x WHERE x.user_id=e.user_id AND x.email_id=e.email_id),0) END`;

// Limit a prefix of events, counting the latest representation of each ID only once.
// A large message within the first regular page retains the legacy delivery path.
function syncPrefix(events, limit, sizeOf, bytes = 0) {
 if (bytes >= SYNC_BATCH_BYTES) return events.slice(0, limit);
 const seen = new Set();
 for (let i = 0; i < events.length; i++) {
  const event = events[i];
  if (!event.message_id || seen.has(event.message_id)) continue;
  const size = sizeOf(event);
  if (size > SYNC_SMALL_BYTES || bytes + size > SYNC_BATCH_BYTES) return events.slice(0, Math.max(limit, i));
  seen.add(event.message_id);
  bytes += size;
 }
 return events;
}
const operation = v => { if (typeof v !== 'string' || !/^[A-Za-z0-9_-]{8,128}$/.test(v)) throw new BizError('Invalid operation ID', 400); return v; };
const listJson = value => { try { return JSON.parse(value || '[]').map(v => typeof v === 'string' ? v : v.address).filter(Boolean); } catch { return []; } };
const select = `SELECT e.*, EXISTS(SELECT 1 FROM star s WHERE s.email_id=e.email_id AND s.user_id=e.user_id) AS starred,
 CASE WHEN a.account_id IS NULL OR a.is_del!=0 OR a.user_id!=e.user_id THEN 1 ELSE 0 END AS account_deleted
 FROM email e LEFT JOIN account a ON a.account_id=e.account_id`;
export const tombstone = id => ({ id, accountId:0, fromAddress:'', fromName:'', subject:'', text:'', html:'', to:[], cc:[], bcc:[], receivedAt:'1970-01-01T00:00:00Z', folder:'inbox', read:false, starred:false, important:false, deleted:true, status:0, attachments:[], inlineAttachments:[] });
export async function fingerprint(value) {
 const hash = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(JSON.stringify(value)));
 return Array.from(new Uint8Array(hash), b => b.toString(16).padStart(2,'0')).join('');
}
async function permission(c, userId, key) {
 if (c.get('user')?.email === c.env.admin) return;
 if (!(await permService.userPermKeys(c,userId)).includes(key)) throw new BizError('Forbidden',403);
}
async function rate(c, bucket, max, seconds) {
 const window = Math.floor(now()/seconds);
 const row = await c.env.db.prepare(`INSERT INTO app_rate_limit(bucket,attempts,expires_at) VALUES(?,1,?) ON CONFLICT(bucket) DO UPDATE SET attempts=attempts+1 RETURNING attempts`).bind(`${bucket}:${window}`,now()+seconds).first();
 if (row.attempts > max) {
  c.header('Retry-After',String(Math.max(1,(window+1)*seconds-now())));
  throw new BizError('Too many requests',429);
 }
 // Opportunistic bounded cleanup. Contains no credentials or message content.
 await c.env.db.prepare('DELETE FROM app_rate_limit WHERE bucket IN (SELECT bucket FROM app_rate_limit WHERE expires_at<? LIMIT 100)').bind(now()).run();
}
// The additive 0003 migration is detected per request so a Worker deployed
// before its migration never fails the core mail paths; organization actions
// and filters report a clear error instead.
async function organizationReady(c) {
 const cached = c.get('organizationReady');
 if (cached !== undefined) return cached;
 const row = await c.env.db.prepare("SELECT 1 AS x FROM sqlite_master WHERE type='table' AND name='app_mail_organization'").first();
 c.set('organizationReady', !!row);
 return !!row;
}
const orgSelect='SELECT email_id,folder,important FROM app_mail_organization WHERE user_id=?';
const attachmentDto=a=>({id:a.att_id,name:a.filename||'attachment',mimeType:a.mime_type||'application/octet-stream',size:a.size||0});
function normalizeInlineHtml(c,html,attachments) {
 const inline=attachments.filter(a=>a.type===1||a.content_id);
 if(!html||!inline.length)return html;
 const {document}=parseHTML(html);
 const origin=new URL(c.req.url).origin;
 for(const image of document.querySelectorAll('img')) {
  const src=image.getAttribute('src');
  const match=inline.find(a=>[a.key,a.key.split('/').map(encodeURIComponent).join('/')].some(key=>[key,`/${key}`,`{{domain}}${key}`,`${origin}/${key}`,`${origin}/api/oss/${key}`,`/api/oss/${key}`].includes(src))||(a.content_id&&src===`cid:${a.content_id.replace(/^<|>$/g,'')}`));
  if(match)image.setAttribute('src',`cid:cloud-mail-${match.att_id}`);
 }
 return document.toString();
}
async function dto(c,row,userId,attachments,org) {
 if (!row || row.is_del || row.account_deleted || row.user_id !== userId || row.status===6) return tombstone(row?.email_id || 0);
 const results = attachments || (await c.env.db.prepare('SELECT att_id,filename,mime_type,size,key,type,content_id FROM attachments WHERE email_id=? AND user_id=? ORDER BY att_id').bind(row.email_id,userId).all()).results;
 const rawDate=typeof row.create_time==='string' ? row.create_time : '';
 const date=new Date(/[zZ]|[+-]\d\d:\d\d$/.test(rawDate)?rawDate:rawDate.replace(' ','T')+'Z');
 const receivedAt=Number.isFinite(date.getTime())?date.toISOString():'1970-01-01T00:00:00Z';
 return {id:row.email_id,accountId:row.account_id,fromAddress:row.send_email||'',fromName:row.name||'',subject:row.subject||'',text:row.text||'',html:normalizeInlineHtml(c,row.content||'',results),to:listJson(row.recipient),cc:listJson(row.cc),bcc:row.type===1?listJson(row.bcc):[],receivedAt,folder:row.type===1?'sent':(org?.folder||'inbox'),read:row.unread===1,starred:!!row.starred,important:!!org?.important,deleted:false,status:row.status,attachments:results.filter(a=>a.type===0&&!a.content_id).map(attachmentDto),inlineAttachments:results.filter(a=>a.type===1||a.content_id).map(a=>({...attachmentDto(a),reference:`cid:cloud-mail-${a.att_id}`}))};
}
async function messageDtos(c,rows,userId) {
 const ids=rows.filter(r=>!r.is_del&&!r.account_deleted&&r.status!==6).map(r=>r.email_id);
 const attachments=ids.length ? (await c.env.db.prepare(`SELECT email_id,att_id,filename,mime_type,size,key,type,content_id FROM attachments WHERE user_id=? AND email_id IN (${ids.map(()=>'?').join(',')}) ORDER BY att_id`).bind(userId,...ids).all()).results : [];
 const organizations=new Map();
 if (ids.length && await organizationReady(c)) {
  const orgRows=(await c.env.db.prepare(`${orgSelect} AND email_id IN (${ids.map(()=>'?').join(',')})`).bind(userId,...ids).all()).results;
  for (const org of orgRows) organizations.set(org.email_id,{folder:org.folder,important:org.important===1});
 }
 return Promise.all(rows.map(row=>dto(c,row,userId,attachments.filter(a=>a.email_id===row.email_id),organizations.get(row.email_id))));
}
async function cursor(c,payload) { return jwtUtils.generateToken(c,{scope:'sync-v1',...payload}); }
const appService = {
 async login(c,params) {
  await rate(c,`login:${c.req.header('cf-connecting-ip')||'local'}`,20,300);
  const {email,password} = params;
  if(typeof email!=='string'||typeof password!=='string'||email.length>320||password.length>256) throw new BizError('Invalid credentials',400);
  const user = await userService.selectByEmailIncludeDel(c,email);
  if(!user||user.isDel||user.status||!await cryptoUtils.verifyPassword(password,user.salt,user.password)) throw new BizError('Invalid credentials',401);
  const tokenId = crypto.randomUUID(), expiresAt = now()+TTL;
  // Recheck the verified credential at insertion so a concurrent reset cannot issue a stale session.
  const [issued] = await c.env.db.batch([
   c.env.db.prepare(`INSERT INTO app_session(token,user_id,expires_at,created_at)
    SELECT ?,user_id,?,? FROM user WHERE user_id=? AND password=? AND salt=? AND is_del=0 AND status=0`)
    .bind(tokenId,expiresAt,now(),user.userId,user.password,user.salt),
   c.env.db.prepare('DELETE FROM app_session WHERE user_id=? AND expires_at<=?').bind(user.userId,now()),
   c.env.db.prepare(`DELETE FROM app_session WHERE EXISTS(SELECT 1 FROM app_session WHERE token=?)
    AND token IN (SELECT token FROM app_session WHERE user_id=? AND token<>?
    ORDER BY created_at DESC,token DESC LIMIT -1 OFFSET 19)`).bind(tokenId,user.userId,tokenId)
  ]);
  if (issued.meta.changes !== 1) throw new BizError('Invalid credentials',401);
  const token = await jwtUtils.generateToken(c,{scope:'app-v1',userId:user.userId,token:tokenId},TTL);
  return {token,userId:user.userId,email:user.email,expiresAt};
 },
 async accounts(c,userId) {
  await permission(c,userId,'account:query');
  const {results} = await c.env.db.prepare('SELECT account_id AS id,email,name FROM account WHERE user_id=? AND is_del=0 ORDER BY sort DESC,account_id').bind(userId).all();
  return results;
 },
 async sync(c,userId,query) {
  await rate(c,`sync:${userId}`,120,60);
  const meta = await c.env.db.prepare('SELECT epoch FROM app_sync_meta WHERE id=1').first();
  const top = await c.env.db.prepare('SELECT COALESCE(MAX(seq),0) AS seq FROM app_change_log').first();
  const incoming = query.cursor ? await jwtUtils.verifyToken(c,query.cursor) : null;
  const valid = incoming?.scope==='sync-v1'&&incoming.v===1&&incoming.userId===userId&&incoming.epoch===meta.epoch&&Number.isSafeInteger(incoming.after)&&incoming.after>=0&&incoming.after<=top.seq&&(incoming.until===null||(Number.isSafeInteger(incoming.until)&&incoming.until>=incoming.after&&incoming.until<=top.seq));
  const after = valid ? incoming.after : 0;
  const until = valid && incoming.until!==null ? incoming.until : top.seq;
  const limit = limitOf(query.limit), batch = batchOf(query.batch);
  // A reset replays native-size pages first so the client can show mail early.
  const warmup = !valid ? SYNC_WARMUP_PAGES : Number.isSafeInteger(incoming.warmup) && incoming.warmup > 0 ? incoming.warmup : 0;
  let events, hasMore;
  if (batch <= limit || warmup > 0) {
   const {results} = await c.env.db.prepare('SELECT seq,message_id FROM app_change_log WHERE user_id=? AND seq>? AND seq<=? ORDER BY seq LIMIT ?').bind(userId,after,until,limit+1).all();
   hasMore = results.length>limit; events=results.slice(0,limit);
  } else {
   const {results} = await c.env.db.prepare(`SELECT l.seq,l.message_id,${syncBytes} AS bytes FROM app_change_log l LEFT JOIN email e ON e.email_id=l.message_id AND e.user_id=l.user_id WHERE l.user_id=? AND l.seq>? AND l.seq<=? ORDER BY l.seq LIMIT ?`).bind(userId,after,until,batch+1).all();
   events = syncPrefix(results.slice(0,batch), limit, event => event.bytes);
   hasMore = results.length > events.length;
  }
  const ids=[...new Set(events.map(e=>e.message_id).filter(Boolean))];
  const rows=ids.length ? (await c.env.db.prepare(`${select} WHERE e.user_id=? AND e.email_id IN (${ids.map(()=>'?').join(',')})`).bind(userId,...ids).all()).results : [];
  const mapped = new Map((await messageDtos(c,rows,userId)).map(message => [message.id, message]));
  const accounts = await this.accounts(c,userId);
  if (events.length > limit) {
   // JSON escapes and inline HTML normalization can expand the stored data.
   // Trim by sequence before signing the cursor, including repeated IDs.
   const prefix = syncPrefix(events, limit,
    event => jsonBytes(mapped.get(event.message_id) || tombstone(event.message_id)) + 1,
    SYNC_ENVELOPE_BYTES + jsonBytes(accounts));
   if (prefix.length < events.length) {
    events = prefix;
    hasMore = true;
   }
  }
  const included = new Set(events.map(event => event.message_id).filter(Boolean));
  const messages = Array.from(included, id => mapped.get(id) || tombstone(id));
  const nextAfter = hasMore ? events.at(-1).seq : until;
  return {messages,accounts,cursor:await cursor(c,{v:1,epoch:meta.epoch,userId,after:nextAfter,until:hasMore?until:null,...(batch>limit&&hasMore&&warmup>1?{warmup:warmup-1}:{})}),hasMore,reset:!valid,canOrganize:await organizationReady(c)};
 },
 async message(c,userId,id,includeDeleted=false) {
  const row = await c.env.db.prepare(`${select} WHERE e.email_id=? AND e.user_id=?`).bind(numberId(id),userId).first();
  if(!row||row.account_deleted||(!includeDeleted&&row.is_del)) throw new BizError('Message not found',404);
  const org = row.is_del || !(await organizationReady(c)) ? null :
   await c.env.db.prepare(`${orgSelect} AND email_id=?`).bind(userId,row.email_id).first();
  return dto(c,row,userId,null,org?{folder:org.folder,important:org.important===1}:null);
 },
 async messages(c,userId,q) {
  await rate(c,`search:${userId}`,120,60);
  const conditions=['e.user_id=?','e.is_del=0','a.is_del=0','a.user_id=e.user_id','e.status!=6'],args=[userId];
  if(q.accountId) {conditions.push('e.account_id=?');args.push(numberId(q.accountId));}
  const orgFilter=['archive','spam','important'].includes(q.folder)||q.important!==undefined;
  const canOrganize=await organizationReady(c);
  if (orgFilter && !canOrganize) throw new BizError('Organization is not available on this server',400);
  const orged=`EXISTS(SELECT 1 FROM app_mail_organization o WHERE o.user_id=e.user_id AND o.email_id=e.email_id AND o.folder=?)`;
  if(q.folder==='inbox') {conditions.push('e.type=0');if(canOrganize)conditions.push(`NOT EXISTS(SELECT 1 FROM app_mail_organization o WHERE o.user_id=e.user_id AND o.email_id=e.email_id AND o.folder IN ('archive','spam'))`);}
  else if(q.folder==='sent') {conditions.push('e.type=?');args.push(1);}
  else if(q.folder==='starred') conditions.push('EXISTS(SELECT 1 FROM star s WHERE s.user_id=e.user_id AND s.email_id=e.email_id)');
  else if(q.folder==='archive'||q.folder==='spam') {conditions.push(`e.type=0 AND ${orged}`);args.push(q.folder);}
  else if(q.folder==='important') conditions.push(`EXISTS(SELECT 1 FROM app_mail_organization o WHERE o.user_id=e.user_id AND o.email_id=e.email_id AND o.important=1)`);
  else if(q.folder) throw new BizError('Invalid folder',400);
  else if(canOrganize) {conditions.push(`NOT (e.type=0 AND ${orged})`);args.push('spam');}
  if(q.important!==undefined) {
   if(!['true','false'].includes(q.important)) throw new BizError('Invalid important filter',400);
   conditions.push(`${q.important==='false'?'NOT ':''}EXISTS(SELECT 1 FROM app_mail_organization o WHERE o.user_id=e.user_id AND o.email_id=e.email_id AND o.important=1)`);
  }
  const contains=column=>`instr(lower(COALESCE(${column},'')),lower(?))>0`;
  for (const key of ['from', 'to', 'cc', 'bcc', 'subject']) {
   if (q[key]?.length > 200) throw new BizError('Search field too long',400);
  }
  if (q.from) {
   conditions.push(`(${contains('e.send_email')} OR ${contains('e.name')})`);
   args.push(q.from,q.from);
  }
  for (const [key, column] of [['to', 'e.recipient'], ['cc', 'e.cc'], ['bcc', 'e.bcc']]) {
   if (!q[key]) continue;
   if (key === 'bcc') conditions.push('e.type=1');
   const recipient = "CASE WHEN dest.type='text' THEN dest.value WHEN dest.type='object' THEN json_extract(dest.value,'$.address') END";
   const addresses = `CASE WHEN json_valid(${column}) THEN CASE WHEN json_type(${column})='array' THEN ${column} END END`;
   conditions.push(`EXISTS (SELECT 1 FROM json_each(${addresses}) dest WHERE ${contains(recipient)})`);
   args.push(q[key]);
  }
  if (q.subject) {
   conditions.push(contains('e.subject'));
   args.push(q.subject);
  }
  if (q.starred !== undefined) {
   if (!['true','false'].includes(q.starred)) throw new BizError('Invalid star filter',400);
   conditions.push(`${q.starred==='false'?'NOT ':''}EXISTS(SELECT 1 FROM star s WHERE s.user_id=e.user_id AND s.email_id=e.email_id)`);
  }
  if(q.q) {
   if(q.q.length>200) throw new BizError('Query too long',400);
   // D1 limits LIKE/GLOB pattern bytes. A complete subject plus UUID can exceed
   // that budget; instr preserves literal substring semantics without patterns.
   conditions.push(`(${['e.subject','e.send_email','e.recipient','e.text','e.name','e.content','e.cc'].map(contains).join(' OR ')} OR (e.type=1 AND ${contains('e.bcc')}))`);
   args.push(...Array(8).fill(q.q));
  }
  for (const [key, comparison] of [['after','>='], ['before','<=']]) {
   if (!q[key]) continue;
   const date = new Date(q[key]);
   const dayOnly = /^\d{4}-\d{2}-\d{2}$/.test(q[key]);
   if (!Number.isFinite(date.getTime()) || (dayOnly && date.toISOString().slice(0,10) !== q[key])) {
    throw new BizError('Invalid date',400);
   }
   const inclusiveDayEnd = key === 'before' && dayOnly;
   if (inclusiveDayEnd) date.setUTCDate(date.getUTCDate()+1);
   conditions.push(`e.create_time ${inclusiveDayEnd ? '<' : comparison} ?`);
   args.push(date.toISOString().slice(0,19).replace('T',' '));
  }
  if(q.read!==undefined) {if(!['true','false'].includes(q.read)) throw new BizError('Invalid read filter',400);conditions.push('e.unread=?');args.push(q.read==='true'?1:0);}
  if(q.hasAttachment!==undefined) {if(!['true','false'].includes(q.hasAttachment)) throw new BizError('Invalid attachment filter',400);conditions.push(`${q.hasAttachment==='false'?'NOT ':''}EXISTS(SELECT 1 FROM attachments x WHERE x.email_id=e.email_id AND x.user_id=e.user_id AND x.type=0 AND COALESCE(x.content_id,'')='')`);}
  if(q.next) {conditions.push('e.email_id<?');args.push(numberId(q.next));}
  const limit=limitOf(q.limit);
  const {results}=await c.env.db.prepare(`${select} WHERE ${conditions.join(' AND ')} ORDER BY e.email_id DESC LIMIT ?`).bind(...args,limit+1).all();
  const rows=results.slice(0,limit);
  return {messages:await messageDtos(c,rows,userId),next:results.length>limit?String(rows.at(-1).email_id):null};
 },
 async action(c,userId,p) {
  const operationId=operation(p.operationId),messageId=numberId(p.messageId);
  if(!['read','star','delete','archive','spam','important'].includes(p.kind)||typeof p.value!=='boolean') throw new BizError('Invalid action',400);
  if(p.kind==='delete') await permission(c,userId,'email:delete');
  const organizing=['archive','spam','important'].includes(p.kind);
  if (organizing && !(await organizationReady(c))) throw new BizError('Organization is not available on this server',400);
  await this.message(c,userId,messageId,true);
  if (organizing) {
   const target=await c.env.db.prepare('SELECT type,status FROM email WHERE email_id=? AND user_id=?').bind(messageId,userId).first();
   if(!target||target.status===6) throw new BizError('Message not found',404);
   if(p.kind!=='important'&&target.type!==0) throw new BizError('Only received mail can be filed',403);
  }
  const hash=await fingerprint({messageId,kind:p.kind,value:p.value});
  const old=await c.env.db.prepare('SELECT fingerprint FROM app_action WHERE user_id=? AND operation_id=?').bind(userId,operationId).first();
  if(old&&old.fingerprint!==hash) throw new BizError('Operation ID reused with different payload',409);
  if(!old) {
   const gate='NOT EXISTS(SELECT 1 FROM app_action WHERE user_id=? AND operation_id=?)';
   const owns='EXISTS(SELECT 1 FROM account a WHERE a.account_id=email.account_id AND a.user_id=email.user_id AND a.is_del=0)';
   const statements=[];
   if(p.kind==='important') {
    if(p.value) statements.push(c.env.db.prepare(`INSERT INTO app_mail_organization(user_id,email_id,folder,important) SELECT ?,?,'inbox',1
     WHERE EXISTS(SELECT 1 FROM email WHERE email_id=? AND user_id=? AND status!=6 AND ${owns}) AND ${gate}
     ON CONFLICT(user_id,email_id) DO UPDATE SET important=1`).bind(userId,messageId,messageId,userId,userId,operationId));
    else statements.push(c.env.db.prepare(`UPDATE app_mail_organization SET important=0
     WHERE user_id=? AND email_id=?
     AND EXISTS(SELECT 1 FROM email WHERE email.email_id=app_mail_organization.email_id AND email.user_id=app_mail_organization.user_id AND email.status!=6 AND ${owns}) AND ${gate}`).bind(userId,messageId,userId,operationId));
    statements.push(c.env.db.prepare(`DELETE FROM app_mail_organization WHERE user_id=? AND email_id=? AND folder='inbox' AND important=0 AND ${gate}`).bind(userId,messageId,userId,operationId));
   }
   else if(p.kind==='archive'||p.kind==='spam') {
    if(p.value) statements.push(c.env.db.prepare(`INSERT INTO app_mail_organization(user_id,email_id,folder,important) SELECT ?,?,?,0
     WHERE EXISTS(SELECT 1 FROM email WHERE email_id=? AND user_id=? AND type=0 AND status!=6 AND ${owns}) AND ${gate}
     ON CONFLICT(user_id,email_id) DO UPDATE SET folder=excluded.folder`).bind(userId,messageId,p.kind,messageId,userId,userId,operationId));
    else {
     statements.push(c.env.db.prepare(`UPDATE app_mail_organization SET folder='inbox'
      WHERE user_id=? AND email_id=? AND folder=?
      AND EXISTS(SELECT 1 FROM email WHERE email.email_id=app_mail_organization.email_id AND email.user_id=app_mail_organization.user_id AND email.status!=6 AND ${owns}) AND ${gate}`).bind(userId,messageId,p.kind,userId,operationId));
     statements.push(c.env.db.prepare(`DELETE FROM app_mail_organization WHERE user_id=? AND email_id=? AND folder='inbox' AND important=0 AND ${gate}`).bind(userId,messageId,userId,operationId));
    }
   }
   if(p.kind==='read'||p.kind==='delete') statements.push(c.env.db.prepare(`UPDATE email SET ${p.kind==='read'?'unread':'is_del'}=? WHERE email_id=? AND user_id=? AND ${owns} AND ${gate}`).bind(p.value?1:0,messageId,userId,userId,operationId));
   else if(p.value) statements.push(c.env.db.prepare(`INSERT INTO star(user_id,email_id) SELECT ?,? WHERE EXISTS(SELECT 1 FROM email WHERE user_id=? AND email_id=? AND is_del=0 AND ${owns}) AND NOT EXISTS(SELECT 1 FROM star WHERE user_id=? AND email_id=?) AND ${gate}`).bind(userId,messageId,userId,messageId,userId,messageId,userId,operationId));
   else statements.push(c.env.db.prepare(`DELETE FROM star WHERE email_id=? AND user_id=? AND EXISTS(SELECT 1 FROM email WHERE email.email_id=star.email_id AND email.user_id=star.user_id AND ${owns}) AND ${gate}`).bind(messageId,userId,userId,operationId));
   statements.push(c.env.db.prepare(`INSERT OR IGNORE INTO app_action(user_id,operation_id,fingerprint,created_at) SELECT ?,?,?,? WHERE EXISTS(SELECT 1 FROM email WHERE email_id=? AND user_id=? AND ${owns})`).bind(userId,operationId,hash,now(),messageId,userId));
   await c.env.db.batch(statements);
   const saved=await c.env.db.prepare('SELECT fingerprint FROM app_action WHERE user_id=? AND operation_id=?').bind(userId,operationId).first();
   if(!saved)throw new BizError('Message not found',404);
   if(saved.fingerprint!==hash) throw new BizError('Operation ID reused with different payload',409);
  }
  return {operationId,message:await this.message(c,userId,messageId,true)};
 },
 async sendStatus(c,userId,id) {
  const row=await c.env.db.prepare('SELECT status,message_id,created_at FROM app_send_operation WHERE user_id=? AND operation_id=?').bind(userId,operation(id)).first();
  if(!row) throw new BizError('Send operation not found',404);
  return {operationId:id,status:row.status==='pending'&&row.created_at<now()-300?'uncertain':row.status,messageId:row.message_id||null};
 },
 async releaseSend(c,userId,id) {
  const operationId = operation(id);
  await rate(c,`release-send:${userId}`,30,3600);
  // Race the original POST on the same unique key. A delayed send can never
  // match this non-SHA256 fingerprint or reopen the retired operation.
  await c.env.db.prepare(`INSERT OR IGNORE INTO app_send_operation
   (user_id,operation_id,fingerprint,status,created_at) VALUES (?,?,'released','failed',?)`)
   .bind(userId,operationId,now()).run();
  return this.sendStatus(c,userId,operationId);
 },
 async send(c,userId,p) {
  await rate(c,`send:${userId}`,30,3600);
  await permission(c,userId,'email:send');
  const operationId=operation(p.operationId),accountId=numberId(p.accountId);
  const account=await c.env.db.prepare('SELECT account_id FROM account WHERE account_id=? AND user_id=? AND is_del=0').bind(accountId,userId).first();
  if(!account) throw new BizError('Sender account not found',404);
  const recipients=[p.to,p.cc||[],p.bcc||[]];
  if(!Array.isArray(p.to)||!p.to.length||recipients.some(list=>!Array.isArray(list))||recipients.flat().length>50||recipients.flat().some(a=>typeof a!=='string'||a.length>320||!/^([^\s<>@]+)@([^\s<>@]+\.[^\s<>@]+)$/.test(a))) throw new BizError('Invalid recipients',400);
  if(typeof p.subject!=='string'||p.subject.length>998||/[\r\n]/.test(p.subject)||typeof p.text!=='string'||typeof p.html!=='string'||p.text.length+p.html.length>1024*1024) throw new BizError('Invalid message body',400);
  if (p.replyToId != null) {
   const original = await this.message(c,userId,p.replyToId);
   if (original.accountId !== accountId) throw new BizError('Reply must use the original address',400);
  }
  const attachments=p.attachments||[];
  if(!Array.isArray(attachments)||attachments.length>10)throw new BizError('Too many attachments',413);
  let size=0;
  for(const a of attachments) {if(typeof a.name!=='string'||!a.name||a.name.length>255||/[\\/\x00-\x1f\x7f]/.test(a.name)||typeof a.mimeType!=='string'||!/^[-\w.+]+\/[-\w.+]+$/.test(a.mimeType)||typeof a.contentBase64!=='string'||!base64Utils.isValidBase64(a.contentBase64))throw new BizError('Invalid attachment',400);size+=a.contentBase64.length*3/4;}
  if(size>20*1024*1024)throw new BizError('Attachments exceed 20 MiB',413);
  const hash=await fingerprint({accountId,to:p.to,cc:p.cc||[],bcc:p.bcc||[],subject:p.subject,text:p.text,html:p.html,replyToId:p.replyToId||null,attachments});
  const claim=await c.env.db.prepare("INSERT OR IGNORE INTO app_send_operation(user_id,operation_id,fingerprint,status,created_at) VALUES(?,?,?,'pending',?)").bind(userId,operationId,hash,now()).run();
  const saved=await c.env.db.prepare('SELECT fingerprint FROM app_send_operation WHERE user_id=? AND operation_id=?').bind(userId,operationId).first();
  if(saved.fingerprint!==hash)throw new BizError('Operation ID reused with different payload',409);
  if(!claim.meta.changes) return this.sendStatus(c,userId,operationId);
  try {
   const sent=await emailService.send(c,{accountId,receiveEmail:p.to,cc:p.cc||[],bcc:p.bcc||[],subject:p.subject,text:p.text,content:p.html,sendType:p.replyToId?'reply':'send',emailId:p.replyToId,attachments:attachments.map(a=>({filename:a.name,type:a.mimeType,content:a.contentBase64})),idempotencyKey:`cloud-mail/${userId}/${operationId}`,appOperationId:operationId},userId);
   await c.env.db.prepare("UPDATE app_send_operation SET status='sent',message_id=? WHERE user_id=? AND operation_id=?").bind(sent[0].emailId,userId,operationId).run();
  } catch(e) {
   // Conservative: provider may have accepted before network/database/storage failed.
   await c.env.db.prepare("UPDATE app_send_operation SET status=? WHERE user_id=? AND operation_id=?").bind(e.name==='BizError'&&!c.get('providerAttempted')?'failed':'uncertain',userId,operationId).run();
   if(e.name==='BizError'&&!c.get('providerAttempted')) throw e;
  }
  return this.sendStatus(c,userId,operationId);
 },
 async attachment(c,userId,id) { return attachmentAccess.byId(c,numberId(id),userId); }
};
export default appService;
