import { env, fetchMock } from 'cloudflare:test';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';
import { legacyToken, raw, request, setup } from './fixtures';

const path = '/app/v1/drafts';
const sample = {
    id: 'draft-1', accountId: 1, to: 'unfinished@', cc: 'cc@example.invalid', bcc: 'private@example.invalid',
    subject: '草稿', text: 'Hello & 訊息\n', html: '<div><b>Hello</b> &amp; <i>訊息</i><br></div>', replyToId: 11,
};
let tokens;
beforeEach(async () => {
    fetchMock.activate();
    fetchMock.disableNetConnect();
    tokens = await setup();
});
afterEach(() => {
    fetchMock.assertNoPendingInterceptors();
    fetchMock.deactivate();
});

function put(draft = sample, version = 0, operationId = 'create-1', token = tokens[1]) {
    return request(path + '/' + draft.id, token, 'PUT', { draft, version, operationId });
}

function remove(version, operationId, token = tokens[1], id = sample.id) {
    return request(path + '/' + id, token, 'DELETE', { version, operationId });
}

function checkStatus(result, status) {
    expect(result.httpStatus).toBe(status);
    expect(result.code).toBe(status);
}

describe('Draft synchronization and conditional claims', () => {
    it('round trips native text, rich text and reply fields across sessions without sending mail', async () => {
        const device = await legacyToken();
        const empty = await raw(path, tokens[1]);
        expect(empty.headers.get('Cache-Control')).toContain('no-store');
        expect((await empty.json()).data).toEqual({ drafts: [], next: null });
        const first = await put();
        checkStatus(first, 200);
        expect(first.data).toEqual({ id: sample.id, draft: sample, deleted: false, version: 1, operationId: 'create-1' });
        expect((await request(path, device)).data).toEqual({ drafts: [first.data], next: null });

        const edited = { ...sample, text: 'Revised', html: '' };
        const second = await put(edited, 1, 'edit-one', device);
        expect(second.data).toEqual({ ...first.data, draft: edited, version: 2, operationId: 'edit-one' });
        const deleted = await remove(2, 'discard-1');
        expect(deleted.data).toEqual({ id: sample.id, draft: null, deleted: true, version: 3, operationId: 'discard-1' });
        expect((await request(path, device)).data).toEqual({ drafts: [deleted.data], next: null });
        expect(await env.db.prepare('SELECT body, byte_count, account_id FROM app_draft').first())
            .toEqual({ body: null, byte_count: 0, account_id: null });
        expect(await env.db.prepare('SELECT COUNT(*) AS n FROM email').first()).toEqual({ n: 3 });
        expect(await env.db.prepare('SELECT COUNT(*) AS n FROM app_send_operation').first()).toEqual({ n: 0 });
    });

    it('replays the same operation once, rejects changed payloads and protects later edits', async () => {
        const [first, retry] = await Promise.all([put(), put(Object.fromEntries(Object.entries(sample).reverse()))]);
        checkStatus(first, 200);
        expect(retry).toEqual(first);
        checkStatus(await put({ ...sample, text: 'other' }), 409);
        checkStatus(await put({ ...sample, id: 'another' }), 409);
        checkStatus(await put(sample, 1, 'create-1'), 409);
        checkStatus(await remove(1, 'create-1'), 409);
        const conflict = await raw(path + '/' + sample.id, tokens[1], 'PUT', {
            draft: sample, version: 0, operationId: 'other-create',
        });
        expect(conflict.status).toBe(409);
        expect(conflict.headers.get('X-Cloud-Mail-Error')).toBeNull();
        const update = await put(sample, 1, 'revision-2');
        checkStatus(update, 200);
        expect(await put(sample, 1, 'revision-2')).toEqual(update);
        checkStatus(await put(), 409);
        checkStatus(await put(sample, 2, 'create-1'), 409);
        checkStatus(await remove(1, 'obsolete'), 409);
        expect(await env.db.prepare('SELECT COUNT(*) AS n FROM app_draft_change').first()).toEqual({ n: 2 });
    });

    it('admits one concurrent creator and one editor per version, including a reused operation ID', async () => {
        for (const version of [0, 1]) {
            const results = await Promise.all([
                put({ ...sample, subject: 'Device A' }, version, 'device-a-' + version),
                put({ ...sample, subject: 'Device B' }, version, version ? 'device-b-1' : 'device-a-0'),
            ]);
            expect(results.map(r => r.httpStatus).sort()).toEqual([200, 409]);
            const winner = results.find(r => r.code === 200).data;
            expect(winner.version).toBe(version + 1);
            expect((await request(path, tokens[1])).data.drafts).toEqual([winner]);
        }
    });

    it('lets only one device claim a send, recovers its lost response and blocks every revival', async () => {
        checkStatus(await remove(0, 'no-draft'), 409);
        await put();
        const second = await legacyToken();
        const claims = await Promise.all([remove(1, 'claim-device-a'), remove(1, 'claim-device-b', second)]);
        expect(claims.map(r => r.httpStatus).sort()).toEqual([200, 409]);
        const winner = claims.find(r => r.code === 200);
        expect(await remove(1, winner.data.operationId)).toEqual(winner);
        checkStatus(await remove(2, 'second-claim'), 409);
        for (const version of [0, 1, 2]) {
            checkStatus(await put(sample, version, 'revival-' + version), 409);
        }
        checkStatus(await put(), 409);
        expect((await request(path, tokens[1])).data.drafts).toEqual([winner.data]);
    });

    it('serializes a competing autosave and claim without misreporting a lost edit as claimed', async () => {
        await put();
        const changes = await Promise.all([
            put({ ...sample, subject: 'New text' }, 1, 'autosave'),
            remove(1, 'claim-now'),
        ]);
        expect(changes.map(r => r.code).sort()).toEqual([200, 409]);
        const winner = changes.find(r => r.code === 200).data;
        expect((await request(path, tokens[1])).data.drafts).toEqual([winner]);
    });
});

describe('Draft access and ownership', () => {
    it('requires an authenticated session for every route and respects logout', async () => {
        checkStatus(await request(path), 401);
        checkStatus(await request(path + '/draft-1'), 401);
        checkStatus(await put(sample, 0, 'unauth-put', null), 401);
        checkStatus(await remove(1, 'unauth-del', null), 401);
        checkStatus(await request('/app/v1/logout', tokens[1], 'DELETE'), 200);
        checkStatus(await request(path, tokens[1]), 401);
    });

    it.each(['account:query', 'email:send'])('requires %s for native and legacy sessions', async key => {
        const legacy = await legacyToken();
        await put();
        await env.db.prepare('DELETE FROM role_perm WHERE perm_id IN (SELECT perm_id FROM perm WHERE perm_key = ?)')
            .bind(key).run();
        for (const token of [tokens[1], legacy]) {
            checkStatus(await request(path, token), 403);
            checkStatus(await request(path + '?view=active', token), 403);
            checkStatus(await request(path + '/draft-1', token), 403);
            checkStatus(await put(sample, 1, 'forbidden', token), 403);
            checkStatus(await remove(1, 'forbidden', token), 403);
        }
        expect(await env.db.prepare('SELECT version FROM app_draft').first()).toEqual({ version: 1 });
    });

    it('scopes draft IDs and operation IDs to the authenticated user and checks both sender and reply', async () => {
        const first = await put();
        expect((await request(path, tokens[2])).data.drafts).toEqual([]);
        checkStatus(await remove(1, 'other-user', tokens[2]), 409);
        checkStatus(await put(sample, 0, 'create-1', tokens[2]), 404);
        checkStatus(await put({ ...sample, accountId: 2 }, 0, 'create-1', tokens[2]), 404);
        const other = { id: sample.id, accountId: 2, subject: 'Other user' };
        const second = await put(other, 0, 'create-1', tokens[2]);
        checkStatus(second, 200);
        expect(second.data.draft).toEqual({
            ...other, to: '', cc: '', bcc: '', text: '', html: '', replyToId: null,
        });
        checkStatus(await put({ ...sample, accountId: 2 }, 1, 'wrong-sender'), 404);
        checkStatus(await put({ ...sample, replyToId: 21 }, 1, 'wrong-reply'), 404);
        await env.db.prepare('UPDATE email SET is_del = 1 WHERE email_id = 11').run();
        checkStatus(await put(sample, 1, 'removed-reply'), 404);
        expect((await request(path, tokens[1])).data.drafts).toEqual([first.data]);
        expect((await request(path, tokens[2])).data.drafts).toEqual([second.data]);
    });

    it('allows a sender switch only between currently owned accounts', async () => {
        await env.db.prepare("INSERT INTO account(account_id, user_id, email) VALUES (3, 1, 'third@example.invalid')").run();
        await put();
        checkStatus(await put({ ...sample, accountId: 3 }, 1, 'other-reply-sender'), 404);
        const switched = await put({ ...sample, accountId: 3, replyToId: null }, 1, 'new-sender');
        checkStatus(switched, 200);
        await env.db.prepare('UPDATE account SET user_id = 2 WHERE account_id = 1').run();
        expect((await request(path, tokens[1])).data.drafts).toEqual([switched.data]);
        checkStatus(await put(sample, 2, 'previous-sender'), 404);
        checkStatus(await put({ ...sample, accountId: 3 }, 2, 'old-account-reply'), 404);
    });

    it.each([
        ['transfer', 'UPDATE account SET user_id = 2 WHERE account_id = 1'],
        ['identifier change', 'UPDATE account SET account_id = 3 WHERE account_id = 1'],
        ['soft delete', 'UPDATE account SET is_del = 1 WHERE account_id = 1'],
        ['physical delete', 'DELETE FROM account WHERE account_id = 1'],
        ['replacement', "INSERT OR REPLACE INTO account(account_id,user_id,email) VALUES (1,2,'new@example.invalid')"],
    ])('erases content on account %s and prevents recovery by a new owner or stale device', async (_, change) => {
        await put();
        await env.db.prepare(change).run();
        const tombstone = { id: sample.id, version: 2, deleted: true, draft: null, operationId: null };
        expect(await env.db.prepare('SELECT body, byte_count, account_id, operation_id FROM app_draft').first())
            .toEqual({ body: null, byte_count: 0, account_id: null, operation_id: null });
        expect((await request(path, tokens[1])).data.drafts).toEqual([tombstone]);
        expect((await request(path, tokens[2])).data.drafts).toEqual([]);
        checkStatus(await remove(1, 'late-claim'), 409);
        await env.db.prepare('UPDATE account SET user_id = 1, is_del = 0 WHERE account_id = 1').run();
        checkStatus(await put(), 409);
        checkStatus(await put(sample, 2, 'restore-draft'), 409);
        expect((await request(path, tokens[1])).data.drafts).toEqual([tombstone]);
    });

    it.each(['account', 'user'])('cleans replaced %s IDs on email collision but preserves ignored inserts', async table => {
        await env.db.prepare(`CREATE UNIQUE INDEX fixture_email ON ${table}(email COLLATE NOCASE)`).run();
        await put();
        const values = table === 'account'
            ? "account(account_id,user_id,email) VALUES (3,2,'USER1@EXAMPLE.COM')"
            : "user(user_id,email,password,salt) VALUES (3,'USER1@EXAMPLE.COM',hex(randomblob(32)),hex(randomblob(16)))";
        await env.db.prepare('INSERT OR IGNORE INTO ' + values).run();
        expect((await request(path + '/draft-1', tokens[1])).data.draft).toEqual(sample);
        await env.db.prepare('INSERT OR REPLACE INTO ' + values).run();
        expect(await env.db.prepare('SELECT 1 FROM app_draft WHERE body IS NOT NULL').first()).toBeNull();
        if (table === 'account') {
            expect((await request(path + '/draft-1', tokens[1])).data.deleted).toBe(true);
            checkStatus(await request(path + '/draft-1', tokens[2]), 404);
        } else {
            expect(await env.db.prepare('SELECT 1 FROM app_draft_change WHERE user_id = 1').first()).toBeNull();
        }
    });

    it('erases removed users’ content and drops their metadata only on physical user deletion', async () => {
        await put();
        await env.db.prepare('UPDATE user SET is_del = 1 WHERE user_id = 1').run();
        checkStatus(await request(path, tokens[1]), 401);
        expect(await env.db.prepare('SELECT body, version FROM app_draft').first()).toEqual({ body: null, version: 2 });
        await env.db.prepare('DELETE FROM user WHERE user_id = 1').run();
        expect(await env.db.prepare('SELECT 1 FROM app_draft').first()).toBeNull();
        expect(await env.db.prepare('SELECT 1 FROM app_draft_change').first()).toBeNull();
    });

    it('clears drafts when a user ID is replaced, even without recursive DELETE triggers', async () => {
        await put();
        await env.db.prepare("INSERT OR REPLACE INTO user(user_id,email,password,salt) " +
            "VALUES (1,'replacement@example.invalid',hex(randomblob(32)),hex(randomblob(16)))").run();
        expect(await env.db.prepare('SELECT 1 FROM app_draft').first()).toBeNull();
        expect(await env.db.prepare('SELECT 1 FROM app_draft_change').first()).toBeNull();
    });
});

describe('Draft input and snapshot boundaries', () => {
    it('reads the live version index and individual changes through concurrent autosave and deletion', async () => {
        const device = await legacyToken();
        const initial = (await request(path + '?view=active', tokens[1])).data;
        expect(initial.drafts).toEqual([]);
        expect(initial.createPrefix).toBe('d2_' + initial.epoch + '_0_');
        const a = { ...sample, id: initial.createPrefix + 'first' };
        const b = { ...sample, id: initial.createPrefix + 'second' };
        await put(a, 0, 'create-first');
        const second = await put(b, 0, 'create-second');
        const index = await request(path + '?view=active', device);
        expect(index.data.drafts).toEqual([{ id: a.id, version: 1 }, { id: b.id, version: 1 }]);
        const updated = await put({ ...a, text: 'New body' }, 1, 'edit-current');
        expect((await request(path + '/' + a.id, device)).data).toEqual(updated.data);
        expect((await request(path + '/' + b.id, device)).data).toEqual(second.data);
        checkStatus(await request(path + '/' + b.id, tokens[2]), 404);
        checkStatus(await request(path + '/bad.id', device), 400);
        const deleted = await remove(2, 'erase-current', tokens[1], a.id);
        expect((await request(path + '/' + a.id, device)).data).toEqual(deleted.data);
        expect((await request(path + '?view=active', device)).data.drafts).toEqual([{ id: b.id, version: 1 }]);
    });

    it('rejects every attachment field, sending state and markup outside native formatting', async () => {
        for (const extra of [
            { attachments: [] }, { attachments: [{ name: 'test.txt', contentBase64: 'dGVzdA==' }] },
            { inlineAttachments: [] }, { contentBase64: 'dGVzdA==' }, { operationId: null }, { sendStatus: 'pending' },
            { userId: 2 }, { html: '<img src="data:image/png;base64,dGVzdA==">' },
            { html: '<object data="cid:file"></object>' }, { html: '<div style="background:url(x)">Text</div>' },
        ]) {
            checkStatus(await put({ ...sample, ...extra }), 400);
        }
        const payload = { version: 0, operationId: 'bad-wrapper', attachments: [] };
        checkStatus(await request(path + '/draft-1', tokens[1], 'PUT', { ...payload, draft: sample }), 400);
        checkStatus(await request(path + '/draft-1', tokens[1], 'DELETE', payload), 400);
        expect(await env.db.prepare('SELECT 1 FROM app_draft').first()).toBeNull();
    });

    it('requires valid JSON field types, matching IDs, integer versions and operation IDs', async () => {
        const valid = { draft: sample, operationId: 'input-check', version: 0 };
        for (const body of [
            null, [], {}, { ...valid, draft: null }, { ...valid, draft: { ...sample, id: 'different' } },
            { ...valid, version: '0' }, { ...valid, version: -1 }, { ...valid, version: 0.5 },
            { ...valid, version: Number.MAX_SAFE_INTEGER + 1 }, { ...valid, operationId: 'short' },
            { ...valid, operationId: 'contains spaces' }, { ...valid, operationId: 'x'.repeat(129) },
        ]) {
            checkStatus(await request(path + '/draft-1', tokens[1], 'PUT', body), 400);
        }
        for (const field of [{ id: 'with.dot' }, { to: [] }, { bcc: null }, { text: 2 },
            { replyToId: 0 }, { accountId: '1' }, { accountId: 0 }, { accountId: 1.5 }]) {
            checkStatus(await put({ ...sample, ...field }), 400);
        }
        checkStatus(await request(path + '/draft-1', tokens[1], 'DELETE', valid), 400);
        expect(await env.db.prepare('SELECT 1 FROM app_draft').first()).toBeNull();
    });

    it('measures canonical draft size in UTF-8 bytes and caps the raw request separately', async () => {
        const base = { ...sample, text: '' };
        const available = 256 * 1024 - new TextEncoder().encode(JSON.stringify(base)).byteLength;
        checkStatus(await put({ ...base, text: 'a'.repeat(available) }), 200);
        expect(await env.db.prepare('SELECT byte_count FROM app_draft').first()).toEqual({ byte_count: 256 * 1024 });
        checkStatus(await put({ ...base, text: 'a'.repeat(available + 1) }, 1, 'byte-over'), 413);
        checkStatus(await put({ ...base, text: '界'.repeat(90000) }, 1, 'unicode-over'), 413);
        const large = await put({ ...base, text: 'a'.repeat(512 * 1024) }, 1, 'request-over');
        checkStatus(large, 413);
        expect(large.message).toBe('Draft request too large');
        checkStatus(await remove(1, 'x'.repeat(1024)), 413);
        expect(await env.db.prepare('SELECT version FROM app_draft').first()).toEqual({ version: 1 });
    });

    it('pages an ordered complete snapshot with tombstones, bounded page size and owner-scoped cursors', async () => {
        for (let i = 12; i >= 1; i--) {
            checkStatus(await put({ ...sample, id: 'item-' + i }, 0, 'snapshot-' + i), 200);
        }
        checkStatus(await remove(1, 'remove-item', tokens[1], 'item-8'), 200);
        const first = (await request(path + '?limit=99', tokens[1])).data;
        expect(first.drafts).toHaveLength(10);
        const next = path + '?next=' + encodeURIComponent(first.next);
        checkStatus(await request(next, tokens[2]), 400);
        checkStatus(await request(next + 'x', tokens[1]), 400);
        checkStatus(await request(path, first.next), 401);
        for (const limit of ['0', '-1', '1.5', 'NaN']) {
            checkStatus(await request(path + '?limit=' + limit, tokens[1]), 400);
        }
        checkStatus(await put({ id: 'other', accountId: 2 }, 0, 'another-user', tokens[2]), 200);
        const last = (await request(next, tokens[1])).data;
        expect(last.next).toBeNull();
        const all = [...first.drafts, ...last.drafts];
        expect(all.map(item => item.id)).toEqual(Array.from({ length: 12 }, (_, i) => 'item-' + (i + 1)).sort());
        expect(all.find(item => item.id === 'item-8')).toEqual({
            id: 'item-8', version: 2, deleted: true, draft: null, operationId: 'remove-item',
        });
    });

    it('invalidates partial snapshots after same-user mutations and account revocation, but allows exact retries', async () => {
        await put();
        await put({ ...sample, id: 'draft-2' }, 0, 'create-two');
        const nextPage = async () => {
            const page = await request(path + '?limit=1', tokens[1]);
            return path + '?next=' + encodeURIComponent(page.data.next);
        };
        const next = await nextPage();
        await put();
        checkStatus(await request(next, tokens[1]), 200);
        await put({ ...sample, subject: 'intervening edit' }, 1, 'first-edit');
        checkStatus(await request(next, tokens[1]), 409);
        const afterEdit = await nextPage();
        await env.db.prepare('UPDATE account SET is_del = 1 WHERE account_id = 1').run();
        checkStatus(await request(afterEdit, tokens[1]), 409);
        const fresh = (await request(path, tokens[1])).data;
        expect(fresh.drafts.map(item => item.version)).toEqual([3, 2]);
        expect(fresh.drafts.every(item => item.deleted && item.draft === null)).toBe(true);
    });
});

describe('Draft quotas', () => {
    async function seedLiveDrafts(count, text = '') {
        await env.db.prepare(`
            WITH RECURSIVE ids(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM ids WHERE n < ?),
            drafts AS (
                SELECT 'bulk-' || n AS id, json_object('id', 'bulk-' || n, 'accountId', 1,
                    'to', '', 'cc', '', 'bcc', '', 'subject', '', 'text', ?, 'html', '', 'replyToId', NULL) AS body
                FROM ids
            )
            INSERT INTO app_draft(user_id, draft_id, version, operation_id, account_id, body, byte_count)
            SELECT 1, id, 1, 'seed-' || id, 1, body, length(CAST(body AS BLOB)) FROM drafts
        `).bind(count, text).run();
    }

    it('reserves the last live slot atomically per user and releases it on deletion', async () => {
        await seedLiveDrafts(99);
        const results = await Promise.all([
            put(), put({ ...sample, id: 'last' }, 0, 'last-slot'),
        ]);
        expect(results.map(r => r.code).sort()).toEqual([200, 413]);
        const winner = results.find(r => r.code === 200).data;
        checkStatus(await put(winner.draft, 0, winner.operationId), 200);
        checkStatus(await put(winner.draft, 1, 'at-limit'), 200);
        checkStatus(await put({ id: 'other', accountId: 2 }, 0, 'other-user', tokens[2]), 200);
        checkStatus(await remove(2, 'free-slot', tokens[1], winner.id), 200);
        checkStatus(await put({ ...sample, id: 'new' }, 0, 'new-draft'), 200);
    });

    it('limits aggregate bytes including edits and leaves the prior body intact on quota rejection', async () => {
        await seedLiveDrafts(32, 'x'.repeat(255 * 1024));
        const first = await put();
        checkStatus(first, 200);
        const larger = { ...sample, text: 'x'.repeat(64 * 1024) };
        checkStatus(await put(larger, 1, 'increase'), 413);
        checkStatus(await put({ ...larger, id: 'other' }, 0, 'over-budget'), 413);
        expect((await env.db.prepare('SELECT body FROM app_draft WHERE draft_id = ?').bind(sample.id).first()).body)
            .toBe(JSON.stringify(sample));
        checkStatus(await remove(1, 'release-bytes', tokens[1], 'bulk-1'), 200);
        checkStatus(await put(larger, 1, 'increase'), 200);
    });

    it('returns a full page of maximum-size Unicode bodies intact with a bounded continuation', async () => {
        const text = '界'.repeat(87000);
        await seedLiveDrafts(11, text);
        const first = await request(path, tokens[1]);
        checkStatus(first, 200);
        expect(first.data.drafts).toHaveLength(10);
        expect(first.data.drafts.every(item => item.draft.text === text)).toBe(true);
        const last = await request(path + '?next=' + encodeURIComponent(first.data.next), tokens[1]);
        checkStatus(last, 200);
        expect(last.data.next).toBeNull();
        expect(last.data.drafts.map(item => item.draft.text === text)).toEqual([true]);
    });

    it('bounds tombstone and operation history while keeping current retries and stale-version guards', async () => {
        const first = await put();
        await env.db.prepare(`
            WITH RECURSIVE ids(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM ids WHERE n < 9999)
            INSERT INTO app_draft(user_id, draft_id, version, byte_count)
            SELECT 1, 'removed-' || n, 2, 0 FROM ids
        `).run();
        expect(await env.db.prepare('SELECT COUNT(*) AS n, MAX(seq) AS seq FROM app_draft_change').first())
            .toEqual({ n: 2048, seq: 10000 });
        expect(await put()).toEqual(first);
        checkStatus(await put({ ...sample, id: 'new-id' }, 0, 'new-id-op'), 413);
        const { createPrefix } = (await request(path + '?view=active', tokens[1])).data;
        const current = { ...sample, id: createPrefix + 'new-id' };
        checkStatus(await put(current, 0, 'open-after-legacy-limit'), 200);
        checkStatus(await put(sample, 1, 'last-edit'), 200);
        checkStatus(await remove(2, 'last-delete'), 200);
        checkStatus(await put(), 409);
    });

    it('expires retired generation IDs without readmitting an old creation or dropping a live draft', async () => {
        const active = async () => (await request(path + '?view=active', tokens[1])).data;
        const { createPrefix } = await active();
        const old = { ...sample, id: createPrefix + 'deleted' };
        const live = { ...sample, id: createPrefix + 'live' };
        checkStatus(await put(old, 0, 'create-deleted'), 200);
        checkStatus(await put(live, 0, 'create-live'), 200);
        checkStatus(await remove(1, 'delete-first', tokens[1], old.id), 200);
        await env.db.prepare(`
            WITH RECURSIVE ids(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM ids WHERE n < 2048)
            INSERT INTO app_draft(user_id, draft_id, version, byte_count)
            SELECT 1, 'retired-' || n, 2, 0 FROM ids
        `).run();
        checkStatus(await request(path + '/' + old.id, tokens[1]), 404);
        checkStatus(await put(old, 0, 'create-deleted'), 409);
        checkStatus(await put(old, 0, 'delayed-retry'), 409);
        const expired = await raw(path + '/' + old.id, tokens[1], 'PUT', {
            draft: old, version: 0, operationId: 'expired-create',
        });
        expect(expired.status).toBe(409);
        expect(expired.headers.get('X-Cloud-Mail-Error')).toBe('draft_generation_expired');
        checkStatus(await put(live, 1, 'edit-still-live'), 200);
        const next = await active();
        expect(next.createPrefix).not.toBe(createPrefix);
        expect(next.drafts).toEqual([{ id: live.id, version: 2 }]);
        checkStatus(await put({ ...old, id: next.createPrefix + 'fresh' }, 0, 'fresh-operation'), 200);
    });

    it('distinguishes an unavailable reply target from an unavailable draft endpoint', async () => {
        const invalid = await raw(path + '/' + sample.id, tokens[1], 'PUT', {
            draft: { ...sample, replyToId: 21 }, version: 0, operationId: 'missing-reply',
        });
        expect(invalid.status).toBe(404);
        expect(invalid.headers.get('X-Cloud-Mail-Error')).toBe('draft_target_missing');
    });

    it('rate limits only the caller, returns Retry-After and resets expired buckets', async () => {
        await env.db.prepare("INSERT INTO app_rate_limit VALUES ('drafts:1', 120, unixepoch() + 60)").run();
        const response = await raw(path, tokens[1]);
        expect(response.status).toBe(429);
        expect(Number(response.headers.get('Retry-After'))).toBeGreaterThan(0);
        expect(Number(response.headers.get('Retry-After'))).toBeLessThanOrEqual(60);
        checkStatus(await request(path, tokens[2]), 200);
        await env.db.prepare("UPDATE app_rate_limit SET expires_at = 0 WHERE bucket = 'drafts:1'").run();
        checkStatus(await request(path, tokens[1]), 200);
    });
});
