import { env } from 'cloudflare:test';
import { beforeEach, describe, expect, it } from 'vitest';
import { setup, insertMail } from './fixtures';
import jwtUtils from '../src/utils/jwt-utils';
import { addMail, bodyBytes, eventOrder, syncCycle, syncPage } from './sync-helpers';

let tokens;
beforeEach(async () => { tokens = await setup(); });
const BATCH = 'limit=5&batch=90';
const unique = ids => [...new Set(ids)];
const payload = async cursor => jwtUtils.verifyToken({env}, cursor);

describe('Opt-in batched native sync transport', () => {
 it('keeps legacy pages and cursors unchanged unless batch is requested', async () => {
  await addMail(100, 30);
  for (const query of ['limit=5', 'limit=5&batch=', 'limit=5&batch=5', 'limit=5&batch=3']) {
   const {pages, cache} = await syncCycle(tokens[1], query);
   expect(pages.map(p => p.ids.length)).toEqual([5,5,5,5,5,5,2]);
   expect(cache.size).toBe(32);
   for (const page of pages) expect(Object.keys(await payload(page.cursor)).sort()).toEqual(['after','epoch','iat','scope','until','userId','v'].sort());
  }
  const defaults = await syncCycle(tokens[1], '');
  expect(defaults.pages.map(p => p.ids.length)).toEqual([10,10,10,2]);
 });

 it('serves two native warm-up pages, then seq-ordered batches identical to legacy', async () => {
  await addMail(100, 300);
  const legacy = await syncCycle(tokens[1], 'limit=5');
  const batched = await syncCycle(tokens[1], BATCH);
  expect(batched.pages.map(p => p.ids.length)).toEqual([5,5,90,90,90,22]);
  expect(batched.pages.flatMap(p => p.ids)).toEqual(legacy.pages.flatMap(p => p.ids));
  expect(batched.pages.flatMap(p => p.ids)).toEqual(await eventOrder(1));
  expect(Object.fromEntries(batched.cache)).toEqual(Object.fromEntries(legacy.cache));
  expect((await payload(batched.pages[0].cursor)).warmup).toBe(1);
  expect((await payload(batched.pages[1].cursor)).warmup).toBeUndefined();
  expect(batched.pages.at(-1).hasMore).toBe(false);
  // The next incremental cycle is batched immediately and reaches a fixed watermark.
  await addMail(1000, 40);
  const next = await syncCycle(tokens[1], BATCH, {cursor: batched.cursor, cache: batched.cache});
  expect(next.pages.map(p => p.ids)).toEqual([Array.from({length:40},(_,i)=>1000+i)]);
  expect(next.cache.size).toBe(342);
 });

 it('bounds batches by metadata and delivers large mixed-size bodies completely in legacy-sized pages', async () => {
  const sizes = [];
  for (let i = 0; i < 160; i++) sizes.push(i % 37 === 9 ? 300_000 : i % 23 === 4 ? 20_000 : i % 11 === 6 ? 15_000 : 1_800);
  sizes[100] = 1_500_000; sizes[101] = 16_000; sizes[102] = 400;
  await addMail(100, sizes.length, i => sizes[i]);
  const legacy = await syncCycle(tokens[1], 'limit=5');
  const batched = await syncCycle(tokens[1], BATCH);
  expect(batched.pages.flatMap(p => p.ids)).toEqual(legacy.pages.flatMap(p => p.ids));
  expect(Object.fromEntries(batched.cache)).toEqual(Object.fromEntries(legacy.cache));
  for (const [i, size] of sizes.entries()) {
   const message = batched.cache.get(100 + i);
   expect(message.text.length + message.html.length).toBe(Math.floor(size / 2) * 2);
  }
  for (const page of batched.pages.slice(2)) {
   const large = page.messages.some(m => bodyBytes(m) > 16 * 1024);
   if (page.messages.length > 5) {
    expect(page.bytes).toBeLessThanOrEqual(256 * 1024);
    expect(large).toBe(false);
    expect(page.messages.reduce((sum, m) => sum + bodyBytes(m), 0)).toBeLessThanOrEqual(256 * 1024);
   }
   if (large) expect(page.messages.length).toBeLessThanOrEqual(5);
  }
  expect(batched.pages.length).toBeLessThan(legacy.pages.length);
 });

 it('counts long UTF-8 attachment names and MIME types before growing a page', async () => {
  await addMail(100, 28, () => 1024);
  const insert = env.db.prepare('INSERT INTO attachments(user_id,email_id,account_id,key,filename,mime_type,size) VALUES(1,?,1,?,?,?,1)');
  for (let id = 108; id < 128; id++) {
   await env.db.batch(Array.from({length: 4}, (_, n) =>
    insert.bind(id, `attachments/${id}-${n}`, '信'.repeat(3000), 'type/' + 'x'.repeat(1000))));
  }
  const legacy = await syncCycle(tokens[1], 'limit=5');
  const batched = await syncCycle(tokens[1], BATCH);
  expect(batched.pages.map(p => p.ids)).toEqual(legacy.pages.map(p => p.ids));
  expect(batched.pages.every(page => page.bytes <= 256 * 1024)).toBe(true);
  expect(Object.fromEntries(batched.cache)).toEqual(Object.fromEntries(legacy.cache));
 });

 it('includes inline metadata and the normalized HTML when limiting pages', async () => {
  const {cursor} = await syncCycle(tokens[1], BATCH);
  await addMail(100, 12, () => 256);
  await env.db.prepare('UPDATE email SET content=? WHERE email_id>=100')
   .bind('<img src="cid:x">'.repeat(650)).run();
  for (let id = 100; id < 112; id++) {
   await env.db.prepare(`INSERT INTO attachments(user_id,email_id,account_id,key,filename,mime_type,type,content_id)
    VALUES(1,?,1,?,'photo.png','image/png',1,'<x>')`).bind(id, `inline/${id}`).run();
  }
  const batched = await syncCycle(tokens[1], BATCH, {cursor});
  const legacy = await syncCycle(tokens[1], 'limit=5', {cursor});
  expect(batched.pages.map(p => p.ids)).toEqual(legacy.pages.map(p => p.ids));
  expect(batched.cache.get(100).html).toContain(batched.cache.get(100).inlineAttachments[0].reference);
  expect(Object.fromEntries(batched.cache)).toEqual(Object.fromEntries(legacy.cache));
 });

 it('trims escaped JSON by event sequence and resumes without losing repeated changes', async () => {
  const {cursor} = await syncCycle(tokens[1], BATCH);
  await addMail(100, 80, () => 512);
  // Control characters occupy one byte in SQLite but six in encoded JSON.
  await env.db.prepare('UPDATE email SET text=? WHERE email_id>=100').bind('\u0001'.repeat(2000)).run();
  await env.db.prepare('UPDATE email SET unread=1 WHERE email_id BETWEEN 120 AND 138').run();
  const legacy = await syncCycle(tokens[1], 'limit=5', {cursor});
  const batched = await syncCycle(tokens[1], BATCH, {cursor});
  expect(batched.pages.some(page => page.ids.length > 5)).toBe(true);
  for (const page of batched.pages) expect(page.bytes).toBeLessThanOrEqual(256 * 1024);
  expect(Object.fromEntries(batched.cache)).toEqual(Object.fromEntries(legacy.cache));
  expect((await payload(batched.cursor)).after).toEqual((await payload(legacy.cursor)).after);
 });

 it('resumes from any stored cursor with fixed watermarks while mail changes underneath', async () => {
  await addMail(100, 200);
  const first = await syncCycle(tokens[1], BATCH, {beforeRequest: async n => { if (n === 3) throw new Error('interrupted'); }}).catch(e => e);
  expect(first.message).toBe('interrupted');
  const cache = new Map(), pages = [];
  let cursor = null;
  for (let i = 0; i < 3; i++) {
   const page = await syncPage(tokens[1], BATCH, cursor);
   for (const m of page.data.messages) cache.set(m.id, m);
   pages.push(page.data.messages.map(m => m.id)); cursor = page.data.cursor;
  }
  // Retrying the same stored cursor replays identical events.
  const replayA = await syncPage(tokens[1], BATCH, cursor);
  const replayB = await syncPage(tokens[1], BATCH, cursor);
  expect(replayA.data.messages.map(m => m.id)).toEqual(replayB.data.messages.map(m => m.id));
  await addMail(5000, 3, i => i === 1 ? 500_000 : 900);
  await env.db.prepare('UPDATE email SET unread=1 WHERE email_id IN (101,250)').run();
  await env.db.prepare('UPDATE email SET is_del=1 WHERE email_id=260').run();
  await env.db.prepare('INSERT INTO star(user_id,email_id) VALUES (1,102)').run();
  const rest = await syncCycle(tokens[1], BATCH, {cursor, cache});
  const cycle = [...pages.flat(), ...rest.pages.flatMap(p => p.ids)];
  expect(cycle.filter(id => id >= 5000)).toEqual([]);
  expect(unique(cycle).length).toBe(202);
  const next = await syncCycle(tokens[1], BATCH, {cursor: rest.cursor, cache});
  expect(unique(next.pages.flatMap(p => p.ids)).sort((a,b)=>a-b)).toEqual([101,102,250,260,5000,5001,5002]);
  const authoritative = await syncCycle(tokens[1], 'limit=5');
  expect(Object.fromEntries(next.cache)).toEqual(Object.fromEntries(authoritative.cache));
  expect(next.cache.has(260)).toBe(false);
  expect(next.cache.get(101).read).toBe(true);
  expect(next.cache.get(102).starred).toBe(true);
  expect(next.cache.get(5001).text.length).toBe(250_000);
 });

 it('switches between legacy and batch modes mid-cycle without gaps or duplicates', async () => {
  await addMail(100, 150);
  const expected = await eventOrder(1);
  for (const sequence of [['limit=5','limit=5',BATCH,'limit=5',BATCH], [BATCH,BATCH,BATCH,'limit=5',BATCH]]) {
   const ids = []; let cursor = null, i = 0, more = true;
   while (more) {
    const page = await syncPage(tokens[1], sequence[Math.min(i++, sequence.length - 1)], cursor);
    ids.push(...page.data.messages.map(m => m.id)); cursor = page.data.cursor; more = page.data.hasMore;
   }
   expect(ids).toEqual(expected);
  }
 });

 it('deduplicates repeated events and emits tombstones for transfers in batch pages', async () => {
  await addMail(100, 20);
  const {cursor, cache} = await syncCycle(tokens[1], BATCH);
  for (let i = 0; i < 4; i++) await env.db.prepare('UPDATE email SET unread=? WHERE email_id=105').bind(i % 2).run();
  await insertMail(300, 1, 'New after cycle');
  let page = await syncPage(tokens[1], BATCH, cursor);
  expect(page.data.messages.map(m => m.id)).toEqual([105, 300]);
  expect(page.data.hasMore).toBe(false);
  await env.db.prepare('UPDATE account SET user_id=2 WHERE account_id=1').run();
  page = await syncPage(tokens[1], BATCH, page.data.cursor);
  expect(page.data.accounts).toEqual([]);
  expect(page.data.messages.length).toBe(23);
  expect(page.data.messages.every(m => m.deleted)).toBe(true);
  expect(cache.size).toBe(22);
 });

 it('resets forged, foreign and stale-epoch cursors into warm-up pages', async () => {
  await addMail(100, 40);
  const foreign = (await syncPage(tokens[2], BATCH)).data.cursor;
  for (const cursor of ['garbage', foreign]) {
   const page = await syncPage(tokens[1], BATCH, cursor);
   expect(page.data.reset).toBe(true);
   expect(page.data.messages.length).toBe(5);
  }
  const started = (await syncPage(tokens[1], BATCH)).data.cursor;
  const batched = await syncPage(tokens[1], BATCH, (await syncPage(tokens[1], BATCH, started)).data.cursor);
  expect(batched.data.messages.length).toBe(32);
  await env.db.prepare("UPDATE app_sync_meta SET epoch='rotated-fixture-epoch' WHERE id=1").run();
  const rotated = await syncPage(tokens[1], BATCH, batched.data.cursor);
  expect(rotated.data.reset).toBe(true);
  expect(rotated.data.messages.length).toBe(5);
 });

 it('validates and caps batch without bypassing the per-request rate limit', async () => {
  for (const batch of ['1.5','0','-2','NaN','Infinity','x']) expect((await syncPage(tokens[1], `limit=5&batch=${batch}`)).code).toBe(400);
  await addMail(100, 400);
  const {pages} = await syncCycle(tokens[1], 'limit=5&batch=1000');
  expect(Math.max(...pages.map(p => p.ids.length))).toBe(90);
  const rows = (await env.db.prepare("SELECT SUM(attempts) n FROM app_rate_limit WHERE bucket LIKE 'sync:1:%'").first()).n;
  expect(rows).toBe(6 + pages.length);
  await env.db.prepare("UPDATE app_rate_limit SET attempts=120 WHERE bucket LIKE 'sync:1:%'").run();
  const limited = await syncPage(tokens[1], BATCH);
  expect(limited.status).toBe(429);
 });
});
