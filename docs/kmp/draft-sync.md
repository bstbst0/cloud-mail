# Native draft synchronization

Opt-in Worker API for native autosave and cross-device drafts. It stores text and the native rich-text subset only. Local attachment drafts remain on the device. Draft mutations never send mail. Existing Web routes, `/api/app/v1/send` and legacy draft behavior are unchanged.

## Client contract

Base: `/api/app/v1`, raw JWT in `Authorization` (no Bearer prefix), JSON envelope `{code,message,data}`. Native and legacy sessions are accepted. Every response sets `Cache-Control: private, no-store`.

```kotlin
// Server body. Use a dedicated DTO; never serialize local-only fields.
DraftBody(id: String, accountId: Long, to: String = "", cc: String = "", bcc: String = "",
    subject: String = "", text: String = "", html: String = "", replyToId: Long? = null)
DraftRecord(id: String, version: Long, deleted: Boolean, draft: DraftBody?, operationId: String?)
DraftPage(drafts: List<DraftRecord>, next: String?)
DraftIndex(epoch: String, createPrefix: String, drafts: List<DraftRef>)
DraftRef(id: String, version: Long)
PutDraft(draft: DraftBody, version: Long, operationId: String)
DeleteDraft(version: Long, operationId: String)
```

| Method / path | Input | Data |
|---|---|---|
| GET `/drafts?limit=10&next=<opaque>` | first request omits `next` | `DraftPage` |
| GET `/drafts?view=active` | no pagination | `DraftIndex` |
| GET `/drafts/{id}` | single ID | current `DraftRecord` or 404 |
| PUT `/drafts/{id}` | `PutDraft`; `version=0` creates, otherwise the last known version | `DraftRecord` |
| DELETE `/drafts/{id}` | `DeleteDraft` with the last known version | `DraftRecord` tombstone |

- **IDs:** draft IDs are 1–128 `[A-Za-z0-9_-]` and must equal `draft.id`. Prefix a new UUID with the current `createPrefix` for every new server draft. The `d2_` namespace is reserved for these IDs. Operation IDs are 8–128 of the same characters. Use a new UUID per mutation.
- **Incremental reads:** fetch the active index in one request. Compare its at most 100 live ID/version pairs with the last locally acknowledged versions. Fetch changed bodies individually. Accept a newer version or tombstone from the single-item GET. Reconcile later edits on the next refresh. Preserve unsynced edits locally on conflicts and remove missing clean copies. Every mutation compares the version at write time.
- **Body:** exactly the nine fields above. Omitted strings become `""`; omitted `replyToId` becomes `null`. Any other field is rejected with 400, including `attachments`, `inlineAttachments`, `contentBase64`, `operationId`, `sendStatus` and `userId`. `html` may contain only `<div> <p> <b> <i> <u> <strong> <em> <br>` without attributes, which covers the native composer's escaped output.
- **Ownership:** `accountId` must be a current, non-deleted account of the caller. `replyToId` must be the caller's visible message on that same account. Otherwise 404.
- **Versions:** each successful PUT or DELETE increments `version` by one. A stale version, an existing ID on create, a write to a tombstone, or a reused operation ID returns 409. The server never merges or applies last-write-wins.
- **Tombstones:** `deleted=true`, `draft=null`. Account cleanup writes `operationId=null`. Prefixed creations are admitted only for the current and previous 1,024-change generation of this migration epoch. After 2,048 further changes the deletion record is removed. The admission window has already closed by then, so even a delayed version-zero PUT cannot recreate the ID. Updates to a live ID remain valid across generations. Legacy IDs retain permanent tombstones.
- **Lost responses:** retry with the same operation ID, version and body. If that operation is still the latest change, the server returns the same record. If a later change superseded it, the retry returns 409; refresh with GET.
- **Discard.** Delete the local text immediately and keep the version and any in-flight PUT identity in the encrypted queue. Delete only the known version or its direct successor from that same PUT. If another device saved a different version, keep its body under a new local ID linked to the existing remote ID. Show “Newer version kept” until the next edit. A conflicting DELETE preserves the queued identity for the next index check. The notice is local to the device that discarded the older version.
- **Send claim:** before `POST /send`, DELETE the draft at its synchronized version with a fresh operation ID. Only a 200 grants the send. A 409 means another device changed or claimed it. Keep the local copy until send status is `sent`. If send fails after a claim, recreate under a new draft ID.
- **Snapshot:** follow `next` until `null`, then replace the cached server draft set for this user. Pages are ordered by ID, contain at most 10 records (larger `limit` is capped) and include tombstones. Cursors are signed, user-bound, migration-epoch-bound and expire in 15 minutes. A 409 means the user's drafts changed during pagination; discard partial pages and restart without `next`. Treat 400 for an expired or invalid cursor the same way.
- **Errors:** 400 invalid input, 401 session, 403 role, 404 sender/reply, 409 conflict, 413 size or quota, 429 rate limit with `Retry-After`. Error responses are not records.

## Server bounds and authorization

| Limit | Value |
|---|---|
| Canonical serialized draft body (UTF-8) | 256 KiB |
| Live drafts per user | 100 |
| Unprefixed legacy IDs per user | 10,000 |
| Retained prefixed tombstones per user | At most 2,048 |
| Live body bytes per user | 8 MiB |
| PUT / DELETE request body | 512 KiB / 1 KiB |
| Records per GET page | 10, at most about 2.5 MiB of bodies |
| Draft requests per user | 120 per minute |
| Retained operation IDs per user | latest 2,048 |

The routes use the existing session middleware, then require both legacy role keys `account:query` and `email:send` unless the user is the configured administrator. Disabled or removed users receive 401. Admission, ownership and quota checks run inside the same conditional D1 statement as the write, so concurrent requests cannot both succeed against one version or reserve the same last quota slot.

## Ownership cleanup

Migration triggers run inside the legacy write transaction. Account transfer, account ID change, soft or physical account deletion, and account replacement by `INSERT OR REPLACE` erase the body and sender, increment the version and leave a tombstone. Restoring the account does not restore content. Soft user removal tombstones all of that user's drafts. Physical user deletion, or replacement of the user row, removes that user's draft rows and history. A read also excludes any live row whose account is not currently owned.

## Migration

`mail-worker/migrations/0002_app_drafts.sql` is additive and must run after `0001_app_v1.sql`. It creates `app_draft`, `app_draft_meta`, `app_draft_change`, `app_draft_replacement`, their indexes and `app_draft_*` triggers. The replacement table stores at most two numeric IDs for SQLite conflict handling. The migration preserves existing tables and rows. Replaying this SQL keeps drafts, history and the epoch. Recreate disposable fixtures built with an earlier development copy of 0002 before testing this revision.

1. Export a D1 backup and record the deployed Worker version.
2. Apply to local or isolated staging: `npx wrangler d1 migrations apply <database-name> --local --config <local-config>`.
3. Run `npm test` in `mail-worker` and the release checklist.
4. Production `--remote` application and deployment require separate operator approval. Apply the migration before deploying Worker code that serves draft routes.

Compatibility: new triggers on `account` and `user` add only indexed draft updates to account ownership/deletion writes and user removal. Existing native sync, sessions, sends and legacy APIs keep their schemas and behavior. Older clients never call these routes.

## Rollback

Rollback permanently deletes server-side draft content. Do not export draft bodies outside the approved backup process.

1. Disable draft synchronization in native clients and deploy Worker code without the draft routes. Clients keep local drafts.
2. In one D1 batch, drop only the draft objects and rate buckets:

```sql
DROP TRIGGER IF EXISTS app_draft_account_candidate;
DROP TRIGGER IF EXISTS app_draft_user_candidate;
DROP TRIGGER IF EXISTS app_draft_account_insert;
DROP TRIGGER IF EXISTS app_draft_account_update;
DROP TRIGGER IF EXISTS app_draft_account_delete;
DROP TRIGGER IF EXISTS app_draft_user_remove;
DROP TRIGGER IF EXISTS app_draft_user_delete;
DROP TRIGGER IF EXISTS app_draft_user_insert;
DROP TRIGGER IF EXISTS app_draft_insert;
DROP TRIGGER IF EXISTS app_draft_update;
DROP TRIGGER IF EXISTS app_draft_trim;
DROP TABLE IF EXISTS app_draft;
DROP TABLE IF EXISTS app_draft_change;
DROP TABLE IF EXISTS app_draft_meta;
DROP TABLE IF EXISTS app_draft_replacement;
DELETE FROM app_rate_limit WHERE bucket GLOB 'drafts:*';
DELETE FROM d1_migrations WHERE name = '0002_app_drafts.sql';
```

3. Verify no `app_draft*` objects remain and that legacy and `0001` routes work. Never drop `email`, `account`, `attachments`, `star`, `user`, `0001` tables, or change MX.

Reapplying creates a new epoch, so cursors issued before rollback return 409. Fetch the new active index. Keep local content for review under a fresh ID. Recreate an approved local copy using the new prefix, version zero and a fresh operation ID. Retire pending deletes for missing rows. Preserve uncertain delivery operations for status reconciliation. A missing row in the same epoch can indicate a deletion or another device's send claim and must never trigger automatic re-creation.

## Verification

Synthetic D1 tests only:

- `test/draft-api.spec.js`: sessions and logout, roles, user isolation, ownership cleanup, validation, size and quota bounds, concurrency, replay, snapshots and rate limits.
- `test/draft-migration.spec.js`: migration on populated v1 data, SQL replay, failed-migration rollback, draft-only rollback and reapply, and stale cursor rejection.

## Known limits

- Draft content is stored as plaintext in D1, like existing mail.
- Attachments, inline images, signatures and send state are not synchronized.
- Concurrent edits of the same draft produce conflicts, not merged text.
- The legacy full snapshot can restart on concurrent changes. Native clients should use the active index.
