// DockDrops browser login helper. Node.js 22.4+; no npm packages required.
// Request-context correlation follows rangermix/TwitchDropsMiner (MIT); see THIRD_PARTY_NOTICES.md.
/* MIT License - Copyright (c) 2024 DevilXD
Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:
The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.
THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE. */
import { spawn } from 'node:child_process';
import { mkdtemp, rm, access, chmod } from 'node:fs/promises';
import { tmpdir, homedir, platform } from 'node:os';
import { join, resolve, dirname } from 'node:path';
import { pathToFileURL } from 'node:url';
import { createInterface } from 'node:readline/promises';
import { createServer } from 'node:net';
import { setTimeout as sleep } from 'node:timers/promises';

const GQL = 'https://gql.twitch.tv/gql';
const INTEGRITY = 'https://gql.twitch.tv/integrity';
const CLIENT = 'kimne78kx3ncx6brgo4mv6wki5h1ko';
const HEADER_NAMES = new Set(['authorization', 'client-id', 'client-integrity', 'client-version',
  'client-session-id', 'x-device-id', 'device-id', 'accept-language']);
export class HelperError extends Error {}
export class TemporaryDashboardError extends HelperError {}
export class BrowserCommandError extends HelperError {
  constructor(method, code) {
    super(`Browser command ${method} failed (code ${Number.isInteger(code) ? code : 'unknown'}). Retry login or try another Chromium browser.`);
    this.method = method; this.code = code;
  }
}

export function dashboardUrl(value) {
  let url;
  try { url = new URL(value); } catch { throw new HelperError('Enter a complete dashboard URL.'); }
  const host = url.hostname;
  const octets = host.split('.').map(Number);
  const privateV4 = octets.length === 4 && octets.every(n => Number.isInteger(n) && n >= 0 && n <= 255) &&
    (octets[0] === 10 || octets[0] === 127 || (octets[0] === 172 && octets[1] >= 16 && octets[1] <= 31) ||
      (octets[0] === 192 && octets[1] === 168) || (octets[0] === 169 && octets[1] === 254));
  if (url.username || url.password || url.search || url.hash || url.pathname !== '/' ||
      !['http:', 'https:'].includes(url.protocol) ||
      (url.protocol === 'http:' && !(privateV4 || host === 'localhost' || host === '[::1]' || /^\[f[cd][0-9a-f]{2}:/i.test(host)))) {
    throw new HelperError('Use the trusted dashboard origin: private-network HTTP or verified HTTPS.');
  }
  return url.origin;
}

export class CaptureObservation {
  constructor(clock = () => Math.floor(Date.now() / 1000)) {
    this.clock = clock; this.requests = new Map(); this.responses = new Map(); this.issued = new Map(); this.campaigns = new Set();
  }
  async observe({ method, params }, body) {
    const id = params.requestId;
    if (this.requests.size + this.responses.size > 256) throw new HelperError('Browser capture exceeded its limit. Retry login.');
    if (method === 'Network.requestWillBeSent' && params.request.url === GQL && params.request.method === 'POST') {
      const headers = Object.fromEntries(Object.entries(params.request.headers).map(([k,v]) => [k.toLowerCase(),v]));
      if (headers['client-id'] === CLIENT && /^OAuth [A-Za-z0-9_-]+$/.test(headers.authorization || '') && headers['client-integrity']) {
        this.requests.set(id, Object.fromEntries(Object.entries(headers).filter(([k]) => HEADER_NAMES.has(k))));
      }
    } else if (method === 'Network.responseReceived' && params.type !== 'Preflight' && [GQL, INTEGRITY].includes(params.response.url)) {
      this.responses.set(id, params.response);
    } else if (method === 'Network.loadingFinished') {
      const response = this.responses.get(id);
      if (!response || response.status !== 200 || response.fromDiskCache || response.fromServiceWorker) {
        this.requests.delete(id); this.responses.delete(id); return;
      }
      // Unauthenticated GraphQL traffic and preflight replies do not contribute to a session.
      if (response.url === GQL && !this.requests.has(id)) { this.responses.delete(id); return; }
      let data;
      try { data = await body(id); }
      catch (error) {
        // Chromium can discard a response during navigation. A later, complete response is
        // required; never accept missing evidence or abort login for an evicted response.
        if (!(error instanceof BrowserCommandError) || error.method !== 'Network.getResponseBody' || error.code !== -32000) throw error;
        this.requests.delete(id); this.responses.delete(id); return;
      }
      this.responses.delete(id);
      if (response.url === INTEGRITY && typeof data?.token === 'string' && Number.isFinite(data.expiration)) {
        this.issued.set(data.token, [this.clock(), Math.floor(data.expiration / 1000)]);
        for (const [token, [, expiry]] of this.issued) if (expiry <= this.clock()) this.issued.delete(token);
        while (this.issued.size > 16) this.issued.delete(this.issued.keys().next().value);
      } else if (this.requests.has(id)) {
        const rows = Array.isArray(data) ? data : [data];
        if (rows.some(row => row && !row.errors?.length && Array.isArray(row.data?.currentUser?.dropCampaigns))) {
          this.campaigns.add(id);
          // Keep recent successful evidence, not every authenticated request for the browser's lifetime.
          while (this.campaigns.size > 16) {
            const oldest = this.campaigns.values().next().value;
            this.campaigns.delete(oldest); this.requests.delete(oldest);
          }
        } else this.requests.delete(id);
      }
    } else if (method === 'Network.loadingFailed') {
      this.requests.delete(id); this.responses.delete(id);
    }
  }
  bundle(userAgent, previousToken = null) {
    for (const [id, headers] of [...this.requests].reverse()) {
      const issued = this.issued.get(headers['client-integrity']);
      if (!issued || headers['client-integrity'] === previousToken || !this.campaigns.has(id) || issued[1] <= this.clock() + 60 || issued[1] > issued[0] + 86400) continue;
      return { version: 1, captured_at: issued[0], expires_at: issued[1], user_agent: userAgent, headers };
    }
    return null;
  }
}

// Observe from before login until cancellation. Issuance can precede Finish sign-in, and a
// later navigation may reuse that proof without issuing it again. Never invent its expiry.
export class BrowserCapture {
  constructor(cdp, userAgent) {
    this.cdp = cdp; this.userAgent = userAgent; this.observation = new CaptureObservation();
    this.failure = null;
    this.task = this.collect().catch(error => { this.failure = error; });
  }
  static async start(cdp) {
    await cdp.command('Network.enable', {maxTotalBufferSize:16777216, maxResourceBufferSize:4194304});
    await cdp.command('Network.setCacheDisabled',{cacheDisabled:true});
    const agent = (await cdp.command('Runtime.evaluate',{expression:'navigator.userAgent',returnByValue:true})).result.value;
    if (typeof agent !== 'string' || !agent.includes('Chrome/')) throw new HelperError('Unexpected browser response.');
    return new BrowserCapture(cdp, agent);
  }
  async collect() {
    for (;;) {
      const event = await this.cdp.event();
      if (!event) throw new HelperError('Browser disconnected.');
      await this.observation.observe(event, id => this.cdp.body(id));
    }
  }
  async wait(signal, previousToken = null, timeout = 120000) {
    signal.throwIfAborted();
    const abort = AbortSignal.any([signal, AbortSignal.timeout(timeout)]);
    await this.cdp.command('Page.navigate',{url:'https://www.twitch.tv/drops/campaigns'});
    let reloadAt = Date.now() + 30000;
    while (!abort.aborted) {
      if (this.failure) throw this.failure;
      const bundle = this.observation.bundle(this.userAgent, previousToken);
      if (bundle) return bundle;
      // Some page loads ask for campaigns before integrity is ready. Retry the page using
      // the same authenticated browser; only successful, correlated evidence is accepted.
      if (Date.now() >= reloadAt) {
        await this.cdp.command('Page.reload',{ignoreCache:true}); reloadAt = Date.now() + 30000;
      }
      await sleep(100,undefined,{signal:abort}).catch(error => { if (!abort.aborted) throw error; });
    }
    signal.throwIfAborted();
    throw new HelperError('Twitch did not provide verified Drops access within two minutes. Complete Twitch verification, then retry sign-in or use the desktop helper.');
  }
}

export class Cdp {
  constructor(socket, extraEvents = []) {
    this.closed = false;
    this.socket = socket; this.nextId = 0; this.pending = new Map(); this.events = []; this.waiter = null; this.networkRequests = new Set();
    socket.addEventListener('message', event => {
      if (typeof event.data !== 'string' || event.data.length > 8 * 1024 * 1024) { socket.close(); return; }
      let message; try { message = JSON.parse(event.data); } catch { socket.close(); return; }
      if (message.id) {
        const request = this.pending.get(message.id);
        if (request) { this.pending.delete(message.id); clearTimeout(request.timer); message.error ? request.reject(new BrowserCommandError(request.method, message.error.code)) : request.resolve(message.result); }
      } else if (extraEvents.includes(message.method)) {
        if (this.events.length >= 256) { socket.close(); return; }
        if (this.waiter) { this.waiter(message); this.waiter = null; } else this.events.push(message);
      } else if (message.method?.startsWith('Network.')) {
        // A Twitch page emits large amounts of unrelated telemetry and asset traffic.
        // Queue only the request/response/completion events needed for auth correlation.
        const {method, params = {}} = message, id = params.requestId;
        if (method === 'Network.requestWillBeSent') {
          if (![GQL,INTEGRITY].includes(params.request?.url) || params.request.method !== 'POST') return;
          this.networkRequests.add(id);
        } else if (method === 'Network.responseReceived') {
          if (params.type === 'Preflight' || !this.networkRequests.has(id)) return;
        } else if (method === 'Network.loadingFinished' || method === 'Network.loadingFailed') {
          if (!this.networkRequests.delete(id)) return;
        } else return;
        if (this.networkRequests.size > 256 || this.events.length >= 256) { socket.close(); return; }
        if (this.waiter) { this.waiter(message); this.waiter = null; } else this.events.push(message);
      }
    });
    socket.addEventListener('close', () => {
      this.closed = true;
      for (const item of this.pending.values()) { clearTimeout(item.timer); item.reject(new HelperError('Browser disconnected.')); }
      this.pending.clear(); if (this.waiter) { this.waiter(null); this.waiter = null; }
    });
  }
  static async open(url, port, signal, extraEvents = []) {
    signal.throwIfAborted();
    const parsed = new URL(url);
    if (parsed.protocol !== 'ws:' || parsed.hostname !== '127.0.0.1' || parsed.port !== String(port)) throw new HelperError('Unexpected browser control address.');
    const socket = new WebSocket(url);
    await new Promise((resolve, reject) => {
      const timer = setTimeout(() => { socket.close(); reject(new HelperError('Browser connection timed out.')); }, 10000);
      socket.addEventListener('open', () => { clearTimeout(timer); resolve(); }, {once:true});
      socket.addEventListener('error', () => { clearTimeout(timer); reject(new HelperError('Cannot connect to the owned browser.')); }, {once:true});
    });
    if (signal.aborted) { socket.close(); signal.throwIfAborted(); }
    signal.addEventListener('abort', () => socket.close(), { once: true });
    return new Cdp(socket, extraEvents);
  }
  command(method, params = {}, timeout = 15000) {
    if (this.socket.readyState !== WebSocket.OPEN) return Promise.reject(new HelperError('Browser disconnected.'));
    return new Promise((resolve, reject) => {
      const id = ++this.nextId;
      const timer = setTimeout(() => { this.pending.delete(id); reject(new HelperError('Browser command timed out.')); }, timeout);
      this.pending.set(id, {resolve,reject,timer,method});
      this.socket.send(JSON.stringify({id,method,params}));
    });
  }
  event() { return this.events.length ? Promise.resolve(this.events.shift()) : this.closed ? Promise.resolve(null) : new Promise(resolve => { this.waiter = resolve; }); }
  async body(id) {
    const reply = await this.command('Network.getResponseBody', {requestId:id});
    if (reply.body.length > 4 * 1024 * 1024) throw new HelperError('Browser response exceeded its limit.');
    try { return JSON.parse(reply.base64Encoded ? Buffer.from(reply.body,'base64').toString('utf8') : reply.body); }
    catch { return null; }
  }
  close() { this.socket.close(); }
}

export async function browserPort() {
  const server = createServer();
  await new Promise((resolve,reject) => { server.once('error',reject); server.listen(0,'127.0.0.1',resolve); });
  const port = server.address().port;
  await new Promise(resolve => server.close(resolve));
  return port;
}

export function initialPageTarget(targets) {
  if (!Array.isArray(targets) || targets.length > 32) throw new HelperError('Unexpected browser startup state.');
  const pages = targets.filter(target => target?.type === 'page' && target.url === 'about:blank' &&
    typeof target.webSocketDebuggerUrl === 'string');
  if (pages.length > 1) throw new HelperError('Unexpected browser startup state.');
  return pages[0] || null;
}

async function browserExecutable(explicit) {
  const candidates = explicit ? [resolve(explicit)] : platform() === 'win32' ? [
    join(process.env.PROGRAMFILES || 'C:/Program Files', 'Google/Chrome/Application/chrome.exe'),
    join(process.env['PROGRAMFILES(X86)'] || 'C:/Program Files (x86)', 'Microsoft/Edge/Application/msedge.exe'),
    join(process.env.LOCALAPPDATA || homedir(), 'Google/Chrome/Application/chrome.exe'),
  ] : platform() === 'darwin' ? [
    '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
    '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge',
  ] : ['/usr/bin/google-chrome','/usr/bin/chromium','/usr/bin/chromium-browser','/usr/bin/microsoft-edge'];
  for (const candidate of candidates) { try { await access(candidate); return candidate; } catch {} }
  throw new HelperError('Install native Chrome, Edge, or Chromium, or pass its executable as the second argument.');
}

export async function stopBrowser(child) {
  if (!child) return;
  if (platform() === 'win32') {
    if (child.exitCode !== null || child.signalCode !== null) return;
    const killer = spawn('taskkill', ['/PID', String(child.pid), '/T', '/F'], {stdio:'ignore', windowsHide:true});
    await new Promise(resolve => { killer.once('exit',resolve); killer.once('error',resolve); });
  } else {
    // An exited launcher can leave Chromium descendants in its owned process group.
    try { process.kill(-child.pid, 'SIGTERM'); } catch {}
  }
  if (child.exitCode === null && child.signalCode === null) {
    await Promise.race([new Promise(resolve => child.once('exit',resolve)), sleep(3000)]);
  }
  if (platform() !== 'win32') { try { process.kill(-child.pid, 'SIGKILL'); } catch {} }
}

export function containerRenderingArgs(container = process.env.DOCKDROPS_CONTAINER_BROWSER === 'true') {
  // Xvfb has no hardware GPU. Bound software GPU thread pressure while login and renewal overlap.
  return container ? ['--disable-gpu'] : [];
}

export async function startBrowser(executable, profile, args) {
  const child = spawn(executable, ['--user-data-dir=' + profile, '--no-first-run', '--no-default-browser-check',
    '--disable-background-mode', ...containerRenderingArgs(), ...args], { stdio:'ignore', detached:platform() !== 'win32', windowsHide:true,
    env: { ...process.env, XDG_CONFIG_HOME:join(profile,'config'), XDG_CACHE_HOME:join(profile,'cache') } });
  await new Promise((resolve, reject) => { child.once('spawn',resolve); child.once('error',() => reject(new HelperError('Cannot launch browser.'))); });
  return child;
}

export async function capture(executable, profile, signal, checkOnly = false, browserArgs = []) {
  await rm(join(profile,'DevToolsActivePort'), {force:true});
  const allocatedPort = await browserPort();
  const child = await startBrowser(executable, profile, ['--remote-debugging-address=127.0.0.1',
    `--remote-debugging-port=${allocatedPort}`,'--disable-dev-shm-usage',...browserArgs,'about:blank']);
  const timer = AbortSignal.timeout(120000);
  const abort = AbortSignal.any([signal,timer]);
  let cdp;
  try {
    let port;
    for (let i = 0; i < 200; i++) {
      abort.throwIfAborted();
      if (child.exitCode !== null) throw new HelperError('Browser exited during capture.');
      try {
        const ready = await fetch(`http://127.0.0.1:${allocatedPort}/json/version`, {redirect:'error',signal:AbortSignal.any([abort,AbortSignal.timeout(500)])});
        if (ready.ok) { port = allocatedPort; break; }
      } catch {}
      await sleep(100,undefined,{signal:abort});
    }
    if (!port) throw new HelperError('Browser did not start its local control connection.');
    const response = await fetch(`http://127.0.0.1:${port}/json/new?about:blank`, {method:'PUT',redirect:'error',signal:abort});
    const target = await response.json();
    cdp = await Cdp.open(target.webSocketDebuggerUrl, port, abort);
    const collector = await BrowserCapture.start(cdp);
    if (checkOnly) return;
    return await collector.wait(signal);
  } finally {
    if (cdp) { await cdp.command('Browser.close').catch(() => {}); cdp.close(); }
    await stopBrowser(child);
  }
}

async function api(origin, path, body, signal) {
  let response;
  try {
    response = await fetch(origin + '/api/auth/browser/' + path, {method:'POST', redirect:'error',
      headers:{'Content-Type':'application/json','Origin':origin},body:JSON.stringify(body),signal:AbortSignal.any([signal,AbortSignal.timeout(20000)])});
  } catch { signal.throwIfAborted(); throw new TemporaryDashboardError('Cannot reach the dashboard.'); }
  if (response.status === 408 || response.status === 429 || response.status >= 500) {
    throw new TemporaryDashboardError('The dashboard is temporarily unavailable.');
  }
  if (!response.ok) throw new HelperError('Dashboard rejected the helper request. Request a new pairing code and run the helper again.');
  let text;
  try { text = await response.text(); }
  catch { signal.throwIfAborted(); throw new TemporaryDashboardError('The dashboard reply was interrupted.'); }
  if (text.length > 4096) throw new HelperError('Unexpected dashboard response.');
  return JSON.parse(text);
}

export async function maintainHelperSession({collect, request, signal, wait = ms => sleep(ms,undefined,{signal}), report = console.log}) {
  let accepted = false, revision = 0, retry = 5000;
  let pending = null;
  while (!signal.aborted) {
    try {
      if (!pending) {
        // Check the pairing before opening another browser after an outage or server restart.
        if (accepted) await request('status');
        let context;
        try { context = await collect(); }
        catch (error) {
          signal.throwIfAborted();
          if (!accepted) throw error;
          throw new TemporaryDashboardError('The login browser is temporarily unavailable.');
        }
        pending = {expires:context.expires_at, acknowledged:false, polls:0};
        await request('submit',context);
        pending.acknowledged = true;
      }
      const receipt = await request('status');
      if (receipt.state === 'failed') throw new HelperError('Twitch could not verify this sign-in. Reconnect Twitch from the dashboard.');
      const unrecorded = !pending.acknowledged && receipt.revision === revision &&
        (receipt.state === 'connected' || receipt.state === 'ready');
      if (receipt.state === 'retry' || unrecorded) {
        pending = null;
        throw new TemporaryDashboardError('Session verification was interrupted.');
      }
      // A lost submit reply may follow an atomic save. A newer receipt confirms that exact
      // single outstanding submission. Older servers need an acknowledged submit reply.
      const confirmed = Number.isSafeInteger(receipt.revision) ? receipt.revision > revision : pending.acknowledged;
      const stillCurrent = accepted && pending.acknowledged && receipt.revision === revision;
      if (receipt.state === 'ready' && (confirmed || stillCurrent)) {
        const expires = pending.expires;
        revision = receipt.revision ?? revision;
        if (!accepted || retry > 5000) report('Twitch session accepted. Leave this helper running for renewal.');
        accepted = true; pending = null; retry = 5000;
        await wait(Math.max(15, Math.min(1800, Math.floor((expires - Date.now()/1000)/2))) * 1000);
      } else {
        if (++pending.polls >= 180) throw new HelperError('The server could not confirm this submission. Check the dashboard before reconnecting.');
        await wait(1000);
      }
    } catch (error) {
      signal.throwIfAborted();
      if (!(error instanceof TemporaryDashboardError)) throw error;
      if (retry === 5000) report('Renewal was interrupted. The helper will retry automatically.');
      await wait(retry);
      retry = Math.min(retry * 2, 300000);
    }
  }
}

export async function main(args = process.argv.slice(2)) {
  if (!globalThis.WebSocket) throw new HelperError('Install Node.js 22.4 or newer.');
  const stop = new AbortController();
  const cancel = () => stop.abort();
  process.once('SIGINT',cancel); process.once('SIGTERM',cancel);
  const input = createInterface({input:process.stdin,output:process.stdout});
  let profile, interactive;
  try {
    if (args[0] === '--check-browser') {
      const executable = await browserExecutable(args[1]);
      profile = await mkdtemp(join(tmpdir(),'dockdrops-login-'));
      await chmod(profile,0o700);
      await capture(executable,profile,stop.signal,true);
      console.log('Browser launch and local control passed. Twitch login was not tested.');
      return;
    }
    const origin = dashboardUrl(args[0] || await input.question('Dashboard URL: '));
    const code = (await input.question('Pairing code shown in DockDrops: ')).trim();
    const executable = await browserExecutable(args[1]);
    const {ticket,interactiveSeconds,expiresAt} = await api(origin,'claim',{code},stop.signal);
    if (!/^[A-Za-z0-9_-]{43}$/.test(ticket)) throw new HelperError('Unexpected pairing response.');
    input.close();
    profile = await mkdtemp(join(tmpdir(),'dockdrops-login-'));
    await chmod(profile,0o700);
    const budget = Number.isSafeInteger(interactiveSeconds) ? Math.min(900,interactiveSeconds) : 300;
    const remaining = Date.parse(expiresAt) - Date.now();
    const interactiveMs = Math.max(0, Math.min(budget*1000, Number.isFinite(remaining) ? remaining-240000 : budget*1000));
    console.log(`You have about ${Math.ceil(interactiveMs/60000)} minutes to complete sign-in before capture.`);
    console.log('Sign in to Twitch in the new browser, finish verification, then close all windows of that browser. Your usual browser profile is untouched.');
    interactive = await startBrowser(executable,profile,['https://www.twitch.tv/login']);
    const closed = new Promise(resolve => interactive.once('exit',resolve));
    await Promise.race([closed, sleep(interactiveMs,undefined,{signal:stop.signal}).then(() => { throw new HelperError('Login timed out. Request a new pairing code and try again.'); })]);
    console.log('Verifying Drops access. Keep this helper open for automatic session renewal.');
    await maintainHelperSession({
      collect:() => capture(executable,profile,stop.signal),
      request:(action,context) => api(origin,action,context ? {ticket,context} : {ticket},stop.signal),
      signal:stop.signal,
    });
  } finally {
    stop.abort(); input.close(); await stopBrowser(interactive);
    if (profile) {
      // This path is owned by this invocation and never comes from an argument or dashboard response.
      if (dirname(profile) === resolve(tmpdir()) && profile.startsWith(join(tmpdir(),'dockdrops-login-'))) {
        await rm(profile,{recursive:true,force:true,maxRetries:5,retryDelay:500}).catch(() => {
          console.error('Temporary browser profile cleanup failed. Remove the dockdrops-login folder from your temporary directory before sharing this computer.');
        });
      }
    }
    process.removeListener('SIGINT',cancel); process.removeListener('SIGTERM',cancel);
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  main().catch(error => {
    console.error(error instanceof HelperError ? error.message : 'Login helper stopped. Check the dashboard and rerun to reconnect.');
    process.exitCode = 1;
  });
}
