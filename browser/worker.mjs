// Private browser companion. No miner volume, saved credentials, or public listening port.
import {createServer} from 'node:http';
import {randomUUID} from 'node:crypto';
import {mkdtemp, chmod, rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join, resolve, dirname} from 'node:path';
import {pathToFileURL} from 'node:url';
import {setTimeout as sleep} from 'node:timers/promises';
import {Cdp, BrowserCapture, browserPort, startBrowser, stopBrowser, initialPageTarget} from '../src/main/resources/web/login-helper.mjs';
import {issueSeed, readSdkCookie, validateSeed, SdkCookieUnavailable, seedFailureCode, RenewalOAuthInvalid, RenewalThrottled, RenewalIdentityMismatch} from './renewal.mjs';
import {openApprovalBrowser, approvalInput} from './activation.mjs';

const APPROVAL_WINDOW_MS = 8 * 60 * 1000;
const LEASE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
function validateLeaseContext(context) {
  if (!LEASE.test(context?.browser_lease) || context.sdk_cookie !== undefined) throw Error('Invalid browser lease');
  const {browser_lease, ...captured} = context;
  validateSeed(captured,Date.now()/1000,true);
}
function sameIdentity(a,b) {
  return a.headers.authorization === b.headers.authorization && a.headers['client-id'] === b.headers['client-id'] &&
    (a.headers['x-device-id'] || a.headers['device-id']) === (b.headers['x-device-id'] || b.headers['device-id']);
}

const executable = process.env.DOCKDROPS_CHROMIUM || '/usr/bin/chromium';
// This browser is confined by its own non-root, read-only container without the miner volume.
// Docker's no-new-privileges prevents Chromium's setuid sandbox from starting.
const browserArgs = process.env.DOCKDROPS_CONTAINER_BROWSER === 'true' ? ['--no-sandbox'] : [];
const keys = new Set(['Tab','Enter','Backspace','Delete','Escape','ArrowLeft','ArrowRight','ArrowUp','ArrowDown','Home','End']);

export function validateInput(body) {
  if (!body || typeof body !== 'object' || Array.isArray(body)) throw Error('Invalid input');
  const fields = body.kind === 'click' ? ['id','kind','x','y'] : body.kind === 'wheel' ? ['id','kind','delta'] : ['id','kind','text','key','shift'];
  if (Object.keys(body).some(k => !fields.includes(k))) throw Error('Invalid input');
  if (body.kind === 'click' && Number.isInteger(body.x) && body.x >= 0 && body.x < 1100 && Number.isInteger(body.y) && body.y >= 0 && body.y < 760) return body;
  if (body.kind === 'wheel' && Number.isInteger(body.delta) && Math.abs(body.delta) <= 760) return body;
  if (body.kind === 'text' && typeof body.text === 'string' && body.text.length > 0 && body.text.length <= 256 && !/[\x00-\x1f\x7f]/.test(body.text) && body.key === undefined && body.shift === undefined) return body;
  if (body.kind === 'key' && keys.has(body.key) && typeof body.shift === 'boolean' && body.text === undefined) return body;
  throw Error('Invalid input');
}

export class BrowserWorker {
  constructor(options = {}) {
    this.session = null; this.executable = options.executable || executable; this.browserArgs = options.browserArgs || browserArgs;
    this.issue = options.issue || issueSeed;
    this.openApproval = options.openApproval || openApprovalBrowser;
    this.retained = null;
  }
  status() {
    const s = this.session;
    return s ? {id:s.id, state:s.state, sequence:s.sequence, error:s.error || '', deadline:s.deadline,
      ...(s.error === 'rate_limited' ? {retryAfterSeconds:s.retryAfterSeconds} : {}), ...(s.context ? {context:s.context} : {})} : {state:'idle',sequence:0};
  }
  async renew(id, context, userId, upgrade = false) {
    if (typeof userId !== 'string' || !/^[1-9][0-9]{0,19}$/.test(userId)) throw Error('Invalid renewal identity');
    if (context?.browser_lease !== undefined) validateLeaseContext(context); else validateSeed(context,Date.now()/1000,false,true);
    if (this.session && !this.session.renewal && !['ready','failed'].includes(this.session.state)) throw Error('Browser busy');
    await this.release(this.session?.id);
    const s = {id, renewal:true, state:'capturing', stop:new AbortController(), sequence:0, context:null};
    this.session = s;
    s.task = (async () => {
      if (!context.browser_lease) return this.issue(this.executable,this.browserArgs,context,s.stop.signal,false,userId);
      const retained = this.retained;
      if (!retained || retained.lease !== context.browser_lease || retained.capture.failure || retained.cdp?.closed || !sameIdentity(context,retained.boundContext)) {
        s.error = 'browser_missing'; throw Error('Browser unavailable');
      }
      // One bounded independent attempt per six hours, at most three per retained login.
      // Only the JVM can promote it, then revoke the original lease after encrypted save.
      const now = Date.now();
      if (upgrade && context.expires_at > now/1000 + 360 &&
          now >= (retained.nextUpgrade || 0) && (retained.upgrades || 0) < 3) {
        retained.nextUpgrade = now + 6*3600000;
        retained.upgrades = (retained.upgrades || 0) + 1;
        try {
          const {browser_lease, ...seed} = context;
          const cookie = await readSdkCookie(retained.cdp);
          const result = await this.issue(this.executable,this.browserArgs,{...seed,sdk_cookie:cookie},s.stop.signal,true,userId);
          if (result.sdk_cookie && sameIdentity(result,context) && result.expires_at > context.expires_at &&
              result.headers['client-integrity'] !== context.headers['client-integrity']) return result;
        } catch (error) {
          s.stop.signal.throwIfAborted();
          if (error instanceof RenewalOAuthInvalid || error instanceof RenewalThrottled || error instanceof RenewalIdentityMismatch) throw error;
        }
      }
      const captured = await retained.capture.wait(s.stop.signal,context.headers['client-integrity']);
      if (!sameIdentity(captured,context) || captured.expires_at <= context.expires_at ||
          captured.headers['client-integrity'] === context.headers['client-integrity']) throw Error('Browser context changed');
      return {...captured,browser_lease:retained.lease};
    })().then(result => {
      s.stop.signal.throwIfAborted();
      if (this.session !== s) return;
      s.context = result; s.sequence = 1;
    }).catch(error => {
      if (!s.stop.signal.aborted && this.session === s) {
        if (error instanceof RenewalThrottled) {
          s.error = 'rate_limited';
          s.retryAfterSeconds = error.retryAfterSeconds;
        } else if (error instanceof RenewalIdentityMismatch) s.error = 'identity_mismatch';
        else s.error ||= error instanceof RenewalOAuthInvalid ? 'oauth_invalid' : 'renewal_failed';
        s.state = 'failed';
      }
    });
  }
  async start(id) {
    await this.release(this.session?.id);
    const s = {id, state:'starting', stop:new AbortController(), sequence:0, context:null, cdp:null, child:null, profile:null};
    this.session = s;
    s.task = this.run(s).catch(error => {
      if (!s.stop.signal.aborted) {
        // Fixed codes only; CDP errors and upstream responses may contain credentials.
        s.error = s.state === 'interactive' ? 'login_timeout' : s.state === 'capturing'
          ? ({bootstrap:'seed_failed',issuance:'issuance_failed',acceptance:'acceptance_timeout'}[s.stage] || 'capture_failed') : 'browser_failed';
        const detail = seedFailureCode(error);
        if (detail && ['bootstrap','issuance'].includes(s.stage)) s.error = detail;
        s.state = 'failed';
      }
    }).finally(async () => {
      if (this.retained !== s) await this.disposeBrowser(s);
      if (this.retained !== s) s.context = null;
    });
  }
  async activate(id) {
    await this.release(this.session?.id);
    const s = {id, approval:true, state:'starting', stop:new AbortController(), sequence:0};
    this.session = s;
    s.deadline = Date.now() + APPROVAL_WINDOW_MS;
    const signal = AbortSignal.any([s.stop.signal,AbortSignal.timeout(APPROVAL_WINDOW_MS)]);
    s.task = (async () => {
      try {
        s.view = await this.openApproval({chromium:this.executable,chromiumArgs:this.browserArgs},signal);
        signal.throwIfAborted();
        s.state = 'interactive';
        await sleep(APPROVAL_WINDOW_MS,undefined,{signal});
      } catch {
        if (!s.stop.signal.aborted) {
          s.error = s.state === 'interactive' ? 'login_timeout' : 'browser_failed';
          s.state = 'failed';
        }
      } finally {
        try { await s.view?.close(); }
        catch { s.state = 'failed'; s.error = 'browser_failed'; }
        s.view = null;
      }
    })();
  }
  async run(s) {
    s.profile = await mkdtemp(join(tmpdir(),'dockdrops-browser-'));
    await chmod(s.profile,0o700);
    // Use an allocated nonzero port for the interactive browser, as upstream does. Chrome treats
    // port zero as automated execution. This viewer does not inject navigator overrides.
    s.port = await browserPort();
    s.stop.signal.throwIfAborted();
    s.child = await startBrowser(this.executable,s.profile,[...this.browserArgs,'--remote-debugging-address=127.0.0.1',`--remote-debugging-port=${s.port}`,
      '--disable-dev-shm-usage','--window-size=1100,850','--disable-extensions','about:blank']);
    s.deadline = Date.now()+480000;
    const signal = AbortSignal.any([s.stop.signal,AbortSignal.timeout(480000)]);
    let target;
    for (let i = 0; i < 200; i++) {
      signal.throwIfAborted();
      if (s.child.exitCode !== null) throw Error('Browser launch failed');
      try {
        const response = await fetch(`http://127.0.0.1:${s.port}/json/list`,{redirect:'error',signal:AbortSignal.any([signal,AbortSignal.timeout(500)])});
        if (response.ok) target = initialPageTarget(await response.json());
        if (target) break;
      } catch {}
      await sleep(100,undefined,{signal});
    }
    if (!target) throw Error('Browser launch timed out');
    // The eight-minute deadline covers interactive login only; Finish has its own bounds.
    s.cdp = await Cdp.open(target.webSocketDebuggerUrl,s.port,s.stop.signal);
    await s.cdp.command('Browser.setDownloadBehavior',{behavior:'deny'});
    await s.cdp.command('Emulation.setDeviceMetricsOverride',{width:1100,height:760,deviceScaleFactor:1,mobile:false});
    s.capture = await BrowserCapture.start(s.cdp);
    await s.cdp.command('Page.navigate',{url:'https://www.twitch.tv/login'});
    s.state = 'interactive';
    while (!s.finished) {
      if (s.capture.failure) throw s.capture.failure;
      await sleep(200,undefined,{signal});
    }
    s.state = 'capturing';
    s.deadline = Date.now()+420000;
    await this.maintainSession(s);
  }
  async maintainSession(s) {
    s.stage = 'capture';
    const captured = await s.capture.wait(s.stop.signal);
    let context;
    // Durable SDK renewal is an optimization, not a prerequisite for a verified login.
    // Never destroy the signed-in browser until independent issuance has succeeded.
    s.stage = 'issuance';
    try {
      const seed = {...captured,sdk_cookie:await readSdkCookie(s.cdp)};
      context = await this.issue(this.executable,this.browserArgs,seed,s.stop.signal,true);
    }
    catch (error) {
      s.stop.signal.throwIfAborted();
      // No SDK cookie, rejected SDK, or failed separate browser: retain the working browser.
      // Recheck capture freshness after a potentially slow independent issuance attempt.
      s.stage = 'capture';
      const fresh = error instanceof SdkCookieUnavailable ? captured : await s.capture.wait(s.stop.signal);
      s.lease = randomUUID(); s.boundContext = fresh;
      context = {...fresh,browser_lease:s.lease};
    }
    s.stop.signal.throwIfAborted();
    if (!s.lease) await this.closeBrowser(s);
    s.context = context;
    s.sequence++;
    s.stage = 'acceptance';
    const deadline = s.deadline = Date.now() + 180000;
    while (s.accepted !== s.sequence) {
      if (Date.now() > deadline) throw Error('Server verification timed out');
      await sleep(500,undefined,{signal:s.stop.signal});
    }
    s.state = 'ready';
    if (s.lease) {
      const previous = this.retained;
      this.retained = s;
      s.nextUpgrade = Date.now()+1800000;
      if (previous && previous !== s) await this.disposeBrowser(previous);
    }
  }
  async disposeBrowser(s) {
    s.stop.abort(); await this.closeBrowser(s);
    if (s.profile && dirname(s.profile) === resolve(tmpdir()) && s.profile.startsWith(join(tmpdir(),'dockdrops-browser-'))) {
      await rm(s.profile,{recursive:true,force:true,maxRetries:5,retryDelay:200});
    }
    s.context = null; s.boundContext = null;
  }
  async release(id) {
    const s = this.session;
    if (!s || s.id !== id) return;
    // Initial login may keep its CDP lifetime only after the JVM accepts it.
    if (!s.renewal && !(s.accepted > 0 && s.accepted === s.sequence)) return this.cancel(id);
    if (s.renewal) s.stop.abort();
    await s.task;
    s.context = null;
    if (this.session === s) this.session = null;
  }
  async revoke(lease) {
    const retained = this.retained;
    if (!retained || retained.lease !== lease) return;
    if (this.session !== retained) {
      this.retained = null;
      await this.disposeBrowser(retained);
      return;
    }
    await this.cancel();
  }
  async closeBrowser(s) {
    if (s.cdp) { await s.cdp.command('Browser.close').catch(() => {}); s.cdp.close(); s.cdp = null; }
    await stopBrowser(s.child); s.child = null;
  }
  async cancel(id) {
    const s = this.session;
    if (id && s?.id !== id) return;
    if (s) {
      s.stop.abort(); await s.task; s.context = null;
      if (this.session === s) this.session = null;
    }
    if (id && this.retained !== s) return;
    const retained = this.retained; this.retained = null;
    if (retained) await this.disposeBrowser(retained);
  }
  sessionFor(id) {
    const s = this.session;
    if (!s || s.id !== id) throw Error('Expired login');
    return s;
  }
  async frame() {
    const s = this.session;
    if (s?.state !== 'interactive') throw Error('Browser not ready');
    const image = s.approval ? await s.view.page.screenshot({type:'jpeg',quality:70,encoding:'base64'})
      : (await s.cdp.command('Page.captureScreenshot',{format:'jpeg',quality:70,captureBeyondViewport:false})).data;
    if (this.session !== s || s.state !== 'interactive' || typeof image !== 'string' || image.length > 2_000_000) throw Error('Frame unavailable');
    return {id:s.id,image};
  }
  async input(body) {
    validateInput(body);
    const s = this.sessionFor(body.id);
    if (s.state !== 'interactive') throw Error('Browser not ready');
    if (s.approval) return approvalInput(s.view.page, body);
    if (body.kind === 'click') {
      await s.cdp.command('Input.dispatchMouseEvent',{type:'mousePressed',x:body.x,y:body.y,button:'left',clickCount:1});
      await s.cdp.command('Input.dispatchMouseEvent',{type:'mouseReleased',x:body.x,y:body.y,button:'left',clickCount:1});
    } else if (body.kind === 'wheel') {
      await s.cdp.command('Input.dispatchMouseEvent',{type:'mouseWheel',x:550,y:380,deltaX:0,deltaY:body.delta});
    } else if (body.kind === 'text') {
      await s.cdp.command('Input.insertText',{text:body.text});
    } else {
      const codes = {Tab:9,Enter:13,Backspace:8,Delete:46,Escape:27,ArrowLeft:37,ArrowRight:39,ArrowUp:38,ArrowDown:40,Home:36,End:35};
      const params = {key:body.key,code:body.key,windowsVirtualKeyCode:codes[body.key],modifiers:body.shift ? 8 : 0};
      await s.cdp.command('Input.dispatchKeyEvent',{type:'rawKeyDown',...params});
      await s.cdp.command('Input.dispatchKeyEvent',{type:'keyUp',...params});
    }
  }
}

export function createWorkerServer(worker = new BrowserWorker(), port = 8091) {
  let busy = false, frameBusy = false;
  const server = createServer(async (req,res) => {
    res.setHeader('Cache-Control','no-store'); res.setHeader('Content-Type','application/json');
    const send = (status,body) => { res.writeHead(status); res.end(JSON.stringify(body)); };
    // Browser pages cannot send this header without a CORS preflight. No CORS is enabled,
    // and all Origin-bearing requests are rejected, including on read-only routes.
    if (req.headers.host !== `127.0.0.1:${server.address().port}` || req.headers.origin || req.headers['x-dockdrops-internal'] !== '1') {
      req.resume(); return send(403,{error:'Private browser service.'});
    }
    if (req.method === 'GET' && req.url === '/status') return send(200,worker.status());
    if (req.method === 'GET' && req.url === '/frame') {
      if (frameBusy) return send(429,{error:'Browser busy.'});
      frameBusy = true;
      try { return send(200,await worker.frame()); }
      catch { return send(409,{error:'Browser view unavailable.'}); }
      finally { frameBusy = false; }
    }
    if (busy) { req.resume(); return send(429,{error:'Browser busy.'}); }
    busy = true;
    try {
      if (req.method !== 'POST' || !['/start','/activate','/renew','/release','/revoke','/cancel','/finish','/input','/accepted'].includes(req.url)) return send(405,{error:'Method not allowed.'});
      if (req.headers['content-type']?.split(';')[0] !== 'application/json') return send(415,{error:'JSON required.'});
      let size = 0; const chunks = [];
      for await (const chunk of req) { size += chunk.length; if (size > (req.url === '/renew' ? 40*1024 : 4096)) throw Error('Too large'); chunks.push(chunk); }
      const body = JSON.parse(Buffer.concat(chunks).toString());
      if (typeof body.id !== 'string' || !/^[0-9a-f-]{36}$/.test(body.id)) throw Error('Invalid id');
      if (req.url !== '/input' && Object.keys(body).some(k => !['id',...(req.url === '/accepted' ? ['sequence'] : []),...(req.url === '/renew' ? ['context','user_id','upgrade'] : []),...(req.url === '/revoke' ? ['lease'] : [])].includes(k))) throw Error('Invalid fields');
      if (req.url === '/start') await worker.start(body.id);
      if (req.url === '/activate') await worker.activate(body.id);
      if (req.url === '/renew') {
        if (body.upgrade !== undefined && typeof body.upgrade !== 'boolean') throw Error('Invalid upgrade');
        await worker.renew(body.id,body.context,body.user_id,body.upgrade);
      }
      if (req.url === '/cancel') await worker.cancel(body.id);
      if (req.url === '/release') await worker.release(body.id);
      if (req.url === '/revoke') { if (!LEASE.test(body.lease)) throw Error('Invalid lease'); await worker.revoke(body.lease); }
      if (req.url === '/finish') { const s = worker.sessionFor(body.id); if (s.approval || s.state !== 'interactive') throw Error('Not interactive'); s.finished = true; }
      if (req.url === '/input') await worker.input(body);
      if (req.url === '/accepted') {
        const s = worker.sessionFor(body.id);
        if (!Number.isInteger(body.sequence) || body.sequence !== s.sequence || !s.context) throw Error('Invalid sequence');
        s.accepted = body.sequence;
      }
      send(200,{ok:true});
    } catch { if (!res.headersSent) send(400,{error:'Browser request failed.'}); }
    finally { busy = false; req.resume(); }
  });
  server.requestTimeout = 10000; server.headersTimeout = 5000;
  server.listen(port,'127.0.0.1');
  return server;
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  const worker = new BrowserWorker();
  const server = createWorkerServer(worker);
  for (const signal of ['SIGINT','SIGTERM']) process.once(signal,async () => { server.close(); await worker.cancel(); });
}
