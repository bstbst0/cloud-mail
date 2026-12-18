import { env, fetchMock } from 'cloudflare:test';
import { beforeEach, afterEach, describe, expect, it } from 'vitest';
import {setup, request, raw, rawUrl, insertMail, legacyToken} from './fixtures';
import jwtUtils from '../src/utils/jwt-utils';

let tokens;
beforeEach(async () => { tokens=await setup(); fetchMock.activate(); fetchMock.disableNetConnect(); });
afterEach(() => { fetchMock.assertNoPendingInterceptors(); fetchMock.deactivate(); });
const action = (kind,value,id=11,operationId=`fixture-${kind}`) => ({operationId,messageId:id,kind,value});
const send = (operationId='fixture-send') => ({operationId,accountId:1,to:['recipient@outside.invalid'],cc:['cc@outside.invalid'],bcc:['bcc@outside.invalid'],subject:'Synthetic test',text:'hello',html:'<p>hello</p>',attachments:[]});

describe('Native API authentication and resource boundaries', () => {
 it('requires authentication and matches HTTP/envelope error statuses',async () => {
  const result=await request('/app/v1/accounts'); expect(result.httpStatus).toBe(401); expect(result.code).toBe(401);
 });
 it('issues fixed expiry, accepts raw JWT, rejects Bearer prefix and bad password',async () => {
  const payload=await jwtUtils.verifyToken({env},tokens[1]); expect(payload.exp-payload.iat).toBe(30*24*3600);
  expect((await request('/app/v1/accounts',tokens[1])).data.map(x=>x.id)).toEqual([1]);
  expect((await request('/app/v1/accounts',`Bearer ${tokens[1]}`)).code).toBe(401);
  expect((await request('/app/v1/login',null,'POST',{email:'user1@example.com',password:'wrong'})).code).toBe(401);
 });
 it('revokes only current device and rejects cryptographically valid expired tokens',async () => {
  const second=await request('/app/v1/login',null,'POST',{email:'user1@example.com',password:'fixture-password'});
  const payload=await jwtUtils.verifyToken({env},tokens[1]);
  const expired=await jwtUtils.generateToken({env},{...payload,exp:Math.floor(Date.now()/1000)-1});
  expect((await request('/app/v1/accounts',expired)).code).toBe(401);
  for (const exp of [0,null,'not-a-timestamp']) {
   const invalid=await jwtUtils.generateToken({env},{...payload,exp});
   expect((await request('/app/v1/accounts',invalid)).code).toBe(401);
  }
  expect((await request('/app/v1/logout',tokens[1],'DELETE')).code).toBe(200);
  expect((await request('/app/v1/accounts',tokens[1])).code).toBe(401);
  expect((await request('/app/v1/accounts',second.data.token)).code).toBe(200);
 });
 it('revokes native devices atomically on password change or administrative ban',async () => {
  await env.db.prepare("UPDATE user SET password='changed-by-admin' WHERE user_id=1").run();
  expect((await request('/app/v1/accounts',tokens[1])).code).toBe(401);
  expect((await env.db.prepare('SELECT COUNT(*) n FROM app_session WHERE user_id=1').first()).n).toBe(0);
  expect((await request('/app/v1/accounts',tokens[2])).code).toBe(200);
  await env.db.prepare('UPDATE user SET status=1 WHERE user_id=2').run();
  expect((await request('/app/v1/accounts',tokens[2])).code).toBe(401);
 });
 it('keeps existing legacy sessions functional and denies broad auth prefix bypasses',async () => {
  const legacy=await legacyToken();
  expect((await request('/account/list',legacy)).code).toBe(200);
  for (const path of ['/login-evil','/passkey/login-evil','/test','/test/arbitrary']) expect((await request(path)).code).toBe(401);
 });
 it('isolates messages, actions, account selectors, sync cursors and replies by user',async () => {
  expect((await request('/app/v1/messages/21',tokens[1])).code).toBe(404);
  expect((await request('/app/v1/actions',tokens[1],'POST',action('read',true,21))).code).toBe(404);
  const wrongAccount=await request('/app/v1/messages?accountId=2',tokens[1]); expect(wrongAccount.data.messages).toEqual([]);
  const cursor=(await request('/app/v1/sync',tokens[2])).data.cursor;
  expect((await request(`/app/v1/sync?cursor=${encodeURIComponent(cursor)}`,tokens[1])).data.reset).toBe(true);
  expect((await request('/app/v1/send',tokens[1],'POST',{...send(),replyToId:21})).code).toBe(404);
  expect((await request('/app/v1/send',tokens[1],'POST',{...send(),accountId:2})).code).toBe(404);
 });
 it('denies attachment IDOR, deleted parents and public raw object access',async () => {
  await env.db.prepare("INSERT INTO attachments(att_id,user_id,email_id,account_id,key,filename,mime_type,size) VALUES (1,1,11,1,'attachments/private.txt','private.txt','text/html',6)").run();
  await env.r2.put('attachments/private.txt','secret');
  await env.kv.put('attachments/private.txt','secret',{metadata:{contentType:'text/html'}});
  const own=await raw('/app/v1/attachments/1',tokens[1]); expect(own.status).toBe(200); expect(await own.text()).toBe('secret'); expect(own.headers.get('Content-Disposition')).toContain('attachment'); expect(own.headers.get('X-Content-Type-Options')).toBe('nosniff');
  expect((await raw('/app/v1/attachments/1',tokens[2])).status).toBe(404);
  expect((await request('/oss/attachments/private.txt',tokens[2])).code).toBe(404);
  expect((await request('/oss/attachments/private.txt')).code).toBe(401);
  expect((await (await rawUrl('/attachments/private.txt')).json()).code).toBe(401);
  expect((await (await rawUrl('/attachments/private.txt',tokens[2])).json()).code).toBe(404);
  expect(await (await rawUrl('/attachments/private.txt',tokens[1])).text()).toBe('secret');
  await env.db.prepare('UPDATE email SET is_del=1 WHERE email_id=11').run();
  expect((await raw('/app/v1/attachments/1',tokens[1])).status).toBe(404);
 });
 it('denies legacy reply IDOR before sending provider headers or body',async () => {
  const legacy=await legacyToken();
  const result=await request('/email/send',legacy,'POST',{accountId:1,sendType:'reply',emailId:21,receiveEmail:['recipient@outside.invalid'],subject:'fixture',text:'hello',content:'<p>hello</p>',attachments:[]});
  expect(result.code).not.toBe(200);
  expect(await env.db.prepare('SELECT COUNT(*) n FROM email').first()).toEqual({n:3});
 });
 it('authorizes Unicode attachment keys and normalizes inline references without exposing object keys',async () => {
  const key='attachments/測試 圖片.png',encoded=key.split('/').map(encodeURIComponent).join('/');
  await env.db.prepare("INSERT INTO attachments(att_id,user_id,email_id,account_id,key,filename,mime_type,size,type,content_id) VALUES (3,1,11,1,?,'圖片.png','image/png',3,1,'<fixture-image>')").bind(key).run();
  await env.r2.put(key,'png');
  await env.db.prepare('UPDATE email SET content=? WHERE email_id=11').bind(`<p>Inline</p><img src="/api/oss/${encoded}"><img src="cid:fixture-image">`).run();
  const mail=(await request('/app/v1/messages/11',tokens[1])).data;
  expect(mail.attachments).toEqual([]);
  expect(mail.inlineAttachments).toEqual([{id:3,name:'圖片.png',mimeType:'image/png',size:3,reference:'cid:cloud-mail-3'}]);
  expect(mail.html.match(/cid:cloud-mail-3/g)).toHaveLength(2);
  expect(mail.html).not.toContain(encoded);
  expect(await (await raw(`/oss/${encoded}`,tokens[1])).text()).toBe('png');
  expect((await request(`/oss/${encoded}`,tokens[2])).code).toBe(404);
 });
 it('decodes attachment object keys exactly once',async () => {
  const key='attachments/literal%2Fname.txt';
  await env.db.prepare("INSERT INTO attachments(att_id,user_id,email_id,account_id,key,filename,mime_type,size) VALUES (4,1,11,1,?,'literal.txt','text/plain',7)").bind(key).run();
  await env.r2.put(key,'literal');
  const encoded=key.split('/').map(encodeURIComponent).join('/');
  expect(await (await raw(`/oss/${encoded}`,tokens[1])).text()).toBe('literal');
  // A second decode would select another object or bypass association lookup.
  expect((await request('/oss/attachments/literal%2Fname.txt',tokens[1])).code).toBe(404);
 });
 it('bounds actual attachment bytes even when metadata underreports size and strips malicious filename headers',async () => {
  await env.db.prepare('INSERT INTO attachments(att_id,user_id,email_id,account_id,key,filename,mime_type,size) VALUES (2,1,11,1,?,?,?,1)').bind('attachments/large','../../unsafe\r\nInjected: yes.html','text/html').run();
  await env.r2.put('attachments/large',new Uint8Array(25*1024*1024+1));
  expect((await raw('/app/v1/attachments/2',tokens[1])).status).toBe(413);
  await env.r2.put('attachments/large','safe');
  const response=await raw('/app/v1/attachments/2',tokens[1]);expect(response.status).toBe(200);
  expect(response.headers.get('Content-Type')).toBe('application/octet-stream');expect(response.headers.get('Content-Disposition')).not.toMatch(/[\r\n]/);expect(response.headers.get('Injected')).toBeNull();
  expect(response.headers.get('Content-Length')).toBe('4');expect(await response.text()).toBe('safe');
 });
 it('honors role permissions instead of expanding privileges for native clients',async () => {
  await env.db.prepare('DELETE FROM role_perm WHERE perm_id IN (2,3)').run();
  expect((await request('/app/v1/actions',tokens[1],'POST',action('delete',true))).code).toBe(403);
  expect((await request('/app/v1/send',tokens[1],'POST',send())).code).toBe(403);
  expect((await request('/app/v1/send/release',tokens[1],'POST',{operationId:'fixture-release'})).code).toBe(403);
 });
 it('bounds repeated login attempts and rejects invalid search dates and filters',async () => {
  const responses=[];
  for(let i=0;i<21;i++) responses.push(await request('/app/v1/login',null,'POST',{email:'user1@example.com',password:'incorrect'}));
  expect(responses.at(-1).code).toBe(429);expect(responses.at(-1).httpStatus).toBe(429);
  const limited=await raw('/app/v1/login',null,'POST',{email:'user1@example.com',password:'incorrect'});
  expect(limited.status).toBe(429);expect(limited.headers.get('Retry-After')).toMatch(/^[1-9]\d*$/);
  expect(Number(limited.headers.get('Retry-After'))).toBeLessThanOrEqual(300);
  for(const query of ['after=not-a-date','read=maybe','hasAttachment=maybe','folder=admin']) expect((await request(`/app/v1/messages?${query}`,tokens[1])).code).toBe(400);
  for(const limit of ['1.5','Infinity','NaN']) for(const path of ['messages','sync']) expect((await request(`/app/v1/${path}?limit=${limit}`,tokens[1])).code).toBe(400);
 });
});

describe('D1 transactional sync and offline action reconciliation', () => {
 it('syncs more than 100 messages across bounded pages without dropping or duplicating remote IDs',async () => {
  await env.db.batch(Array.from({length:125},(_,i)=>env.db.prepare("INSERT INTO email(email_id,user_id,account_id,send_email,subject,text) VALUES (?,1,1,'fixture@outside.invalid',?,'fixture body')").bind(100+i,`Paged ${i}`)));
  const ids=[];let cursor='',pages=0;
  do {
   const page=(await request(`/app/v1/sync?limit=20${cursor?`&cursor=${encodeURIComponent(cursor)}`:''}`,tokens[1])).data;
   expect(page.messages.length).toBeLessThanOrEqual(10); ids.push(...page.messages.map(x=>x.id)); cursor=page.cursor; pages++;
   if(!page.hasMore)break;
   expect(pages).toBeLessThan(14);
  }while(true);
  expect(ids).toHaveLength(127); expect(new Set(ids).size).toBe(127); expect(pages).toBe(13);
  expect((await request(`/app/v1/sync?cursor=${encodeURIComponent(cursor)}`,tokens[1])).data.messages).toEqual([]);
 });
 it('keeps a malformed legacy timestamp from preventing whole mailbox synchronization',async () => {
  await env.db.prepare("UPDATE email SET create_time='historically-malformed' WHERE email_id=11").run();
  const page=await request('/app/v1/sync',tokens[1]); expect(page.code).toBe(200);
  expect(page.data.messages.find(x=>x.id===11).receivedAt).toBe('1970-01-01T00:00:00Z');
 });
 it('pages initial state without duplicates and captures newly arriving messages next cycle',async () => {
  const first=await request('/app/v1/sync?limit=1',tokens[1]); expect(first.data.reset).toBe(true); expect(first.data.hasMore).toBe(true);
  await insertMail(13,1,'Arrived while paging');
  const next=await request(`/app/v1/sync?limit=1&cursor=${encodeURIComponent(first.data.cursor)}`,tokens[1]);
  expect(next.data.messages.map(x=>x.id)).not.toContain(13); expect(next.data.hasMore).toBe(false);
  const following=await request(`/app/v1/sync?cursor=${encodeURIComponent(next.data.cursor)}`,tokens[1]); expect(following.data.messages.map(x=>x.id)).toContain(13);
  expect(new Set([...first.data.messages,...next.data.messages].map(x=>x.id)).size).toBe(2);
 });
 it('tracks legacy read, star, deletion, attachment and account transfer writes with tombstones',async () => {
  let cursor=(await request('/app/v1/sync',tokens[1])).data.cursor;
  await env.db.prepare('UPDATE email SET unread=1 WHERE email_id=11').run();
  await env.db.prepare('INSERT INTO star(user_id,email_id) VALUES (1,11)').run();
  let page=(await request(`/app/v1/sync?cursor=${encodeURIComponent(cursor)}`,tokens[1])).data;
  const message=page.messages.find(x=>x.id===11); expect(message.read).toBe(true); expect(message.starred).toBe(true); cursor=page.cursor;
  await env.db.prepare("INSERT INTO attachments(user_id,email_id,account_id,key,filename,size) VALUES (1,11,1,'attachments/a','a.txt',1)").run();
  page=(await request(`/app/v1/sync?cursor=${encodeURIComponent(cursor)}`,tokens[1])).data; expect(page.messages[0].attachments).toHaveLength(1); cursor=page.cursor;
  await env.db.prepare('DELETE FROM email WHERE email_id=12').run();
  page=(await request(`/app/v1/sync?cursor=${encodeURIComponent(cursor)}`,tokens[1])).data; expect(page.messages.find(x=>x.id===12).deleted).toBe(true); cursor=page.cursor;
  await env.db.prepare('UPDATE account SET user_id=2 WHERE account_id=1').run();
  page=(await request(`/app/v1/sync?cursor=${encodeURIComponent(cursor)}`,tokens[1])).data; expect(page.accounts).toEqual([]); expect(page.messages.find(x=>x.id===11).deleted).toBe(true);
 });
 it('safely resets invalid or forged cursors',async () => {
  for (const cursor of ['garbage','eyJ2IjoxLCJ1c2VySWQiOjJ9.fake']) expect((await request(`/app/v1/sync?cursor=${cursor}`,tokens[1])).data.reset).toBe(true);
  const cursor=(await request('/app/v1/sync',tokens[1])).data.cursor;
  await env.db.prepare("UPDATE app_sync_meta SET epoch='new-reviewed-epoch' WHERE id=1").run();
  expect((await request(`/app/v1/sync?cursor=${encodeURIComponent(cursor)}`,tokens[1])).data.reset).toBe(true);
 });
 it('emits both owners after message transfer and tombstones physical account deletion',async () => {
  let oldCursor=(await request('/app/v1/sync',tokens[1])).data.cursor;
  let newCursor=(await request('/app/v1/sync',tokens[2])).data.cursor;
  await env.db.prepare('UPDATE email SET user_id=2,account_id=2 WHERE email_id=11').run();
  let old=(await request(`/app/v1/sync?cursor=${encodeURIComponent(oldCursor)}`,tokens[1])).data;
  let current=(await request(`/app/v1/sync?cursor=${encodeURIComponent(newCursor)}`,tokens[2])).data;
  expect(old.messages.find(x=>x.id===11)).toMatchObject({deleted:true,text:'',html:'',attachments:[]});
  expect(current.messages.find(x=>x.id===11)).toMatchObject({deleted:false,accountId:2}); oldCursor=old.cursor;newCursor=current.cursor;
  await env.db.prepare('DELETE FROM account WHERE account_id=2').run();
  current=(await request(`/app/v1/sync?cursor=${encodeURIComponent(newCursor)}`,tokens[2])).data;
  expect(current.accounts).toEqual([]); expect(current.messages.map(x=>x.deleted)).toEqual([true,true]);
  expect((await request('/app/v1/actions',tokens[2],'POST',action('read',true,11))).code).toBe(404);
 });
 it('replays idempotent action once, rejects changed payload and reconciles multiple devices',async () => {
  const before=await env.db.prepare('SELECT COUNT(*) n FROM app_change_log').first();
  const first=await request('/app/v1/actions',tokens[1],'POST',action('star',true)); expect(first.data.message.starred).toBe(true);
  expect((await request('/app/v1/actions',tokens[1],'POST',action('star',true))).code).toBe(200);
  expect((await request('/app/v1/actions',tokens[1],'POST',action('star',false))).code).toBe(409);
  const after=await env.db.prepare('SELECT COUNT(*) n FROM app_change_log').first(); expect(after.n-before.n).toBe(1);
  await request('/app/v1/actions',tokens[1],'POST',action('delete',true));
  await request('/app/v1/actions',tokens[1],'POST',action('delete',false,11,'fixture-undo'));
  expect((await request('/app/v1/messages/11',tokens[1])).data.deleted).toBe(false);
 });
 it('rejects stale offline operations after a message moves between a user’s addresses',async () => {
  await env.db.prepare("INSERT INTO account(account_id,email,name,user_id) VALUES (3,'second@example.com','Second',1)").run();
  const post = payload => request('/app/v1/actions',tokens[1],'POST',payload);
  const mark = action('important',true);
  expect((await post({...mark,accountId:1})).data.message.important).toBe(true);
  await env.db.prepare('UPDATE email SET account_id=3 WHERE email_id=11').run();
  for (const kind of ['read','star','archive','spam','important','delete']) {
   expect((await post({...action(kind,true,11,`old-address-${kind}`),accountId:1})).code).toBe(404);
  }
  expect(await env.db.prepare("SELECT 1 FROM app_action WHERE operation_id LIKE 'old-address-%'").first()).toBeNull();
  const message = (await request('/app/v1/messages/11',tokens[1])).data;
  expect(message).toMatchObject({accountId:3,folder:'inbox',read:false,starred:false,important:false,deleted:false});
  expect((await post({...action('star',true,11,'old-address-star'),accountId:3})).data.message.starred).toBe(true);
  expect((await post({...mark,accountId:1})).code).toBe(404);
 });

 it('treats address as an ownership precondition when upgrading an in-flight operation',async () => {
  const post = payload => request('/app/v1/actions',tokens[1],'POST',payload);
  const payload = action('read',true);
  for (const accountId of ['1',0,-1,1.1,true,null]) {
   expect((await post({...payload,accountId})).code).toBe(400);
  }
  expect((await post(payload)).code).toBe(200);
  const top = () => env.db.prepare('SELECT MAX(seq) AS seq FROM app_change_log').first('seq');
  const before = await top();
  expect((await post({...payload,accountId:1})).code).toBe(200);
  expect(await top()).toBe(before);
  expect((await post({...payload,accountId:1,value:false})).code).toBe(409);
 });

 it('serializes concurrent identical action replay and rejects a concurrent changed payload',async () => {
  const responses=await Promise.all([request('/app/v1/actions',tokens[1],'POST',action('read',true)),request('/app/v1/actions',tokens[1],'POST',action('read',true)),request('/app/v1/actions',tokens[1],'POST',action('read',false))]);
  expect(responses.filter(x=>x.code===200).length).toBeGreaterThanOrEqual(1); expect(responses.filter(x=>x.code===409).length).toBeGreaterThanOrEqual(1);
  expect((await env.db.prepare("SELECT COUNT(*) n FROM app_action WHERE operation_id='fixture-read'").first()).n).toBe(1);
  const row=await env.db.prepare('SELECT unread FROM email WHERE email_id=11').first();
  const successful=responses.find(x=>x.code===200); expect(successful.data.message.read).toBe(row.unread===1);
 });
 it('combines sender, To address, subject and star filters across owned mail and legacy recipients', async () => {
  await request('/app/v1/actions', tokens[1], 'POST', action('star', true));
  const ids = async query => (await request(`/app/v1/messages?${query}`,tokens[1])).data.messages.map(message => message.id);
  expect(await ids('from=SENDER&subject=Sunrise&to=USER1%40example.com&q=beyond&starred=true')).toEqual([11]);
  expect(await ids('subject=Sender')).toEqual([]);
  expect(await ids('to=address')).toEqual([]);
  expect(await ids('to=user2')).toEqual([]);
  expect(await ids('starred=false')).toEqual([12]);
  await env.db.prepare("UPDATE email SET cc=?,bcc=? WHERE email_id=12")
   .bind('[{"address":"team@example.com"}]', '["hidden@example.com"]').run();
  expect(await ids('cc=team')).toEqual([12]);
  expect(await ids('bcc=hidden')).toEqual([]);
  await env.db.prepare("UPDATE email SET type=1 WHERE email_id=12").run();
  expect(await ids('cc=TEAM&bcc=hidden')).toEqual([12]);
  await env.db.prepare("UPDATE email SET recipient=? WHERE email_id=12").bind('["legacy@example.com"]').run();
  expect(await ids('to=legacy')).toEqual([12]);
  await env.db.prepare("UPDATE email SET recipient='legacy text' WHERE email_id=12").run();
  expect(await ids('to=legacy')).toEqual([]);
  for (const query of ['starred=no', 'after=2025-02-29', 'from='+'a'.repeat(201), 'to='+'a'.repeat(201), 'subject='+'a'.repeat(201)]) {
   expect((await request(`/app/v1/messages?${query}`,tokens[1])).code).toBe(400);
  }
 });
 it('searches complete authorized body data and applies folder, unread and attachment filters',async () => {
  const result=await request('/app/v1/messages?q=beyond&read=false',tokens[1]); expect(result.data.messages.map(x=>x.id).sort()).toEqual([11,12]);
  expect((await request('/app/v1/messages?q=Other',tokens[1])).data.messages).toEqual([]);
  expect((await request('/app/v1/messages?folder=sent',tokens[1])).data.messages).toEqual([]);
  expect((await request('/app/v1/messages?hasAttachment=true',tokens[1])).data.messages).toEqual([]);
  const first=await request('/app/v1/messages?limit=1',tokens[1]); expect(first.data.next).toBeTruthy();
  const second=await request(`/app/v1/messages?limit=1&next=${encodeURIComponent(first.data.next)}`,tokens[1]); expect(second.data.messages[0].id).not.toBe(first.data.messages[0].id);
 });
 it('searches long subjects and literal wildcard characters without D1 LIKE pattern limits',async () => {
  const subject='Native HTTP E2E 12345678-1234-1234-1234-123456789abc %_測試';
  await env.db.prepare('UPDATE email SET subject=? WHERE email_id=11').bind(subject).run();
  for(const query of [subject,subject.toLowerCase(),'%_測試']) {
   const result=await request(`/app/v1/messages?q=${encodeURIComponent(query)}&`,tokens[1]);
   expect(result.code).toBe(200);expect(result.data.messages.map(x=>x.id)).toEqual([11]);
  }
  expect((await request(`/app/v1/messages?q=${encodeURIComponent('x'.repeat(200))}`,tokens[1])).data.messages).toEqual([]);
 });
});

describe('Durable send operations with an isolated Resend test double', () => {
 it('releases only a missing send and rejects later delivery under the retired ID',async () => {
  const operationId='fixture-release';
  const release=()=>request('/app/v1/send/release',tokens[1],'POST',{operationId});
  expect((await request('/app/v1/send/release',tokens[1],'POST',{operationId:'bad'})).code).toBe(400);
  expect((await request('/app/v1/send/'+operationId,tokens[1])).code).toBe(404);
  for(const response of await Promise.all([release(),release()])) {
   expect(response.data).toEqual({operationId,status:'failed',messageId:null});
  }
  expect((await request('/app/v1/send/'+operationId,tokens[2])).code).toBe(404);
  const late={...send(operationId),to:['user2@example.com'],cc:[],bcc:[]};
  expect((await request('/app/v1/send',tokens[1],'POST',late)).code).toBe(409);
  expect((await env.db.prepare('SELECT COUNT(*) n FROM email WHERE subject=?').bind(late.subject).first()).n).toBe(0);
 });

 it('allows exactly one outcome when delivery and release race for the same operation', async () => {
  const operationId = 'fixture-race-release';
  const payload = {...send(operationId), to: ['user2@example.com'], cc: [], bcc: []};
  const [delivery, release] = await Promise.all([
   request('/app/v1/send', tokens[1], 'POST', payload),
   request('/app/v1/send/release', tokens[1], 'POST', {operationId})
  ]);
  const status = await request('/app/v1/send/' + operationId, tokens[1]);
  const copies = await env.db.prepare('SELECT COUNT(*) n FROM email WHERE user_id=2 AND subject=?').bind(payload.subject).first();
  expect(release.code).toBe(200);
  if (release.data.status === 'failed') {
   expect(delivery.code).toBe(409);
   expect(status.data.status).toBe('failed');
   expect(copies.n).toBe(0);
  } else {
   expect(['pending', 'sent']).toContain(release.data.status);
   expect(delivery.data.status).toBe('sent');
   expect(status.data).toEqual(delivery.data);
   expect(copies.n).toBe(1);
  }
 });

 it('reports any real operation that beat release without overwriting its status',async () => {
  for(const status of ['pending','uncertain','sent']) {
   const operationId='fixture-claimed-'+status;
   await env.db.prepare('INSERT INTO app_send_operation(user_id,operation_id,fingerprint,status,message_id,created_at) VALUES (1,?,?,?,?,?)')
    .bind(operationId,'fingerprint',status,status==='sent'?11:null,Math.floor(Date.now()/1000)).run();
   const response=await request('/app/v1/send/release',tokens[1],'POST',{operationId});
   expect(response.data).toEqual({operationId,status,messageId:status==='sent'?11:null});
  }
 });

 it('sends authorized private inline bytes and uses actual size instead of stale metadata',async () => {
  const key='attachments/inline.png';
  await env.db.prepare("INSERT INTO attachments(att_id,user_id,email_id,account_id,key,filename,mime_type,size,type,content_id) VALUES (3,1,11,1,?,'inline.png','image/png',1,1,'<fixture-image>')").bind(key).run();
  await env.r2.put(key,'png');
  fetchMock.get('https://api.resend.com').intercept({path:'/emails',method:'POST',body:body=>{
   const p=JSON.parse(body);return p.attachments.length===1&&p.attachments[0].content==='cG5n'&&!p.attachments[0].path;
  }}).reply(200,JSON.stringify({id:'fixture-private-inline'}));
  const result=await request('/app/v1/send',tokens[1],'POST',{...send('fixture-inline-send'),html:`<p>Inline</p><img src="${key}">`});
  expect(result.code).toBe(200);expect(result.data.status).toBe('sent');
  const mail=(await request(`/app/v1/messages/${result.data.messageId}`,tokens[1])).data;
  expect(mail.inlineAttachments).toHaveLength(1);expect(mail.inlineAttachments[0].size).toBe(3);
  expect((await request('/app/v1/send',tokens[2],'POST',{...send('fixture-inline-idor'),accountId:2,html:`<img src="${key}">`})).code).toBe(404);
  // The send created a second legitimate owner association to the same object.
  // Remove every owned live parent before asserting the object is inaccessible.
  await env.db.prepare('UPDATE email SET is_del=1 WHERE user_id=1').run();
  expect((await request('/app/v1/send',tokens[1],'POST',{...send('fixture-inline-deleted'),html:`<img src="${key}">`})).code).toBe(404);
 });
 it('rejects CRLF in legacy Message-ID before creating provider threading headers',async () => {
  await env.db.prepare('UPDATE email SET message_id=? WHERE email_id=11').bind('<fixture@invalid>\r\nBcc: injected@outside.invalid').run();
  expect((await request('/app/v1/send',tokens[1],'POST',{...send('fixture-invalid-thread'),replyToId:11})).code).toBe(400);
  expect((await env.db.prepare('SELECT COUNT(*) n FROM email').first()).n).toBe(3);
 });
 it('reserves send quotas atomically across concurrent native requests',async () => {
  await env.db.prepare("UPDATE role SET send_count=1,send_type='count' WHERE role_id=1").run();
  const responses=await Promise.all(['fixture-quota-a','fixture-quota-b'].map(operationId=>request('/app/v1/send',tokens[1],'POST',{...send(operationId),to:['user2@example.com'],cc:[],bcc:[]})));
  expect(responses.filter(x=>x.code===200&&x.data.status==='sent')).toHaveLength(1);
  expect(responses.filter(x=>x.code===403)).toHaveLength(1);
  expect((await env.db.prepare('SELECT send_count FROM user WHERE user_id=1').first()).send_count).toBe(1);
  expect((await env.db.prepare("SELECT COUNT(*) n FROM email WHERE type=1 AND user_id=1").first()).n).toBe(1);
 });
 it('binds native replies to the address of the original even with two owned addresses', async () => {
  await env.db.prepare("INSERT INTO account(account_id,email,name,user_id) VALUES (3,'second@example.com','Second',1)").run();
  const payload = {...send('fixture-mismatched-reply'),accountId:3,replyToId:11,to:['user2@example.com'],cc:[],bcc:[]};
  expect((await request('/app/v1/send',tokens[1],'POST',payload)).code).toBe(400);
  expect((await request('/app/v1/send/fixture-mismatched-reply',tokens[1])).code).toBe(404);
 });
 it('claims concurrent requests once and preserves reply threading headers',async () => {
  let wireMessageId;
  fetchMock.get('https://api.resend.com').intercept({path:'/emails',method:'POST',body:body=>{const p=JSON.parse(body);wireMessageId=p.headers['Message-ID'];return /^<[^<>\s]+@example\.com>$/.test(wireMessageId)&&p.headers['in-reply-to']==='<fixture@invalid>'&&p.headers.references==='<fixture@invalid>'&&p.cc[0]==='cc@outside.invalid'&&p.bcc[0]==='bcc@outside.invalid';}}).reply(200,JSON.stringify({id:'fixture-concurrent-send'}));
  const responses=await Promise.all([request('/app/v1/send',tokens[1],'POST',{...send('fixture-concurrent'),replyToId:11}),request('/app/v1/send',tokens[1],'POST',{...send('fixture-concurrent'),replyToId:11})]);
  expect(responses.map(x=>x.code)).toEqual([200,200]);
  const status=await request('/app/v1/send/fixture-concurrent',tokens[1]); expect(status.data.status).toBe('sent');
  expect((await env.db.prepare("SELECT COUNT(*) n FROM email WHERE resend_email_id='fixture-concurrent-send'").first()).n).toBe(1);
  expect((await env.db.prepare("SELECT message_id FROM email WHERE resend_email_id='fixture-concurrent-send'").first()).message_id).toBe(wireMessageId);
 });
 it('delivers internal mail and attachments without leaking BCC to received copies',async () => {
  const result=await request('/app/v1/send',tokens[1],'POST',{...send('fixture-internal'),to:['user2@example.com'],cc:[],bcc:['user1@example.com'],attachments:[{name:'note.txt',mimeType:'text/plain',contentBase64:'YQ=='}]});
  expect(result.data.status).toBe('sent');
  const sentMail=(await request(`/app/v1/messages/${result.data.messageId}`,tokens[1])).data; expect(sentMail.bcc).toEqual(['user1@example.com']); expect(sentMail.attachments).toHaveLength(1);
  const receiver=(await request('/app/v1/messages?folder=inbox&q=Synthetic',tokens[2])).data.messages; expect(receiver).toHaveLength(1);expect(receiver[0].bcc).toEqual([]);expect(receiver[0].to).toEqual(['user2@example.com']);expect(receiver[0].attachments).toHaveLength(1);
  expect(await (await raw(`/app/v1/attachments/${receiver[0].attachments[0].id}`,tokens[2])).text()).toBe('a');
  expect((await raw(`/app/v1/attachments/${sentMail.attachments[0].id}`,tokens[2])).status).toBe(404);
 });
 it('forwards CC/BCC and provider idempotency, writes one sent copy and never resends on replay',async () => {
  fetchMock.get('https://api.resend.com').intercept({path:'/emails',method:'POST',headers:headers=>Boolean(headers['idempotency-key'])}).reply(200,JSON.stringify({id:'fixture-resend-id'}));
  const first=await request('/app/v1/send',tokens[1],'POST',send()); expect(first.code).toBe(200); expect(first.data.status).toBe('sent');
  const again=await request('/app/v1/send',tokens[1],'POST',send()); expect(again.data.messageId).toBe(first.data.messageId);
  const mail=await request(`/app/v1/messages/${first.data.messageId}`,tokens[1]); expect(mail.data.cc).toEqual(['cc@outside.invalid']); expect(mail.data.bcc).toEqual(['bcc@outside.invalid']);
  expect((await env.db.prepare("SELECT COUNT(*) n FROM email WHERE resend_email_id='fixture-resend-id'").first()).n).toBe(1);
  expect((await request('/app/v1/send',tokens[1],'POST',{...send(),subject:'Changed'})).code).toBe(409);
 });
 it('persists uncertain provider failures and does not blindly resend',async () => {
  fetchMock.get('https://api.resend.com').intercept({path:'/emails',method:'POST'}).replyWithError(new Error('Synthetic interrupted response'));
  const first=await request('/app/v1/send',tokens[1],'POST',send('fixture-uncertain')); expect(first.data.status).toBe('uncertain');
  expect((await request('/app/v1/send',tokens[1],'POST',send('fixture-uncertain'))).data.status).toBe('uncertain');
  expect((await request('/app/v1/send/fixture-uncertain',tokens[2])).code).toBe(404);
 });
 it('rejects malformed addresses, oversized attachment counts and unsafe filenames before provider call',async () => {
  for (const payload of [{...send(),to:['not-email']},{...send(),attachments:[{name:'../secret',mimeType:'text/plain',contentBase64:'YQ=='}]}]) expect((await request('/app/v1/send',tokens[1],'POST',payload)).code).toBe(400);
  expect((await request('/app/v1/send',tokens[1],'POST',{...send(),attachments:Array.from({length:11},()=>({name:'x',mimeType:'text/plain',contentBase64:'YQ=='}))})).code).toBe(413);
 });
});

describe('Additive mail organization with archive, spam and important', () => {
 const org=(kind,value,id=11,operationId=`fixture-${kind}`)=>({operationId,messageId:id,kind,value});
 const insertSent=async(id,userId)=>env.db.prepare("INSERT INTO email(email_id,user_id,account_id,send_email,name,subject,text,content,recipient,type,unread) VALUES (?,?,?,'user@example.com','Me','Sent fixture','body','<p>x','[]',1,0)").bind(id,userId,userId).run();
 const orgRow=(id,userId=1)=>env.db.prepare('SELECT folder,important FROM app_mail_organization WHERE user_id=? AND email_id=?').bind(userId,id).first();

 it('reports capability, default fields and emits sync events for organization writes',async () => {
  const page=(await request('/app/v1/sync',tokens[1])).data;
  expect(page.canOrganize).toBe(true);
  const message=page.messages.find(x=>x.id===11);
  expect(message).toMatchObject({folder:'inbox',important:false});
  const cursor=page.cursor;
  await request('/app/v1/actions',tokens[1],'POST',org('important',true));
  const next=(await request(`/app/v1/sync?cursor=${encodeURIComponent(cursor)}`,tokens[1])).data;
  expect(next.messages.find(x=>x.id===11)).toMatchObject({important:true,folder:'inbox'});
  await env.db.prepare('DELETE FROM email WHERE email_id=12').run();
  const tomb=(await request(`/app/v1/sync?cursor=${encodeURIComponent(next.cursor)}`,tokens[1])).data.messages.find(x=>x.id===12);
  expect(tomb).toMatchObject({deleted:true,important:false,folder:'inbox'});
 });

 it('files and unfiles archive and spam idempotently with direct moves',async () => {
  const first=await request('/app/v1/actions',tokens[1],'POST',org('archive',true));
  expect(first.data.message).toMatchObject({folder:'archive',starred:false});
  expect((await request('/app/v1/actions',tokens[1],'POST',org('archive',true))).code).toBe(200);
  expect((await request('/app/v1/actions',tokens[1],'POST',{...org('archive',true),value:false})).code).toBe(409);
  expect((await orgRow(11)).folder).toBe('archive');
  const moved=await request('/app/v1/actions',tokens[1],'POST',org('spam',true,11,'fixture-spam-1'));
  expect(moved.data.message.folder).toBe('spam');
  expect((await orgRow(11)).folder).toBe('spam');
  // Unfiling with the wrong kind is a no-op; with the matching kind it returns to inbox.
  const wrong=await request('/app/v1/actions',tokens[1],'POST',org('archive',false,11,'fixture-unfile-wrong'));
  expect(wrong.data.message.folder).toBe('spam');
  const right=await request('/app/v1/actions',tokens[1],'POST',org('spam',false,11,'fixture-unfile-right'));
  expect(right.data.message.folder).toBe('inbox');
  expect(await orgRow(11)).toBeNull();
 });

 it('maintains star state independently on every filing and unfiling path',async () => {
  const act = async (kind, value, id) => {
   const result = await request('/app/v1/actions',tokens[1],'POST',org(kind,value,11,id));
   expect(result.code).toBe(200);
   return result.data.message;
  };
  for (const kind of ['important','archive','spam']) {
   expect((await act(kind,true,`first-${kind}`)).starred).toBe(false);
   await act('star',true,`star-${kind}`);
   expect((await act(kind,false,`remove-${kind}`)).starred).toBe(true);
   await act('star',false,`unstar-${kind}`);
  }
 });

 it('never files deleted mail or consumes the rejected operation ID',async () => {
  await env.db.prepare('UPDATE email SET is_del=1 WHERE email_id=11').run();
  for(const kind of ['important','archive','spam']) {
   expect((await request('/app/v1/actions',tokens[1],'POST',org(kind,true))).code).toBe(404);
  }
  expect(await orgRow(11)).toBeNull();
  expect(await env.db.prepare('SELECT 1 FROM app_action WHERE user_id=1').first()).toBeNull();
  await env.db.prepare('UPDATE email SET is_del=0 WHERE email_id=11').run();
  expect((await request('/app/v1/actions',tokens[1],'POST',org('archive',true))).data.message.folder).toBe('archive');
 });

 it('keeps important independent of folder and allows it on sent mail',async () => {
  await insertSent(31,1);
  expect((await request('/app/v1/actions',tokens[1],'POST',org('archive',true,31,'fixture-sent-arch'))).code).toBe(403);
  expect((await request('/app/v1/actions',tokens[1],'POST',org('spam',false,31,'fixture-sent-spam'))).code).toBe(403);
  const sent=await request('/app/v1/actions',tokens[1],'POST',org('important',true,31,'fixture-sent-imp'));
  expect(sent.data.message).toMatchObject({folder:'sent',important:true});
  await request('/app/v1/actions',tokens[1],'POST',org('important',true,11,'fixture-imp-1'));
  await request('/app/v1/actions',tokens[1],'POST',org('archive',true,11,'fixture-arch-1'));
  expect(await orgRow(11)).toMatchObject({folder:'archive',important:1});
  const both=(await request('/app/v1/messages/11',tokens[1])).data;
  expect(both).toMatchObject({folder:'archive',important:true});
  await request('/app/v1/actions',tokens[1],'POST',org('important',false,11,'fixture-imp-0'));
  expect(await orgRow(11)).toMatchObject({folder:'archive',important:0});
  // Unmarking inbox mail retires the sparse row entirely.
  await request('/app/v1/actions',tokens[1],'POST',org('important',true,12,'fixture-imp-12'));
  await request('/app/v1/actions',tokens[1],'POST',org('important',false,12,'fixture-unimp-12'));
  expect(await orgRow(12)).toBeNull();
 });

 it('isolates organization across users and guards missing or unowned mail',async () => {
  expect((await request('/app/v1/actions',tokens[1],'POST',org('archive',true,21,'fixture-idor-arch'))).code).toBe(404);
  expect((await request('/app/v1/actions',tokens[1],'POST',org('archive',true,99,'fixture-missing'))).code).toBe(404);
  expect((await request('/app/v1/actions',tokens[1],'POST',org('important',true,21,'fixture-idor-imp'))).code).toBe(404);
  expect(await orgRow(21,2)).toBeNull();
 });

 it('filters folders with archive-inclusive and spam-exclusive defaults',async () => {
  await request('/app/v1/actions',tokens[1],'POST',org('archive',true,11,'fixture-f-arch'));
  await request('/app/v1/actions',tokens[1],'POST',org('spam',true,12,'fixture-f-spam'));
  await request('/app/v1/actions',tokens[1],'POST',org('important',true,12,'fixture-f-imp'));
  const ids=async query=>(await request(`/app/v1/messages?${query}`,tokens[1])).data.messages.map(m=>m.id);
  expect(await ids('')).toEqual([11]);
  expect(await ids('folder=inbox')).toEqual([]);
  expect(await ids('folder=archive')).toEqual([11]);
  expect(await ids('folder=spam')).toEqual([12]);
  expect(await ids('folder=spam&important=true')).toEqual([12]);
  expect(await ids('folder=spam&important=false')).toEqual([]);
  await request('/app/v1/actions',tokens[1],'POST',org('star',true,12,'fixture-f-star'));
  expect(await ids('folder=spam&starred=true')).toEqual([12]);
  expect(await ids('folder=starred')).toEqual([]);
  expect(await ids('folder=important')).toEqual([]);
  expect(await ids('important=true')).toEqual([]);
  await request('/app/v1/actions',tokens[1],'POST',org('important',true,11,'fixture-f-imp-archive'));
  expect(await ids('folder=important')).toEqual([11]);
  expect((await request('/app/v1/messages?folder=trash',tokens[1])).code).toBe(400);
  expect((await request('/app/v1/messages?important=maybe',tokens[1])).code).toBe(400);
 });

 it('preserves filing across soft delete and undo but cleans physical removal and transfer',async () => {
  await request('/app/v1/actions',tokens[1],'POST',org('archive',true,11,'fixture-p-arch'));
  await request('/app/v1/actions',tokens[1],'POST',org('delete',true,11,'fixture-p-del'));
  expect(await orgRow(11)).toMatchObject({folder:'archive'});
  await request('/app/v1/actions',tokens[1],'POST',org('delete',false,11,'fixture-p-undo'));
  expect((await request('/app/v1/messages/11',tokens[1])).data.folder).toBe('archive');
  await request('/app/v1/actions',tokens[1],'POST',org('spam',true,12,'fixture-p-spam12'));
  expect(await orgRow(12)).toMatchObject({folder:'spam'});
  await env.db.prepare('DELETE FROM email WHERE email_id=12').run();
  expect(await orgRow(12)).toBeNull();
  await env.db.prepare('UPDATE email SET user_id=2,account_id=2 WHERE email_id=11').run();
  expect(await orgRow(11)).toBeNull();
 });

 it('reserves the winning operation only once and preserves filing on migration replay',async () => {
  const changes = () => env.db.prepare('SELECT COUNT(*) AS n FROM app_change_log WHERE user_id=1 AND message_id=11').first('n');
  const initial = await changes();
  const submit = kind => request('/app/v1/actions', tokens[1], 'POST', org(kind, true, 11, 'fixture-org-same'));
  const attempts = await Promise.all(['archive','spam','archive','spam'].map(submit));
  expect(attempts.map(r => r.code).sort()).toEqual([200,200,409,409]);
  const filed = await orgRow(11);
  for (const result of attempts.filter(r => r.code===200)) expect(result.data.message.folder).toBe(filed.folder);
  expect(await changes()).toBe(initial+1);
  const migration = env.TEST_MIGRATIONS.find(m => m.name === '0003_app_organization.sql');
  await env.db.batch(migration.queries.map(sql => env.db.prepare(sql)));
  expect(await orgRow(11)).toEqual(filed);
  expect(await changes()).toBe(initial+1);
  await expect(env.db.prepare("UPDATE app_mail_organization SET folder='other'").run()).rejects.toThrow(/CHECK/);
  await expect(env.db.prepare("UPDATE app_mail_organization SET important=2").run()).rejects.toThrow(/CHECK/);
  expect(await orgRow(11)).toEqual(filed);
 });

 it('rolls back filing and sync events if saving the operation fails',async () => {
  const top = () => env.db.prepare('SELECT MAX(seq) AS seq FROM app_change_log').first('seq');
  const before = await top();
  await env.db.prepare("CREATE TRIGGER fail_org BEFORE INSERT ON app_action BEGIN SELECT RAISE(ABORT,'fixture'); END").run();
  const sendAction = () => request('/app/v1/actions', tokens[1], 'POST', org('archive',true));
  expect((await sendAction()).code).toBe(500);
  expect(await orgRow(11)).toBeNull();
  expect(await top()).toBe(before);
  await env.db.prepare('DROP TRIGGER fail_org').run();
  expect((await sendAction()).code).toBe(200);
  expect(await orgRow(11)).toEqual({folder:'archive',important:0});
 });

 it('degrades cleanly when the migration is rolled back',async () => {
  for (const trigger of ['app_org_insert','app_org_update','app_org_delete','app_org_email_delete','app_org_email_transfer'])
   await env.db.prepare(`DROP TRIGGER IF EXISTS ${trigger}`).run();
  await env.db.prepare('DROP TABLE IF EXISTS app_mail_organization').run();
  const page=(await request('/app/v1/sync',tokens[1])).data;
  expect(page.canOrganize).toBe(false);
  expect(page.messages.find(x=>x.id===11)).toMatchObject({folder:'inbox',important:false});
  expect((await request('/app/v1/messages/11',tokens[1])).code).toBe(200);
  expect((await request('/app/v1/actions',tokens[1],'POST',org('archive',true))).code).toBe(400);
  expect((await request('/app/v1/actions',tokens[1],'POST',org('important',true))).code).toBe(400);
  expect((await request('/app/v1/messages?folder=archive',tokens[1])).code).toBe(400);
  expect((await request('/app/v1/messages?important=true',tokens[1])).code).toBe(400);
  expect((await request('/app/v1/messages',tokens[1])).code).toBe(200);
  expect((await request('/app/v1/actions',tokens[1],'POST',action('star',true,11,'fixture-plain-star'))).code).toBe(200);
 });
});
