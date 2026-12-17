const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');
const tick = () => new Promise(resolve => setImmediate(resolve));

function viewer(search = '') {
  const elements = new Map();
  const calls = [];
  let status = {id:'',state:'idle'}, pendingStatus = null, decodeFailure = false;
  const element = id => {
    if (!elements.has(id)) elements.set(id,{handlers:{},value:'',clientWidth:1100,
      addEventListener(event,handler) { this.handlers[event] = handler; },
      append() {}, setAttribute() {}, removeAttribute(key) { delete this[key]; },
      async decode() { if (decodeFailure) throw Error('Synthetic decode failure'); }});
    return elements.get(id);
  };
  Object.defineProperty(element('status'),'textContent',{get:() => element('stateMessage').textContent + element('stepTime').textContent});
  const context = vm.createContext({
    document:{getElementById:element,createElement:() => element('screen'),querySelectorAll:() => []}, window:{location:{search},addEventListener() {}}, AbortSignal, setTimeout() {},
    fetch:async (url,options) => {
      calls.push({url,body:options.body && JSON.parse(options.body)});
      const data = url.endsWith('/status') ? pendingStatus ? await pendingStatus : status
        : url.includes('/frame?') ? {image:'ZmFrZQ=='} : {};
      return {ok:true,json:async () => data};
    },
  });
  vm.runInContext(fs.readFileSync(path.join(__dirname,'../../main/resources/web/browser-login.js'),'utf8') +
    '\nthis.driver = {poll,sendInput,start:()=>byId("start").handlers.click(),current:()=>({id:sessionId,state}),flush:()=>inputQueue};',context);
  return {driver:context.driver,calls,element,status:value => { status = value; },pending:value => { pendingStatus = value; },
    failDecode:value => { decodeFailure = value; }};
}

test('viewer hides failed frames, rejects blind input, then recovers on a valid image', async () => {
  const c = viewer(); await tick();
  c.status({id:'first',state:'interactive'});
  c.failDecode(true);
  await c.driver.poll();
  assert.equal(c.element('viewerControls').hidden,true);
  assert.match(c.element('frameStatus').textContent,/Waiting for a new browser image/);
  assert.equal(c.element('screen').src,undefined);
  c.driver.sendInput({kind:'key',key:'Tab',shift:false}); await c.driver.flush();
  assert.equal(c.calls.filter(x => x.url.endsWith('/input')).length,0);
  c.failDecode(false);
  await c.driver.poll();
  assert.equal(c.element('viewerControls').hidden,false);
  assert.equal(c.element('frameStatus').hidden,true);
  c.driver.sendInput({kind:'key',key:'Tab',shift:false}); await c.driver.flush();
  assert.equal(c.calls.filter(x => x.url.endsWith('/input')).length,1);
});

test('approval shows only the current user code and closes the specific viewer', async () => {
  const c = viewer('?activation'); await tick();
  await c.driver.start(); assert.ok(c.calls.some(call => call.url.endsWith('/activate')));
  c.status({id:'view',state:'interactive',mode:'activation',userCode:'FIXTURE',remainingSeconds:419,codeExpiresAt:new Date().toISOString()});
  await c.driver.poll();
  assert.equal(c.element('userCode').textContent,'FIXTURE');
  assert.match(c.element('status').textContent,/6:59 remaining in the approval browser.*Code expires at/);
  c.status({id:'view',state:'capturing',mode:'activation',verificationExpiresAt:new Date().toISOString()});
  await c.driver.poll();
  assert.match(c.element('status').textContent,/Verification ends by/);
  assert.doesNotMatch(c.element('status').textContent,/6:59|Code expires/);
  assert.equal(c.element('userCode').textContent,'');
  assert.equal(c.element('finish').hidden,true);
  await c.element('cancel').handlers.click();
  assert.equal(c.calls.at(-1).body.id,'view');
  assert.equal(c.element('userCode').textContent,'');
});

test('an old viewer refuses replacement input even after an intervening idle status', async () => {
  const c = viewer(); await tick();
  c.status({id:'first',state:'interactive'}); await c.driver.poll();
  c.status({id:'',state:'idle'}); await c.driver.poll();
  c.status({id:'second',state:'interactive'}); await c.driver.poll();
  assert.equal(c.driver.current().id,'expired');
  c.driver.sendInput({kind:'text',text:'sample'}); await c.driver.flush();
  assert.equal(c.calls.filter(x => x.url.endsWith('/input')).length,0);
});

test('late status replies cannot overwrite a newly requested login', async () => {
  const c = viewer(); await tick();
  let release;
  c.pending(new Promise(resolve => { release = resolve; }));
  const oldPoll = c.driver.poll();
  await c.driver.start();
  release({id:'old',state:'interactive'}); await oldPoll;
  assert.equal(c.driver.current().state,'starting');
  assert.equal(c.driver.current().id,null);
  c.pending(null); c.status({id:'new',state:'interactive'}); await c.driver.poll();
  c.driver.sendInput({kind:'text',text:' '}); await c.driver.flush();
  const input = c.calls.find(x => x.url.endsWith('/input')).body;
  assert.equal(input.id,'new'); assert.equal(input.text,' ');
});
