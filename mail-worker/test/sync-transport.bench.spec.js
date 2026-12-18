import { env } from 'cloudflare:test';
import { beforeAll, beforeEach, describe, expect, it } from 'vitest';
import { setup } from './fixtures';
import { addMail, syncCycle } from './sync-helpers';

// Opt-in: npx vitest run test/sync-transport.bench.spec.js --mode sync-bench
// Timings are local workerd + D1 simulation. Rate-limit windows are simulated by clearing
// the isolated fixture's rate table every 120 requests; the projection adds 60 s per window.
const RATE_WINDOW = 120;
const LEGACY = 'limit=5', BATCH = 'limit=5&batch=90';
const FIRST_SYNTHETIC_ID = 1000;
let tokens;

async function measure(query) {
 await env.db.prepare('DELETE FROM app_rate_limit').run();
 let windows = 0, first = null, first100 = null;
 const started = Date.now();
 const run = await syncCycle(tokens[1], query, {
  retainPages: false, keep: digest,
  beforeRequest: async n => { if (n > 0 && n % RATE_WINDOW === 0) { await env.db.prepare('DELETE FROM app_rate_limit').run(); windows++; } },
  afterPage: (pages, cache) => {
   const elapsed = Date.now() - started;
   if (first === null && cache.size > 0) first = {requests: pages.length, ms: elapsed, messages: cache.size};
   if (first100 === null && cache.size >= 100) first100 = {requests: pages.length, ms: elapsed};
  },
 });
 const ms = Date.now() - started, requests = run.pages.length;
 const expanded = run.pages.filter(page => page.ids.length > 5);
 const regular = run.pages.filter(page => page.ids.length <= 5);
 return {
  query, requests, ms, msPerRequest: +(ms / requests).toFixed(2), first, first100,
  maxPageMessages: Math.max(...run.pages.map(p => p.ids.length)),
  maxPageBytes: Math.max(...run.pages.map(p => p.bytes)),
  maxExpandedBytes: Math.max(0, ...expanded.map(page => page.bytes)),
  maxRegularBytes: Math.max(0, ...regular.map(page => page.bytes)),
  expandedPages: expanded.length,
  totalBytes: run.pages.reduce((s, p) => s + p.bytes, 0),
  simulatedWindows: windows,
  projectedLowerBoundSeconds: (Math.ceil(requests / RATE_WINDOW) - 1) * 60 + ms / 1000,
  cache: run.cache,
 };
}

// Bounded isolate memory: compare complete DTO content through two 32-bit FNV-1a digests.
const digest = message => {
 const json = JSON.stringify(message);
 let a = 0x811c9dc5, b = 0x01000193 ^ json.length;
 for (let i = 0; i < json.length; i++) {
  const c = json.charCodeAt(i);
  a = Math.imul(a ^ c, 0x01000193);
  b = Math.imul(b ^ c, 0x5bd1e995);
 }
 return `${json.length}:${(a >>> 0).toString(16)}:${(b >>> 0).toString(16)}`;
};
const median = values => [...values].sort((a, b) => a - b)[Math.floor(values.length / 2)];
const scenarios = [
 ['small-100', 100, () => 2048],
 ['small-1000', 1000, () => 2048],
 ['small-10000', 10000, () => 2048],
 ['mixed-1000', 1000, i => i % 20 === 3 ? 300_000 : i % 20 === 11 ? 40_000 : i % 7 === 2 ? 12_000 : 2048],
];

describe.runIf(import.meta.env.MODE === 'sync-bench')('Sync transport benchmark', () => {
 beforeAll(async () => { tokens = await setup(); });
 beforeEach(async () => {
  // The delete trigger appends tombstones, so clear those events after the messages.
  await env.db.batch([
   env.db.prepare('DELETE FROM email WHERE email_id >= ?').bind(FIRST_SYNTHETIC_ID),
   env.db.prepare('DELETE FROM app_change_log WHERE message_id >= ?').bind(FIRST_SYNTHETIC_ID),
   env.db.prepare('DELETE FROM app_rate_limit'),
  ]);
  expect(await env.db.prepare('SELECT count(*) FROM email WHERE user_id=1').first('count(*)')).toBe(2);
  expect(await env.db.prepare('SELECT count(*) FROM app_change_log WHERE user_id=1').first('count(*)')).toBe(2);
 });
 for (const [name, count, size] of scenarios) {
  it(name, async () => {
   await addMail(FIRST_SYNTHETIC_ID, count, size);
   const rounds = [];
   for (let round = 0; round < 3; round++) {
    const legacy = await measure(LEGACY), batch = await measure(BATCH);
    expect(Object.fromEntries(batch.cache)).toEqual(Object.fromEntries(legacy.cache));
    expect(batch.cache.size).toBe(count + 2);
    expect(batch.maxExpandedBytes).toBeLessThanOrEqual(256 * 1024);
    expect(batch.expandedPages).toBeGreaterThan(0);
    expect(legacy.expandedPages).toBe(0);
    for (const result of [legacy, batch]) {
     delete result.cache;
     console.log('SYNC_BENCH ' + JSON.stringify({scenario: name, messages: count + 2, round, ...result}));
    }
    rounds.push({legacy, batch});
   }
   const summary = mode => ({
    requests: rounds[0][mode].requests,
    medianMs: median(rounds.map(r => r[mode].ms)),
    medianFirst100Ms: median(rounds.map(r => r[mode].first100.ms)),
    first100Requests: rounds[0][mode].first100.requests,
    firstPageMessages: rounds[0][mode].first.messages,
    medianProjectedLowerBoundSeconds: median(rounds.map(r => r[mode].projectedLowerBoundSeconds)),
    maxPageBytes: rounds[0][mode].maxPageBytes, totalBytes: rounds[0][mode].totalBytes,
    maxRegularBytes: rounds[0][mode].maxRegularBytes,
    maxExpandedBytes: rounds[0][mode].maxExpandedBytes,
    expandedPages: rounds[0][mode].expandedPages,
   });
   console.log('SYNC_BENCH_SUMMARY ' + JSON.stringify({scenario: name, messages: count + 2, legacy: summary('legacy'), batch: summary('batch')}));
  }, 1_800_000);
 }
});
