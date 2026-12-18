# Actual Worker HTTP fixture

Run from `mail-worker` after installing its locked dependencies:

```sh
npm run test:fixture
```

Wait for `Cloud Mail synthetic Worker ready at http://127.0.0.1:8789` before starting a native client or HTTP integration test. Override `CLOUD_MAIL_FIXTURE_PORT` for concurrent instances. Stop with Ctrl+C; each restart creates a clean ephemeral D1/KV/R2 environment. No Wrangler deployment configuration, account credentials, remote bindings or production data are loaded. Writable temporary-directory defaults are provided for Wrangler diagnostics.

The script bundles the actual `src/index.js` Worker with Wrangler's pinned esbuild and serves it through Miniflare on loopback only. It shares the synthetic current-schema definitions used by Vitest, and applies production migration SQL using official `readD1Migrations` parsing, preserving trigger bodies. Sessions, permissions, sync cursors, actions, attachments and internal delivery execute real Worker/D1/KV/R2 code. It supplies no Resend keys and blocks all outbound Worker requests. Use internal fixture recipients exclusively.

| Fixture | Value |
|---|---|
| Server origin | `http://127.0.0.1:8789` |
| Native API | `/api/app/v1` |
| Login 1 | `user1@example.com`, `fixture-password` |
| Login 2 | `user2@example.com`, `fixture-password` |
| Sender account IDs | 1 and 2 respectively |
| Initial user 1 messages | 11 and 12 |
| Initial user 2 message | 21 |
| Initial attachment | ID 1 on message 11, `fixture.txt`, `Synthetic document` (18 bytes) |

Login uses POST `/api/app/v1/login` with JSON `{email,password}`; subsequent calls set raw JWT `Authorization` with no Bearer prefix. Never print the returned token. Login or accounts calls are suitable readiness checks after the ready line. The native client must explicitly enable local HTTP for development and permit the loopback network connection in its test sandbox.

A meaningful end-to-end test logs in both users, synchronizes user 1, downloads attachment 1, applies read/star changes, sends a uniquely named message from account 1 to `user2@example.com` (optionally with a fixture attachment), syncs the recipient and confirms body and attachment content. Replay the same send operation ID and assert there is one delivered copy. Then revoke user 1's session and verify its next request returns 401. Keep operation IDs unique per test run or restart this fixture before rerunning to avoid durable idempotency replay.

The normal `npm test` suite stays independent and uses its own isolated bindings. This fixture is test-only; it must not be deployed or imported by production code. Its successful HTTP tests do not establish real Resend delivery, public bucket configuration, APNs/FCM, or production deployment readiness.

## Web (Vue) client against the fixture

The same synthetic logins work over the legacy web API the existing Vue client uses: POST `/api/login`, then raw JWT `Authorization` on GET `/api/my/loginUserInfo` and GET `/api/email/list`. `web-login-mailbox.spec.js` regression-covers this flow, and the synthetic schema in `synthetic-schema.mjs` carries every production entity the web routes touch (`setting`, `verify_record`, `user_oauth`, `user_passkey`, `oauth`, `reg_key`), translated verbatim from `src/entity` — extend it there when entities change, never with per-test ad-hoc patches.

To drive the real Vue dev UI from `mail-vue`:

```sh
VITE_BASE_URL=http://127.0.0.1:8789/api npm run dev
```

Verified proxy and networking pitfalls:

- The shell `VITE_BASE_URL` overrides the `.env` default (which points at Wrangler dev port 8787); without the override the login form silently targets a port the fixture does not listen on.
- No dev-server proxy is needed or effective in dev mode: axios uses the absolute base URL cross-origin and the Worker already answers preflight with `204` and `Access-Control-Allow-Origin: *`. A `server.proxy` entry for `/api` never matches these absolute requests.
- The fixture binds only `127.0.0.1`. `[::1]:8789` refuses connections, so on hosts where `localhost` resolves to IPv6 first, browser or proxy targets named `localhost` can fail intermittently — always use the numeric `127.0.0.1` in both the base URL and any proxy target.
- OAuth providers are absent (`websiteConfig` returns an empty `oauthProviders` list, verified) and Turnstile/registration-verification keys are unset, so password login is the verified fixture path. Passkey and registration flows are out of scope of this fixture verification.

## Android mailbox regression

For a standalone scaled fixture, run `CLOUD_MAIL_FIXTURE_MESSAGES=1000 npm --prefix mail-worker run test:fixture` from the repository root. The variable accepts exactly `100`, `1000` or `10000`. Each value is the total in user 1's inbox, including IDs 11 and 12. User 2 retains one separate message. Omit the variable for the original fixture above. The additional rows have fixed IDs, timestamps and plain-text body markers beyond the 512-character cache summary. Every tenth generated message also carries a larger HTML payload. Seeding precedes the real migration so that its initial change log covers the entire inbox.

For the automated run, leave port 8789 free or set `CLOUD_MAIL_FIXTURE_PORT` to another free port. Use a disposable Linux checkout with Node 22, Python 3.10+, JDK 21, Android SDK platform and build-tools 35.0.0, `ANDROID_HOME` set and `adb` on PATH. Boot a clean, unlocked API 35 default x86_64 Pixel 2 emulator in portrait with animations disabled. Set `ANDROID_SERIAL` to its emulator serial if multiple devices are running. The script requires an emulator without Cloud Mail installed, enables airplane mode, disables Wi-Fi and pre-grants the notification permission. It uses `adb reverse` for loopback access.

Run these commands from the repository root in the disposable checkout. The last Gradle command produces a local-HTTP Debug APK in that checkout's normal Debug output directory. Keep it local to this test.

```sh
npx --yes pnpm@10.15.0 --dir mail-vue install --frozen-lockfile
npx --yes pnpm@10.15.0 --dir mail-worker install --frozen-lockfile
npm --prefix mail-vue run build
(
  cd mail-kmp
  ./gradlew --no-daemon --dependency-verification=strict \
    -PcloudMailAllowLocalHttp=true -PcloudMailServerUrl= :composeApp:assembleDebug
)
python3 mail-kmp/scripts/android-mailbox-regression.py \
  mail-kmp/composeApp/build/outputs/apk/debug/composeApp-debug.apk
```

The default run covers all three sizes. Append `--sizes 100` or `--sizes 1000 10000` to select particular cases. Each case starts a fresh Worker, signs in via the native form, checks progress beyond the five-message page, opens a full body, waits for the exact inbox count and sync completion, scrolls to different rows and opens another body. It force-stops the app, launches a new process and requires the full inbox and newest row in the foreground. The script removes its reverse mapping, uninstalls its APK and stops the fixture after each case.

Allow time for the Worker's normal 120 sync requests per minute and the client's Retry-After handling. The legacy 10,000-message run took over 16 minutes at five events per page. Current clients opt into [bounded batches](../../docs/kmp/sync-transport.md) after two initial pages. The number of requests depends on message sizes. The 180-second inactivity watchdog renews on observed sync progress. Performance measurements are diagnostic. A missing UI state, process death, crash or ANR fails the run.

`mail-kmp/composeApp/build/android-mailbox/metrics.json` contains UTC start times, monotonic elapsed milliseconds, Android cold-launch times, observed counts, PSS/RSS in KiB, frame and jank counts, 95th-percentile frame times and crash/ANR counts. UI observation times include adb and UIAutomator overhead. Frame counters start at login, reset before the full-mailbox scroll and start fresh after the cold launch. The report contains only stage labels, timestamps, numbers and pass/fail flags. The script keeps UI dumps and Android logs in memory. Use physical-device traces to investigate hardware-specific jank.
