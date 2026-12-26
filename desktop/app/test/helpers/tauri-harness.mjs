// Shared pure-Node DOM and mock-Tauri harness for booting desktop/app/ui/main.js in node:test suites.

import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { registerHooks } from 'node:module';

const designDirUrl = new URL('../../../design/', import.meta.url);
registerHooks({
  resolve(specifier, context, nextResolve) {
    if (specifier.startsWith('./design/')) {
      return { url: new URL(specifier.slice('./design/'.length), designDirUrl).href, shortCircuit: true };
    }
    return nextResolve(specifier, context);
  },
});

export const htmlSource = readFileSync(new URL('../../ui/index.html', import.meta.url), 'utf8');

const realSetTimeout = globalThis.setTimeout;
const realClearTimeout = globalThis.clearTimeout;
let activeFlush = null;

export const flushMicrotasks = async (rounds = 8) => {
  for (let i = 0; i < rounds; i++) await Promise.resolve();
};

export const tick = async () => {
  if (activeFlush) await activeFlush();
  else await flushMicrotasks();
};

/** Waits until `ready` holds, however slow the machine: a set wait is too short on a busy one. */
export const until = async (ready, what) => {
  const deadline = performance.now() + 10_000;
  while (!ready()) {
    assert.ok(performance.now() < deadline, `waited too long for ${what}`);
    if (activeFlush) await activeFlush();
    if (ready()) break;
    await new Promise((r) => realSetTimeout(r, 5));
  }
};

/** Opens the video on Home's big card and waits for its `lines` transcript lines. */
export const openFromHome = async (app, lines) => {
  await until(() => !app.doc.getElementById('home-hero').hidden, 'the video on Home');
  app.doc.getElementById('hero-play').click();
  const transcript = app.doc.getElementById('player-lines');
  await until(() => transcript.children.length === lines, `${lines} transcript lines`);
};

export const describeEl = (el) => {
  if (!el) return String(el);
  const id = el.id ? `#${el.id}` : '';
  const cls = el.className ? `.${el.className.split(/\s+/).join('.')}` : '';
  return `<${(el.tagName || 'node').toLowerCase()}${id}${cls}>`;
};

export const assertSameEl = (actual, expected, msg) => {
  assert.ok(actual === expected, `${msg} (actual: ${describeEl(actual)}, expected: ${describeEl(expected)})`);
};

// ── Minimal browser-like DOM harness for booting ui/main.js in pure Node ────────────────────

const VOID_TAGS = new Set([
  'area', 'base', 'br', 'col', 'embed', 'hr', 'img', 'input', 'link', 'meta', 'param', 'source', 'track', 'wbr',
]);

export function createDom(html = htmlSource) {
  const byId = new Map();
  let activeElement = null;

  function isHiddenOrDetached(el) {
    if (!el || el === doc.body) return false;
    if (!el.isConnected) return true;
    for (let cur = el; cur; cur = cur.parentElement) {
      if (cur.hidden || cur.inert || cur.disabled) return true;
    }
    return false;
  }

  function dropFocusIfInvalid() {
    if (activeElement && activeElement !== doc.body && isHiddenOrDetached(activeElement)) {
      activeElement = doc.body;
    }
  }

  function splitSelector(selector) {
    return selector.split(',').map((s) => s.trim()).filter(Boolean);
  }

  function matchesSimple(el, part) {
    if (!el || !(el instanceof FakeElement)) return false;
    let rest = part;
    // Tag prefix
    const tagMatch = rest.match(/^[a-zA-Z][a-zA-Z0-9-]*/);
    if (tagMatch) {
      if (el.tagName.toLowerCase() !== tagMatch[0].toLowerCase()) return false;
      rest = rest.slice(tagMatch[0].length);
    }
    while (rest.length > 0) {
      if (rest[0] === '#') {
        const m = rest.match(/^#([a-zA-Z0-9_-]+)/);
        if (!m || el.id !== m[1]) return false;
        rest = rest.slice(m[0].length);
      } else if (rest[0] === '.') {
        const m = rest.match(/^\.([a-zA-Z0-9_-]+)/);
        if (!m || !el.classList.contains(m[1])) return false;
        rest = rest.slice(m[0].length);
      } else if (rest[0] === '[') {
        const m = rest.match(/^\[([a-zA-Z0-9_-]+)(?:=(?:"([^"]*)"|'([^']*)'|([^\]]*)))?\]/);
        if (!m) return false;
        const attrName = m[1];
        const expected = m[2] ?? m[3] ?? m[4];
        const actual = el.getAttribute(attrName);
        if (expected === undefined) {
          if (actual === null) return false;
        } else if (actual !== expected) {
          return false;
        }
        rest = rest.slice(m[0].length);
      } else if (rest.startsWith(':not(')) {
        const end = rest.indexOf(')');
        if (end < 0) return false;
        const inner = rest.slice(5, end);
        if (matchesSimple(el, inner)) return false;
        rest = rest.slice(end + 1);
      } else {
        return false;
      }
    }
    return true;
  }

  function matchesSingleSelector(el, sel) {
    const tokens = sel.replace(/\s*>\s*/g, ' > ').trim().split(/\s+/);
    let idx = tokens.length - 1;
    if (!matchesSimple(el, tokens[idx])) return false;
    idx -= 1;
    let cur = el;
    while (idx >= 0) {
      if (tokens[idx] === '>') {
        idx -= 1;
        cur = cur.parentElement;
        if (!cur || !matchesSimple(cur, tokens[idx])) return false;
        idx -= 1;
      } else {
        let p = cur.parentElement;
        while (p && !matchesSimple(p, tokens[idx])) p = p.parentElement;
        if (!p) return false;
        cur = p;
        idx -= 1;
      }
    }
    return true;
  }

  function matchesSelector(el, selector) {
    return splitSelector(selector).some((s) => matchesSingleSelector(el, s));
  }

  function parseHtmlInto(root, fragmentHtml) {
    const stack = [root];
    const tokenRe = /<!--[\s\S]*?-->|<\/([a-zA-Z0-9-]+)\s*>|<([a-zA-Z0-9-]+)((?:\s+(?:"[^"]*"|'[^']*'|[^<>"'])*?)?)(\/?)>|([^<]+)/g;
    let m;
    while ((m = tokenRe.exec(fragmentHtml)) !== null) {
      if (m[0].startsWith('<!--')) continue;
      if (m[1]) {
        const closeTag = m[1].toUpperCase();
        for (let i = stack.length - 1; i > 0; i--) {
          if (stack[i].tagName === closeTag) {
            stack.length = i;
            break;
          }
        }
        continue;
      }
      if (m[2]) {
        const tag = m[2].toLowerCase();
        if (tag === 'script') {
          const end = fragmentHtml.indexOf('</script>', tokenRe.lastIndex);
          if (end >= 0) tokenRe.lastIndex = end + 9;
          continue;
        }
        const el = new FakeElement(tag);
        const attrStr = m[3] || '';
        const attrRe = /([a-zA-Z0-9_:-]+)(?:\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'>]+)))?/g;
        let am;
        while ((am = attrRe.exec(attrStr)) !== null) {
          el.setAttribute(am[1], am[2] ?? am[3] ?? am[4] ?? '');
        }
        const parent = stack[stack.length - 1];
        if (parent.tagName === 'TEMPLATE') parent.content.append(el);
        else parent.append(el);
        const selfClosing = Boolean(m[4]) || VOID_TAGS.has(tag);
        if (!selfClosing) stack.push(el);
        continue;
      }
      if (m[5]) {
        const parent = stack[stack.length - 1];
        if (parent && parent.tagName !== 'TEMPLATE') parent._text += m[5];
      }
    }
  }

  class FakeClassList {
    constructor(el) {
      this._el = el;
      this._set = new Set();
    }
    _syncFromString(str) {
      this._set = new Set(String(str || '').split(/\s+/).filter(Boolean));
    }
    toString() {
      return [...this._set].join(' ');
    }
    add(...names) {
      for (const n of names) if (n) this._set.add(n);
    }
    remove(...names) {
      for (const n of names) this._set.delete(n);
    }
    toggle(name, force) {
      if (force === undefined) {
        if (this._set.has(name)) {
          this._set.delete(name);
          return false;
        }
        this._set.add(name);
        return true;
      }
      if (force) this._set.add(name);
      else this._set.delete(name);
      return Boolean(force);
    }
    contains(name) {
      return this._set.has(name);
    }
    [Symbol.iterator]() {
      return this._set[Symbol.iterator]();
    }
  }

  class FakeElement {
    constructor(tagName) {
      this.tagName = tagName.toUpperCase();
      this._attrs = new Map();
      this.classList = new FakeClassList(this);
      this.dataset = new Proxy({}, {
        get: (_, prop) => {
          const attr = 'data-' + String(prop).replace(/[A-Z]/g, (c) => '-' + c.toLowerCase());
          const v = this._attrs.get(attr);
          return v === undefined ? undefined : v;
        },
        set: (_, prop, value) => {
          const attr = 'data-' + String(prop).replace(/[A-Z]/g, (c) => '-' + c.toLowerCase());
          this._attrs.set(attr, String(value));
          return true;
        },
        deleteProperty: (_, prop) => {
          const attr = 'data-' + String(prop).replace(/[A-Z]/g, (c) => '-' + c.toLowerCase());
          this._attrs.delete(attr);
          return true;
        },
      });
      this.style = {
        _props: new Map(),
        setProperty(k, v) { this._props.set(k, String(v)); },
        removeProperty(k) { this._props.delete(k); },
        getPropertyValue(k) { return this._props.get(k) ?? ''; },
      };
      this.parentElement = null;
      this.children = [];
      this._text = '';
      this._hidden = false;
      this._disabled = false;
      this._inert = false;
      this._listeners = [];
      this._value = '';
      this.checked = false;
      this.type = '';
      this.title = '';
      this.src = '';
      this.muted = false;
      this.paused = true;
      this.currentTime = 0;
      this.duration = 60;
      this.playbackRate = 1;
      this.readyState = 4;
      this.buffered = { length: 0, end: () => 0 };
      this.rows = 2;
      this.options = [];
      this._selectedIndex = 0;
      this.content = this.tagName === 'TEMPLATE' ? new FakeElement('fragment') : undefined;
    }

    get value() { return this._value; }
    set value(v) { this._value = String(v ?? ''); }
    get selectedIndex() { return this._selectedIndex; }
    set selectedIndex(v) { this._selectedIndex = Number(v) || 0; }
    get childElementCount() { return this.children.length; }

    [Symbol.for('nodejs.util.inspect.custom')]() {
      const id = this.id ? `#${this.id}` : '';
      const cls = this.className ? `.${this.className.split(/\s+/).join('.')}` : '';
      return `<${this.tagName.toLowerCase()}${id}${cls}>`;
    }

    get id() { return this._attrs.get('id') ?? ''; }
    set id(v) {
      const prev = this._attrs.get('id');
      if (prev && byId.get(prev) === this) byId.delete(prev);
      this._attrs.set('id', String(v));
      if (v && this.isConnected) byId.set(String(v), this);
    }

    get className() { return this.classList.toString(); }
    set className(v) { this.classList._syncFromString(v); }

    get hidden() { return this._hidden; }
    set hidden(v) {
      this._hidden = Boolean(v);
      if (this._hidden) this._attrs.set('hidden', '');
      else this._attrs.delete('hidden');
      dropFocusIfInvalid();
    }

    get disabled() { return this._disabled; }
    set disabled(v) {
      this._disabled = Boolean(v);
      if (this._disabled) this._attrs.set('disabled', '');
      else this._attrs.delete('disabled');
      dropFocusIfInvalid();
    }

    get inert() { return this._inert; }
    set inert(v) {
      this._inert = Boolean(v);
      dropFocusIfInvalid();
    }

    get isConnected() {
      for (let cur = this; cur; cur = cur.parentElement) {
        if (cur === doc.documentElement) return true;
      }
      return false;
    }

    get offsetParent() {
      return isHiddenOrDetached(this) ? null : doc.body;
    }

    get nextElementSibling() {
      if (!this.parentElement) return null;
      const idx = this.parentElement.children.indexOf(this);
      return idx >= 0 ? (this.parentElement.children[idx + 1] ?? null) : null;
    }

    get firstElementChild() { return this.children[0] ?? null; }
    get lastElementChild() { return this.children[this.children.length - 1] ?? null; }
    get lastChild() { return this.children[this.children.length - 1] ?? { textContent: this._text }; }
    get parentNode() { return this.parentElement; }

    prepend(...nodes) {
      const ref = this.children[0] ?? null;
      for (const node of nodes) {
        if (typeof node === 'string') continue;
        this.insertBefore(node, ref);
      }
    }

    before(...nodes) {
      if (!this.parentElement) return;
      for (const node of nodes) {
        if (typeof node === 'string') continue;
        this.parentElement.insertBefore(node, this);
      }
    }

    after(...nodes) {
      if (!this.parentElement) return;
      const next = this.nextElementSibling;
      for (const node of nodes) {
        if (typeof node === 'string') continue;
        this.parentElement.insertBefore(node, next);
      }
    }

    insertAdjacentHTML(position, fragmentHtml) {
      const pos = String(position || '').toLowerCase();
      if (pos === 'beforeend') {
        parseHtmlInto(this, String(fragmentHtml ?? ''));
      } else if (pos === 'afterbegin') {
        const box = new FakeElement('div');
        parseHtmlInto(box, String(fragmentHtml ?? ''));
        this.prepend(...box.children);
      }
    }

    get textContent() {
      if (this.children.length === 0) return this._text;
      return this._text + this.children.map((c) => c.textContent).join('');
    }
    set textContent(v) {
      for (const c of this.children) c.parentElement = null;
      this.children = [];
      this._text = String(v ?? '');
      dropFocusIfInvalid();
    }

    set innerHTML(v) {
      this.children = [];
      this._text = String(v ?? '');
    }
    get innerHTML() { return this._text; }

    setAttribute(name, value) {
      const k = String(name).toLowerCase();
      const v = String(value);
      if (k === 'id') { this.id = v; return; }
      if (k === 'class') { this.className = v; return; }
      if (k === 'hidden') { this.hidden = true; return; }
      if (k === 'disabled') { this.disabled = true; return; }
      this._attrs.set(k, v);
    }

    getAttribute(name) {
      const k = String(name).toLowerCase();
      if (k === 'class') return this.className || null;
      if (k === 'hidden') return this._hidden ? '' : null;
      if (k === 'disabled') return this._disabled ? '' : null;
      return this._attrs.has(k) ? this._attrs.get(k) : null;
    }

    hasAttribute(name) { return this.getAttribute(name) !== null; }
    toggleAttribute(name, force) {
      const next = force === undefined ? !this.hasAttribute(name) : Boolean(force);
      if (next) this.setAttribute(name, '');
      else this.removeAttribute(name);
      return next;
    }
    removeAttribute(name) {
      const k = String(name).toLowerCase();
      if (k === 'hidden') this.hidden = false;
      else if (k === 'disabled') this.disabled = false;
      else this._attrs.delete(k);
    }

    _registerSubtree(node) {
      if (node.id) byId.set(node.id, node);
      for (const c of node.children) this._registerSubtree(c);
    }

    _unregisterSubtree(node) {
      if (node.id && byId.get(node.id) === node) byId.delete(node.id);
      for (const c of node.children) this._unregisterSubtree(c);
    }

    append(...nodes) {
      for (const node of nodes) {
        if (typeof node === 'string') {
          this._text += node;
          continue;
        }
        if (node.parentElement) node.remove();
        node.parentElement = this;
        this.children.push(node);
        if (this.isConnected) this._registerSubtree(node);
      }
    }

    appendChild(node) {
      this.append(node);
      return node;
    }

    replaceChildren(...nodes) {
      for (const c of this.children) {
        c.parentElement = null;
        this._unregisterSubtree(c);
      }
      this.children = [];
      this._text = '';
      this.append(...nodes);
      dropFocusIfInvalid();
    }

    remove() {
      if (!this.parentElement) return;
      const idx = this.parentElement.children.indexOf(this);
      if (idx >= 0) this.parentElement.children.splice(idx, 1);
      this.parentElement = null;
      this._unregisterSubtree(this);
      dropFocusIfInvalid();
    }

    replaceWith(...nodes) {
      if (!this.parentElement) return;
      const parent = this.parentElement;
      const idx = parent.children.indexOf(this);
      this.parentElement = null;
      this._unregisterSubtree(this);
      const inserted = nodes.filter((n) => n instanceof FakeElement);
      for (const n of inserted) {
        n.parentElement = parent;
        if (parent.isConnected) parent._registerSubtree(n);
      }
      parent.children.splice(idx, 1, ...inserted);
      dropFocusIfInvalid();
    }

    insertBefore(node, ref) {
      if (node.parentElement) node.remove();
      node.parentElement = this;
      const idx = ref ? this.children.indexOf(ref) : -1;
      if (idx < 0) this.children.push(node);
      else this.children.splice(idx, 0, node);
      if (this.isConnected) this._registerSubtree(node);
      return node;
    }

    cloneNode(deep = false) {
      const copy = new FakeElement(this.tagName);
      for (const [k, v] of this._attrs) copy._attrs.set(k, v);
      copy.className = this.className;
      copy._hidden = this._hidden;
      copy._disabled = this._disabled;
      copy._text = this._text;
      if (deep) {
        for (const c of this.children) copy.append(c.cloneNode(true));
      }
      return copy;
    }

    contains(other) {
      for (let cur = other; cur; cur = cur.parentElement) {
        if (cur === this) return true;
      }
      return false;
    }

    matches(selector) { return matchesSelector(this, selector); }

    closest(selector) {
      for (let cur = this; cur; cur = cur.parentElement) {
        if (matchesSelector(cur, selector)) return cur;
      }
      return null;
    }

    querySelectorAll(selector) {
      const found = [];
      const walk = (node) => {
        for (const c of node.children) {
          if (matchesSelector(c, selector)) found.push(c);
          walk(c);
        }
      };
      walk(this);
      return found;
    }

    querySelector(selector) { return this.querySelectorAll(selector)[0] ?? null; }

    addEventListener(type, fn, options = false) {
      const capture = typeof options === 'boolean' ? options : Boolean(options?.capture);
      const once = typeof options === 'object' && Boolean(options?.once);
      this._listeners.push({ type, fn, capture, once });
    }

    removeEventListener(type, fn, options = false) {
      const capture = typeof options === 'boolean' ? options : Boolean(options?.capture);
      this._listeners = this._listeners.filter((l) => !(l.type === type && l.fn === fn && l.capture === capture));
    }

    dispatchEvent(ev) {
      ev.target = ev.target ?? this;
      const path = [];
      for (let cur = this; cur; cur = cur.parentElement) path.push(cur);
      path.push(doc);
      // Capture phase: doc -> ... -> target
      for (let i = path.length - 1; i >= 0; i--) {
        if (ev._stopped) break;
        const node = path[i];
        const listeners = [...node._listeners].filter((l) => l.type === ev.type && l.capture);
        for (const l of listeners) {
          if (l.once) node.removeEventListener(l.type, l.fn, { capture: true });
          ev.currentTarget = node;
          l.fn.call(node, ev);
          if (ev._stoppedImmediate) break;
        }
      }
      // Target / Bubble phase: target -> ... -> doc
      const bubbleEnd = ev.bubbles === false ? 0 : path.length - 1;
      for (let i = 0; i <= bubbleEnd; i++) {
        if (ev._stopped) break;
        const node = path[i];
        const listeners = [...node._listeners].filter((l) => l.type === ev.type && !l.capture);
        for (const l of listeners) {
          if (l.once) node.removeEventListener(l.type, l.fn, { capture: false });
          ev.currentTarget = node;
          l.fn.call(node, ev);
          if (ev._stoppedImmediate) break;
        }
      }
      return !ev.defaultPrevented;
    }

    focus() {
      if (isHiddenOrDetached(this)) return;
      const prev = activeElement;
      if (prev === this) return;
      activeElement = this;
      if (prev && prev !== doc.body) {
        prev.dispatchEvent(makeEvent('blur', { bubbles: false }));
      }
    }

    blur() {
      if (activeElement === this) {
        activeElement = doc.body;
        this.dispatchEvent(makeEvent('blur', { bubbles: false }));
      }
    }

    click() {
      if (this.disabled) return;
      const ev = makeEvent('click', { bubbles: true });
      this.dispatchEvent(ev);
      if (!ev.defaultPrevented && this.tagName === 'BUTTON') {
        const type = (this.getAttribute('type') || this.type || 'submit').toLowerCase();
        if (type === 'submit') {
          const form = this.closest('form');
          if (form) form.requestSubmit(this);
        }
      }
    }

    requestSubmit(submitter) {
      const ev = makeEvent('submit', { bubbles: true, cancelable: true, submitter: submitter ?? null });
      this.dispatchEvent(ev);
    }

    play() { this.paused = false; return Promise.resolve(); }
    pause() { this.paused = true; }
    load() {}
    select() {}
    setSelectionRange() {}
    scrollIntoView() {}
    scrollTo() {}
    getBoundingClientRect() { return { left: 0, top: 0, width: 400, height: 300, right: 400, bottom: 300 }; }
    getClientRects() { return this.offsetParent ? [this.getBoundingClientRect()] : []; }
    getContext() {
      return {
        clearRect() {}, fillRect() {}, beginPath() {}, moveTo() {}, lineTo() {}, stroke() {}, fill() {},
        drawImage() {}, save() {}, restore() {}, scale() {}, setTransform() {}, fillText() {}, setLineDash() {},
      };
    }
  }

  function makeEvent(type, props = {}) {
    return {
      type,
      bubbles: true,
      cancelable: true,
      defaultPrevented: false,
      _stopped: false,
      _stoppedImmediate: false,
      shiftKey: false,
      ctrlKey: false,
      altKey: false,
      metaKey: false,
      key: '',
      preventDefault() { this.defaultPrevented = true; },
      stopPropagation() { this._stopped = true; },
      stopImmediatePropagation() { this._stopped = true; this._stoppedImmediate = true; },
      ...props,
    };
  }

  const doc = {
    documentElement: new FakeElement('html'),
    body: new FakeElement('body'),
    _listeners: [],
    get activeElement() { return activeElement; },
    createElement(tag) { return new FakeElement(tag); },
    createElementNS(_, tag) { return new FakeElement(tag); },
    getElementById(id) { return byId.get(id) ?? null; },
    querySelector(sel) { return this.documentElement.querySelector(sel); },
    querySelectorAll(sel) { return this.documentElement.querySelectorAll(sel); },
    addEventListener(type, fn, options = false) {
      const capture = typeof options === 'boolean' ? options : Boolean(options?.capture);
      const once = typeof options === 'object' && Boolean(options?.once);
      this._listeners.push({ type, fn, capture, once });
    },
    removeEventListener(type, fn, options = false) {
      const capture = typeof options === 'boolean' ? options : Boolean(options?.capture);
      this._listeners = this._listeners.filter((l) => !(l.type === type && l.fn === fn && l.capture === capture));
    },
    dispatchEvent(ev) {
      return this.body.dispatchEvent(ev);
    },
    hasFocus() { return true; },
  };
  doc.documentElement.append(doc.body);
  activeElement = doc.body;

  // Parse body HTML from desktop/app/ui/index.html
  const bodyMatch = html.match(/<body[^>]*>([\s\S]*?)<\/body>/i);
  const bodyHtml = bodyMatch ? bodyMatch[1] : html;
  parseHtmlInto(doc.body, bodyHtml);

  return { doc, FakeElement, makeEvent };
}

export async function bootApp({
  tasks = [],
  tracks = [],
  clips = [],
  invokeOverrides = {},
  invokeRejections = {},
} = {}) {
  const { doc, FakeElement, makeEvent } = createDom(htmlSource);
  const storage = new Map([
    ['chaya.appearance', JSON.stringify({ theme: 'day', motion: 'off', shortcuts: 'on' })],
  ]);
  const eventListeners = new Map();
  const invokeCalls = [];
  const overrides = new Map(Object.entries(invokeOverrides));
  const rejections = new Map();
  for (const [cmd, reason] of Object.entries(invokeRejections)) {
    rejections.set(cmd, { reason, once: false });
  }
  const invokeWaiters = new Set();

  function notifyWaiters(entry) {
    for (const waiter of [...invokeWaiters]) {
      if (waiter.cmd !== entry.cmd) continue;
      if (!waiter.predicate(entry.args)) continue;
      invokeWaiters.delete(waiter);
      realClearTimeout(waiter.timer);
      waiter.resolve(entry);
    }
  }

  const defaultInvoke = async (cmd, args) => {
    const entry = { cmd, args };
    invokeCalls.push(entry);
    notifyWaiters(entry);

    if (rejections.has(cmd)) {
      const spec = rejections.get(cmd);
      if (spec.once) rejections.delete(cmd);
      const err = typeof spec.reason === 'function' ? spec.reason(args) : spec.reason;
      throw err;
    }

    if (overrides.has(cmd)) return overrides.get(cmd)(args);

    switch (cmd) {
      case 'list_downloads': return tasks;
      case 'list_exports': return [];
      case 'exports_status': return [];
      case 'list_tabs': return { tabs: [], active: null };
      case 'download_sections': return [];
      // The app's core finds names (`core::find`): enough of it for these tests
      case 'find_downloads': return {
        ids: tasks.filter((t) => t.title.toLowerCase().includes(args.query.trim().toLowerCase())).map((t) => t.id),
        closest: false,
      };
      case 'continue_watching': return null;
      case 'video_subtitles': return tracks;
      case 'video_player_state': return { start: 0, chapters: [], made: null, highlights: null, clips };
      case 'made_subtitles': return null;
      case 'video_clips': return clips;
      case 'video_highlights': return [];
      case 'video_chapters': return [];
      case 'subtitle_undos': return 0;
      case 'subtitle_versions': return [];
      case 'video_translations': return [];
      case 'pipeline_status': return [];
      case 'translations_status': return [];
      case 'update_waiting': return null;
      case 'ad_blocking': return {
        shield: { site: null, enabled: true, blocking: true, blocked: 0, rules: 120000 },
        updated: Math.floor(Date.now() / 1000),
      };
      case 'ai_status': return null;
      case 'speech_status': return null;
      default: return null;
    }
  };

  const tauri = {
    app: {
      getVersion: () => Promise.resolve('0.1.0'),
    },
    core: {
      invoke: defaultInvoke,
      convertFileSrc: (p) => `file://${p}`,
    },
    event: {
      listen: async (name, fn) => {
        eventListeners.set(name, [...(eventListeners.get(name) ?? []), fn]);
        return () => {
          const list = eventListeners.get(name) ?? [];
          eventListeners.set(name, list.filter((f) => f !== fn));
        };
      },
    },
    window: {
      getCurrentWindow: () => ({
        setTheme: () => Promise.resolve(),
        isMaximized: () => Promise.resolve(false),
        onResized: () => Promise.resolve(() => {}),
      }),
    },
  };

  const fakeWindow = {
    __TAURI__: tauri,
    innerWidth: 1280,
    innerHeight: 800,
    addEventListener() {},
    removeEventListener() {},
    matchMedia: () => ({ matches: false, addEventListener() {}, removeEventListener() {} }),
    getComputedStyle: () => ({ getPropertyValue: () => '' }),
    location: { href: 'http://localhost/' },
  };

  const prevGlobals = {
    window: globalThis.window,
    document: globalThis.document,
    Element: globalThis.Element,
    localStorage: globalThis.localStorage,
    ResizeObserver: globalThis.ResizeObserver,
    MutationObserver: globalThis.MutationObserver,
    HTMLMediaElement: globalThis.HTMLMediaElement,
    Image: globalThis.Image,
    requestAnimationFrame: globalThis.requestAnimationFrame,
    cancelAnimationFrame: globalThis.cancelAnimationFrame,
    matchMedia: globalThis.matchMedia,
    getComputedStyle: globalThis.getComputedStyle,
    CSS: globalThis.CSS,
    HTMLSelectElement: globalThis.HTMLSelectElement,
    HTMLElement: globalThis.HTMLElement,
    Option: globalThis.Option,
    addEventListener: globalThis.addEventListener,
    removeEventListener: globalThis.removeEventListener,
    setInterval: globalThis.setInterval,
    clearInterval: globalThis.clearInterval,
    setTimeout: globalThis.setTimeout,
    clearTimeout: globalThis.clearTimeout,
  };

  const intervals = new Set();
  const timeouts = new Set();
  globalThis.window = fakeWindow;
  globalThis.document = doc;
  globalThis.Element = FakeElement;
  globalThis.HTMLElement = FakeElement;
  globalThis.HTMLSelectElement = FakeElement;
  globalThis.CSS = { escape: (s) => String(s) };
  globalThis.addEventListener = () => {};
  globalThis.removeEventListener = () => {};
  globalThis.setInterval = (...args) => {
    const id = prevGlobals.setInterval(...args);
    id.unref?.();
    intervals.add(id);
    return id;
  };
  globalThis.clearInterval = (id) => {
    intervals.delete(id);
    prevGlobals.clearInterval(id);
  };
  globalThis.setTimeout = (fn, ms, ...args) => {
    const id = prevGlobals.setTimeout((...a) => {
      timeouts.delete(id);
      fn(...a);
    }, ms, ...args);
    id.unref?.();
    timeouts.add(id);
    return id;
  };
  globalThis.clearTimeout = (id) => {
    timeouts.delete(id);
    prevGlobals.clearTimeout(id);
  };
  globalThis.localStorage = {
    getItem: (k) => (storage.has(k) ? storage.get(k) : null),
    setItem: (k, v) => storage.set(k, String(v)),
    removeItem: (k) => storage.delete(k),
  };
  globalThis.ResizeObserver = class { observe() {} disconnect() {} };
  globalThis.MutationObserver = class { observe() {} disconnect() {} };
  globalThis.HTMLMediaElement = { HAVE_METADATA: 1 };
  globalThis.Image = class extends FakeElement {
    constructor() { super('img'); }
  };
  globalThis.Option = class extends FakeElement {
    constructor(text = '', value = '') {
      super('option');
      this.textContent = text;
      this.value = value;
    }
  };
  let nextFrameId = 1;
  const rafQueue = new Map();
  let frameTime = 0;
  globalThis.requestAnimationFrame = (fn) => {
    const id = nextFrameId++;
    rafQueue.set(id, fn);
    return id;
  };
  globalThis.cancelAnimationFrame = (id) => {
    rafQueue.delete(id);
  };
  globalThis.matchMedia = fakeWindow.matchMedia;
  globalThis.getComputedStyle = fakeWindow.getComputedStyle;

  async function flush(maxPasses = 20) {
    await flushMicrotasks();
    for (let pass = 0; pass < maxPasses && rafQueue.size > 0; pass++) {
      const pending = [...rafQueue.entries()];
      rafQueue.clear();
      frameTime += 16;
      for (const [, fn] of pending) fn(frameTime);
      await flushMicrotasks();
    }
  }
  activeFlush = flush;

  const url = new URL(`../../ui/main.js?boot=${Date.now()}-${Math.random()}`, import.meta.url);
  await import(url.href);
  // Flush initial list_downloads / arrange / showHome microtasks and RAFs deterministically.
  await flush();

  function rejectInvoke(cmd, reason, { once = false } = {}) {
    rejections.set(cmd, { reason, once });
  }

  function clearInvokeRejection(cmd) {
    rejections.delete(cmd);
  }

  function setInvokeHandler(cmd, fn) {
    if (fn === null || fn === undefined) overrides.delete(cmd);
    else overrides.set(cmd, fn);
  }

  function waitForInvoke(cmd, predicate = () => true, { timeoutMs = 5000 } = {}) {
    return new Promise((resolve, reject) => {
      const waiter = {
        cmd,
        predicate,
        resolve,
        reject,
        timer: null,
      };
      waiter.timer = realSetTimeout(() => {
        invokeWaiters.delete(waiter);
        reject(new Error(`Timed out waiting for invoke('${cmd}')`));
      }, timeoutMs);
      waiter.timer.unref?.();
      invokeWaiters.add(waiter);
    });
  }

  function emit(name, payload) {
    for (const fn of eventListeners.get(name) ?? []) fn({ payload });
  }

  function getEventListeners(name) {
    if (name !== undefined) return [...(eventListeners.get(name) ?? [])];
    const snapshot = new Map();
    for (const [k, list] of eventListeners.entries()) snapshot.set(k, [...list]);
    return snapshot;
  }

  function restore() {
    if (activeFlush === flush) activeFlush = null;
    rafQueue.clear();
    for (const waiter of invokeWaiters) realClearTimeout(waiter.timer);
    invokeWaiters.clear();
    for (const id of intervals) prevGlobals.clearInterval(id);
    intervals.clear();
    for (const id of timeouts) prevGlobals.clearTimeout(id);
    timeouts.clear();
    for (const [k, v] of Object.entries(prevGlobals)) {
      if (v === undefined) delete globalThis[k];
      else globalThis[k] = v;
    }
  }

  return {
    doc,
    makeEvent,
    invokeCalls,
    storage,
    emit,
    flush,
    restore,
    rejectInvoke,
    clearInvokeRejection,
    setInvokeHandler,
    waitForInvoke,
    getEventListeners,
  };
}

export function makeTask(id, overrides = {}) {
  return {
    id,
    title: `Item ${id}`,
    fileName: `item-${id}.mp4`,
    filePath: `/tmp/item-${id}.mp4`,
    folder: '/tmp/Downloads',
    kind: 'video',
    site: 'youtube',
    state: 'completed',
    done: 1024,
    total: 1024,
    bytes: 1024,
    totalBytes: 1024,
    duration: 60,
    createdAt: 1700000000000 + id * 1000,
    ...overrides,
  };
}

export function makeTrack(language, lines) {
  return {
    language,
    lines,
    spans: lines.map((l, i) => ({ start: l.start, end: l.end, line: i })),
  };
}
