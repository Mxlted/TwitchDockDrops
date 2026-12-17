const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const source = fs.readFileSync(require('node:path').join(__dirname,'../../main/resources/web/app.js'),'utf8');
const tick = () => new Promise(resolve => setImmediate(resolve));

// Model the platform behavior that replacing innerHTML detaches the focused control.
function dashboard(fetch, {patchable = false, timers = {setTimeout,clearTimeout}} = {}) {
  const listeners = {};
  const on = (event,handler) => { listeners[event] = handler; };
  const elements = new Map();
  const element = () => ({dataset:{},setAttribute(){},classList:{add(){}}});
  const document = { activeElement:null, documentElement:{dataset:{}}, addEventListener:on,
    querySelector(key) {
      if (!elements.has(key)) elements.set(key, element());
      return elements.get(key);
    },
    querySelectorAll(){return [];}
  };
  const app = document.querySelector('#app');
  let markup = '';
  let slider = null;
  const health = {
    contains:() => false,
    set outerHTML(next) {
      markup = markup.replace(/<section [^>]+aria-labelledby="healthHeading">[\s\S]*?<\/section>/, () => next);
    },
  };
  document.scrollingElement = {scrollTop:300};
  app.contains = node => node != null && node === slider;
  app.querySelector = selector => {
    if (patchable && selector === '[aria-labelledby="healthHeading"]') return health;
    if (slider && (selector === '[data-setting-range="watchIntervalSeconds"]' ||
          (slider.id && selector === '#'+slider.id))) return slider;
    return null;
  };
  Object.defineProperty(app,'innerHTML',{
    get(){return markup;},
    set(html) {
      document.scrollingElement.scrollTop = 0;
      markup = html;
      document.activeElement = null;
      const input = html.match(/<input\b[^>]*data-setting-range="watchIntervalSeconds"[^>]*>/)?.[0];
      slider = !input ? null : {
        id:input.match(/\bid="([^"]+)"/)?.[1] || '',
        dataset:{settingRange:'watchIntervalSeconds',unit:'seconds'},
        value:input.match(/\bvalue="(\d+)"/)[1],
        matches(selector){return selector.includes('data-setting-range');},
        focus(){document.activeElement=this;}
      };
    }
  });
  const c = vm.createContext({URL,URLSearchParams,AbortController,document,fetch,CSS:{escape:String},
    window:{location:{search:''},addEventListener:on,...timers,setInterval:()=>1,clearInterval(){}}});
  vm.runInContext(source+'\nthis.client={ui,applyState,previewState,render,renderSessionHealth};',c);
  return {...c.client,document,app,listeners,slider:()=>slider};
}
test('history recovers on same-account live-state reconnection after the history GET failed',async()=>{
  let calls=0;
  const d=dashboard(async path=>{
    assert.equal(path,'/api/claims');
    if (++calls===1) return {ok:false,status:503,json:async()=>({error:'Temporary outage'})};
    return {ok:true,json:async()=>({records:[{reward:'recovered',state:'confirmed'}]})};
  });
  const data=d.previewState();
  data.snapshot.claimRevision=7;
  d.ui.view='history';
  d.applyState(data);
  await tick();
  assert.equal(d.ui.historyError,'Temporary outage');
  assert.equal(d.ui.historyRevision,undefined);
  d.applyState(data);
  assert.equal(calls,1);
  d.ui.connected=false;
  d.applyState(data);
  await tick();
  const afterReconnect = calls;
  const failed = d.ui.historyError;
  data.snapshot.claimRevision=8;
  d.applyState(data);
  await tick();
  assert.equal(d.ui.historyRecords[0]?.reward,'recovered');
  assert.equal(afterReconnect,2);
  assert.equal(failed,null);
  assert.equal(calls,3);
});
test('a settings health change preserves the active timing slider and draft',()=>{
  const d=dashboard();
  d.ui.view='settings';
  const data=d.previewState();
  d.applyState(data);
  const input=d.slider();
  input.focus();
  input.value='87';
  data.snapshot.sessionHealth.validationIssue='Waiting to retry';
  d.applyState(data);
  assert.match(d.app.innerHTML,/Waiting to retry/);
  assert.equal(d.slider().value,'87');
  assert.equal(d.slider().ariaValueText,'87 seconds');
  assert.equal(d.document.activeElement,d.slider());
});
test('history reacts to a new revision and ignores repeated state with no change', async()=>{
  let calls=0;
  const d=dashboard(async()=>({ok:true,json:async()=>({records:[{reward:'item'+(++calls),state:'confirmed'}]})}));
  const data=d.previewState();
  data.snapshot.claimRevision=7;
  d.ui.view='history';
  d.applyState(data);
  await tick();
  d.applyState(data);
  await tick();
  data.snapshot.claimRevision=8;
  d.applyState(data);
  await tick();
  assert.equal(calls,2);
  assert.equal(d.ui.historyRecords[0].reward,'item2');
});
test('an active pointer keeps its original range element through health and unrelated changes', async () => {
  const d = dashboard(null,{patchable:true});
  d.ui.view = 'settings';
  const data = d.previewState();
  d.applyState(data);
  d.document.scrollingElement.scrollTop = 415;
  const input = d.slider();
  d.listeners.pointerdown({target:input,pointerId:2});
  input.value = '94';
  data.snapshot.sessionHealth.validationIssue = 'Check pending';
  d.applyState(data);
  assert.match(d.app.innerHTML,/Check pending/);
  assert.equal(d.slider(),input);
  assert.equal(d.document.scrollingElement.scrollTop,415);
  input.focus();
  data.settings.inventoryRefreshMinutes = 75;
  d.applyState(data);
  assert.equal(d.slider(),input);
  d.listeners.pointerup({type:'pointerup',pointerId:2});
  await new Promise(resolve => setTimeout(resolve,5));
  assert.equal(d.slider().value,'94');
  assert.equal(d.document.activeElement,d.slider());
  assert.equal(d.document.scrollingElement.scrollTop,415);
});

test('a cancelled timing gesture restores the saved value and releases deferred updates', async () => {
  const d = dashboard();
  d.ui.view = 'settings';
  const data = d.previewState();
  d.applyState(data);
  for (const type of ['pointercancel','lostpointercapture','blur']) {
    const input = d.slider();
    d.listeners.pointerdown({target:input,pointerId:4});
    input.value = '133';
    data.server.uptimeSeconds += 120;
    d.applyState(data);
    assert.equal(d.slider(),input);
    d.listeners[type]({type,pointerId:4});
    assert.equal(input.value,String(data.settings.watchIntervalSeconds));
    assert.equal(input.ariaValueText,input.value+' seconds');
    await new Promise(resolve => setTimeout(resolve,5));
    assert.notEqual(d.slider(),input);
    assert.equal(d.ui.rangePointer,null);
  }
});

test('history failures retry three times, stop on exhaustion and recover on reconnect', async () => {
  const pending = new Map();
  let calls = 0;
  const timers = {
    setTimeout(fn,ms) { pending.set(fn,ms); return fn; },
    clearTimeout(fn) { pending.delete(fn); },
  };
  const d = dashboard(async () => ++calls <= 4
    ? {ok:false,status:503,json:async () => ({error:'Unavailable'})}
    : {ok:true,json:async () => ({records:[]})}, {timers});
  const data = d.previewState();
  d.ui.view = 'history';
  data.snapshot.claimRevision = 5;
  d.applyState(data);
  await tick();
  for (const ms of [2000,10000,30000]) {
    d.applyState(data);
    assert.deepEqual([...pending.values()],[ms]);
    const fn = pending.keys().next().value;
    pending.delete(fn);
    fn();
    await tick();
  }
  d.applyState(data);
  assert.equal(calls,4);
  assert.equal(pending.size,0);
  d.ui.connected = false;
  d.applyState(data);
  await tick();
  assert.equal(d.ui.historyRevision,5);
  assert.equal(calls,5);
  assert.equal(pending.size,0);
});

test('late history responses cannot overtake a changed revision or a different account', async () => {
  const responses = [];
  const d = dashboard(() => new Promise(resolve => responses.push(resolve)));
  d.ui.view = 'history';
  const data = d.previewState();
  data.snapshot.claimRevision = 7;
  d.applyState(data);
  d.applyState(data);
  data.snapshot.claimRevision = 8;
  d.applyState(data);
  const other = d.previewState();
  other.snapshot.account.userId = '987';
  other.snapshot.claimRevision = 8;
  d.applyState(other);
  assert.equal(responses.length,3);
  for (let i = 2; i >= 0; i--) {
    responses[i]({ok:true,json:async () => ({records:[{reward:String(i),state:'confirmed'}]})});
    await tick();
  }
  assert.equal(d.ui.historyRecords[0].reward,'2');
  assert.equal(d.ui.historyAccount,'987');
  assert.equal(d.ui.historyRevision,8);
});
