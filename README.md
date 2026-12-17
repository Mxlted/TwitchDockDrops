<div align="center">
  <img src="src/main/resources/web/favicon.svg" width="96" alt="Twitch Dock Drops icon">
  <h1>Twitch Dock Drops</h1>
  <p><strong>Set it once. Let your Drops grow.</strong></p>
  <p>
    A self-hosted Twitch Drops farmer with campaign tracking, channel failover, progress supervision,
    and automatic claiming from a single web dashboard.
  </p>
  <p>
    <img alt="Kotlin" src="https://img.shields.io/badge/Kotlin-JVM-8b7cf6?style=flat-square">
    <img alt="Docker Compose" src="https://img.shields.io/badge/Docker-Compose-78b9e8?style=flat-square">
    <img alt="Responsive web UI" src="https://img.shields.io/badge/Web_UI-Desktop_%26_Mobile-9146ff?style=flat-square">
    <img alt="MIT License" src="https://img.shields.io/badge/License-MIT-f0b891?style=flat-square">
  </p>
</div>

![Twitch Dock Drops dark dashboard showing drop progress, campaign rewards, recent activity, and the Up next queue](docs/twitch-dock-drops-overview.jpg)

*Current dashboard with built-in preview data. Campaigns, rewards, and activity are illustrative.*

Twitch Dock Drops quietly farms timed Twitch Drops without playing or downloading the stream. Run it
in Docker, connect your Twitch account through dashboard login or the desktop browser helper, choose the games
you care about, and leave the miner to handle the rest.

> [!IMPORTANT]
> Twitch Dock Drops is unofficial and is not affiliated with Twitch. Twitch can change its private
> Drops endpoints at any time.

## Why Twitch Dock Drops?

- **No stream playback:** polls playlist metadata and checks segment headers without downloading video or audio.
- **Campaign tracking:** refreshes campaigns and keeps the inventory current.
- **Channel hunting and recovery:** finds compatible live channels and moves on when progress stalls.
- **Persistent game priorities:** save categories before their next campaign, set their order, and let
  Auto Mode find useful fallback work.
- **Automatic claiming:** attempts to claim completed Drops and retries temporary failures. Completed game
  rewards wait when Twitch reports the game account is unlinked. Badge- and emote-only drops can
  still be claimed.
- **Claim history and recovery:** saves account-specific history and pending intent, reconciling uncertain
  claims with Twitch inventory after interruptions.
- **Discord notifications:** connect a channel webhook in Settings to receive confirmed Drop claims.
- **Individual reward filters:** choose observed reward types and exclude reward names while preserving
  prerequisites needed for selected rewards. Blocked chains show a reason.
- **Pick up after restarts:** restores your encrypted login, preferences, priorities, and saved
  Start/Stop choice.
- **A real dashboard:** watch progress, browse campaigns, switch channels, and review activity from
  one UI.
- **Desktop and mobile friendly:** use the responsive dark or light dashboard from any trusted
  LAN device.
- **Built for Docker:** one hardened, non-root container with a read-only root filesystem and durable
  data volume.

## Quick start

Use `main` for a Git checkout, or upload the contents of a prepared local `docker-server/` folder.
See the [server copy folder workflow](./OPERATIONS.md#server-copy-folder) for updates that preserve
your server's `.env` and saved session.

You need [Docker](https://docs.docker.com/get-docker/) with Docker Compose and a Twitch account that
can participate in Drops campaigns. The optional browser service lets you sign in directly through the
dashboard without downloading a helper or installing Node.js on your computer.

```bash
git clone https://github.com/Mxlted/TwitchDockDrops.git
cd TwitchDockDrops
cp .env.example .env
docker compose -f compose.yaml -f compose.browser.yaml up --build -d
```

On PowerShell, use `Copy-Item .env.example .env` instead of `cp`.

Set `TZ` in `.env` to your local timezone (for example, `America/New_York`). The browser service has a
1 GiB memory limit and includes Firefox ESR and Chromium in a separate image. For the lightweight desktop-helper setup,
omit `-f compose.yaml -f compose.browser.yaml`. That option needs Node.js 22.4+ and Chrome, Edge, or
Chromium on a desktop that stays running. See [login options](./OPERATIONS.md#browser-login).

Then open:

- **This computer:** [http://127.0.0.1:8080](http://127.0.0.1:8080)
- **Another device on your LAN:** `http://<docker-host-lan-ip>:8080`

The supplied `.env.example` enables trusted-LAN access. Anyone on that LAN who can reach the port can
control the miner, so use it only on a private network and never port-forward it to the internet. See
the [Operator Guide](./OPERATIONS.md#network-access) for loopback-only and reverse-proxy setups.

## Start farming in three steps

1. Select **Connect Twitch** in the dashboard.
2. Choose **Open dashboard login → Start sign-in**, complete verification in Chromium, and select
   **Finish sign-in**. The server handles automatic web renewal. For optional experimental TV access,
   choose **Get a TV sign-in code** and approve the code in the Docker browser or on another device.
3. Choose game priorities or leave Auto Mode in charge, then start the miner.

Twitch Dock Drops refreshes your campaigns, chooses an eligible live channel, reports watch progress,
recovers from stalled channels, and claims completed Drops. Your saved session is restored after a
container restart, and the miner resumes automatically if it was running before the restart. New dashboard
web logins renew entirely inside Docker. When SDK seed verification succeeds, renewal can resume after
server/browser restarts. An expired SDK cookie can be replaced after Twitch confirms the saved account;
new proof and campaign access must still pass verification. Otherwise the service retains its signed-in browser
for renewal; your computer can be off, but reconnect after either Docker service restarts. Settings
shows the active renewal mode. Existing sessions with a refresh token or a saved Docker renewal
cookie resume renewal after an upgrade. Older browser sessions can switch modes by reconnecting.
If browser access expires while watching, the account card shows the next retry time or offers
**Reconnect Twitch**. Reconnecting keeps your game priorities, exclusions, and saved Start/Stop choice.
Canceling an unfinished sign-in, denial or code expiry restores the previously saved login when
available. **Stop miner** stays available while a requested watch is waiting for authentication.

### Running unattended

Use **Open dashboard login** with both Docker services. Check **Settings → Session health** after
**Finish sign-in**. A saved renewal cookie and **After restart → Can renew** are the preferred
combination for an unattended server. A retained session can optionally **Retry restart-capable
renewal** while its signed-in browser still works. Keep both services running until the upgrade
has been verified and saved. Twitch can still require a new sign-in.

OAuth is checked at startup and at least hourly while Twitch is available, including when stopped.
**Check session** requests a shared, rate-limited validation. Browser proof renews separately,
before its hard cutoff or after a confirmed early integrity rejection. Unknown expiry means Twitch
did not supply a reliable deadline. If Twitch reports a different account or client, the server
preserves your encrypted login and pauses account work until a matching check or verified sign-in.
An outage during that pause keeps it in effect.

TV renewal uses the earlier known expiry from exchange and validation. An interrupted verification
can continue after restart if the new pair reached encrypted storage. When an exchange has no
saved reply, **Can renew** is unavailable. Request a new code to avoid reusing the grant. See the
[upgrade and recovery guide](OPERATIONS.md#server-copy-folder) before updating.
See [browser login](./OPERATIONS.md#browser-login) for setup and troubleshooting.
To receive claim alerts, open **Settings → Discord notifications → Add webhook**. Save the channel's
webhook URL, then select **Send test message** to check delivery. [Discord setup](./OPERATIONS.md#discord-notifications)
For Debian running inside Proxmox LXC, see the [LXC setup notes](./OPERATIONS.md#debian-docker-inside-proxmox-lxc).

## The dashboard

The interface is a flat, Twitch-purple dashboard that keeps the important parts close:

- **Header** shows the miner state on every page with Start/Stop, refresh, and theme controls.
- **Overview** puts the current Drop, confirmed minutes, and estimated finish time first. When
  Twitch hasn't confirmed earning, the estimate gives way to a progress message. Expand or collapse
  **Campaign drops** to see all rewards. The account panel includes your username, ID, sign-in method
  and session totals. Recent activity and the server-ranked **Up next** queue show what happened
  and which rewards the miner will try next.
- **Campaigns** lets you search by game, campaign, drop or reward name. Filter and sort campaigns,
  expand their drops and rewards, check end dates, open account-link pages, and exclude campaigns.
  Campaign names open Twitch in a new tab, including in Now watching and Up next. Lists use 24-row pages.
  **Open Reward Campaigns** appears in a compact panel beside the list on wide desktops and below it
  on smaller screens. Browse four reward campaigns per page, expand **Details** for descriptions and
  all reward names, or hide the panel contents. **Times earned** shows the number of grants Twitch
  reports for each reward group. These promotions are view-only. Complete any earning or redemption
  steps on Twitch.
- **Game & category priorities** starts with a summary of your saved order. Select **Manage order**
  to edit favorites even without a current campaign. Add an exact Twitch
  category name, reorder with arrows or a rank number, and keep its place when a new campaign returns.
  **All Twitch categories** searches Twitch on demand, including games without Drops campaigns or
  a connected account. Enter at least two characters and select **Search Twitch**, then **+ Add**.
  Two- or three-character searches show up to 12 results. Four or more characters unlock all matches
  available from Twitch through **Previous/Next**, 50 per page. Pages load only on request and are
  cached for five minutes. You can also search loaded/saved categories or narrow to active or linked
  campaigns.
- **Activity** shows what the miner selected, refreshed, watched, or claimed. **Jump to log** takes
  you straight to the runtime log.
- **Claim history** refreshes when the current account's records change. Search by reward, game or
  campaign and filter by **Confirmed** or **Pending**. A pending entry waits for
  fresh inventory. Damaged history pauses claims while independent watching can continue.
- **Deadline-aware order** uses remaining eligible minutes and time to spare within your priority
  groups. It defaults to off. **Up next** shows the server's estimate, including prerequisite waits.
  It cannot predict channel availability or guarantee a reward.
- **Operational alerts** is optional in Discord settings. It reports required sign-in, prolonged
  interruptions and recovery alongside existing confirmed reward notifications.
- **Settings** has shortcuts to each section. Timing and switches save automatically. Use
  **Save reward filters** or **Discard changes** for reward type and name edits. Settings reports the
  service version, uptime, and Twitch connection. Enable **Prefer channels I follow** to favor a
  followed stream when the available rewards match. The preference defaults to off.
- **Switch channel** opens a compatible live-channel picker. Choose **Close channels** or press
  Escape in the picker to keep the current channel. During this mining run, inventory refreshes
  keep your choice while the same campaign stays selected and the channel is still eligible.
- Views are bookmarkable (`/#campaigns`), and an offline banner appears if the local host stops
  responding.

The miner keeps lifecycle work on the server. Closing the dashboard does not stop farming; keep the
browser service available, or the selected desktop login helper running, to renew browser sessions.
**Up next** follows your saved priorities, exclusions, campaign eligibility, and fallback order;
live-channel availability determines what can actually run.

To explore without connecting Twitch, select **Explore with preview data** on the welcome screen
or open `/?preview=active` on your instance. Preview controls do not change the miner.
Select **Exit preview** to return to the dashboard.

## Good to know

- Your Twitch account must be eligible for the campaign, and some rewards require linking the related
  game account.
- Avoid manually watching Twitch on the same account while mining; simultaneous viewing can confuse
  progress reporting.
- Unlinked-campaign farming is optional and treated as speculative until Twitch confirms real progress.
- Private Twitch behavior can change, so review the [Project Status](./PROJECT_STATUS.md) when troubleshooting.
- Connect Twitch uses browser login because Twitch can reject the older device-code flow. Existing
  sessions are preserved. The new durable renewal path still needs real-account endurance testing.
- **Experimental Android TV login** is an optional choice with encrypted refresh-token renewal. It uses
  a different identity from the older Android mobile flow. Acceptance and renewal validate OAuth
  identity and Twitch account inventory. After you approve a code, the dashboard shows verification
  progress while the server retries temporary Twitch failures. In **Campaigns**, choose **In my
  inventory** for campaigns returned by Twitch, or **Catalog discoveries** for other timed campaigns.
  Twitch supplies linkage, progress and claim evidence. **Open Reward Campaigns** also lists public
  promotions for TV users. Check your personal eligibility and grant counts on Twitch.
  TV does not require the browser service or desktop helper. **Request a new TV code** retries the
  same method; **Use browser login** opens the recommended fallback. **Waiting for Twitch to report
  a drop** preserves last confirmed progress without assuming earning. Completed drops can wait for
  Twitch claim eligibility. The timed and promotional listings show their own catalog scan times.
  Real-account TV sign-in, earning, claims and automatic renewal still need verification.
  [SunkwiBOT public catalog documentation](https://drops.sunkwi.com/docs)
- Channels with a Twitch-confirmed permanent or temporary account ban are excluded from browser-session
  discovery, manual selection, and watching. Temporary restrictions end at a verified expiry or after
  Twitch confirms an unban. Experimental TV login cannot perform this browser-only check.
- Twitch event subscriptions request faster inventory/channel checks while mining. Polling remains
  the fallback; the private event protocol still needs real-account verification.
- Local activity logs can contain campaign and channel names; review them before sharing.

## Documentation

- [Operator Guide](./OPERATIONS.md): deployment, networking, environment variables, data, and commands
- [Security](./SECURITY.md): session storage, browser protections, and safe exposure
- [Architecture](./ARCHITECTURE.md): runtime, API, scheduling, and Twitch integration details
- [Project Status](./PROJECT_STATUS.md): completed work, verification history, and known limitations

## Credits

Twitch Dock Drops is an independent project inspired by the Twitch Drops mining community, including
[rangermix/TwitchDropsMiner](https://github.com/rangermix/TwitchDropsMiner) and the original
[DevilXD/TwitchDropsMiner](https://github.com/DevilXD/TwitchDropsMiner). Early versions drew on
[TwitchDropsMinerAndroid](https://github.com/Mxlted/TwitchDropsMinerAndroid), a separate mobile project.

## License

Twitch Dock Drops is available under the [MIT License](./LICENSE).
