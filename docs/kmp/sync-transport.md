# Opt-in batched native sync transport

The KMP client requests batching on initial and incremental sync. Older clients continue to receive regular pages.

## Problem

With `GET /api/app/v1/sync?limit=5`, the 10,002-message fixture takes 2,001 requests. The Worker allows 120 sync requests per user per 60-second window, so the legacy client crosses 16 rate-limit windows.

## Opt-in parameters

```text
GET /api/app/v1/sync?limit=5&batch=90[&cursor=<opaque cursor>]
```

| Parameter | Meaning |
|---|---|
| `limit` | Native page size. Unchanged: default 10, capped at 10. Used for warm-up pages and for every page that contains a large message. |
| `batch` | Opt-in maximum number of change events in a batched page. Integer >= 1, capped at 90. Missing or empty keeps the legacy transport. Values <= `limit` also keep the legacy transport. Non-integer values return 400. |

Client wiring: send `limit=5&batch=90` on every sync request, including the first request without a cursor. Keep storing the page and cursor atomically, and keep looping while `hasMore=true`. `SyncPage` is unchanged. A page can now contain up to 90 messages. A server without this change ignores `batch` and returns legacy pages.

## Semantics

- **Legacy default.** Requests without `batch` use the original query, page size and cursor payload.
- **Warm-up.** A reset (no cursor, an invalid or foreign cursor, or a rotated epoch) returns two native `limit` pages before batching, so the UI can show mail early. The signed cursor carries `warmup` only while warm-up pages remain. Incremental cycles batch immediately.
- **Metadata sizing.** A batched request first reads only `seq`, `message_id` and an integer size estimate for up to `batch + 1` events. The estimate sums stored UTF-8 lengths of the subject, text, HTML, recipient lists, sender name and address. Each attachment contributes the lengths of its filename, MIME type, object key and content ID plus 512 bytes of overhead. The Worker reads bodies only for the selected IDs.
- **Small messages only.** The Worker shortens the sequence prefix twice, first using the metadata estimate and then using encoded JSON after inline HTML normalization. Both checks allow up to 16 KiB per distinct message and 256 KiB total. The second check includes the account list, message separators and a 5 KiB allowance for the signed cursor and envelope. The cursor advances only through the final prefix, including duplicate events.
- **Large bodies.** If that prefix is shorter than `limit`, the Worker serves exactly the legacy page of `limit` events. A page that contains a large body therefore never holds more messages than the legacy transport. Large messages are always sent complete. Metadata-only messages are never sent.
- **Ordering and resumption.** Every page is a prefix of the event log in `seq` order. The cursor keeps the existing `after` and fixed `until` watermark. Changes after the watermark appear in the next cycle. Replaying a stored cursor returns the same events. Legacy and batched requests can alternate within one cycle without gaps or duplicates.
- **D1 limits.** 90 IDs keep the existing `IN (...)` message and attachment lookups below D1's 100 bound-parameter limit.
- **Rate limit.** Each request still counts once against `sync:<userId>`, 120 per 60 seconds. Batching only reduces the number of requests.
- **Search.** `/messages` search is unchanged.

The size budgets apply to pages expanded beyond `limit`. A regular page can exceed 256 KiB.

## Verification

`mail-worker/test/sync-transport.spec.js` uses the isolated D1 fixture and checks:

- legacy page sizes and cursor payloads;
- warm-up pages followed by batched pages with event order and DTOs identical to legacy;
- mixed bodies from 400 B to 1.5 MB delivered completely, with batched pages within the size budgets;
- multibyte filenames, long MIME values, inline image expansion and JSON escaping with repeated events;
- resumption from stored cursors while messages are added, changed, starred and deleted;
- switching between legacy and batched requests mid-cycle;
- deduplicated events, transfer tombstones, reset handling, batch validation and rate-limit accounting.

## Benchmark

Run all four scenarios together from `mail-worker/`.

```sh
npx vitest run test/sync-transport.bench.spec.js --mode sync-bench
```

The benchmark is skipped in the normal `npm test` run. Each scenario syncs the same synthetic isolated mailbox three times in each mode and checks that both modes yield identical DTO digests. Times are local `workerd` and D1 simulation medians on a Linux VM. They exclude network round trips and client parsing, encryption and storage. The tables record the initial implementation before the encoded-size check. A repeat after the check measured 17,818 ms and 2,066 ms for 10,002 small messages, with the same request counts and maximum page sizes. Other builds were active during the repeat.

The benchmark simulates rate-limit windows by clearing the fixture's rate table every 120 requests. **Projected lower bound** = (ceil(requests / 120) - 1) x 60 s + measured local processing. This is a projection, not a device measurement.

Small mailboxes use about 2 KiB per message. The mixed mailbox has 5% at 300 KB, 5% at 40 KB, about 13% at 12 KB, and the rest at 2 KiB. Message counts include the fixture's two existing messages.

| Scenario | Legacy requests | Batch requests | Legacy ms | Batch ms | First 100 messages, legacy | First 100 messages, batch | Projected lower bound, legacy | Projected lower bound, batch |
|---|---:|---:|---:|---:|---|---|---:|---:|
| 102 small | 21 | 4 | 127 | 37 | 20 requests, 122 ms | 3 requests, 31 ms | 0.13 s | 0.04 s |
| 1,002 small | 201 | 14 | 1,215 | 154 | 20 requests, 116 ms | 3 requests, 22 ms | 61.2 s | 0.15 s |
| 10,002 small | 2,001 | 114 | 13,395 | 1,435 | 20 requests, 114 ms | 3 requests, 20 ms | 973.4 s | 1.44 s |
| 1,002 mixed | 201 | 151 | 2,106 | 1,377 | 20 requests, 150 ms | 16 requests, 156 ms | 62.1 s | 61.4 s |

| Scenario | Legacy max page | Batch max page | Legacy total | Batch total |
|---|---:|---:|---:|---:|
| 102 small | 12,337 B | 215,232 B | 247,883 B | 241,080 B |
| 1,002 small | 12,340 B | 215,235 B | 2,469,005 B | 2,393,433 B |
| 10,002 small | 12,353 B | 215,418 B | 24,686,047 B | 23,919,108 B |
| 1,002 mixed | 320,247 B | 320,247 B | 20,548,773 B | 20,528,387 B |

Both modes return 5 messages on the first page.

Before the change, on base `6ed9fea`, the same benchmark sent `batch=90` and got legacy behavior: 21, 201, 2,001 and 201 requests. Legacy medians were 127, 1,339, 13,895 and 1,596 ms. The default path shows no request or byte change, and timing differences are within run-to-run noise.

## Limits

- The 10,000-message batched projection covers only Worker requests. Android must still parse, encrypt and store every message. The earlier desktop scale baseline measured about 4.2 s for 10,000 messages merged in 5-message pages.
- Mailboxes with many bodies over 16 KiB benefit less, because those pages fall back to `limit`.
- Restoring a 10,000-message snapshot sometimes disconnected the Workers pool. The dedicated `sync-bench` mode runs only this file in a fresh local database, clears generated messages, their change events and rate counters before each scenario, then verifies both original counts. The normal suite retains per-test storage isolation. Cursor byte lengths can vary with the sequence numbers.
