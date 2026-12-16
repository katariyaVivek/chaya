// uBlock Origin's procedural element hiding, as chaya_scriptlets.js runs it (`chaya-hide`): each rule read, then run on a
// small document with what a page's DOM offers (a stand-in that reads tag, class, id and attribute selectors).
// node --test app/src/test/js/*.test.mjs
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import vm from 'node:vm';
import { createRequire } from 'node:module';

const require = createRequire(import.meta.url);
const S = require('../../main/assets/adblock/chaya_scriptlets.js');
const source = readFileSync(new URL('../../main/assets/adblock/chaya_scriptlets.js', import.meta.url), 'utf8');

// ---- a small DOM ---------------------------------------------------------------------------------------------------

/** One compound selector (`div.a#b[c="d"]`, `*`) against [el]. */
function matchesCompound(el, compound) {
  if (compound === '*' || compound === '') return true;
  const re = /([.#]?)([\w-]+)|\[([\w-]+)(?:="([^"]*)")?\]|(\*)/g;
  let m;
  let consumed = 0;
  for (m = re.exec(compound); m; m = re.exec(compound)) {
    consumed += m[0].length;
    if (m[5]) continue;
    if (m[3]) {
      if (!el.hasAttribute(m[3]) || (m[4] !== undefined && el.getAttribute(m[3]) !== m[4])) return false;
    } else if (m[1] === '.') {
      if (!el.classList.contains(m[2])) return false;
    } else if (m[1] === '#') {
      if (el.id !== m[2]) return false;
    } else if (el.localName !== m[2]) return false;
  }
  if (consumed !== compound.length) throw new Error(`the stand-in DOM cannot read "${compound}"`);
  return true;
}

/** Whether [el] matches [selector] (compounds joined by ' ' or '>'), [scope] being what `:scope` names. */
function matches(el, selector, scope) {
  const parts = selector.trim().replace(/\s*>\s*/g, ' > ').split(/\s+/);
  const walk = (node, i) => {
    const part = parts[i];
    if (part === ':scope') return node === scope;
    if (node?.nodeType !== 1 || !matchesCompound(node, part)) return false;
    if (i === 0) return true;
    if (parts[i - 1] === '>') return walk(node.parentElement, i - 2) || (parts[i - 2] === ':scope' && node.parentElement === scope);
    for (let up = node.parentElement; up; up = up.parentElement) if (walk(up, i - 1)) return true;
    return parts[i - 1] === ':scope' && false;
  };
  if (parts[0] === ':scope') {
    // `:scope x` and `:scope > x`, as cssStep writes them
    const rest = parts.slice(parts[1] === '>' ? 2 : 1);
    if (parts[1] === '>') return el.parentElement === scope && matches(el, rest.join(' '));
    for (let up = el.parentElement; up; up = up.parentElement) if (up === scope) return matches(el, rest.join(' '));
    return false;
  }
  return walk(el, parts.length - 1);
}

class Element {
  constructor(tag, attrs = {}, children = []) {
    this.nodeType = 1;
    this.localName = tag;
    this.tagName = tag.toUpperCase();
    this.attrs = { ...attrs };
    this.children = [];
    this.parentElement = null;
    this.ownText = '';
    const style = {};
    this.style = {
      setProperty: (name, value, priority) => { style[name] = { value, priority }; },
      getPropertyValue: (name) => style[name]?.value ?? '',
      priorityOf: (name) => style[name]?.priority ?? '',
    };
    for (const child of children) {
      if (typeof child === 'string') this.ownText += child;
      else this.appendChild(child);
    }
  }
  get parentNode() { return this.parentElement; }
  get id() { return this.attrs.id || ''; }
  get attributes() { return Object.entries(this.attrs).map(([name, value]) => ({ name, value })); }
  hasAttribute(name) { return name in this.attrs; }
  getAttribute(name) { return name in this.attrs ? this.attrs[name] : null; }
  removeAttribute(name) { delete this.attrs[name]; }
  get classList() {
    const names = () => (this.attrs.class || '').split(/\s+/).filter(Boolean);
    return {
      contains: (c) => names().includes(c),
      remove: (c) => { this.attrs.class = names().filter((n) => n !== c).join(' '); },
    };
  }
  get textContent() { return this.ownText + this.children.map((c) => c.textContent).join(''); }
  get nextElementSibling() {
    const siblings = this.parentElement ? this.parentElement.children : [];
    return siblings[siblings.indexOf(this) + 1] || null;
  }
  appendChild(child) { child.parentElement = this; this.children.push(child); return child; }
  removeChild(child) { this.children.splice(this.children.indexOf(child), 1); child.parentElement = null; return child; }
  descendants() { return this.children.flatMap((c) => [c, ...c.descendants()]); }
  querySelectorAll(selector) { return this.descendants().filter((el) => matches(el, selector, this)); }
  matches(selector) { return matches(this, selector, null); }
  closest(selector) { for (let el = this; el; el = el.parentElement) if (el.matches(selector)) return el; return null; }
}

function documentOf(body, href = 'https://news.example/story?id=1') {
  const html = new Element('html', {}, [body]);
  const url = new URL(href);
  return {
    documentElement: html,
    body,
    readyState: 'complete',
    defaultView: { location: { pathname: url.pathname, search: url.search }, getComputedStyle: (el) => el.style },
    querySelectorAll: (selector) => [html, ...html.descendants()].filter((el) => matches(el, selector, null)),
  };
}

const el = (tag, attrs, ...children) => new Element(tag, attrs, children);
const hidden = (node) => node.style.getPropertyValue('display') === 'none' && node.style.priorityOf('display') === 'important';

function run(rule, doc) {
  const compiled = S.compileProcedural(rule);
  assert.ok(compiled, `read: ${rule}`);
  return S.selectProcedural(compiled, doc, null);
}

// ---- reading rules -------------------------------------------------------------------------------------------------

test('a rule is read as CSS, then the operators that follow it, then its action', () => {
  assert.deepEqual(S.compileProcedural('.post:has-text(Sponsored)'), { steps: [{ css: '.post' }, { op: 'has-text', arg: 'Sponsored' }], action: null });
  assert.deepEqual(S.compileProcedural('.label:upward(2):remove()'), { steps: [{ css: '.label' }, { op: 'upward', arg: '2' }], action: { op: 'remove', arg: '' } });
  assert.deepEqual(S.compileProcedural('div:-abp-contains(/ad(s|vert)/i) > span'), {
    steps: [{ css: 'div' }, { op: 'has-text', arg: '/ad(s|vert)/i' }, { css: ' > span' }], action: null,
  });
  const has = S.compileProcedural('section:-abp-has(> .adv)');
  assert.equal(has.steps[1].op, 'has', 'Adblock Plus names are read as uBlock Origin\'s');
  assert.deepEqual(has.steps[1].sub.steps, [{ css: '> .adv' }]);
  assert.deepEqual(S.compileProcedural('div:has(> a.ad):has-text(x)').steps[0], { css: 'div:has(> a.ad)' }, 'plain :has() stays CSS');
});

test('a rule the script cannot apply safely is not read', () => {
  assert.equal(S.compileProcedural('.x:has-text(y):style(background: url(https://evil.example/))'), null);
  assert.equal(S.compileProcedural('.x:has-text(y):style(color: red} body{display:none)'), null);
  assert.equal(S.compileProcedural('.x:remove() .y'), null, 'nothing may follow an action');
  assert.equal(S.compileProcedural('.x:has-text(unclosed'), null);
});

// ---- selecting -----------------------------------------------------------------------------------------------------

test('text, regular expressions and ancestors pick the ad and its box, not the article', () => {
  const ad = el('div', { class: 'post', id: 'ad' }, el('span', {}, 'Sponsored'), el('p', {}, 'Buy now'));
  const story = el('div', { class: 'post', id: 'story' }, el('p', {}, 'The news'));
  const box = el('div', { id: 'box' }, el('div', {}, el('span', { class: 'label' }, 'Advertisement')));
  const doc = documentOf(el('body', {}, ad, story, box));

  assert.deepEqual(run('.post:has-text(Sponsored)', doc).map((e) => e.id), ['ad']);
  assert.deepEqual(run('.post:has-text(/^the news$/i)', doc).map((e) => e.id), ['story']);
  assert.deepEqual(run('.label:upward(2)', doc).map((e) => e.id), ['box']);
  assert.deepEqual(run('.label:upward(#box)', doc).map((e) => e.id), ['box']);
  assert.deepEqual(run('.post:not(:has-text(Sponsored))', doc).map((e) => e.id), ['story']);
  assert.deepEqual(run('.post:min-text-length(12)', doc).map((e) => e.id), ['ad']);
});

test(':has() of a procedural selector looks inside each one; attributes and the address narrow it', () => {
  const a = el('section', { id: 'a' }, el('div', { class: 'adv' }, 'x'));
  const b = el('section', { id: 'b', 'data-slot': 'ad-top' }, el('h2', {}, 'Ad'));
  const c = el('section', { id: 'c' }, el('div', {}, el('div', { class: 'adv' }, 'deep')));
  const doc = documentOf(el('body', {}, a, b, c));

  assert.deepEqual(run('section:-abp-has(> .adv)', doc).map((e) => e.id), ['a']);
  assert.deepEqual(run('section:has(h2:has-text(/^Ad$/))', doc).map((e) => e.id), ['b']);
  assert.deepEqual(run('section:matches-attr(data-slot=/^ad-/)', doc).map((e) => e.id), ['b']);
  assert.deepEqual(run('section:matches-path(/story):has-text(/x|deep/)', doc).map((e) => e.id), ['a', 'c']);
  assert.deepEqual(run('section:matches-path(/video):has-text(/x|deep/)', doc), [], 'another page of the site');
});

// ---- applying ------------------------------------------------------------------------------------------------------

test('what a rule selects is hidden, or gets the action it names', () => {
  const doc = documentOf(el('body', {},
    el('div', { id: 'h', class: 'post' }, 'Sponsored'),
    el('div', { id: 'r', class: 'gone' }, 'Sponsored'),
    el('div', { id: 's', class: 'sticky' }, 'Sponsored'),
    el('div', { id: 'c', class: 'a lock b' }, 'Sponsored'),
    el('div', { id: 't', onclick: 'pop()', class: 'link' }, 'Sponsored'),
  ));
  const apply = (rule) => S.applyProcedural(S.compileProcedural(rule), run(rule, doc));
  apply('.post:has-text(Sponsored)');
  apply('.gone:has-text(Sponsored):remove()');
  apply('.sticky:has-text(Sponsored):style(position: static !important)');
  apply('.a:has-text(Sponsored):remove-class(lock)');
  apply('.link:has-text(Sponsored):remove-attr(onclick)');
  const [h, s, c, t] = doc.body.children;
  assert.equal(doc.body.children.length, 4, ':remove() takes it out');
  assert.ok(hidden(h));
  assert.equal(s.style.getPropertyValue('position'), 'static');
  assert.equal(s.style.priorityOf('position'), 'important');
  assert.equal(c.getAttribute('class'), 'a b');
  assert.equal(t.getAttribute('onclick'), null);
});

test('chaya-hide runs the rules the app hands the document, and again as the page adds more', () => {
  const body = el('body', {}, el('div', { class: 'post', id: 'first' }, 'Sponsored'));
  const doc = documentOf(body);
  let observer = null;
  const timers = [];
  const context = vm.createContext({
    JSON, Set, WeakMap, WeakSet, Proxy, Reflect, URL,
    document: doc,
    location: { href: 'https://news.example/story?id=1', hostname: 'news.example' },
    setTimeout: (fn) => timers.push(fn),
    addEventListener: () => {},
    MutationObserver: class { constructor(fn) { observer = fn; } observe() {} },
    ChayaScriptlets: { forPage: () => JSON.stringify([['chaya-hide', '.post:has-text(Sponsored)', '.x:has-text(y):style(background: url(x))']]) },
  });
  context.window = context;
  context.top = context;
  vm.runInContext(source, context);
  assert.ok(hidden(body.children[0]), 'hidden when the script starts on a page already read');

  const later = body.appendChild(el('div', { class: 'post', id: 'later' }, 'Sponsored'));
  observer([{ addedNodes: [later] }]);
  assert.equal(timers.length, 1, 'changes are gathered and run once, a moment later');
  timers.shift()();
  assert.ok(hidden(later));
});
