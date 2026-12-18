# Cloud Mail engineering state

Integration branch `feat/cloud-mail-kmp` for [#19](https://github.com/bstbst0/cloud-mail/pull/19). Use this page for handoff. Record changes and measured evidence by revision, then check the current PR head and CI before continuing. The release gates live in [release-checklist.md](release-checklist.md).

## Takeover checkpoint · 2026-12-18

The starting revision was `1764efb`, with 19 commits. The open PR had no inline feedback. Copilot reported its review quota limit. The baseline covers the Worker API, KMP hosts, Web reader, sync and attachment fixes, native packaging, simulator signing, isolated staging harness and the Android cache-threading change. The staging and deployment entries in the historical work log do not grant permission for new operations.

- Recounted test XML from [run 39574385343](https://github.com/bstbst0/cloud-mail/actions/runs/39574385343). Nine jobs passed. Android ran 19 tests, iOS ran 14, Linux ran 53, Windows and macOS each ran 52 and skipped one Linux-only HTTP fixture test.
- Reviewed login images from Android API 35 and iOS, plus desktop compact, expanded and large-type samples. Mobile startup evidence ends at login. Compact mail shows duplicate titles and refresh controls. A one-message mailbox says “1 messages”.
- Local Linux checkout passed Worker 36/36, Chromium 6/6, Vue release build and whitespace checks. Build Vue before running Worker tests to populate the assets directory. The local Miniflare API returned 401 for an unauthenticated account request.
- Local Gradle verification rejected different bytes from the VM's default mirror order. Use JDK 21, SDK 35, a separate Gradle user home, Google Maven before the Central mirror and strict verification. Keep the repository checksums.

## Integration through `456811c` · 2026-12-18

- `169c07f`, `238acae`, `c96c1de`, `a896784` and `0d54d1e` implement independent compose, reply and forward flows, sender-scoped recipient hints and typed search over online pages and saved mail. Regressions cover a delayed offline search racing account removal, literal addresses accepted with Enter, temporary HTTP 429/503 fallback, generated image data and explicit read-state filters.
- `6ed9fea` checks draft and send operation identity. The desktop UI tests cover closing and resuming a forward, explicitly omitting failed originals and explaining a terminal 20 MiB limit. Older replies restore the sender when the original message is cached. The Worker checks reply account ownership.
- `6efe16e`, `59c6fca` and `c952233` add private desktop tray alerts and persist notification state with page cursors. The first continuation of a legacy cursor is silent because older clients cannot distinguish partial replay from a stable cursor. Encrypted pending arrival IDs survive interrupted incremental polls. Recheck inbox membership and account ownership before platform unread filtering. Linux tray behavior was exercised. Windows and macOS tray behavior still need runtime checks.
- `7517f24` adds per-message remote image consent, private Web attachments, preview, share, retry and cancellation. Chromium passed 19 tests and the Vue release build succeeded. Independent review reproduced shared cancellation for inline/attachment duplicates, missing preview semantics and lost keyboard focus on account change.
- `e259893` and `2c4492d` introduce [versioned drafts](draft-sync.md). The active index and single-record reads avoid full snapshot restarts. Creation prefixes bound tombstones while preserving stale-write rejection. Tests cover replacement on case-insensitive email collisions, ignored inserts, rollback/reapply, two-device contention and role checks. Local Worker passed 72 tests across five files. Apply the reviewed, additive migration before serving this API. KMP integration is next.
- `c952233` passed 96 Desktop tests with real loopback Worker mail flow and the scale suite enabled, plus 29 Android unit tests, zero skips. Android debug APK and lint succeeded at `6ed9fea`. The initial API 35 login screen appeared in 3.523 seconds in one cold run. The separate Android baseline reached the 1,000-message inbox with 187 of 250 frames classified as janky. Full 10,000-message and follow-up runs need recording.

### Reproducible encrypted mailbox measurements

Run `CLOUD_MAIL_SCALE=1 xvfb-run -a ./gradlew --dependency-verification=strict :composeApp:desktopTest --tests '*MailboxScaleTest' --rerun` in `mail-kmp`. The test emits CSV in its JUnit XML. JVM medians in milliseconds across three trials after warm-up, disk SQLite and synthetic encrypted bodies. Baseline uses the `ee77c1e` poll cases. The final trial set includes `e40e0f1` and `c952233`. These are repository and view-model timings without network latency.

| Messages | Empty poll before → after | Five existing before → after | Warm inbox before → after | Offline search before → after |
| ---: | ---: | ---: | ---: | ---: |
| 100 | 7.98 → 3.11 | 8.53 → 4.51 | 3.58 → 0.92 | 7.36 → 5.10 |
| 1,000 | 24.35 → 4.07 | 27.22 → 4.60 | 16.63 → 1.30 | 23.81 → 17.91 |
| 10,000 | 181.75 → 5.22 | 191.57 → 4.04 | 178.70 → 4.54 | 196.80 → 148.35 |

The 10,000-message empty poll decrypted 10,003 → 4 records. Five existing updates decrypted 10,008 → 9. Warm inbox switching decrypted 10,002 → 2, with measured thread allocations 183.42 → 0.47 MB. The session preview index checks a random revision token on every read and invalidates across SQLite connections. Offline search still decrypts 10,002 records and allocates about 176.52 MB. Its elapsed time fluctuates and the workload remains linear.

## Integrated regressions at `688e033` · 2026-12-18

All local runs used synthetic mail and an isolated Worker. Check the CI run's exact SHA before carrying forward Apple, Windows or packaging results.

- JDK 21, strict Gradle verification and Xvfb passed 125 desktop tests with zero skips. Both `CLOUD_MAIL_SCALE=1` and `CLOUD_MAIL_E2E_URL` were set. The desktop suite includes 19 Compose UI cases, a live two-user HTTP test and a two-connection SQLite WAL test. The Linux DEB built successfully.
- Android passed 37 unit tests, Debug and test APK assembly, lint (12 warnings, zero errors) and four instrumented API 35 cache tests. The latter read and replaced multi-MiB drafts and messages, raced sync with an offline action, and replaced the mailbox during decryption.
- Chromium passed 22 tests. The Vue release build supplied the assets for 106 Worker tests and four separate opt-in [transport benchmarks](sync-transport.md). The Worker suite exercises draft migration, rollback and reapplication. The local provider is a test double.
- On Linux, the running app was exercised across repeated maximize/restore, Ctrl+K, Tab and Shift+Tab in the editor, draft save/reopen, send, receive, reply, forward and download. A second local user recovered the same 18 attachment bytes. At 100% and 150% type, settings scrolled in the 540×900 window and on the wide layout. The large-type 2160×650 case included the right gutter. The 340 px Web preview showed slight toolbar edge clipping with all five controls reachable.

### Correctness and compatibility

- `82f6c16` checks the verified credential and active user at D1 session insertion. Tests cover resets both before and after issuance, ban, deletion, capacity and legacy verifier compatibility. Android `1df4aee` and `be323ad` move notification routing into a private activity. The target must match server, user and unexpired session both at tap and selection. Device notification delivery and OS tap handling need separate verification.
- `a088b86` validates native and Web attachment base64 in linear time. `b63b68a` and `710e952` reassemble encrypted SQLite values in 512 KiB slices inside one snapshot. `7362e9c` serializes desktop memory-only connection use across threads. Integration with `bf7d2e5` releases the writer before mailbox decryption. Two racing revisions fall back to a single transaction, which can delay writes. `c25ae2c` initializes legacy revision tokens only for populated partitions.
- `edd6f3d` and `abc895f` retain an authorized account association on a content-free deletion record. Undo works before or after acknowledgement. Both anonymous and account-bearing tombstones stay hidden pending server restoration. A revoked address loses its pending actions.
- `02d6244` and `becafbc` implement opt-in [draft sync](draft-sync.md), single-device send claims, bounded downloads and conflict copies. A discard racing a newer edit retains that edit and reports the conflict. Text drafts require migration `0002`. Files and forwarding drafts stay local.
- `53679a2`, `2a9edf3` and `60f99f1` implement [delivery recovery](api-contract.md). After a missing operation the sender can explicitly retry the original request or reserve the original ID as failed before editing. An uncertain delivery stays locked. Restored status checks resume after transient failures without sending another copy.
- `93020e4` preserves the first surviving visible mail and pixel offset across growth, shrink and reorder. Jump to newest acts once. Subsequent arrivals offer the button again. When all visible rows disappear the list uses its normal bounds. Search uses its own navigation.

### Measured costs

In a local three-trial Worker benchmark, 10,002 small messages took 2,001 → 114 requests and a median 12,153 → 1,367 ms of local processing. The largest expanded page was 215,418 bytes. For 1,002 mixed-size messages the request count fell from 201 to 151, still above one 120-request window. The harness clears the isolated rate table between simulated windows. Wall time on a real connection includes rate waits. Large mail can use the original five-event page.

For a warm 10,000-message desktop mailbox, applying an offline star change, publishing and acknowledging it took a three-trial median 368.1 → 17.0 ms with `ea5f103`. Preview decryptions fell from 20,000 to zero and test-thread allocation from 368.7 to 1.02 MB. Network time is excluded.

API 35 software-rendered emulator, [synthetic post-login regression](../../mail-worker/test/HTTP-FIXTURE.md), anchored list with short reads. Each run matched two selected subjects to body suffixes, scrolled, force-stopped, relaunched and verified the newest row. Zero crashes, ANRs or unexpected exits across all three sizes. Times include UI observation. PSS is the maximum sampled at checkpoints.

| Messages | Login submit to full inbox | Restart to restored inbox | PSS MiB | Load janky/total | Post-load scroll janky/total |
| ---: | ---: | ---: | ---: | ---: | ---: |
| 100 | 10.19 s | 5.09 s | 121.2 | 31/82 | 7/15 |
| 1,000 | 10.11 s | 10.28 s | 126.6 | 32/63 | 18/35 |
| 10,000 | 32.32 s | 54.00 s | 136.7 | 80/125 | 7/47 |

The original 10,000-message run took over 17 minutes. Before short reads, one restore took 88 seconds. A separately instrumented 1,000-row scan blocked a settings writer for 1,840 ms and the 10,000-row writer timed out. With short reads the 10,000-row scan took 17.94 seconds and the writer waited 6 ms. Cold recovery still decrypts one envelope per message. Measure reduced decryption counts against initial sync, disk cost, hot actions, sparse IDs, legacy caches, reset, revocation, logout and concurrent writers.

## Product gaps and acceptance criteria

Status reflects the latest integrated checkpoint above. A passing test covers only its exercised path.

| Area | Status | Next acceptance check |
| --- | --- | --- |
| Addresses and identities | Partial | One login can filter its addresses. Keep selected sender and address consistent on compose, search and account removal. Separate server logins need independent session lifecycle. |
| Inbox, sent, starred | Implemented with tests | Preserve selected mail through refresh. Group conversations only with reliable account-scoped reply metadata. |
| Archive, spam, trash | Missing dedicated views | Archive reversibly, isolate spam from normal results, restore trash while retained. Legacy deletion currently produces content-free tombstones. |
| Labels, importance, bulk actions | Missing | Set explicit states, replay them in order offline, provide accessible multi-selection and undo. |
| Search | Implemented with tests | All-mail filters, server paging and offline body scan work. Add suggestions and reduce offline search cost. |
| Compose and recipients | Implemented with tests | Fresh compose, independent drafts, reply-all deduplication and scoped suggestions work. Verify IME and screen-reader behavior on devices. |
| HTML and attachments | Partial validation | Chromium covers per-mail consent, concurrent cancellation, authenticated preview and focus return. Verify native sharing, Safari and Firefox. Desktop uses a text fallback. |
| Autosave and delivery | Implemented with tests | Two-device text sync and recovery have synthetic coverage. Exercise on independent hosts with intermittent connectivity. |
| Changes and recovery | Implemented with tests | Signed cursor, atomic page, ordered queue and Undo work. Extend to retained mail and bulk edits. |
| Background and notification | Partial | Android WorkManager, iOS refresh and desktop tray alerts exist. Exercise host lifecycle and OS delivery. Push and exit-time desktop sync need additional infrastructure. |
| Performance | Needs improvement | Android reload time and load jank remain high. Verify encrypted preview reuse and measure hardware power separately. |
| Packaging and accessibility | Partial validation | Recheck medium, compact, expanded, dark, large text and keyboard focus. Signed distribution, real devices and power measurements need suitable hardware and credentials. |

Product references include Gmail [search operators](https://support.google.com/mail/answer/7190?hl=en), [suggestions](https://support.google.com/mail/answer/6593?hl=en), [archive](https://support.google.com/mail/answer/6576?hl=en), [conversation view](https://support.google.com/mail/answer/5900?hl=en), Thunderbird [context-sensitive shortcuts](https://support.mozilla.org/en-US/kb/keyboard-shortcuts-thunderbird) and Outlook [mobile and desktop interaction](https://support.microsoft.com/en-us/outlook/compare-outlook-for-pc-outlook-on-the-web-and-outlook-for-ios-android).

## Parallel ownership and integration

- `devin/cloud19-recipients` owns recipient completion and its tests.
- `devin/cloud19-desktop-notify` owns foreground desktop notification lifecycle.
- `devin/cloud19-scale` owns the desktop encrypted mailbox benchmark.
- `devin/cloud19-drafts-api` owns the versioned draft service, migration and rollback.
- `devin/cloud19-web-privacy` owns the Web reader and private attachment UX.
- `devin/cloud19-android-qa` owns the synthetic login regression, fixture and automation.
- `devin/cloud19-sync-transport` measures opt-in larger Worker sync pages. `devin/cloud19-web-a11y` addresses the independent Chromium review. Other reviewers use separate worktrees for compose, notification, Web and draft consistency checks.
- `devin/cloud19-session-issue`, `devin/cloud19-android-routing` and `devin/cloud19-attachment-size` address session issuance, notification ownership and large sends. Reviewers checked the integrated cache, draft recovery, interrupted send and viewport changes in independent branches.
- The integrator owns shared models, Worker mail actions, KMP repository and screens, conflict semantics, review, final verification and updates to the PR branch. Review diffs before integration and request independent review for high-impact changes.

## Roadmap and recovery

1. Repeat the API 35 scaled regression and installed-app notification routing checks. Measure encrypted preview batches with the same fixtures before accepting a cold-start improvement.
2. Recheck PR feedback and CI on each integrated head. For local regression, build Vue first, run Worker tests and the separate sync benchmark, then run desktop with a fresh loopback fixture and both opt-in flags. Keep strict dependency verification enabled.
3. Extend reversible mail organization across Worker, KMP and encrypted offline queue. Preserve legacy Web semantics. Validate account removal, partial replay and search across categories.
4. Iterate from actual runtime captures. Track gaps in keyboard, touch, offline feedback, compact layout and screen-reader labels. Recheck all platforms using CI on the integrated revision.
5. For Access-protected hosts, verify the tenant's supported [managed OAuth](https://developers.cloudflare.com/cloudflare-one/access-controls/applications/http-apps/managed-oauth/) configuration and native callback registration before enabling an interactive flow. Keep Access enabled, private object storage and the existing raw JWT contract. Use synthetic local data. Production configuration, migrations, DNS, MX, deployment, real delivery and paid services require separate authorization.

Resume with the current branch, working tree, open review comments and latest checks. Recreate the isolated fixture with [the HTTP test instructions](../../mail-worker/test/HTTP-FIXTURE.md). Treat historical measurements as a comparison point for the named revision only.
