#!/usr/bin/env node
// HEB List relay.
//
// H-E-B's web API sits behind Imperva (Incapsula) bot protection: bare HTTP
// clients (including the watch app's PebbleKit JS XHR) get a 401 JSON
// "errorCode 15" denial, and browser-like requests get the JS sensor challenge
// page, which only a real browser can solve. A real Chrome session passes.
//
// This relay runs on a computer on the same Wi-Fi as the phone, fetches the
// shared list through a real Chrome (Playwright driving the installed Chrome),
// and serves the exact GraphQL response shape the watch app expects:
//
//     node tools/relay/relay.js [port]      # default port 8917
//
// Then set the watch app's "Shared list URL" to:
//
//     http://<this-computer's-LAN-IP>:8917/graphql/<list-uuid>
//
// (Any URL that is not heb.com is used verbatim as the endpoint — see
// endpointFor() in src/pkjs/index.js.) The relay reads the requested sort from
// the GraphQL variables and maps it to the shared-list page's own
// ?sort=...&sortDirection=... query parameters, which the page renders
// server-side (props.pageProps.listData in __NEXT_DATA__).
//
// Env: HEADED=1 to show the Chrome window, HOST=127.0.0.1 to bind localhost only,
// CHROME_PATH=/path/to/chrome|chromium to use a specific browser binary,
// PROFILE_DIR=/data/profile to keep cookies across restarts (persistent profile),
// NO_SANDBOX=1 for containers (auto-enabled when running as root).

'use strict';

const http = require('http');
const { chromium } = require('playwright-core');

const PORT = parseInt(process.argv[2], 10) || 8917;
const HOST = process.env.HOST || '0.0.0.0';
const HEADLESS = process.env.HEADED !== '1';
const CHROME_PATH = process.env.CHROME_PATH || null;
const PROFILE_DIR = process.env.PROFILE_DIR || null;
const NO_SANDBOX = process.env.NO_SANDBOX === '1' ||
  (typeof process.getuid === 'function' && process.getuid() === 0);

const UA = 'Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 ' +
  '(KHTML, like Gecko) Chrome/152.0.0.0 Safari/537.36';

const LAUNCH_ARGS = ['--disable-blink-features=AutomationControlled'];
if (NO_SANDBOX) LAUNCH_ARGS.push('--no-sandbox', '--disable-dev-shm-usage');

let browser = null;
let context = null;

const STEALTH_SCRIPT = () => {
  Object.defineProperty(navigator, 'webdriver', { get: () => undefined });
};

async function launchAny(opts) {
  if (CHROME_PATH) {
    return chromium.launch({ ...opts, executablePath: CHROME_PATH });
  }
  try {
    return await chromium.launch({ ...opts, channel: 'chrome' });
  } catch (e) {
    // No system Chrome installed — fall back to Playwright's bundled Chromium.
    return chromium.launch(opts);
  }
}

async function launchPersistentAny(dir, opts) {
  if (CHROME_PATH) {
    return chromium.launchPersistentContext(dir, { ...opts, executablePath: CHROME_PATH });
  }
  try {
    return await chromium.launchPersistentContext(dir, { ...opts, channel: 'chrome' });
  } catch (e) {
    return chromium.launchPersistentContext(dir, opts);
  }
}

async function ensureBrowser() {
  if (context) return;
  const opts = { headless: HEADLESS, args: LAUNCH_ARGS };
  const ctxOpts = {
    userAgent: UA,
    locale: 'en-US',
    timezoneId: 'America/Chicago',
    viewport: { width: 1280, height: 900 },
  };
  if (PROFILE_DIR) {
    // Persistent profile: the Imperva sensor cookie survives restarts, so most
    // requests stay warm. (browser() is null for persistent contexts, so
    // liveness is tracked through the context itself.)
    context = await launchPersistentAny(PROFILE_DIR, { ...opts, ...ctxOpts });
  } else {
    browser = await launchAny(opts);
    context = await browser.newContext(ctxOpts);
  }
  context.on('close', () => {
    context = null;
    browser = null;
  });
  await context.addInitScript(STEALTH_SCRIPT);
}

// The site's own shared-list sort URL mapping (from its web bundle).
function sortQuery(sort, direction) {
  sort = String(sort || 'CATEGORY').toUpperCase();
  direction = String(direction || 'ASC').toUpperCase();
  if (sort === 'CATEGORY') return '?sort=CATEGORY';
  return '?sort=' + encodeURIComponent(sort) + '&sortDirection=' + encodeURIComponent(direction);
}

function hasListData() {
  const el = document.getElementById('__NEXT_DATA__');
  if (!el) return false;
  try {
    const d = JSON.parse(el.textContent);
    return !!(d && d.props && d.props.pageProps && d.props.pageProps.listData);
  } catch (e) {
    return false;
  }
}

async function fetchList(listId, sort, direction) {
  await ensureBrowser();
  const url = 'https://www.heb.com/shopping-list/shared/' + encodeURIComponent(listId) +
    sortQuery(sort, direction);
  const page = await context.newPage();
  try {
    for (let attempt = 0; attempt < 2; attempt++) {
      await page.goto(url, { waitUntil: 'domcontentloaded', timeout: 45000 });
      try {
        await page.waitForFunction(hasListData, null, { timeout: 14000 });
        break;
      } catch (e) {
        if (attempt === 1) {
          throw new Error('list page did not load (blocked or bad list id)');
        }
        await page.waitForTimeout(1500);
      }
    }
    const listData = await page.evaluate(() => {
      const d = JSON.parse(document.getElementById('__NEXT_DATA__').textContent);
      return d.props.pageProps.listData;
    });
    return {
      id: listData.id,
      name: listData.name,
      totalItemCount: listData.totalItemCount,
      itemPage: { items: (listData.itemPage && listData.itemPage.items) || [] },
    };
  } finally {
    await page.close().catch(() => {});
  }
}

// One browser fetch at a time.
let queue = Promise.resolve();
function enqueue(fn) {
  const p = queue.then(fn, fn);
  queue = p.catch(() => {});
  return p;
}

function send(res, obj) {
  const data = Buffer.from(JSON.stringify(obj));
  res.writeHead(200, {
    'Content-Type': 'application/json',
    'Content-Length': data.length,
    'Access-Control-Allow-Origin': '*',
    'Access-Control-Allow-Headers': 'Content-Type, Accept',
  });
  res.end(data);
}

const server = http.createServer((req, res) => {
  if (req.method === 'OPTIONS') {
    res.writeHead(204, {
      'Access-Control-Allow-Origin': '*',
      'Access-Control-Allow-Methods': 'POST, OPTIONS',
      'Access-Control-Allow-Headers': 'Content-Type, Accept',
    });
    res.end();
    return;
  }
  if (req.method !== 'POST') {
    if (req.url === '/healthz') {
      res.writeHead(200, { 'Content-Type': 'text/plain' });
      res.end('ok');
      return;
    }
    res.writeHead(200, { 'Content-Type': 'text/plain' });
    res.end('HEB List relay. POST /graphql/<shared-list-uuid>.');
    return;
  }
  const m = req.url.match(/\/graphql\/([0-9a-f-]{36})/i);
  let body = '';
  req.on('data', (c) => { body += c; });
  req.on('end', () => {
    let listId = m ? m[1].toLowerCase() : null;
    let sort = 'CATEGORY';
    let direction = 'ASC';
    try {
      const parsed = JSON.parse(body || '{}');
      const input = (parsed.variables && parsed.variables.input) || {};
      if (input.id) listId = String(input.id).toLowerCase();
      const page = input.page || {};
      if (page.sort) sort = page.sort;
      if (page.sortDirection) direction = page.sortDirection;
    } catch (e) {
      // fall back to URL id / defaults
    }
    if (!listId) {
      send(res, { errors: [{ message: 'relay: missing list id' }] });
      return;
    }
    const started = Date.now();
    enqueue(() => fetchList(listId, sort, direction)).then((list) => {
      console.log('%s %s sort=%s/%s items=%d %dms', new Date().toISOString(), listId,
                  sort, direction, ((list.itemPage && list.itemPage.items) || []).length,
                  Date.now() - started);
      send(res, { data: { getShoppingListV2: list } });
    }, (err) => {
      console.log('%s %s sort=%s/%s ERROR %s %dms', new Date().toISOString(), listId,
                  sort, direction, err && err.message, Date.now() - started);
      send(res, { errors: [{ message: 'relay: ' + (err && err.message ? err.message : String(err)) }] });
    });
  });
});

server.listen(PORT, HOST, () => {
  console.log('HEB List relay on http://' + HOST + ':' + PORT + '/graphql/<list-uuid>');
});