const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');

function client(fetch = () => { throw new Error('Unexpected request'); }) {
  const context = vm.createContext({
    URL,
    URLSearchParams,
    AbortController,
    fetch,
    EventSource: class {
      addEventListener(_, handler) { this.emit = state => handler({data:JSON.stringify(state)}); }
      close() {}
    },
    document: { documentElement: { dataset: {} }, querySelector: () => ({}), addEventListener() {} },
    window: { location: { search: '?preview=active' }, addEventListener() {}, EventSource: true, setInterval: () => 1, clearInterval() {}, setTimeout, clearTimeout },
  });
  const source = fs.readFileSync(path.join(__dirname, '../../main/resources/web/app.js'), 'utf8');
  vm.runInContext(source + '\nrender = renderConnection = () => {}; this.client = { ui, connectEvents, applyState, loadState, loadClaimHistory, renderHistory, command, previewState, renderGamePriorities, renderCampaigns, renderQueue, renderWatchCard, renderCampaignLink, searchTwitchCategories, cancelGameSearch, renderBrowserLoginHero, renderLoginPreparingHero, renderLoginOptions, renderAccountOverview, renderOverview, renderSettings, handleClick };', context);
  return context.client;
}

test('dashboard login is the first enabled browser choice and Discord settings expose only actions', () => {
  const c = client();
  c.ui.dashboardLoginAvailable = true;
  const options = c.renderLoginOptions();
  assert.ok(options.indexOf('Open dashboard login') < options.indexOf('Get a TV sign-in code'));
  assert.match(options,/class="button button-primary" href="\/browser-login.html"/);
  const data = c.previewState();
  data.server.discord = {configured:true, delivery:'test_sent', url:'secret-should-not-render'};
  const settings = c.renderSettings(data);
  assert.match(settings,/Test message delivered/);
  assert.match(settings,/Remove webhook/);
  assert.doesNotMatch(settings,/secret-should-not-render/);
});

test('browser renewal guidance survives unrelated errors and an explicit Stop', () => {
  const c = client();
  const data = c.previewState();
  const snapshot = data.snapshot;
  snapshot.account.browserRenewal = {message:'Reconnect Twitch in Settings <saved>', proofExpired:true};
  snapshot.activeCampaign = null;
  snapshot.activeDrop = null;
  snapshot.currentChannel = null;
  snapshot.error = snapshot.account.browserRenewal.message;
  const overview = c.renderOverview(data);
  assert.match(overview, /Watching is paused/);
  assert.equal(overview.split('Reconnect Twitch in Settings &lt;saved&gt;').length, 2);
  snapshot.error = 'A different error';
  assert.match(c.renderOverview(data), /A different error/);
  assert.match(c.renderSettings(data), /Waiting for browser renewal/);
  snapshot.miningActive = false;
  assert.match(c.renderOverview(data), /The miner is stopped/);
  assert.match(c.renderSettings(data), /Reconnect Twitch in Settings &lt;saved&gt;/);
});

test('the account card shows the next automatic attempt or a direct reconnect action', () => {
  const c = client();
  const account = c.previewState().snapshot.account;
  account.browserRenewal = {message:'Worker unavailable',retryAt:'2026-11-28T12:00:00Z'};
  assert.match(c.renderAccountOverview(account),/Next attempt at/);
  assert.doesNotMatch(c.renderAccountOverview(account),/Reconnect Twitch/);
  account.browserRenewal = {message:'Browser closed',proofExpired:true};
  account.reconnectRequired = true;
  assert.match(c.renderAccountOverview(account),/data-action="connect".*Reconnect Twitch/);
  account.method = 'android_tv';
  assert.match(c.renderAccountOverview(account),/data-action="connect-tv".*Request a new TV code/);
});

test('TV campaign filters distinguish account inventory and public listings, including a reward-only outage', () => {
  const c = client();
  const data = c.previewState();
  data.snapshot.account.capabilities = {method:'android_tv',openRewardCampaigns:true,renewal:'refresh_token',discovery:'twitch_public_catalog'};
  data.snapshot.account.method = 'android_tv';
  data.snapshot.rewardCampaignsAvailable = false;
  data.snapshot.catalogUpdatedAt = '2026-10-05T12:00:00Z';
  data.snapshot.inventoryComplete = true;
  data.snapshot.rewardCampaignsStatus = 'unavailable';
  for (const [i, campaign] of data.snapshot.campaigns.entries()) {
    campaign.discoverySource = i === 0 ? 'account_inventory' : 'public_catalog';
    campaign.name = i === 0 ? 'Owned campaign' : 'Catalog campaign';
  }
  c.ui.campaignFilter = 'account_inventory';
  let campaigns = c.renderCampaigns(data);
  assert.match(campaigns, /Owned campaign/);
  assert.doesNotMatch(campaigns, />Catalog campaign</);
  assert.match(campaigns, /public reward listing is incomplete/);
  assert.match(campaigns, /Last public catalog scan/);
  assert.doesNotMatch(campaigns, /Times earned/);
  c.ui.campaignFilter = 'public_catalog';
  campaigns = c.renderCampaigns(data);
  assert.match(campaigns, />Catalog campaign</);
  assert.doesNotMatch(campaigns, />Owned campaign</);
  data.snapshot.rewardCampaignsAvailable = true;
  data.snapshot.rewardCatalogUpdatedAt = data.snapshot.catalogUpdatedAt;
  campaigns = c.renderCampaigns(data);
  assert.match(campaigns, /class="reward-row"/);
  assert.match(campaigns, /Public listings from SunkwiBOT/);
  assert.doesNotMatch(campaigns, /Times earned|returned for your account/);
  assert.match(c.renderSettings(data), /needs no browser service/);
  data.snapshot.account.statusText = 'TV renewal needs reconnection';
  assert.match(c.renderOverview(data), /TV renewal needs reconnection/);
  data.snapshot.account.capabilities.discovery = 'twitch';
  assert.doesNotMatch(c.renderCampaigns(data), /data-filter="public_catalog"/);
  assert.equal(c.ui.campaignFilter, 'all');
});

test('an approved TV code shows verification while a connected empty inventory has its own guidance', () => {
  const c = client(), data = c.previewState();
  data.snapshot.campaigns = [];
  data.snapshot.inventoryComplete = true;
  assert.match(c.renderCampaigns(data), /latest check returned no timed campaigns/);
  data.snapshot.inventoryComplete = false;
  assert.match(c.renderCampaigns(data), /coverage is still incomplete/);
  data.snapshot.account = {state:'verifying', method:'android_tv', authenticated:false, verificationExpiresAt:new Date().toISOString(), statusText:'Checking your Twitch account'};
  data.snapshot.phase = 'waitingfornetwork';
  const view = c.renderOverview(data);
  assert.match(view, /Twitch approved/);
  assert.match(view, /Verification ends by/);
  assert.doesNotMatch(view, /Copy code|Request a new TV code|Open Twitch activation/);
  data.snapshot.account.state = 'renewing';
  data.snapshot.phase = 'stopped';
  assert.match(c.renderOverview(data), /Renewing your <em>TV sign-in/);
});

test('TV expiry offers same method retry and browser fallback', async () => {
  const requests = [];
  const c = client(async (path) => {
    requests.push(path);
    return {ok:true,json:async () => c.ui.data};
  });
  const data = c.previewState();
  data.snapshot.account = {authenticated:false,method:'android_tv',state:'expired',statusText:'TV code expired'};
  data.snapshot.phase = 'error';
  data.snapshot.miningActive = false;
  c.ui.data = data; c.ui.preview = false;
  const html = c.renderOverview(data);
  assert.match(html, /Request a new TV code/);
  assert.match(html, /Use browser login/);
  await c.handleClick({target:{closest:selector => selector === '[data-action]' ? {dataset:{action:'replace-code'}} : null}});
  assert.equal(requests[0], '/api/auth/tv/start');
});

test('unknown campaign progress and absent current sessions do not promise an ETA', () => {
  const c = client(); const data = c.previewState();
  for (const campaign of data.snapshot.campaigns) for (const drop of campaign.drops) drop.progressKnown = false;
  const html = c.renderCampaigns(data) + c.renderQueue(data.snapshot);
  assert.doesNotMatch(html, /\d+m left/);
  const campaign = data.snapshot.campaigns[0]; const drop = {...campaign.drops[0],progressKnown:true};
  const watch = c.renderWatchCard(campaign, drop, data.snapshot.currentChannel, [], false, 'no_active_drop');
  assert.match(watch, /Last confirmed progress; earning not confirmed/);
  assert.doesNotMatch(watch, /done |m left/);
});

test('account overview identifies the viewer separately from the watched channel', () => {
  const c = client();
  const data = c.previewState();
  for (const html of [c.renderOverview(data), c.renderSettings(data)]) {
    assert.match(html, /@cozy_collector/);
    assert.match(html, /ID 123456789 · Browser sign-in/);
    assert.match(html, /Preview account/);
  }
  assert.match(c.renderOverview(data), /data-view="settings"[^>]*>Account settings/);
  c.ui.preview = false;
  assert.match(c.renderAccountOverview(data.snapshot.account), /Signed in to Twitch/);
  assert.doesNotMatch(c.renderAccountOverview(data.snapshot.account), /WillowByte/);
});

test('account overview safely escapes identity and handles older and signed-out sessions', () => {
  const c = client();
  const account = {authenticated:true, username:'<img>&"', userId:'<id>', method:'device'};
  const html = c.renderAccountOverview(account);
  assert.match(html, /@&lt;img&gt;&amp;&quot;/);
  assert.match(html, /ID &lt;id&gt;/);
  assert.doesNotMatch(html, /<img>|<id>/);
  assert.match(c.renderAccountOverview({...account, username:null}), /Twitch account/);
  assert.match(c.renderAccountOverview({authenticated:true}), /Username unavailable/);
  assert.equal(c.renderAccountOverview({...account, authenticated:false}), '');
  const data = c.previewState();
  data.snapshot.account = {...account, authenticated:false};
  assert.doesNotMatch(c.renderOverview(data), /account-overview/);
  assert.doesNotMatch(c.renderSettings(data), /account-overview/);
});

test('browser pairing explains helper renewal and safely renders the code', () => {
  const c = client();
  const html = c.renderBrowserLoginHero({oauthCode:'<code>&"',expiresAt:null,method:'browser'});
  assert.match(html,/download="login-helper.mjs"/);
  assert.match(html,/Keep the helper running/);
  assert.match(html,/&lt;code&gt;&amp;&quot;/);
  assert.doesNotMatch(html,/<code>&/);
  assert.match(c.renderLoginPreparingHero({method:'browser'}),/Verifying your/);
});

test('login choices explain optional Docker setup and retain desktop fallback', () => {
  const c = client();
  assert.match(c.renderLoginOptions(), /compose.browser.yaml/);
  assert.match(c.renderLoginOptions(), /Use desktop helper/);
  c.ui.dashboardLoginAvailable = true;
  assert.match(c.renderLoginOptions(), /href="\/browser-login.html"/);
  assert.match(c.renderLoginOptions(), /Sign in to Twitch in Docker/);
  assert.doesNotMatch(c.renderLoginOptions(), /docker compose/);
});

test('campaign names link to their own Twitch campaign across list, watch card and queue', () => {
  const c = client();
  const data = c.previewState();
  const campaign = data.snapshot.campaigns[0];
  campaign.name = 'Reward <week> & "friends"';
  data.snapshot.selectionPreview = [campaign.id];
  for (const html of [c.renderCampaigns(data), c.renderQueue(data.snapshot),
    c.renderWatchCard(campaign, campaign.drops[0], null)]) {
    assert.ok(html.includes(`class="campaign-link" href="${campaign.campaignUrl}"`));
    assert.match(html, /target="_blank" rel="noopener noreferrer" aria-label="Open Reward &lt;week&gt; &amp; &quot;friends&quot; campaign on Twitch \(opens in a new tab\)"/);
    assert.match(html, /<span>Reward &lt;week&gt; &amp; &quot;friends&quot;<\/span>/);
    assert.doesNotMatch(html, /<week>/);
  }
});

test('missing and unsafe campaign URLs leave escaped, noninteractive names', () => {
  const c = client();
  for (const campaignUrl of [null, '', '/relative', 'javascript:alert(1)',
    'http://www.twitch.tv/drops/campaigns', 'https://twitch.tv.example.com/', 'https://example.com/']) {
    assert.equal(c.renderCampaignLink({name:'<Campaign>', campaignUrl}), '&lt;Campaign&gt;');
  }
});

test('category search waits for two characters, caps matches and honors linked scope', () => {
  const c = client();
  const data = c.previewState();
  c.ui.gameScope = 'all';
  c.ui.gameSearch = 'p';
  assert.doesNotMatch(c.renderGamePriorities(data), /class="game-result"/);
  c.ui.gameSearch = 'pa';
  assert.match(c.renderGamePriorities(data), /data-game="Palia"/);
  c.ui.gameScope = 'linked';
  assert.doesNotMatch(c.renderGamePriorities(data), /data-game="Palia"/);
  c.ui.gameScope = 'all';
  data.snapshot.campaigns = Array.from({length: 40}, (_, i) => ({gameName: `Game ${i}`}));
  c.ui.gameSearch = 'game';
  assert.equal((c.renderGamePriorities(data).match(/class="game-result"/g) || []).length, 8);
});

test('saved categories without campaigns remain ordered and escaped', () => {
  const c = client();
  const data = c.previewState();
  c.ui.gameScope = 'all';
  data.settings.selectedGamePriority = ['Absent <script>', 'Warframe'];
  const html = c.renderGamePriorities(data);
  assert.match(html, /Absent &lt;script&gt;/);
  assert.doesNotMatch(html, /<script>/);
  assert.match(html, /Waiting for a campaign/);
  assert.ok(html.indexOf('Absent &lt;script&gt;') < html.indexOf('Priority position for Warframe'));
  c.ui.gameSearch = 'WARFRAME';
  assert.match(c.renderGamePriorities(data), /Already prioritized/);
});

test('remote search is explicit, validates minimum length, and ignores superseded responses', async () => {
  const requests = [];
  const c = client((url, options) => new Promise(resolve => requests.push({url, options, resolve})));
  c.ui.preview = false;
  c.ui.gameSearch = 'a';
  await c.searchTwitchCategories();
  assert.equal(requests.length, 0);
  c.ui.gameSearch = 'Old query';
  const oldRequest = c.searchTwitchCategories();
  await c.searchTwitchCategories();
  assert.equal(requests.length, 1);
  assert.match(requests[0].url, /q=Old%20query$/);
  c.cancelGameSearch();
  assert.equal(requests[0].options.signal.aborted, true);
  c.ui.gameSearch = 'New query';
  const newRequest = c.searchTwitchCategories();
  requests[1].resolve({ok:true, json: async () => ({categories:[{id:'2',name:'New Game'}]})});
  await newRequest;
  requests[0].resolve({ok:true, json: async () => ({categories:[{id:'1',name:'Old Game'}]})});
  await oldRequest;
  assert.equal(c.ui.gameResults[0].name, 'New Game');
  assert.equal(c.ui.gameResultQuery, 'New query');
  assert.equal(c.ui.gameSearchLoading, false);
});

test('Twitch results without campaigns can be added and are safely escaped', () => {
  const c = client();
  const data = c.previewState();
  data.snapshot.campaigns = [];
  c.ui.gameSearch = 'Future';
  c.ui.gameResultQuery = 'Future';
  c.ui.gameResults = [{id:'42',name:'Future <Game>'}];
  const html = c.renderGamePriorities(data);
  assert.match(html, /data-game="Future &lt;Game&gt;"/);
  assert.match(html, /No campaign loaded/);
  assert.match(html, /\+ Add/);
  assert.doesNotMatch(html, /<Game>/);
});

test('remote errors are visible and allow retry without stale results', async () => {
  const c = client(async () => ({ok:false, json:async () => ({error:'Search unavailable'})}));
  c.ui.preview = false;
  c.ui.gameSearch = 'Future';
  await c.searchTwitchCategories();
  assert.equal(c.ui.gameSearchError, 'Search unavailable');
  assert.equal(c.ui.gameResults.length, 0);
  assert.equal(c.ui.gameSearchLoading, false);
  assert.match(c.renderGamePriorities(c.previewState()), /Search unavailable/);
  c.cancelGameSearch();
  assert.equal(c.ui.gameSearchError, '');
  const offline = client(async () => { throw new TypeError('Failed to fetch'); });
  offline.ui.preview = false;
  offline.ui.gameSearch = 'Future';
  await offline.searchTwitchCategories();
  assert.match(offline.ui.gameSearchError, /Could not reach the local server/);
  assert.equal(offline.ui.gameSearchLoading, false);
});

test('short catalog searches stay capped while four characters expose fifty results and paging', async () => {
  const categories = Array.from({length:50}, (_, i) => ({id:String(i),name:`Star ${i}`}));
  const c = client(async () => ({ok:true, json:async () => ({categories,nextCursor:'NTA='})}));
  c.ui.preview = false;
  for (const query of ['st', 'sta', 'star']) {
    c.ui.gameSearch = query;
    await c.searchTwitchCategories();
    assert.equal(c.ui.gameResults.length, query.length < 4 ? 12 : 50);
    const html = c.renderGamePriorities(c.previewState());
    assert.equal((html.match(/class="game-result"/g) || []).length, query.length < 4 ? 12 : 50);
    assert.equal(html.includes('aria-label="Category search pages"'), query.length >= 4);
    assert.equal(c.ui.gameNextCursor, query.length < 4 ? null : 'NTA=');
  }
});

test('page navigation retains the previous page on failure and retries its cursor', async () => {
  const requests = [];
  let fail = false;
  const c = client(async (url) => {
    requests.push(url);
    if (fail) return {ok:false,json:async () => ({error:'Try again'})};
    const second = url.includes('&after=');
    return {ok:true,json:async () => ({categories:[{id:second?'2':'1',name:second?'Last':'First'}],nextCursor:second?null:'NTA='})};
  });
  c.ui.preview = false;
  c.ui.gameSearch = 'star';
  await c.searchTwitchCategories();
  fail = true;
  await c.searchTwitchCategories(1);
  assert.equal(c.ui.gamePage, 0);
  assert.equal(c.ui.gameResults[0].name, 'First');
  assert.equal(c.ui.gameNextCursor, 'NTA=');
  fail = false;
  await c.searchTwitchCategories(1);
  assert.match(requests[2], /after=NTA%3D$/);
  assert.equal(c.ui.gamePage, 1);
  assert.equal(c.ui.gameResults[0].name, 'Last');
  assert.equal(c.ui.gameNextCursor, null);
  await c.searchTwitchCategories(0);
  assert.equal(c.ui.gamePage, 0);
  assert.equal(c.ui.gameResults[0].name, 'First');
  assert.doesNotMatch(requests[3], /after=/);
  c.cancelGameSearch();
  assert.equal(c.ui.gameNextCursor, null);
  assert.equal(c.ui.gamePageCursors.length, 1);
});

test('old page responses cannot overwrite a new query and cursor loops are rejected', async () => {
  let resolvePage;
  const c = client((url) => url.includes('&after=')
    ? new Promise(resolve => { resolvePage = resolve; })
    : Promise.resolve({ok:true,json:async () => ({categories:[{name:'First'}],nextCursor:'NTA='})}));
  c.ui.preview = false;
  c.ui.gameSearch = 'star';
  await c.searchTwitchCategories();
  const old = c.searchTwitchCategories(1);
  c.cancelGameSearch();
  c.ui.gameSearch = 'game';
  await c.searchTwitchCategories();
  resolvePage({ok:true,json:async () => ({categories:[{name:'Old page'}],nextCursor:null})});
  await old;
  assert.equal(c.ui.gameResultQuery, 'game');
  assert.equal(c.ui.gamePage, 0);
  assert.equal(c.ui.gameResults[0].name, 'First');
  const loop = c.searchTwitchCategories(1);
  resolvePage({ok:true,json:async () => ({categories:[{name:'Repeated'}],nextCursor:'NTA='})});
  await loop;
  assert.match(c.ui.gameSearchError, /repeated or invalid page/);
  assert.equal(c.ui.gamePage, 0);
});

test('campaigns page renders at most 24 rows and clamps stale page positions', () => {
  const c = client();
  const data = c.previewState();
  data.snapshot.campaigns = Array.from({length: 70}, (_, i) => ({...data.snapshot.campaigns[0], id: `c${i}`}));
  assert.equal((c.renderCampaigns(data).match(/<article class="campaign-row/g) || []).length, 24);
  c.ui.campaignPage = 2;
  assert.equal((c.renderCampaigns(data).match(/<article class="campaign-row/g) || []).length, 22);
  c.ui.campaignSearch = 'nothing matches';
  assert.match(c.renderCampaigns(data), /No campaigns match/);
  assert.equal(c.ui.campaignPage, 0);
});

test('campaign search explains a matching drop or reward without treating it as markup', () => {
  const c = client();
  const data = c.previewState();
  const drop = data.snapshot.campaigns[0].drops[0];
  drop.rewards[0].name = 'New <img> trail';
  c.ui.campaignSearch = '  NEW <IMG> ';
  const result = c.renderCampaigns(data);
  assert.match(result, /Reward · New &lt;img&gt; trail/);
  assert.doesNotMatch(result, /<img>|Meadow Market/);
  c.ui.campaignSearch = drop.name;
  assert.match(c.renderCampaigns(data), /Drop · Iridescent Trail/);
  c.ui.campaignFilter = 'excluded';
  assert.match(c.renderCampaigns(data), /No campaigns match/);
});

test('history filters search the full account, clamp pages and reset with account changes', () => {
  const c = client();
  const data = c.previewState();
  c.applyState(data);
  c.ui.historyAccount = data.snapshot.account.userId;
  c.ui.historyRecords = Array.from({length:51}, (_,i) => ({
    game:'Game', reward:'Reward ' + i, campaign:'Autumn ' + i, state:i === 50 ? 'pending' : 'confirmed'
  }));
  const first = c.renderHistory(data);
  assert.equal((first.match(/class="drop-item"/g) || []).length, 50);
  assert.doesNotMatch(first, /Reward 50/);
  c.ui.historyPage = 1;
  assert.match(c.renderHistory(data), /Reward 50/);
  c.ui.historyFilter = 'pending';
  c.ui.historySearch = 'AUTUMN 50';
  const filtered = c.renderHistory(data);
  assert.match(filtered, /Reward 50/);
  assert.doesNotMatch(filtered, /Reward 49/);
  assert.equal(c.ui.historyPage, 0);
  const other = c.previewState();
  other.snapshot.account.userId = '999';
  c.applyState(other);
  assert.equal(c.ui.historyFilter, 'all');
  assert.equal(c.ui.historySearch, '');
  assert.doesNotMatch(c.renderHistory(other), /Reward 50|AUTUMN/);
});

test('queue uses only the server selection preview in its supplied order', () => {
  const c = client();
  const data = c.previewState();
  data.snapshot.selectionPreview = ['harbor-lights', 'solstice-relay'];
  const html = c.renderQueue(data.snapshot);
  assert.ok(html.indexOf('Sea of Thieves') < html.indexOf('Warframe'));
  assert.doesNotMatch(html, /No Man|Palia/);
  data.snapshot.selectionPreview = [];
  assert.match(c.renderQueue(data.snapshot), /Nothing queued/);
});

test('queue uses the selected drop and wanted reward art with confirmed or unknown minutes', () => {
  const c = client();
  const data = c.previewState();
  const campaign = data.snapshot.campaigns[1];
  data.snapshot.selectionPreview = [campaign.id];
  const drop = campaign.drops[1];
  campaign.nextDropId = drop.id;
  campaign.gameBoxArtUrl = 'https://example.test/game.png';
  drop.currentMinutes = 13;
  drop.rewards = [
    {name: 'Skin', type: 'DIRECT_ENTITLEMENT', imageUrl: 'https://example.test/skin.png'},
    {name: '<Chat badge>', type: 'BADGE', imageUrl: 'https://example.test/badge.png'},
  ];
  let html = c.renderQueue(data.snapshot, ['BADGE']);
  assert.match(html, /&lt;Chat badge&gt;/);
  assert.match(html, /src="https:\/\/example.test\/badge.png"/);
  assert.match(html, /13 of 60 min/);
  assert.match(html, /<progress[^>]+max="60" value="13"/);
  assert.doesNotMatch(html, /skin\.png|game\.png/);
  drop.progressKnown = false;
  drop.rewards[1].imageUrl = 'javascript:alert(1)';
  html = c.renderQueue(data.snapshot, ['BADGE']);
  assert.match(html, /Progress unknown · 60 min target/);
  assert.match(html, /game\.png/);
  assert.doesNotMatch(html, /javascript:|<progress|13 of/);
});

test('campaigns distinguish a deferred claim and show repeat counts by reward group', () => {
  const c = client();
  const data = c.previewState();
  const campaign = data.snapshot.campaigns[0];
  campaign.drops[0].awaitingAccountLink = true;
  c.ui.expandedCampaigns.add(campaign.id);
  const reward = data.snapshot.rewardCampaigns[0];
  assert.match(c.renderCampaigns(data), /Waiting for account link/);
  assert.match(c.renderCampaigns(data), /Times earned · 2/);
  reward.rewardGroups = [
    {rewardNames: ['<Badge>'], timesEarned: 0},
    {rewardNames: ['Emote'], timesEarned: 4},
    {rewardNames: ['Skin'], timesEarned: null},
  ];
  c.ui.expandedRewards.add(reward.id);
  const html = c.renderCampaigns(data);
  assert.match(html, /&lt;Badge&gt; · 0/);
  assert.match(html, /Emote · 4/);
  assert.match(html, /Skin · Unavailable/);
  assert.match(c.renderSettings(data), /aria-checked="false" aria-label="Prefer channels I follow"/);
});

test('open rewards are visible, escaped, collapsible and never shown as mining controls', () => {
  const c = client();
  const data = c.previewState();
  data.snapshot.campaigns = [];
  data.settings.selectedGamePriority = [];
  data.snapshot.rewardCampaigns[0].name = '<img onerror=alert(1)>';
  data.snapshot.rewardCampaigns[0].summary = '<script>unsafe</script>';
  data.snapshot.rewardCampaigns[0].rewardNames = ['<badge>'];
  const html = c.renderCampaigns(data);
  assert.match(html, /Open Reward Campaigns <span class="reward-count">1<\/span>/);
  assert.match(html, /&lt;img onerror=alert\(1\)&gt;/);
  assert.match(html, /&lt;script&gt;unsafe&lt;\/script&gt;/);
  assert.match(html, /&lt;badge&gt;/);
  assert.match(html, /id="reward-details-preview-reward" hidden/);
  c.ui.expandedRewards.add('preview-reward');
  assert.match(c.renderCampaigns(data), /id="reward-details-preview-reward" >/);
  assert.match(c.renderCampaigns(data), /aria-label="Hide details for &lt;img onerror=alert\(1\)&gt;" aria-expanded="true"/);
  assert.doesNotMatch(html, /data-action="toggle-priority"|data-action="toggle-exclusion"|<script>|% watched/);
  assert.match(html, /href="https:\/\/www.twitch.tv\/drops\/campaigns" target="_blank" rel="noopener noreferrer"/);
  c.ui.rewardsExpanded = false;
  assert.doesNotMatch(c.renderCampaigns(data), /class="reward-row"/);
  assert.match(c.renderCampaigns(data), /aria-expanded="false" aria-controls="rewardCampaignList"/);
  assert.match(c.renderCampaigns(data), /id="rewardCampaignList" hidden/);
});

test('reward dates, pagination and unavailable states remain separate from drop filters', () => {
  const c = client();
  const data = c.previewState();
  const reward = data.snapshot.rewardCampaigns[0];
  data.snapshot.rewardCampaigns = Array.from({length: 5}, (_, i) => ({...reward, id: `r${i}`}));
  data.snapshot.rewardCampaigns.push({...reward, name: 'Expired reward', endsAt: '2000-01-01T00:00:00Z'});
  data.snapshot.rewardCampaigns.push({...reward, name: 'Future reward', startsAt: '2100-01-01T00:00:00Z'});
  c.ui.campaignFilter = 'excluded';
  assert.equal((c.renderCampaigns(data).match(/class="reward-row"/g) || []).length, 4);
  assert.doesNotMatch(c.renderCampaigns(data), /Expired reward|Future reward/);
  c.ui.rewardPage = 1;
  assert.equal((c.renderCampaigns(data).match(/class="reward-row"/g) || []).length, 1);
  data.snapshot.rewardCampaignsAvailable = false;
  assert.match(c.renderCampaigns(data), /unavailable or incomplete/);
  data.snapshot.phase = 'loadinginventory';
  assert.match(c.renderCampaigns(data), /Refreshing reward campaigns/);
  data.snapshot.account.authenticated = false;
  assert.match(c.renderCampaigns(data), /Connect Twitch to load/);
  assert.doesNotMatch(c.renderCampaigns(data), /class="reward-row"/);
  data.snapshot.account.authenticated = true;
  data.snapshot.phase = 'idle';
  data.snapshot.rewardCampaignsAvailable = true;
  data.snapshot.rewardCampaigns = [];
  assert.match(c.renderCampaigns(data), /No open reward campaigns/);
  assert.equal(c.ui.rewardPage, 0);
});

test('TV catalog status and unknown progress are rendered without claiming account knowledge', () => {
  const c = client();
  const data = c.previewState();
  data.snapshot.inventoryStatus = 'Public catalog incomplete <script>';
  const campaign = data.snapshot.campaigns[0];
  campaign.linked = false; campaign.linkStatusKnown = false; campaign.publicCatalog = true;
  campaign.drops.forEach((drop) => { drop.progressKnown = false; });
  c.ui.expandedCampaigns.add(campaign.id);
  const html = c.renderCampaigns(data);
  assert.match(html, /Public catalog incomplete &lt;script&gt;/);
  assert.match(html, /Link unknown/);
  assert.match(html, /Progress incomplete/);
  assert.match(html, /Progress unknown/);
  assert.match(html, /\?\/120 min/);
  assert.doesNotMatch(html, /<script>/);
});

test('state events outrank older poll successes, failures and closed streams', async () => {
  for (const fails of [false,true]) {
    let resolve, calls = 0;
    const c = client(() => new Promise(done => { resolve = done; calls++; }));
    c.ui.preview = false;
    const poll = c.loadState();
    await c.loadState();
    assert.equal(calls, 1);
    c.connectEvents();
    const oldStream = c.ui.eventSource;
    c.connectEvents();
    c.ui.eventSource.emit({snapshot:{marker:"new"}});
    oldStream.emit({snapshot:{marker:"old"}});
    oldStream.onerror();
    resolve({ok:!fails, status:503, json:async () => ({snapshot:{marker:"late"}})});
    await poll;
    assert.equal(c.ui.data.snapshot.marker,"new");
    assert.equal(c.ui.connected,true);
    assert.equal(calls,1);
  }
});

test('a pending claim refresh cannot leak into a different account', async () => {
  let resolve;
  const c = client(() => new Promise(done => { resolve = done; }));
  c.ui.preview = false;
  const data = c.previewState();
  c.applyState(data);
  const pending = c.loadClaimHistory();
  const other = c.previewState();
  other.snapshot.account.userId = "999";
  c.applyState(other);
  resolve({ok:true,json:async () => ({userId:data.snapshot.account.userId, records:[{reward:"wrong-account"}]})});
  await pending;
  assert.doesNotMatch(c.renderHistory(other),/wrong-account/);
  other.snapshot.claimRevision = 2;
  const current = c.loadClaimHistory();
  resolve({ok:true,json:async () => ({userId:"999", records:[{reward:"New", state:"pending"}]})});
  await current;
  assert.equal(c.ui.historyRevision,2);
  assert.match(c.renderHistory(other),/Pending reconciliation/);
});

test('slow commands keep stop start stop in order and combine consecutive duplicates', async () => {
  const commands = [];
  const c = client(async path => {
    if (path !== "/api/state") commands.push(path);
    return {ok:true,json:async () => c.previewState()};
  });
  c.ui.preview = false;
  await Promise.all(["stop","stop","start","stop"].map(intent => c.command("/api/miner/"+intent)));
  assert.deepEqual(commands,["/api/miner/stop","/api/miner/start","/api/miner/stop"]);
});

test('session health separates expiry and retry information and escapes diagnostics', () => {
  const c = client();
  const data = c.previewState();
  data.snapshot.sessionHealth = {renewalMode:"docker_retained",validationIssue:"<untrusted>",proofExpiresAt:"2027-01-01T10:00:00Z"};
  const markup = c.renderSettings(data);
  for (const label of ["Session health","Retained Docker browser","OAuth expires","Unknown","Browser proof expires",
      "check-session","upgradeRetainedBrowser","operationalAlerts","deadlineAware","&lt;untrusted&gt;"]) assert.ok(markup.includes(label), label);
  assert.doesNotMatch(markup,/<untrusted>|Code expires/);
});
