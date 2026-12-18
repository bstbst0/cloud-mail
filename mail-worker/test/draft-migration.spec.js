import { applyD1Migrations, env, fetchMock } from 'cloudflare:test';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';
import { insertMail, legacyToken, request, setup } from './fixtures';
import { schema } from './synthetic-schema.mjs';

const v1 = env.TEST_MIGRATIONS.find(m => m.name === '0001_app_v1.sql');
const drafts = env.TEST_MIGRATIONS.find(m => m.name === '0002_app_drafts.sql');
const organization = env.TEST_MIGRATIONS.find(m => m.name === '0003_app_organization.sql');
const runBatch = queries => env.db.batch(queries.map(query => env.db.prepare(query)));

beforeEach(() => {
    fetchMock.activate();
    fetchMock.disableNetConnect();
});
afterEach(() => fetchMock.deactivate());

async function populatedV1() {
    await runBatch(schema);
    await runBatch([
        "INSERT INTO user(user_id,email,password,salt) VALUES (1,'owner@example.invalid',hex(randomblob(32)),hex(randomblob(16)))",
        "INSERT INTO account(account_id,user_id,email) VALUES (1,1,'owner@example.invalid')",
    ]);
    await insertMail(11, 1, 'Existing message');
    await runBatch([
        'INSERT INTO star(user_id,email_id) VALUES (1,11)',
        "INSERT INTO attachments(user_id,email_id,account_id,key,filename) VALUES (1,11,1,'file','sample.txt')",
    ]);
    await applyD1Migrations(env.db, [v1]);
    await runBatch([
        'INSERT INTO app_session(token,user_id,expires_at,created_at) VALUES (hex(randomblob(16)),1,unixepoch()+600,unixepoch())',
        "INSERT INTO app_action VALUES (1,'existing-action','fixture',unixepoch())",
        "INSERT INTO app_send_operation VALUES (1,'existing-send','fixture','sent',11,unixepoch())",
    ]);
}

async function existingData() {
    const rows = await runBatch([
        'SELECT user_id,email,type,status,is_del FROM user ORDER BY user_id',
        'SELECT * FROM account ORDER BY account_id',
        'SELECT * FROM email ORDER BY email_id',
        'SELECT * FROM attachments ORDER BY att_id',
        'SELECT * FROM star ORDER BY star_id',
        'SELECT * FROM app_sync_meta',
        'SELECT * FROM app_change_log ORDER BY seq',
        'SELECT user_id,device,created_at,expires_at FROM app_session ORDER BY user_id',
        'SELECT * FROM app_action',
        'SELECT * FROM app_send_operation',
    ]);
    return rows.map(r => r.results);
}

async function expectOnlyV1(extra = []) {
    const rows = await env.db.prepare("SELECT name FROM sqlite_master WHERE name GLOB 'app_draft*' OR tbl_name GLOB 'app_draft*'").all();
    expect(rows.results).toEqual([]);
    expect((await env.db.prepare('SELECT name FROM d1_migrations ORDER BY id').all()).results).toEqual([{ name: v1.name }, ...extra]);
}

describe('Additive draft migration against synthetic D1', () => {
    it('preserves populated v1 data, accepts an explicit SQL replay and retains atomic legacy triggers', async () => {
        await populatedV1();
        const before = await existingData();
        await applyD1Migrations(env.db, [v1, drafts]);
        expect(await existingData()).toEqual(before);
        expect(await env.db.prepare('SELECT 1 FROM app_draft').first()).toBeNull();
        const body = JSON.stringify({ id: 'test-id', accountId: 1, text: 'Synthetic' });
        await env.db.prepare(`
            INSERT INTO app_draft(user_id,draft_id,version,operation_id,account_id,body,byte_count)
            VALUES (1,'test-id',1,'test-create',1,?,?)
        `).bind(body, body.length).run();
        // Execute the real SQL again, bypassing the runner's already-applied check.
        await runBatch(drafts.queries);
        expect(await existingData()).toEqual(before);
        expect(await env.db.prepare('SELECT version,body FROM app_draft').first()).toEqual({ version: 1, body });
        expect(await env.db.prepare('SELECT COUNT(*) AS n FROM app_draft_change').first()).toEqual({ n: 1 });

        const token = await legacyToken();
        expect((await request('/email/read', token, 'PUT', { emailIds: [11] })).code).toBe(200);
        expect((await request('/app/v1/messages/11', token)).data.read).toBe(true);
        await env.db.prepare('UPDATE account SET is_del = 1 WHERE account_id = 1').run();
        expect(await env.db.prepare('SELECT version,body FROM app_draft').first()).toEqual({ version: 2, body: null });
        expect(await env.db.prepare('SELECT COUNT(*) AS n FROM app_draft_change').first()).toEqual({ n: 2 });
        expect(await env.db.prepare('SELECT COUNT(*) AS n FROM app_change_log WHERE message_id = 11').first())
            .toEqual({ n: 3 });
        // D1 permits quick_check but restricts SQLite's integrity_check. Check both partial indexes explicitly.
        expect(await env.db.prepare('PRAGMA quick_check').first()).toEqual({ quick_check: 'ok' });
        expect((await env.db.prepare('PRAGMA foreign_key_check').all()).results).toEqual([]);
        expect(await env.db.prepare('SELECT COUNT(*) AS n FROM app_draft INDEXED BY app_draft_usage WHERE body IS NOT NULL').first())
            .toEqual({ n: 0 });
        expect(await env.db.prepare('SELECT COUNT(*) AS n FROM app_draft INDEXED BY app_draft_account WHERE account_id = 1').first())
            .toEqual({ n: 0 });
    });

    it('rolls back all DDL and the migration marker on failure, then succeeds on retry', async () => {
        await populatedV1();
        const before = await existingData();
        const invalid = 'INSERT INTO app_draft(user_id,draft_id,version,byte_count) VALUES (1,\'invalid\',0,0)';
        await expect(applyD1Migrations(env.db, [{ ...drafts, queries: [...drafts.queries, invalid] }]))
            .rejects.toThrow(/CHECK constraint failed/);
        await expectOnlyV1();
        expect(await existingData()).toEqual(before);
        await applyD1Migrations(env.db, [drafts]);
        expect(await env.db.prepare('SELECT COUNT(*) AS n FROM app_draft').first()).toEqual({ n: 0 });
    });

    it('rehearses the draft-only rollback and reapply with working existing sessions and APIs', async () => {
        const tokens = await setup();
        const legacy = await legacyToken();
        const before = await existingData();
        const payload = { draft: { id: 'local-id', accountId: 1 }, version: 0, operationId: 'test-change' };
        expect((await request('/app/v1/drafts/local-id', tokens[1], 'PUT', payload)).code).toBe(200);
        const second = { draft: { id: 'second-id', accountId: 1 }, version: 0, operationId: 'test-second' };
        expect((await request('/app/v1/drafts/second-id', tokens[1], 'PUT', second)).code).toBe(200);
        const page = await request('/app/v1/drafts?limit=1', tokens[1]);
        expect(page.data.next).toEqual(expect.any(String));
        // Destructive rollback from the guide, on the disposable fixture only.
        await runBatch([
            'DROP TRIGGER IF EXISTS app_draft_account_candidate',
            'DROP TRIGGER IF EXISTS app_draft_user_candidate',
            'DROP TABLE IF EXISTS app_draft_replacement',
            'DROP TRIGGER IF EXISTS app_draft_account_insert',
            'DROP TRIGGER IF EXISTS app_draft_account_update',
            'DROP TRIGGER IF EXISTS app_draft_account_delete',
            'DROP TRIGGER IF EXISTS app_draft_user_remove',
            'DROP TRIGGER IF EXISTS app_draft_user_delete',
            'DROP TRIGGER IF EXISTS app_draft_user_insert',
            'DROP TRIGGER IF EXISTS app_draft_insert',
            'DROP TRIGGER IF EXISTS app_draft_update',
            'DROP TRIGGER IF EXISTS app_draft_trim',
            'DROP TABLE IF EXISTS app_draft',
            'DROP TABLE IF EXISTS app_draft_change',
            'DROP TABLE IF EXISTS app_draft_meta',
            "DELETE FROM app_rate_limit WHERE bucket GLOB 'drafts:*'",
            "DELETE FROM d1_migrations WHERE name = '0002_app_drafts.sql'",
        ]);
        await expectOnlyV1([{ name: organization.name }]);
        expect(await existingData()).toEqual(before);
        expect((await request('/account/list', legacy)).code).toBe(200);
        expect((await request('/app/v1/accounts', tokens[1])).code).toBe(200);
        expect((await request('/app/v1/drafts', tokens[1])).code).toBe(500);
        await expectOnlyV1([{ name: organization.name }]);
        await env.db.prepare("UPDATE account SET name = 'Edited after rollback' WHERE account_id = 1").run();
        await applyD1Migrations(env.db, [drafts]);
        expect((await request('/app/v1/drafts', tokens[1])).data).toEqual({ drafts: [], next: null });
        expect((await request('/app/v1/drafts/local-id', tokens[1], 'PUT',
            { ...payload, version: 1, operationId: 'stale-after-rollback' })).httpStatus).toBe(409);
        expect((await request('/app/v1/drafts/local-id', tokens[1], 'PUT', payload)).code).toBe(200);
        expect((await request('/app/v1/drafts/second-id', tokens[1], 'PUT', second)).code).toBe(200);
        // The rebuilt sequence matches the old cursor, so only the epoch prevents a mixed snapshot.
        const resumed = await request('/app/v1/drafts?next=' + encodeURIComponent(page.data.next), tokens[1]);
        expect(resumed.httpStatus).toBe(409);
    });
});
