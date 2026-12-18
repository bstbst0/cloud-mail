import { applyD1Migrations, env } from 'cloudflare:test';
import { expect, it } from 'vitest';
import { insertMail } from './fixtures';
import { mailboxSize, seedMailbox } from './http-fixture-seed.mjs';
import { schema } from './synthetic-schema.mjs';

it('keeps scaling opt-in and rejects unsupported or malformed totals', () => {
 expect(mailboxSize(undefined)).toBeUndefined();
 for (const value of ['', '0', '99', '10001', '100.0', '1e3', '100x']) {
  expect(() => mailboxSize(value)).toThrow('CLOUD_MAIL_FIXTURE_MESSAGES');
 }
});

it.each([100, 1000, 10000])('seeds exactly %i messages with a change per message', async total => {
 await env.db.batch(schema.map(sql => env.db.prepare(sql)));
 await insertMail(11, 1, 'Project sunrise');
 await insertMail(12, 1, 'Lunch agenda');
 await insertMail(21, 2, 'Other private subject');
 await seedMailbox(env.db, mailboxSize(String(total)));
 await applyD1Migrations(env.db, env.TEST_MIGRATIONS);

 const counts = await env.db.prepare(`SELECT user_id, count(*) AS emails,
   (SELECT count(*) FROM app_change_log WHERE user_id = email.user_id) AS events,
   (SELECT count(DISTINCT message_id) FROM app_change_log WHERE user_id = email.user_id) AS ids
   FROM email GROUP BY user_id ORDER BY user_id`).all();
 expect(counts.results).toEqual([
  { user_id: 1, emails: total, events: total, ids: total },
  { user_id: 2, emails: 1, events: 1, ids: 1 },
 ]);
 const newest = await env.db.prepare(`SELECT email_id FROM email WHERE user_id = 1
   ORDER BY create_time DESC LIMIT 1`).first();
 expect(newest.email_id).toBe(100 + total);
 const marker = await env.db.prepare(`SELECT instr(text, 'End of message 00006') AS position
   FROM email WHERE email_id = 106`).first();
 expect(marker.position).toBeGreaterThan(512);
});
