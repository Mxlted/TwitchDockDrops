# Architecture

## Goal

Run Twitch Dock Drops unattended as a restartable Kotlin/JVM service in Docker. The service owns
the Twitch session, mining decisions and claim history. The web dashboard shows that state and
accepts commands. Mining continues when the dashboard closes.

## Runtime shape

```text
Browser
  |  same-origin HTTP + server-sent state events
  v
JDK HttpServer / WebApi
  |-- static client resources
  |-- command endpoints
  |-- redacted state serialization
  v
LocalMinerRuntime (root-owned JVM source)
  |-- TwitchApiClient (root-owned JVM source)
  |-- JVM settings adapter -> /data/settings.json
  |-- JVM encrypted session adapter -> /data/session.enc
  |-- JVM bounded log adapter -> /data/runtime.log
  `-- JVM network status provider
```

The base Compose file runs this graph as one service. Splitting the static UI, API, and miner into separate
containers would add synchronization and failure modes without improving isolation: they share one
account session and one authoritative runtime state. `compose.browser.yaml` optionally adds an isolated
Firefox/Chromium companion under Xvfb for dashboard authentication. It shares only the app's network namespace,
has no data mounts, listens on loopback 8091, and is accessed through the existing same-origin JVM API.

At process startup, `LocalMinerRuntime` restores any encrypted Twitch session and honors the persisted
`miningRequested` intent: a previously running miner resumes, while a previously stopped miner only
schedules an inventory refresh. Both paths run on the application coroutine scope so local process
readiness does not depend on Twitch reachability. The same intent resumes mining after a successful
re-login; process shutdown stops and joins work without changing it.

### Execution model

`LocalMinerRuntime` is the single lifecycle owner. Start, stop, login, refresh, reset, authentication
completion, and credential-expiry commands pass through one serialized command channel. Twitch work
runs in child coroutines, but each job carries session and operation generations plus a guarded commit
context. Every Twitch completion is revalidated before state, activity, logs, counters, credentials,
claim-attempt tracking, or settings can change. A cancellation-insensitive response from a cancelled
or superseded job therefore cannot commit local state after a reset, replacement login, stop, session
expiry, or newer refresh. Twitch side effects that completed remotely cannot be undone.

Only one mining loop, authentication attempt, and standalone inventory refresh can be authoritative
at a time. Repeated start commands are idempotent. Refresh commands received while mining are
coalesced into the mining loop instead of creating a competing inventory job. The command channel is
bounded at 32. Refreshes and event hints can coalesce. Explicit Start and Stop remain FIFO, with
idempotent execution and an HTTP 503 when the queue cannot accept a request. The dashboard serializes
its own clicks and only combines adjacent duplicates. Automatic resumes consult the latest intent.
User commands persist changed intent inside the serialized flow. Session reset clears the intent,
while preference reset preserves it. Intent persistence is best-effort: a storage failure emits a safe
warning but never prevents the requested Start or Stop lifecycle transition. Device authorization parses
`authorization_pending`, increases its polling interval for `slow_down`, surfaces `access_denied` and
`expired_token` immediately without routing either terminal outcome through transient retry, and
rejects malformed/unknown replies. It retries genuinely transient
Twitch/network failures until the code expires, and a completed login immediately schedules inventory
loading. Ordinary login start is idempotent while a code is being
prepared or a still-valid code is being polled. A separate replacement command cancels and invalidates
that attempt before requesting a new code. Mining and refresh commands received during authorization
leave the displayed code, activation URL, and expiry intact.

Each accepted account owns a `SessionValidation` monitor following
[Twitch’s token validation requirements](https://dev.twitch.tv/docs/authentication/validate-tokens/). Restoration validates immediately, even
with a cached username or saved Stop. New admissions already validated their identity. A per-session
mutex shares work with mining, standalone refresh, rejection handling and renewal preflight. After
success the next check is due in an hour or at an earlier credible positive OAuth expiry (30-second
minimum between short-lifetime checks). Outages and rate limits schedule bounded retries. The timer
rechecks wall time at least every 15 seconds after sleeping. A rollback triggers a fresh check.
Only validation HTTP 401 can expire an account. Generation checks discard late results. This schedule
does not depend on the inventory interval. The mining loop waits on state changes.
Settings changes, channel-control requests, refresh requests, higher-priority channel checks,
three-minute current-channel status checks, and watch deadlines wake it through coroutine selection.
The live recheck abandons offline or category-mismatched streams immediately; a changed broadcast ID
refreshes channel metadata and invalidates cached watch configuration before the next heartbeat. Watch
heartbeats retain their own cadence, so a settings change, priority check, or live recheck does not
accidentally emit an extra heartbeat. Idle waits also include the earliest future campaign or drop start
and pending claim-retry deadline; active waits include the current campaign and drop ends. A boundary wake
re-evaluates cached lifecycle dates and refreshes inventory as needed, so later scheduled drops do not
wait for the hourly refresh and do not cause busy polling. Independent Twitch detail/channel lookups use
a fixed-size sliding worker pool, so a slow early lookup does not hold all later candidates behind a
fixed batch and large inventories cannot create one suspended coroutine per candidate. Campaign detail
requests are skipped when summary/inventory fields are already sufficient. The shared HTTP client also
bounds each complete upstream call, including redirects and response-body reads, to two minutes.

Device polling accepts both OAuth `error` and Twitch's documented `message` response field. HTTP
429/5xx remains transient even if its body resembles a terminal OAuth error. OAuth parsing failures
use fixed diagnostics; device-request 4xx rejections other than 429 stop authorization immediately.
No raw OAuth response text is surfaced. Validation requires the session's Android or web client ID
and a positive numeric user ID; only a validation HTTP 401 proves token invalidity. A 403, client
mismatch, malformed validation, or integrity rejection preserves the encrypted credential. Pure
GraphQL `invalid oauth token` / `failed integrity check` errors without data or an execution path
also trigger OAuth validation, including when HTTP status is 200. Partial data is retained and this
transport never automatically replays a claim.
Starting replacement authorization preserves the old encrypted credential until successful atomic
replacement; failure to obtain a new code does not delete it. Start/refresh commands cannot use that
preserved credential while authorization is active. Explicit session reset still deletes it.

The 2026-10-04 upstream review covers rangermix/TwitchDropsMiner through `1182d0172458` (v2.1.1).
The desktop fallback uses a root-owned Node helper modeled on upstream's browser-context
capture. It uses a temporary native Chromium profile for interactive Twitch login, then regular headed
browser captures for renewal, with a nonzero loopback debugging port. It correlates issued integrity
tokens with successful authenticated campaign
responses and transfers only allowlisted request headers, user agent, and issuance/expiry timestamps.
The JVM validates the web OAuth client/account and both Inventory and Campaigns queries before atomic
encrypted save. Each helper lease binds to the first accepted account. Renewal goes through the same
generation-guarded runtime authentication command and resumes saved mining intent. Chromium is not
installed in the JVM image; renewal runs in the optional browser companion or desktop helper.
Upstream's helper protocol is not supported.
Existing Android mobile sessions remain supported. The older proposal to replace the default client
was not adopted; the new Android TV flow is separate and experimental (see below).

`BrowserLoginAdmission` owns a single in-memory pairing lease: a random 72-bit one-use code with a
ten-minute expiry and five-guess limit becomes a random 256-bit helper ticket. A successful claim starts a separate
20-minute desktop deadline including up to 15 minutes of interaction and time for capture. Managed
login has 16 minutes for startup, interaction and capture. The worker budgets eight minutes of
interaction and reports its current step deadline. Submission starts a 150-second verification
window with at most 120 seconds of verification work. Each expiry is bound to its admission
generation. Accepted uploads extend the ticket for 24 hours. New pairing, reset, and process restart
revoke it. Ticket-authenticated status reports only connected/verifying/ready/failed state. Late
verification cannot commit after reset or a replacement. The desktop helper stops on capture, transfer, or
verification failure; reconnect to resume. Expired integrity proof blocks authenticated requests
without deleting the saved credential. Browser-context persistence remains within the encrypted
session envelope, and old sessions load without migration. Discarded CDP response bodies (`-32000` on
`Network.getResponseBody`) are skipped while waiting for complete evidence. Unrelated unauthenticated
GraphQL bodies are not read. Other command errors retain only the method and numeric code.

Clock-skew retries and immediate Start or Refresh use one restore path. It binds the saved
account, shared validation monitor and renewal job before account work. A known account or
client mismatch blocks work and invalidates outstanding results. Backoff and offline responses
preserve that block until matching validation or verified replacement. Only authoritative OAuth
validation HTTP 401 proves invalidity.

### Optional dashboard browser

`DashboardLogin` owns authentication transport only. Starting login requests a serialized runtime
command that opens and claims an admission lease atomically; neither pairing code nor ticket enters
the public state. A coroutine serializes companion startup, status/context transfers, and cleanup.
For TV device approval, the companion opens Twitch's fixed activation page in a temporary Firefox ESR
profile. Puppeteer Core 25.19.0 controls the viewport. A local Firefox startup failure selects
Chromium for that attempt. The runtime polls the existing device grant and verifies the account.
Closing its viewer leaves a pending code available for approval on another device. The worker's
eight-minute approval window starts before launch. The bridge checks the worker ID and runtime
generation, then projects `remainingSeconds` for that window and `codeExpiresAt` for the current
code. After exchange, `capturing` shows only the runtime's `verificationExpiresAt`. Verification
ends at the earlier of two minutes or the earliest known token expiry. Replacement invalidates the
old view and its timeout. The dashboard and viewer never use a code deadline as an OAuth lifetime.

For web login, the worker opens a headed Chromium browser under Xvfb. The UI relays JPEG frames and a bounded set of
click, text, scroll, and key commands. Capture starts before the login page so proof issued during
sign-in is retained. Finish sign-in collects successful Drops evidence in that same browser and reads
only the secure, HttpOnly `KP_UIDz-ssn` cookie for exact host `k.twitchcdn.net`, path `/`. If present,
the worker attempts independent issuance in an owned temporary browser while preserving the login
browser. If the cookie is absent or independent issuance fails, Finish uses the verified captured
context and retains the authenticated headed browser inside Docker. Missing-cookie bootstrap is no
longer a login prerequisite. The JVM still validates OAuth identity, Inventory and Campaigns before
atomic save and acknowledgment in either mode. Successful SDK issuance closes the login browser;
fallback retains it only after JVM acceptance. The dashboard releases the transfer with `/release`;
the runtime owns all subsequent renewal timing. No mining, heartbeat or claim scheduler moves to the
companion. The desktop helper remains a separate fallback requiring its computer to stay running.
The capture stream only queues relevant OAuth-context request, response and completion events,
excluding preflights and unrelated assets/telemetry. Completed non-campaign evidence is discarded;
at most 16 successful campaign requests and 16 issued proofs are retained. Initial capture has a
two-minute deadline and reloads campaigns every 30 seconds if proof and successful campaign data
have not yet matched. Optional independent SDK issuance has a 150-second deadline.
Fixed browser-failure codes distinguish login timeout, capture and server acceptance timeout.
Legacy SDK failure codes remain recognized by the JVM bridge, but SDK failures in the current worker
use the retained-browser fallback. No raw diagnostics are forwarded.
SDK renewal accepts a structurally valid saved seed, including an expired cookie after OAuth identity
validation; retained-browser renewal requires its private browser lease.

`BrowserSessionContext` optionally includes `sdk_cookie: {value, expires_at}` inside the existing
encrypted session only (36 KiB maximum context). Older contexts remain readable. This is not a
general cookie jar or persistent browser profile. `LocalMinerRuntime` wakes one renewal job at the earlier of a confirmed integrity
rejection and the scheduled time. The lead before the usable cutoff is the smaller of 810 seconds
and three quarters of the usable lifetime. This budgets two 375-second attempts (15-second identity
check, 180-second issuance, 180-second verification), one 15-second retry and 45 seconds for
persistence and overhead when proof lifetime permits. A ten-second minimum delay bounds fast cycles.
A request-scoped signal requires an explicit integrity-only failure and successful OAuth check.
Generic HTTP errors never imply rejected proof. Timed and reactive triggers share one owner and
cannot bypass retry delays. A fresh candidate can survive a temporary verification outage in memory. The private
`BrowserRenewalClient` sends a bounded context to the companion's fixed loopback `/renew` route and
polls only its own attempt ID. Each attempt creates and removes a temporary profile. Container issuance
uses ordinary Chromium on a separate authenticated Xvfb display: `xvfb-run -a`, a 1280x800 screen,
a 1200x760 browser window, and Xauthority inside the owner-only profile. It never shares the interactive
login display. The owned process group is terminated on completion, failure, timeout or cancellation.
Interactive and renewal Chromium processes disable GPU acceleration inside the container so overlapping
headed Chromium instances fit the existing process/thread limit. Desktop helpers keep their default
rendering configuration. Cleanup drains the owned POSIX process group even if its launcher exits first.
Startup selects the single owned `about:blank` page through read-only target listing; readiness
retries never create additional tabs or renderer processes.
Non-container issuance retains its existing browser-mode option. A blank
Twitch-origin document loads the fixed Twitch SDK and issues `/integrity`; acceptance requires a
matching uncached POST response, a different token, advancing proof expiry and an advancing SDK-cookie
expiry. Issuance builds a separate allowlist: Authorization, Client-Id, Client-Session-Id,
Client-Version, canonical X-Device-Id, and a new random 32-character Client-Request-Id for every
request. SDK renewal retains the original GraphQL headers with only the proof replaced;
request IDs are never saved. No direct HTTP-only proof refresh is used.

Recovery validation and a correlated issuance response can return a private `rate_limited`
category with `retryAfterSeconds`. Numeric or HTTP-date hints become a bounded integer delay
(1–604800 seconds, 15 if invalid or absent). The server validates the operation ID and waits for
the longer of its exponential backoff and that delay. Cancellation interrupts the wait.

Before issuance, the runtime validates the saved OAuth client/account with a 15-second deadline.
The private request carries the expected account ID. For an expired or nearly expired SDK cookie,
the worker independently validates that identity before creating fresh SDK state in an empty owned
profile; it never installs the old cookie. Fresh uncached, correlated issuance and advancing proof/cookie
expiry are mandatory. The worker exchange and JVM account/campaign verification each have a
180-second outer deadline. Only an OAuth validation HTTP 401 enters invalid-session handling;
network, malformed responses, mismatched identities and inconclusive catalog results preserve storage.

As an alternative to `sdk_cookie`, the encrypted context may contain `browser_lease`, a random UUID
identifying the one retained browser. These fields are mutually exclusive and absent from public
state/events/logs. The account `statusText` identifies the renewal mode.
`/renew` with a lease captures a different, advancing proof and authenticated Drops
evidence in that browser, bound to the original OAuth token/client/device. `/release` discards a
transfer or cancels a renewal attempt without stopping the retained browser. `/revoke` accepts only
the matching private lease and closes its browser/profile. Reset, committed replacement, authoritative expiry,
and orderly JVM shutdown revoke that lease; Stop preserves it. Stale IDs/leases cannot stop a newer
browser. Viewer input/frames remain disabled after Finish. There is no worker renewal timer.

Starting a replacement closes only the previous transfer. Until a successful replacement is saved,
the old retained lease remains available for restoration after cancellation, denial or expiry.
With `upgradeRetainedBrowser` enabled, the next retained renewal after 30 minutes may also try
independent issuance with the currently scoped SDK cookie when more than six minutes of proof
remain. At most three attempts per lease are spaced at least six hours apart. The JVM checks
OAuth identity, device, advancing proof and both Drops collections, then saves the replacement
before revoking the old lease. Ordinary issuance failure falls back to retained capture.

The retained profile remains on tmpfs and is not exported. A browser-service restart or orderly JVM
shutdown requires reconnecting in this mode. An unexpected JVM-process restart can reuse a surviving
browser with the encrypted lease only while their shared network namespace remains intact. An
app-container restart can leave the companion in an older namespace; restart both services together
to restore loopback connectivity, then reconnect in retained-browser mode. Missing/dead browsers
produce fixed reconnect guidance while preserving
saved credentials; ordinary capture/transport failures retry with bounded backoff. This fallback
removes the SDK-seed gate but does not establish live unattended Twitch acceptance.

Renewal validates the same account and both Drops queries while the current miner continues. Only a
successful, generation-checked atomic save replaces the context and restarts work with saved mining
intent. Transient failures preserve the saved context and retry at 15 seconds, doubling to five minutes,
independently of the saved SDK cookie expiry (or while the retained browser is available). Only authoritative
token invalidity clears credentials. Reset,
replacement login and shutdown cancel renewal and invalidate late results; Stop preserves renewal
but prevents it from restarting mining, even if saving Stop fails. An in-memory intent remains authoritative
for the current process. Renewal storage errors use fixed diagnostics and leave the previous encrypted
session intact. A validated browser result can be saved again while it is fresh if the first local
write fails. Shutdown joins renewal cleanup and preserves Start/Stop intent.

The runtime also tracks the same 15-second safety margin used by outgoing browser requests.
If renewal has not completed by that deadline, the command loop cancels watch and inventory work,
retains confirmed campaign data, and leaves the saved Start/Stop intent in effect. A queued
refresh cannot restart work with the old proof. The renewal job continues independently.
A missing retained browser requires replacement sign-in. A connection failure to the companion
keeps retrying. Deadline and failure messages carry the session generation so late messages
cannot pause a replacement login. The runtime records each change in Activity.

Public browser endpoints explicitly serialize a view ID, state/error, or JPEG image. A device approval
view also includes its mode and current public activation code. The worker's
private status can include captured context but is never proxied wholesale. Worker routes reject
Origin-bearing requests, require an internal header and the exact loopback Host, disable CORS, and
bound bodies. The JVM only calls a fixed loopback address without redirects. It never exposes arbitrary
CDP commands or URL navigation. View IDs reject stale input and frames after replacement. Interactive
login is limited to eight minutes; captures and verification are time-bounded. Browser profiles stay
on tmpfs; only the scoped SDK cookie or private retained-browser lease joins the encrypted context in
the miner volume. Seed-based sessions can attempt recovery across restarts even after cookie expiry; revoked OAuth,
inconclusive validation or a Twitch challenge can still require login.
New helper login, reset, cancellation, and shutdown stop the companion session; runtime generations
and lease revocation independently block late credential commits. A renewal request cannot replace an
interactive login. Original encrypted credentials survive failed replacement and transient renewal.

Watch transport follows the playlist/segment repair in rangermix/TwitchDropsMiner
[`bb832c2`](https://github.com/rangermix/TwitchDropsMiner/commit/bb832c223cb323275c36bc454db0103019a9e4b0).
The root runtime polls HLS about every ten seconds: authenticated `PlaybackAccessToken` goes only
to the existing GraphQL endpoint, its scoped signature/value authorize the fixed Usher master
playlist, and the lowest advertised bandwidth variant supplies media segment URLs. Playlist GETs
read metadata only; new segments receive HEAD requests, never video/audio body GETs. The parser
requires `#EXTM3U`, paired variant/segment tags, trusted URLs, at most 128 entries and 256 KiB bodies.
Successful segment URLs are deduplicated in a 256-entry cache for the selected account/channel/
broadcast. Same-broadcast metadata/inventory reloads retain it; changed identity/broadcast and
mining-run cleanup discard it. Failed segments retry, and media 401/403/404 invalidates the playlist
for reacquisition without expiring OAuth. Every request boundary checks the selected channel and
operation; cancelled HTTP calls close their responses. Cleanup ownership prevents an old cancelled
run from clearing a newer run's state. A poll has a ten-second budget, playlist/playback requests
five seconds, and individual HEADs three seconds. CurrentDrop requests and any subsequent OAuth
revalidation each have a five-second budget so they cannot indefinitely delay stream polling.

Direct Spade telemetry remains auxiliary, attempted at most once per 59 seconds with a five-second
budget. It cannot turn a failed HLS poll into success, and telemetry failure does not invalidate the
HLS cache. Each telemetry attempt builds a new uncompressed Base64 JSON array containing one
`minute-watched` event, then form-POSTs it as `data` to the discovered Spade URL. The payload includes
the canonical channel login, numeric user ID, broadcast/channel/game IDs, a millisecond UTC timestamp,
and Twitch's live, logged-in, location, player, mute, hidden, and minutes fields. No
`sendSpadeEvents` GraphQL mutation or gzip wrapper participates in the watch path.
The channel page and hashed settings bundle are fetched with the saved Twitch session. Production
configuration bundles are accepted only from `assets.twitch.tv` or the legacy
`static.twitchcdn.net` settings path. Collector discovery accepts either the `beacon_url`/`beaconUrl`
or legacy `spade_url`/`spadeUrl` key; event delivery is restricted to the current
`https://beacon.twitch.tv/track` collector or the legacy `https://spade.twitch.tv` host.
Progress checks retain the configured `watchIntervalSeconds` cadence (59 seconds by default),
including across channel and inventory refreshes within a run. Settings labels this **Progress
check**; stream polling is independent. Neither a segment response nor a telemetry 204 adds minutes,
completes prerequisites or unlocks a claim. Only Twitch CurrentDrop/Inventory evidence can do that.
Intervening successful playlist polls preserve a progress error until a fresh progress observation.

Each mining run keeps one watch across inventory passes. Campaign ranking runs first. Only a live,
Drops-enabled channel returned by the new search with the same ID and login can continue. A manual
choice takes precedence within that campaign. Automatic choices resist viewer-count changes within
the same participant and follow rank. A new broadcast starts a new watch. For the same broadcast,
refresh keeps the playlist and live-status deadlines. A refresh queued during discovery waits for
one already-due playlist poll, then wakes the loop. This prevents repeated hints from delaying
every poll. A live recheck rejects a mismatched channel ID or login before updating the broadcast.

Automatic selection exhausts linked work before unlinked work by default: linked claimed-progress,
linked viewing-progress, linked fresh, unlinked claimed-progress, unlinked viewing-progress, then
unlinked fresh. Fallback to other games is enabled for new and reset settings; an explicitly saved off
preference remains authoritative. User-saved ordering remains authoritative. Both campaign and drop
start/end windows must be open before work is watchable, including when the drop omits its own end.
Completed or claimable drops remain claim candidates after their watch window.
Within the prioritized-game group, promotion checks only games earlier than the current game in the
saved order; fallback work still checks every higher fallback group. Promotion results are revalidated
against the latest settings before they commit.

Selection evaluates reward eligibility and groups the candidates once per search. The miner tries
those groups in order using the same ranking as **Up next**. A successful, explicitly empty game
directory page can serve another campaign for the same account, category and page size within that
search. The next search starts fresh. Failed or partial responses cannot exclude later candidates.
Participant lists and verification of a followed stream's available campaigns stay separate.

`settings.preferFollowedChannels` is an optional boolean on `PUT /api/settings`, persisted with a
default of false. When enabled, each channel search reads up to 100 live follows for the current
account once and shares that list across its campaign candidates. The server ranks campaigns first.
Campaign allowlists limit the search to their participants. For directory campaigns, a follow
must match the streamed category and Twitch's `DropsHighlightService_AvailableDrops` response
must identify the selected campaign before the stream gains preference. This also admits verified
follows outside the directory page. Eligibility, account restrictions, and failure cooldowns apply
before ranking by ACL membership, viewers, and name. Followed streams can exchange positions only
within the same ACL rank and set of eligible campaigns. All timed drops in a campaign share its
stream rules. This preserves streamer-specific reward opportunities when campaign windows overlap.
The optional lookups have a ten-second budget for the follow list and another for each campaign's
verification, with at most four concurrent channel checks. An unavailable lookup preserves ordinary discovery. The follow
list stays in the search coroutine and never enters public state or storage.

Special Events (`509663`) and IRL (`509672`) campaigns allow an explicitly listed live participant
to stream another category. Campaign category IDs remain server-side; names alone never enable this
exception. Initial ACL discovery, channel-picker discovery, and periodic live rechecks use the same
campaign-aware lookup. Both numeric channel ID and login must match the participant list. Ordinary
campaigns and campaigns without a participant list keep the category requirement. Watch events
retain the actual streamed game name and ID; priority selection still uses the campaign category.

Active promotion deadlines also include the next known campaign/drop start boundary. After that
instant, only future boundaries are considered, preventing a tight loop on the same start time.
While a promotion lookup is in flight, its timer is omitted from the active wait: completion wakes
the loop directly, and heartbeat/status deadlines remain active. Slow lookups cannot spin on an
overdue promotion timer.

Unlinked attempts use a short speculative validation window, but the first progress increase no longer
disables supervision. Both linked and confirmed-unlinked work continue through a longer sustained-stall
watchdog. Unavailable or mismatched progress data is not evidence of a stall. A confirmed stall first
renews cached watch configuration, then abandons the channel if a fresh configuration also stalls. The
normal selector tries another channel for the same campaign, the next campaign in the same group, and
only then the next fallback group. Existing channel cooldowns prevent rapid cycling. If Twitch reports
progress for a different known campaign, the runtime follows that authoritative campaign when settings
permit it. If Twitch reports a drop absent from the current inventory, the same mining loop retains the
watch and refreshes inventory immediately. Persistent unknown reports are limited to one automatic
refresh every five minutes, avoiding both the normal 15-minute minimum wait and a rapid refresh loop.
The reported ID must itself be watchable. Reports for old, filtered or locked drops enter the
same bounded reconciliation path and cannot confirm a different reward. A different campaign must
also allow the stream. Selection checks that campaign before applying the reported minutes, so a
final sample can complete the last reward without disqualifying its channel. A filter change or a
completed drop awaiting account linking may leave a new drop active on the same stream. The new
drop needs its own observation before the runtime reports confirmed progress or checks for a stall.

The runtime keeps consecutive rejected watches and transient backoff with the current account,
campaign, drop, channel, broadcast and linkage. Inventory reloads and event hints preserve that
identity. An accepted heartbeat clears the failures. A new watch starts with a fresh count.

### Account channel restrictions

Browser sessions check the authenticated `ChannelBanStatus` query during directory/allowlist discovery
and live channel rechecks. Only an error-free response with the requested numeric channel ID and
`self.banStatus` supplies evidence. A boolean `isPermanent` marks a ban whether true or false;
false means temporary. A valid timezone-aware `expiresAt` ends a temporary restriction. Permanent
bans ignore expiry; missing or invalid temporary expiry waits for an explicit null unban response.
Missing, malformed, wrong-channel, unsupported and failed checks retain previous confirmed state.

The account-owned memory cache holds at most 2,048 channels, uses a three-minute check cadence
including failures, and retains active restrictions across same-account rediscovery and proof renewal.
Saturation refuses additional admission rather than discarding a confirmed restriction. Lookup work
uses the existing bounded worker pool, a ten-second check budget and five-second HTTP budget.
Account replacement/reset/shutdown invalidate pending results; changing account clears this state.
The cache is ephemeral and is checked again after process restart.

Discovery, campaign allowlists, manual selection, promotion, current-channel rechecks and watch delivery
all apply the same restriction gate. Expiry participates in idle discovery wakeups. HLS/telemetry use
only the cached gate, including at request boundaries, without a ban query on each stream poll.
This optional query has verified support only for browser identity; TV and legacy device identities
skip it while retaining any restrictions confirmed for the same account. No broadcast failure, absent progress or unsupported query invents a ban.
Game priorities, fallback ordering, exclusions, prerequisites, progress and claim handling are unchanged.

## Root-owned JVM core

The service owns both Kotlin trees under `src/main/kotlin/`. The `app/twitchdockdrops/` tree
contains the host, HTTP API, browser bridge and notifications. The legacy package
`com/nathan/twitchdropsminer/android/` contains JVM models, persistence, Twitch transport and the
mining runtime. Its name reflects the project's origins. Experimental Android TV and legacy device
sessions are Twitch authentication methods implemented here.

The root build, tests and containers run independently of any other checkout. The Android app is
maintained separately. Changes to either project carry no requirement to match the other.

## State and commands

`GET /api/state` returns one redacted state document containing the runtime snapshot, settings, and
local logs. `GET /api/events` is a server-sent event stream of the same document. The access token,
device code secret, encryption key, and filesystem paths are never serialized. Campaign ACL
membership remains server-side for selection and is not included in campaign state payloads.

`snapshot.account.method` is `device`, `android_tv` (experimental), `browser`, or `dashboard` during integrated sign-in. An accepted
integrated session uses `browser`, since its persisted credential type is the same as the helper's.
`snapshot.sessionHealth` exposes `renewalMode` (`docker_sdk`, `docker_retained`, `desktop_helper`,
`tv_refresh`, `manual` or `none`), `restartCapable`, `renewing`, `validationIssue` and nullable timestamps
`validatedAt`, `renewedAt`, `nextValidationAt`, `nextRenewalAt`, `oauthExpiresAt` and `proofExpiresAt`.
`account.expiresAt` concerns interactive admission only. `account.verificationExpiresAt` is a nullable
ISO instant for final TV verification. `snapshot.miningRequested` remains
available when no job is running. `POST /api/auth/check` takes `{}`, shares scheduled validation,
and rejects repeated requests inside a minute with HTTP 429. `POST /api/auth/cancel` accepts only
`{attempt}` matching the current integer `snapshot.loginAttempt`. A stale generation is a no-op.
Managed dashboard status includes bounded `remainingSeconds` when known. These fields contain no
private browser identifiers.

`snapshot.account.browserRenewal` is normally null. During a renewal problem it contains a fixed
`message`, a `proofExpired` boolean, and a nullable `retryAt` timestamp.
The account's `reconnectRequired` flag enables the appropriate browser or TV sign-in action.
A notice can arrive while the current proof is still usable.
At expiry, `miningActive` continues to reflect a pending Start so the Stop control stays available.
The notice survives unrelated watch errors and Stop. A newly verified session clears it.
`snapshot.account.username` is nullable public identity from the OAuth validation response's `login`
field, exposed only while authenticated. Browser and device login save it inside the existing
encrypted session envelope; older envelopes without it remain readable. Mining validation refreshes
the displayed name, and a stopped inventory refresh tries validation after loading campaigns when
the name is missing. Inconclusive lookup failures retain the inventory and numeric-ID fallback;
authoritative token expiry follows the existing sign-out path. Identity updates use the same
operation-generation guard as other runtime updates. Overview and Settings display the account
separately from the watched channel, using a local initials badge without profile-image requests.
For desktop browser pairing, `oauthCode` contains the
short-lived pairing code and `expiresAt` its deadline; `oauthUrl` is absent. Full browser context and
helper tickets never enter state/events/logs. The client renders helper instructions rather than
Twitch activation for this method. `dashboard` omits `oauthCode` and links to `/browser-login.html`.

`GET /api/auth/options` advertises configured dashboard support. `GET /api/auth/dashboard/status`
returns `{id,state,error}` (including an explicit unavailable state). A device approval view also has
`mode: "activation"` and shows the current public `userCode` during startup and interaction.
`GET /api/auth/dashboard/frame?id=...` returns `{image}` for the current interactive view.
All responses bypass caches. The `start`, `activate`, `finish`,
`input`, and `cancel` routes under that prefix use POST, trusted Origin, strict JSON and the normal body
limit. Start returns immediately after local lease setup and launches browser work asynchronously.
Activate takes an empty object and attaches to the current TV authorization attempt. Cancel requires
the matching view ID. Canceling or failing a pending managed web login and expiring an unaccepted
pairing both restore the saved login and its mining intent. An older attempt cannot restore over a newer one.
Helper status includes a per-ticket `revision` that advances after each verified save. A paired helper
checks it after an interrupted submission. Temporary verification failure during helper renewal leaves
the previous account active. An unchanged, still-current proof keeps its revision and skips the write.
The dashboard bridge retries interrupted status reads and confirms a lost acknowledgment against the
same browser and submission. Initial browser verification
retries temporary read failures for up to two minutes within the proof's remaining usable lifetime.
Input is at most 256 characters or a bounded coordinate/navigation event; credentials are relayed
without trimming, logging, or persistence. Session material is never returned to the viewer.

`snapshot.rewardCampaigns` is a separate, display-only list of reward promotions, with explicit
`id`, `name`, nullable `brand`, `gameName`, `summary`, `startsAt`, `endsAt`, `rewardNames`, and
`rewardGroups` fields. Each group exposes only its reward names and nullable integer `timesEarned`.
`snapshot.rewardCampaignsAvailable` distinguishes a complete empty list from unavailable/partial data.
The existing `ViewerDropsDashboard` request now sets `fetchRewardCampaigns=true` and reads
`data.rewardCampaignsAvailableToUser`; the Inventory operation and its claim data remain unchanged.
The mapper bounds listings to 500 campaigns, validates IDs/names/date windows, and deduplicates names
from `rewardGroups[].rewards` and the legacy `rewards` array. Dates, rather than the reward `status`
enum, determine which campaigns are open. Fields were checked against Twitch's public Drops client
bundle on 2026-09-29; the existing persisted query hash is retained. No private redemption values,
codes, instructions URLs, or raw upstream objects enter the state document.
When promotions are listed, one optional `RewardCampaignProgress` read obtains
`viewerRewardDropCampaignsInProgress[].rewardGroups[].self.grantCount`. The mapper joins counts by
campaign and group ID. For older listings without group IDs the authenticated group supplies its own
reward names. A reported zero is valid. Missing, malformed, negative or ambiguous counts stay
unknown. A count lookup failure leaves the listing and timed Drops usable.
The guarded runtime inventory path replaces complete lists and merges partial results with prior
details, marking them unavailable; failures retain prior details with the same stale indication.
New sessions/reset clear reward data. Reward campaigns never enter `CampaignPrioritySelector`,
watch heartbeats, claims, drop totals, or saved game priorities. The Campaigns view shows an independent
Show/Hide panel, four-row pages, and a fixed HTTPS Twitch campaigns link. The compact reward panel sits
beside the Drop list at viewport widths of 1280px and above and follows it in document order below
that breakpoint. Reward summaries show two names; Details exposes the full description and reward
list. Expanded details remain in browser presentation state across panel toggles and state updates.
Existing Drop filters apply only to the Drop list. Earning and redeeming Open Reward Campaigns
remain Twitch actions.

`snapshot.selectionPreview` contains up to five campaign IDs, excluding the current campaign, in
the order produced by `CampaignPrioritySelector.orderedCandidates`. The same selection stages power
the miner and this redacted preview, including saved category ranks, exclusions, watch windows, and
custom fallback order. This does not perform channel lookups or create another scheduler. The browser
resolves these IDs against the serialized campaigns to render **Up next**. Each queued campaign's
`nextDropId` identifies the same filtered, unlocked drop the miner would watch at that instant.
The dashboard uses that drop's reward artwork, falling back to campaign art or initials, and shows
confirmed watch minutes only when `progressKnown` is true.

`queueEstimate` supplies eligible `minutes`, tightest `deadline`, `marginSeconds`, `reason` and
`pendingPrerequisite`. Filtered-out rewards do not consume watch time. Shared prerequisites count
once. Unknown progress leaves estimates null. Optional `deadlineAware` orders feasible candidates by
smallest spare time inside each existing priority group, followed by unknown and negative budgets.
It leaves user priorities and Auto Mode groups intact. Default ordering and the queue reason
use fresh eligible claims and known partial progress. Display-only rows cannot affect either.
The estimator selects available work in earning order, preferring known progress, and advances
to a future start only when no unlocked work is ready. It assumes immediate successful claims
for costing. Mining still waits for actual prerequisite confirmation.
State uses one timestamp for selection, effective start/end flags and active totals. SSE also projects
the next campaign/drop boundary and minute changes in active estimates without upstream queries.
A fresh event invalidates old fallback requests, including late failures. Stale EventSource instances
cannot update the view.

The runtime removes channel cooldowns and known restrictions before paging an allowlist. Exhausting
the list cannot open a directory search. A caller filtering after lookup advances past the inspected
page even on a live match. For large participant lists an unsuccessful search advances a bounded account/campaign cursor
(500 entries, at most 100 distinct participants per pass). Eligibility checks and follow preferences
apply to the current slice. A GraphQL 429 pauses new calls across concurrent lookups. A single watch
checkpoint preserves confirmed observations and configuration recovery across refreshes for the
same account, campaign, drop, channel, broadcast and link mode. Missing observations do not count
as zero or advance the stall counter.

`GET /api/categories/search?q=...&after=...` performs a read-only public category lookup. It accepts
one `q` parameter of 2–100 characters and an optional opaque `after` cursor for queries of 4+ characters.
It validates Host, method, duplicate/unknown parameters, and cursor size/characters, and returns
explicitly serialized `{query, categories: [{id, name}], nextCursor}`. Two- or three-character searches
return at most 12 results and a null cursor; 4+ characters return up to 50 per page and a nullable next
cursor. Missing/invalid queries or paging on a short query return 400,
capacity exhaustion returns 429, and upstream failures return a safe 502 error. It does not touch
settings, credentials, `RuntimeSnapshot`, or the miner command queue.
`TwitchCategorySearch` sends an anonymous `SearchCategories` GraphQL query with JSON variables to the
fixed Twitch endpoint. `CategorySearchRequest` owns query normalization, validation, cursor rules, and
page limits; the route, search provider, and explicit serializer share the same validated request.
The transport separates bounded HTTP reads from page, category, and continuation parsing.
Two semaphore slots, a 15-second whole-call timeout, a 128 KiB response limit,
and a 32-entry/five-minute memory cache keyed by case-insensitive query plus cursor bound its cost
independently of mining. Redirects are disabled. Each request fetches exactly one page. Continuations
use the final edge cursor because Twitch's `pageInfo.endCursor` is null. Malformed, repeated, missing,
or oversized cursors fail safely; oversized pages fail rather than silently skipping truncated entries.
The private query was verified against Twitch on 2026-09-22; it can change independently of this app.

Every route validates Host against `TWITCH_DROPS_TRUSTED_HOSTS` before routing. Mutations under
`/api/*` additionally require a `TWITCH_DROPS_TRUSTED_ORIGINS` Origin, the exact route method,
`application/json`, an object body no larger than 64 KiB, known fields, exact JSON primitive types,
and bounded values. Forwarded headers are ignored. Errors are stable JSON with an `error` field.

`TWITCH_DROPS_ALLOW_LAN` is an opt-in extension to those static allowlists. It accepts only literal
private or link-local IP Host values. A LAN mutation must use HTTP and its Origin host and port must
match the request Host exactly, so another LAN web origin cannot issue commands merely because both
addresses are private. Public IPs and inferred DNS names remain rejected.

Persistence mutations share one server mutex and return HTTP 200 only after atomic local storage
succeeds. Commands whose Twitch/network work continues asynchronously return HTTP 202. An acknowledged
log clear holds the repository lock through deletion, so it cannot erase a later append. Long Twitch
calls run on coroutines without holding an HTTP connection open. The browser suppresses an identical
mutation while that command is in flight, and the runtime remains the final idempotency boundary.
`PUT /api/settings` also accepts boolean `deadlineAware`, `upgradeRetainedBrowser` and `operationalAlerts`,
all off by default. The repository checks merged collection sizes before normalization and measures
the actual UTF-8 representation including compatibility fields before atomic replacement. A list
overflow or write over 512 KiB returns 409 without updating the stored or in-memory preferences.

`/api/auth/start` begins login idempotently.
`/api/auth/replace` explicitly invalidates the current device-code generation and requests a new code.
The default UI uses `POST /api/auth/browser/start` with `{}` to create/replace pairing. The desktop
helper uses POST `/api/auth/browser/claim` with `{code}`, `/submit` with `{ticket,context}`, and
`/status` with `{ticket}`. These routes enforce the same Host, Origin, JSON, and 64 KiB request limits;
context is independently capped at 36 KiB with exact fields and bounded ASCII header values. Claim
returns `ticket`, `expiresAt` and `interactiveSeconds` only to the caller. Submit returns 202 after
local admission while verification runs asynchronously. Status returns lease state and revision. `/login-helper.mjs` is a no-cache attachment.

Direct execution listens on loopback by default. Compose explicitly uses a container-internal
`0.0.0.0` listener while retaining loopback host publication unless `.env` opts into LAN binding.
Reverse proxies must configure external trusted hosts and origins explicitly.

## Persistence

### Discord claim notifications

After the claim history file commits a new claim or reconciles a pending intent as claimed, it
passes public campaign and reward metadata to a bounded worker. An already-claimed Twitch reply,
an imported historical reward and a repeated inventory observation are silent. A failed history
write produces no notification. Delivery is best effort and leaves the recorded claim intact.
The worker sends one request at a time, keeps up to 32 pending alerts, and cancels stale work when
the destination changes. Only a definite 429 is retried twice, honoring a bounded `Retry-After` or
JSON `retry_after` from [Discord’s rate-limit response](https://docs.discord.com/developers/topics/rate-limits/). An ambiguous response is never replayed. The application never downloads reward
artwork for notifications. Optional `operationalAlerts` samples runtime state every 15 seconds.
Manual login required, 30 minutes without a usable requested watch and their recoveries produce
fixed messages. A watch recovers only while authenticated and active, with usable proof and a
`confirmed` observation for the active drop on the current broadcast. Switching channels, broadcasts,
campaigns or drops invalidates the old confirmation. Absent, malformed, reconciling, unchecked or
other-channel progress leaves the incident open. A known ownership mismatch pauses incident
notifications and clears the idle timer.
Incident state and one-hour per-event cooldowns are local to the running process.

The dashboard uses same-origin JSON POSTs under `/api/notifications/discord/`. `save` accepts a
single `url` and acknowledges the encrypted write. `remove` and `test` accept an empty object.
`test` returns HTTP 202 after queueing. `server.discord` in state and events contains the
`configured` flag and a fixed `delivery` value. Delivery status is local to the current process.

### Experimental TV authentication, claim recovery, and event updates

The server derives `SessionCapabilities` from the stored protocol identity: browser context,
the fixed TV client, or the compatible legacy device client. Public `account.capabilities` contains
only `method`, `discovery`, `openRewardCampaigns`, `currentSession`, `accountInventory`,
`automaticClaims`, and `renewal`; it is null during unauthenticated attempts. Support is independent
of operation health. `rewardCampaignsStatus` is `not_checked`, `unsupported`, `available`, or
`unavailable`; the older availability boolean remains compatible. TV supports current-session
polling, automatic timed-drop claims and a display-only public reward listing.

TV Inventory alone uses persisted hash
`d86775d0ef16a63a33ad52e80eaff963b2d5b72fada7c991504a57496e1d8e4b`, with
`fetchRewardCampaigns=false`. Browser/legacy Inventory retains its existing `8337eb...` definition.
CurrentDrop retains `4d06b7...`, `channelID`, and `channelLogin=""`. These wire contracts and the TV
projection fixtures were checked against ohne-b/twitch-drops-miner revision
`c9c2c3a550625354ba162cb71ce31725ef537bae`. That PolyForm Noncommercial reference supplied protocol
evidence only; the Kotlin implementation is independent and this repository's MIT license is unchanged.

CurrentDrop requires a shaped data/currentUser/session envelope without GraphQL errors. Explicit
null, or exactly the empty-ID, null-channel, null-game, numeric-zero current/required-minute sentinel,
means successful absence. Missing fields, arbitrary objects, wrong types and malformed records fail.
Real records require a nonblank string drop ID (at most 2,048 characters, no controls), a positive
channel ID fitting `Long`, and nonnegative minutes fitting `Int`. Unsigned decimal integer JSON
numbers and digit-only numeric strings are supported for real records, following the reference's
number/string contract; signs, whitespace, fractions, overflow and boolean coercions are rejected.
Sentinel zeros must be JSON numeric `0`, not strings. Extra unrelated fields are permitted.

Public `progressStatus` is `not_checked`, `confirmed`, `no_active_drop`, `other_channel`,
`reconciling`, `unavailable`, `malformed`, or `awaiting_claim_evidence`, with a sanitized
`progressStatusDetail`. Absence and another channel never change minutes, freshness, claims,
prerequisites, or confirmed-stall counters. Historical values keep their provenance; the dashboard
labels the last confirmation and suppresses its ETA while current earning is unconfirmed.
Unknown same-channel IDs coalesce inventory reconciliation with the existing five-minute cooldown.
Channel-control requests invalidate in-flight progress, and broadcast changes reset supervision;
session/mining generations still reject Stop/reset/replacement/renewal completions.

A separate absence probe requires at least three successful unconfirmed observations over five
minutes before reporting **Earning not confirmed** and rechecking inventory/channels. It uses the
existing 15-minute channel skip, survives inventory refreshes on the same broadcast, and resets on
confirmed progress or channel/broadcast changes. Failures never count as successful absence or a
confirmed stall. Progress failures retain watching and retry at the existing watch cadence: local
status appears immediately, the third consecutive failure also raises the global error, and one
activity entry each records failure/recovery. Authoritative validation 401 retains its existing
session-expiry/TV-renewal path; catalog and progress schema errors cannot trigger it.

If Inventory lags a confirmed completion, TV retains that historical minute count with
`progressKnown=false`, uses only fresh claim evidence/identifiers, and waits for claim eligibility
instead of repeatedly watching the completed drop. One immediate reconciliation is followed by
the existing approximately minute-spaced inventory checks. No watch-event 204 or public metadata
can create completion. Ambiguous drop IDs across account campaigns reject all affected records.
TV login keeps its method through failure and expiry. Upon token issuance, account state becomes
`verifying`, `actionRequired` becomes false, and the activation URL, code and code expiry clear.
OAuth identity is checked once on successful admission. The same token can retry transient network,
HTTP 408, 429 and 5xx verification failures within two minutes, bounded by its own expiry.
An invalid identity or unusable account inventory ends that attempt. Cancellation and the
authentication generation guard the encrypted save. Device polling uses a five-second default when
the interval is omitted and increases the interval by five seconds on each OAuth slow-down response.
A TV code request stops on a malformed response and makes at most four attempts on temporary failures.
TV renewal retry/reconnect status also remains in the account's status text across progress refreshes,
so a later successful progress check cannot hide a renewal action that is still required.

The optional `POST /api/auth/tv/start` command accepts only `{}` with the normal Host/Origin and
body restrictions. It creates a fresh device identity using the Android TV OAuth client, never
converts an Android mobile or browser token. Browser login remains the default. Acceptance requires
matching OAuth client/account identity and a usable Twitch account Inventory response. The TV
client never calls gated Campaigns or CampaignDetails operations, including admission, renewal,
manual refresh, mining and claim recovery. Browser admission and discovery are unchanged.
Public catalog availability is not an authentication requirement; OAuth success alone is insufficient.
Inventory usability is separate from completeness: a correctly shaped empty campaign list or at
least one safely parsed campaign permits acceptance/renewal. A bad neighboring campaign or historical
award produces incomplete-data diagnostics rather than rejecting the entire login. A nonempty list
with no usable campaigns, missing/wrong collection types, or GraphQL errors still rejects replacement.

The TV inventory adapter normalizes its own query projection before metadata validation: omitted
status uses validated dates, `game.name` can supply the display name, and an omitted/null restriction
flag uses the returned channel list (nonempty means restricted; empty/null means unrestricted).
It never invents a missing channel list when the flag is absent. Channels accept `login` or `name`;
missing reward distribution type is `UNKNOWN`. Missing/null linkage stays unknown. Claimed drops
may omit watched minutes, but unclaimed drops must supply a nonnegative integer. Missing dependency
lists and malformed restrictions still reject the campaign. Public catalog records retain their
stricter explicit status/restriction/type requirements; public account fields remain discarded.
Diagnostics contain only fixed rejection categories and counts, never IDs or upstream values.

After reading Twitch account Inventory, TV discovery reads two anonymous routes on `drops.sunkwi.com`
concurrently. `/api/twitch/drops` supplies timed campaigns in `games[].rewards[]`.
`/api/twitch/rewards` supplies up to 500 view-only promotions in `campaigns[]`. Each route has its
own in-memory cache, mutex, five-minute request floor, 30-second deadline and 8 MiB decoded-body cap.
The server honors longer delta-second `RateLimit-Reset` and `Retry-After` values up to seven days.
A valid `refreshedAt` can be up to 30 minutes old or five minutes in the future. Conditional reads
use a complete, fresh response's ETag. A 304 preserves its original scan time. Once stale, the next
eligible request asks for a full body. A fresh empty listing clears its cache.

Timed limits are 2,000 groups/campaigns, 256 drops/dependencies per campaign/drop, 64 benefits per
drop and 2,000 allowed participants per campaign. Each channel search checks at most 100 participants.
On larger lists, recent public `liveChannels` hints can put matching participants first. They expire
after ten minutes and must match both ID and login against the campaign's participant list. Twitch
still checks the channel. The merged runtime retains at most 4,000 campaigns.
Required IDs, dates, types, benefits, prerequisites and enabled
channel restrictions are validated; unsupported/ambiguous records make coverage incomplete.
Public `self` fields are discarded. Subscription-only rewards are not watchable. No feed URL or
refresh interval can redirect requests or configure the runtime scheduler.

Twitch inventory wins overlapping campaign/drop state; catalog-only drops remain unknown. All
benefits must have Twitch award timestamps inside the reward window to infer a confirmed claim.
Duplicate or malformed account campaign IDs cannot be replaced with public assumptions; retained
versions are disabled for that incomplete account response. Unknown linkage permits a supervised
watch attempt in the existing priority/fallback selector, without changing the `linked` flag.
Reward filters, prerequisite claims, campaign/drop windows, ACL checks, channel failover and
confirmed-progress supervision still apply. TV claims require Twitch inventory evidence and a
Twitch-issued claim identifier; CurrentDrop completion without that evidence triggers an inventory
refresh, with minute polling while claim evidence is pending. Pending claim history reconciles only
from Twitch evidence. An already pending reward does not interrupt progress on its independent
siblings. Only a new completion missing evidence prompts immediate reconciliation. Each claim
candidate passes the same preparation checks before selection and before submission. The TV
rewards panel reads only public listing metadata and links to Twitch.
Promotion feed failures affect the panel's availability independently of timed campaign completeness.

Catalog failure/partial results retain bounded, unexpired metadata and fresh account inventory.
Missing account progress can retain the last confirmed number but is marked unknown, and stale
claim eligibility/identifiers are cleared. Whole inventory failures retain the prior snapshot and
suspend that mining pass. The cache is not persisted; after restart discovery outside account
inventory requires a usable feed. Third-party coverage is not a guarantee of Twitch eligibility.

The explicit state contract adds `inventorySource` (`twitch` or `twitch_public_catalog`),
`inventoryComplete`, sanitized `inventoryStatus`, `catalogUpdatedAt` and `rewardCatalogUpdatedAt`. Completeness describes
source parsing/freshness, not guaranteed worldwide catalog coverage. Campaigns add `publicCatalog`
and `accountStateUsable`. TV campaigns also carry `discoverySource`, one of `account_inventory`,
`public_catalog` and `retained`. Other methods return null. `linkStatusKnown=false` denotes
unknown linkage. Drops use `progressKnown` to distinguish a current account reading from an
unknown or historical value.
The dashboard labels these states and incomplete discovery separately from transient mining errors.

TV access/refresh tokens, client identity, and optional expiry live inside the existing AES-GCM session
envelope. Token replies with omitted, null, or zero `expires_in` retain an unspecified deadline;
positive lifetimes use 64-bit seconds bounded to a representable millisecond delay, without a
one-year cutoff. An unspecified deadline does not prove permanent validity: normal identity/Drops
validation still applies, and an authoritative validation 401 triggers refresh recovery. Such
sessions do not schedule immediate recurring refreshes merely because a deadline is absent.
Malformed successful device exchanges terminate the attempt with a new-code instruction rather
than polling a possibly consumed code again. Fixed rejection messages survive credential redaction;
raw upstream errors remain private.
Renewal starts five minutes before a finite expiry, validates the same account and usable Twitch
inventory, and atomically saves both tokens through the serialized runtime. Generation checks reject
late reset/replacement/shutdown results. Stop preserves authentication renewal but does not resume
mining. Scheduled renewal and a validation 401 share one rotation per session generation. A 401 wakes
that operation and pauses use of the expired access token, including manual refreshes. The dashboard
shows `renewing` until verification and storage succeed or reconnection is needed. A session with
no advertised expiry waits for that signal. A connection failure before writing the refresh grant
or an explicit HTTP 429 schedules another attempt. Backoff starts at five seconds and doubles to
five minutes. A longer numeric `Retry-After` is honored up to seven days, with a 15-second default
for throttling. The [device grant](https://dev.twitch.tv/docs/authentication/getting-tokens-oauth/#device-code-grant-flow)
uses a single-use refresh token. The AES-GCM `session.enc` envelope retains the accepted fields and adds an atomic
`tvExchangePending` marker **before** sending. A proven deferral saves `tvRetryAt`. The returned
`tvCandidate` pair is checkpointed before validation, inherits the original account/client/device,
and cannot be used for mining. Restore resumes verification without another exchange. A marker
without a candidate requires reconnecting even if a crash occurred before the send. This closes
the replay window at the cost of conservative recovery. Validated atomic replacement clears pending
state and records `renewedAt`. The accepted encrypted `tokenExpiresAt` uses the earlier credible
exchange or validation expiry. Validation, health and the renewal scheduler share that bound
through restart. A pending exchange without a durable candidate reports `restartCapable=false`.
Reset deletes the saved session. A new rotation waits at least 30 seconds after a
successful renewal to guard against a tight loop with very short advertised lifetimes. An
expired TV access token preserves its encrypted refresh credential for renewal.

`ClaimHistoryStore` writes account-scoped `claims-<numeric-user-id>.json` files using owner-only atomic
replacement. Each file holds at most 2,000 pending/confirmed records and has a 4 MiB read/write limit.
Only old confirmed records may be evicted; pending records are never silently evicted. Unreadable or
corrupt history stays in place and prevents further automatic claims until recovered. Intent is
durable before an upstream claim. Success/already-claimed responses confirm it; ambiguous network,
authentication, and unknown responses keep it pending. Explicit terminal rejection releases intent
while preserving the existing in-process terminal suppression. Restart reconciliation uses only
freshly returned inventory, never absence from a partial inventory or a local watch estimate.
Claimed evidence confirms intent. An explicit unclaimed, claimable drop with a claim identifier can
release pending intent after the existing five-minute cooldown. This is not exactly-once delivery.
Importing benefit evidence requires every benefit and a matching award window. Dates shown in
history are local first-confirmation times, not asserted Twitch award times. Sign-out retains history
on disk, while another account cannot read it through the API.

The Twitch claim mutation uses a one-shot request body to prevent
[OkHttp follow-up requests](https://github.com/square/okhttp/blob/parent-4.12.0/okhttp/src/main/kotlin/okhttp3/internal/http/RetryAndFollowUpInterceptor.kt). A transport follow-up cannot bypass pending
intent. History failure preserves the file and sets `snapshot.claimIssue`. Reconciliation is retried
on inventory loads, with a one-minute refresh target during active mining while paused. Independent
watching remains available. Each committed history write updates `snapshot.claimRevision`. The open
history view tracks requested and successfully loaded account, revision and issue separately.
A failed read retries after 2, 10 and 30 seconds while connected and visible, or on reconnect.
A new request supersedes older responses. A successful unchanged revision needs no new GET.

`GET /api/claims` returns only `{userId,records:[{campaignId,dropId,campaign,reward,game,state,recordedAt}]}`
for the authenticated snapshot account. Loading failures return a stable 503 `error`. No claim
instance IDs, access/refresh tokens, or filesystem paths are returned.

`TwitchEvents` subscribes server-side to `user-drop-events.<account>`, and current-channel
`video-playback-by-id` / `broadcast-settings-update` topics at the fixed TLS PubSub endpoint.
Progress, claim availability, offline, stream-up and broadcast changes are **invalidation hints**:
the authoritative runtime reloads inventory and reselects/rechecks channels. Notifications never
set claimed/progress state themselves. A conflated queue, 128-message duplicate window, ten-second
refresh coalescing, subscription acknowledgement timeout, PING/PONG checks, and capped reconnect
backoff bound work. Session/mining generations reject stale hints; subscriptions are children of
the mining job and cancel on Stop, reset, replacement, or shutdown. Polling remains active whether
subscriptions succeed or fail. Private protocol compatibility needs live verification.

### Reward eligibility contract

Settings add `allowedRewardTypes` (at most 100 strings of 80 characters) and `excludedRewardNames`
(at most 100 literal substrings of 200 characters). Both accept empty arrays; an empty type set
allows all types. Names are trimmed and deduplicated case-insensitively, types normalized uppercase.
Types use the existing Twitch `benefit.distributionType`, falling back to `benefit.type`/edge type
or `UNKNOWN`; the UI lists values observed in inventory plus saved choices, without guessing types
from names. Any matching benefit selects a drop. Required prerequisites remain eligible even when
their type is not selected. Explicit name exclusions apply to drop and benefit names and block
dependent branches. Open Reward Campaigns remain display-only.

An explicit boolean `self.isAccountConnected=false` defers a completed game reward before claim
intent, retry tracking, or a Twitch mutation. The drop remains visible with `awaitingAccountLink=true`
and `canClaim=false`. Its dependents stay locked until the prerequisite is claimed. A nonempty drop
whose benefits are all `BADGE` or `EMOTE` can still be claimed. Missing benefits or mixed game
rewards require linking when the account is known to be unlinked. A link URL alone supplies no claim
restriction. Later inventory can report a confirmed link and release the deferral. An intervening
inventory with missing link evidence retains the earlier restriction across same-account renewals.
`ACCOUNT_NOT_CONNECTED` waits for a confirmed claim or a fresh linked opportunity for that drop.
TV requires the link, claim evidence and a valid instance ID in the same reading. Terminal ineligibility
remains suppressed. Changing accounts or resetting clears in-memory link and attempt evidence.
Required account collections must be arrays. Malformed or omitted records can retain bounded
display-only data flagged `stale` on the campaign or drop. Stale rows cannot authorize prerequisites,
claim reconciliation, generated IDs or selection. Valid empty collections remain authoritative.
Before joins, inventory, campaign list and detail paths are mapped to campaign and reward IDs.
Conflicting copies, malformed required status or identity data, failed fields and their dependents
are withheld from decisions. Independent rewards can still proceed. Errors with no usable scope
withhold the affected collection. Only fresh data reaches history reconciliation.

The dependency evaluator detects missing IDs, duplicate IDs, cycles/excessive depth, impossible
windows, expired unearned prerequisites, and non-watch rewards. Shared prerequisites remain useful
to any viable selected branch. Claimed prerequisites stay satisfied regardless of filters/old dates;
unknown dependencies never count as claimed. Unclaimed predecessors must be authoritatively claimed
before successors unlock. Graph and filter results are recomputed on settings changes without
discarding original metadata or game priorities. Campaign drops expose `blockedReason`,
`eligibleByFilter`, and `preconditionDropIds`; the dashboard escapes the compact reason. These checks
use the earliest possible finish along prerequisite paths to reject chains that cannot fit their
remaining watch time. This optimistic lower bound does not guarantee completion when branches
compete for watch time, streams go offline, or progress/claims are delayed.

The Compose volume at `/data` is the only mutable application filesystem:

- settings are normalized before an atomic JSON replacement, including the `miningRequested` runtime
  intent that is outside the public settings-update schema;
- saved game priorities and campaign exclusions are deduplicated, length-checked, and capped at 500
  entries each before persistence;
- the Twitch session is encrypted using AES-256-GCM;
- a random local key is created on first start unless an external key is supplied;
- logs are capped so unattended runs cannot grow the volume without bound.

Settings, session material, keys, and logs use owner-only permissions where POSIX supports them.
Readers enforce file-size limits and distinguish absent, loaded, corrupt, key-mismatched, and
unreadable states. Corrupt settings and locally keyed sessions are quarantined; an externally keyed
session is preserved on key mismatch. Startup exposes only bounded, redacted diagnostics. Log loading
reads a bounded tail, then rewrites within line, per-entry, and physical-size limits. New records use
single-line append writes until a line or physical-size bound requires an atomic compacting rewrite.

The image runs as a non-root user with all Linux capabilities dropped and a read-only root
filesystem. `/tmp` is a small in-memory filesystem. The default container JVM uses Serial GC with a
16–256 MiB heap and explicit metaspace, code-cache, and direct-memory ceilings; Compose exposes a
single full-string override through `TWITCH_DROPS_JAVA_OPTS` for exceptional inventories.

OAuth, GraphQL, HTML configuration, and error bodies have endpoint-specific response limits. Campaign
mapping produces bounded diagnostics instead of silently dropping malformed records. A nonempty
inventory with no safe campaign is a schema failure that preserves the last known-good inventory;
identified safe partial results merge without pruning omitted campaigns, missing drops within a
partially returned campaign, or saved priorities. Empty
GraphQL error arrays are accepted, while partial data with errors is retained with diagnostics.

OAuth Authorization is restricted to fixed Twitch OAuth and GraphQL destinations plus narrow Twitch
watch-configuration and collector allowlists. Channel HTML, hashed static configuration, and Spade
watch events use the authenticated Twitch session headers required to attribute progress. Derived
configuration is limited to `assets.twitch.tv` or `static.twitchcdn.net`, and event delivery is limited
to `https://beacon.twitch.tv/track` or HTTPS `spade.twitch.tv`. Same-origin loopback endpoint
injection is constructor-only for MockWebServer tests.
HTTP redirects are disabled. Captured integrity/version/session headers are added only to GraphQL;
watch configuration and collectors never receive the full browser context.
HLS uses an independently constructed HTTP client with no shared interceptors, authenticators,
cookies or response cache. Media requests accept only HTTPS `ttvnw.net`/its subdomains on port 443,
without URL credentials or fragments; redirects are disabled. OAuth, integrity, client and device
headers never reach Usher/media hosts. Only scoped playback signature/value query parameters go to
Usher. Signed URLs, playlists, segments and playback responses remain memory-only and never become
public state or diagnostics. Tests can inject only the exact constructor-provided loopback origin.

## Web client

The flat dashboard palette (opaque surfaces, hairline borders, a single Twitch-purple accent, system
type) is dark by default, with a browser-local light preference available from the header. A same-origin pre-paint initializer applies a saved preference before the stylesheet renders,
avoiding a theme flash. The server checks for state changes every two seconds but serializes and sends
the full state document only when the snapshot, settings, or bounded logs change; idle connections
receive sparse keepalives. Event clients are capped, and excess tabs receive HTTP 503 and use the
polling fallback rather than creating unbounded virtual threads. The browser uses periodic state polling only when the event stream is
unavailable. State updates replace the current view only when its rendered markup changes, and the
page entrance animation is reserved for initial load and explicit navigation so updates do not
discard focus. Settings patches health-only updates in place, defers wider replacements during
range input and restores keyboard drafts, focus, selection and scroll. Canceling a slider gesture
restores the saved timing. If the server rejects a timing or rank change, the control returns to
its saved value unless the user has already changed it again. The campaign, category and claim
search fields update their results in place while typing, preserving the browser's undo history.
The header announces miner status changes and navigation moves focus to the destination heading.
Active drop and channel links are emitted only for validated HTTPS `twitch.tv`
destinations; channel links use the serialized canonical login while visible labels retain Twitch's
display name. Campaign names in the campaign list, active watch card, and Up next reuse the serialized
`campaignUrl` with the same HTTPS Twitch validation, a subtle external-link indicator, and a new tab.
Missing or rejected URLs leave the campaign name as escaped plain text.
Linked/unlinked campaign filters remain browser-local presentation state. Priorities
missing from a partial/current inventory are displayed as unavailable without being deleted. Mutable
HTML, JavaScript, and CSS use `no-cache`, preventing a stale client from crossing a state-schema upgrade.
The active watch leads Overview. Account recovery notices take precedence. An unknown progress
value shows the minute target without a bar or percentage. An estimated finish requires known,
current progress, an online channel and confirmed earning. The browser owns the disclosure for
campaign drops and the compatible-channel picker. Closing the picker never submits a channel
selection, and an in-flight search cannot reopen it. Channel selection still uses the serialized
runtime command flow.
The header carries the miner status pill and the global Start/Stop, refresh, and theme controls; the
current view is mirrored in the URL hash so refresh, back, and bookmarks restore it. Estimated finish
times and relative campaign end dates are browser-side presentation of serialized snapshot fields;
the queue uses the server selection preview, not a second scheduler. When the event stream and polling both fail, an
offline banner is shown over the last known state. The watch panel hides the live label and
finish estimate until a fresh state arrives. Initial state loading runs independently of sign-in
method discovery. A failed first load offers an immediate retry alongside automatic recovery.

The dashboard login viewer reveals the remote controls only after decoding an image for the
current interactive session. Missing frames or an interrupted status connection hide the controls
and release the image while polling continues. The countdown updates separately from the live
status announcement. Escape moves focus from the remote image to the typing field, where Tab
continues to the local controls. The Next field button sends Tab to the remote browser.

Campaign search covers game, campaign, drop and reward names in loaded timed campaigns. A match
inside a collapsed row displays the matching name. The browser filters and pages the current
account's claim history locally in groups of 50. Failed refreshes label previously loaded records.
Changing accounts or authentication state clears history filters, records and reward filter drafts.
Settings shortcuts move focus within the page without changing its hash. Reward filter edits remain
local until saved. A failed save leaves them available for correction or discard.

Campaigns summarizes saved category priorities. **Manage order** opens the full priority editor
on demand. It reuses the existing
`selectedGamePriority` settings schema and priority mutation routes, so older saved settings need no
migration. Exact names can be added without an inventory entry; matching is case-insensitive and
does not track Twitch category renames by ID. New additions to a full 500-game list return HTTP 409
before persistence, instead of silently truncating another priority. The default All Twitch categories
scope performs an explicit submitted search: 2–3 characters show at most 12 results, while 4+ characters
enable Previous/Next navigation over all matches Twitch exposes, rendering up to 50 per page. There
is no total result cutoff or automatic page crawling. Only the current result page and a cursor history
are retained in the browser. Paging failures keep the current results/navigation available for retry;
page changes reset result scroll, while priority saves and state updates preserve it. Editing the query or scope
aborts the browser request, clears results, and invalidates stale completions; a 20-second browser
timeout makes failures retryable. Loaded/saved, active, and linked scopes remain browser-local, require
two characters, and render at most eight matches. Search selection saves Twitch's canonical name
through the existing priority route; category IDs do not migrate the name-based settings format.
Campaign rendering is paged at 24 rows. View updates restore focused controls, text selection,
in-progress numeric values, and priority-list scroll; successful mutations refresh state before their
duplicate-command guard is released. Clearing the list requires a dialog confirmation.

The responsive breakpoints are:

- desktop: fixed left navigation and a wide content canvas;
- tablet: compact labeled navigation with the watch panel above session totals on narrower screens;
- mobile: compact header with the status pill and actions, an icon bottom navigation, and
  single-column cards.

## Failure behavior

- Invalid Twitch tokens delete the persisted credential only after token validation returns HTTP 401 for invalid
  credentials. A Twitch GraphQL 401/403 triggers that validation first; a still-valid session or an
  inconclusive validation result is treated as a transient HTTP failure. Watch/configuration 401/403
  results preserve the session and trigger configuration recovery.
- Network failures are retried by the shared runtime with bounded backoff/channel failover. The JVM
  raw reachability probe is advisory because proxied OkHttp traffic can succeed when direct TCP does
  not; actual API outcomes remain authoritative. A stale
  cached watch endpoint is invalidated, re-resolved, and retried once.
- Claim successes and already-claimed responses are terminal. Invalid tokens expire the session;
  network, HTTP, GraphQL, and ambiguous claim failures receive a bounded cooldown even for unlinked
  campaigns. Completed work is not watched merely to wait for that cooldown: other useful work is
  selected immediately, and the claim deadline wakes the loop automatically.
- Missing progress data is treated as unavailable evidence, not as proof that a campaign is stalled.
- Per-candidate lookup failures continue to later campaigns/channels. Background promotion failures
  leave a current healthy watch untouched, while invalid-token errors still propagate.
- Reset, replacement login, stop, and credential expiry invalidate older in-flight results before
  publishing their terminal state.
- Container restarts preserve settings and session data in the named volume.
- A failed state event stream falls back to periodic state polling in the browser.
- Health checks cover the local HTTP process, not Twitch availability; external outages should not
  make Compose restart a healthy miner process.
