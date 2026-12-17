// All input goes to the isolated Twitch browser. Nothing is stored in browser storage or logs.
const byId = id => document.getElementById(id);
const screen = document.createElement('img');
screen.id = 'screen';
screen.width = 1100;
screen.height = 760;
screen.alt = 'Interactive Twitch sign-in browser';
screen.tabIndex = 0;
screen.draggable = false;
screen.setAttribute('aria-describedby', 'viewerHelp');
byId('viewport').append(screen);
const approvalRequested = window.location?.search === '?activation';
let approval = approvalRequested;
let sessionId = null, state = 'idle', inputQueue = Promise.resolve(), queued = 0, frameRunning = false, generation = 0, mutationBusy = false;
const text = {
  idle:'Ready to open Twitch in the Docker browser.', starting:'Starting the browser…',
  interactive:'Twitch browser open.',
  capturing:'Verifying your account and Drops access…', ready:'Connected. The browser service will renew your session. You can return to the dashboard.',
  failed:'Sign-in did not complete. Retry or use the desktop helper.',
  unavailable:'Dashboard login is not enabled. Start Docker with compose.browser.yaml or use the desktop helper.',
};
async function api(action, body) {
  const response = await fetch(`/api/auth/dashboard/${action}`, {method:body ? 'POST' : 'GET',cache:'no-store',
    headers:body ? {'Content-Type':'application/json'} : {}, ...(body ? {body:JSON.stringify(body)} : {}), signal:AbortSignal.timeout(10000)});
  const data = await response.json();
  if (!response.ok) throw Error(data.error || 'Browser request failed.');
  return data;
}
function setText(id, value) {
  if (byId(id).textContent !== value) byId(id).textContent = value;
}
function showError(message) { setText('error', message); byId('error').hidden = !message; }
function showViewer(message) {
  byId('viewerControls').hidden = !!message;
  byId('frameStatus').hidden = !message;
  setText('frameStatus', message);
  if (message) {
    screen.removeAttribute('src');
    byId('typing').value = '';
  }
}
function paint(next) {
  state = next.state;
  approval = next.id ? next.mode === 'activation' : approvalRequested;
  byId('instructions').hidden = !['idle','starting','interactive'].includes(state) && !(approval && state === 'capturing');
  setText('instructions', approval && state === 'capturing' ? 'Twitch approved the code. The server is checking your account and Drops inventory.' :
    approval ? 'Enter your code on Twitch below and approve access. This page updates when Twitch confirms your account.' :
    'Sign in on Twitch below, complete verification, then select Finish sign-in.');
  byId('approvalCode').hidden = !approval || !next.userCode;
  setText('userCode', approval ? next.userCode || '' : '');
  setText('stateMessage', approval && state === 'interactive' ? 'Waiting for your approval on Twitch.' :
    approval && state === 'ready' ? 'Connected. The server will renew this login. You can return to the dashboard.' :
    text[state] || 'Browser service is unavailable.');
  // Keep the changing countdown outside the announcement for a new login state.
  let timing = '';
  if (Number.isFinite(next.remainingSeconds) && ['starting','interactive','capturing'].includes(state)) {
    const remaining = Math.max(0,next.remainingSeconds);
    timing = ` ${Math.floor(remaining/60)}:${String(remaining%60).padStart(2,'0')} remaining in ${approval ? 'the approval browser' : 'this step'}.`;
  }
  const end = state === 'capturing' ? next.verificationExpiresAt : next.codeExpiresAt;
  if (approval && typeof end === 'string' && Number.isFinite(Date.parse(end))) {
    const time = new Date(end).toLocaleTimeString();
    timing += state === 'capturing' ? ` Verification ends by ${time}.` : ` Code expires at ${time}.`;
  }
  setText('stepTime', timing);
  byId('start').hidden = ['starting','interactive','capturing'].includes(state);
  byId('start').disabled = ['starting','interactive','capturing','unavailable'].includes(state);
  byId('start').textContent = approvalRequested ? 'Open approval browser' : state === 'idle' ? 'Start sign-in' : 'Restart sign-in';
  byId('finish').hidden = approval || state !== 'interactive';
  byId('cancel').hidden = !['starting','interactive','capturing'].includes(state);
  byId('cancel').disabled = !sessionId || sessionId === 'expired';
  byId('viewerPanel').hidden = state !== 'interactive';
  if (state !== 'interactive') showViewer('Loading the Twitch browser…');
  showError(next.error || '');
}
async function poll() {
  const current = generation;
  try {
    if (mutationBusy) return;
    const next = await api('status');
    if (current !== generation) return;
    // An old tab must not type into a replacement login opened elsewhere.
    if (sessionId && next.id && sessionId !== next.id) {
      paint({state:'failed',error:'A newer login replaced this view. Reload to open that login.'});
      sessionId = 'expired'; return;
    }
    if (sessionId === 'expired') return;
    if (next.id && approvalRequested !== (next.mode === 'activation')) {
      paint({state:'idle',error:'A different sign-in method is open. Return to the dashboard to continue that sign-in.'});
      return;
    }
    if (next.id) sessionId = next.id;
    paint(next);
    if (state === 'interactive') await frame();
  } catch {
    if (current === generation) {
      if (state === 'interactive') showViewer('Reconnecting to the Twitch browser…');
      showError('Cannot reach the browser service. Check Docker while this page retries.');
    }
  }
  finally { setTimeout(poll, state === 'interactive' ? 500 : 1500); }
}
async function frame() {
  if (frameRunning || !sessionId) return;
  frameRunning = true;
  const id = sessionId;
  try {
    const data = await api(`frame?id=${encodeURIComponent(id)}`);
    if (id !== sessionId || state !== 'interactive') return;
    if (typeof data.image !== 'string' || !/^[A-Za-z0-9+/=]+$/.test(data.image)) throw Error('Missing frame');
    const first = byId('viewerControls').hidden;
    screen.src = `data:image/jpeg;base64,${data.image}`;
    await screen.decode();
    if (id !== sessionId || state !== 'interactive') return;
    showViewer('');
    if (first) byId('viewport').scrollLeft = Math.max(0,(screen.clientWidth-byId('viewport').clientWidth)/2);
  } catch {
    if (id === sessionId && state === 'interactive') showViewer('Waiting for a new browser image. If this continues, cancel sign-in and try again.');
  }
  finally { frameRunning = false; }
}
function sendInput(body) {
  if (state !== 'interactive' || !sessionId || sessionId === 'expired' || byId('viewerControls').hidden) return;
  if (queued >= 64) { showError('Typing is ahead of the connection. Wait a moment before continuing.'); return; }
  const id = sessionId; queued++;
  inputQueue = inputQueue.then(async () => {
    if (id === sessionId && state === 'interactive') await api('input',{id,...body});
  }).catch(() => { showError('Input was not delivered. Check the selected Twitch field before continuing.'); }).finally(() => { queued--; });
}
byId('start').addEventListener('click',async () => {
  generation++; mutationBusy = true;
  byId('start').disabled = true;
  try { sessionId = null; await api(approvalRequested ? 'activate' : 'start',{}); paint({state:'starting'}); }
  catch (error) { byId('start').disabled = false; showError(error.message); }
  finally { generation++; mutationBusy = false; }
});
byId('finish').addEventListener('click',async () => {
  byId('finish').disabled = true;
  try { await inputQueue; await api('finish',{id:sessionId}); paint({state:'capturing'}); }
  catch (error) { showError(error.message); }
  finally { byId('finish').disabled = false; }
});
byId('cancel').addEventListener('click',async () => {
  generation++; mutationBusy = true;
  try { await api('cancel',{id:sessionId}); sessionId = null; paint({state:'idle'}); } catch (error) { showError(error.message); }
  finally { generation++; mutationBusy = false; }
});
screen.addEventListener('click',event => {
  const rect = screen.getBoundingClientRect(); screen.focus({preventScroll:true});
  sendInput({kind:'click',x:Math.min(1099,Math.max(0,Math.floor((event.clientX-rect.left)*1100/rect.width))),y:Math.min(759,Math.max(0,Math.floor((event.clientY-rect.top)*760/rect.height)))});
});
screen.addEventListener('keydown',event => {
  if (event.key === 'Escape') { event.preventDefault(); byId('typing').focus(); return; }
  if (event.ctrlKey || event.metaKey || event.altKey) return;
  if (['Tab','Enter','Backspace','Delete','ArrowLeft','ArrowRight','ArrowUp','ArrowDown','Home','End'].includes(event.key)) {
    event.preventDefault(); sendInput({kind:'key',key:event.key,shift:event.shiftKey});
  } else if (event.key.length === 1) { event.preventDefault(); sendInput({kind:'text',text:event.key}); }
});
screen.addEventListener('paste',event => {
  event.preventDefault(); const value = event.clipboardData.getData('text');
  if (value.length <= 256 && !/[\x00-\x1f\x7f]/.test(value)) sendInput({kind:'text',text:value});
  else showError('Paste at most 256 characters without line breaks.');
});
byId('typing').addEventListener('input',event => {
  if (event.isComposing) return;
  const value = event.target.value; event.target.value = '';
  if (value && value.length <= 256 && !/[\x00-\x1f\x7f]/.test(value)) sendInput({kind:'text',text:value});
});
byId('typing').addEventListener('keydown',event => {
  if (event.key === 'Escape') { byId(approval ? 'cancel' : 'finish').focus(); return; }
  if (['Enter','Backspace'].includes(event.key)) { event.preventDefault(); sendInput({kind:'key',key:event.key,shift:event.shiftKey}); }
});
document.querySelectorAll('[data-key]').forEach(button => button.addEventListener('click',() => sendInput({kind:'key',key:button.dataset.key,shift:false})));
document.querySelectorAll('[data-scroll]').forEach(button => button.addEventListener('click',() => sendInput({kind:'wheel',delta:Number(button.dataset.scroll)})));
byId('zoom').addEventListener('change',event => {
  screen.className = event.target.value === '.75' ? 'zoom-75' : event.target.value === '.5' ? 'zoom-50' : '';
  byId('viewport').scrollLeft = Math.max(0,(screen.clientWidth-byId('viewport').clientWidth)/2);
});
window.addEventListener('resize',() => {
  if (state === 'interactive') byId('viewport').scrollLeft = Math.max(0,(screen.clientWidth-byId('viewport').clientWidth)/2);
});
poll();
