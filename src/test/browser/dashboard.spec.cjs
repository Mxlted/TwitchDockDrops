const {test, expect} = require('@playwright/test');
const AxeBuilder = require('@axe-core/playwright').default;

test.beforeEach(async ({page}, info) => {
  await page.clock.setFixedTime(new Date('2026-10-05T12:00:00Z'));
  await page.addInitScript(theme => localStorage.setItem('twitch-dock-drops-theme', theme), info.project.metadata.theme);
  // No browser request can reach Twitch, external images or a real account.
  await page.route('**/*', route => new URL(route.request().url()).hostname === '127.0.0.1' ? route.continue() : route.abort());
});

test('login fixture states, campaign expansion and explicit blocked reasons', async ({page}) => {
  for (const variant of ['loggedout', 'preparing', 'code', 'expired']) {
    await page.goto(`/?preview=${variant}`);
    await expect(page.locator('#app')).toHaveAttribute('aria-busy', 'false');
    expect(await page.locator('#app').innerText()).not.toBe('');
    const scan = await new AxeBuilder({page}).withTags(['wcag2a', 'wcag2aa', 'wcag21aa']).analyze();
    expect.soft(scan.violations.map(v => v.id)).toEqual([]);
  }
  await page.goto('/?preview=active#campaigns');
  await page.evaluate(() => {
    ui.data.snapshot.campaigns[0].drops[0].blockedReason = 'Missing prerequisite: synthetic-parent';
    render();
  });
  await page.locator('[data-action="toggle-drops"]').first().click();
  await expect(page.getByText('Missing prerequisite: synthetic-parent')).toBeVisible();
  await page.getByLabel('Search campaigns').fill('no-such-campaign');
  await expect(page.locator('#app')).toContainText('No campaigns');
});

async function navigate(page, view) {
  await page.locator(`[data-view="${view}"]:visible`).first().click();
  await expect(page.locator('#app')).toHaveAttribute('aria-busy', 'false');
}

async function mockDashboard(page) {
  await page.goto('/?preview=active');
  const fixture = await page.evaluate(() => previewState());
  await page.route('**/api/state', route => route.fulfill({json:fixture}));
  await page.route('**/api/events', route => route.fulfill({contentType:'text/event-stream', body:': synthetic\n\n'}));
  return fixture;
}

test('slow login options do not block startup, and retry replaces stale watch information', async ({page}) => {
  const fixture = await mockDashboard(page);
  let release;
  const gate = new Promise(resolve => {release = resolve;});
  await page.route('**/api/auth/options', async route => {
    await gate;
    return route.fulfill({json:{dashboard:true}});
  });
  let online = false;
  await page.route('**/api/state', route => online ? route.fulfill({json:fixture}) : route.abort());
  await page.goto('/');
  await expect(page.getByRole('button', {name:'Refresh inventory'})).toBeDisabled();
  await expect(page.locator('#minerPill')).toContainText('Reconnecting');
  online = true;
  await page.getByRole('button', {name:'Retry now'}).click();
  await expect(page.locator('.watch-progress')).toContainText('Est. finish');
  release();
  online = false;
  await page.evaluate(() => loadState(true));
  await expect(page.locator('#offlineBanner')).toBeVisible();
  await expect(page.locator('#watchHeading')).toHaveText('Last known progress');
  await expect(page.locator('.watch-progress')).not.toContainText('Est. finish');
  await expect(page.locator('.live-label')).toHaveCount(0);
  online = true;
  await page.evaluate(() => loadState(true));
  await expect(page.locator('#offlineBanner')).toBeHidden();
  await expect(page.locator('.watch-progress')).toContainText('Est. finish');
  await expect(page.locator('.live-label')).toBeVisible();
});

test('search preserves the native field, its undo history and the unchanged miner status', async ({page}) => {
  await page.goto('/?preview=active#campaigns');
  await page.keyboard.press('Tab');
  await expect(page.locator('.skip-link')).toBeFocused();
  await page.keyboard.press('Enter');
  await expect(page.locator('#app')).toBeFocused();
  await expect(page).toHaveURL(/#campaigns$/);
  await page.getByRole('button', {name:'Manage order'}).click();
  for (const id of ['gameSearch','campaignSearch','historySearch']) {
    if (id === 'historySearch') {
      await navigate(page, 'history');
      await expect(page.locator('#pageTitle')).toBeFocused();
    }
    const field = page.locator('#'+id);
    await field.focus();
    await page.evaluate(() => {
      window.searchField = document.activeElement;
      window.pillText = document.querySelector('#minerPillLabel').firstChild;
    });
    const query = 'Solstice';
    await page.keyboard.type(query);
    await expect(field).toHaveValue(query);
    expect(await page.evaluate(() => document.activeElement === window.searchField)).toBe(true);
    expect(await page.evaluate(() => document.querySelector('#minerPillLabel').firstChild === window.pillText)).toBe(true);
    // Chromium can group a typing run or give each keystroke its own undo step.
    let typed = query;
    while (typed) {
      await page.keyboard.press('ControlOrMeta+z');
      const undone = await field.inputValue();
      expect(typed.startsWith(undone)).toBe(true);
      expect(undone.length).toBeLessThan(typed.length);
      typed = undone;
    }
    await expect(field).toHaveValue('');
  }
});

test('rejected timing and rank changes revert to saved values, and updated dialogs restore focus', async ({page}) => {
  const fixture = await mockDashboard(page);
  await page.route('**/api/settings', route => route.fulfill({status:400,json:{error:'Timing rejected'}}));
  await page.route('**/api/priorities/set', route => route.fulfill({status:409,json:{error:'Rank rejected'}}));
  await page.goto('/#campaigns');
  await page.getByRole('button',{name:'Manage order'}).click();
  const rank = page.locator('[data-priority-game]').first();
  await rank.fill('2');
  await rank.press('Tab');
  await expect(page.locator('#toastRegion')).toContainText('Rank rejected');
  await expect(rank).toHaveValue('1');
  await navigate(page, 'settings');
  const slider = page.getByRole('slider',{name:'Progress check'});
  await slider.press('ArrowRight');
  await expect(page.locator('#toastRegion')).toContainText('Timing rejected');
  await expect(slider).toHaveValue(String(fixture.settings.watchIntervalSeconds));
  await expect(slider).toHaveAttribute('aria-valuetext', fixture.settings.watchIntervalSeconds+' seconds');
  await expect(page.locator('#watchIntervalSecondsOutput')).toHaveText(fixture.settings.watchIntervalSeconds+' seconds');
  const opener = page.getByRole('button',{name:'Reset settings',exact:true});
  await opener.click();
  await page.evaluate(() => { ui.data.server.uptimeSeconds += 1000; render(); });
  await page.keyboard.press('Escape');
  await expect(opener).toBeFocused();
});

test('sign-in waits for a usable frame and lets the keyboard leave the viewer', async ({page}) => {
  let ready = false;
  const inputs = [];
  await page.goto('/?preview=loggedout');
  const image = await page.evaluate(() => document.createElement('canvas').toDataURL('image/jpeg').split(',')[1]);
  await page.route('**/api/auth/dashboard/**', route => {
    const {pathname} = new URL(route.request().url());
    if (pathname.endsWith('/status')) return route.fulfill({json:{id:'fixture',state:'interactive',remainingSeconds:120}});
    if (pathname.endsWith('/frame')) return route.fulfill({json:{image:ready ? image : 'YWJj'}});
    inputs.push(pathname);
    return route.abort();
  });
  await page.goto('/browser-login.html');
  await expect(page.locator('#frameStatus')).toContainText('Waiting for a new browser image');
  await expect(page.locator('#viewerControls')).toBeHidden();
  ready = true;
  await expect(page.locator('#screen')).toBeVisible();
  await page.locator('#screen').focus();
  await page.keyboard.press('Escape');
  await expect(page.locator('#typing')).toBeFocused();
  await page.keyboard.press('Tab');
  await expect(page.getByRole('button',{name:'Next field'})).toBeFocused();
  expect(inputs).toEqual([]);
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  const scan = await new AxeBuilder({page}).withTags(['wcag2a','wcag2aa','wcag21aa']).analyze();
  expect(scan.violations.map(v => v.id)).toEqual([]);
});

test('TV approval and campaign sources remain accessible across live updates', async ({page}) => {
  await page.goto('/?preview=active');
  await page.evaluate(() => {
    ui.data.snapshot.account = {authenticated:false, method:'android_tv', state:'verifying', statusText:'Checking your Twitch account'};
    ui.data.snapshot.phase = 'authenticating';
    render();
  });
  await expect(page.getByRole('heading', {name:'Twitch approved your code.'})).toBeVisible();
  await expect(page.getByRole('button', {name:'Request a new TV code'})).toHaveCount(0);
  await page.evaluate(() => {
    ui.data = previewState();
    const snap = ui.data.snapshot;
    snap.account.method = 'android_tv';
    snap.account.capabilities = {discovery:'twitch_public_catalog', openRewardCampaigns:true};
    snap.inventoryComplete = true;
    snap.catalogUpdatedAt = snap.rewardCatalogUpdatedAt = new Date().toISOString();
    snap.campaigns.forEach((c, i) => { c.discoverySource = i === 0 ? 'account_inventory' : 'public_catalog'; });
    showView('campaigns');
  });
  const account = page.getByRole('button', {name:'In my inventory', exact:true});
  await account.focus();
  await page.keyboard.press('Enter');
  await expect(page.locator('.campaign-row')).toHaveCount(1);
  await page.evaluate(() => { ui.data.snapshot.inventoryStatus = 'Synthetic partial inventory.'; render(); });
  await expect(account).toBeFocused();
  const catalog = page.getByRole('button', {name:'Catalog discoveries'});
  await catalog.click();
  await expect(catalog).toHaveAttribute('aria-pressed', 'true');
  await expect(page.locator('.campaign-row').first()).toContainText('Public catalog');
  await expect(page.locator('.reward-panel')).toContainText('Public listings from SunkwiBOT');
  await expect(page.locator('.reward-panel')).not.toContainText('Times earned');
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true);
  const scan = await new AxeBuilder({page}).withTags(['wcag2a', 'wcag2aa', 'wcag21aa']).analyze();
  expect(scan.violations.map(v => v.id)).toEqual([]);
});

test('navigation, reward reasons, themes, layouts and automatic accessibility', async ({page}, info) => {
  await page.goto('/?preview=active');
  await expect(page.locator('html')).toHaveAttribute('data-theme', info.project.metadata.theme);
  for (const view of ['overview', 'campaigns', 'history', 'activity', 'settings']) {
    await navigate(page, view);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1)).toBeTruthy();
    const scan = await new AxeBuilder({page}).withTags(['wcag2a', 'wcag2aa', 'wcag21aa']).analyze();
    expect.soft(scan.violations.map(v => ({id:v.id, nodes:v.nodes.map(n => n.target)}))).toEqual([]);
  }
  await expect(page.getByRole('heading', {name: 'Reward filters'})).toBeVisible();
  await page.locator('#excludedRewardNames').fill('Rare reward');
  await page.evaluate(() => { ui.data.snapshot.error = 'Synthetic state update'; render(); });
  await expect(page.locator('#excludedRewardNames')).toBeFocused();
  await expect(page.locator('#excludedRewardNames')).toHaveValue('Rare reward');
  await page.keyboard.press('Tab');
  await expect(page.getByRole('button', {name:'Save reward filters'})).toBeFocused();
  await expect(page.locator('#filterStatus')).toHaveText('Unsaved changes');
  await page.getByRole('button', {name:'Discard changes'}).click();
  await expect(page.locator('#excludedRewardNames')).toHaveValue('');
  await expect(page.locator('#excludedRewardNames')).toBeFocused();
  await expect(page.locator('#filterStatus')).toBeEmpty();
});

test('discard works before any live update, and a failed save leaves the draft intact', async ({page}) => {
  await page.goto('/?preview=active');
  const fixture = await page.evaluate(() => previewState());
  await page.route('**/api/state', route => route.fulfill({json:fixture}));
  await page.route('**/api/events', route => route.fulfill({contentType:'text/event-stream', body:': synthetic\n\n'}));
  await page.route('**/api/settings', route => route.fulfill({status:400, json:{error:'Synthetic save failure'}}));
  await page.goto('/#settings');
  const names = page.locator('#excludedRewardNames');
  await names.fill('First draft');
  await page.getByRole('button', {name:'Discard changes'}).click();
  await expect(names).toHaveValue('');
  await names.fill('Second draft');
  await page.getByRole('checkbox', {name:'EMOTE'}).check();
  await page.getByRole('button', {name:'Save reward filters'}).click();
  await expect(page.locator('#toastRegion')).toContainText('Synthetic save failure');
  await page.evaluate(() => { ui.data.snapshot.campaigns = []; render(); });
  await expect(names).toHaveValue('Second draft');
  await expect(page.getByRole('checkbox', {name:'EMOTE'})).toBeChecked();
  await expect(page.locator('#filterStatus')).toHaveText('Unsaved changes');
});

test('live progress is visible on arrival and channel search can be dismissed without switching', async ({page}) => {
  await page.goto('/?preview=active');
  await expect(page.locator('.watch-percent')).toHaveText('62%');
  await expect(page.locator('.watch-progress')).toBeInViewport({ratio:1});
  const details = page.getByRole('button', {name:/Campaign drops/});
  await details.click();
  await expect(page.locator('#activeCampaignDrops')).toBeHidden();
  await page.evaluate(() => {
    ui.data.snapshot.activeDrop.progressKnown = false;
    ui.data.snapshot.channelSearchInProgress = true;
    render();
  });
  await expect(details).toBeFocused();
  await expect(page.locator('.watch-progress')).toContainText('Progress unknown');
  await expect(page.locator('.watch-progress')).not.toContainText('Est. finish');
  await expect(page.locator('.watch-percent')).toHaveCount(0);
  const picker = page.locator('[data-action="find-channel"]');
  await picker.click();
  await expect(page.locator('#channelPicker')).toContainText('Finding compatible live channels');
  await page.keyboard.press('Escape');
  await expect(picker).toBeFocused();
  await page.evaluate(() => { ui.data.snapshot.channelSearchInProgress = false; render(); });
  await expect(page.locator('#channelPicker')).toBeHidden();
  await expect(picker).toHaveAttribute('aria-expanded', 'false');
  await picker.click();
  await expect(page.locator('.channel-option')).toHaveCount(2);
  await page.locator('.channel-option').first().focus();
  await page.keyboard.press('Escape');
  await expect(picker).toBeFocused();
  await expect(page.locator('#minerPill')).toContainText('WillowByte');
  await expect(details).toHaveAttribute('aria-expanded', 'false');
  await details.click();
  await expect(page.locator('#activeCampaignDrops')).toBeVisible();
});

test('campaigns surface matching rewards, clear filters and keep the priority editor usable', async ({page}) => {
  await page.goto('/?preview=active#campaigns');
  const search = page.getByLabel('Search campaigns');
  await expect(search).toBeInViewport({ratio:1});
  await expect(page.locator('#priorityEditor')).toBeHidden();
  await search.fill('fern planter');
  await expect(page.locator('.campaign-row')).toHaveCount(1);
  await expect(page.locator('.match-label')).toHaveText('Reward · Soft Fern Planter');
  await page.getByRole('button', {name:'Linked', exact:true}).click();
  await expect(page.locator('#app')).toContainText('No campaigns match');
  await page.getByRole('button', {name:'Clear filters'}).click();
  await expect(search).toBeFocused();
  await expect(search).toHaveValue('');
  await expect(page.locator('.campaign-row')).toHaveCount(4);
  const manage = page.getByRole('button', {name:'Manage order'});
  await manage.click();
  await expect(page.locator('#priorityEditor')).toBeVisible();
  await page.locator('#gameSearch').fill('Twitch category');
  await page.getByRole('button', {name:'Collapse', exact:true}).click();
  await manage.click();
  await expect(page.locator('#gameSearch')).toHaveValue('Twitch category');
  const scan = await new AxeBuilder({page}).withTags(['wcag2a', 'wcag2aa', 'wcag21aa']).analyze();
  expect(scan.violations.map(v => v.id)).toEqual([]);
});

test('long lists and section shortcuts move keyboard focus clear of the header', async ({page}) => {
  await page.goto('/?preview=active#campaigns');
  await page.evaluate(() => {
    const snapshot = ui.data.snapshot;
    snapshot.campaigns = Array.from({length:25}, (_, i) => ({...snapshot.campaigns[0], id:'page-' + i}));
    render();
  });
  await page.getByRole('button', {name:'Next', exact:true}).click();
  await expect(page.locator('.campaign-row')).toHaveCount(1);
  await expect(page.locator('#campaignResults')).toBeFocused();
  await navigate(page, 'settings');
  await page.getByRole('button', {name:'Reward filters', exact:true}).click();
  await expect(page.locator('#rewardHeading')).toBeFocused();
  expect(await page.evaluate(() => document.querySelector('#rewardHeading').getBoundingClientRect().top >=
    document.querySelector('.topbar').getBoundingClientRect().bottom)).toBe(true);
  await navigate(page, 'activity');
  await page.getByRole('button', {name:'Jump to log'}).click();
  await expect(page.locator('#logHeading')).toBeFocused();
});

test('tablet navigation stays labeled, with room for long names at narrow widths', async ({page}) => {
  await page.setViewportSize({width:820, height:1000});
  await page.goto('/?preview=active');
  const nav = page.getByRole('navigation', {name:'Primary navigation'});
  await expect(nav.getByRole('button', {name:'Claim history'})).toBeVisible();
  await page.evaluate(() => {
    const snapshot = ui.data.snapshot;
    snapshot.account.username = 'username'.repeat(8);
    snapshot.activeDrop.name = snapshot.activeCampaign.name = 'longname'.repeat(30);
    snapshot.currentChannel.name = 'channel'.repeat(8);
    snapshot.activity[0].detail = 'activity'.repeat(30);
  });
  for (const width of [820, 768, 320]) {
    await page.setViewportSize({width, height:900});
    for (const view of ['overview', 'campaigns', 'settings', 'activity']) {
      await page.evaluate(view => showView(view), view);
      expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1), view).toBe(true);
    }
  }
});

test('logged-out experimental login choice and keyboard dialog cancellation', async ({page}) => {
  await page.goto('/');
  await page.getByRole('button', {name:'Connect Twitch', exact:true}).click();
  await expect(page.getByRole('button', {name:'Get a TV sign-in code'})).toBeVisible();
  await expect(page.getByText(/experimental Android TV access/)).toBeVisible();
  // Never activate any login method.
  await navigate(page, 'settings');
  await page.getByRole('button', {name:'Reset settings', exact:true}).click();
  await expect(page.getByRole('dialog')).toBeVisible();
  await page.keyboard.press('Escape');
  await expect(page.getByRole('dialog')).not.toBeVisible();
  await expect(page.getByRole('button', {name:'Reset settings', exact:true})).toBeFocused();
});

test('Discord settings keep an unsaved secret through state updates and clear it on Escape', async ({page}) => {
  await page.goto('/?preview=active#settings');
  const opener = page.getByRole('button', {name:'Add webhook'});
  await opener.click();
  const input = page.getByLabel('Channel webhook URL');
  await input.fill('https://discord.com/api/webhooks/123/synthetic-only');
  await page.evaluate(() => { ui.data.snapshot.currentTask = 'Changed'; render(); });
  await expect(input).toBeFocused();
  await expect(input).toHaveValue(/synthetic-only$/);
  await page.keyboard.press('Escape');
  await expect(opener).toBeFocused();
  await opener.click();
  await expect(input).toHaveValue('');
});

test('replacement TV code keeps its identity without contacting OAuth', async ({page}) => {
  await page.goto('/?preview=code');
  const fixture = await page.evaluate(() => previewState());
  fixture.snapshot.account.method = 'android_tv';
  await page.route('**/api/state', route => route.fulfill({json:fixture}));
  await page.route('**/api/events', route => route.fulfill({contentType:'text/event-stream', body:': synthetic\n\n'}));
  const calls = [];
  await page.route('**/api/auth/**', route => {
    if (route.request().method() === 'POST') calls.push(new URL(route.request().url()).pathname);
    return route.fulfill({json:{ok:true}});
  });
  await page.goto('/');
  await page.getByRole('button', {name:'Request a new TV code', exact:true}).click();
  await expect.poll(() => calls).toEqual(['/api/auth/tv/start']);
});

test('real isolated settings API saves filters and rejects invalid schema', async ({page}) => {
  await page.goto('/#settings');
  const savedType = await page.evaluate(async () => (await fetch('/api/settings', {method:'PUT', headers:{'Content-Type':'application/json'}, body:JSON.stringify({allowedRewardTypes:[' badge ', 'BADGE']})})).status);
  expect(savedType).toBe(200);
  await page.reload();
  await expect(page.getByRole('checkbox', {name:'BADGE', exact:true})).toBeChecked();
  await page.locator('#excludedRewardNames').fill('Badge\n badge \nRare');
  await page.getByRole('button', {name:'Save reward filters'}).click();
  await expect(page.getByText('Reward filters saved', {exact:true})).toBeVisible();
  await expect(page.locator('#filterStatus')).toBeEmpty();
  await page.reload();
  await expect(page.locator('#excludedRewardNames')).toHaveValue('Badge\nRare');
  const status = await page.evaluate(async () => (await fetch('/api/settings', {method:'PUT', headers:{'Content-Type':'application/json'}, body:JSON.stringify({allowedRewardTypes:[42]})})).status);
  expect(status).toBe(400);
  await page.getByRole('checkbox', {name:'BADGE', exact:true}).uncheck();
  await page.locator('#excludedRewardNames').fill('');
  await page.getByRole('button', {name:'Save reward filters'}).click();
});

test('history loads, escapes names, handles pending, errors and retry', async ({page}) => {
  await page.goto('/?preview=active');
  const fixture = await page.evaluate(() => previewState());
  let historyStatus = 'loading';
  let release;
  const gate = new Promise(resolve => {release = resolve;});
  await page.route('**/api/state', route => route.fulfill({json:fixture}));
  await page.route('**/api/events', route => route.fulfill({contentType:'text/event-stream', body:': synthetic\n\n'}));
  await page.route('**/api/claims', async route => {
    if (historyStatus === 'loading') await gate;
    if (historyStatus === 'error') return route.fulfill({status:503, json:{error:'Synthetic history failure'}});
    return route.fulfill({json:{records:historyStatus === 'empty' ? [] : [
      {reward:'<script>Reward</script>', campaign:'Campaign', game:'Game', state:'confirmed', recordedAt:'2026-10-05T12:00:00Z'},
      {reward:'Pending reward', campaign:'Campaign', game:'Game', state:'pending', recordedAt:'2026-10-05T12:01:00Z'},
    ]}});
  });
  await page.goto('/#history');
  await expect(page.getByRole('status').filter({hasText:'Loading claim history'})).toBeVisible();
  historyStatus = 'error'; release();
  await expect(page.getByRole('alert')).toContainText('Synthetic history failure');
  historyStatus = 'records';
  await page.getByRole('button', {name:'Refresh history'}).click();
  await expect(page.getByText('<script>Reward</script>', {exact:true})).toBeVisible();
  await expect(page.getByText('Pending reconciliation', {exact:true})).toBeVisible();
  await page.getByRole('button', {name:'Pending (1)'}).click();
  await expect(page.locator('.claim-list .drop-item')).toHaveCount(1);
  await page.getByLabel('Search claim history').fill('missing');
  await expect(page.locator('#app')).toContainText('No claims match');
  await page.getByRole('button', {name:'Clear filters'}).click();
  await expect(page.getByLabel('Search claim history')).toBeFocused();
  await expect(page.locator('.claim-list .drop-item')).toHaveCount(2);
  const scan = await new AxeBuilder({page}).withTags(['wcag2a', 'wcag2aa', 'wcag21aa']).analyze();
  expect(scan.violations.map(v => v.id)).toEqual([]);
  historyStatus = 'empty';
  await page.getByRole('button', {name:'Refresh history'}).click();
  await expect(page.getByText('No recorded claims yet.')).toBeVisible();
});
