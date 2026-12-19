import BizError from '../error/biz-error';
import jwtUtils from '../utils/jwt-utils';

const MAX_DRAFT_BYTES = 256 * 1024;
const MAX_USER_BYTES = 8 * 1024 * 1024;
const MAX_ACTIVE = 100;
const MAX_LEGACY_IDS = 10000;
const GENERATION_SIZE = 1024;
const PAGE_SIZE = 10;
const idPattern = /^[A-Za-z0-9_-]{1,128}$/;
const stringFields = ['to', 'cc', 'bcc', 'subject', 'text', 'html'];

function checkFields(value, allowed) {
    if (!value || typeof value !== 'object' || Array.isArray(value) ||
        Object.keys(value).some(key => !allowed.includes(key))) {
        throw new BizError('Invalid draft fields', 400);
    }
}

function checkMutation(id, params, fields) {
    checkFields(params, fields);
    const { version, operationId } = params;
    if (!idPattern.test(id) || !Number.isSafeInteger(version) || version < 0 ||
        version >= Number.MAX_SAFE_INTEGER || typeof operationId !== 'string' ||
        !/^[A-Za-z0-9_-]{8,128}$/.test(operationId)) {
        throw new BizError('Invalid draft ID, version or operation ID', 400);
    }
}

function normalizeDraft(id, value) {
    checkFields(value, ['id', 'accountId', 'replyToId', ...stringFields]);
    const { accountId, replyToId = null } = value;
    if (value.id !== id || !Number.isSafeInteger(accountId) || accountId < 1 ||
        (replyToId !== null && (!Number.isSafeInteger(replyToId) || replyToId < 1))) {
        throw new BizError('Invalid draft reference', 400);
    }
    // Fixed serialization order makes exact retries independent of JSON key order.
    const draft = { id, accountId };
    for (const key of stringFields) {
        const field = value[key] === undefined ? '' : value[key];
        if (typeof field !== 'string') throw new BizError('Invalid draft text', 400);
        draft[key] = field;
    }
    draft.replyToId = replyToId;
    // The native rich-text editor emits escaped text and formatting tags only.
    if (/<(?!\/?(?:div|p|b|i|u|strong|em)>|br\s*\/?>)/i.test(draft.html)) {
        throw new BizError('Unsupported draft markup', 400);
    }
    return draft;
}

async function authorize(c, userId) {
    if (!c.get('draftAccess')) throw new BizError('Forbidden', 403);
    const now = Math.floor(Date.now() / 1000);
    const expiresAt = (Math.floor(now / 60) + 1) * 60;
    const row = await c.env.db.prepare(`
        INSERT INTO app_rate_limit(bucket, attempts, expires_at)
        SELECT ?, 1, ? WHERE EXISTS (SELECT 1 FROM user WHERE user_id = ? AND is_del = 0 AND status = 0)
        ON CONFLICT(bucket) DO UPDATE SET
            attempts = CASE WHEN expires_at <= ? THEN 1 ELSE attempts + 1 END,
            expires_at = excluded.expires_at
        RETURNING attempts
    `).bind(`drafts:${userId}`, expiresAt, userId, now).first();
    if (!row) throw new BizError('Session expired', 401);
    if (row.attempts > 120) {
        c.header('Retry-After', String(expiresAt - now));
        throw new BizError('Too many draft requests', 429);
    }
}

const currentOwner = `EXISTS (
    SELECT 1 FROM account a WHERE a.account_id = d.account_id AND a.user_id = d.user_id AND a.is_del = 0
)`;

function record(row) {
    return {
        id: row.draft_id,
        version: row.version,
        deleted: row.body === null,
        draft: row.body === null ? null : JSON.parse(row.body),
        operationId: row.operation_id,
    };
}

const watermarkQuery = `
    SELECT (SELECT epoch FROM app_draft_meta WHERE id = 1) AS epoch,
        (SELECT COALESCE(MAX(seq), 0) FROM app_draft_change WHERE user_id = ?1) AS seq`;

// At most 100 live references. A busy editor can change one version without
// invalidating any other client's pagination or forcing a body re-download.
async function active(c, userId) {
    const db = c.env.db;
    const [watermark, live] = await db.batch([
        db.prepare(watermarkQuery).bind(userId),
        db.prepare(`
            SELECT draft_id AS id, version FROM app_draft d
            WHERE d.user_id = ? AND d.body IS NOT NULL AND ${currentOwner}
            ORDER BY d.draft_id
        `).bind(userId),
    ]);
    const { epoch, seq } = watermark.results[0];
    return { epoch, createPrefix: `d2_${epoch}_${Math.floor(seq / GENERATION_SIZE)}_`, drafts: live.results };
}

async function get(c, userId, id) {
    if (!idPattern.test(id)) throw new BizError('Invalid draft ID', 400);
    const row = await c.env.db.prepare(`
        SELECT draft_id, version, operation_id, body FROM app_draft d
        WHERE d.user_id = ? AND d.draft_id = ? AND (d.body IS NULL OR ${currentOwner})
    `).bind(userId, id).first();
    if (!row) throw new BizError('Draft not found', 404);
    return record(row);
}

async function list(c, userId, query) {
    const requested = Number(query.limit ?? PAGE_SIZE);
    if (!Number.isSafeInteger(requested) || requested < 1) throw new BizError('Invalid draft page limit', 400);
    const limit = Math.min(PAGE_SIZE, requested);
    const cursor = query.next ? await jwtUtils.verifyToken(c, query.next) : null;
    if (query.next && (cursor?.scope !== 'draft-page-v1' || cursor.userId !== userId ||
        typeof cursor.epoch !== 'string' || !Number.isSafeInteger(cursor.seq) || !idPattern.test(cursor.after))) {
        throw new BizError('Invalid draft page cursor', 400);
    }
    const db = c.env.db;
    // Read the watermark and rows in one D1 transaction. Never combine pages across a write.
    const [watermark, page] = await db.batch([
        db.prepare(watermarkQuery).bind(userId),
        db.prepare(`
            SELECT draft_id, version, operation_id, body FROM app_draft d
            WHERE d.user_id = ? AND d.draft_id > ? AND (d.body IS NULL OR ${currentOwner})
            ORDER BY d.draft_id LIMIT ?
        `).bind(userId, cursor?.after ?? '', limit + 1),
    ]);
    const { epoch, seq } = watermark.results[0];
    if (cursor && (cursor.epoch !== epoch || cursor.seq !== seq)) throw new BizError('Drafts changed. Restart the snapshot.', 409);
    const drafts = page.results.slice(0, limit).map(record);
    const next = page.results.length > limit
        ? await jwtUtils.generateToken(c, { scope: 'draft-page-v1', userId, epoch, seq, after: drafts.at(-1).id }, 900)
        : null;
    return { drafts, next };
}

// Mutation bindings: user ID, draft ID, expected version, operation ID, then
// (PUT only) new account ID, reply ID, serialized byte count and canonical body.
const unusedOperation = `
    NOT EXISTS (SELECT 1 FROM app_draft_change WHERE user_id = ?1 AND operation_id = ?4)
    AND NOT EXISTS (SELECT 1 FROM app_draft WHERE user_id = ?1 AND operation_id = ?4)`;
const editable = `
    d.user_id = ?1 AND d.draft_id = ?2 AND d.version = ?3 AND d.body IS NOT NULL
    AND ${currentOwner} AND ${unusedOperation}`;
const validTarget = `
    EXISTS (SELECT 1 FROM account a JOIN user u ON u.user_id = a.user_id
        WHERE a.account_id = ?5 AND a.user_id = ?1 AND a.is_del = 0 AND u.is_del = 0 AND u.status = 0)
    AND (?6 IS NULL OR EXISTS (
        SELECT 1 FROM email e JOIN account a ON a.account_id = e.account_id AND a.user_id = e.user_id
        WHERE e.email_id = ?6 AND e.user_id = ?1 AND e.account_id = ?5
            AND e.is_del = 0 AND e.status != 6 AND a.is_del = 0
    ))`;
const withinBudget = `
    (SELECT COALESCE(SUM(byte_count), 0) FROM app_draft
        WHERE user_id = ?1 AND draft_id != ?2 AND body IS NOT NULL) + ?7 <= ${MAX_USER_BYTES}`;

// Only the current or immediately previous generation can create a new ID.
// Once 2,048 further changes have retired a tombstone, delayed PUTs still fail.
const validGeneration = `EXISTS (
    SELECT 1 FROM (${watermarkQuery})
    WHERE ?2 GLOB 'd2_' || epoch || '_' || (seq / ${GENERATION_SIZE}) || '_?*'
       OR (seq >= ${GENERATION_SIZE} AND
           ?2 GLOB 'd2_' || epoch || '_' || (seq / ${GENERATION_SIZE} - 1) || '_?*')
)`;
const create = `
    INSERT INTO app_draft(user_id, draft_id, version, operation_id, account_id, byte_count, body)
    SELECT ?1, ?2, ?3 + 1, ?4, ?5, ?7, ?8
    WHERE ${validTarget} AND ${unusedOperation} AND ${withinBudget}
        AND (SELECT COUNT(*) FROM app_draft WHERE user_id = ?1 AND body IS NOT NULL) < ${MAX_ACTIVE}
        AND CASE WHEN ?2 GLOB 'd2_*' THEN ${validGeneration}
            ELSE (SELECT COUNT(*) FROM app_draft WHERE user_id = ?1 AND draft_id NOT GLOB 'd2_*') < ${MAX_LEGACY_IDS}
        END
    ON CONFLICT(user_id, draft_id) DO NOTHING
    RETURNING version`;
const update = `
    UPDATE app_draft AS d SET version = version + 1, operation_id = ?4, account_id = ?5, byte_count = ?7, body = ?8
    WHERE ${editable} AND ${validTarget} AND ${withinBudget}
    RETURNING version`;
const erase = `
    UPDATE app_draft AS d SET version = version + 1, operation_id = ?4, account_id = NULL, byte_count = 0, body = NULL
    WHERE ${editable}
    RETURNING version`;

async function mutate(c, userId, id, { version, operationId }, draft) {
    const db = c.env.db;
    const args = [userId, id, version, operationId];
    const body = draft ? JSON.stringify(draft) : null;
    let statement = erase;
    if (draft) {
        const bytes = new TextEncoder().encode(body).byteLength;
        if (bytes > MAX_DRAFT_BYTES) throw new BizError('Draft exceeds 256 KiB', 413);
        args.push(draft.accountId, draft.replyToId, bytes, body);
        statement = version === 0 ? create : update;
    }

    // Every admission check is inside the write. A losing writer may only replay the exact winner.
    const saved = await db.prepare(statement).bind(...args).first();
    if (saved) return { id, version: saved.version, deleted: !draft, draft, operationId };

    const row = await db.prepare(`
        SELECT d.draft_id, d.version, d.operation_id, d.body, (${unusedOperation}) AS unused,
            (${draft ? validTarget : '1'}) AS allowed,
            (${validGeneration}) AS current_generation
        FROM (SELECT 1) LEFT JOIN app_draft d ON d.user_id = ?1 AND d.draft_id = ?2
            AND (d.body IS NULL OR ${currentOwner})
    `).bind(...args.slice(0, 6)).first();
    if (row.version === version + 1 && row.operation_id === operationId && row.body === body) {
        return record(row);
    }
    if (!row.unused || (row.version ?? 0) !== version || (row.draft_id && row.body === null) || !draft) {
        throw new BizError('Draft version or operation conflict', 409);
    }
    if (!row.allowed) {
        c.header('X-Cloud-Mail-Error', 'draft_target_missing');
        throw new BizError('Draft account or reply not found', 404);
    }
    if (id.startsWith('d2_') && !row.current_generation) {
        c.header('X-Cloud-Mail-Error', 'draft_generation_expired');
        throw new BizError('Draft creation window expired. Refresh the active draft list.', 409);
    }
    throw new BizError('Draft storage quota exceeded', 413);
}

const draftService = {
    authorize,
    list,
    active,
    get,
    put(c, userId, id, params) {
        checkMutation(id, params, ['version', 'operationId', 'draft']);
        return mutate(c, userId, id, params, normalizeDraft(id, params.draft));
    },
    remove(c, userId, id, params) {
        checkMutation(id, params, ['version', 'operationId']);
        return mutate(c, userId, id, params, null);
    },
};

export default draftService;
