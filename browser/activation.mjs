// The approval browser displays Twitch's device consent page. The JVM owns the OAuth exchange.
import {mkdtemp, rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {stopBrowser} from '../src/main/resources/web/login-helper.mjs';

const activationUrl = 'https://www.twitch.tv/activate';
const viewport = {width:1100, height:760, deviceScaleFactor:1};

async function launchEngine(engine, options, signal) {
  const {launch} = await import('puppeteer-core');
  const profile = await mkdtemp(join(tmpdir(),'dockdrops-approval-'));
  let browser;
  async function close() {
    try { await browser?.close(); }
    finally {
      const process = browser?.process();
      if (process && process.exitCode === null && process.signalCode === null) await stopBrowser(process);
      await rm(profile,{recursive:true,force:true,maxRetries:3});
    }
  }
  try {
    signal.throwIfAborted();
    browser = await launch({
      browser:engine === 'firefox' ? 'firefox' : 'chrome',
      executablePath:engine === 'firefox' ? '/usr/bin/firefox-esr' : options.chromium,
      args:engine === 'firefox' ? [] : options.chromiumArgs,
      headless:false, userDataDir:profile, defaultViewport:viewport, timeout:15000, protocolTimeout:10000, signal,
      handleSIGINT:false, handleSIGTERM:false, handleSIGHUP:false,
      downloadBehavior:{policy:'deny'},
      extraPrefsFirefox:{'signon.rememberSignons':false, 'browser.formfill.enable':false},
    });
    signal.throwIfAborted();
    const page = (await browser.pages())[0] ?? await browser.newPage();
    await page.setViewport(viewport);
    signal.throwIfAborted();
    return {page, close};
  } catch (error) {
    await close();
    throw error;
  }
}

export async function openApprovalBrowser(options, signal, launch = launchEngine) {
  let view;
  try {
    view = await launch('firefox', options, signal);
  } catch {
    signal.throwIfAborted();
    view = await launch('chromium', options, signal);
  }
  try {
    signal.throwIfAborted();
    await view.page.goto(activationUrl,{waitUntil:'domcontentloaded',timeout:30000});
    signal.throwIfAborted();
    return view;
  } catch (error) {
    await view.close();
    throw error;
  }
}

export async function approvalInput(page, input) {
  if (input.kind === 'click') return page.mouse.click(input.x,input.y);
  if (input.kind === 'wheel') {
    await page.mouse.move(550,380);
    return page.mouse.wheel({deltaY:input.delta});
  }
  if (input.kind === 'text') return page.keyboard.type(input.text);
  if (input.shift) await page.keyboard.down('Shift');
  try { await page.keyboard.press(input.key); }
  finally { if (input.shift) await page.keyboard.up('Shift'); }
}
