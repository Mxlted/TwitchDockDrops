const ui = {
  view: "overview",
  data: null,
  campaignFilter: "all",
  campaignSearch: "",
  campaignSort: "priority",
  campaignPage: 0,
  historyFilter: "all",
  historySearch: "",
  historyPage: 0,
  rewardPage: 0,
  rewardsExpanded: true,
  expandedRewards: new Set(),
  gameSearch: "",
  gameScope: "twitch",
  gameResults: [],
  gameResultQuery: "",
  gamePage: 0,
  gamePageCursors: [null],
  gameNextCursor: null,
  gameSearchLoading: false,
  gameSearchError: "",
  gameSearchController: null,
  gameSearchRequestId: 0,
  prioritiesExpanded: false,
  preview: new URLSearchParams(window.location.search).has("preview"),
  connected: false,
  eventSource: null,
  pollTimer: null,
  pendingCommands: new Set(),
  renderedView: null,
  renderedMarkup: null,
  theme: document.documentElement.dataset.theme === "light" ? "light" : "dark",
  channelPickerOpen: false,
  channelPickerLoading: false,
  collapsedWatchId: null,
  loginOptionsOpen: false,
  dashboardLoginAvailable: false,
  expandedCampaigns: new Set(),
};

const app = document.querySelector("#app");
const pageTitle = document.querySelector("#pageTitle");
const campaignCount = document.querySelector("#campaignCount");
const previewPill = document.querySelector("#previewPill");
const confirmDialog = document.querySelector("#confirmDialog");
const themeButton = document.querySelector("#themeButton");
const serviceStatus = document.querySelector("#serviceStatus");
const serviceDot = document.querySelector("#serviceDot");
const minerPill = document.querySelector("#minerPill");
const minerPillLabel = document.querySelector("#minerPillLabel");
const primaryAction = document.querySelector("#primaryAction");
const primaryActionLabel = document.querySelector("#primaryActionLabel");
const refreshButton = document.querySelector("#refreshButton");
const offlineBanner = document.querySelector("#offlineBanner");
const titleByView = {
  overview: "Overview",
  campaigns: "Campaigns",
  activity: "Activity",
  history: "Claim history",
  settings: "Settings",
};
const previewVariants = ["active", "loggedout", "preparing", "code", "expired"];

document.addEventListener("DOMContentLoaded", boot);
document.addEventListener("click", handleClick);
document.addEventListener("input", handleInput);
document.addEventListener("change", handleChange);
document.addEventListener("submit", handleSubmit);
document.addEventListener("pointerdown", event => {
  if (event.target.dataset?.settingRange) {
    ui.rangePointer = event.pointerId;
    ui.rangeInput = event.target;
  }
});
function endRangeInteraction(event) {
  if (ui.rangePointer == null || (event.type !== "blur" && event.pointerId !== ui.rangePointer)) return;
  const input = ui.rangeInput;
  ui.rangeInput = null;
  ui.rangePointer = null;
  if (event.type !== "pointerup" && app.contains(input)) restoreTiming(input);
  // Let the native change event save the final value before any deferred replacement.
  if (ui.view === "settings") window.setTimeout(render, 0);
}
for (const event of ["pointerup", "pointercancel", "lostpointercapture", "blur"]) window.addEventListener(event, endRangeInteraction);
window.addEventListener("hashchange", () => {
  const view = viewFromHash();
  if (view === ui.view) return;
  showView(view, false);
});

function viewFromHash() {
  const requested = window.location.hash.replace(/^#/, "");
  return Object.hasOwn(titleByView, requested) ? requested : "overview";
}

function showView(view, push = true) {
  if (view !== "overview") ui.loginOptionsOpen = false;
  ui.view = view;
  const hash = view === "overview" ? "" : `#${view}`;
  if (push && window.location.hash !== hash) {
    // Keep the URL in step with the view so refresh, back, and bookmarks land on the same page.
    window.history.pushState(null, "", `${window.location.pathname}${window.location.search}${hash}`);
  }
  render();
  if (push) window.scrollTo({top: 0, behavior: "auto"});
  pageTitle.focus({preventScroll: true});
}

async function boot() {
  const discordDialog = document.querySelector("#discordDialog");
  discordDialog.addEventListener("close", () => {
    document.querySelector("#discordForm").reset();
    document.querySelector("#discordError").textContent = "";
    app.querySelector('[data-action="discord-edit"]')?.focus({preventScroll:true});
  });
  ui.view = viewFromHash();
  renderThemeToggle();
  if (ui.preview) {
    ui.data = previewState();
    ui.connected = true;
    previewPill.hidden = false;
    render();
    return;
  }

  // A slow optional browser service must not delay the miner status or controls.
  loadLoginOptions();
  await loadState();
  connectEvents();
}

async function loadLoginOptions() {
  try {
    const response = await fetch("/api/auth/options", {signal: AbortSignal.timeout(10000)});
    if (response.ok && (await response.json()).dashboard === true) {
      ui.dashboardLoginAvailable = true;
      if (ui.view === "overview") render();
    }
  } catch { /* The code and helper methods remain available. */ }
}

function startPolling() {
  if (ui.pollTimer) return;
  loadState();
  ui.pollTimer = window.setInterval(loadState, 15000);
}

function stopPolling() {
  if (!ui.pollTimer) return;
  window.clearInterval(ui.pollTimer);
  ui.pollTimer = null;
}

function invalidateStateRequest() {
  const request = ui.stateRequest;
  ui.stateRequest = null;
  request?.abort();
}

function applyState(data, reconnected = !ui.connected) {
  if (!data?.snapshot) throw new Error("Invalid dashboard response.");
  const previous = ui.data?.snapshot?.account;
  const account = data.snapshot.account;
  if (previous?.userId !== account?.userId || previous?.authenticated !== account?.authenticated) {
    clearHistoryRetry();
    ui.historyRequest?.abort();
    ui.historyRequested = ui.historyLoaded = null;
    ui.historyRevision = ui.historyIssue = undefined;
    ui.rangePointer = null;
    ui.rangeInput = null;
    ui.historyRequest = null;
    ui.historyAccount = null;
    ui.historyRecords = [];
    ui.historySearch = "";
    ui.historyFilter = "all";
    ui.historyPage = 0;
    ui.historyError = null;
    ui.historyLoading = false;
    ui.loginOptionsOpen = false;
    ui.channelPickerOpen = false;
    ui.collapsedWatchId = null;
    ui.rewardNameDraft = ui.rewardTypeDraft = null;
    ui.expandedCampaigns.clear();
    ui.expandedRewards.clear();
  } else if (reconnected && ui.historyError && !ui.historyRequest) {
    clearHistoryRetry();
    ui.historyRequested = null;
  }
  ui.data = data;
  ui.connected = true;
  render();
}

async function loadState(replace = false) {
  if (ui.stateRequest && !replace) return;
  invalidateStateRequest();
  const request = ui.stateRequest = new AbortController();
  const timeout = window.setTimeout(() => request.abort(), 12000);
  try {
    const response = await fetch("/api/state", { headers: { Accept: "application/json" }, cache:"no-store", signal: request.signal });
    if (!response.ok) throw new Error(`Local host returned ${response.status}`);
    const data = await response.json();
    if (ui.stateRequest === request) applyState(data);
  } catch (error) {
    if (ui.stateRequest !== request) return;
    ui.connected = false;
    if (ui.data) {
      render();
    } else {
      renderConnection();
      app.innerHTML = renderUnavailable();
      app.setAttribute("aria-busy", "false");
    }
  } finally {
    window.clearTimeout(timeout);
    if (ui.stateRequest === request) ui.stateRequest = null;
  }
}

function connectEvents() {
  if (!("EventSource" in window)) {
    startPolling();
    return;
  }
  ui.eventSource?.close();
  const source = ui.eventSource = new EventSource("/api/events");
  source.addEventListener("state", (event) => {
    if (source !== ui.eventSource) return;
    try {
      const next = JSON.parse(event.data);
      invalidateStateRequest();
      stopPolling();
      applyState(next, !ui.connected || ui.eventsInterrupted);
      ui.eventsInterrupted = false;
    } catch {
      startPolling();
      toast("A state update could not be read.", true);
    }
  });
  source.onerror = () => {
    if (source === ui.eventSource) {
      ui.eventsInterrupted = true;
      startPolling();
    }
  };
}

function render() {
  if (!ui.data) return;
  const snapshot = ui.data.snapshot;
  if (ui.view !== "history") clearHistoryRetry();
  if (ui.view === "history" && snapshot.account.authenticated) {
    const key = historyKey(snapshot);
    const retryOnReturn = ui.renderedView !== "history" && ui.historyError && !ui.historyRequest;
    if (key !== ui.historyRequested || (key !== ui.historyLoaded && retryOnReturn)) {
      loadClaimHistory();
      return;
    }
  }
  setText(pageTitle, titleByView[ui.view]);
  setText(campaignCount, String(snapshot.campaigns.length));
  document.querySelectorAll(".primary-nav [data-view], .mobile-nav [data-view]").forEach((button) => {
    const isActive = button.dataset.view === ui.view;
    button.classList.toggle("is-active", isActive);
    if (isActive) button.setAttribute("aria-current", "page");
    else button.removeAttribute("aria-current");
  });
  renderTopbar();
  renderConnection();

  const view = {
    overview: renderOverview,
    campaigns: renderCampaigns,
    activity: renderActivity,
    history: renderHistory,
    settings: renderSettings,
  }[ui.view];
  const markup = view(ui.data);
  const viewChanged = ui.renderedView !== ui.view;
  if (!viewChanged && ui.renderedMarkup === markup) return;

  const focused = app.contains(document.activeElement) ? document.activeElement : null;
  const health = ui.view === "settings" ? renderSessionHealth(snapshot, ui.data.settings) : "";
  const oldHealth = health && !viewChanged && app.querySelector('[aria-labelledby="healthHeading"]');
  if (oldHealth && !oldHealth.contains(focused) && ui.renderedHealth &&
      ui.renderedMarkup.replace(ui.renderedHealth, () => health) === markup) {
    // Keep the timing inputs (including native pointer capture) and selection in the DOM.
    const scroll = document.scrollingElement?.scrollTop;
    oldHealth.outerHTML = health;
    ui.renderedHealth = health;
    ui.renderedMarkup = markup;
    if (scroll != null) document.scrollingElement.scrollTop = scroll;
    return;
  }
  if (!viewChanged && ui.view === "settings" && ui.rangePointer != null) return;
  ui.renderedHealth = health;
  const focusKey = focused?.dataset.settingRange ? `[data-setting-range="${CSS.escape(focused.dataset.settingRange)}"]` :
    focused?.id ? `#${CSS.escape(focused.id)}` :
    focused?.matches("a[href]") ? `a[href="${CSS.escape(focused.getAttribute("href"))}"]${focused.className ? `[class="${CSS.escape(focused.className)}"]` : ""}` :
    focused?.dataset.action || focused?.dataset.view
    ? ["action", "view", "game", "offset", "id", "filter", "key"].filter((key) => focused.dataset[key] !== undefined)
      .map((key) => `[data-${key}="${CSS.escape(focused.dataset[key])}"]`).join("") : null;
  const selection = focused && typeof focused.selectionStart === "number"
    ? [focused.selectionStart, focused.selectionEnd] : null;
  const draftValue = focused?.matches("[data-setting-range], [data-priority-game]") ? focused.value : null;
  const documentScroll = document.scrollingElement?.scrollTop;
  const oldLog = app.querySelector("#logBody");
  const logPosition = oldLog && oldLog.scrollHeight - oldLog.scrollTop - oldLog.clientHeight > 8 ? oldLog.scrollTop : null;
  const priorityScroll = app.querySelector(".priority-list")?.scrollTop || 0;
  const oldResults = app.querySelector(".game-results");
  const resultScroll = oldResults?.scrollTop || 0;
  app.innerHTML = markup;
  if (!viewChanged) {
    const restored = focusKey ? app.querySelector(focusKey) : null;
    restored?.focus({ preventScroll: true });
    if (restored && draftValue !== null && restored.dataset.priorityGame === focused.dataset.priorityGame) restored.value = draftValue;
    if (restored?.dataset.settingRange && draftValue !== null) updateTimingLabel(restored);
    if (selection && restored?.setSelectionRange) restored.setSelectionRange(...selection);
    if (restored?.matches("textarea")) restored.scrollTop = focused.scrollTop;
    const list = app.querySelector(".priority-list");
    if (list) list.scrollTop = priorityScroll;
    const results = app.querySelector(".game-results");
    if (results && results.dataset.pageKey === oldResults?.dataset.pageKey) results.scrollTop = resultScroll;
  }
  app.setAttribute("aria-busy", "false");
  if (viewChanged) app.firstElementChild?.classList.add("is-entering");
  ui.renderedView = ui.view;
  ui.renderedMarkup = markup;
  const logBody = document.querySelector("#logBody");
  if (logBody) logBody.scrollTop = logPosition ?? logBody.scrollHeight;
  if (!viewChanged && documentScroll != null) document.scrollingElement.scrollTop = documentScroll;
}

// Replacing identical text in live regions repeats announcements on every poll.
function setText(element, text) {
  if (element.textContent !== text) element.textContent = text;
}

function renderTopbar() {
  const snapshot = ui.data.snapshot;
  const authenticated = snapshot.account.authenticated;
  const active = snapshot.miningActive || snapshot.miningRequested;
  let tone = "is-idle";
  let label = "Not connected";
  if (authenticated && active && snapshot.account.browserRenewal?.proofExpired) {
    tone = "is-waiting";
    label = snapshot.account.reconnectRequired ? "Twitch sign-in needs attention" : "Waiting for browser renewal";
  } else if (active && !snapshot.miningActive) {
    tone = "is-waiting";
    label = authenticated ? "Mining requested" : "Waiting for Twitch";
  } else if (authenticated && active) {
    tone = snapshot.currentChannel ? "is-live" : "is-waiting";
    label = snapshot.currentChannel ? `Watching @${snapshot.currentChannel.name}` : "Looking for a channel";
  } else if (authenticated) {
    label = "Miner stopped";
  } else if (snapshot.account.actionRequired) {
    tone = "is-waiting";
    label = "Waiting for Twitch";
  }
  if (ui.preview || ui.connected) {
    minerPill.className = `miner-pill ${tone}`;
    setText(minerPillLabel, label);
    minerPill.title = label;
  }

  primaryAction.hidden = !authenticated && !active;
  primaryAction.dataset.action = active ? "stop" : "start";
  primaryAction.className = `button topbar-primary ${active ? "button-danger is-stop" : "button-primary"}`;
  const actionLabel = active ? "Stop miner" : "Start miner";
  setText(primaryActionLabel, actionLabel);
  // The text label is hidden on narrow screens, so the accessible name must not depend on it.
  primaryAction.setAttribute("aria-label", actionLabel);
  primaryAction.title = actionLabel;
  refreshButton.disabled = !authenticated;
}

function renderConnection() {
  const online = ui.preview || ui.connected;
  setText(serviceStatus, ui.preview ? "Preview only" : ui.connected ? "Connected" : "Reconnecting");
  serviceDot.className = `service-dot ${online ? "is-online" : "is-offline"}`;
  offlineBanner.hidden = online || !ui.data;
  if (!online) {
    minerPill.className = "miner-pill is-offline";
    setText(minerPillLabel, "Reconnecting");
    minerPill.title = "Reconnecting";
  }
}

/* Overview ---------------------------------------------------------------- */

function renderOverview(data) {
  if (ui.loginOptionsOpen) return renderLoginOptions();
  const snapshot = data.snapshot;
  const account = snapshot.account;
  const authenticated = account.authenticated;
  const waitingForCode = account.actionRequired && account.oauthCode;
  const preparingLogin = !account.authenticated && account.state !== "expired" && !account.oauthCode &&
    (snapshot.loginAttempt || ["verifying", "renewing"].includes(account.state) || ["connecting", "authenticating"].includes(String(snapshot.phase || "").toLowerCase()));
  if (!snapshot.miningActive || !snapshot.activeCampaign || !snapshot.activeDrop) {
    ui.channelPickerOpen = false;
    ui.channelPickerLoading = false;
  }

  if (!authenticated) {
    const hero = waitingForCode
      ? (account.method === "browser" ? renderBrowserLoginHero(account) : renderLoginCodeHero(account))
      : preparingLogin
        ? renderLoginPreparingHero(account)
        : account.method === "android_tv" ? renderTvRetryHero(account)
        : account.state === "expired" ? renderLoginOptions() : renderWelcomeHero();
    return `
      <div class="page-stack">
        ${snapshot.error ? renderError(snapshot.error) : ""}
        ${hero}
        ${snapshot.loginAttempt ? `<div class="card-actions"><button class="button button-quiet" type="button" data-action="cancel-login" data-attempt="${attr(snapshot.loginAttempt)}">Cancel sign-in</button>${account.expiresAt && !account.oauthCode ? `<span class="field-hint">Step ends by ${esc(formatTime(account.expiresAt))}</span>` : ""}</div>` : ""}
      </div>`;
  }

  const campaigns = snapshot.campaigns;
  const claimable = campaigns.reduce(
    (total, campaign) => total + (campaign.excluded || campaign.stale ? 0 : campaign.drops.filter((drop) =>
      drop.canClaim && !drop.claimed && !drop.stale && !drop.awaitingAccountLink && !drop.blockedReason).length),
    0,
  );
  const {activeCampaign, activeDrop} = snapshot;
  const needsAttention = account.reconnectRequired || account.browserRenewal?.message;
  const identity = renderAccountOverview(account, true, snapshot.sessionHealth);
  const expanded = activeCampaign && ui.collapsedWatchId !== activeCampaign.id;
  return `
    <div class="page-stack">
      ${snapshot.error && snapshot.error !== account.browserRenewal?.message ? renderError(snapshot.error) : ""}
      ${needsAttention ? identity : ""}
      ${snapshot.claimIssue ? renderError(snapshot.claimIssue) : ""}
      ${snapshot.inventoryStatus && !snapshot.inventoryComplete ? '<p class="field-hint" role="status">Inventory incomplete. Older rewards are shown for reference.</p>' : ""}
      <div class="overview-layout">
        <div class="page-stack">
          <section class="soft-card section-card watch-panel" aria-labelledby="watchHeading">
            <div class="section-head">
              <h2 id="watchHeading">${ui.preview || ui.connected ? "Now watching" : "Last known progress"}</h2>
              <span class="head-meta">Updated ${esc(formatTime(snapshot.lastUpdate))}</span>
            </div>
            ${snapshot.progressStatusDetail ? `<p class="watch-notice" role="status">${esc(snapshot.progressStatusDetail)}</p>` : ""}
            ${activeCampaign && activeDrop
              ? renderWatchCard(activeCampaign, activeDrop, snapshot.currentChannel, snapshot.channels, snapshot.channelSearchInProgress, snapshot.progressStatus)
                + `<div class="watch-drops">
                  <button class="disclosure" type="button" data-action="toggle-watch-drops" aria-expanded="${expanded}" aria-controls="activeCampaignDrops">
                    Campaign drops <span>${esc(activeCampaign.claimedDrops)} of ${esc(activeCampaign.totalDrops)} claimed</span>${chevronIcon()}
                  </button>
                  <div id="activeCampaignDrops" ${expanded ? "" : "hidden"}>${expanded ? renderDropList(activeCampaign, "watchDropList") : ""}</div>
                </div>`
              : renderEmptyWatch(snapshot)}
            ${snapshot.currentTask ? `<p class="watch-task">${esc(snapshot.currentTask)}</p>` : ""}
          </section>
          <section class="soft-card section-card queue-panel" aria-labelledby="queueHeading">
            <div class="section-head">
              <h2 id="queueHeading">Up next</h2>
              <button class="tiny-button" data-view="campaigns" type="button">Manage campaigns</button>
            </div>
            <p class="field-hint">In priority order. The miner checks for live channels before switching.</p>
            ${renderQueue(snapshot, data.settings.allowedRewardTypes)}
          </section>
        </div>
        <div class="page-stack">
          <div class="soft-card session-panel">
            ${needsAttention ? "" : identity}
            <dl class="session-stats" aria-label="Session totals">
              ${renderStat("Claimed this session", snapshot.dropsClaimedThisSession, dropletIcon(), "history")}
              ${renderStat("Active campaigns", snapshot.activeCampaignCount, bloomIcon(), "campaigns")}
              ${renderStat("Ready to claim", claimable, giftIcon())}
            </dl>
            <p class="field-hint">${campaigns.length} loaded ${snapshot.inventorySource === "twitch_public_catalog" ? "from Twitch and the public catalog" : "from Twitch"}.${snapshot.claimIssue ? " Claims paused." : claimable ? " Awaiting confirmation." : ""}</p>
          </div>
          <section class="soft-card section-card activity-panel" aria-labelledby="recentHeading">
            <div class="section-head">
              <h2 id="recentHeading">Recent activity</h2>
              <button class="tiny-button" data-view="activity" type="button">See all</button>
            </div>
            ${renderTimeline(snapshot.activity.slice(-6).reverse(), true)}
          </section>
        </div>
      </div>
    </div>`;
}

function renderAccountOverview(account, showSettings = true, health) {
  if (!account.authenticated) return "";
  const username = typeof account.username === "string" ? account.username.trim() : "";
  const identity = username ? `@${username}` : "Twitch account";
  const initials = username ? Array.from(username).slice(0, 2).join("").toUpperCase() : "TW";
  const details = [account.userId ? `ID ${account.userId}` : "Username unavailable",
    account.method === "android_tv" ? "Experimental Android TV" : account.method === "browser" ? "Browser sign-in" : account.method === "device" ? "Device sign-in" : null]
    .filter(Boolean).join(" · ");
  return `<section class="account-overview" aria-label="Signed-in Twitch account">
    <span class="account-avatar" aria-hidden="true">${esc(initials)}</span>
    <div class="account-identity"><h2>${esc(identity)}</h2>
      <p>${ui.preview ? "Preview account" : account.browserRenewal?.proofExpired ? "Saved Twitch account" : "Signed in to Twitch"}</p>
    </div>
    ${showSettings ? accountOverviewAction(account) : ""}
    <div class="account-details">
      <p>${esc(details)}</p>
      ${account.capabilities?.renewal === "refresh_token" ? `<p>${esc(account.statusText)}</p>` : ""}
      ${showSettings && health ? `<p>${esc(renewalLabel(health.renewalMode))}${health.validationIssue ? " · OAuth check pending" : health.renewing ? " · Renewing" : ""}</p>` : ""}
      ${account.browserRenewal?.message ? `<p class="watch-notice" role="status">${esc(account.browserRenewal.message)}${account.browserRenewal.retryAt ? ` Next attempt at ${esc(formatTime(account.browserRenewal.retryAt))}.` : ""}</p>` : ""}
    </div>
  </section>`;
}

function accountOverviewAction(account) {
  if (!account.reconnectRequired) return '<button class="tiny-button account-manage" data-view="settings" type="button">Account settings</button>';
  if (account.method === "android_tv") return '<button class="button button-primary" data-action="connect-tv" type="button">Request a new TV code</button>';
  return '<button class="button button-primary" data-action="connect" type="button">Reconnect Twitch</button>';
}

function renderWelcomeHero() {
  return `
    <section class="hero">
      <div class="hero-copy">
        <h2>Connect Twitch to <em>start farming.</em></h2>
        <p>Choose a dashboard login, a desktop helper or an experimental TV code. Your verified session stays encrypted on this server.</p>
        <div class="hero-actions">
          <button class="button button-primary" data-action="connect" type="button">${linkIcon()} Connect Twitch</button>
          <a class="button button-quiet" href="/?preview=active">Explore with preview data</a>
        </div>
      </div>
      <aside class="hero-aside" aria-label="How it works">
        <p class="hero-aside-title">How it works</p>
        <ol class="step-list">
          ${renderStep(1, "Connect Twitch", "Choose a login method and sign in on Twitch.")}
          ${renderStep(2, "Choose priorities", "Pin the games you want first, or let Auto Mode find useful work.")}
          ${renderStep(3, "Let it run", "Mining runs on the server. Settings shows how your sign-in method renews.")}
        </ol>
      </aside>
    </section>`;
}

function renderLoginOptions() {
  return `<section class="hero login-options">
    <div class="hero-copy">
      <div class="section-head">
        <h2 id="loginHeading" tabindex="-1">Choose how to connect</h2>
        ${ui.loginOptionsOpen ? '<button class="tiny-button" data-action="close-login-options" type="button">Back</button>' : ""}
      </div>
      <div class="login-method">
        <h3>In this dashboard</h3>
        <p>Sign in to Twitch in Docker for full web access. Chromium handles sign-in and automatic renewal.</p>
        ${ui.dashboardLoginAvailable ? '<a class="button button-primary" href="/browser-login.html">Open dashboard login</a>' : `
          <p class="field-hint">Enable the browser service on the Docker host to use dashboard login.</p>
          <code>docker compose -f compose.yaml -f compose.browser.yaml up --build -d</code>`}
      </div>
      <div class="login-method">
        <h3>Sign in with a code</h3>
        <p>Approve a one-time Twitch code${ui.dashboardLoginAvailable ? " in the Docker browser or" : ""} on another device. The server can renew your login after a restart using an encrypted refresh token.</p>
        <p class="field-hint">This uses experimental Android TV access and public campaign discovery. Earning and unattended renewal still need live verification.</p>
        <button class="button button-quiet" data-action="connect-tv" type="button">Get a TV sign-in code</button>
      </div>
      <div class="login-method">
        <h3>On your desktop</h3>
        <p>Use Chrome, Edge or Chromium in a temporary profile. Keep the helper running on your computer. Requires Node.js 22.4 or newer.</p>
        <button class="button button-quiet" data-action="connect-helper" type="button">Use desktop helper</button>
      </div>
    </div>
    <aside class="hero-aside">
      <p class="hero-aside-title">Your session</p>
      <ol class="step-list">
        ${renderStep(1, "Sign in on Twitch", "Complete password, email or two-factor verification in the selected browser.")}
        ${renderStep(2, "Verify Drops access", "The miner checks your account and Drops access before saving the session.")}
        ${renderStep(3, "Check renewal in Settings", "Session health shows whether Docker can renew after a restart. Reconnect the desktop helper after a server restart.")}
      </ol>
    </aside>
  </section>`;
}

function renderStep(index, title, detail) {
  return `<li class="step"><span class="step-index" aria-hidden="true">${index}</span><span><strong>${esc(title)}</strong><span>${esc(detail)}</span></span></li>`;
}

function renderTvRetryHero(account) {
  return `<section class="hero"><div class="hero-copy"><h2>Reconnect <em>Twitch.</em></h2><p>${esc(account.statusText || "Request a fresh TV code to continue.")}</p>
    <p>Experimental Android TV sign-in renews using an encrypted refresh token and does not need the browser service. Real-account earning and renewal remain experimental.</p>
    <div class="hero-actions"><button class="button button-primary" data-action="replace-code" type="button">Request a new TV code</button>
    <button class="button button-quiet" data-action="connect" type="button">Use browser login</button></div></div></section>`;
}

function renderLoginCodeHero(account) {
  const activationUrl = safeUrl(account.oauthUrl) || "https://www.twitch.tv/activate";
  const dockerApproval = account.method === "android_tv" && ui.dashboardLoginAvailable;
  return `
    <section class="hero">
      <div class="hero-copy">
        <h2>Approve this <em>device code.</em></h2>
        <p>${dockerApproval ? "Open the approval browser to enter this code in Docker. It uses Firefox first, with Chromium available if Firefox cannot start." : "Open Twitch activation and enter the code shown here."} This page updates when Twitch confirms your approval.</p>
        <div class="hero-actions">
          ${dockerApproval ? '<button class="button button-primary" data-action="open-approval" type="button">Open approval browser</button>' : ""}
          <a class="button ${dockerApproval ? "button-quiet" : "button-primary"}" href="${attr(activationUrl)}" target="_blank" rel="noopener noreferrer">Open Twitch activation</a>
          <button class="button button-quiet" data-action="replace-code" type="button">${account.method === "android_tv" ? "Request a new TV code" : "Request a new code"}</button>
          ${account.method === "android_tv" ? '<button class="button button-quiet" data-action="connect" type="button">Use browser login</button>' : ""}
        </div>
      </div>
      <aside class="hero-aside" aria-label="Device code">
        <p class="hero-aside-title">Your device code</p>
        <div class="code-display">
          <strong>${esc(account.oauthCode)}</strong>
          <button class="tiny-button" type="button" data-action="copy-code" data-code="${attr(account.oauthCode)}">Copy code</button>
          <small>${account.expiresAt ? `Expires ${esc(formatTime(account.expiresAt))}` : "Enter it on twitch.tv/activate"}</small>
        </div>
      </aside>
    </section>`;
}

function renderBrowserLoginHero(account) {
  return `<section class="hero">
    <div class="hero-copy">
      <h2>Pair your <em>login helper.</em></h2>
      <p>On your desktop, download the helper and run <code>node login-helper.mjs</code> with <a href="https://nodejs.org/en/download" target="_blank" rel="noopener noreferrer">Node.js 22.4 or newer</a>. Enter this dashboard’s address and the pairing code. Sign in to Twitch in the new browser, then close that browser’s windows.</p>
      <p>Keep the helper running for renewal. Your everyday browser profile is untouched.</p>
      <div class="hero-actions">
        <a class="button button-primary" href="/login-helper.mjs" download="login-helper.mjs">Download login helper</a>
        <button class="button button-quiet" data-action="connect-helper" type="button">New pairing code</button>
        <button class="button button-quiet" data-action="connect" type="button">Other login options</button>
      </div>
    </div>
    <aside class="hero-aside" aria-label="Helper pairing code">
      <p class="hero-aside-title">Pairing code</p>
      <div class="code-display pairing-code"><strong>${esc(account.oauthCode)}</strong>
        <button class="tiny-button" type="button" data-action="copy-code" data-code="${attr(account.oauthCode)}">Copy code</button>
        <small>${account.expiresAt ? `Connect before ${esc(formatTime(account.expiresAt))}` : "Enter this in the helper"}</small>
      </div>
    </aside>
  </section>`;
}

function renderLoginPreparingHero(account = {}) {
  if (account.method === "android_tv" && account.state === "renewing") return `<section class="hero"><div class="hero-copy">
    <h2>Renewing your <em>TV sign-in.</em></h2>
    <p role="status">${esc(account.statusText)}.</p><p>The server will reload your inventory when Twitch renews this experimental TV session.</p>
    <button class="button button-quiet" data-action="connect" type="button">Use browser login</button></div></section>`;
  if (account.method === "android_tv" && account.state === "verifying") return `<section class="hero"><div class="hero-copy">
    <h2>Twitch approved <em>your code.</em></h2>
    <p role="status">${esc(account.statusText)}.${account.verificationExpiresAt ? ` Verification ends by ${esc(formatTime(account.verificationExpiresAt))}.` : ""}</p><p>Your experimental TV session will be saved once Twitch confirms your account and Drops inventory. You can close the activation tab.</p>
    <button class="button button-quiet" data-action="connect" type="button">Use browser login</button></div></section>`;
  if (account.method === "android_tv") return `<section class="hero" aria-busy="true"><div class="hero-copy">
    <h2>Connecting <em>Twitch.</em></h2>
    <p>${esc(account.statusText || "Preparing a TV activation code")}. Account inventory must validate before this session is saved.</p>
    <p>Experimental TV renewal needs no browser service. Public discovery coverage is separate from account access and earning.</p>
    <div class="hero-actions"><button class="button button-quiet" data-action="replace-code" type="button">Request a new TV code</button><button class="button button-quiet" data-action="connect" type="button">Use browser login</button></div>
    </div></section>`;
  if (account.method === "dashboard") return `<section class="hero"><div class="hero-copy">
    <h2>Continue in the <em>login browser.</em></h2>
    <p>Complete Twitch verification in the Docker browser, then select Finish sign-in. No desktop helper is needed.</p>
    <div class="hero-actions"><a class="button button-primary" href="/browser-login.html">Open login browser</a><button class="button button-quiet" data-action="connect" type="button">Other login options</button></div>
    </div><aside class="hero-aside"><p>The login page shows browser startup, verification, and any errors. Your session is saved only after the miner verifies Drops access.</p></aside></section>`;
  if (account.method === "browser" && account.state === "loginrequired" && !account.oauthCode) return `<section class="hero"><div class="hero-copy">
    <h2>Finish signing in on your desktop.</h2>
    <p>Your helper is paired. Close the Twitch browser when you’re signed in. Keep the helper running while it verifies access.</p></div></section>`;
  if (account.method === "browser") return `<section class="hero" aria-busy="true">
    <div class="hero-copy"><h2>Verifying your <em>Twitch session.</em></h2>
      <p>The server is checking your account and Drops access. Keep your selected login browser service or helper running.</p>
      <div class="hero-actions"><button class="button button-quiet" data-action="connect" type="button">Restart pairing</button></div>
    </div><aside class="hero-aside"><div class="spinner-block"><span class="spinner" aria-hidden="true"></span><span>Verifying with Twitch…</span></div></aside>
  </section>`;
  return `
    <section class="hero" aria-busy="true">
      <div class="hero-copy">
        <h2>Preparing your <em>device code.</em></h2>
        <p>The local miner is asking Twitch for a one-time activation code. You can leave this page open.</p>
        <div class="hero-actions">
          <button class="button button-primary" type="button" disabled>${refreshIcon()} Preparing code…</button>
        </div>
      </div>
      <aside class="hero-aside" aria-label="Login status">
        <p class="hero-aside-title">Status</p>
        <div class="spinner-block"><span class="spinner" aria-hidden="true"></span><span>Waiting for Twitch to issue a device code…</span></div>
      </aside>
    </section>`;
}

function progressEstimate(drop, status) {
  if (!ui.preview && !ui.connected) return "Offline · Waiting for an update";
  if (drop.progressKnown === false) return "Awaiting Twitch progress";
  if (status !== "confirmed" || drop.stale) return "Last confirmed progress; earning not confirmed";
  return `${drop.remainingMinutes}m left · Est. finish ${formatEta(drop.remainingMinutes)}`;
}

function renderWatchCard(campaign, drop, channel, channels = [], channelSearchInProgress = false, progressStatus) {
  const known = drop.progressKnown !== false;
  const progress = percent(drop.progress);
  const campaignUrl = safeTwitchUrl(campaign.campaignUrl);
  const channelUrl = channel ? twitchChannelUrl(channel.login || channel.name) : null;
  const dropName = campaignUrl
    ? `<a class="active-drop-link" href="${attr(campaignUrl)}" target="_blank" rel="noopener noreferrer" aria-label="Open ${attr(drop.name)} drop campaign on Twitch">${esc(drop.name)}${externalIcon()}</a>`
    : esc(drop.name);
  const searching = channelSearchInProgress || ui.channelPickerLoading;
  const alternatives = channels.filter((candidate) =>
    candidate && Number.isSafeInteger(candidate.id) && candidate.id > 0 && candidate.online &&
    candidate.dropsEnabled && (!channel || candidate.id !== channel.id),
  );
  return `
    <div class="watch-card">
      ${renderArt(campaign)}
      <div class="watch-meta">
        <div class="watch-title">
          <h3>${dropName}</h3>
          ${known ? `<strong class="watch-percent">${progress}%</strong>` : ""}
        </div>
        <p>${esc(campaign.gameName)} · ${renderCampaignLink(campaign)}</p>
      </div>
      <div class="watch-progress">
        ${known ? `<progress class="progress-track" max="100" value="${progress}" aria-label="${progress}% watched"></progress>` : ""}
        <div class="progress-line">
          <span>${known ? `${esc(drop.currentMinutes)} of ${esc(drop.requiredMinutes)} min` : `Progress unknown · ${esc(drop.requiredMinutes)} min target`}</span>
          <span>${esc(progressEstimate(drop, channel?.online && !campaign.stale ? progressStatus : null))}</span>
        </div>
      </div>
    </div>
    ${channel ? `<div class="watch-channel">
      <div class="channel-details">
        ${channel.online && (ui.preview || ui.connected) ? '<span class="live-label">Live</span>' : ""}
        ${channelUrl ? `<a href="${attr(channelUrl)}" target="_blank" rel="noopener noreferrer" aria-label="Open ${attr(channel.name)} on Twitch">@${esc(channel.name)}${externalIcon()}</a>` : `<strong>@${esc(channel.name)}</strong>`}
        ${channel.viewers != null ? `<span>${esc(formatViewers(channel.viewers))} viewers</span>` : ""}
      </div>
      <button class="tiny-button" data-action="find-channel" type="button" aria-expanded="${ui.channelPickerOpen}" aria-controls="channelPicker">
        ${switchIcon()}${ui.channelPickerOpen ? "Close channels" : "Switch channel"}
      </button>
    </div>
    ${ui.channelPickerOpen ? renderChannelPicker(alternatives, searching) : '<div id="channelPicker" hidden></div>'}` : ""}`;
}

function renderChannelPicker(channels, searching) {
  return `
    <div class="channel-picker" id="channelPicker" role="group" aria-label="Compatible live channels">
      <div class="channel-picker-head">
        <strong>Compatible live channels</strong>
        ${ui.preview ? "" : `<button type="button" class="tiny-button" data-action="refresh-channels" aria-disabled="${searching}">${refreshIcon()} Refresh channel list</button>`}
      </div>
      <p class="field-hint" role="status">${searching ? "Finding compatible live channels…" : channels.length ? `${channels.length} alternative${channels.length === 1 ? "" : "s"} available` : "No live alternatives found"}</p>
      ${searching ? "" : channels.length ? `
        <div class="channel-options">
          ${channels.map((candidate) => `
            <button class="channel-option" type="button" data-action="select-channel" data-id="${attr(candidate.id)}">
              <span>@${esc(candidate.name)}</span>
              <small>${candidate.viewers == null ? "Live with Drops" : `${formatViewers(candidate.viewers)} viewers`}</small>
            </button>`).join("")}
        </div>` : '<p class="channel-picker-empty">The current channel stays active. Try again after more Drops-enabled streams go live.</p>'}
    </div>`;
}

function renderEmptyWatch(snapshot) {
  const active = snapshot.miningActive;
  if (snapshot.account.browserRenewal?.proofExpired) {
    return `<div class="empty-state"><div>${emptyIcon()}<h3>${active ? "Watching is paused" : "The miner is stopped"}</h3>
      <p>${active ? "Watching will resume when browser access is verified. You can still stop the miner." : "Your saved games and exclusions are available while the browser reconnects."}</p></div></div>`;
  }
  if (snapshot.miningRequested && !active) {
    return `<div class="empty-state"><div>${emptyIcon()}<h3>Mining requested</h3>
      <p>Waiting for the miner to start. You can cancel the request with Stop miner.</p></div></div>`;
  }
  const hasCampaigns = snapshot.campaigns.length > 0;
  const title = active ? "Looking for work" : hasCampaigns ? "The miner is stopped" : "No campaigns loaded";
  const detail = active
    ? "The miner is selecting a campaign and a compatible live channel."
    : hasCampaigns
      ? "Start the miner to begin watching the highest-priority campaign."
      : "Refresh the inventory to load eligible campaigns from Twitch.";
  const action = active
    ? ""
    : hasCampaigns
      ? `<button class="button button-primary" data-action="start" type="button">${playIcon()} Start miner</button>`
      : `<button class="button button-quiet" data-action="refresh" type="button">${refreshIcon()} Refresh inventory</button>`;
  return `
    <div class="empty-state">
      <div>${emptyIcon()}<h3>${title}</h3><p>${detail}</p>${action ? `<div class="empty-actions">${action}</div>` : ""}</div>
    </div>`;
}

function queueExplanation(estimate) {
  const minutes = estimate.minutes == null ? "Time unknown" : `${estimate.minutes} min remaining`;
  const margin = estimate.marginSeconds == null ? "Margin unknown" : estimate.marginSeconds < 0
    ? "May miss deadline" : `${Math.floor(estimate.marginSeconds / 60)} min to spare`;
  return [estimate.reason, minutes, margin, estimate.pendingPrerequisite ? "Prerequisite claim needed" : ""].filter(Boolean).join(" · ");
}

function renderQueue(snapshot, allowedTypes = []) {
  const byId = new Map(snapshot.campaigns.map((campaign) => [campaign.id, campaign]));
  const queue = (snapshot.selectionPreview || []).map((id) => byId.get(id)).filter(Boolean);
  if (!queue.length) {
    return `<div class="empty-state is-short"><div>${emptyIcon()}<h3>Nothing queued</h3><p>${snapshot.campaigns.length ? "Pin a game on the Campaigns page to shape what runs next." : "Campaigns appear here after the inventory loads."}</p></div></div>`;
  }
  return `
    <ol class="queue-list">
      ${queue.map((campaign, index) => {
        const drop = campaign.drops.find((item) => item.id === campaign.nextDropId);
        const rewards = drop?.rewards || [];
        const wanted = rewards.filter((reward) => !allowedTypes.length || allowedTypes.includes((reward.type || "UNKNOWN").trim().toUpperCase()));
        const choices = wanted.length ? wanted : rewards;
        const reward = choices.find((item) => safeUrl(item.imageUrl)) || choices[0];
        const known = drop && drop.progressKnown !== false && Number.isSafeInteger(drop.currentMinutes) && drop.currentMinutes >= 0;
        return `
        <li class="queue-item">
          <span class="queue-index" aria-hidden="true">${index + 1}</span>
          ${renderArt(campaign, reward?.imageUrl)}
          <div class="queue-copy">
            <strong>${esc(reward?.name || drop?.name || campaign.gameName)}</strong>
            ${drop ? `<span>${esc(campaign.gameName)}${reward?.name && reward.name !== drop.name ? ` · ${esc(drop.name)}` : ""}</span>` : ""}
            ${renderCampaignLink(campaign)}
          </div>
          <div class="queue-progress">
            ${drop ? `<span>${known ? `${esc(drop.currentMinutes)} of ${esc(drop.requiredMinutes)} min` : `Progress unknown · ${esc(drop.requiredMinutes)} min target`}</span>` : ""}
            ${known ? `<progress class="progress-track" max="${attr(drop.requiredMinutes)}" value="${attr(drop.currentMinutes)}" aria-label="Confirmed watch minutes for ${attr(drop.name)}"></progress>` : ""}
            <div class="campaign-tags">
              ${campaign.priorityIndex >= 0 ? `<span class="priority-chip">Priority ${campaign.priorityIndex + 1}</span>` : '<span class="soft-chip">Auto Mode</span>'}
              ${renderCampaignStatusChip(campaign)}
            </div>
          </div>
          ${campaign.queueEstimate ? `<p class="queue-estimate">${esc(queueExplanation(campaign.queueEstimate))}</p>` : ""}
        </li>`;
      }).join("")}
    </ol>`;
}

/* Campaigns --------------------------------------------------------------- */

function renderPriorityPanel(data) {
  const priorities = data.settings.selectedGamePriority;
  const summary = priorities.length
    ? `${priorities.length} saved · ${priorities.slice(0, 3).join(" → ")}${priorities.length > 3 ? ` +${priorities.length - 3} more` : ""}`
    : "Auto Mode chooses your games. Pin a favorite to put it first.";
  return `<section class="soft-card section-card priority-panel">
    <div class="section-head">
      <div>
        <h2>Game &amp; category priorities</h2>
        <p>${ui.prioritiesExpanded ? "Save a game once. Future campaigns inherit its place in this list." : esc(summary)}</p>
      </div>
      <button class="tiny-button is-accent" type="button" data-action="toggle-priority-panel" aria-expanded="${ui.prioritiesExpanded}" aria-controls="priorityEditor">
        ${ui.prioritiesExpanded ? "Collapse" : "Manage order"}${chevronIcon()}
      </button>
    </div>
    <div id="priorityEditor" ${ui.prioritiesExpanded ? "" : "hidden"}>${ui.prioritiesExpanded ? renderGamePriorities(data) : ""}</div>
  </section>`;
}

function renderCategoryMatches(data) {
  const priorities = data.settings.selectedGamePriority;
  const campaigns = data.snapshot.campaigns;
  const query = ui.gameSearch.trim();
  const remote = ui.gameScope === "twitch";
  const key = (name) => name.toLowerCase();
  const known = new Map();
  if (!remote && query.length >= 2) {
    campaigns.filter((c) => ui.gameScope === "all" || (ui.gameScope === "linked" ? c.linked : c.active && !c.excluded))
      .forEach((c) => known.set(key(c.gameName), c.gameName));
    if (ui.gameScope === "all") priorities.forEach((name) => known.set(key(name), name));
  }
  const matches = remote ? ui.gameResults.map((category) => category.name) : query.length >= 2 ? [...known.values()].filter((name) => key(name).includes(key(query)))
    .sort((a, b) => a.localeCompare(b)) : [];
  const resultLimit = remote ? query.length >= 4 ? 50 : 12 : 8;
  const resultMessage = remote
    ? ui.gameSearchLoading ? "Searching Twitch…"
      : ui.gameSearchError || (ui.gameResultQuery && ui.gameResultQuery === query
        ? matches.length ? query.length < 4
          ? `${matches.length} Twitch categories. Use 4+ characters to browse all matches.`
          : `${matches.length} ${matches.length === 1 ? "category" : "categories"} on page ${ui.gamePage + 1}. ${ui.gameNextCursor ? "More matches available." : "End of results."}`
          : ui.gamePage ? "No more categories on this page. Go back or refine your search." : "No Twitch categories found. Try a shorter or different name."
        : "No Twitch login or active campaign required. Results are cached for 5 minutes.")
    : matches.length ? `${Math.min(8, matches.length)} of ${matches.length} matches` : "No matches in this search scope. You can still save the exact name above.";
  const saved = priorities.some((name) => key(name) === key(query));
  const full = priorities.length >= 500;
  return `
          ${remote ? `<button class="button button-primary" type="submit" form="gamePriorityForm" ${query.length < 2 || query.length > 100 || ui.gameSearchLoading ? "disabled" : ""}>${ui.gameSearchLoading ? "Searching Twitch…" : "Search Twitch"}</button>`
            : `<button class="button button-primary" type="submit" form="gamePriorityForm" ${!query || saved || full ? "disabled" : ""}>${saved ? "Already prioritized" : full ? "500-game limit reached" : "Save category at end"}</button>`}
        ${remote || query.length >= 2 ? `<div class="game-results" data-page-key="${attr(`${ui.gameScope}:${ui.gameResultQuery}:${ui.gamePage}`)}" aria-label="Matching categories" aria-busy="${remote && ui.gameSearchLoading}"><p class="field-hint ${ui.gameSearchError ? "search-error" : ""}" role="status">${esc(resultMessage)}</p>${matches.slice(0, resultLimit).map((name) => {
          const index = priorities.findIndex((game) => key(game) === key(name));
          const hasCampaign = campaigns.some((campaign) => key(campaign.gameName) === key(name));
          return `<button class="game-result" type="button" data-action="add-priority" data-game="${attr(name)}" ${index >= 0 || full ? "disabled" : ""}><span>${esc(name)}${remote ? `<small>${hasCampaign ? "Campaign loaded" : "No campaign loaded"}</small>` : ""}</span><span>${index >= 0 ? `#${index + 1} saved` : full ? "List full" : "+ Add"}</span></button>`;
        }).join("")}</div>` : ""}
        ${remote && query.length >= 4 && ui.gameResultQuery === query && (ui.gamePage > 0 || ui.gameNextCursor) ? `<nav class="pagination" aria-label="Category search pages"><button class="tiny-button" type="button" data-action="category-page" data-offset="-1" ${ui.gamePage === 0 || ui.gameSearchLoading ? "disabled" : ""}>Previous</button><span>Page ${ui.gamePage + 1}</span><button class="tiny-button" type="button" data-action="category-page" data-offset="1" ${!ui.gameNextCursor || ui.gameSearchLoading ? "disabled" : ""}>Next</button></nav>` : ""}`;
}

function renderGamePriorities(data) {
  const priorities = data.settings.selectedGamePriority;
  const campaigns = data.snapshot.campaigns;
  const remote = ui.gameScope === "twitch";
  const key = (name) => name.toLowerCase();
  return `<div class="priority-layout">
      <div class="priority-discovery">
        <form id="gamePriorityForm" class="priority-form">
          <label for="gameSearch">Find or add a category</label>
          <div class="search-field">${searchIcon()}<input id="gameSearch" type="search" maxlength="${remote ? 100 : 200}" autocomplete="off" placeholder="${remote ? "Search games on Twitch" : "Exact Twitch category name"}" aria-describedby="gameSearchHint" value="${attr(ui.gameSearch)}"></div>
          <label class="sort-control" for="gameScope">Search within <select id="gameScope"><option value="twitch" ${remote ? "selected" : ""}>All Twitch categories</option><option value="all" ${ui.gameScope === "all" ? "selected" : ""}>Loaded & saved games</option><option value="active" ${ui.gameScope === "active" ? "selected" : ""}>Active campaigns</option><option value="linked" ${ui.gameScope === "linked" ? "selected" : ""}>Linked campaigns</option></select></label>
          <p class="field-hint" id="gameSearchHint">${remote ? "Enter at least 2 characters for up to 12 matches. With 4 or more, browse all matches in pages of 50." : "Type 2+ characters to search up to 8 local matches, or save an exact Twitch category name manually."}</p>
        </form>
        <div id="gameMatches">${renderCategoryMatches(data)}</div>
      </div>
      <div class="priority-order">
        <div class="priority-list-head"><strong>First available game wins</strong>${priorities.length ? '<button class="tiny-button" data-action="clear-priorities" type="button">Clear all</button>' : ""}</div>
        ${priorities.length ? `<ol class="priority-list">${priorities.map((name, index) => {
          const matching = campaigns.filter((c) => key(c.gameName) === key(name));
          const active = matching.filter((c) => c.active && !c.excluded && c.claimedDrops < c.totalDrops);
          const status = active.length ? `${active.length} active campaign${active.length === 1 ? "" : "s"}`
            : matching.some((c) => c.upcoming && !c.excluded) ? "Upcoming campaign"
            : matching.length && matching.every((c) => c.excluded) ? "Campaigns excluded"
            : "Waiting for a campaign";
          return `<li class="priority-row"><label class="priority-position"><span class="sr-only">Priority position for ${esc(name)}</span><input id="priorityPosition-${attr(encodeURIComponent(name))}" type="number" inputmode="numeric" min="1" max="${priorities.length}" value="${index + 1}" data-priority-game="${attr(name)}"></label><div class="priority-copy"><strong>${esc(name)}</strong><span class="${active.length ? "priority-available" : ""}">${status}</span></div><div class="priority-controls"><button class="tiny-button" type="button" data-action="move-priority" data-game="${attr(name)}" data-offset="-1" ${index === 0 ? "disabled" : ""} aria-label="Move ${attr(name)} earlier">${moveIcon()}</button><button class="tiny-button" type="button" data-action="move-priority" data-game="${attr(name)}" data-offset="1" ${index === priorities.length - 1 ? "disabled" : ""} aria-label="Move ${attr(name)} later">${moveIcon()}</button><button class="tiny-button" type="button" data-action="toggle-priority" data-game="${attr(name)}" aria-label="Remove ${attr(name)} priority">${closeIcon()}</button></div></li>`;
        }).join("")}</ol>` : '<div class="priority-empty"><strong>Auto Mode is choosing your games</strong><p>Add a favorite to put it first. You can change its position with the arrows or enter a rank.</p></div>'}
        <p class="field-hint priority-footnote">${data.settings.fallbackToOtherGames ? "When saved games have no eligible live work, the miner uses your Auto Mode order." : "Fallback is off. With priorities saved, the miner waits when those games have no eligible linked work."} Exclusions still apply. <button class="text-button" type="button" data-view="settings" data-id="timingHeading">Adjust fallback</button></p>
      </div>
    </div>
  `;
}

function matchesName(name, query) {
  return !!name && name.toLowerCase().includes(query);
}

function campaignMatch(campaign, query) {
  if (!query || matchesName(`${campaign.gameName} ${campaign.name}`, query)) return "";
  for (const drop of campaign.drops) {
    if (matchesName(drop.name, query)) return `Drop · ${drop.name}`;
    const reward = drop.rewards.find(item => matchesName(item.name, query));
    if (reward) return `Reward · ${reward.name}`;
  }
  return null;
}

function renderFilters(filters, selected, group, label) {
  return `<div class="filter-pills" role="group" aria-label="${attr(label)}">
    ${filters.map(([filter, text]) => `<button class="filter-pill" type="button" data-action="${attr(group)}-filter" data-filter="${attr(filter)}" aria-pressed="${selected === filter}">${esc(text)}</button>`).join("")}
  </div>`;
}

function renderCampaignMatches(snapshot) {
  const {campaigns, account} = snapshot;
  const tv = account.capabilities?.discovery === "twitch_public_catalog";
  const query = ui.campaignSearch.trim().toLowerCase();
  const filtered = campaigns.filter((campaign) => {
    if (campaignMatch(campaign, query) === null) return false;
    const matchesFilter = ui.campaignFilter === "all"
      || (ui.campaignFilter === "active" && campaign.active && !campaign.excluded)
      || (ui.campaignFilter === "upcoming" && campaign.upcoming && !campaign.excluded)
      || (ui.campaignFilter === "linked" && campaign.linked)
      || (ui.campaignFilter === "unlinked" && campaign.linkStatusKnown && !campaign.linked)
      || (tv && ["account_inventory", "public_catalog"].includes(ui.campaignFilter) && campaign.discoverySource === ui.campaignFilter)
      || (ui.campaignFilter === "priority" && campaign.priorityIndex >= 0)
      || (ui.campaignFilter === "excluded" && campaign.excluded);
    return matchesFilter;
  }).sort((a, b) => {
    const ending = (c) => c.active && c.endsAt ? Date.parse(c.endsAt) || Infinity : Infinity;
    const rank = (c) => c.priorityIndex < 0 ? Infinity : c.priorityIndex;
    const order = ui.campaignSort === "ending" ? ending(a) - ending(b)
      : ui.campaignSort === "priority" ? rank(a) - rank(b) : 0;
    return order || a.gameName.localeCompare(b.gameName) || a.name.localeCompare(b.name);
  });
  const pageCount = Math.max(1, Math.ceil(filtered.length / 24));
  ui.campaignPage = Math.min(ui.campaignPage, pageCount - 1);
  const visible = filtered.slice(ui.campaignPage * 24, (ui.campaignPage + 1) * 24);
  return `
        <div class="section-head result-summary">
          <h2 id="campaignResults" tabindex="-1" aria-live="polite">${filtered.length === campaigns.length ? `${campaigns.length} campaign${campaigns.length === 1 ? "" : "s"}` : `${filtered.length} of ${campaigns.length} campaigns`}${pageCount > 1 ? ` · Page ${ui.campaignPage + 1} of ${pageCount}` : ""}</h2>
          ${query || ui.campaignFilter !== "all" ? '<button type="button" class="text-button" data-action="clear-campaign">Clear filters</button>' : ""}
        </div>
        ${filtered.length ? `<div class="campaign-list">${visible.map(campaign => renderCampaignRow(campaign, campaignMatch(campaign, query))).join("")}</div>` : renderFilteredEmpty(campaigns.length, snapshot)}
        ${renderPagination("campaign", ui.campaignPage, pageCount)}`;
}

function renderCampaigns(data) {
  const tv = data.snapshot.account.capabilities?.discovery === "twitch_public_catalog";
  if (!tv && ["account_inventory", "public_catalog"].includes(ui.campaignFilter)) ui.campaignFilter = "all";
  const filters = [["all", "All"], ["active", "Active"], ["upcoming", "Upcoming"], ["linked", "Linked"], ["unlinked", "Unlinked"], ["priority", "Priority"], ["excluded", "Excluded"]];
  if (tv) filters.splice(1, 0, ["account_inventory", "In my inventory"], ["public_catalog", "Catalog discoveries"]);

  return `
    <div class="page-stack">
      ${data.snapshot.error ? renderError(data.snapshot.error) : ""}
      ${tv ? `<p class="field-hint">Twitch supplies your inventory and progress. SunkwiBOT lists other campaigns to explore.
        ${data.snapshot.catalogUpdatedAt ? `Last public catalog scan ${esc(formatDateTime(data.snapshot.catalogUpdatedAt))}.` : "Waiting for the first public catalog scan."}</p>` : ""}
      ${data.snapshot.inventoryStatus ? `<p class="field-hint" role="status">${esc(data.snapshot.inventoryStatus)}</p>` : ""}
      ${renderPriorityPanel(data)}
      <div class="campaign-layout">
      <section class="soft-card section-card campaign-results" aria-label="Drop campaigns">
        <div class="toolbar">
          <label class="search-field">
            ${searchIcon()}
            <span class="sr-only">Search campaigns</span>
            <input id="campaignSearch" type="search" autocomplete="off" placeholder="Game, campaign, drop or reward" value="${attr(ui.campaignSearch)}">
          </label>
          <label class="sort-control">Sort <select id="campaignSort">${[["priority", "Game priority"], ["ending", "Ending soon"], ["name", "Game name"]].map(([value, label]) => `<option value="${value}" ${ui.campaignSort === value ? "selected" : ""}>${label}</option>`).join("")}</select></label>
        </div>
        ${renderFilters(filters, ui.campaignFilter, "campaign", "Campaign filters")}
        <div id="campaignMatches">${renderCampaignMatches(data.snapshot)}</div>
      </section>
      ${renderRewardCampaigns(data.snapshot)}
      </div>
    </div>`;
}

function renderPagination(group, page, pages) {
  if (pages < 2) return "";
  return `<div class="pagination">
    <button class="tiny-button" type="button" data-action="${attr(group)}-page" data-offset="-1" ${page === 0 ? "disabled" : ""}>Previous</button>
    <span role="status">Page ${page + 1} of ${pages}</span>
    <button class="tiny-button" type="button" data-action="${attr(group)}-page" data-offset="1" ${page === pages - 1 ? "disabled" : ""}>Next</button>
  </div>`;
}

function renderRewardCampaigns(snapshot) {
  const now = Date.now();
  const campaigns = (snapshot.rewardCampaigns || []).filter((campaign) =>
    Date.parse(campaign.startsAt) <= now && Date.parse(campaign.endsAt) > now
  ).sort((a, b) => Date.parse(a.endsAt) - Date.parse(b.endsAt) || a.name.localeCompare(b.name));
  const pageSize = 4;
  const pages = Math.max(1, Math.ceil(campaigns.length / pageSize));
  ui.rewardPage = Math.max(0, Math.min(ui.rewardPage, pages - 1));
  const authenticated = snapshot.account.authenticated;
  const loading = snapshot.phase === "loadinginventory";
  const available = snapshot.rewardCampaignsAvailable;
  const publicListing = snapshot.account.capabilities?.discovery === "twitch_public_catalog";
  const message = !authenticated ? "Connect Twitch to load available reward campaigns."
    : loading ? "Refreshing reward campaigns…"
    : snapshot.rewardCampaignsStatus === "not_checked" ? "Reward campaigns have not been checked yet."
    : publicListing && !available ? "The public reward listing is incomplete. Any saved listings are shown below."
    : !available ? "Reward campaigns are unavailable or incomplete. Refresh to retry; any previous details may be out of date."
    : !campaigns.length ? (publicListing ? "The public catalog lists no open reward campaigns." : "No open reward campaigns were returned for your account.")
    : "";
  return `<aside class="soft-card reward-panel" aria-labelledby="rewardCampaignHeading">
    <div class="reward-heading">
      <h2 id="rewardCampaignHeading" tabindex="-1">Open Reward Campaigns${authenticated && available ? ` <span class="reward-count">${campaigns.length}</span>` : ""}</h2>
      <button class="tiny-button" type="button" data-action="toggle-rewards" aria-label="${ui.rewardsExpanded ? "Hide" : "Show"} reward campaigns" aria-expanded="${ui.rewardsExpanded}" aria-controls="rewardCampaignList">${ui.rewardsExpanded ? "Hide" : "Show"}</button>
    </div>
    <p class="reward-note">${publicListing ? `Public listings from SunkwiBOT. Check Twitch for your eligibility and grant counts.${snapshot.rewardCatalogUpdatedAt ? ` Last scan ${esc(formatDateTime(snapshot.rewardCatalogUpdatedAt))}.` : ""}` : "View-only. No automatic mining or claiming."}</p>
    <div id="rewardCampaignList" ${ui.rewardsExpanded ? "" : "hidden"}>
    ${ui.rewardsExpanded ? `
      ${message ? `<p class="drop-empty" role="status">${message}</p>` : ""}
      ${authenticated && campaigns.length ? `<div class="reward-list">${campaigns.slice(ui.rewardPage * pageSize, (ui.rewardPage + 1) * pageSize).map(campaign => renderRewardRow(campaign, !publicListing)).join("")}</div>` : ""}
      ${authenticated && pages > 1 ? `<nav class="reward-pagination" aria-label="Reward campaign pages"><button class="tiny-button" type="button" data-action="reward-page" data-offset="-1" aria-label="Previous rewards" ${ui.rewardPage === 0 ? "disabled" : ""}>${arrowIcon()}</button><span role="status">${ui.rewardPage + 1} / ${pages}</span><button class="tiny-button" type="button" data-action="reward-page" data-offset="1" aria-label="Next rewards" ${ui.rewardPage === pages - 1 ? "disabled" : ""}>${arrowIcon()}</button></nav>` : ""}
      <a class="reward-twitch-link" href="https://www.twitch.tv/drops/campaigns" target="_blank" rel="noopener noreferrer">View on Twitch ${externalIcon()}<span class="sr-only"> (opens in a new tab)</span></a>
    ` : ""}</div>
  </aside>`;
}

function renderRewardRow(campaign, showGrantCounts) {
  const expanded = ui.expandedRewards.has(campaign.id);
  const detailsId = `reward-details-${cssId(campaign.id)}`;
  const names = campaign.rewardNames;
  const groups = campaign.rewardGroups || [];
  const earned = (group) => Number.isSafeInteger(group?.timesEarned) && group.timesEarned >= 0 ? group.timesEarned : "Unavailable";
  const singleGroup = groups.length === 1 ? groups[0] : null;
  const groupLabel = singleGroup && names.some((name) => !singleGroup.rewardNames.includes(name))
    ? singleGroup.rewardNames.join(", ") : "";
  return `<article class="reward-row">
    <h3>${esc(campaign.name)}</h3>
    <p class="reward-context">${esc([campaign.brand, campaign.gameName || "Across Twitch"].filter(Boolean).join(" · "))}</p>
    <p class="reward-preview">${names.length ? `${esc(names.slice(0, 2).join(", "))}${names.length > 2 ? ` · +${names.length - 2} more` : ""}` : "Reward details on Twitch"}</p>
    ${showGrantCounts && groups.length <= 1 ? `<p class="reward-context">Times earned · ${earned(singleGroup)}${groupLabel ? ` · ${esc(groupLabel)}` : ""}</p>` : ""}
    <div class="reward-row-footer"><span>Ends ${esc(formatRelative(campaign.endsAt))}</span><button class="text-button" type="button" data-action="toggle-reward-details" data-id="${attr(campaign.id)}" aria-label="${expanded ? "Hide" : "Show"} details for ${attr(campaign.name)}" aria-expanded="${expanded}" aria-controls="${detailsId}">${expanded ? "Less" : "Details"} ${chevronIcon()}</button></div>
    <div class="reward-details" id="${detailsId}" ${expanded ? "" : "hidden"}>
      ${campaign.summary ? `<p>${esc(campaign.summary)}</p>` : ""}
      ${names.length ? `<p><strong>Rewards:</strong> ${esc(names.join(", "))}</p>` : ""}
      ${showGrantCounts && groups.length > 1 ? `<strong>Times earned</strong><ul>${groups.map((group, index) =>
        `<li>${esc(group.rewardNames.join(", ") || `Reward group ${index + 1}`)} · ${earned(group)}</li>`).join("")}</ul>` : ""}
      <p class="reward-context">Check Twitch for full requirements and eligibility.</p>
    </div>
  </article>`;
}

function renderCampaignStatusChip(campaign) {
  if (campaign.stale) return '<span class="status-chip is-upcoming">Last known</span>';
  const statusClass = campaign.excluded ? "is-excluded" : campaign.active ? "is-live" : campaign.upcoming ? "is-upcoming" : campaign.expired ? "is-ended" : "is-unknown";
  const statusLabel = campaign.excluded ? "Excluded" : campaign.active ? "Active" : campaign.upcoming ? "Upcoming" : campaign.expired ? "Ended" : "Unknown";
  return `<span class="status-chip ${statusClass}">${statusLabel}</span>`;
}

function renderCampaignLink(campaign) {
  const url = safeTwitchUrl(campaign.campaignUrl);
  return url
    ? `<a class="campaign-link" href="${attr(url)}" target="_blank" rel="noopener noreferrer" aria-label="Open ${attr(campaign.name)} campaign on Twitch (opens in a new tab)"><span>${esc(campaign.name)}</span>${externalIcon()}</a>`
    : esc(campaign.name);
}

function renderCampaignRow(campaign, match) {
  const known = campaign.drops.every(drop => drop.progressKnown !== false);
  const priority = campaign.priorityIndex;
  const linkLabel = campaign.linkStatusKnown ? (campaign.linked ? "Linked" : "Unlinked") : "Link unknown";
  const source = {account_inventory: "In my inventory", public_catalog: "Public catalog", retained: "Previously seen"}[campaign.discoverySource];
  const progress = percent(campaign.progress);
  const expanded = ui.expandedCampaigns.has(campaign.id);
  const timing = campaign.active && campaign.endsAt
    ? `Ends ${formatRelative(campaign.endsAt)}`
    : campaign.upcoming && campaign.startsAt
      ? `Starts ${formatRelative(campaign.startsAt)}`
      : campaign.expired && campaign.endsAt
        ? `Ended ${formatDateTime(campaign.endsAt)}`
        : "";
  const linkUrl = !campaign.linked ? safeUrl(campaign.linkUrl) : null;
  const detailsId = `drops-${cssId(campaign.id)}`;
  return `
    <article class="campaign-row ${campaign.excluded ? "is-excluded" : ""}">
      ${renderArt(campaign)}
      <div class="campaign-copy">
        <div class="campaign-title"><h3>${esc(campaign.gameName)}</h3>${renderCampaignStatusChip(campaign)}</div>
        <p>${renderCampaignLink(campaign)}</p>
        ${match ? `<p class="match-label">${esc(match)}</p>` : ""}
        <div class="campaign-tags">
          ${priority >= 0 ? `<span class="priority-chip">Priority ${priority + 1}</span>` : ""}
          <span class="soft-chip">${linkLabel}</span>
          ${source ? `<span class="soft-chip is-plain">${esc(source)}</span>` : ""}
          ${timing ? `<span class="soft-chip is-plain">${esc(timing)}</span>` : ""}
        </div>
      </div>
      <div class="campaign-progress">
        ${known ? `<progress class="progress-track" max="100" value="${progress}" aria-label="${progress}% watched"></progress>` : ""}
        <div class="progress-line"><span>${known ? `${progress}% watched` : "Progress incomplete"}</span><span>${esc(campaign.claimedDrops)}/${esc(campaign.totalDrops)} claimed · ${known ? `${esc(campaign.remainingMinutes)}m left` : "Progress unknown"}</span></div>
      </div>
      <div class="campaign-actions">
        <button class="tiny-button ${priority >= 0 ? "" : "is-accent"}" type="button" data-action="toggle-priority" data-id="${attr(campaign.id)}" data-game="${attr(campaign.gameName)}">${priority >= 0 ? "Unpin" : "Pin game"}</button>
        <button class="tiny-button" type="button" data-action="toggle-exclusion" data-id="${attr(campaign.id)}" data-excluded="${campaign.excluded}">${campaign.excluded ? "Restore" : "Exclude"}</button>
        ${linkUrl ? `<a class="tiny-button" href="${attr(linkUrl)}" target="_blank" rel="noopener noreferrer">Link account ${externalIcon()}</a>` : ""}
        <button class="tiny-button drops-toggle" type="button" data-action="toggle-drops" data-id="${attr(campaign.id)}" aria-expanded="${expanded}" aria-controls="${detailsId}">${campaign.drops.length} drop${campaign.drops.length === 1 ? "" : "s"}${chevronIcon()}</button>
      </div>
      ${expanded ? renderDropList(campaign, detailsId) : `<div id="${detailsId}" hidden></div>`}
    </article>`;
}

function renderDropList(campaign, id) {
  if (!campaign.drops.length) {
    return `<div class="drop-list" id="${attr(id)}"><p class="drop-empty">Twitch returned no drops for this campaign.</p></div>`;
  }
  return `
    <ul class="drop-list" id="${attr(id)}">
      ${campaign.drops.map((drop) => {
        const state = drop.stale ? ["is-waiting", "Last known"] : drop.awaitingAccountLink ? ["is-waiting", "Waiting for account link"]
          : drop.progressKnown === false ? ["is-waiting", "Progress unknown"]
          : drop.blockedReason && !drop.claimed ? ["is-waiting", "Blocked"]
          : drop.claimed ? ["is-claimed", "Claimed"]
          : drop.canClaim ? ["is-ready", "Ready to claim"]
          : drop.currentMinutes > 0 ? ["is-progress", "In progress"] : ["is-waiting", "Not started"];
        const rewards = drop.rewards.map((reward) => reward.name).filter(Boolean);
        return `
          <li class="drop-item">
            <div class="drop-copy">
              <strong>${esc(drop.name)}</strong>
              <span>${rewards.length ? esc(rewards.join(", ")) : "Reward details unavailable"}</span>
              ${drop.blockedReason ? `<span>${esc(drop.blockedReason)}</span>` : ""}
            </div>
            <span class="drop-time">${drop.progressKnown === false ? "?" : drop.currentMinutes}/${drop.requiredMinutes} min</span>
            <span class="status-chip ${state[0]}">${state[1]}</span>
          </li>`;
      }).join("")}
    </ul>`;
}

/* Activity ---------------------------------------------------------------- */

function historyKey(snapshot) {
  return JSON.stringify([snapshot.account.userId, snapshot.claimRevision, snapshot.claimIssue]);
}

function clearHistoryRetry() {
  if (ui.historyRetry != null) window.clearTimeout(ui.historyRetry);
  ui.historyRetry = null;
}

async function loadClaimHistory(attempt = 0) {
  const snapshot = ui.data?.snapshot;
  const account = snapshot?.account;
  if (!account?.authenticated) return;
  const key = historyKey(snapshot);
  if (ui.historyRequest && ui.historyRequested === key) return;
  clearHistoryRetry();
  ui.historyRequest?.abort();
  const request = ui.historyRequest = new AbortController();
  if (ui.historyAccount !== account.userId) ui.historyRecords = [];
  ui.historyAccount = account.userId;
  ui.historyRequested = key;
  const {claimRevision, claimIssue} = snapshot;
  ui.historyLoading = true;
  ui.historyError = null;
  render();
  const timeout = window.setTimeout(() => request.abort(), 12000);
  try {
    const response = ui.preview ? null : await fetch("/api/claims", {cache:"no-store", signal:request.signal});
    const body = response ? await response.json() : {records: ui.data.previewClaims || []};
    if (response && !response.ok) throw new Error(body.error || "History could not be loaded.");
    if (ui.historyRequest !== request || historyKey(ui.data.snapshot) !== key) return;
    if (request.signal.aborted) throw new Error("History request timed out.");
    if (!Array.isArray(body.records) || (body.userId && body.userId !== account.userId)) throw new Error("Account changed. Refresh history.");
    ui.historyRecords = body.records;
    ui.historyLoaded = key;
    ui.historyRevision = claimRevision;
    ui.historyIssue = claimIssue;
  } catch (error) {
    if (ui.historyRequest !== request || historyKey(ui.data.snapshot) !== key) return;
    ui.historyError = request.signal.aborted ? "History request timed out." : error.message;
    const delay = [2000, 10000, 30000][attempt];
    if (delay && ui.view === "history") ui.historyRetry = window.setTimeout(() => {
      ui.historyRetry = null;
      if (ui.view === "history" && ui.connected && ui.historyError && historyKey(ui.data.snapshot) === key)
        loadClaimHistory(attempt + 1);
    }, delay);
  } finally {
    window.clearTimeout(timeout);
    if (ui.historyRequest === request) {
      ui.historyRequest = null;
      ui.historyLoading = false;
      if (ui.view === "history") render();
    }
  }
}

function renderClaimMatches(rows) {
  const query = ui.historySearch.trim().toLowerCase();
  const filtered = rows.filter(row =>
    (ui.historyFilter === "all" || row.state === ui.historyFilter) &&
    (!query || [row.reward, row.game, row.campaign].some(name => matchesName(name, query))));
  const filtering = query || ui.historyFilter !== "all";
  const pageSize = 50;
  const pages = Math.max(1, Math.ceil(filtered.length / pageSize));
  ui.historyPage = Math.min(ui.historyPage, pages - 1);
  const start = ui.historyPage * pageSize;
  return `
      <div class="section-head result-summary">
        <p role="status" id="historyResults" tabindex="-1">${pages > 1 ? `${start + 1}–${Math.min(start + pageSize, filtered.length)} of ` : ""}${filtered.length} claim${filtered.length === 1 ? "" : "s"}${filtering ? " matching" : ""}${ui.historyError ? " · Last loaded records" : ""}</p>
        ${filtering ? '<button type="button" class="text-button" data-action="clear-history">Clear filters</button>' : ""}
      </div>
      ${filtered.length ? `<ul class="claim-list">${filtered.slice(start, start + pageSize).map(row => `
        <li class="drop-item">
          <div class="drop-copy"><strong>${esc(row.reward)}</strong><span>${esc(row.game)} · ${esc(row.campaign)}</span></div>
          ${row.state === "confirmed" ? '<span class="status-chip is-claimed">Confirmed</span>' : '<span class="status-chip is-upcoming">Pending reconciliation</span>'}
          <time datetime="${attr(row.recordedAt)}">${esc(formatDateTime(row.recordedAt))}</time>
        </li>`).join("")}</ul>` : '<p>No claims match your search and status filter.</p>'}
      ${renderPagination("history", ui.historyPage, pages)}`;
}

function renderHistory(data) {
  const account = data.snapshot.account;
  if (!account.authenticated) {
    return `<section class="soft-card empty-state"><div>${emptyIcon()}
      <h2>Connect Twitch to view claim history.</h2>
      <p>Saved claims are specific to your Twitch account.</p>
      <div class="empty-actions"><button type="button" class="button button-primary" data-view="overview">Go to Overview</button></div>
    </div></section>`;
  }
  const rows = ui.historyAccount === account.userId ? (ui.historyRecords || []) : [];
  const pending = rows.filter(row => row.state === "pending").length;
  return `<section class="soft-card section-card history-panel">
    <div class="section-head">
      <div><h2>Recorded claims</h2>
        <p>Saved for this Twitch account. Pending claims wait for fresh Twitch inventory before a retry.</p>
      </div>
      <button class="tiny-button" data-action="reload-history" type="button" aria-disabled="${!!ui.historyLoading}">${refreshIcon()} Refresh history</button>
    </div>
    ${ui.historyLoading ? '<p class="field-hint" role="status">Loading claim history…</p>' : ""}
    ${ui.historyError ? renderError(ui.historyError) : ""}
    ${rows.length ? `
      <div class="toolbar">
        <label class="search-field">${searchIcon()}<span class="sr-only">Search claim history</span>
          <input id="historySearch" type="search" autocomplete="off" placeholder="Reward, game or campaign" value="${attr(ui.historySearch)}">
        </label>
        ${renderFilters([["all", "All"], ["confirmed", "Confirmed"], ["pending", `Pending (${pending})`]], ui.historyFilter, "history", "Claim status")}
      </div>
      <div id="historyMatches">${renderClaimMatches(rows)}</div>
    ` : ui.historyError || ui.historyLoading ? "" : `
      <div class="empty-state"><div>${emptyIcon()}<h3>No recorded claims yet.</h3>
        <p>Find a campaign to start earning Drops.</p>
        <div class="empty-actions"><button class="button button-quiet" data-view="campaigns" type="button">Browse campaigns</button></div>
      </div></div>`}
  </section>`;
}

function renderActivity(data) {
  const activities = data.snapshot.activity.slice().reverse();
  const errors = activities.filter((activity) => activity.state === "error").length;
  const logText = data.logs.length
    ? data.logs.map((entry) => `${entry.timestamp} [${entry.level}] ${entry.message}`).join("\n")
    : "No local log entries yet.";
  return `
    <div class="page-stack">
      ${data.snapshot.error ? renderError(data.snapshot.error) : ""}
      <section class="soft-card section-card">
        <div class="section-head">
          <div><h2>Miner timeline</h2><p>${activities.length} event${activities.length === 1 ? "" : "s"}${errors ? ` · ${errors} error${errors === 1 ? "" : "s"}` : ""} · Newest first</p></div>
          <button class="tiny-button" data-action="jump-section" data-id="logHeading" type="button">Jump to log${chevronIcon()}</button>
        </div>
        ${activities.length ? renderTimeline(activities) : renderTimelineEmpty()}
      </section>
      <section class="soft-card section-card">
        <div class="section-head">
          <div><h2 id="logHeading" tabindex="-1">Runtime log</h2><p>Stored in the data volume. Enable verbose logs in Settings for more detail.</p></div>
          <div class="card-actions">
            <button class="tiny-button" data-action="copy-logs" type="button">Copy</button>
            <button class="tiny-button" data-action="clear-logs" type="button">Clear</button>
          </div>
        </div>
        <div class="log-window">
          <div class="log-head"><span>runtime.log</span><span>last ${data.logs.length} entries</span></div>
          <pre class="log-body" id="logBody" tabindex="0" aria-labelledby="logHeading">${esc(logText)}</pre>
        </div>
      </section>
    </div>`;
}

/* Settings ---------------------------------------------------------------- */

function renewalLabel(mode) {
  return ({
    docker_sdk: "Docker browser · saved renewal cookie",
    docker_retained: "Retained Docker browser",
    desktop_helper: "Desktop helper",
    tv_refresh: "TV refresh token",
    manual: "Manual sign-in",
  })[mode] || "Renewal unavailable";
}

function renderSessionHealth({account, sessionHealth: health, miningRequested, loginAttempt}, settings) {
  if (!health || (!account.authenticated && !account.reconnectRequired && !loginAttempt && account.state !== "renewing")) return "";
  const date = value => value ? formatDateTime(value) : "Unknown";
  const retained = health.renewalMode === "docker_retained";
  const manual = account.reconnectRequired;
  const method = ({browser:"Browser", android_tv:"Android TV", device:"Device code"})[account.method] || "Unknown";
  const retry = account.browserRenewal?.retryAt;
  const status = loginAttempt ? "Sign-in in progress" : manual ? "Reconnect required"
    : account.state === "renewing" ? "Renewing TV access"
    : health.renewing ? "Renewing" : retry || health.validationIssue ? "Waiting to retry"
    : account.browserRenewal?.proofExpired ? "Proof expired" : health.validatedAt ? "OAuth verified" : "Checking OAuth";
  const detail = loginAttempt ? "Finish sign-in on Overview. You can cancel there to return to the previous session."
    : account.browserRenewal?.message || (manual ? account.statusText : retained
      ? "Keep both services running. Reconnect if either restarts."
      : health.renewalMode === "desktop_helper" ? "Keep the helper and its browser open to refresh the proof."
      : health.renewalMode === "docker_sdk" && !health.restartCapable ? "Start the browser service to resume renewal."
      : "OAuth and browser proof have separate lifetimes. Times are local.");
  return `<section class="soft-card section-card" aria-labelledby="healthHeading">
    <div class="section-head"><div><h2 id="healthHeading" tabindex="-1">Session health</h2>
      <p role="status">${esc(status)} · ${miningRequested ? "Mining requested" : "Mining stopped"}</p></div>
      ${account.authenticated && !loginAttempt ? '<button type="button" class="button button-quiet" data-action="check-session">Check session</button>' : ""}
    </div>
    <div class="health-grid">
      <div class="fact-list">
        ${renderFactRow("Sign-in", method)}
        ${loginAttempt ? renderFactRow(account.verificationExpiresAt ? "Verification ends" : account.oauthCode ? "Code expires" : "Step deadline", date(account.verificationExpiresAt || account.expiresAt)) : `
          ${renderFactRow("Last OAuth check", date(health.validatedAt))}
          ${renderFactRow("Next check", date(health.nextValidationAt))}
          ${renderFactRow("OAuth expires", date(health.oauthExpiresAt))}`}
      </div>
      ${loginAttempt ? "" : `<div class="fact-list">
        ${renderFactRow("Renewal", renewalLabel(health.renewalMode))}
        ${renderFactRow("After restart", health.restartCapable ? "Can renew" : "Manual sign-in may be needed")}
        ${renderFactRow("Last renewal", date(health.renewedAt))}
        ${renderFactRow(retry ? "Retry" : "Next renewal", health.renewing ? "In progress" : date(retry || health.nextRenewalAt))}
        ${account.method === "browser" ? renderFactRow("Browser proof expires", date(health.proofExpiresAt)) : ""}
      </div>`}
    </div>
    <p class="field-hint">${esc(detail)}${health.validationIssue && !loginAttempt ? " " + esc(health.validationIssue) : ""}</p>
    ${retained || settings.upgradeRetainedBrowser ? renderToggle("Retry restart-capable renewal", "Occasionally try a separate browser while the retained session is healthy. Keep the current session until verification and saving succeed.", "upgradeRetainedBrowser", !!settings.upgradeRetainedBrowser) : ""}
  </section>`;
}

function renderDiscordSettings(discord = {}, operationalAlerts = false) {
  const messages = {
    testing:"Sending test message…", test_sent:"Test message delivered.", sent:"Last notification delivered.",
    limited:"Discord rate-limited delivery. Delivery waits for the cooldown.",
    busy:"The notification queue is full.", failed:"Delivery failed. Check the webhook and send a test.",
    unreadable:"The saved webhook could not be opened. Restore the encryption key or remove the webhook.",
  };
  return `<section class="soft-card section-card" aria-labelledby="discordHeading">
    <h2 id="discordHeading" tabindex="-1">Discord notifications</h2>
    <p class="field-hint">${discord.configured ? "Connected. Confirmed Drop claims are sent to your Discord channel." : "Connect a channel webhook to receive confirmed Drop claims."}</p>
    ${renderToggle("Operational alerts", "Notify this channel when sign-in needs attention, mining is interrupted for 30 minutes, or service recovers.", "operationalAlerts", operationalAlerts)}
    ${messages[discord.delivery] ? `<p role="status">${esc(messages[discord.delivery])}</p>` : ""}
    <div class="card-actions actions-spaced">
      ${discord.delivery !== "unreadable" ? `<button class="button button-quiet" data-action="discord-edit" type="button">${discord.configured ? "Replace webhook" : "Add webhook"}</button>` : ""}
      ${discord.configured ? `<button class="button button-quiet" data-action="discord-test" type="button" ${discord.delivery === "testing" ? "disabled" : ""}>Send test message</button>` : ""}
      ${discord.configured || discord.delivery === "unreadable" ? '<button class="button button-quiet" data-action="discord-remove" type="button">Remove webhook</button>' : ""}
    </div></section>`;
}

function renderSettings(data) {
  const settings = data.settings;
  const snapshot = data.snapshot;
  const authenticated = snapshot.account.authenticated;
  const health = renderSessionHealth(snapshot, settings);
  const sections = [
    ...(health ? [["health", "Session health"]] : []),
    ["timing", "Timing"], ["service", "Service"], ["discord", "Discord notifications"],
    ["reward", "Reward filters"], ["auto", "Auto Mode order"], ["reset", "Resets"],
  ];
  return `
    <div class="page-stack settings-page">
      <nav class="section-shortcuts" aria-label="Settings sections">
        ${sections.map(([key, label]) => `<button type="button" data-action="jump-section" data-id="${key}Heading">${label}</button>`).join("")}
      </nav>
      ${renderAccountOverview(snapshot.account, false)}
      ${health}
      <div class="grid-two">
        <section class="soft-card section-card">
          <div class="section-head"><div><h2 id="timingHeading" tabindex="-1">Timing</h2><p>Timing and preference changes save automatically.</p></div></div>
          <div class="settings-group">
            ${renderRange("Progress check", "How often the runtime checks Twitch-reported Drop progress.", "watchIntervalSeconds", settings.watchIntervalSeconds, 20, 300, 1, "seconds")}
            ${renderRange("Inventory refresh", "How often campaigns and Twitch-reported progress are reloaded.", "inventoryRefreshMinutes", settings.inventoryRefreshMinutes, 15, 180, 1, "minutes")}
            ${renderToggle("Fallback to other games", "Use the ordered Auto Mode groups when preferred work is unavailable.", "fallbackToOtherGames", settings.fallbackToOtherGames)}
            ${renderToggle("Prefer channels I follow", "Choose a followed live channel when the available rewards match.", "preferFollowedChannels", settings.preferFollowedChannels === true)}
            ${renderToggle("Deadline-aware order", "Within each priority, favor rewards with enough watch time and the least time to spare.", "deadlineAware", !!settings.deadlineAware)}
            ${renderToggle("Verbose local logs", "Record additional diagnostics for long-running troubleshooting.", "debugLogging", settings.debugLogging)}
          </div>
        </section>
        <section class="soft-card section-card">
          <div class="section-head"><div><h2 id="serviceHeading" tabindex="-1">Service</h2><p>This container and its Twitch connection.</p></div></div>
          <div class="fact-list">
            ${renderFactRow("Twitch account", snapshot.account.statusText || (authenticated ? "Signed in" : "Not connected"))}
            ${renderFactRow("Miner", snapshot.miningActive && snapshot.account.browserRenewal?.proofExpired ? "Waiting for browser renewal" : snapshot.miningActive ? "Running" : "Stopped")}
            ${renderFactRow("Phase", capitalize(snapshot.phase) || "—")}
            ${renderFactRow("Version", data.server.version || "—")}
            ${renderFactRow("Uptime", formatDuration(data.server.uptimeSeconds))}
            ${renderFactRow("Pinned games", String(settings.selectedGamePriority.length))}
            ${renderFactRow("Excluded campaigns", String(settings.excludedCampaignIds.length))}
          </div>
          ${authenticated && snapshot.account.capabilities?.renewal === "refresh_token" ? `<p class="field-hint">Experimental Android TV: encrypted refresh-token renewal needs no browser service or desktop helper. Twitch inventory, progress polling and timed-drop claims are supported; live compatibility still needs verification. Reconnect with a new TV code if renewal requires attention.</p>` : ""}
          ${authenticated && snapshot.account.method === "browser" ? `<p class="field-hint">Dashboard login renews inside Docker; your computer can be off. If the account uses retained-browser renewal, reconnect after either service restarts. Desktop-helper sessions need the helper running.</p>` : ""}
          <div class="card-actions actions-spaced">${snapshot.account.method === "android_tv" ? '<button class="button button-primary" data-action="connect-tv" type="button">Request a new TV code</button>' : ""}<button class="button button-quiet" data-action="connect" type="button">${linkIcon()} ${snapshot.account.method === "android_tv" ? "Use browser login" : authenticated ? "Reconnect Twitch" : "Connect Twitch"}</button></div>
        </section>
      </div>
      ${renderDiscordSettings(data.server.discord, !!settings.operationalAlerts)}
      <section class="soft-card section-card">
        <h2 id="rewardHeading" tabindex="-1">Reward filters</h2>
        <p class="field-hint">Types are Twitch distribution metadata. Leave all unchecked to allow every type. Required prerequisites remain eligible; name exclusions block their dependent rewards. Open Reward Campaigns are view-only.</p>
        <fieldset id="rewardTypes"><legend>Allowed reward types</legend>
          ${[...new Set([...(settings.allowedRewardTypes || []), ...(ui.rewardTypeDraft || []), ...snapshot.campaigns.flatMap(c => c.drops.flatMap(d => d.rewards.map(r => (r.type || "UNKNOWN").trim().toUpperCase())))])].sort().map(type => `<label class="reward-filter-option"><input type="checkbox" name="rewardType" id="reward-type-${attr(cssId(type))}" value="${attr(type)}" ${(ui.rewardTypeDraft ?? settings.allowedRewardTypes ?? []).includes(type) ? "checked" : ""}> ${esc(type)}</label>`).join("") || '<p>No reward types loaded yet. All types allowed.</p>'}
        </fieldset>
        <label for="excludedRewardNames">Exclude rewards by name</label>
        <textarea id="excludedRewardNames" rows="4" maxlength="20100" placeholder="One literal substring per line">${esc(ui.rewardNameDraft ?? (settings.excludedRewardNames || []).join("\n"))}</textarea>
        <p class="field-hint">Case-insensitive. Up to 100 names, 200 characters each.</p>
        <div class="card-actions filter-actions">
          <button class="button button-primary" data-action="save-reward-filters" type="button">Save reward filters</button>
          <button class="button button-quiet" data-action="discard-reward-filters" type="button" ${hasRewardDraft() ? "" : "hidden"}>Discard changes</button>
          <span class="field-hint" role="status" id="filterStatus">${hasRewardDraft() ? "Unsaved changes" : ""}</span>
        </div>
      </section>
      <section class="soft-card section-card">
        <div class="section-head"><div><h2 id="autoHeading" tabindex="-1">Auto Mode order</h2><p>Pinned games always come first. These groups decide the remaining route.</p></div></div>
        <ol class="auto-list">
          ${settings.autoModePriorityOrder.map((option, index, order) => renderAutoPriority(option, index, order.length)).join("")}
        </ol>
      </section>
      <section class="soft-card section-card">
        <div class="section-head"><div><h2 id="resetHeading" tabindex="-1">Resets</h2><p>Settings and the Twitch session are reset separately.</p></div></div>
        <div class="setting-row">
          <div class="setting-copy"><h3>Restore runtime defaults</h3><p>Clears timing, priorities, exclusions, fallback, and log preferences. Twitch stays connected.</p></div>
          <button class="button button-quiet" data-action="reset-settings" type="button">Reset settings</button>
        </div>
        <div class="setting-row">
          <div class="setting-copy"><h3>Sign out of Twitch</h3><p>Stops mining, removes the encrypted session, and clears session-scoped priorities and exclusions.</p></div>
          <button class="button button-danger" data-action="reset-session" type="button" ${authenticated ? "" : "disabled"}>Sign out &amp; reset</button>
        </div>
      </section>
    </div>`;
}

function hasRewardDraft() {
  return ui.rewardNameDraft != null || ui.rewardTypeDraft != null;
}

function renderRange(title, description, key, value, min, max, step, unit) {
  return `
    <div class="setting-row">
      <div class="setting-copy"><h3>${esc(title)}</h3><p>${esc(description)}</p></div>
      <label class="range-setting">
        <span class="range-top"><span>${min}–${max}</span><output id="${attr(key)}Output" for="${attr(key)}" aria-live="off">${value} ${unit}</output></span>
        <input id="${attr(key)}" type="range" min="${min}" max="${max}" step="${step}" value="${value}" data-setting-range="${attr(key)}" data-unit="${attr(unit)}" aria-label="${attr(title)}" aria-valuetext="${value} ${unit}">
      </label>
    </div>`;
}

function renderToggle(title, description, key, enabled) {
  return `
    <div class="setting-row">
      <div class="setting-copy"><h3>${esc(title)}</h3><p>${esc(description)}</p></div>
      <button class="switch ${enabled ? "is-on" : ""}" type="button" role="switch" aria-checked="${enabled}" aria-label="${attr(title)}" data-action="toggle-setting" data-key="${attr(key)}" data-enabled="${enabled}"></button>
    </div>`;
}

function renderAutoPriority(option, index, length) {
  return `
    <li class="auto-item">
      <span class="auto-index" aria-hidden="true">${index + 1}</span>
      <div class="auto-copy"><strong>${esc(option.title)}</strong><small>${esc(option.description)}</small></div>
      <div class="auto-actions">
        <button class="tiny-button" type="button" data-action="move-auto" data-key="${attr(option.key)}" data-offset="-1" ${index === 0 ? "disabled" : ""} aria-label="Move ${attr(option.title)} earlier">${moveIcon()}</button>
        <button class="tiny-button" type="button" data-action="move-auto" data-key="${attr(option.key)}" data-offset="1" ${index === length - 1 ? "disabled" : ""} aria-label="Move ${attr(option.title)} later">${moveIcon()}</button>
      </div>
    </li>`;
}

/* Shared pieces ----------------------------------------------------------- */

function renderFactRow(label, value) {
  return `<div class="fact-row"><span>${esc(label)}</span><span>${esc(value)}</span></div>`;
}

function renderTimeline(activities, compact = false) {
  if (!activities.length) return renderTimelineEmpty();
  const icons = new Map([
    ["watching", [playIcon, "live"]],
    ["claiming", [giftIcon, "claim"]],
    ["findingchannel", [searchIcon, ""]],
    ["selectingcampaign", [bloomIcon, ""]],
    ["loadinginventory", [refreshIcon, ""]],
    ["error", [alertIcon, "error"]],
  ]);
  return `<ol class="timeline ${compact ? "is-compact" : ""}">${activities.map((activity) => {
    const [icon, tone] = icons.get(activity.state) || [clockIcon, ""];
    return `<li class="activity-item">
      <span class="activity-seed ${tone ? `is-${tone}` : ""}" aria-hidden="true">${icon()}</span>
      <div class="activity-copy"><h3>${esc(activity.title)}</h3>${activity.detail ? `<p>${esc(activity.detail)}</p>` : ""}</div>
      <time class="activity-time" datetime="${attr(activity.timestamp)}">${esc(compact ? formatTime(activity.timestamp) : formatDateTime(activity.timestamp))}</time>
    </li>`;
  }).join("")}</ol>`;
}

function renderTimelineEmpty() {
  return `<div class="empty-state is-short"><div>${emptyIcon()}<h3>No activity yet</h3><p>Login, refresh, and miner milestones will appear here.</p></div></div>`;
}

function emptyIcon() {
  return `<div class="empty-state-icon" aria-hidden="true">${sproutIcon()}</div>`;
}

function renderStat(label, value, icon, view) {
  const content = icon + esc(label);
  return `<div><dt>${view ? `<button type="button" data-view="${attr(view)}">${content}${arrowIcon()}</button>` : content}</dt><dd>${esc(value)}</dd></div>`;
}

function renderArt(campaign, rewardImage) {
  const imageUrl = safeUrl(rewardImage) || safeUrl(campaign.gameBoxArtUrl);
  const initials = (campaign.gameName || "?").trim().split(/\s+/).slice(0, 2).map((word) => Array.from(word)[0]).join("").toUpperCase();
  return `<div class="game-art" aria-hidden="true">${esc(initials)}${imageUrl ? `<img src="${attr(imageUrl)}" alt="" loading="lazy">` : ""}</div>`;
}

function renderError(message) {
  return `<div class="error-banner" role="alert"><span class="activity-seed" aria-hidden="true">${alertIcon()}</span><div><strong>Something needs attention</strong>${esc(message)}</div></div>`;
}

function renderFilteredEmpty(hasCampaigns, snapshot) {
  const detail = hasCampaigns ? "Try a different search or filter."
    : !snapshot.account.authenticated ? "Connect Twitch and refresh the inventory to begin."
    : snapshot.phase === "loadinginventory" ? "Checking for campaigns…"
    : snapshot.inventoryComplete ? "The latest check returned no timed campaigns. Check again later."
    : "Campaign coverage is still incomplete. Refresh inventory to check again.";
  const connect = !hasCampaigns && !snapshot.account.authenticated;
  return `<div class="empty-state"><div>${emptyIcon()}<h3>${hasCampaigns ? "No campaigns match" : "No campaigns loaded"}</h3><p>${detail}</p>
    ${connect ? '<div class="empty-actions"><button class="button button-quiet" type="button" data-view="overview">Go to Overview</button></div>' : ""}
  </div></div>`;
}

function renderUnavailable() {
  return `<div class="page-stack"><section class="soft-card empty-state"><div>${emptyIcon()}<h2>The local host is out of reach</h2>
    <p role="status">Check your connection to the miner. This page will keep trying.</p>
    <div class="empty-actions"><button class="button button-quiet" data-action="retry-state" type="button">Retry now</button></div>
  </div></section></div>`;
}

/* Events ------------------------------------------------------------------ */

function closeChannelPicker() {
  ui.channelPickerOpen = false;
  render();
  app.querySelector('[data-action="find-channel"]')?.focus();
}

document.addEventListener("keydown", event => {
  if (event.key === "Escape" && ui.channelPickerOpen && event.target.closest('.watch-panel')) closeChannelPicker();
});

// Keep the locally rendered initials when Twitch artwork fails to load.
app.addEventListener?.("error", event => {
  if (event.target.matches(".game-art img")) event.target.remove();
}, true);

async function handleClick(event) {
  if (event.target.closest(".skip-link")) {
    event.preventDefault();
    app.focus({preventScroll: true});
    window.scrollTo({top: 0, behavior: "auto"});
    return;
  }
  const viewButton = event.target.closest("[data-view]");
  if (viewButton) {
    event.preventDefault();
    showView(viewButton.dataset.view);
    if (viewButton.dataset.id) focusSection(viewButton.dataset.id);
    return;
  }

  const button = event.target.closest("[data-action]");
  if (!button || button.getAttribute?.("aria-disabled") === "true") return;
  const action = button.dataset.action;
  try {
    if (action === "retry-state") {
      button.textContent = "Retrying…";
      button.setAttribute("aria-disabled", "true");
      await loadState(true);
      return;
    }
    if (action === "discord-edit") {
      if (!ui.pendingCommands.has("/api/notifications/discord/save")) document.querySelector("#discordDialog").showModal();
      return;
    }
    if (action === "discord-cancel") { document.querySelector("#discordDialog").close(); return; }
    if (action === "discord-test") { await command("/api/notifications/discord/test", {}, "Test message queued"); return; }
    if (action === "discord-remove") {
      if (await ask("Remove Discord webhook?", "This stops claim notifications to the saved channel.", "Remove webhook"))
        await command("/api/notifications/discord/remove", {}, "Discord webhook removed");
      return;
    }
    if (action === "toggle-theme") toggleTheme();
    if (action === "save-reward-filters") {
      const nameDraft = ui.rewardNameDraft;
      const typeDraft = ui.rewardTypeDraft;
      const excludedRewardNames = document.querySelector("#excludedRewardNames").value.split(/\r?\n/).map(v => v.trim()).filter(Boolean);
      const allowedRewardTypes = [...document.querySelectorAll('input[name="rewardType"]:checked')].map(input => input.value);
      if (await command("/api/settings", {excludedRewardNames, allowedRewardTypes}, "Reward filters saved")) {
        if (ui.rewardNameDraft === nameDraft) ui.rewardNameDraft = null;
        if (ui.rewardTypeDraft === typeDraft) ui.rewardTypeDraft = null;
        render();
      }
    }
    if (action === "discard-reward-filters") {
      ui.rewardNameDraft = ui.rewardTypeDraft = null;
      // An in-place edit may never have been rendered. Force the original values back into the form.
      ui.renderedMarkup = "";
      render();
      app.querySelector("#excludedRewardNames").focus();
    }
    if (action === "reload-history") await loadClaimHistory();
    if (action === "connect") {
      ui.loginOptionsOpen = true;
      showView("overview");
      document.getElementById("loginHeading")?.focus({preventScroll: true});
    }
    if (action === "close-login-options") {
      ui.loginOptionsOpen = false;
      render();
      (app.querySelector('[data-action="connect"]') || pageTitle).focus();
    }
    if (action === "connect-tv") { await command("/api/auth/tv/start"); ui.loginOptionsOpen = false; showView("overview"); }
    if (action === "open-approval" && await command("/api/auth/dashboard/activate")) window.location.assign("/browser-login.html?activation");
    if (action === "connect-helper") { await command("/api/auth/browser/start"); ui.loginOptionsOpen = false; showView("overview"); }
    if (action === "replace-code") await command(ui.data?.snapshot?.account?.method === "android_tv" ? "/api/auth/tv/start" : "/api/auth/replace");
    if (action === "check-session") await command("/api/auth/check", {}, "Session check requested");
    if (action === "cancel-login") await command("/api/auth/cancel", {attempt:Number(button.dataset.attempt)});
    if (action === "start") await command("/api/miner/start");
    if (action === "stop") await command("/api/miner/stop");
    if (action === "refresh") await command("/api/inventory/refresh", {}, "Refreshing inventory");
    if (action === "toggle-watch-drops") {
      const id = ui.data.snapshot.activeCampaign?.id;
      ui.collapsedWatchId = ui.collapsedWatchId === id ? null : id;
      render();
    }
    if (action === "find-channel" || action === "refresh-channels") {
      if (action === "find-channel" && ui.channelPickerOpen) {
        closeChannelPicker();
        return;
      }
      ui.channelPickerOpen = true;
      if (ui.data.snapshot.channelSearchInProgress || ui.channelPickerLoading || ui.preview) {
        render();
        return;
      }
      ui.channelPickerLoading = true;
      render();
      try {
        await command("/api/channels/find");
      } finally {
        ui.channelPickerLoading = false;
        render();
      }
    }
    if (action === "select-channel") {
      const channelId = Number(button.dataset.id);
      if (!Number.isSafeInteger(channelId) || channelId <= 0) throw new Error("The selected channel ID is invalid.");
      if (await command("/api/channels/select", { channelId })) closeChannelPicker();
    }
    if (action === "toggle-drops") {
      const id = button.dataset.id;
      if (ui.expandedCampaigns.has(id)) ui.expandedCampaigns.delete(id);
      else ui.expandedCampaigns.add(id);
      render();
    }
    if (action === "toggle-priority") await command("/api/priorities/toggle", { gameName: button.dataset.game });
    if (action === "add-priority") await addGamePriority(button.dataset.game);
    if (action === "toggle-priority-panel") { ui.prioritiesExpanded = !ui.prioritiesExpanded; render(); }
    if (action === "move-priority") await command("/api/priorities/move", { gameName: button.dataset.game, offset: Number(button.dataset.offset) });
    if (action === "clear-priorities" && await ask("Clear all game priorities?", "This removes your saved game order, including categories waiting for future campaigns. Auto Mode will choose the next game.", "Clear priorities")) await command("/api/priorities/clear");
    if (action === "jump-section") focusSection(button.dataset.id);
    if (action === "campaign-page" || action === "history-page") {
      const group = action === "campaign-page" ? "campaign" : "history";
      ui[`${group}Page`] += Number(button.dataset.offset);
      render();
      focusSection(`${group}Results`);
    }
    if (action === "reward-page") {
      ui.rewardPage += Number(button.dataset.offset);
      render();
      focusSection("rewardCampaignHeading");
    }
    if (action === "toggle-rewards") { ui.rewardsExpanded = !ui.rewardsExpanded; render(); }
    if (action === "toggle-reward-details") {
      const id = button.dataset.id;
      if (ui.expandedRewards.has(id)) ui.expandedRewards.delete(id);
      else ui.expandedRewards.add(id);
      render();
    }
    if (action === "category-page") await searchTwitchCategories(ui.gamePage + Number(button.dataset.offset));
    if (action === "toggle-exclusion") await command("/api/campaigns/exclusion", { campaignIds: [button.dataset.id], excluded: button.dataset.excluded !== "true" });
    if (action === "campaign-filter") {
      ui.campaignPage = 0;
      ui.campaignFilter = button.dataset.filter;
      render();
    }
    if (action === "history-filter") {
      ui.historyPage = 0;
      ui.historyFilter = button.dataset.filter;
      render();
    }
    if (action === "clear-campaign" || action === "clear-history") {
      const group = action === "clear-campaign" ? "campaign" : "history";
      ui[`${group}Page`] = 0;
      ui[`${group}Filter`] = "all";
      ui[`${group}Search`] = "";
      render();
      app.querySelector(`#${group}Search`)?.focus();
    }
    if (action === "toggle-setting") await command("/api/settings", { [button.dataset.key]: button.dataset.enabled !== "true" }, "Setting saved");
    if (action === "move-auto") await command("/api/settings/auto-priority/move", { key: button.dataset.key, offset: Number(button.dataset.offset) });
    if (action === "copy-code") await copyText(button.dataset.code, "Device code copied");
    if (action === "copy-logs") await copyText(document.querySelector("#logBody")?.textContent || "", "Logs copied");
    if (action === "clear-logs" && await ask("Clear local logs?", "This removes the bounded diagnostic log from the persistent volume.", "Clear logs")) await command("/api/logs/clear", {}, "Logs cleared");
    if (action === "reset-settings" && await ask("Restore runtime defaults?", "Your Twitch login stays connected. Game priorities, reward filters, exclusions, timing and other preferences return to defaults.", "Reset settings")) {
      if (await command("/api/settings/reset", {}, "Settings restored")) {
        ui.rewardNameDraft = ui.rewardTypeDraft = null;
        render();
      }
    }
    if (action === "reset-session" && await ask("Sign out of Twitch?", "Mining stops and the encrypted session, game priorities, and campaign exclusions are cleared.", "Sign out & reset")) await command("/api/session/reset", {}, "Twitch session reset");
  } catch (error) {
    toast(error.message || "The action could not be completed.", true);
  }
}

function focusSection(id) {
  const target = document.getElementById(id);
  if (!target) return;
  target.focus({preventScroll: true});
  target.scrollIntoView({block: "start"});
}

function toggleTheme() {
  ui.theme = ui.theme === "dark" ? "light" : "dark";
  document.documentElement.dataset.theme = ui.theme;
  try {
    window.localStorage.setItem("twitch-dock-drops-theme", ui.theme);
  } catch {
    // The selected theme still applies for this page when storage is unavailable.
  }
  renderThemeToggle();
}

function renderThemeToggle() {
  const useLight = ui.theme === "dark";
  const label = useLight ? "Use light mode" : "Use dark mode";
  themeButton.setAttribute("aria-label", label);
  themeButton.title = label;
  document.querySelector('meta[name="theme-color"]').content = ui.theme === "dark" ? "#121214" : "#f5f4f0";
}

function handleInput(event) {
  if (event.target.id === "excludedRewardNames" || event.target.name === "rewardType") {
    const {excludedRewardNames = [], allowedRewardTypes = []} = ui.data.settings;
    if (event.target.id === "excludedRewardNames") {
      ui.rewardNameDraft = event.target.value === excludedRewardNames.join("\n") ? null : event.target.value;
    } else {
      const checked = [...app.querySelectorAll('input[name="rewardType"]:checked')].map(input => input.value);
      const unchanged = checked.length === allowedRewardTypes.length && checked.every(type => allowedRewardTypes.includes(type));
      ui.rewardTypeDraft = unchanged ? null : checked;
    }
    const status = app.querySelector("#filterStatus");
    const message = hasRewardDraft() ? "Unsaved changes" : "";
    if (status.textContent !== message) status.textContent = message;
    app.querySelector('[data-action="discard-reward-filters"]').hidden = !hasRewardDraft();
    return;
  }
  if (["campaignSearch", "gameSearch", "historySearch"].includes(event.target.id)) {
    // Keep the original search field, keyboard, composition and native undo stack alive.
    const {id, value} = event.target;
    ui[id] = value;
    ui.renderedMarkup = null;
    if (id === "gameSearch") {
      cancelGameSearch();
      app.querySelector("#gameMatches").innerHTML = renderCategoryMatches(ui.data);
    } else if (id === "campaignSearch") {
      ui.campaignPage = 0;
      app.querySelector("#campaignMatches").innerHTML = renderCampaignMatches(ui.data.snapshot);
    } else {
      ui.historyPage = 0;
      app.querySelector("#historyMatches").innerHTML = renderClaimMatches(ui.historyRecords);
    }
    return;
  }
  if (event.target.matches("[data-setting-range]")) updateTimingLabel(event.target);
}

function updateTimingLabel(input) {
  const label = `${input.value} ${input.dataset.unit}`;
  input.ariaValueText = label;
  setText(document.querySelector(`#${input.dataset.settingRange}Output`), label);
}

function restoreTiming(input) {
  input.value = String(ui.data.settings[input.dataset.settingRange]);
  updateTimingLabel(input);
}

async function handleChange(event) {
  if (["gameScope", "campaignSort"].includes(event.target.id)) {
    if (event.target.id === "gameScope") cancelGameSearch();
    ui[event.target.id] = event.target.value;
    ui.campaignPage = 0;
    render();
    return;
  }
  const input = event.target;
  if (!input.matches("[data-setting-range], [data-priority-game]")) return;
  const {priorityGame, settingRange} = input.dataset;
  const value = input.value;
  const account = ui.data.snapshot.account.userId;
  try {
    if (priorityGame) {
      if (!value || !input.checkValidity() || !Number.isInteger(Number(value))) throw new Error("Enter a position within the saved list.");
      await command("/api/priorities/set", {gameName: priorityGame, priority: Number(value)}, "Priority order saved");
    } else {
      await command("/api/settings", {[settingRange]: Number(value)}, "Timing saved");
    }
  } catch (error) {
    if (account !== ui.data.snapshot.account.userId) return;
    // A live refresh may have replaced the input, or the user may already be editing again.
    const current = document.getElementById(input.id);
    if (current && current.value === value) {
      if (priorityGame) {
        const index = ui.data.settings.selectedGamePriority.indexOf(priorityGame);
        if (index >= 0) current.value = index + 1;
      } else if (ui.rangePointer == null) restoreTiming(current);
    }
    toast(error.message, true);
  }
}

async function addGamePriority(gameName) {
  const name = gameName.trim();
  if (!name || name.length > 200) throw new Error("Enter a category name between 1 and 200 characters.");
  if (ui.data.settings.selectedGamePriority.some((game) => game.toLowerCase() === name.toLowerCase())) return;
  if (ui.data.settings.selectedGamePriority.length >= 500) throw new Error("Remove a saved game before adding another (500 maximum).");
  await command("/api/priorities/set", { gameName: name, priority: ui.data.settings.selectedGamePriority.length + 1 }, "Game priority saved");
}

async function handleSubmit(event) {
  if (event.target.id === "discordForm") {
    event.preventDefault();
    const submit = event.target.querySelector('[type="submit"]');
    submit.disabled = true;
    try {
      const url = document.querySelector("#discordUrl").value.trim();
      if (await command("/api/notifications/discord/save", {url}, "Discord webhook saved"))
        document.querySelector("#discordDialog").close();
    } catch (error) { document.querySelector("#discordError").textContent = error.message; }
    finally { submit.disabled = false; }
    return;
  }
  if (event.target.id !== "gamePriorityForm") return;
  event.preventDefault();
  try {
    if (ui.gameScope === "twitch") await searchTwitchCategories();
    else await addGamePriority(ui.gameSearch);
  } catch (error) { toast(error.message, true); }
}

function cancelGameSearch() {
  ui.gameSearchRequestId += 1;
  ui.gameSearchController?.abort();
  ui.gameSearchController = null;
  ui.gameSearchLoading = false;
  ui.gameSearchError = "";
  ui.gameResults = [];
  ui.gameResultQuery = "";
  ui.gamePage = 0;
  ui.gamePageCursors = [null];
  ui.gameNextCursor = null;
}

async function searchTwitchCategories(page = null) {
  const query = ui.gameSearch.trim();
  if (query.length < 2 || query.length > 100 || ui.gameSearchLoading) return;
  let after = null;
  if (page === null) {
    cancelGameSearch();
    page = 0;
  } else {
    if (ui.gameScope !== "twitch" || query.length < 4 || query !== ui.gameResultQuery ||
      !Number.isInteger(page) || page < 0 || Math.abs(page - ui.gamePage) !== 1) return;
    after = page > ui.gamePage ? ui.gameNextCursor : ui.gamePageCursors[page];
    if (page > 0 && !after) return;
    ui.gameSearchRequestId += 1;
    ui.gameSearchError = "";
  }
  const requestId = ui.gameSearchRequestId;
  const controller = new AbortController();
  ui.gameSearchController = controller;
  ui.gameSearchLoading = true;
  render();
  const timeout = window.setTimeout(() => controller.abort(), 20000);
  try {
    let categories;
    let nextCursor = null;
    if (ui.preview) {
      categories = [{id: "66170", name: "Warframe"}, {id: "490744", name: "Stardew Valley"}]
        .filter((category) => category.name.toLowerCase().includes(query.toLowerCase()));
    } else {
      const response = await fetch(`/api/categories/search?q=${encodeURIComponent(query)}${after ? `&after=${encodeURIComponent(after)}` : ""}`, {
        headers: { Accept: "application/json" }, signal: controller.signal,
      });
      const payload = await response.json();
      if (!response.ok) throw new Error(payload.error || "Twitch category search failed. Try again.");
      if (!Array.isArray(payload.categories)) throw new Error("The category search response could not be read.");
      categories = payload.categories;
      nextCursor = query.length >= 4 ? payload.nextCursor ?? null : null;
      if (nextCursor !== null && (typeof nextCursor !== "string" || !/^[A-Za-z0-9+/=_-]{1,512}$/.test(nextCursor) ||
        nextCursor === after || ui.gamePageCursors.slice(0, page + 1).includes(nextCursor))) {
        throw new Error("Twitch returned a repeated or invalid page. Refine your search and try again.");
      }
    }
    if (requestId !== ui.gameSearchRequestId) return;
    ui.gameResults = categories.filter((category) => typeof category?.name === "string" && category.name.length <= 200).slice(0, query.length >= 4 ? 50 : 12);
    ui.gameResultQuery = query;
    ui.gamePage = page;
    ui.gamePageCursors = ui.gamePageCursors.slice(0, page);
    ui.gamePageCursors[page] = after;
    ui.gameNextCursor = nextCursor;
  } catch (error) {
    if (requestId !== ui.gameSearchRequestId) return;
    ui.gameSearchError = error.name === "AbortError" ? "Search timed out. Try again."
      : error.name === "TypeError" ? "Could not reach the local server. Check its connection and try again."
      : error.message || "Category search is unavailable.";
  } finally {
    window.clearTimeout(timeout);
    if (requestId === ui.gameSearchRequestId) {
      ui.gameSearchLoading = false;
      ui.gameSearchController = null;
      render();
    }
  }
}

// Keep opposite intents in click order, even while a previous HTTP request is in flight.
let lastIntent = null;
function command(path, body = {}, successMessage = "") {
  if (path !== "/api/miner/start" && path !== "/api/miner/stop") return sendCommand(path, body, successMessage);
  if (lastIntent?.path === path) return lastIntent.result;
  const previous = lastIntent;
  if (previous?.depth >= 32) return Promise.reject(new Error("Too many pending commands. Try again shortly."));
  const result = (previous?.result || Promise.resolve()).catch(() => {}).then(() => sendCommand(path, body, successMessage))
    .finally(() => { if (lastIntent?.result === result) lastIntent = null; });
  lastIntent = {path, result, depth: (previous?.depth || 0) + 1};
  return result;
}

async function sendCommand(path, body, successMessage) {
  if (ui.preview) {
    toast("Preview is read-only. Choose Exit preview to control the miner.");
    return;
  }
  const commandKey = path === "/api/notifications/discord/save" ? path : `${path}:${JSON.stringify(body)}`;
  if (ui.pendingCommands.has(commandKey)) return;
  ui.pendingCommands.add(commandKey);
  try {
    const response = await fetch(path, {
      method: path === "/api/settings" ? "PUT" : "POST",
      redirect: "error",
      headers: { "Content-Type": "application/json", Accept: "application/json" },
      body: JSON.stringify(body),
    });
    const payload = await response.json().catch(() => ({}));
    if (!response.ok) throw new Error(payload.error || `Request failed (${response.status})`);
    if (successMessage) toast(successMessage);
    await loadState(true);
    return true;
  } finally {
    ui.pendingCommands.delete(commandKey);
  }
}

function ask(title, message, confirmLabel) {
  const opener = document.activeElement?.dataset.action;
  const view = ui.view;
  document.querySelector("#confirmTitle").textContent = title;
  document.querySelector("#confirmMessage").textContent = message;
  document.querySelector("#confirmButton").textContent = confirmLabel;
  // Escape closes the dialog without touching returnValue, so a stale "confirm" from an
  // earlier prompt would otherwise be treated as approval.
  confirmDialog.returnValue = "";
  confirmDialog.showModal();
  return new Promise((resolve) => {
    confirmDialog.addEventListener("close", () => {
      if (opener && view === ui.view && (document.activeElement === document.body || confirmDialog.contains(document.activeElement))) {
        (app.querySelector(`[data-action="${CSS.escape(opener)}"]`) || pageTitle).focus();
      }
      resolve(confirmDialog.returnValue === "confirm");
    }, { once: true });
  });
}

async function copyText(value, message) {
  // navigator.clipboard is only exposed in secure contexts, so plain-HTTP LAN mode needs a
  // clear explanation instead of a TypeError.
  if (!navigator.clipboard?.writeText) {
    throw new Error("Copying needs a secure (HTTPS or localhost) page. Select the text and copy it manually.");
  }
  try {
    await navigator.clipboard.writeText(value);
  } catch {
    throw new Error("The browser refused clipboard access. Select the text and copy it manually.");
  }
  toast(message);
}

function toast(message, error = false) {
  const region = document.querySelector("#toastRegion");
  if (region.lastElementChild?.textContent === message) return;
  if (region.childElementCount >= 2) region.firstElementChild.remove();
  const element = document.createElement("div");
  if (error) element.setAttribute("role", "alert");
  element.className = `toast ${error ? "is-error" : ""}`;
  element.textContent = message;
  region.append(element);
  window.setTimeout(() => element.remove(), 3600);
}

/* Preview data ------------------------------------------------------------ */

function previewState() {
  const now = new Date();
  const iso = (offsetMinutes = 0) => new Date(now.getTime() + offsetMinutes * 60000).toISOString();
  const campaign = (overrides) => ({
    id: overrides.id,
    name: overrides.name,
    gameName: overrides.gameName,
    gameBoxArtUrl: null,
    campaignUrl: `https://www.twitch.tv/drops/campaigns?dropID=${encodeURIComponent(overrides.id)}`,
    linkUrl: overrides.linked === false ? "https://www.twitch.tv/settings/connections" : null,
    startsAt: iso(-1800),
    endsAt: iso(overrides.endsIn ?? 7200),
    linked: overrides.linked ?? true,
    linkStatusKnown: true,
    active: true,
    upcoming: false,
    expired: false,
    claimedDrops: overrides.claimed ?? 0,
    totalDrops: 2,
    remainingMinutes: 180 - overrides.minutes,
    progress: overrides.progress,
    selected: overrides.priorityIndex >= 0,
    excluded: false,
    priorityIndex: overrides.priorityIndex,
    nextDropId: `${overrides.id}-1`,
    earnable: true,
    drops: [
      { id: `${overrides.id}-1`, name: overrides.drop, currentMinutes: overrides.minutes, requiredMinutes: 120, remainingMinutes: 120 - overrides.minutes, progress: overrides.minutes / 120, claimed: false, canClaim: false, completed: false, startsAt: null, endsAt: null, rewards: [{ name: overrides.reward, type: "In-game", imageUrl: null }] },
      { id: `${overrides.id}-2`, name: "Afterglow Cache", currentMinutes: 0, requiredMinutes: 60, remainingMinutes: 60, progress: 0, claimed: false, canClaim: false, completed: false, startsAt: null, endsAt: null, rewards: [{ name: "Afterglow Emote", type: "Emote", imageUrl: null }] },
    ],
  });
  const campaigns = [
    campaign({ id: "echo-bloom", name: "Echo Bloom Week", gameName: "No Man's Sky", drop: "Iridescent Trail", reward: "Echo Bloom Ship Trail", minutes: 74, progress: 0.41, priorityIndex: 0, endsIn: 5400 }),
    campaign({ id: "solstice-relay", name: "Solstice Relay", gameName: "Warframe", drop: "Relay Supply", reward: "Solstice Color Palette", minutes: 28, progress: 0.16, priorityIndex: 1, endsIn: 900 }),
    campaign({ id: "meadow-market", name: "Meadow Market", gameName: "Palia", drop: "Garden Parcel", reward: "Soft Fern Planter", minutes: 0, progress: 0, priorityIndex: -1, linked: false, endsIn: 20000 }),
    campaign({ id: "harbor-lights", name: "Harbor Lights", gameName: "Sea of Thieves", drop: "Lantern Set", reward: "Harbor Lantern", minutes: 0, progress: 0, priorityIndex: -1, endsIn: 3000 }),
  ];
  const preview = {
    previewClaims: [
      {game: "Warframe", campaign: "Solstice Relay", reward: "Relay Beacon", state: "confirmed", recordedAt: iso(-31)},
      {game: "Palia", campaign: "Village Festival", reward: "Lantern", state: "confirmed", recordedAt: iso(-146)},
    ],
    server: { version: "0.1.0", now: iso(), uptimeSeconds: 28420 },
    settings: {
      watchIntervalSeconds: 59,
      inventoryRefreshMinutes: 60,
      fallbackToOtherGames: true,
      preferFollowedChannels: false,
      debugLogging: false,
      selectedGamePriority: ["No Man's Sky", "Warframe"],
      excludedCampaignIds: [],
      autoModePriorityOrder: [
        ["linked_claimed_progress", "Linked · claimed-drop progress", "Linked campaigns where at least one drop is already claimed."],
        ["linked_viewing_progress", "Linked · viewing progress", "Linked campaigns with Twitch-reported watch progress."],
        ["linked_fresh", "Linked · no progress", "Linked campaigns without claimed drops or viewing progress."],
        ["unlinked_claimed_progress", "Unlinked · claimed-drop progress", "Unlinked campaigns where at least one drop is already claimed."],
        ["unlinked_viewing_progress", "Unlinked · viewing progress", "Unlinked campaigns with Twitch-reported watch progress."],
        ["unlinked_fresh", "Unlinked · no progress", "Unlinked campaigns without claimed drops or viewing progress."],
      ].map(([key, title, description]) => ({ key, title, description })),
    },
    snapshot: {
      phase: "watching",
      progressStatus: "confirmed",
      miningRequested: true,
      sessionHealth: {renewalMode:"docker_sdk", restartCapable:true, validatedAt:iso(-8), renewedAt:iso(-8),
        nextValidationAt:iso(52), nextRenewalAt:iso(30), proofExpiresAt:iso(44)},
      currentTask: "Watching willowbyte for No Man's Sky",
      progressSummary: "Iridescent Trail is 62% complete.",
      lastUpdate: iso(-1),
      account: { state: "loggedin", statusText: "Logged in with Twitch", userId: "123456789", username: "cozy_collector", method: "browser", oauthUrl: null, oauthCode: null, expiresAt: null, authenticated: true, actionRequired: false },
      campaigns,
      selectionPreview: ["solstice-relay", "harbor-lights", "meadow-market"],
      channels: [
        { id: 1, name: "WillowByte", login: "willowbyte", game: "No Man's Sky", viewers: 812, online: true, dropsEnabled: true, aclBased: false, watching: true, title: "Soft base building & expedition", statusLabel: "Watching" },
        { id: 2, name: "Fern Signal", login: "fern_signal", game: "No Man's Sky", viewers: 426, online: true, dropsEnabled: true, aclBased: false, watching: false, title: "Expedition route and cozy bases", statusLabel: "Drops enabled" },
        { id: 3, name: "Quiet Orbit", login: "quiet_orbit", game: "No Man's Sky", viewers: 97, online: true, dropsEnabled: true, aclBased: true, watching: false, title: "Community drop session", statusLabel: "Drops enabled" },
      ],
      // Chronological, like the server's appended activity list; views reverse it for display.
      activity: [
        { timestamp: iso(-31), state: "claiming", title: "Drop claimed", detail: "Solstice Relay · Relay Beacon" },
        { timestamp: iso(-9), state: "loadinginventory", title: "Campaign inventory refreshed", detail: "4 campaigns, 8 drops" },
        { timestamp: iso(-8), state: "selectingcampaign", title: "Priority campaign selected", detail: "Echo Bloom Week" },
        { timestamp: iso(-7), state: "findingchannel", title: "Compatible channel selected", detail: "willowbyte, 812 viewers" },
        { timestamp: iso(-1), state: "watching", title: "Watch heartbeat accepted", detail: "willowbyte · No Man's Sky" },
      ],
      currentChannel: { id: 1, name: "WillowByte", login: "willowbyte", game: "No Man's Sky", viewers: 812, online: true, dropsEnabled: true, watching: true, statusLabel: "Watching" },
      activeCampaign: campaigns[0],
      activeDrop: campaigns[0].drops[0],
      dropsClaimedThisSession: 2,
      miningActive: true,
      channelSearchInProgress: false,
      error: null,
      activeCampaignCount: 4,
    },
    logs: [
      { timestamp: iso(-9), level: "INFO", message: "Campaign inventory loaded: 4 active campaigns" },
      { timestamp: iso(-8), level: "INFO", message: "Selected Echo Bloom Week from priority game No Man's Sky" },
      { timestamp: iso(-7), level: "INFO", message: "Watching willowbyte with Drops enabled" },
      { timestamp: iso(-1), level: "DEBUG", message: "Watch heartbeat accepted; current drop 74/120 minutes" },
    ],
  };
  const requested = new URLSearchParams(window.location.search).get("preview") || "active";
  const variant = previewVariants.includes(requested) ? requested : "active";
  if (variant === "loggedout") {
    preview.snapshot.phase = "stopped";
    preview.snapshot.currentTask = "Local miner stopped";
    preview.snapshot.account = { state: "loggedout", statusText: "Twitch login required", userId: null, oauthUrl: null, oauthCode: null, expiresAt: null, authenticated: false, actionRequired: false };
    preview.snapshot.campaigns = [];
    preview.snapshot.channels = [];
    preview.snapshot.currentChannel = null;
    preview.snapshot.activeCampaign = null;
    preview.snapshot.activeDrop = null;
    preview.snapshot.miningActive = false;
    preview.snapshot.activeCampaignCount = 0;
  } else if (variant === "preparing") {
    preview.snapshot.phase = "connecting";
    preview.snapshot.currentTask = "Verifying browser login";
    preview.snapshot.account = { state: "loginrequired", method: "browser", statusText: "Verifying browser login", userId: null, oauthUrl: null, oauthCode: null, expiresAt: null, authenticated: false, actionRequired: true };
    preview.snapshot.campaigns = [];
    preview.snapshot.channels = [];
    preview.snapshot.currentChannel = null;
    preview.snapshot.activeCampaign = null;
    preview.snapshot.activeDrop = null;
    preview.snapshot.miningActive = false;
    preview.snapshot.activeCampaignCount = 0;
  } else if (variant === "code") {
    preview.snapshot.phase = "authenticating";
    preview.snapshot.currentTask = "Waiting for browser helper";
    preview.snapshot.account = { state: "loginrequired", method: "browser", statusText: "Waiting for browser helper", userId: null, oauthUrl: null, oauthCode: "DEMO-PAIRING1", expiresAt: iso(10), authenticated: false, actionRequired: true };
    preview.snapshot.campaigns = [];
    preview.snapshot.channels = [];
    preview.snapshot.currentChannel = null;
    preview.snapshot.activeCampaign = null;
    preview.snapshot.activeDrop = null;
    preview.snapshot.miningActive = false;
    preview.snapshot.activeCampaignCount = 0;
  } else if (variant === "expired") {
    preview.snapshot.phase = "error";
    preview.snapshot.currentTask = "Browser login verification failed";
    preview.snapshot.account = { state: "loginrequired", method: "browser", statusText: "Browser verification failed", userId: null, oauthUrl: null, oauthCode: null, expiresAt: iso(-1), authenticated: false, actionRequired: true };
    preview.snapshot.campaigns = [];
    preview.snapshot.channels = [];
    preview.snapshot.currentChannel = null;
    preview.snapshot.activeCampaign = null;
    preview.snapshot.activeDrop = null;
    preview.snapshot.miningActive = false;
    preview.snapshot.activeCampaignCount = 0;
    preview.snapshot.error = "Twitch did not accept the browser session. Retry the helper; saved credentials were preserved.";
  }
  preview.snapshot.rewardCampaignsAvailable = variant === "active";
  preview.snapshot.rewardCampaigns = variant === "active" ? [{
    id: "preview-reward", name: "Community Celebration", brand: "Twitch", gameName: null,
    summary: "Watch participating channels during the event to unlock a celebration reward. Check Twitch for the full requirements.",
    startsAt: iso(-60), endsAt: iso(1440), rewardNames: ["Celebration Chat Badge", "Community Emote"],
    rewardGroups: [{ rewardNames: ["Celebration Chat Badge", "Community Emote"], timesEarned: 2 }],
  }] : [];
  if (variant !== "active") {
    preview.snapshot.miningRequested = false;
    preview.snapshot.dropsClaimedThisSession = 0;
    preview.snapshot.activity = [];
    preview.logs = [];
  }
  return preview;
}

/* Helpers ----------------------------------------------------------------- */

function safeUrl(value) {
  if (!value) return null;
  try {
    const url = new URL(value, window.location.origin);
    return url.protocol === "https:" || (url.protocol === "http:" && ["localhost", "127.0.0.1"].includes(url.hostname)) ? url.href : null;
  } catch {
    return null;
  }
}

function safeTwitchUrl(value) {
  if (!value) return null;
  try {
    const url = new URL(value);
    const hostname = url.hostname.toLowerCase();
    return url.protocol === "https:" && (hostname === "twitch.tv" || hostname === "www.twitch.tv") ? url.href : null;
  } catch {
    return null;
  }
}

function twitchChannelUrl(name) {
  const channelName = String(name || "").trim();
  return channelName ? safeTwitchUrl(`https://www.twitch.tv/${encodeURIComponent(channelName)}`) : null;
}

function percent(value) {
  return Math.round(Math.max(0, Math.min(1, Number(value) || 0)) * 100);
}

function formatTime(value) {
  return formatDate(value, { hour: "numeric", minute: "2-digit" });
}

function formatDateTime(value) {
  return formatDate(value, { month: "short", day: "numeric", hour: "numeric", minute: "2-digit" });
}

function formatDate(value, options) {
  if (!value) return "—";
  const date = new Date(value);
  // An unparseable timestamp must not throw and take the whole view down with it.
  return Number.isNaN(date.getTime()) ? "—" : new Intl.DateTimeFormat(undefined, options).format(date);
}

function formatEta(remainingMinutes) {
  const minutes = Number(remainingMinutes);
  if (!Number.isFinite(minutes) || minutes < 0) return "—";
  return formatTime(new Date(Date.now() + minutes * 60000).toISOString());
}

function formatRelative(value) {
  const date = new Date(value);
  if (!value || Number.isNaN(date.getTime())) return "—";
  const minutes = Math.round((date.getTime() - Date.now()) / 60000);
  const absolute = Math.abs(minutes);
  const unit = absolute < 60 ? `${absolute}m` : absolute < 2880 ? `${Math.round(absolute / 60)}h` : `${Math.round(absolute / 1440)}d`;
  return minutes < 0 ? `${unit} ago` : `in ${unit}`;
}

function formatDuration(seconds) {
  const total = Number(seconds);
  if (!Number.isFinite(total) || total < 0) return "—";
  const days = Math.floor(total / 86400);
  const hours = Math.floor((total % 86400) / 3600);
  const minutes = Math.floor((total % 3600) / 60);
  if (days) return `${days}d ${hours}h`;
  if (hours) return `${hours}h ${minutes}m`;
  return `${minutes}m`;
}

function formatViewers(value) {
  const viewers = Number(value);
  return Number.isFinite(viewers) && viewers >= 0
    ? new Intl.NumberFormat(undefined, { notation: viewers >= 10000 ? "compact" : "standard", maximumFractionDigits: 1 }).format(viewers)
    : "—";
}

function capitalize(value) {
  return String(value || "").replace(/(^|\s)\S/g, (letter) => letter.toUpperCase());
}

function cssId(value) {
  return String(value ?? "").replace(/[^a-zA-Z0-9_-]/g, "_");
}

function esc(value) {
  return String(value ?? "").replace(/[&<>"']/g, (character) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#039;" })[character]);
}

const attr = esc;

function moveIcon() { return '<svg class="move-icon" viewBox="0 0 24 24" aria-hidden="true"><path d="M12 20V4m-7 7 7-7 7 7"></path></svg>'; }
function closeIcon() { return '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="m6 6 12 12M6 18 18 6"></path></svg>'; }
function externalIcon() { return '<svg class="external-mark" viewBox="0 0 24 24" aria-hidden="true"><path d="M6 18 18 6M7 6h11v11"></path></svg>'; }
function arrowIcon() { return '<svg class="row-arrow" viewBox="0 0 24 24" aria-hidden="true"><path d="m9 6 6 6-6 6"></path></svg>'; }
function chevronIcon() { return '<svg class="chevron" viewBox="0 0 24 24" aria-hidden="true"><path d="m6 9 6 6 6-6"></path></svg>'; }
function switchIcon() { return '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M3 8h17l-4-4M21 16H4l4 4"></path></svg>'; }
function alertIcon() { return '<svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="12" cy="12" r="9"></circle><path d="M12 7v6m0 3v.2"></path></svg>'; }
function playIcon() { return '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="m8 5 11 7-11 7V5Z"></path></svg>'; }
function refreshIcon() { return '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M20 7v5h-5"></path><path d="M18.2 15a7 7 0 1 1-.3-6.4L20 12"></path></svg>'; }
function linkIcon() { return '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M10 13a5 5 0 0 0 7.5.5l2-2a5 5 0 0 0-7-7l-1.2 1.2"></path><path d="M14 11a5 5 0 0 0-7.5-.5l-2 2a5 5 0 0 0 7 7l1.2-1.2"></path></svg>'; }
function searchIcon() { return '<svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="11" cy="11" r="7"></circle><path d="m20 20-4-4"></path></svg>'; }
function dropletIcon() { return '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12 3C8 8 6 10 6 14a6 6 0 0 0 12 0c0-4-2-6-6-11Z"></path></svg>'; }
function bloomIcon() { return '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M5 4h14a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2h-4l-3 4-3-4H5a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2Z"></path><path d="M8 10h8M8 7h5"></path></svg>'; }
function giftIcon() { return '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M4 10h16v10H4zM3 6h18v4H3zM12 6v14M12 6H8.5A2.5 2.5 0 1 1 11 3.5L12 6Zm0 0h3.5A2.5 2.5 0 1 0 13 3.5L12 6Z"></path></svg>'; }
function clockIcon() { return '<svg viewBox="0 0 24 24" aria-hidden="true"><circle cx="12" cy="12" r="8"></circle><path d="M12 8v4l3 2"></path></svg>'; }
function sproutIcon() { return '<svg viewBox="0 0 48 48" aria-hidden="true"><path d="M24 40V20M24 29c-8 0-13-4-13-12 8 0 13 4 13 12Zm0-6c0-8 6-12 13-12 0 8-5 12-13 12Z"></path></svg>'; }
