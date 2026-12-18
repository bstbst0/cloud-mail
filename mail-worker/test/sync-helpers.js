import { env } from 'cloudflare:test';
import { raw } from './fixtures';

const encoder = new TextEncoder();
export const utf8 = value => encoder.encode(value).length;

/** Synthetic isolated mail for user 1. Size is split between text and HTML. */
export async function addMail(firstId, count, size = () => 2048) {
 const statements = [];
 for (let i = 0; i < count; i++) {
  const id = firstId + i, bytes = size(i), half = Math.max(1, Math.floor(bytes / 2));
  statements.push(env.db.prepare(`INSERT INTO email(email_id,user_id,account_id,send_email,name,subject,text,content,recipient,to_email,message_id,unread,create_time)
   VALUES (?,1,1,'sender@outside.invalid','Synthetic sender',?,?,?,?,'user1@example.com','<synthetic@invalid>',0,?)`)
   .bind(id, `Synthetic ${id}`, 't'.repeat(half), `<p>${'h'.repeat(Math.max(1, half - 7))}</p>`,
    JSON.stringify([{address:'user1@example.com',name:''}]), new Date(Date.UTC(2026,0,1,0,0,id % 3600)).toISOString().slice(0,19).replace('T',' ')));
 }
 for (let i = 0; i < statements.length; i += 50) await env.db.batch(statements.slice(i, i + 50));
}

export async function syncPage(token, query, cursor) {
 const response = await raw(`/app/v1/sync?${query}${cursor ? `&cursor=${encodeURIComponent(cursor)}` : ''}`, token);
 const body = await response.text();
 const json = JSON.parse(body);
 return {status: response.status, code: json.code, data: json.data, bytes: utf8(body)};
}

/** Drives one complete cycle the way the native client does and applies pages like its cache. */
export async function syncCycle(token, query, {cursor = null, cache = new Map(), beforeRequest, afterPage, keep = m => m, retainPages = true} = {}) {
 const pages = [];
 do {
  if (beforeRequest) await beforeRequest(pages.length);
  const page = await syncPage(token, query, cursor);
  if (page.code !== 200) throw new Error(`sync failed: ${JSON.stringify(page)}`);
  if (page.data.reset && pages.length === 0) cache.clear();
  for (const message of page.data.messages) message.deleted ? cache.delete(message.id) : cache.set(message.id, keep(message));
  pages.push({ids: page.data.messages.map(m => m.id), messages: retainPages ? page.data.messages : [], bytes: page.bytes, hasMore: page.data.hasMore, cursor: page.data.cursor});
  if (afterPage) afterPage(pages, cache);
  if (pages.length > 3000) throw new Error('sync did not finish');
  cursor = page.data.cursor;
 } while (pages.at(-1).hasMore);
 return {pages, cursor, cache};
}

export const bodyBytes = m => utf8(m.subject) + utf8(m.text) + utf8(m.html) + utf8(JSON.stringify([m.to, m.cc, m.bcc, m.fromName, m.fromAddress]));
export const eventOrder = async userId => (await env.db.prepare('SELECT message_id FROM app_change_log WHERE user_id=? AND message_id>0 ORDER BY seq').bind(userId).all()).results.map(r => r.message_id);
