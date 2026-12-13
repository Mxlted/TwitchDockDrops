# Twitch Dock Drops Operator Guide

This guide contains deployment, networking, persistence, configuration, and maintenance details for
Twitch Dock Drops. For the user-facing project overview, start with the [README](./README.md).

## Requirements

- Docker Engine with Docker Compose v2
- A Twitch account eligible for Drops campaigns
- A supported browser on the Docker host or a trusted LAN device
- For desktop-helper login only: Node.js 22.4+ and native Chrome, Edge, or Chromium on a desktop that stays
  running for renewal (Windows, macOS, or Linux; browser launch has been checked on Windows)

## Install and start

```bash
git clone https://github.com/Mxlted/TwitchDockDrops.git
cd TwitchDockDrops
cp .env.example .env
docker compose -f compose.yaml -f compose.browser.yaml up --build -d
```

On PowerShell, use:

```powershell
Copy-Item .env.example .env
docker compose -f compose.yaml -f compose.browser.yaml up --build -d
```

Docker Compose loads `.env` from the project directory automatically. The supplied example publishes
the app on port 8080 to the Docker host and trusted private LAN. This starts the primary dashboard
login/browser service. For a desktop-helper-only installation, omit both `-f` arguments.

Open one of these addresses:

- Docker host: [http://127.0.0.1:8080](http://127.0.0.1:8080)
- Trusted LAN device: `http://<docker-host-lan-ip>:8080`

The image is `dockdrops:local`, and the container and network are named `dockdrops`. The Compose
project identity and `app` service remain unchanged, so existing installations are upgraded with the
same command. The `twitch-dock-drops-data` volume keeps its name and contents. An old unused default
network may remain after upgrading; do not delete the data volume. Explicit container/network names
assume one instance per Docker host; override those names for multiple instances.

### Server copy folder

The former `deployment` branch has been removed. `main` is the supported Git checkout. For a
drag-and-drop update, use the locally prepared, Git-ignored `docker-server/` folder:

1. Back up the volume and its matching key privately. Preserve intentional server-side edits.
   Copy the folder’s **contents** into the existing server directory containing `compose.yaml`.
   Replace the supplied build files, including hidden files. Replace `src/` and `browser/` completely
   so obsolete sources do not linger.
2. Keep the server's existing `.env` and `twitch-dock-drops-data` volume. The bundle includes only
   `.env.example`; copy it to `.env` and configure it for a fresh installation only.
3. Run from that server directory:

   ```bash
   docker compose -f compose.yaml -f compose.browser.yaml config --quiet
   docker compose -f compose.yaml -f compose.browser.yaml up --build -d
   ```

4. Check `docker compose -f compose.yaml -f compose.browser.yaml ps` for a healthy app and running
   browser. Open **Settings → Session health**, check the account and the saved mining choice,
   then review inventory and pending claims. Keep the same project directory and encryption key.
   Never run two miners against one volume. Avoid downgrading or restoring an older session during TV rotation. Old software
   cannot recognize a consumed grant.

The folder contains tracked `src/` (including build-time tests), `browser/`, both Compose files,
both Gradle files, the root Dockerfile, `.dockerignore`, `.env.example`, and license notices. Docker
generates `build/` inside its builder; no local `build/`, root Node/Playwright test tooling, or Git
checkout is needed on the server. The copy folder is generated locally and is not part of a clone.
`AGENTS.md` defines its preparation and verification steps. Uploading it does not replace saved data
or require `docker compose down -v`.

### Debian Docker inside Proxmox LXC

Use a Debian container with Docker Engine and the Compose plugin installed following
[Docker's Debian instructions](https://docs.docker.com/engine/install/debian/). In the Proxmox
container's **Options → Features**, enable nesting and, for an unprivileged container, keyctl while
preserving other selected features. These are host prerequisites for nested Docker; see the
[Proxmox container feature reference](https://github.com/proxmox/pve-docs/blob/master/generated/pct.conf.5-opts.adoc).
Restart the LXC after changing its features. Keep the application's Compose security settings intact.

Run the two-file browser-login command below inside Debian. The browser's display is supplied by
Xvfb in Docker, so Debian needs no desktop environment, attached monitor, or GPU passthrough. Open
`http://<debian-lxc-ip>:8080` from your trusted LAN after applying `.env.example`; use the LXC address,
not the Proxmox management address. Allow that port through any LXC/host firewall rules you use.
Ensure the LXC has enough memory for the 1 GiB browser limit plus the JVM, Docker and Debian; allow
additional memory during image builds. Keep the host clock synchronized for Twitch proof expiry.

Verify deployment with:

```bash
docker compose -f compose.yaml -f compose.browser.yaml config --quiet
docker compose -f compose.yaml -f compose.browser.yaml up --build -d
docker compose -f compose.yaml -f compose.browser.yaml ps
curl --fail http://127.0.0.1:8080/api/health
```

The images and login browser have been exercised on Docker Desktop's Linux/amd64 engine. The actual
Proxmox LXC host, its kernel restrictions, and real-account login require verification on that host.

### Browser login

Connect Twitch offers two browser-based options. The old device-code endpoint can return HTTP 400;
changing client IDs does not restore private Drops access. Existing valid Android sessions remain
supported. The previous dashboard login and authenticated campaign loading were verified with a live
account on Linux Docker on 2026-10-04. The durable SDK renewal introduced on 2026-10-05 and
desktop-helper account acceptance still need live verification.

#### Dashboard login (no desktop download)

From your updated repository checkout, enable the optional browser service:

```bash
docker compose -f compose.yaml -f compose.browser.yaml up --build -d
```

Set `TZ` in `.env` to the timezone of your home connection; the example default is `America/New_York`.
Use both Compose files for subsequent `up`, `build`, `logs`, and `down` commands for this deployment.
The browser shares the app's network namespace, so recreate both services together after changing
ports or network settings. It adds no published port and does not mount the miner's data volume.
Restart both services together with
`docker compose -f compose.yaml -f compose.browser.yaml restart app browser`.
An app-only restart through `docker restart`, Docker Desktop, or an engine restart policy can leave
the surviving browser in the old network namespace. The dashboard may still load
campaigns while browser renewal/control is unreachable. Restart both services to restore connectivity;
retained-browser sessions then require sign-in again. This also applies after an app-container crash.

For refresh-token renewal, choose **Connect Twitch → Get a TV sign-in code → Open approval browser**.
Enter the displayed code on Twitch and approve access. Docker opens Firefox ESR first and falls back
to Chromium if Firefox cannot start. You can also approve the code on your phone. The server confirms
the account and inventory, closes the approval browser, and handles later renewal on its own. This
option uses experimental TV campaign access.

For a web session with browser-specific channel checks, use these steps.

1. Open DockDrops, select **Connect Twitch → Open dashboard login → Start sign-in**.
2. Sign in on Twitch in the displayed browser. Complete email or two-factor verification there.
   Click a field and type; mobile users can use **Mobile keyboard / paste** after selecting a field.
   The browser panel scrolls horizontally on narrow screens; Zoom and Scroll up/down are available.
3. Select **Finish sign-in** only after Twitch confirms login. The miner verifies OAuth identity and
   both private Drops queries before accepting the session. Interactive login has an eight-minute limit.
   Finish collects verified Drops proof in the signed-in browser. If a scoped SDK cookie exists, it
   tests independent issuance in a temporary browser. If the cookie is missing or that test fails,
   it retains the authenticated Docker browser for renewal instead. Allow up to two minutes for
   capture, up to two and a half minutes for optional independent issuance, plus account/Drops validation.
   Failures still use fixed messages without credentials or upstream bodies.
4. After **Connected**, return to the dashboard. The browser service handles renewal; this page and
   your computer can be closed while Docker keeps running.

The service uses a temporary profile on a 512 MiB tmpfs, 256 MiB shared memory, a 1 GiB memory limit,
and at most 256 processes. Firefox and Chromium share this service's Xvfb installation.
Optional SDK verification briefly runs a second browser with a separate temporary profile; both
remain inside the same container limits. The retained-browser mode keeps one headed Chromium
available between runtime-triggered renewals. It does not depend on a desktop helper or open dashboard.
Both Chromium processes disable GPU acceleration so their overlapping software-rendering thread
pools fit the existing process limit; no GPU device or additional permission is required.
There is no Android emulator or remote desktop port. The login viewer relays screenshots, bounded
text, pointer clicks, and navigation keys through the same-origin JVM API. It does not offer arbitrary
browser commands, downloads, drag gestures, popup-based social sign-in, passkeys, or OS dialogs. Use the desktop fallback if a
Twitch challenge requires those interactions. The full web sign-in uses Chromium. Firefox handles TV code approval.

Existing sessions with a refresh token or a saved Docker renewal cookie resume renewal after an
upgrade. Check the account card for the active mode. A session that depended on a closed browser
needs a new sign-in. Dashboard web login can save either of the following renewal modes.

- **Restart-capable Docker renewal:** the independently verified SDK cookie is encrypted with the
  session, the interactive browser closes, and disposable browsers issue replacements. Keep the data
  volume/key; restarts can attempt recovery even after the SDK cookie expires. Twitch must confirm the
  saved account before fresh browser state is created, and new proof/campaign access must pass verification.
- **Docker browser renewal:** the signed-in browser stays inside Docker, and a private encrypted
  lease lets the runtime request fresh proof from it. Your PC and dashboard can be off. Its profile
  stays temporary: reconnect after the browser service restarts or an orderly app shutdown. An
  unexpected JVM-process restart can reuse a browser only if their shared network namespace survives.
  An app-container restart does not provide that guarantee; restart both services as described above.

Both modes begin renewal up to 13 minutes 30 seconds before the usable proof deadline, subject
to a shorter window for short-lived proofs. The miner stops using proof 15 seconds before expiry.
A confirmed early integrity failure also wakes renewal. Both modes back off on temporary failures
and require matching account and Drops verification before saving. Expired SDK cookies trigger guarded
recovery with bounded retries; revoked OAuth or a Twitch
challenge can still require sign-in. A missing retained browser reports reconnect guidance and keeps
saved credentials. Neither mode guarantees indefinite login. Cancel stops interactive login without
deleting the saved credential; **Reset Twitch Session** signs out and closes the retained browser.
Stop mining keeps renewal available without restarting mining when renewal succeeds. Desktop-helper
sessions still require the helper on a running computer.

### Session and mining recovery

- **Session health** separates sign-in deadlines, validated OAuth lifetime and browser proof.
  Startup and hourly token checks continue when mining is stopped. A failed check retains the
  account during outages. **Check session** is limited to one request per minute. It can reuse a
  recent result and respects backoff. If the clock warning appears, synchronize the Docker host
  and allow 30 seconds for a retry, or use **Start** or **Refresh** after correcting the clock.
  Keep the original encrypted file and key in place. A reported account or client mismatch
  suspends account work even through an outage. Wait for a matching validation or reconnect the
  intended account. A later **Stop** stays in effect when access returns.
- A TV approval window in Docker lasts at most eight minutes. The Twitch code has its own expiry.
  If the browser closes first, use a still-valid code on another device. After approval, verification
  has up to two minutes, limited by the token lifetime. An interrupted exchange without a saved
  candidate requires a new code. Repeated restarts cannot recover a spent grant.
- A browser throttle may postpone the next renewal beyond the ordinary backoff. Leave both
  services running. The retry time comes from a bounded delay and can be up to seven days.
- **Retry restart-capable renewal** is off by default. For a retained browser it permits an
  independent attempt at renewal time after the first 30 minutes, with more than six minutes of
  proof left. It tries at most three times per retained login, at least six hours apart. If no
  suitable cookie or proof is available the retained browser remains the fallback. There is no
  way to restore a lost temporary browser profile. Reconnect after it closes.
- **Deadline-aware order** is opt-in. It uses the least spare time among eligible rewards in
  each existing priority group. Estimates assume continuous viewing and prompt prerequisite
  claims. Unknown progress stays unknown. Large participant lists rotate after an unsuccessful
  search, including when early matches are on cooldown. A last-known inventory row cannot enable
  a watch or a claim. An interrupted-mining alert clears on confirmed progress for the current
  watch. Another channel's progress leaves the incident open.
- If history fails to load, the open page retries after 2, 10 and 30 seconds and on reconnect.
  **Refresh history** also retries the local read. It never resubmits a reward claim.
- If **Claims paused** appears, preserve the matching `claims-<user-id>.json`. Correct volume
  permissions or recover the most recent intact file with the app stopped. Avoid deleting pending
  records. Active mining retries reconciliation on inventory refresh, normally within a minute
  while paused. When stopped, use **Refresh** after repairing storage.
- The server rejects an overflowing list or a settings file larger than 512 KiB before replacement.
  Shorten the saved lists and retry. A storage warning about Start or Stop means the choice holds
  in memory only. Correct the problem and issue the desired command again before restart.

If Activity says **Browser proof expired**, check the account card in Overview or Settings. A temporary
failure or an unreachable browser service keeps the saved sign-in and retries automatically.
Use `docker compose -f compose.yaml -f compose.browser.yaml ps -a` to check both services.
When browser access is restored, mining follows your last Start/Stop choice.
If the notice says the Docker login browser is no longer available, select **Reconnect Twitch** on
the account card and choose a sign-in method. Your game priorities and exclusions carry over. **Sign out & reset**
clears them. Activity records when proof expires and when browser access returns.

Container SDK issuance uses ordinary Chromium on a separate private virtual display. The image already
includes Xvfb and X authentication; no host display, new port or additional container permission is
needed. The interactive login browser and retained-browser fallback remain available. Keep both
services built from the same source bundle because their private renewal request includes the account ID.

If startup fails, check `docker compose -f compose.yaml -f compose.browser.yaml logs browser` and
confirm the browser service is running. Health remains a check of the JVM's local readiness, independent
of this optional service and Twitch. If Twitch itself rejects the container browser as unsupported,
use the desktop helper; changing client IDs or disabling container protections does not repair that.

#### Desktop helper (fallback)

1. Select **Connect Twitch → Use desktop helper**. Download `login-helper.mjs` from your dashboard to your desktop.
2. In that directory run `node login-helper.mjs`. Enter the dashboard origin (for example
   `http://192.168.1.20:8080`) and the displayed pairing code. Claim the pairing code within ten minutes.
   After pairing you have up to 15 minutes for interactive sign-in. Close the temporary browser as
   instructed. The helper reserves extra time for capture and the server separately bounds verification.
3. Sign in directly on Twitch in the new browser, including any Twitch verification. Close all windows
   of that temporary browser when finished; your everyday profile is not used.
4. The helper reopens a regular browser briefly, captures a fresh authenticated Drops request, and
   sends its context directly to this server. The JVM validates the account and both Drops queries
   before saving the encrypted session and loading campaigns.
5. Leave the helper running. It periodically reopens its temporary profile to renew integrity proof.
   Download a fresh copy when updating. It retries interrupted renewals while its pairing is valid and
   checks whether the server already saved a submission if its reply was lost.
   Closing the dashboard is fine; closing the helper or sleeping its computer interrupts renewal.

No password or access token is pasted into the dashboard. The helper needs no npm packages. To use a
specific browser, run `node login-helper.mjs "http://127.0.0.1:8080" "/path/to/browser"`. Run
`node login-helper.mjs --check-browser` to check isolated browser launch and local control without a
Twitch login. The helper deletes its temporary profile on normal exit; abrupt termination can leave
a `dockdrops-login-*` folder in the operating system's temporary directory.

Keep the paired helper open. It retries a temporary outage and checks the dashboard for a saved
submission before collecting again. If the helper has exited or its pairing ended, select
**Reconnect Twitch** and run the helper again. New pairing, session reset, and server restart revoke the previous helper
connection. The persisted session can be restored only within the captured proof's lifetime until
renewal resumes. In this lightweight deployment, renewal requires the desktop helper.
The upstream Python helper uses a different protocol and cannot connect here. Firefox is not supported
by this helper. Native browser login and network access from the miner must both be accepted by Twitch;
different VPN/proxy routes can cause server-side verification to fail.

The previous HTTP 400 device-login error is avoided by using browser login. Switching client IDs
cannot repair that old endpoint. Working saved Android sessions remain supported. Keep the session
and its key; do not reset or delete the volume for temporary 403/integrity errors. Replacement keeps
the previous credential until successful atomic save. A canceled or failed dashboard web sign-in
returns to the saved account. On the account card, a retry time means automatic recovery is scheduled.
Use **Reconnect Twitch** if the retained browser or helper pairing has ended. **Reset Twitch Session**
clears the saved login and selections. Desktop-helper account acceptance, unattended
renewal, earning, and claims remain unverified; see [Project Status](./PROJECT_STATUS.md).

The helper now skips unrelated GraphQL bodies and Chromium's discarded response-body error (`-32000`)
while still requiring complete matching proof and campaign evidence. Other failures report the CDP
command name and numeric code without raw browser diagnostics. This addresses a likely cause of the
old generic **Browser command failed** message; that old message cannot identify the precise command.
Download the updated helper after rebuilding. If it still fails, run `--check-browser` and try an
explicit Edge/Chrome executable. Users with a trusted repository checkout can run
`node src/main/resources/web/login-helper.mjs` directly without a separate download.

The dashboard observes integrity issuance before sign-in and completes campaign capture in the login
browser. When possible it carries the scoped SDK seed into independent server issuance, following
upstream's `server_seed.py` and `server_renewal.py` at `1182d0172458`; otherwise it retains the working
Docker browser for server-owned capture. Simply opening an empty headless browser or
refreshing `/integrity` over plain HTTP does not establish accepted Drops access. The desktop helper
continues to use regular browser captures and must stay running. Every accepted context still passes
the server's account, Inventory, and Campaigns checks. Upstream documents the distinction in its
[authentication investigation](https://github.com/rangermix/TwitchDropsMiner/issues/118).

## Discord notifications

In the destination Discord channel, open **Edit Channel → Integrations → Webhooks**, create a
webhook, and copy its URL. In DockDrops, open **Settings → Discord notifications → Add webhook**,
paste the URL and select **Save webhook**. **Send test message** sends one message to the saved
channel. The status in Settings reports whether Discord accepted it.

Confirmed claims include the game, campaign and reward names. A pending claim later confirmed by
inventory also sends an alert. Importing previously claimed rewards into history is silent.
Delivery runs independently of mining. A failed delivery is visible in Settings. Discord rate
limits pause the queue for the indicated cooldown. Only an explicit 429 gets up to two more
attempts. Timeouts or other ambiguous responses can mean a message was delivered, so they are
never resent. The queue holds 32 waiting messages in memory. A full queue, a restart or a long
outage can lose alerts. Claim history remains available independently.

Turn on **Operational alerts** to receive an alert when sign-in needs attention or requested
mining has gone 30 minutes without an active watch, followed by recovery. A quiet campaign
period can trigger the latter. The miner checks every 15 seconds, suppresses repeats within the
same incident and limits each alert type to once per hour per process. Stop ends watch monitoring.
Short outages and ordinary renewal attempts stay quiet. The setting defaults to off.

**Replace webhook** changes the destination. **Remove webhook** stops notifications on this host.
The destination applies to accounts used on this host until you remove it. Back up the volume and
its encryption key together. If the saved webhook cannot be read, restore the key or explicitly
remove the saved webhook before adding another. [Discord webhook documentation](https://docs.discord.com/developers/resources/webhook)

## Everyday commands

```bash
# Start or rebuild in the background
docker compose -f compose.yaml -f compose.browser.yaml up --build -d

# Show container and health status
docker compose -f compose.yaml -f compose.browser.yaml ps

# Follow application logs
docker compose -f compose.yaml -f compose.browser.yaml logs -f app

# Stop without deleting the saved Twitch session
docker compose -f compose.yaml -f compose.browser.yaml down

# Validate the resolved Compose configuration
docker compose -f compose.yaml -f compose.browser.yaml config --quiet
```

`docker compose down -v` also deletes the persistent volume. That removes the encrypted session,
settings, priorities, exclusions, and activity log, and signs the app out irreversibly unless the
volume was backed up.

For restarts and maintenance, the last explicit **Start** or **Stop** choice is stored as
`miningRequested` in `settings.json`. It is honored after container restarts and after a Twitch
re-login, while process shutdown itself does not count as pressing **Stop**.
If that settings write fails, the current Start or Stop still takes effect and a warning is logged,
but the choice cannot survive the next restart.

## Network access

### Trusted LAN setup

Copying `.env.example` to `.env` sets:

```dotenv
TWITCH_DROPS_BIND=0.0.0.0
TWITCH_DROPS_ALLOW_LAN=true
TWITCH_DROPS_PORT=8080
```

This publishes the port on every host IPv4 interface. The server accepts literal RFC 1918,
link-local, and IPv6 unique-local destination addresses. Mutation requests remain same-origin: the
browser Origin must match the requested server IP and port.

LAN mode does not authenticate clients. Every device that can reach the port can control the miner
and its saved Twitch session. Use it only on a trusted private network, keep host firewall rules in
place, and never configure router port forwarding for the service.

If another device cannot connect, confirm that it is on the same network, use the Docker host's LAN
IP rather than `127.0.0.1`, and allow inbound TCP port 8080 on the host's private-network firewall
profile.

### Loopback-only setup

For access only from the Docker host, either run Compose without `.env` or change these values:

```dotenv
TWITCH_DROPS_BIND=127.0.0.1
TWITCH_DROPS_ALLOW_LAN=false
```

The Compose defaults are loopback-only when those variables are absent.

### Reverse proxy setup

Do not expose the service directly to the internet. Use an authenticated HTTPS reverse proxy and
firewall rules, then configure the exact external name and origin:

```dotenv
TWITCH_DROPS_BIND=127.0.0.1
TWITCH_DROPS_ALLOW_LAN=false
TWITCH_DROPS_TRUSTED_HOSTS=127.0.0.1,localhost,[::1],drops.example.com
TWITCH_DROPS_TRUSTED_ORIGINS=https://drops.example.com
```

Keep `127.0.0.1` in the trusted Host list for the container health check. The application ignores
`Forwarded`, `X-Forwarded-Host`, and related headers. See [SECURITY.md](./SECURITY.md) for the complete
deployment boundary.

## Environment reference

| Variable | Purpose |
| --- | --- |
| `TWITCH_DROPS_DASHBOARD_LOGIN` | Enables the optional browser bridge. Defaults to `false`; the browser Compose override sets `true`. Requires the companion on loopback port 8091. |
| `TZ` | Browser-service timezone; set it to match your home connection. Defaults to `America/New_York` in the override. |
| `TWITCH_DROPS_BIND` | Host interface used by Compose port publication. Defaults to `127.0.0.1`. |
| `TWITCH_DROPS_PORT` | Host port in Compose and listener port for direct JVM execution. Defaults to `8080`. |
| `TWITCH_DROPS_LISTEN_HOST` | Direct JVM listener. Defaults to `127.0.0.1`; Compose sets `0.0.0.0` inside the container. |
| `TWITCH_DROPS_ALLOW_LAN` | Accepts literal private/link-local Host addresses and matching HTTP origins. Defaults to `false`. |
| `TWITCH_DROPS_TRUSTED_HOSTS` | Comma-separated accepted Host names or authorities. Bare names accept any port; entries with a port are exact. |
| `TWITCH_DROPS_TRUSTED_ORIGINS` | Comma-separated accepted `http://` or `https://` browser origins. The explicit `:*` form accepts any port. |
| `TWITCH_DROPS_SESSION_KEY` | Optional base64-encoded 32-byte AES key supplied through a secret manager. |
| `TWITCH_DROPS_JAVA_OPTS` | Complete override for the Compose JVM profile. |

A nonnumeric, nonblank `TWITCH_DROPS_PORT` is a startup error. Do not store a real
`TWITCH_DROPS_SESSION_KEY` in a committed `.env` file.

## Persistent data

The `twitch-dock-drops-data` named volume is mounted at `/data` and stores:

- encrypted Twitch session material and its local encryption key;
- the optional encrypted Discord destination in `discord-webhook.enc`;
- normalized runtime settings, game priorities, and campaign exclusions;
- reward-type/name filters and account-scoped `claims-<user-id>.json` history/pending-claim files;
- the bounded local activity log.

Settings and sessions use atomic replacement and owner-only permissions where POSIX permissions are
available. Corrupt settings and locally encrypted sessions are quarantined rather than silently
overwritten. A session encrypted under a different configured key is preserved so the correct key can
be restored.

By default, the random encryption key is stored beside the encrypted session in the private Docker
volume. For stronger separation, provide `TWITCH_DROPS_SESSION_KEY` through a secret manager. The key
must decode to exactly 32 bytes.

Verbose local logs add bounded diagnostics for campaign/channel selection, watch heartbeats,
progress observations, and claim retries. Logs can contain Twitch user IDs, campaign names, and
channel names, but must never contain access tokens, device-code secrets, encryption keys, or raw
session data.

## Runtime behavior

On startup, a saved Twitch session resumes mining when `miningRequested` is enabled; otherwise it
triggers an inventory refresh in the background. Neither path delays the local health endpoint or web
UI.

The account card on Overview and Settings identifies the connected Twitch account by username and
numeric ID. New logins retain the username in the encrypted session. Older sessions initially show
their ID and load the username during mining validation or after an inventory refresh. If Twitch
cannot return it, the ID remains visible; reconnecting is not required solely to show the card.

The default Auto Mode order exhausts linked work before unlinked work:

1. Linked campaigns with claimed-drop progress
2. Linked campaigns with viewing progress
3. Linked campaigns with no progress
4. Unlinked campaigns with claimed-drop progress
5. Unlinked campaigns with viewing progress
6. Unlinked campaigns with no progress

The order is configurable. Saved custom orders and priorities survive partial Twitch inventory
responses. While a lower-ranked prioritized game is active, the miner periodically checks earlier
games and promotes when a compatible channel becomes available.

Use **Campaigns → Game & category priorities** to save games before they have an active campaign.
Select **All Twitch categories**, enter 2–100 characters, and press Enter or **Search Twitch**.
Two- or three-character searches load at most 12 matching categories. Four or more characters let you
browse all matches available from Twitch using **Previous/Next**, with up to 50 per page, including
games with no campaign. There is no app-imposed total result cutoff for these longer searches.
Select **+ Add** to save the exact returned name. No Twitch login or additional API credentials are
needed for this public lookup. Searches run only when submitted, not as you type. Additional pages
load only when requested; the app does not crawl the full catalog or poll for changes. The server
caches up to 32 query/page combinations for five minutes and permits two concurrent lookups, each
limited to 15 seconds. Repeated searches and navigation reuse those cached pages until they expire
or are evicted; restarting the app clears the search cache. Refine the name to reduce broad results.
Loaded/saved, active, and linked scopes still search locally (at most eight displayed matches) and
allow manual exact-name entry if Twitch search is unavailable.
Positions are one-based; arrows or a position number reorder the same persistent list. Missing games
remain saved and do not prevent later eligible priorities from running. New campaigns match the saved
name case-insensitively. Twitch category renames require updating the saved name manually.
The list allows up to 500 games. Adding to a full list returns an error without removing any saved
game. Reset settings and reset session both clear this list, as before.

Known campaign/drop start times also wake promotion checks while another game is being watched.
Campaigns newly published by Twitch are discovered at the configured inventory refresh or by manual
refresh. **Up next** shows the next watchable reward in each queued campaign, its artwork when
available, and its confirmed minutes and target. Missing minutes appear as **Progress unknown**.
The miner checks channel availability when it selects the campaign.

Under **Settings**, enable **Prefer channels I follow** to favor followed streams offering the
same eligible rewards. Streamer-specific rewards keep their place. The miner can discover
eligible follows outside the top directory results.
The preference starts off and takes effect on the next channel search. A manually selected stream
survives an inventory refresh when the same campaign wins and the channel is still in the eligible
results. Viewer-count changes alone do not move a healthy automatic watch to a different streamer.
Higher-priority campaigns, a channel falling out of the eligible results, and failover can still
change the watch. Manual choices last only for the current mining run.

In **Campaigns**, **Waiting for account link** means Twitch reported the game account as unlinked.
Use the campaign's **Link account** button when available, then refresh inventory. A running miner
can claim the completed drop once Twitch reports the link. Drops made up entirely of Twitch badges
or emotes can be claimed while unlinked.

**Open Reward Campaigns** shows **Times earned** for grants reported by Twitch. Open **Details**
to see separate counts for campaigns with several reward groups. **Unavailable** means Twitch
did not supply a usable count. Earning and redeeming these promotions stays on Twitch.

The unattended scheduler wakes for campaign/drop starts and ends, settings changes, channel controls,
inventory deadlines, heartbeat deadlines, and claim retries. A sustained confirmed progress stall
renews watch configuration and then tries another channel or campaign. Progress endpoint failures are
not treated as proof of a stall.

Browser sessions exclude channels with Twitch-confirmed permanent or temporary account bans from
automatic discovery, campaign allowlists, manual selection and watching. Known restrictions survive
same-account rediscovery; a verified temporary expiry or explicit Twitch unban restores eligibility.
Failed checks retain known restrictions. Checks are cached for three minutes and never run on every
stream poll. This state is temporary and checked again after process restart. Experimental TV and
legacy device login skip new browser ban queries but honor any restrictions already confirmed for the
same account.

The miner polls stream playlists about every ten seconds and sends HEAD requests for newly listed
segments. It reads metadata and response headers without downloading or playing stream video/audio.
Authenticated `minute-watched` events remain auxiliary, at most once per 59 seconds. **Settings →
Progress check** controls how often the miner checks Twitch-reported progress (default 59 seconds).
Refreshing inventory keeps the current broadcast's playlist schedule and three-minute live check.
If Twitch delays a TV claim identifier, the miner checks again after a minute while other eligible
rewards can keep earning. Check the actual minute count in Twitch inventory to confirm credit.
This path incorporates the upstream v2.2.1 stalled-progress repair.
If a deployment still uses the older telemetry-only version, rebuild the app from this checkout
using the existing browser-enabled Compose command above, preserving its data volume. Reconnect
only when session/proof status requires it; reconnecting alone does not install the transport fix.
For implementation details, see [ARCHITECTURE.md](./ARCHITECTURE.md).

## Runtime footprint

The container uses a small-service JVM profile with Serial GC, a 16 MiB initial heap, a 256 MiB
maximum heap, and bounded metaspace, code cache, and direct memory. An override through
`TWITCH_DROPS_JAVA_OPTS` replaces the complete option string.

## Build and verification

### Browser and accessibility tests

After building the JVM distribution, run the development-only Playwright suite (Node.js 22+):

```bash
gradle test installDist
npm ci
npx playwright install chromium
npm run test:browser
```

Set `JAVA_HOME` to your JDK 21 if `java` is not on PATH. Tests bind an isolated JVM to loopback
port 18743 and fail if it is already occupied. The launcher ignores all inherited `TWITCH_DROPS_*`
variables, creates a fresh OS-temporary data directory, and removes it on orderly exit. Forced
termination can leave a `dockdrops-browser-*` temporary directory; remove only the directory created
by that run after its JVM stops. Never point this suite at a running miner or real session.

Four Chromium projects cover desktop/mobile and dark/light. Fixtures use synthetic accounts and
intercept inventory/history responses, block external browser requests, and never activate login,
mining, or claims. Settings persistence/schema checks use the disposable logged-out JVM. The suite
covers navigation, new login choices, reward filters, draft/focus preservation, dialog Escape,
history loading/empty/error/retry, horizontal overflow, and axe WCAG A/AA scans. Reduced motion
makes scans stable. Traces/reports/dependencies are ignored and excluded from Docker context.
Automated accessibility checks do not establish complete WCAG conformance: manually check screen
reader flow, zoom, touch ergonomics, both themes, and real-account states.

### Experimental TV login and recovery

TV can be approved on another device or in the Docker approval browser. Refresh-token renewal runs
in the JVM. A connection failure before sending the grant and an explicit rate limit both retry
automatically. After TV denial, expiry, or an inconclusive exchange, use **Request a new TV
code** to stay with TV, or **Use browser login** for the browser choices. A code is no longer shown
after Twitch issues its token. Once you see **Twitch approved your code**, you can close the
activation tab. The server has up to two minutes to verify the account and inventory, subject to
the token's own expiry. It retries temporary network and server failures with the same approval.
If verification ends with an error, request a fresh code or choose browser login.

**Waiting for Twitch to report a drop** is a successful observation of no current session, not zero
minutes or proof of a stalled drop. Last confirmed progress stays intact. After at least three such
unconfirmed observations over five minutes, the miner checks inventory and another channel with an
**Earning not confirmed** reason. Real confirmed stalls retain their existing recovery policy.
**Progress check temporarily unavailable** retries while watching; three consecutive errors raise
the global attention message. Malformed replies remain visible as malformed, and recovery is logged
once. These errors do not by themselves log the account out.

**Waiting for Twitch claim eligibility** means a confirmed completion lacks current claim evidence;
the miner reconciles Inventory about once per minute without inventing or replaying claim IDs.
Campaign discovery shows catalog source/time and incomplete coverage independently of the connection.
On Campaigns, **In my inventory** shows timed campaigns returned in the last Twitch account reading.
**Catalog discoveries** shows additional timed campaigns listed by SunkwiBOT. **Previously seen**
marks campaigns kept from an earlier load when current data is incomplete. Select **All** to see
those rows. Unknown campaign progress has no percentage or ETA.
The separate **Open Reward Campaigns** panel shows public promotions and its own last scan time.
Use **View on Twitch** for personal eligibility, earning requirements and grant counts.

Connect Twitch → **Try experimental TV login** requests a new code using the Android TV identity.
It does not convert existing mobile/browser credentials. Existing encrypted credentials survive a
failed attempt. Restarting reloads the saved credentials, subject to their existing renewal mode;
a retained browser session may still require reconnecting. Browser login remains available.
OAuth identity and usable Twitch account inventory must both succeed before acceptance/renewal.
If an older build reports **Twitch inventory is incomplete or malformed; TV credentials preserved**,
rebuild the app and start TV login with a fresh code. The inventory adapter now accepts the query's
optional metadata fields and claimed drops without watched minutes. One malformed neighboring
record no longer blocks an otherwise usable inventory. Campaigns still reports partial data with
rejection categories/counts; a wholly unusable response still preserves the previous credentials.
TV campaign discovery uses SunkwiBOT's public catalog; TV sessions never require the gated Twitch
campaign list/detail operations. Browser sessions retain their direct discovery path. No new
configuration, credentials, volume, ports or companion service is required. The JVM needs outbound
HTTPS to `drops.sunkwi.com` in addition to its Twitch destinations. Update an outbound firewall or
DNS allowlist if it only permits the old catalog hostname.

OAuth errors identify identity/session validation, Twitch inventory errors identify account access,
and public catalog errors identify discovery coverage. Catalog outages, stale timestamps, malformed
or partial responses preserve known metadata while reporting incomplete data on Campaigns. Refresh
inventory checks Twitch again. Each public feed reuses its last result for at least five minutes
and honors longer provider cooldowns. Refreshing repeatedly during that time reuses the cache.
The cache is memory-only. A restart during an outage can show only account-inventory campaigns.
Twitch supplies the account linkage and confirmed progress. Use Twitch to check or link a game account.
Public metadata cannot make a reward claimable. Synthetic checks do not establish real-account
login, natural renewal, discovery coverage, earning, failover or claims; verify these before relying
on TV login as your only method.

TV renewal saves access and refresh tokens together after same-account verification. If an old
access token expires during renewal, the dashboard shows **Renewing your TV sign-in** and waits for
the exchange already in progress. Your Start/Stop choice carries through renewal. If Twitch's reply
to a refresh is lost, reconnect with a new code. A refresh token can be used once. Before sending,
the miner saves an encrypted pending marker alongside the accepted session. A returned replacement
pair is saved there before verification. After restart it retries verification from that checkpoint.
With only the marker, it cannot tell if Twitch used the old grant and will ask for a new code.
Keep the service running if the dashboard reports an unsaved replacement and correct storage first.

If an older build reported **Invalid TV token expiry** after authorization, rebuild the app with
the fix and start **Try experimental TV login** again to obtain a fresh code. The old code may have
already been consumed. Login and renewal now accept an unspecified lifetime or a lifetime longer
than one year; malformed successful replies stop with a new-code instruction. A session without
an advertised deadline still has to pass OAuth identity and usable Twitch inventory checks and can be revoked.
An **unsupported OAuth [redacted]** message in the older build was its generic rejection text
passing through credential redaction, not the actual Twitch error. New messages remain readable
without exposing Twitch response bodies. Live TV login and renewal still require verification.

History retains at most 2,000 records per account and evicts only old confirmed entries. Sign-out
keeps these files for that account's next login. Pending records are reconciled from fresh Twitch
evidence after restart; a missing reward or failed inventory never proves failure or success.
If history is corrupt/unreadable, the file stays intact and automatic claims pause. Stop the miner,
back up the affected history file, and restore a known-good copy or correct permissions before
restarting. Do not delete pending intent merely to force another claim. The dashboard history error
offers a retry after recovery. History is metadata, not an exactly-once ledger or complete Twitch
account export; unavailable historical rewards cannot be reconstructed.

The root project requires JDK 21 and Gradle 9.5.1 for local builds:

```bash
gradle clean test installDist
```

Client rendering regressions use Node's built-in test runner (no package installation):

```bash
node --test src/test/js/*.cjs src/test/js/*.mjs
node --check src/main/resources/web/app.js
```

An optional offline integration test exercises real Chromium capture across login/navigation and
renewal using synthetic responses. After building `dockdrops-browser:local`, run from the repository
root on Linux (Docker networking is disabled; no Twitch account is used):

```bash
docker run --rm --init --network none --read-only \
  --tmpfs /tmp:size=512m,mode=1777 --shm-size=256m --memory=1g --pids-limit=256 \
  --cap-drop=ALL --security-opt=no-new-privileges \
  -e DOCKDROPS_BROWSER_TEST=1 \
  --mount "type=bind,src=$(pwd)/browser/capture-smoke.test.mjs,dst=/app/browser/capture-smoke.test.mjs,readonly" \
  --entrypoint xvfb-run dockdrops-browser:local \
  --server-args="-screen 0 1100x850x24 -nolisten tcp" node --test browser/capture-smoke.test.mjs
```

Keep `--init`: Xvfb's startup signalling requires it when launched this way in a container.

With `DOCKDROPS_BROWSER_TEST=1`, all four tests must execute with zero skips. They cover retained
capture, overlapping interactive/private-display bootstrap, seed rotation, and private-display
ownership and cleanup after synthetic expiry, failure, cancellation and a forced short deadline.
They use synthetic Twitch responses with networking disabled. These checks do not establish live
Twitch acceptance, naturally scheduled renewal or recovery after a real cookie expires.

The complete image build also runs the test and install-distribution tasks:

```bash
docker compose config
docker compose build
```

No root command needs or invokes an Android Gradle wrapper. The optional local
`TwitchDropsMinerAndroid/` checkout is ignored by both Git and Docker and is not part of this
repository.

## More documentation

- [README.md](./README.md) — project showcase and user quick start
- [SECURITY.md](./SECURITY.md) — threat model and safe deployment
- [ARCHITECTURE.md](./ARCHITECTURE.md) — internal design and failure behavior
- [PROJECT_STATUS.md](./PROJECT_STATUS.md) — verification history and known limitations
