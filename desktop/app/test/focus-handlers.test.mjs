// Behavioral focus and keyboard tests for desktop/app/ui/main.js and desktop/app/ui/index.html.
// Run with: node --test test/focus-handlers.test.mjs, in desktop/app

import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { registerHooks } from 'node:module';

const designDirUrl = new URL('../../design/', import.meta.url);
registerHooks({
  resolve(specifier, context, nextResolve) {
    if (specifier.startsWith('./design/')) {
      return { url: new URL(specifier.slice('./design/'.length), designDirUrl).href, shortCircuit: true };
    }
    return nextResolve(specifier, context);
  },
});

const htmlSource = readFileSync(new URL('../ui/index.html', import.meta.url), 'utf8');
const realSetTimeout = globalThis.setTimeout;
const tick = (ms = 25) => new Promise((r) => realSetTimeout(r, ms));
/** Waits until `ready` holds, however slow the machine: a set wait is too short on a busy one. */
const until = async (ready, what) => {
  const deadline = performance.now() + 10_000;
  while (!ready()) {
    assert.ok(performance.now() < deadline, `waited too long for ${what}`);
    await tick(5);
  }
};
/** Opens the video on Home's big card and waits for its `lines` transcript lines. */
const openFromHome = async (app, lines) => {
  await until(() => !app.doc.getElementById('home-hero').hidden, 'the video on Home');
  app.doc.getElementById('hero-play').click();
  const transcript = app.doc.getElementById('player-lines');
  await until(() => transcript.children.length === lines, `${lines} transcript lines`);
};
const describeEl = (el) => {
  if (!el) return String(el);
  const id = el.id ? `#${el.id}` : '';
  const cls = el.className ? `.${el.className.split(/\s+/).join('.')}` : '';
  return `<${(el.tagName || 'node').toLowerCase()}${id}${cls}>`;
};
const assertSameEl = (actual, expected, msg) => {
  assert.ok(actual === expected, `${msg} (actual: ${describeEl(actual)}, expected: ${describeEl(expected)})`);
};

// ── Minimal browser-like DOM harness for booting ui/main.js in pure Node ────────────────────

const VOID_TAGS = new Set([
  'area', 'base', 'br', 'col', 'embed', 'hr', 'img', 'input', 'link', 'meta', 'param', 'source', 'track', 'wbr',
]);

function createDom(html) {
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

    insertAdjacentHTML() {}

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
      this.dispatchEvent(makeEvent('click', { bubbles: true }));
    }

    play() { this.paused = false; return Promise.resolve(); }
    pause() { this.paused = true; }
    load() {}
    select() {}
    setSelectionRange() {}
    scrollIntoView() {}
    getBoundingClientRect() { return { left: 0, top: 0, width: 400, height: 300, right: 400, bottom: 300 }; }
    getContext() {
      return {
        clearRect() {}, fillRect() {}, beginPath() {}, moveTo() {}, lineTo() {}, stroke() {}, fill() {},
        drawImage() {}, save() {}, restore() {}, scale() {},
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
  const stack = [doc.body];
  const tokenRe = /<!--[\s\S]*?-->|<\/([a-zA-Z0-9-]+)\s*>|<([a-zA-Z0-9-]+)((?:\s+(?:"[^"]*"|'[^']*'|[^<>"'])*?)?)(\/?)>|([^<]+)/g;
  let m;
  while ((m = tokenRe.exec(bodyHtml)) !== null) {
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
        const end = bodyHtml.indexOf('</script>', tokenRe.lastIndex);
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

  return { doc, FakeElement, makeEvent };
}

async function bootApp({ tasks = [], tracks = [], invokeOverrides = {} } = {}) {
  const { doc, FakeElement, makeEvent } = createDom(htmlSource);
  const storage = new Map([
    ['chaya.appearance', JSON.stringify({ theme: 'day', motion: 'off', shortcuts: 'on' })],
  ]);
  const eventListeners = new Map();
  const invokeCalls = [];

  const defaultInvoke = async (cmd, args) => {
    invokeCalls.push({ cmd, args });
    if (invokeOverrides[cmd]) return invokeOverrides[cmd](args);
    switch (cmd) {
      case 'list_downloads': return tasks;
      case 'list_exports': return [];
      case 'list_tabs': return { tabs: [], active: null };
      case 'download_sections': return [];
      case 'continue_watching': return null;
      case 'video_subtitles': return tracks;
      case 'video_player_state': return { start: 0, chapters: [], made: null, highlights: null, clips: [] };
      case 'made_subtitles': return null;
      case 'video_clips': return [];
      case 'video_highlights': return [];
      case 'video_chapters': return [];
      case 'subtitle_undos': return 0;
      case 'subtitle_versions': return [];
      case 'video_translations': return [];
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
        return () => {};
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
    matchMedia: () => ({ matches: false, addEventListener() {} }),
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
    setTimeout: globalThis.setTimeout,
    clearTimeout: globalThis.clearTimeout,
  };

  const intervals = [];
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
    intervals.push(id);
    return id;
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
  globalThis.requestAnimationFrame = (fn) => globalThis.setTimeout(() => fn(performance.now()), 16);
  globalThis.cancelAnimationFrame = (id) => globalThis.clearTimeout(id);
  globalThis.matchMedia = fakeWindow.matchMedia;
  globalThis.getComputedStyle = fakeWindow.getComputedStyle;

  const url = new URL(`../ui/main.js?boot=${Date.now()}-${Math.random()}`, import.meta.url);
  await import(url.href);
  // Flush initial list_downloads / arrange / showHome microtasks and RAFs.
  await new Promise((r) => prevGlobals.setTimeout(r, 80));

  function restore() {
    for (const id of intervals) clearInterval(id);
    for (const id of timeouts) prevGlobals.clearTimeout(id);
    timeouts.clear();
    for (const [k, v] of Object.entries(prevGlobals)) {
      if (v === undefined) delete globalThis[k];
      else globalThis[k] = v;
    }
  }

  return { doc, makeEvent, invokeCalls, storage, restore };
}

function makeTask(id, overrides = {}) {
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

function makeTrack(language, lines) {
  return {
    language,
    lines,
    spans: lines.map((l, i) => ({ start: l.start, end: l.end, line: i })),
  };
}

// ── Static HTML checks ──────────────────────────────────────────────────────────────────────

test('#viewer-title and #viewer-count have polite atomic live-region attributes', () => {
  for (const id of ['viewer-title', 'viewer-count']) {
    const match = htmlSource.match(new RegExp(`<[^>]+\\bid="${id}"[^>]*>`));
    assert.ok(match, `expected #${id} in index.html`);
    assert.match(match[0], /\baria-live="polite"/, `#${id} must set aria-live="polite"`);
    assert.match(match[0], /\baria-atomic="true"/, `#${id} must set aria-atomic="true"`);
  }
});

test('#player-clips-none documents Shift+Enter and Shift+Space keyboard selection', () => {
  const match = htmlSource.match(/<div[^>]*\bid="player-clips-none"[^>]*>[\s\S]*?<\/div>/);
  assert.ok(match, 'expected #player-clips-none in index.html');
  assert.match(match[0], /Shift\+Enter/, '#player-clips-none should document Shift+Enter');
  assert.match(match[0], /Shift\+Space/, '#player-clips-none should document Shift+Space');
});

// ── Behavioral tests against desktop/app/ui/main.js ─────────────────────────────────────────

test('in-place transcript edit and sayNow() retiming keep DOM nodes, focus, secondary language, and .is-picked intact', async () => {
  let currentTracks = [
    makeTrack('en', [
      { start: 1000, end: 4000, text: 'First line.' },
      { start: 5000, end: 8000, text: 'Second line.' },
      { start: 9000, end: 12000, text: 'Third line.' },
    ]),
    makeTrack('es', [
      { start: 1000, end: 4000, text: 'Primera linea.' },
      { start: 5000, end: 8000, text: 'Segunda linea.' },
      { start: 9000, end: 12000, text: 'Tercera linea.' },
    ]),
  ];

  const app = await bootApp({
    tasks: [makeTask(1)],
    tracks: currentTracks,
    invokeOverrides: {
      video_subtitles: () => currentTracks,
      edit_line: ({ index, text }) => {
        const nextEn = currentTracks[0].lines.map((l, i) => (i === index ? { ...l, text } : l));
        currentTracks = [makeTrack('en', nextEn), currentTracks[1]];
        return currentTracks;
      },
      retime_subtitles: ({ ask }) => {
        const by = ask.by ?? 0;
        const shift = (t) => makeTrack(t.language, t.lines.map((l) => ({ ...l, start: l.start + by, end: l.end + by })));
        currentTracks = currentTracks.map(shift);
        return currentTracks;
      },
    },
  });

  try {
    app.storage.set('chaya.player.second', 'es');
    // Open player via hero play button
    await openFromHome(app, 3);

    const playerLines = app.doc.getElementById('player-lines');
    assert.equal(playerLines.children.length, 3);
    const line0Btn = playerLines.children[0].querySelector('.player__line');
    const line1Btn = playerLines.children[1].querySelector('.player__line');
    const line1Sync = playerLines.children[1].querySelectorAll('.line__act')[1];

    // Pick lines 0..2 so .is-picked is active before patching
    line0Btn.click();
    playerLines.children[2].querySelector('.player__line').dispatchEvent(
      app.makeEvent('click', { shiftKey: true }),
    );
    assert.equal(line1Btn.classList.contains('is-picked'), true);

    // 1. Edit line 1 via pencil button, change text, press Enter
    const line1Edit = playerLines.children[1].querySelectorAll('.line__act')[0];
    line1Edit.click();
    const textarea = playerLines.children[1].querySelector('.line__edit');
    assert.equal(app.doc.activeElement, textarea);
    textarea.value = 'Second line corrected.';
    textarea.dispatchEvent(app.makeEvent('keydown', { key: 'Enter' }));
    await tick();

    // DOM node must be the exact same button, still focused, with updated text and secondary span
    assertSameEl(playerLines.children[1].querySelector('.player__line'), line1Btn, 'edit_line should patch row in place');
    assertSameEl(app.doc.activeElement, line1Btn, 'focus should stay on .player__line after in-place edit');
    assert.match(line1Btn.textContent, /Second line corrected\./);
    assert.equal(line1Btn.querySelector('.player__second')?.textContent, 'Segunda linea.');
    assert.equal(line1Btn.classList.contains('is-picked'), true, '.is-picked should survive in-place edit');

    // 2. Retime with sayNow() while focus is on the sync button
    const video = app.doc.getElementById('player-video');
    video.currentTime = 10; // shift line 1 (5s -> 10s, +5000ms)
    line1Sync.focus();
    assertSameEl(app.doc.activeElement, line1Sync, 'sync button should be focused before sayNow');
    line1Sync.click();
    await tick();

    assertSameEl(playerLines.children[1].querySelectorAll('.line__act')[1], line1Sync, 'retime_subtitles should keep .line__act mounted');
    assertSameEl(app.doc.activeElement, line1Sync, 'focus should stay on sync button after sayNow()');
    assert.equal(line1Btn.querySelector('.num').textContent, '0:10', 'timestamp should update in place');
    assert.equal(line1Btn.classList.contains('is-picked'), true, '.is-picked should survive in-place retiming');

    // Clicking the kept button after retiming should seek to the NEW timestamp (10s), not the old 5s
    video.currentTime = 0;
    line1Btn.click();
    assert.equal(video.currentTime, 10, 'click handler should use updated line start time after in-place patch');
  } finally {
    app.restore();
  }
});

test('stopEditing restores focus on Escape and unchanged Enter, does not hijack blur, and line deletion falls back cleanly', async () => {
  let currentTracks = [
    makeTrack('en', [
      { start: 1000, end: 4000, text: 'Only two lines.' },
      { start: 5000, end: 8000, text: 'Second one.' },
    ]),
  ];

  const app = await bootApp({
    tasks: [makeTask(1)],
    tracks: currentTracks,
    invokeOverrides: {
      video_subtitles: () => currentTracks,
      edit_line: ({ index, text }) => {
        const next = text.trim() === ''
          ? currentTracks[0].lines.filter((_, i) => i !== index)
          : currentTracks[0].lines.map((l, i) => (i === index ? { ...l, text } : l));
        currentTracks = [makeTrack('en', next)];
        return currentTracks;
      },
    },
  });

  try {
    await openFromHome(app, 2);

    const playerLines = app.doc.getElementById('player-lines');
    const line1Btn = playerLines.children[1].querySelector('.player__line');

    // Escape cancel restores focus to parent .player__line
    playerLines.children[1].querySelectorAll('.line__act')[0].click();
    let textarea = playerLines.children[1].querySelector('.line__edit');
    assert.equal(app.doc.activeElement, textarea);
    textarea.dispatchEvent(app.makeEvent('keydown', { key: 'Escape' }));
    assert.equal(app.doc.activeElement, line1Btn, 'Escape should return focus to .player__line');

    // Unchanged Enter restores focus to parent .player__line
    playerLines.children[1].querySelectorAll('.line__act')[0].click();
    textarea = playerLines.children[1].querySelector('.line__edit');
    textarea.dispatchEvent(app.makeEvent('keydown', { key: 'Enter' }));
    assert.equal(app.doc.activeElement, line1Btn, 'unchanged Enter should return focus to .player__line');

    // Blur after tabbing/clicking elsewhere must NOT hijack focus back to .player__line
    playerLines.children[1].querySelectorAll('.line__act')[0].click();
    textarea = playerLines.children[1].querySelector('.line__edit');
    const closeBtn = app.doc.getElementById('player-close');
    closeBtn.focus(); // fires blur on textarea after activeElement becomes closeBtn
    assert.equal(app.doc.activeElement, closeBtn, 'blur should leave focus on the newly focused control');

    // Deleting line 1 (saving empty) rebuilds with 1 line and clamps focus to line 0
    playerLines.children[1].querySelectorAll('.line__act')[0].click();
    textarea = playerLines.children[1].querySelector('.line__edit');
    textarea.value = '   ';
    textarea.dispatchEvent(app.makeEvent('keydown', { key: 'Enter' }));
    await tick();
    assert.equal(playerLines.children.length, 1);
    assert.equal(app.doc.activeElement, playerLines.children[0].querySelector('.player__line'), 'deleting last line clamps focus to previous line');

    // Deleting the remaining line 0 falls back to #player-close
    playerLines.children[0].querySelectorAll('.line__act')[0].click();
    textarea = playerLines.children[0].querySelector('.line__edit');
    textarea.value = '';
    textarea.dispatchEvent(app.makeEvent('keydown', { key: 'Enter' }));
    await tick();
    assert.equal(playerLines.children.length, 0);
    assert.equal(app.doc.activeElement, closeBtn, 'deleting final remaining line falls back to #player-close');
  } finally {
    app.restore();
  }
});

test('#viewer boundary focus handoff moves focus from disabled prev/next to opposite enabled button or #viewer-close', async () => {
  const pics = [
    makeTask(10, { kind: 'picture', fileName: 'a.jpg', title: 'Pic A', group: 'post-1' }),
    makeTask(11, { kind: 'picture', fileName: 'b.jpg', title: 'Pic B', group: 'post-1' }),
  ];

  const app = await bootApp({
    tasks: pics,
    invokeOverrides: {
      library_tiles: () => [{ title: 'Today', tiles: [{ key: 'post-1', name: 'Post 1', ids: [10, 11] }] }],
    },
  });
  try {
    // Open Library in Grid view and click the 2-picture post tile to open #viewer
    app.doc.getElementById('place-library').click();
    app.doc.querySelector('#downloads-view [data-view="grid"]').click();
    const grid = app.doc.getElementById('download-grid');
    await until(() => grid.querySelector('.tile'), 'the grid tile for the 2-picture post');
    const tile = grid.querySelector('.tile');
    tile.click();

    const prev = app.doc.getElementById('viewer-prev');
    const next = app.doc.getElementById('viewer-next');
    assert.equal(prev.disabled, true);
    assert.equal(next.disabled, false);

    // Focus #viewer-next and click to reach the last item (index 1 of 2):
    // #viewer-next becomes disabled, focus must move to #viewer-prev (which becomes enabled).
    next.focus();
    next.click();
    assert.equal(next.disabled, true);
    assert.equal(prev.disabled, false);
    assert.equal(app.doc.activeElement, prev, 'reaching end should hand focus from #viewer-next to #viewer-prev');

    // Click #viewer-prev to return to index 0:
    // #viewer-prev becomes disabled, focus must move to #viewer-next (which becomes enabled).
    prev.click();
    assert.equal(prev.disabled, true);
    assert.equal(next.disabled, false);
    assert.equal(app.doc.activeElement, next, 'reaching start should hand focus from #viewer-prev to #viewer-next');
  } finally {
    app.restore();
  }
});

test('all five self-hiding inline buttons transfer focus before hiding', async () => {
  let undoLeft = 1;
  const tracks = [
    makeTrack('en', [
      { start: 1000, end: 4000, text: 'Alpha.' },
      { start: 5000, end: 8000, text: 'Beta.' },
    ]),
  ];

  const app = await bootApp({
    tasks: [
      makeTask(1, { watchedSeconds: 20, duration: 120 }),
      makeTask(2, { kind: 'picture', fileName: 'pic.jpg', title: 'Sunset' }),
    ],
    tracks,
    invokeOverrides: {
      video_subtitles: () => tracks,
      retime_subtitles: () => tracks,
      undo_subtitles: () => tracks,
      subtitle_undos: () => undoLeft,
    },
  });

  try {
    // Open player (video 1 has watchedSeconds: 20 so #player-resumed appears)
    await openFromHome(app, 2);
    const video = app.doc.getElementById('player-video');
    video.dispatchEvent(app.makeEvent('loadedmetadata', { bubbles: false }));

    // 1. #player-restart
    const restartBtn = app.doc.getElementById('player-restart');
    app.doc.getElementById('player-resumed').hidden = false;
    restartBtn.focus();
    assert.equal(app.doc.activeElement, restartBtn);
    restartBtn.click();
    assert.equal(app.doc.getElementById('player-resumed').hidden, true);
    assert.equal(app.doc.activeElement, video, '#player-restart should hand focus to #player-video');

    // 2. #player-pick-clear
    const playerLines = app.doc.getElementById('player-lines');
    const line0 = playerLines.children[0].querySelector('.player__line');
    const line1 = playerLines.children[1].querySelector('.player__line');
    line0.click();
    line1.dispatchEvent(app.makeEvent('click', { shiftKey: true }));
    const pickClear = app.doc.getElementById('player-pick-clear');
    pickClear.focus();
    assert.equal(app.doc.activeElement, pickClear);
    pickClear.click();
    assert.equal(app.doc.getElementById('player-pick').hidden, true);
    assert.equal(app.doc.activeElement, line0, '#player-pick-clear should hand focus to anchored .player__line');

    // 3. #player-fixed-undo when left > 0 (stays) and when left === 0 (moves to #player-fixed-close)
    playerLines.children[0].querySelectorAll('.line__act')[1].click(); // sayNow -> shows #player-fixed
    await tick();
    const fixedUndo = app.doc.getElementById('player-fixed-undo');
    const fixedClose = app.doc.getElementById('player-fixed-close');
    fixedUndo.focus();
    assert.equal(app.doc.activeElement, fixedUndo);
    undoLeft = 1;
    fixedUndo.click();
    await tick();
    assert.equal(fixedUndo.hidden, false);
    assert.equal(app.doc.activeElement, fixedUndo, '#player-fixed-undo keeps focus while undos remain');

    undoLeft = 0;
    fixedUndo.click();
    await tick();
    assert.equal(fixedUndo.hidden, true);
    assert.equal(app.doc.activeElement, fixedClose, '#player-fixed-undo hands focus to #player-fixed-close when left === 0');

    // 4. #player-fixed-close -> active .player__line (or #player-close)
    fixedClose.focus();
    fixedClose.click();
    assert.equal(app.doc.getElementById('player-fixed').hidden, true);
    assert.ok(
      app.doc.activeElement === line0 || app.doc.activeElement === line1 || app.doc.activeElement === app.doc.getElementById('player-close'),
      '#player-fixed-close should hand focus to active .player__line or #player-close',
    );
    assert.notEqual(app.doc.activeElement, app.doc.body);

    // 5. #narrow-clear in Library (when #downloads-find is visible)
    app.doc.getElementById('player-close').click();
    app.doc.getElementById('place-library').click();
    const findInput = app.doc.getElementById('downloads-find');
    findInput.value = 'zzznomatch';
    findInput.dispatchEvent(app.makeEvent('input'));
    const narrowClear = app.doc.getElementById('narrow-clear');
    assert.equal(app.doc.getElementById('downloads-none').hidden, false);
    narrowClear.focus();
    assertSameEl(app.doc.activeElement, narrowClear, '#narrow-clear should be focused');
    narrowClear.click();
    assert.equal(app.doc.getElementById('downloads-none').hidden, true);
    assertSameEl(app.doc.activeElement, findInput, '#narrow-clear should hand focus to #downloads-find when visible');

    // Also verify #narrow-clear fallback when #downloads-find-field is hidden
    app.doc.getElementById('downloads-find-field').hidden = true;
    app.doc.getElementById('downloads-none').hidden = false;
    narrowClear.focus();
    narrowClear.click();
    assert.notEqual(app.doc.activeElement, app.doc.body, '#narrow-clear should focus a visible library control when find field is hidden');
    assert.ok(
      app.doc.querySelector('.downloads').contains(app.doc.activeElement),
      '#narrow-clear fallback should stay inside .downloads library section',
    );
    await tick();
  } finally {
    app.restore();
  }
});

test('Shift+Enter and Shift+Space on .player__line select transcript clip ranges from playing.anchor', async () => {
  const tracks = [
    makeTrack('en', [
      { start: 1000, end: 4000, text: 'One.' },
      { start: 5000, end: 8000, text: 'Two.' },
      { start: 9000, end: 12000, text: 'Three.' },
      { start: 13000, end: 16000, text: 'Four.' },
    ]),
  ];

  const app = await bootApp({
    tasks: [makeTask(1)],
    tracks,
    invokeOverrides: { video_subtitles: () => tracks },
  });

  try {
    await openFromHome(app, 4);

    const playerLines = app.doc.getElementById('player-lines');
    const lines = [...playerLines.children].map((li) => li.querySelector('.player__line'));

    // Set anchor on line 1 via click
    lines[1].click();

    // Shift+Enter on line 3 selects lines 1..3
    const evEnter = app.makeEvent('keydown', { key: 'Enter', shiftKey: true });
    lines[3].dispatchEvent(evEnter);
    assert.equal(evEnter.defaultPrevented, true, 'Shift+Enter should call preventDefault()');
    assert.equal(app.doc.getElementById('player-pick').hidden, false);
    assert.equal(lines[0].classList.contains('is-picked'), false);
    assert.equal(lines[1].classList.contains('is-picked'), true);
    assert.equal(lines[2].classList.contains('is-picked'), true);
    assert.equal(lines[3].classList.contains('is-picked'), true);

    // Shift+Space on line 0 selects reverse range 0..1
    const evSpace = app.makeEvent('keydown', { key: ' ', shiftKey: true });
    lines[0].dispatchEvent(evSpace);
    assert.equal(evSpace.defaultPrevented, true, 'Shift+Space should call preventDefault()');
    assert.equal(lines[0].classList.contains('is-picked'), true);
    assert.equal(lines[1].classList.contains('is-picked'), true);
    assert.equal(lines[2].classList.contains('is-picked'), false);
  } finally {
    app.restore();
  }
});
