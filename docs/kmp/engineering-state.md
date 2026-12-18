# Cloud Mail engineering state

Integration branch `feat/cloud-mail-kmp` for [#19](https://github.com/bstbst0/cloud-mail/pull/19). Use this page for handoff. Record changes and measured evidence by revision, then check the current PR head and CI before continuing. The release gates live in [release-checklist.md](release-checklist.md).

## Takeover checkpoint · 2026-12-18

The starting revision was `1764efb`, with 19 commits. The open PR had no inline feedback. Copilot reported its review quota limit. The baseline covers the Worker API, KMP hosts, Web reader, sync and attachment fixes, native packaging, simulator signing, isolated staging harness and the Android cache-threading change. The staging and deployment entries in the historical work log do not grant permission for new operations.

- Recounted test XML from [run 39574385343](https://github.com/bstbst0/cloud-mail/actions/runs/39574385343). Nine jobs passed. Android ran 19 tests, iOS ran 14, Linux ran 53, Windows and macOS each ran 52 and skipped one Linux-only HTTP fixture test.
- Reviewed login images from Android API 35 and iOS, plus desktop compact, expanded and large-type samples. Mobile startup evidence ends at login. Compact mail shows duplicate titles and refresh controls. A one-message mailbox says “1 messages”.
- Local Linux checkout passed Worker 36/36, Chromium 6/6, Vue release build and whitespace checks. Build Vue before running Worker tests to populate the assets directory. The local Miniflare API returned 401 for an unauthenticated account request.
- Local Gradle verification rejected different bytes from the VM's default mirror order. Use JDK 21, SDK 35, a separate Gradle user home, Google Maven before the Central mirror and strict verification. Keep the repository checksums.

## Integration checkpoint · 2026-12-18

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

## Product gaps and acceptance criteria

Status describes the takeover revision. A passing test covers only its exercised path.

| Area | Status | Next acceptance check |
| --- | --- | --- |
| Addresses and identities | Partial | One login can filter its addresses. Keep selected sender and address consistent on compose, search and account removal. Separate server logins need independent session lifecycle. |
| Inbox, sent, starred | Implemented with tests | Preserve selected mail through refresh. Group conversations only with reliable account-scoped reply metadata. |
| Archive, spam, trash | Missing dedicated views | Archive reversibly, isolate spam from normal results, restore trash while retained. Legacy deletion currently produces content-free tombstones. |
| Labels, importance, bulk actions | Missing | Set explicit states, replay them in order offline, provide accessible multi-selection and undo. |
| Search | Partial | The “Search all mail” control currently applies the active folder. Align online and cached filters, add suggestions and bounded pagination. |
| Compose and recipients | Needs correction | Compose currently reopens the first draft. Create a fresh message from the selected address, keep drafts independently editable, avoid duplicate reply-all recipients, suggest contacts within scope. |
| HTML and attachments | Partial validation | Script-free reading, consent before external images, bounded authenticated transfers. Verify concurrent opening and cancellation. Desktop uses a text fallback. |
| Autosave and delivery | Partial | Encrypted local draft and uncertain-send protection exist. Add versioned cross-device text drafts, preserve conflicts and keep binary attachments local. |
| Changes and recovery | Implemented with tests | Signed cursor, atomic page and ordered queue exist. Rehearse interruption, revocation, large catch-up and concurrent devices. |
| Background and notification | Partial | Android WorkManager and iOS refresh exist. Verify privacy and host lifecycle. Desktop lacks a notifier. Push and exit-time desktop sync need additional infrastructure. |
| Performance | Partial | Existing 500-message regression limits work per merge. Measure 100, 1,000 and 10,000 with encrypted disk, cold/warm state, long bodies and actual Android login. |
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
- The integrator owns shared models, Worker mail actions, KMP repository and screens, conflict semantics, review, final verification and updates to the PR branch. Review diffs before integration and request independent review for high-impact changes.

## Roadmap and recovery

1. Reproduce strict builds, fix daily compose and search flows, measure encrypted cache costs and confirm device behavior after login. Compare like-for-like fixtures before keeping optimizations.
2. Integrate reviewed branches, exercise rollback on synthetic D1 and validate two-client convergence. A shared draft needs version checks and a single claim before sending. Keep the existing durable delivery identifier and never resubmit unknown outcomes.
3. Extend reversible mail organization across Worker, KMP and encrypted offline queue. Preserve legacy Web semantics. Validate account removal, partial replay and search across categories.
4. Iterate from actual runtime captures. Track gaps in keyboard, touch, offline feedback, compact layout and screen-reader labels. Recheck all platforms using CI on the integrated revision.
5. For Access-protected hosts, verify the tenant's supported [managed OAuth](https://developers.cloudflare.com/cloudflare-one/access-controls/applications/http-apps/managed-oauth/) configuration and native callback registration before enabling an interactive flow. Keep Access enabled, private object storage and the existing raw JWT contract. Use synthetic local data. Production configuration, migrations, DNS, MX, deployment, real delivery and paid services require separate authorization.

Resume with the current branch, working tree, open review comments and latest checks. Recreate the isolated fixture with [the HTTP test instructions](../../mail-worker/test/HTTP-FIXTURE.md). Treat historical measurements as a comparison point for the named revision only.
