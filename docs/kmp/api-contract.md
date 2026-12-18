# Cloud Mail native API v1

Base: HTTPS server origin + `/api/app/v1`. Authorization is the **raw JWT** (no Bearer prefix). JSON success: `{ "code":200,"message":"success","data":... }`. App errors use matching HTTP status plus envelope code; legacy routes preserve their HTTP/envelope behavior. No real mail is sent by fixtures.

## Models

```kotlin
Account(id: Long, email: String, name: String)
Attachment(id: Long, name: String, mimeType: String, size: Long)
InlineAttachment(id: Long, name: String, mimeType: String, size: Long, reference: String)
Message(id: Long, accountId: Long, fromAddress: String, fromName: String,
 subject: String, text: String, html: String, to: List<String>, cc: List<String>,
 bcc: List<String>, receivedAt: String, folder: String, read: Boolean,
 starred: Boolean, important: Boolean, deleted: Boolean, status: Int,
 attachments: List<Attachment>,
 inlineAttachments: List<InlineAttachment> = emptyList())
SyncPage(messages: List<Message>, accounts: List<Account>, cursor: String,
 hasMore: Boolean, reset: Boolean, canOrganize: Boolean)
```

All properties present, non-null, arrays default empty. `inlineAttachments` metadata exposes no object keys; reference is `cid:cloud-mail-ID`. Known authorized inline IMG storage/CID sources in native html are rewritten to that reference; external sources are preserved and clients block tracking by default. Legacy stored/Web HTML is unchanged. Native detail can hydrate numeric authorized image attachments into safe data URLs with byte/signature checks. `folder` is `inbox` or `sent`; once migration 0003 is applied, received mail can also report `archive` or `spam`. Sent mail always reports `sent` regardless of organization rows. `important` is an independent boolean, `false` by default including tombstones, and combineable with any folder. `receivedAt` is UTC ISO-8601. `status` retains existing Worker enum (0 received, 1 sent, 2 delivered, 3 bounced, 4 complained, 5 delayed, 6 saving, 7 no recipient, 8 failed). Deleted/purged/unowned messages are tombstones: id plus `deleted=true`, other properties safe defaults. Clients remove cached bodies/attachments for tombstones. BCC only returned for sender's sent copy, never received copy. Attachments carry numeric IDs, never storage keys.

## Routes

| Method / path | Input | Envelope data |
|---|---|---|
| POST `/login` | `{email,password}` | `{token,userId,email,expiresAt}` (expiresAt Unix seconds) |
| DELETE `/logout` | none | null; revokes current session |
| GET `/accounts` | none | `List<Account>` (complete replacement) |
| GET `/sync` | `cursor?`, `limit?` (positive, capped at 10), `batch?` (positive, capped at 90) | `SyncPage` |
| GET `/messages` | `q?`, `from?`, `to?`, `cc?`, `bcc?`, `subject?`, `folder?` inbox/sent/starred/archive/spam/important, `accountId?`, `read?`, `starred?`, `important?` true/false, `hasAttachment?` true/false, `after?` ISO date, `before?` ISO date, `next?`, `limit?` | `{messages,next:String?}` |
| GET `/messages/:id` | none | `Message` |
| POST `/actions` | `{operationId,messageId,accountId?,kind,value}` | `{operationId,message:Message}` |
| POST `/send` | see below | `{operationId,status,messageId:Long?}` |
| GET `/send/:operationId` | none | same send status |
| POST `/send/release` | `{operationId}` | recorded status or an atomic reservation of the missing ID as `failed` |
| GET `/attachments/:id` | none | binary, authenticated owner check, safe attachment disposition |

`operationId` is a random UUID (8–128 ASCII letters/digits/_/- accepted). Actions kind `read`, `star`, `delete`, `archive`, `spam`, `important`; explicit boolean value required. `delete=false` restores soft-deleted mail (Undo). Reusing ID with a different action/send payload returns 409. Actions are transactionally idempotent; replay returns current authoritative message. Non-idempotent legacy send is never auto-retried.

Send JSON: `{operationId,accountId,to:[String],cc:[String],bcc:[String],subject,text,html,replyToId:Long?,attachments:[{name,mimeType,contentBase64}]}`. At least one To address; ≤50 total recipients, ≤10 attachments, ≤20 MiB aggregate decoded attachments, ≤1 MiB body, safe filenames; Worker request cap 30 MiB. HTML supplied by composer must escape plain text. Existing sender account and reply mail must belong to caller. Resend keys remain only in Worker. `status` is `sent`, `pending`, `uncertain`, or `failed`. A durable D1 operation claims the request before sending. Resend receives a user-scoped idempotency key. Repeated POST never invokes provider twice; it returns persisted status. A timed-out/interrupted pending operation is reported uncertain after five minutes. Never automatically resubmit uncertain sends with a new ID. Keep local draft until status sent. Failed/uncertain operation cannot be restarted by same ID; user must review before creating a new operation.

After a 404 on a status lookup, keep the encrypted draft, operation ID and content locked. A delayed send may still arrive. The user can explicitly retry the identical payload under the same ID or request editing. The editing action calls `POST /send/release` with the original ID. It requires `email:send` and permits 30 requests per user per hour. An insert into the existing `app_send_operation` table competes with the original delivery on the same unique key. If release wins, the terminal row blocks any delayed delivery with 409. If delivery wins, release returns the current delivery status. Only a matching terminal `failed` response unlocks the draft. A missing release endpoint on older Workers or a lost response leaves the draft locked for another status lookup.

After a remembered session first refreshes successfully, the client checks restored send IDs using GET in groups of 12 with 15 seconds between groups. After a transient failure the next successful refresh resumes at the interrupted ID. A confirmation reports how many earlier sends the server confirmed as sent. An open composer keeps manual control. A failed lookup or release preserves the existing recovery state. An offline user can reconnect through a status lookup. A server response of `uncertain` enables two local choices with explicit confirmation. Creating an editable copy keeps the original ID on the locked draft. Removing the local draft ends status checks on this device. Neither action sends mail. A subsequent missing record cannot enable retry of a server-confirmed uncertain delivery.

Native replies use the address that owns the original message. A mismatched `accountId` and `replyToId` returns 400 before reserving a send operation. A forward uses a new message with a local link to its source and a fixed sender. Its encrypted draft keeps the list of outstanding downloads until every file is ready or the user explicitly omits the original files.

Optional [cross-device drafts](draft-sync.md) use an active version index, single-record GET, conditional PUT and a conditional DELETE before sending. Apply migration 0002 before enabling those routes. The sender and original reply account must match for both drafts and delivery.

## Search semantics

Organization requires the additive migration `0003_app_organization.sql`; `SyncPage.canOrganize` reports server capability and is `false` until it is applied. Organization state is sparse in `app_mail_organization(user_id,email_id,folder,important)`: unfiled, unimportant mail has no row and behaves as folder `inbox`, important `false`. Soft delete and undo preserve filing and importance; physical removal or ownership transfer to another user drops the row inside the same transaction. Every organization write emits an atomic `app_change_log` event, so sync replays folder/important changes like any other mutation.

`archive` and `spam` actions apply only to received mail (`type` 0); using them on sent mail returns 403, and unknown or unowned messages return 404, before any reservation. `true` moves the message to the requested folder (even from the other folder); `false` returns it to `inbox` only when it currently sits in that folder, otherwise it is a no-op. The `important` action is allowed on both sent and received mail and never changes the folder. All three are idempotent under their operation ID like other actions; replay returns the authoritative message. They require no additional role permission beyond mailbox ownership, matching `read`/`star`. Organization actions and organization folder/important filters return 400 when the migration is missing.

Native clients bind the original positive integer `accountId` to each encrypted queued operation. The Worker checks it against the current address before processing and inside the write batch. A moved message returns 404 without reserving the ID. The operation fingerprint still covers message, kind and value so an accepted operation can be replayed after an upgrade. Older clients can omit the precondition. An older Worker ignores it, so upgrade the Worker first for cross-address replay protection.

Filing, stars and importance are independent. New filing or importance actions for a deleted message return 404. Restore it first. Replaying an already accepted operation returns the current state, including a tombstone after deletion.

`GET /messages` includes archived mail by default. `inbox` contains unfiled received mail. `archive` and `spam` match only the exact folder. `important` and `starred` include both received and sent mail. Spam appears only with explicit `folder=spam`. The optional `important` and `starred` boolean filters combine with any folder, including spam.

Search covers all active mail in the selected address scope unless a folder is specified. Fields combine with AND. Each of `q`, `from`, `to`, `cc`, `bcc` and `subject` is a literal substring up to 200 characters. From matches the sender's address or display name. To and Cc match their respective recipient addresses. Free text and Bcc filters can only match Bcc on the sender's copy. SQLite lowercasing folds ASCII, while local Kotlin matching can also fold non-ASCII characters. Date-only endpoints include the entire UTC day. The attachment filter excludes inline images.

The native UI interprets `from:`, `to:`, `cc:`, `bcc:`, `subject:"two words"`, `is:read`, `is:unread`, `is:starred`, `has:attachment`, `in:sent`, `in:inbox`, `in:starred`, `after:` and `before:`. It sends typed parameters and leaves the remaining text in `q`. Results use descending message ID, one page at a time. Repeat the filters with the returned `next` until null. Older servers can ignore new parameters, so the client also checks field predicates. Offline results cover locally synchronized messages. These filters use existing mail, account, star and attachment rows and indexes.

## Sync semantics

First request without cursor returns `reset=true`, seeds client replacement and begins paged event replay. Cursor is signed, user-bound, epoch-bound opaque v1 token. Store page messages/accounts **and cursor atomically**. `accounts` on each page is the current complete list; remove data for absent accounts. Each page contains ≤10 event-derived authoritative message DTOs (deduplicated by remote ID). `hasMore=true` means call same endpoint with returned cursor until false. Each cycle has a fixed sequence watermark, so continuous incoming mail cannot prevent completion. New changes after watermark are fetched next cycle. Soft/hard deletion, transfers and attachments produce events, including legacy Web and email intake writes via SQLite triggers in the same transaction. State is server authoritative; no wall-clock last-write-wins. Empty pages still advance cursor. Duplicate IDs across pages are upserts, never duplicate messages.

Invalid signature, user/epoch mismatch, cursor ahead of log, or future pruning triggers a safe initial replay with `reset=true`. Client pending operations must survive reset. Log is append-only in v1; no retention/pruning until a reviewed minimum-cursor protocol exists. Existing records are seeded exactly once in migration. No second server email copy/database is created.

## Compatibility and deployment

New routes require migration `mail-worker/migrations/0001_app_v1.sql` after existing database initialization. They do not run DDL in HTTP requests. Existing routes, data and legacy JWT sessions retain their schemas and authentication behavior; new app JWTs have 30-day fixed expiry and independently revocable D1 sessions. App session revocation is strongly read from D1 rather than relying on eventually consistent KV. Existing role permissions gate account query, send and delete.

Private attachments require authenticated routes, including existing `/api/oss/*` and `/attachments/*`. Web needs authorized Blob fetch for those objects. Public custom R2/S3 domains must be disabled for attachments by operators before release. Public static background assets remain public. No production migration/deployment is performed during development.

Search and default sync pages contain at most 10 events. Native clients request `limit=5&batch=90`. After two small initial pages the Worker may send more events for small messages. Expanded pages must fit 16 KiB per distinct message and 256 KiB per response. The Worker estimates stored UTF-8 sizes including attachment metadata before loading bodies, then checks serialized DTOs, accounts and framing before advancing the cursor. Regular pages of up to `limit` events can exceed these budgets so large messages arrive intact. Older Workers ignore the optional parameter. Always follow the returned cursor and `hasMore`. See [batch sizing and migration compatibility](sync-transport.md).
