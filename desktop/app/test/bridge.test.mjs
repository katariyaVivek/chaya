// bridge.js: the phone's scriptlets on Windows, asking the tab's webview what to run (ads.rs answers at
// https://chaya.invalid/). Built as the app builds it and run as a page runs it, against a stand-in for the PC.
// node --test test/*.test.mjs
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import vm from 'node:vm';

const KEY = 'k3y-only-chaya-knows';
const bridge = readFileSync(new URL('../src-tauri/src/bridge.js', import.meta.url), 'utf8');
const scriptlets = readFileSync(new URL('../../../app/src/main/assets/adblock/chaya_scriptlets.js', import.meta.url), 'utf8');
// As ads.rs's scriptlets(): the scriptlets hold `$&`, which a string given to replace would read as a pattern.
const script = bridge.replace('__CHAYA_ASK_KEY__', () => KEY).replace('/*__CHAYA_SCRIPTLETS__*/', () => scriptlets);

/**
 * A document at [href] (a frame in another page unless [top]), whose requests the PC answers: [rules] for the right
 * key, refused otherwise; [answer] replaces the PC's answer, as a page's rules forbidding the request would.
 */
function load(rules, { href = 'https://www.example.com/watch?v=1', top = true, answer } = {}) {
  const asked = [];
  class XMLHttpRequest {
    open(method, url, async) { Object.assign(this, { method, url, async }); }
    send(body) {
      asked.push({ method: this.method, url: this.url, async: this.async, body });
      const reply = answer ? answer(this.url, body) : pc(this.url, body, rules);
      [this.code, this.text] = reply;
    }
    get status() { return this.code ?? 0; }
    get responseText() { return this.text ?? ''; }
  }
  const listeners = {};
  // The context's own JSON, Reflect and the rest, as each page has its own: one test's page replacing them leaves the
  // next test's alone.
  const context = vm.createContext({
    URL, setTimeout, clearTimeout, XMLHttpRequest,
    location: { href, hostname: new URL(href).hostname },
    innerWidth: 1280, innerHeight: 800,
    getComputedStyle: (el) => el.computed,
    addEventListener: (type, fn) => {
      if (!listeners[type]) listeners[type] = [];
      listeners[type].push(fn);
    },
  });
  context.window = context;
  context.top = top ? context : {};
  vm.runInContext(script, context);
  const click = (node) => {
    for (const fn of listeners.click || []) {
      fn({
        isTrusted: true, target: node, composedPath: () => [node], preventDefault() {}, stopImmediatePropagation() {},
      });
    }
  };
  return { context, asked, click, run: (code) => vm.runInContext(code, context) };
}

/** What ads.rs answers: the rules, or nothing for a click, to Chaya's script under its key; refused to anyone else. */
function pc(url, body, rules) {
  if (!String(body).startsWith(KEY + '\n')) return [403, ''];
  if (url === 'https://chaya.invalid/scriptlets') return [200, JSON.stringify(rules)];
  if (url === 'https://chaya.invalid/tap') return [200, ''];
  return [403, ''];
}

function link(href) {
  return {
    nodeType: 1, localName: 'a', href, textContent: 'Docs', parentElement: null, children: [],
    computed: { opacity: '1', visibility: 'visible', backgroundImage: 'none', backgroundColor: 'rgba(0, 0, 0, 0)',
      borderTopWidth: '0px', borderTopColor: 'rgb(0, 0, 0)' },
    style: { setProperty() {} },
    getBoundingClientRect: () => ({ width: 80, height: 20 }),
    querySelector: () => null,
    querySelectorAll: () => [],
  };
}

test('a document asks the PC with the key in what it sends, never in the address, and runs what it is told', () => {
  const page = load([['set-constant', 'adsOn', 'false']]);
  assert.equal(page.context.adsOn, false);
  assert.equal(page.asked.length, 1);
  const [asked] = page.asked;
  assert.deepEqual([asked.method, asked.url, asked.async], ['POST', 'https://chaya.invalid/scriptlets', false]);
  assert.ok(!asked.url.includes(KEY), 'a request\'s address shows in the page\'s timings');
  assert.equal(asked.body, `${KEY}\n1\nhttps://www.example.com/watch?v=1`);
});

test('a frame says it is not the page itself', () => {
  const frame = load([], { href: 'https://ads.example.net/frame', top: false });
  assert.equal(frame.asked[0].body, `${KEY}\n0\nhttps://ads.example.net/frame`);
});

test('a click is reported to the PC under the key, even once the page has replaced XMLHttpRequest', () => {
  const page = load([['chaya-guard']]);
  page.context.leaked = [];
  page.run(`
    XMLHttpRequest.prototype.open = function () { leaked.push([...arguments]); };
    XMLHttpRequest.prototype.send = function (body) { leaked.push(body); };
    Object.defineProperty(XMLHttpRequest.prototype, 'status', { get() { leaked.push('status'); return 200; } });
    XMLHttpRequest = function () { leaked.push('made'); };
    Reflect.apply = function () { leaked.push('applied'); };
  `);
  page.click(link('https://docs.example.org/page'));
  assert.deepEqual(page.context.leaked, [], 'the page sees none of it');
  assert.deepEqual(page.asked.slice(1).map((a) => [a.url, a.body]), [
    ['https://chaya.invalid/tap', `${KEY}\n1\nhttps://www.example.com/watch?v=1\nhttps://docs.example.org/page`],
  ]);
});

test('where the request is refused, or the page\'s rules forbid it, the document runs nothing and loads on', () => {
  const refused = load([['set-constant', 'adsOn', 'false']], { answer: () => [403, '[["set-constant","adsOn","false"]]'] });
  assert.equal(refused.context.adsOn, undefined);
  const forbidden = load([['set-constant', 'adsOn', 'false']], {
    answer: () => { throw new Error('NetworkError: refused to connect (connect-src)'); },
  });
  assert.equal(forbidden.context.adsOn, undefined);
  assert.equal(forbidden.asked.length, 1);
});
