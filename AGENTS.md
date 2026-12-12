# AGENTS.md

## Scope and priorities

Twitch Dock Drops is a standalone Kotlin/JVM service with a web dashboard and an optional Docker
browser companion. Work in this repository. The development branch is `main`. Prioritize reliable
unattended operation, account isolation, safe claims and upgrades that preserve existing sessions,
settings and history. Mining must continue with the dashboard closed.

This repository owns the product's behavior. Use its contracts, source, configuration and tests.
There is no Android parity requirement. The `android` package under `src/` is JVM code maintained
here, including experimental Android TV login and support for legacy device sessions.

Follow the user's scope and explicit instructions over workflow defaults. Preserve existing work
and credentials. Make routine decisions autonomously. Ask when safe progress requires missing
information or authorization. For a read-only review, leave the checkout and upload folder alone.

## Start here

1. Before editing, run `git status --short`, `git branch --show-current`, and `git log -5 --oneline`.
   Record the baseline commit and staged, unstaged and untracked work. Inspect overlapping diffs,
   including `git diff --cached`. Recheck before staging if another task is active here.
2. Read `README.md`, relevant `ARCHITECTURE.md` sections, and the latest relevant verification,
   implementation checklist and known limitations in `PROJECT_STATUS.md`. Check dates and revisions.
   Verify reported defects against the current code even when the existing suite passes.
3. Follow the affected paths below through implementation and tests. Resolve discrepancies against
   current source and correct task-related documentation. Keep historical verification tied to its build.
4. For a multi-part audit or implementation, track each requirement, reproduction, fix, test result
   and remaining gap. Keep scratch notes outside the repository. After a context reset, revisit the
   original request, checklist and current diff before continuing.

| Task area | Additional reading / entry points |
| --- | --- |
| Installation, networking, environment, containers | `OPERATIONS.md`, `SECURITY.md`, build/Compose files, `.env.example` |
| API, persistence, outbound requests | `SECURITY.md`, `WebServer.kt`, `StateJson.kt`, `AppEnvironment.kt`, affected stores and clients |
| Authentication and recovery | `SECURITY.md`, `LocalMinerRuntime.kt`, `SessionValidation.kt`, `SessionCapabilities.kt`, `SecureSessionStore.kt`, `TwitchApiClient.kt` |
| Browser login and renewal | Browser sections of architecture and security docs, `BrowserLoginAdmission.kt`, `DashboardLogin.kt`, `BrowserRenewalClient.kt`, `browser/worker.mjs`, `browser/renewal.mjs`, viewer and helper |
| Inventory, selection, progress and failover | `LocalMinerRuntime.kt`, `TwitchApiClient.kt`, `TvCampaignInventory.kt`, `RewardEligibility.kt`, `CampaignTiming.kt`, `ProgressReporting.kt`, `HlsWatchTransport.kt` |
| Claims, history and alerts | `DropClaimRuntime.kt`, `ClaimHistoryStore.kt`, `DiscordNotifications.kt`, `OperationalAlerts.kt`, `SECURITY.md` |
| Dashboard | `src/main/resources/web/`, `StateJson.kt`, `src/test/js/`, `src/test/browser/` |
| Documentation only | Referenced paths, commands and current source. Skip unrelated builds. |

## Repository map

- `src/main/kotlin/app/twitchdockdrops/` hosts the API, redacting serializer, browser bridge,
  Discord notifications, atomic storage and safe-text utilities.
- `src/main/kotlin/com/nathan/twitchdropsminer/android/` contains `data/model/`, `data/local/`,
  `data/network/`, `data/twitch/` and `runtime/`. Compile these sources directly.
- `src/main/resources/web/` contains the framework-free dashboard, theme initializer, login viewer
  and downloadable `login-helper.mjs`. Use synthetic data for public assets in `docs/`.
- `browser/` contains the optional worker, activation and renewal modules, Dockerfile and offline
  capture test. The root `package.json` and `playwright.config.cjs` serve development tests.
- `build.gradle` and `settings.gradle` define the root JVM build. `Dockerfile`, `compose.yaml`,
  `compose.browser.yaml` and `.dockerignore` define delivery. Use `docker-server/` for uploads.

## Docker server copy folder

Refresh the ignored root `docker-server/` folder for changes intended for the server. Skip it for
reviews and documentation-only changes. Follow **Server copy folder** in `OPERATIONS.md`.

- Copy reviewed, tracked files from `src/` and `browser/`, plus `.dockerignore`, `.env.example`,
  `build.gradle`, `settings.gradle`, `Dockerfile`, `compose.yaml`, `compose.browser.yaml`, `LICENSE`,
  and `THIRD_PARTY_NOTICES.md`. Include JVM tests because the Dockerfile runs them.
- Exclude `.env`, data, credentials, sessions, logs, profiles, Git metadata, nested checkouts, scratch
  files, generated `build/`, `node_modules/` and root Node tooling. Keep the folder ignored by Git and
  Docker. Verify its resolved path is inside the root before refreshing it. Remove stale generated
  sources only. Preserve and flag unexpected files. Never recommend uploading private data.
- Compare the complete file list and SHA-256 hashes with the reviewed sources. Validate base and
  browser-merged Compose configurations from the copy with `config --quiet`. Never start the real stack.
- Report the absolute folder path. Have the user upload the **contents**, replacing `src/` and
  `browser/` completely. Preserve the server's existing `.env`, matching encryption key and
  `twitch-dock-drops-data` volume. Only fresh installs copy and configure `.env.example` as `.env`.
  Give the server command `docker compose -f compose.yaml -f compose.browser.yaml up --build -d`.

## Isolation and Git discipline

- Optional nested checkouts are independent. `TwitchDropsMiner/` is the Python project. Leave it
  untracked and out of `.gitignore`. `TwitchDropsMinerAndroid/` is the separately maintained mobile
  app and already ignored. Neither is needed for ordinary work. Scope searches to root paths.
- Only consult them for a relevant comparison. Record `git -C <checkout> status --short` and
  `git -C <checkout> rev-parse HEAD` before inspecting a checkout. Preserve its existing work.
  Never edit another project without an explicit request.
- Keep both out of Git staging, submodules, builds, tests, Docker contexts and upload bundles.
  Never initialize, absorb, synchronize or generate sources from them, invoke their tools or
  run an Android emulator. Root builds must work with both directories absent.
- Review `git diff` at meaningful checkpoints. Do not discard, overwrite, stage, or commit unrelated
  user work. Avoid blanket staging. Inspect staged and working-tree diffs.
- Never commit `.env`, `/data`, credentials, tokens, keys, sessions, logs, browser profiles, raw Twitch
  captures, or generated output. Add ignore rules when introducing generated artifact classes.
- Do not change Git configuration, remotes, branches, tags, or submodule pointers unless required by
  the task. Never fetch, pull, push, publish, or open a PR without explicit user authorization.
- Never use hard resets, forced checkout, clean commands, history rewriting, or destructive recovery
  without an explicit request and verified targets. Do not amend an existing commit by default.

## Runtime and recovery

- `LocalMinerRuntime` owns the authoritative `RuntimeSnapshot` and mining lifecycle. Keep commands
  serialized and async results guarded by session/operation generations. Cancelled or superseded
  work must not commit state, credentials, settings, logs, or counters.
- The JVM schedules login completion, validation, mining, progress checks, failover and claims.
  Bound concurrency, queues and retries. Coalesce refreshes and Twitch event hints. Preserve ordered,
  idempotent Start/Stop commands, report queue rejection and honor the latest intent after recovery.
- Normalize with `AppSettings.normalized()` and check merged list limits and encoded size before
  saving. Reset settings preserves login and mining intent. Reset session stops mining and clears
  session priorities and exclusions. Shutdown preserves Start/Stop intent.
- Share startup, hourly and manual OAuth validation per session, even while stopped. Check sooner
  when a verified token lifetime requires it. Only OAuth validation HTTP 401 proves token invalidity.
  Preserve credentials during outages, integrity failures and clock skew. On account or client
  mismatch, pause account work until ownership is verified. Never import history, watch, claim or
  notify for the wrong account.
- Keep code, viewer, verification, OAuth and browser proof deadlines separate and attempt-bound.
  Honor throttling through the worker, JVM bridge and scheduler. Allow one renewal at a time.
  Restore the prior viable login and latest intent after cancelled or failed replacement.
- Dashboard web sign-in and renewal use Chromium. Prefer verified restart-capable renewal for
  unattended use. The fallback needs the retained Docker browser or the desktop helper to stay
  running. Keep a working browser until a replacement passes identity and Drops checks and is saved
  atomically.
- The optional TV approval viewer uses Firefox ESR with Chromium fallback. The JVM owns polling and rotation.
  Preserve encrypted exchange checkpoints. Resume verification of a saved candidate after restart.
  Never resubmit a possibly consumed refresh grant after an uncertain exchange.

## Mining, claims and notifications

- Separate valid empty inventory from unavailable, malformed or partial data. Keep stale rows for
  display only. Trace missing, conflicting or failed evidence through merges and prerequisites.
  Block affected branches while preserving independently verified work. Public catalog entries
  help discovery. Twitch supplies account linkage, progress and claim evidence.
- Keep saved game priorities independent of inventory. Use the same fresh eligibility, filters,
  prerequisites and windows for selection, estimates and server-ranked Up next. Deadline ordering
  is opt-in within priority groups. Open Reward Campaigns stay outside mining, watch totals and claims.
- Missing progress stays unknown. Preserve stall and heartbeat failure tracking across refreshes
  for the same account, campaign, drop, channel and broadcast. Keep restriction checks, cooldowns,
  bounded participant rotation and failover effective even under frequent refreshes.
- Retain known account-link restrictions across same-account renewal. After `ACCOUNT_NOT_CONNECTED`,
  require fresh linkage and claim eligibility together for the same drop before resubmission.
  TV requires a Twitch-supplied claim identifier.
- Persist account-specific pending intent before submitting a claim. Prevent automatic HTTP replay.
  Reconcile uncertain outcomes with fresh inventory before retrying. Preserve cooldowns and terminal
  decisions. If history is unreadable, preserve it and pause claims while safe work continues.
- Send Discord claim alerts only after a new confirmation is committed. Keep historical imports
  silent and operational alerts opt-in, deduplicated and tied to actual incidents and recovery.
  Bound delivery, respect 429 delays and never replay ambiguous deliveries. Notification failure
  must not block mining.

## API, authentication, and persistence

- Keep browser and public API same-origin. Validate Host on every route and Origin on every mutation.
  Never trust forwarded headers to redefine that boundary.
- Prefer small, reviewable files and explicit routing. Never expose real credentials, encryption keys,
  raw sessions, or upstream response bodies through public APIs, logs, errors, fixtures, or screenshots.
- Read-only routes use GET. Mutations use POST/PUT with `application/json`, strict known fields/types,
  bounded values, and the 64 KiB body limit. Return stable JSON errors with an `error` field and
  appropriate HTTP status. Keep raw upstream diagnostics out of public errors.
- Commands return promptly while Twitch work runs on application coroutines. Acknowledge persistence
  mutations only after successful atomic storage. Bound upstream reads, concurrency, queues, and SSE clients.
- Use explicit redacting serializers, never reflective domain serialization. State/events must exclude
  OAuth tokens, device-code secrets, helper tickets, browser context, webhook URLs, keys and paths.
  Preserve the narrowly scoped pairing-code and login-frame responses defined in `ARCHITECTURE.md`.
- Update client, serializer tests, and `ARCHITECTURE.md` together when changing the state contract.
  Keep Twitch/user text escaped and outbound credential destinations narrowly allowlisted.
- Preserve the encrypted login until verified atomic replacement or explicit reset. Bind renewal
  to the original account and applicable lease. Keep webhook URLs encrypted. Use fixed diagnostic
  categories in public state, activity, logs and notifications.
- Keep browser control internal to loopback, with fixed routes, bounded input, and stale-view rejection.
  Never expose arbitrary navigation/CDP or proxy private worker status wholesale. Preserve the
  authenticated browser through Finish sign-in and renewal. Viewer input/frames are interactive-only.
- Never log login input, frames, cookies, tickets, or captured headers. Keep input/frames and tickets
  out of durable storage, browser profiles ephemeral, and accepted context inside the encrypted session.
  Use synthetic credentials and responses in tests.
- `/data` is the app container's only durable writable path. Preserve atomic settings/session writes,
  AES-GCM authentication, 32-byte key validation, owner-only permissions where supported, and recovery
  of corrupt/key-mismatched files without silently overwriting recoverable credentials.
- Preserve non-root containers, dropped capabilities, read-only roots, `no-new-privileges`, and app
  health checks. Document concrete reasons for security changes in `SECURITY.md`. The optional browser
  receives no miner volume, mounted secrets or Docker socket. Its profile stays ephemeral.
- Keep Compose's no-environment loopback default. `.env.example` explicitly opts into trusted LAN.
  LAN admission accepts only literal private/link-local addresses with matching HTTP Origin Host/port,
  never a public wildcard. LAN access provides no authentication.

## UI design and interaction

Keep the flat Apple/Anthropic-style dashboard with Twitch purple as its single primary accent.

- Reuse `app.css` mist, paper, line, ink, muted, twitch, mint, lilac, peach, sky, and lemon tokens and
  their existing tint/deep variants. Use `--accent` for text, `--accent-tint` for highlights, and
  `--accent-fill` (#9146ff) for solid controls/progress. Mint means live/success, lemon waiting, and
  danger tokens errors/destructive actions. Convey meaning with text as well as color.
- Use opaque surfaces, 1px hairline borders, and no gradients, blur, ambient decoration, or surface
  shadows. Dialogs/toasts may use `--shadow-pop`. Keep dark default and persisted light mode consistent.
- Use the existing system font stack, tight heading tracking, 13–15px body text, and nothing below
  11px. Preserve 8–20px rounding, 2px accent focus rings, 44px minimum touch targets, accessible
  contrast, keyboard navigation, and reduced-motion support. Limit motion to short opacity/color changes.
- Logged-out panels pair copy with factual steps/login information. Authenticated views use functional
  panels. The header owns global status and Start/Stop. Route hash navigation through `showView`.
- Ignore superseded polls, closed event streams and previous-account responses. Refresh claim history
  on committed revisions. Retry failed loads without refetching successful unchanged revisions.
- Preserve focus, selection, pointer drags, drafts and scroll during updates. Provide useful empty,
  loading, error, recovery and offline states at desktop, tablet and mobile widths.
- Prefer `textContent`. Escape every dynamic template value through the shared helper. Validate link
  destinations separately from escaping. Keep external navigation distinct from editing controls.
- Do not add remote fonts, UI frameworks, icon packages, or build tooling without a concrete need.

## Documentation lookup

For library, framework, SDK, API, CLI, cloud-service, Docker, Gradle, Kotlin, OkHttp, or coroutine
questions, use available Context7 tools or `ctx7` before relying on memory. Resolve the library and
query the relevant version's documentation. If unavailable or insufficient, use official documentation
and state material uncertainty. Do not invent a repository wrapper or use Android tooling.
Use current implementation and protocol evidence for private Twitch behavior. UI labels and public
API docs alone cannot establish it. Record meaningful dependency changes in the relevant project docs.

## Local tools on Windows

Use JDK 21 and Gradle 9.5.1. There is no root wrapper. If Gradle is missing from PATH, check
`%USERPROFILE%\.gradle\wrapper\dists\gradle-9.5.1-bin\` for the cached distribution and invoke its
`bin\gradle.bat` directly. Set `JAVA_HOME` for the current process as needed. A standalone JDK 21
has been available under `%ProgramFiles%\Android\openjdk\`.

Docker Desktop has been installed under `%LOCALAPPDATA%\Programs\DockerDesktop`. If `docker` is
absent from PATH, check `resources\bin\docker.exe` there and under `%ProgramFiles%\Docker\Docker`.
Invoke the resolved CLI as `& $dockerCli` in PowerShell. When container verification is relevant,
check the selected context and engine once. If that fails, distinguish denied access, a stopped
engine and a missing installation. Never silently switch contexts, reinstall or change global PATH.

Keep routine Docker Desktop verification to affected image builds and a brief isolated container
startup check (running without a restart loop, and the app's existing health check). Stop there unless
the user asks for deeper testing. Do not routinely run offline Chromium capture tests, login attempts,
mutation scenarios, restart/renewal exercises, or endurance tests in Docker. The app health check
reports local readiness only.

## Verification by change

Use all applicable rows. Reproduce reported failures when feasible and add focused permanent tests
for bugs and nontrivial behavior changes. Check both failure and recovery using synthetic accounts,
loopback mocks, controlled clocks and disposable storage. Assert observable results such as actual
HTTP request counts, saved records, retry timing and rendered state. Exercise Stop, reset, replacement
and stale completions for lifecycle changes. Recheck supplied reproductions separately from the suite.
Report blocked checks and skips explicitly. Never weaken assertions to make a run pass.

Leave manual UI, real Twitch accounts and Discord delivery to the user unless explicitly requested.
List affected checks, including Finish sign-in, natural renewal, restart recovery, earning, failover
and claims. Never infer live success from fixtures, container startup or past verification.

| Changed area | Required checks |
| --- | --- |
| Documentation/instructions only | Verify paths, commands and claims, review Markdown and run `git diff --check`. No builds or packaging. |
| JVM server, API, serializer, storage, miner core | Root Gradle tests in `src/test/kotlin/` and distribution build |
| Web JavaScript or login helper/worker | Node regression suite and syntax checks on changed scripts. Include JVM checks for contract or server changes. |
| Client HTML/CSS/interaction | Review markup and styles, run affected automated tests and hand off desktop/tablet/mobile, both themes, affected states and keyboard/focus checks. |
| Compose | Validate each affected base/merged configuration |
| Dockerfile, runtime dependencies, distribution | Build affected images once, check brief isolated startup and the existing app health check |
| Browser capture/login | Relevant JVM and Node tests. Run offline Chromium capture only when requested. |

Choose the relevant commands from the root. Node unit tests need no package installation.

```powershell
gradle test installDist
node --test src/test/js/*.cjs src/test/js/*.mjs
node --check src/main/resources/web/app.js
docker compose config --quiet
docker compose -f compose.yaml -f compose.browser.yaml config --quiet
docker compose build
docker compose -f compose.yaml -f compose.browser.yaml build
```

Use `gradle clean test installDist` for clean builds. Run `node --check` on every changed script.
For dashboard integration and accessibility coverage, see **Browser and accessibility tests** in
`OPERATIONS.md`. After `installDist` and the documented test setup, `npm run test:browser` runs
synthetic desktop/mobile Playwright checks in both themes on a disposable JVM at loopback port 18743.
Keep this separate from Docker browser capture and real-account testing.

Use quiet Compose validation to avoid printing secrets. Choose the base or merged build to avoid
rebuilding the app twice. Compose fixes container, network and volume names. Changing the project
name alone cannot isolate a smoke test. Override those resources or use a disposable local JVM.
Use an unused loopback port, disposable data and no production settings, credentials or webhooks.
For requested mutation smoke tests, send the expected Origin and JSON headers and verify state.
Clean up only resources created by this task.

For visual fixtures use `/?preview=active`, `/?preview=loggedout`, `/?preview=preparing`,
`/?preview=code`, or `/?preview=expired`. Preview controls do not verify real mutations or Twitch
behavior. See `OPERATIONS.md` for optional offline Chromium testing and deployment commands.

## Finish and handoff

1. Review the full task diff, run `git diff --check` and compare each requested outcome with fresh
   evidence. If you inspected a nested checkout, compare its status and HEAD with its baseline.
2. Update `PROJECT_STATUS.md` when behavior, scope, verification evidence, or known limitations change.
   Update `ARCHITECTURE.md` for contracts/design, `SECURITY.md` for trust boundaries, and `README.md` plus
   `OPERATIONS.md` for operator commands, ports, environment, or persistence changes. Avoid unrelated
   history rewrites and status churn for editorial-only edits.
3. For edits, stage only reviewed files or hunks, inspect `git diff --cached` and create one focused
   local commit with an imperative descriptive message unless the user asks otherwise. Preserve
   unrelated staged work. If it cannot be safely excluded, leave changes uncommitted and explain why.
4. Run `git status --short`. Report changes, checks run, failures, skips, unverified areas, commit ID
   and remaining user work. Record implementation gaps in `PROJECT_STATUS.md`. Keep automated results,
   live observations and pending operator checks separate. Flag unresolved deployment blockers.
