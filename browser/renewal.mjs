// Scoped SDK renewal adapted from rangermix/TwitchDropsMiner 1182d0172458.
// MIT, Copyright (c) 2024 DevilXD. Full license in THIRD_PARTY_NOTICES.md.
import {mkdtemp, chmod, rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {setTimeout as sleep} from 'node:timers/promises';
import {randomBytes} from 'node:crypto';
import {Cdp, browserPort, initialPageTarget} from '../src/main/resources/web/login-helper.mjs';
import {startSeedBrowser, stopSeedBrowser} from './seed-browser.mjs';

export const SDK_URL = 'https://k.twitchcdn.net/149e9513-01fa-4fb0-aad4-566afd725d1b/2d206a39-8ed7-437e-a3be-862e0f06eea3/p.js';
const PAGE = 'https://www.twitch.tv/';
const INTEGRITY = 'https://gql.twitch.tv/integrity';
const COOKIE_URL = 'https://k.twitchcdn.net/';
const HEADERS = new Set(['authorization','client-id','client-integrity','client-version','client-session-id','x-device-id','device-id','accept-language']);

export function validateSeed(seed, now = Date.now()/1000, allowMissingCookie = false, allowExpiredCookie = false) {
  const cookie = seed?.sdk_cookie;
  if (!seed || seed.version !== 1 || Object.keys(seed).some(k => !['version','captured_at','expires_at','user_agent','headers','sdk_cookie'].includes(k)) ||
      JSON.stringify(seed).length > 36*1024 || typeof seed.user_agent !== 'string' || !/^[\x20-\x7e]{1,1024}$/.test(seed.user_agent) ||
      !Number.isInteger(seed.captured_at) || seed.captured_at <= 0 || seed.captured_at > now+60 ||
      !Number.isInteger(seed.expires_at) || seed.expires_at <= seed.captured_at || seed.expires_at > seed.captured_at+86400 ||
      !seed.headers || Array.isArray(seed.headers) || Object.keys(seed.headers).some(k => !HEADERS.has(k)) ||
      Object.values(seed.headers).some(v => typeof v !== 'string' || !/^[\x20-\x7e]{1,16384}$/.test(v)) ||
      seed.headers['client-id'] !== 'kimne78kx3ncx6brgo4mv6wki5h1ko' || !/^OAuth [A-Za-z0-9_-]{1,512}$/.test(seed.headers.authorization || '') ||
      !seed.headers['client-integrity'] || !(seed.headers['x-device-id'] || seed.headers['device-id']) ||
      (!(allowMissingCookie && cookie === undefined) && (!cookie || Object.keys(cookie).sort().join(',') !== 'expires_at,value' ||
      typeof cookie.value !== 'string' || !/^[\x21\x23-\x2b\x2d-\x3a\x3c-\x5b\x5d-\x7e]{1,8192}$/.test(cookie.value) ||
      !Number.isInteger(cookie.expires_at) || cookie.expires_at <= (allowExpiredCookie ? 0 : now)))) throw Error('Invalid renewal seed');
  return seed;
}

export function issuanceHeaders(headers) {
  const allowed = ['authorization','client-id','client-session-id','client-version'];
  return {...Object.fromEntries(allowed.filter(key => headers[key]).map(key => [key,headers[key]])),
    'x-device-id':headers['x-device-id'] || headers['device-id'], 'client-request-id':randomBytes(16).toString('hex')};
}

export class RenewalOAuthInvalid extends Error {
  constructor() { super('Saved authorization is invalid'); }
}

export class RenewalIdentityMismatch extends Error {
  constructor() { super('Renewal identity unavailable'); }
}

// Keep only a bounded delta. Neither the header nor upstream content crosses the bridge.
export class RenewalThrottled extends Error {
  constructor(value) {
    super('Renewal throttled');
    const hint = typeof value === 'string' ? value.trim() : '';
    let seconds = 15;
    if (/^[0-9]+$/.test(hint)) seconds = Number(hint);
    else if (/^[A-Za-z]{3}, \d{2} [A-Za-z]{3} \d{4} \d{2}:\d{2}:\d{2} GMT$/.test(hint)) {
      const remaining = Math.ceil((Date.parse(hint) - Date.now()) / 1000);
      if (remaining > 0) seconds = remaining;
    }
    this.retryAfterSeconds = Math.min(604800, Math.max(1, seconds));
  }
}

// Recovery must establish the saved account before any SDK state is created or installed.
export async function validateRecoveryIdentity(seed, userId, parentSignal, request = fetch) {
  if (typeof userId !== 'string' || !/^[1-9][0-9]{0,19}$/.test(userId)) throw Error('Invalid renewal identity');
  const signal = AbortSignal.any([parentSignal,AbortSignal.timeout(10000)]);
  let response;
  try {
    signal.throwIfAborted();
    response = await request('https://id.twitch.tv/oauth2/validate', {redirect:'error',
      headers:{Authorization:seed.headers.authorization},signal});
    signal.throwIfAborted();
    if (response.status === 401) throw new RenewalOAuthInvalid();
    if (response.status === 429) throw new RenewalThrottled(response.headers.get('retry-after'));
    if (response.status !== 200 || !response.body) throw Error('Renewal identity unavailable');
    const chunks = []; let size = 0;
    for await (const chunk of response.body) {
      signal.throwIfAborted(); size += chunk.length;
      if (size > 16384) throw Error('Renewal identity unavailable');
      chunks.push(chunk);
    }
    const account = JSON.parse(Buffer.concat(chunks).toString('utf8'));
    if ((typeof account?.client_id === 'string' && account.client_id && account.client_id !== seed.headers['client-id']) ||
        (typeof account?.user_id === 'string' && /^[1-9][0-9]{0,19}$/.test(account.user_id) && account.user_id !== userId))
      throw new RenewalIdentityMismatch();
    if (account?.client_id !== seed.headers['client-id'] || account?.user_id !== userId ||
        typeof account.login !== 'string' || !/^[a-zA-Z0-9_]{1,25}$/.test(account.login) ||
        !Number.isInteger(account.expires_in) || account.expires_in <= 0) throw Error('Renewal identity unavailable');
    signal.throwIfAborted();
  } catch (error) {
    parentSignal.throwIfAborted();
    if (error instanceof RenewalOAuthInvalid || error instanceof RenewalThrottled || error instanceof RenewalIdentityMismatch) throw error;
    throw Error('Renewal identity unavailable');
  } finally { await response?.body?.cancel().catch(() => {}); }
}

const SEED_FAILURES = new Set(['sdk_timeout','sdk_script','sdk_fetch','sdk_rejected','sdk_cookie','sdk_proof']);
export class SeedFailure extends Error {
  constructor(code) { super('Browser seed acquisition failed'); this.code = SEED_FAILURES.has(code) ? code : null; }
}
export function seedFailureCode(error) { return error instanceof SeedFailure && SEED_FAILURES.has(error.code) ? error.code : null; }
export class SdkCookieUnavailable extends SeedFailure {
  constructor() { super('sdk_cookie'); this.message = 'SDK cookie unavailable'; }
}

export async function readSdkCookie(cdp, now = Date.now()/1000) {
  const result = await cdp.command('Network.getCookies',{urls:[COOKIE_URL]});
  const cookies = result.cookies?.filter(c => c.name === 'KP_UIDz-ssn' && c.domain === 'k.twitchcdn.net' &&
    c.path === '/' && c.secure === true && c.httpOnly === true);
  if (cookies?.length !== 1) throw new SdkCookieUnavailable('SDK cookie unavailable');
  const c = cookies[0];
  if (typeof c.value !== 'string' || !/^[\x21\x23-\x2b\x2d-\x3a\x3c-\x5b\x5d-\x7e]{1,8192}$/.test(c.value) ||
      !Number.isFinite(c.expires) || c.expires <= now) throw new SdkCookieUnavailable('SDK cookie unavailable');
  return {value:c.value, expires_at:Math.floor(c.expires)};
}

// Run only the Twitch SDK on an intercepted, empty Twitch-origin document. Credentials are
// arguments to a fixed function, never interpolated into executable code or arbitrary URLs.
const ISSUE = `async function(headers, sdk) {
  return await new Promise(resolve => {
    const timer = setTimeout(() => resolve({failure:'sdk_timeout'}), 90000);
    const finish = value => { clearTimeout(timer); resolve(value); };
    document.addEventListener('kpsdk-load', () => {
      try { window.KPSDK.configure([{protocol:'https:', method:'POST', domain:'gql.twitch.tv', path:'/integrity'}]); }
      catch { finish({failure:'sdk_script'}); }
    }, {once:true});
    document.addEventListener('kpsdk-ready', async () => {
      try {
        const r = await fetch('https://gql.twitch.tv/integrity', {
          method:'POST', headers, body:null, credentials:'omit', mode:'cors', redirect:'error', signal:AbortSignal.timeout(30000)
        });
        finish({status:r.status, data:r.status === 200 ? await r.json() : null});
      } catch { finish({failure:'sdk_fetch'}); }
    }, {once:true});
    const script = document.createElement('script');
    script.onerror = () => finish({failure:'sdk_script'}); script.src = sdk; document.body.appendChild(script);
  });
}`;

export async function acquireSeed(cdp, seed, signal, initial = false) {
  // Only initial bootstrap may begin without a cookie; every returned seed requires one.
  validateSeed(seed, Date.now()/1000, initial);
  signal.throwIfAborted();
  const headers = issuanceHeaders(seed.headers);
  let loaded = false, proof = null, failure = null;
  const posts = new Set(), responses = new Map(), cached = new Set();
  const collect = (async () => {
    for (;;) {
      const event = await cdp.event();
      if (!event) throw Error('Browser disconnected');
      const {method,params:p} = event, id = p.requestId;
      if (method === 'Fetch.requestPaused') {
        if (p.request.url !== PAGE || p.request.method !== 'GET' || p.resourceType !== 'Document') throw Error('Unexpected SDK page');
        await cdp.command('Fetch.fulfillRequest',{requestId:id,responseCode:200,
          responseHeaders:[{name:'Content-Type',value:'text/html; charset=utf-8'}],
          body:Buffer.from('<!doctype html><html><body></body></html>').toString('base64')});
      } else if (method === 'Page.loadEventFired') loaded = true;
      else if (method === 'Network.requestWillBeSent' && p.request.url === INTEGRITY && p.request.method === 'POST') {
        const observed = Object.fromEntries(Object.entries(p.request.headers || {}).map(([key,value]) => [key.toLowerCase(),value]));
        if (Object.entries(headers).every(([key,value]) => observed[key] === value)) posts.add(id);
      }
      else if (method === 'Network.requestServedFromCache') cached.add(id);
      else if (method === 'Network.responseReceived' && posts.has(id)) {
        const response = p.response;
        if (response.url === INTEGRITY && response.status === 429 && !cached.has(id) &&
            !response.fromDiskCache && !response.fromServiceWorker && !response.fromPrefetchCache) {
          const retry = Object.entries(response.headers || {}).find(([key]) => key.toLowerCase() === 'retry-after');
          throw new RenewalThrottled(retry?.[1]);
        }
        responses.set(id,response);
      }
      else if (method === 'Network.loadingFailed' && posts.has(id)) throw new SeedFailure('sdk_fetch');
      else if (method === 'Network.loadingFinished' && posts.has(id)) {
        const response = responses.get(id);
        if (response?.url !== INTEGRITY || response.status !== 200) throw new SeedFailure('sdk_rejected');
        if (response.fromDiskCache || response.fromServiceWorker || response.fromPrefetchCache || cached.has(id)) throw new SeedFailure('sdk_proof');
        proof = await cdp.body(id);
      }
      if (posts.size + responses.size + cached.size > 256) throw Error('SDK capture limit');
    }
  })().catch(error => { failure = error; });
  const waitFor = async predicate => {
    while (!predicate()) {
      signal.throwIfAborted(); if (failure) throw failure;
      await sleep(25,undefined,{signal});
    }
    signal.throwIfAborted(); if (failure) throw failure;
  };
  try {
    await cdp.command('Network.enable');
    await cdp.command('Network.setCacheDisabled',{cacheDisabled:true});
    await cdp.command('Network.setBypassServiceWorker',{bypass:true});
    if (seed.sdk_cookie) await cdp.command('Network.setCookies',{cookies:[{name:'KP_UIDz-ssn',value:seed.sdk_cookie.value,
      expires:seed.sdk_cookie.expires_at,domain:'k.twitchcdn.net',path:'/',secure:true,httpOnly:true,sameSite:'None'}]});
    await cdp.command('Page.enable');
    await cdp.command('Fetch.enable',{patterns:[{urlPattern:PAGE,resourceType:'Document',requestStage:'Request'}]});
    await cdp.command('Page.navigate',{url:PAGE});
    await waitFor(() => loaded);
    const userAgent = (await cdp.command('Runtime.evaluate',{expression:'navigator.userAgent',returnByValue:true})).result.value;
    const global = await cdp.command('Runtime.evaluate',{expression:'globalThis'});
    const result = await cdp.command('Runtime.callFunctionOn',{objectId:global.result.objectId,functionDeclaration:ISSUE,
      arguments:[{value:headers},{value:SDK_URL}],awaitPromise:true,returnByValue:true},110000);
    const data = result.result?.value?.data;
    if (result.exceptionDetails) throw new SeedFailure('sdk_script');
    // The page callback can beat the correlated response event. Never trust page-supplied headers.
    if (result.result?.value?.status === 429) {
      for (let i = 0; i < 20 && !failure; i++) await sleep(25,undefined,{signal});
      if (!(failure instanceof RenewalThrottled)) throw new RenewalThrottled();
    }
    if (failure instanceof RenewalThrottled) throw failure;
    if (result.result?.value?.failure) throw new SeedFailure(result.result.value.failure);
    if (result.result?.value?.status !== 200 || !data) throw new SeedFailure('sdk_rejected');
    await waitFor(() => proof);
    if (data.token !== proof.token || data.expiration !== proof.expiration || !Number.isFinite(data.expiration)) throw new SeedFailure('sdk_proof');
    const now = Math.floor(Date.now()/1000), expiry = Math.floor(data.expiration/1000);
    if (data.token === seed.headers['client-integrity'] || expiry <= Math.max(now+60,initial ? 0 : seed.expires_at)) throw new SeedFailure('sdk_proof');
    const cookie = await readSdkCookie(cdp);
    if (cookie.expires_at <= Math.max(expiry,initial ? 0 : seed.sdk_cookie.expires_at)) throw new SeedFailure('sdk_cookie');
    return validateSeed({version:1,captured_at:now,expires_at:expiry,user_agent:userAgent,
      headers:{...seed.headers,'client-integrity':data.token},sdk_cookie:cookie});
  } finally {
    // This protocol belongs to this one acquisition, including the event collector.
    cdp.close(); await collect;
  }
}

// Use an empty regular profile: an Incognito BrowserContext blocks third-party SDK cookies
// by default. Keep the signed-in browser intact; never copy or clear its cookie jar.
export async function bootstrapSeed(executable, browserArgs, captured, parentSignal, acquire = acquireSeed) {
  validateSeed(captured, Date.now()/1000, true);
  return runSeedBrowser(executable,browserArgs,captured,parentSignal,true,false,acquire);
}

export async function issueSeed(executable, browserArgs, seed, parentSignal, initial = false, userId = null, dependencies = {}) {
  validateSeed(seed,Date.now()/1000,false,true);
  if (seed.sdk_cookie.expires_at <= Date.now()/1000 + 150) {
    await (dependencies.validateIdentity || validateRecoveryIdentity)(seed,userId,parentSignal);
    parentSignal.throwIfAborted();
    const {sdk_cookie, ...captured} = seed;
    return runSeedBrowser(executable,browserArgs,captured,parentSignal,true,true,dependencies.acquire || acquireSeed,dependencies);
  }
  return runSeedBrowser(executable,browserArgs,seed,parentSignal,initial,true,dependencies.acquire || acquireSeed,dependencies);
}

export async function runSeedBrowser(executable, browserArgs, seed, parentSignal, initial, headless, acquire, dependencies = {}) {
  const signal = AbortSignal.any([parentSignal,AbortSignal.timeout(150000)]);
  signal.throwIfAborted();
  const profile = await mkdtemp(join(tmpdir(),'dockdrops-renew-'));
  let child, cdp;
  try {
    await chmod(profile,0o700);
    const port = await (dependencies.port || browserPort)(); signal.throwIfAborted();
    child = await (dependencies.start || startSeedBrowser)(executable,profile,[...browserArgs,
      '--remote-debugging-address=127.0.0.1',`--remote-debugging-port=${port}`,'--disable-dev-shm-usage',
      '--disable-blink-features=AutomationControlled','about:blank'],headless);
    for (let n = 0; n < 200; n++) {
      signal.throwIfAborted();
      if (child.exitCode !== null || child.signalCode !== null) throw Error('Browser launch failed');
      let target;
      try {
        // Reuse the explicitly launched blank page. Retried startup probes must not create tabs.
        const response = await (dependencies.request || fetch)(`http://127.0.0.1:${port}/json/list`,
          {redirect:'error',signal:AbortSignal.any([signal,AbortSignal.timeout(500)])});
        if (response.ok) target = initialPageTarget(await response.json());
      } catch {}
      if (target) {
        cdp = await (dependencies.open || Cdp.open)(target.webSocketDebuggerUrl,port,signal,['Fetch.requestPaused','Page.loadEventFired','Network.requestServedFromCache']);
        const result = await acquire(cdp,seed,signal,initial);
        signal.throwIfAborted();
        return validateSeed(result);
      }
      await sleep(100,undefined,{signal});
    }
    throw Error('Browser launch timed out');
  } finally {
    try { cdp?.close(); }
    finally {
      try { await (dependencies.stop || stopSeedBrowser)(child); }
      finally {
        // Exactly the owned mkdtemp profile; never reuse a user or interactive profile.
        await rm(profile,{recursive:true,force:true,maxRetries:5,retryDelay:200});
      }
    }
  }
}
