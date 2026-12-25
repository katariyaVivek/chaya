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
let activeFlush = null;
const flushMicrotasks = async (rounds = 8) => {
  for (let i = 0; i < rounds; i++) await Promise.resolve();
};
const tick = async () => {
  if (activeFlush) await activeFlush();
  else await flushMicrotasks();
};
/** Waits until `ready` holds, however slow the machine: a set wait is too short on a busy one. */
const until = async (ready, what) => {
  const deadline = performance.now() + 10_000;
  while (!ready()) {
    assert.ok(performance.now() < deadline, `waited too long for ${what}`);
    if (activeFlush) await activeFlush();
    if (ready()) break;
    await new Promise((r) => realSetTimeout(r, 5));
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
      // The app's core finds names (`core::find`): enough of it for these tests
      case 'find_downloads': return {
        ids: tasks.filter((t) => t.title.toLowerCase().includes(args.query.trim().toLowerCase())).map((t) => t.id),
        closest: false,
      };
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

  const url = new URL(`../ui/main.js?boot=${Date.now()}-${Math.random()}`, import.meta.url);
  await import(url.href);
  // Flush initial list_downloads / arrange / showHome microtasks and RAFs deterministically.
  await flush();

  function restore() {
    if (activeFlush === flush) activeFlush = null;
    rafQueue.clear();
    for (const id of intervals) clearInterval(id);
    for (const id of timeouts) prevGlobals.clearTimeout(id);
    timeouts.clear();
    for (const [k, v] of Object.entries(prevGlobals)) {
      if (v === undefined) delete globalThis[k];
      else globalThis[k] = v;
    }
  }

  function emit(name, payload) {
    for (const fn of eventListeners.get(name) ?? []) fn({ payload });
  }

  return { doc, makeEvent, invokeCalls, storage, emit, flush, restore };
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
    await until(() => !app.doc.getElementById('downloads-none').hidden, 'nothing matches');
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

test('showSecond() preserves keyboard focus on swatch, size, and font toggles without stealing focus', async () => {
  const tracks = [
    makeTrack('en', [{ start: 1000, end: 4000, text: 'Hello.' }]),
    makeTrack('es', [{ start: 1000, end: 4000, text: 'Hola.' }]),
  ];
  const app = await bootApp({
    tasks: [makeTask(1)],
    tracks,
    invokeOverrides: { video_subtitles: () => tracks },
  });

  try {
    app.storage.set('chaya.player.second', 'es');
    await openFromHome(app, 1);
    app.doc.getElementById('tab-subtitles').click();

    const styles = app.doc.getElementById('player-styles');
    assert.equal(styles.hidden, false);

    // 1. Color swatch toggle
    const yellowSwatch = [...styles.querySelectorAll('.swatch')].find((b) => b.title === 'yellow');
    assert.ok(yellowSwatch, 'expected yellow swatch in #player-styles');
    const swatchKey = yellowSwatch.dataset.styleKey;
    assert.ok(swatchKey, 'swatch should carry data-style-key');
    yellowSwatch.focus();
    yellowSwatch.click();
    const rebuiltSwatch = styles.querySelector(`[data-style-key="${swatchKey}"]`);
    assert.ok(rebuiltSwatch && rebuiltSwatch !== yellowSwatch, 'swatch should be rebuilt');
    assert.equal(rebuiltSwatch.getAttribute('aria-pressed'), 'true');
    assertSameEl(app.doc.activeElement, rebuiltSwatch, 'focus should remain on rebuilt color swatch');

    // 2. Size button toggle
    const largeBtn = [...styles.querySelectorAll('button')].find((b) => b.textContent === 'L');
    assert.ok(largeBtn, 'expected L size button in #player-styles');
    const sizeKey = largeBtn.dataset.styleKey;
    assert.ok(sizeKey, 'size button should carry data-style-key');
    largeBtn.focus();
    largeBtn.click();
    const rebuiltSize = styles.querySelector(`[data-style-key="${sizeKey}"]`);
    assert.equal(rebuiltSize.getAttribute('aria-pressed'), 'true');
    assertSameEl(app.doc.activeElement, rebuiltSize, 'focus should remain on rebuilt size button');

    // 3. Font button toggle
    const monoBtn = [...styles.querySelectorAll('button')].find((b) => b.textContent === 'Mono');
    assert.ok(monoBtn, 'expected Mono font button in #player-styles');
    const fontKey = monoBtn.dataset.styleKey;
    assert.ok(fontKey, 'font button should carry data-style-key');
    monoBtn.focus();
    monoBtn.click();
    const rebuiltFont = styles.querySelector(`[data-style-key="${fontKey}"]`);
    assert.equal(rebuiltFont.getAttribute('aria-pressed'), 'true');
    assertSameEl(app.doc.activeElement, rebuiltFont, 'focus should remain on rebuilt font button');

    // 4. Re-render while focus is elsewhere must NOT steal focus
    const closeBtn = app.doc.getElementById('player-close');
    closeBtn.focus();
    const smallBtn = [...styles.querySelectorAll('button')].find((b) => b.textContent === 'S');
    smallBtn.click();
    assertSameEl(app.doc.activeElement, closeBtn, 'showSecond() must not steal focus from outside #player-styles');
    await tick();
  } finally {
    app.restore();
  }
});

test('showVersions() preserves keyboard focus across async translation version switches and never steals focus', async () => {
  const tracks = [
    makeTrack('en', [{ start: 1000, end: 4000, text: 'Hello.' }]),
    makeTrack('es', [{ start: 1000, end: 4000, text: 'Hola.' }]),
  ];
  let versions = [
    { to: 'es', model: 'gpt-4o', made: 1700000000, whole: true, inFile: true },
    { to: 'es', model: 'claude-3.5', made: 1700001000, whole: true, inFile: false },
  ];
  const app = await bootApp({
    tasks: [makeTask(1)],
    tracks,
    invokeOverrides: {
      video_subtitles: () => tracks,
      video_translations: () => versions.map((v) => ({ ...v })),
      use_translation: ({ model }) => {
        versions = versions.map((v) => ({ ...v, inFile: v.model === model }));
      },
    },
  });

  try {
    app.storage.set('chaya.player.second', 'es');
    await openFromHome(app, 1);
    app.doc.getElementById('tab-subtitles').click();

    const box = app.doc.getElementById('player-versions');
    await until(() => !box.hidden && box.querySelectorAll('button').length === 2, 'translation version buttons');

    const claudeBtn = [...box.querySelectorAll('button')].find((b) => b.textContent === 'claude-3.5');
    assert.ok(claudeBtn, 'expected claude-3.5 version button');
    const versionKey = claudeBtn.dataset.version;
    assert.ok(versionKey, 'version button should carry data-version');

    claudeBtn.focus();
    claudeBtn.click();
    await until(
      () => box.querySelector(`[data-version="${versionKey}"]`)?.getAttribute('aria-pressed') === 'true',
      'rebuilt pressed claude-3.5 version button',
    );
    const rebuiltClaude = box.querySelector(`[data-version="${versionKey}"]`);
    assertSameEl(app.doc.activeElement, rebuiltClaude, 'focus should stay on rebuilt translation version button');

    // If the focused version disappears during reload, fall back to [aria-pressed="true"]
    versions = [
      { to: 'es', model: 'gpt-4o', made: 1700000000, whole: true, inFile: true },
      { to: 'es', model: 'gemini-2.5', made: 1700002000, whole: true, inFile: false },
    ];
    // Trigger showSecond() -> showVersions() via a style button click without moving focus away from box
    const styles = app.doc.getElementById('player-styles');
    styles.querySelector('.swatch').click();
    await until(
      () => [...box.querySelectorAll('button')].some((b) => b.textContent === 'gemini-2.5'),
      'updated version list without claude-3.5',
    );
    const pressedBtn = box.querySelector('[aria-pressed="true"]');
    assertSameEl(app.doc.activeElement, pressedBtn, 'focus should fall back to [aria-pressed="true"] when focused version disappears');

    // Background re-render when focus is outside #player-versions must not steal focus
    const closeBtn = app.doc.getElementById('player-close');
    closeBtn.focus();
    const geminiBtn = [...box.querySelectorAll('button')].find((b) => b.textContent === 'gemini-2.5');
    geminiBtn.click();
    await until(
      () => [...box.querySelectorAll('button')].find((b) => b.textContent === 'gemini-2.5')?.getAttribute('aria-pressed') === 'true',
      'gemini-2.5 becomes pressed',
    );
    assertSameEl(app.doc.activeElement, closeBtn, 'showVersions() must not steal focus from outside #player-versions');
  } finally {
    app.restore();
  }
});

test('showSpeechSettings() preserves focus on local pick, cloud pick, model deletion, and deletion refusal', async () => {
  let speechState = {
    available: true,
    card: true,
    used: 500_000_000,
    ownKey: false,
    jobs: [],
    settings: { model: 'small', service: null, language: null, everyDownload: false, graphicsCard: true },
    models: [
      { id: 'tiny', name: 'Tiny', size: 75_000_000, fetched: true, arrived: 0, note: 'Fast' },
      { id: 'small', name: 'Small', size: 425_000_000, fetched: true, arrived: 0, note: 'Balanced' },
    ],
    clouds: [
      { id: 'groq', name: 'Groq', model: 'whisper-large-v3', price: '$0.04/hr', ready: true },
    ],
  };
  let refuseDelete = false;

  const app = await bootApp({
    invokeOverrides: {
      speech_status: () => ({
        ...speechState,
        settings: { ...speechState.settings },
        models: speechState.models.map((m) => ({ ...m })),
        clouds: speechState.clouds.map((c) => ({ ...c })),
      }),
      set_speech: ({ settings }) => {
        speechState.settings = { ...settings };
      },
      delete_speech_model: ({ id }) => {
        if (refuseDelete) return Promise.reject('Model is in use');
        speechState.models = speechState.models.map((m) => (m.id === id ? { ...m, fetched: false, arrived: 0 } : m));
        speechState.used = 425_000_000;
        return null;
      },
    },
  });

  try {
    app.doc.getElementById('settings-button').click();
    const list = app.doc.getElementById('speech-models');
    await until(() => list.querySelectorAll('.model__pick').length === 3, 'speech model buttons');

    // 1. Select local model
    const tinyPick = list.querySelector('[data-speech-pick="local:tiny"]');
    assert.ok(tinyPick, 'expected local:tiny pick button');
    tinyPick.focus();
    tinyPick.click();
    const rebuiltTiny = list.querySelector('[data-speech-pick="local:tiny"]');
    assert.equal(rebuiltTiny.getAttribute('aria-pressed'), 'true');
    assertSameEl(app.doc.activeElement, rebuiltTiny, 'focus should stay on rebuilt local model pick button');

    // 2. Select cloud service
    const groqPick = list.querySelector('[data-speech-pick="cloud:groq"]');
    assert.ok(groqPick, 'expected cloud:groq pick button');
    groqPick.focus();
    groqPick.click();
    const rebuiltGroq = list.querySelector('[data-speech-pick="cloud:groq"]');
    assert.equal(rebuiltGroq.getAttribute('aria-pressed'), 'true');
    assertSameEl(app.doc.activeElement, rebuiltGroq, 'focus should stay on rebuilt cloud service pick button');

    // 3. Delete model refused -> focus remains on the delete button
    refuseDelete = true;
    const tinyDelete = list.querySelector('[data-speech-delete="tiny"]');
    assert.ok(tinyDelete, 'expected tiny delete button');
    tinyDelete.focus();
    tinyDelete.click();
    await until(() => app.doc.getElementById('speech-used').textContent === 'Model is in use', 'refusal message');
    const rebuiltDelete = list.querySelector('[data-speech-delete="tiny"]');
    assertSameEl(app.doc.activeElement, rebuiltDelete, 'focus should stay on .model__delete when deletion is refused');

    // 4. Delete model succeeds -> .model__delete disappears, focus moves to that model's .model__pick
    refuseDelete = false;
    rebuiltDelete.click();
    await until(() => !list.querySelector('[data-speech-delete="tiny"]'), 'tiny delete button removed');
    const tinyPickAfterDelete = list.querySelector('[data-speech-pick="local:tiny"]');
    assertSameEl(app.doc.activeElement, tinyPickAfterDelete, 'focus should move to local:tiny .model__pick after deletion');

    // 5. Re-render when focus is outside #speech-models must not steal focus
    const settingsClose = app.doc.getElementById('settings-close');
    settingsClose.focus();
    list.querySelector('[data-speech-pick="local:small"]').click();
    assertSameEl(app.doc.activeElement, settingsClose, 'showSpeechSettings() must not steal focus from outside #speech-models');
    await tick();
  } finally {
    app.restore();
  }
});

test('showClips() preserves focus across clip selection, closeCut(), Play button, and clip deletion', async () => {
  const tracks = [
    makeTrack('en', [
      { start: 1000, end: 4000, text: 'First line.' },
      { start: 5000, end: 8000, text: 'Second line.' },
    ]),
  ];
  let clips = [
    { id: 101, name: 'Opening', start: 1000, end: 4000 },
    { id: 102, name: 'Finale', start: 5000, end: 8000 },
  ];
  const app = await bootApp({
    tasks: [makeTask(1)],
    tracks,
    invokeOverrides: {
      video_subtitles: () => tracks,
      video_clips: () => clips.map((c) => ({ ...c })),
      video_player_state: () => ({ start: 0, chapters: [], made: null, highlights: null, clips: clips.map((c) => ({ ...c })) }),
      remove_clip: ({ clip }) => {
        clips = clips.filter((c) => c.id !== clip);
        return clips.map((c) => ({ ...c }));
      },
    },
  });

  try {
    await openFromHome(app, 2);
    app.doc.getElementById('tab-clips').click();
    const list = app.doc.getElementById('player-clips');
    await until(() => list.children.length === 2, 'two clip rows');

    // 1. Clicking a clip button calls openCut() -> showClips() and keeps focus on rebuilt clip button
    const clip101 = list.querySelector('[data-clip="101"]');
    assert.ok(clip101, 'expected clip 101 button');
    clip101.focus();
    clip101.click();
    const rebuilt101 = list.querySelector('[data-clip="101"]');
    assert.ok(rebuilt101 && rebuilt101 !== clip101, 'clip 101 button should be rebuilt');
    assert.equal(rebuilt101.getAttribute('aria-pressed'), 'true');
    assertSameEl(app.doc.activeElement, rebuilt101, 'focus should remain on rebuilt clip button after openCut()');

    // 2. Pressing Escape while focused on the clip button calls closeCut() -> showClips() and keeps focus
    app.doc.dispatchEvent(app.makeEvent('keydown', { key: 'Escape' }));
    const afterClose = list.querySelector('[data-clip="101"]');
    assert.equal(afterClose.getAttribute('aria-pressed'), 'false');
    assertSameEl(app.doc.activeElement, afterClose, 'focus should remain on clip button after closeCut()');

    // 3. Focus on clip Play button survives showClips() re-render
    const play102 = list.querySelector('[data-clip-play="102"]');
    assert.ok(play102, 'expected clip 102 Play button with data-clip-play');
    play102.focus();
    app.doc.getElementById('player-clips').querySelector('[data-clip="101"]').click(); // triggers showClips() without moving focus
    const rebuiltPlay102 = list.querySelector('[data-clip-play="102"]');
    assertSameEl(app.doc.activeElement, rebuiltPlay102, 'focus should remain on rebuilt clip Play button');

    // 4. Background showClips() must not steal focus when focus is outside #player-clips
    const closeBtn = app.doc.getElementById('player-close');
    closeBtn.focus();
    list.querySelector('[data-clip="102"]').click();
    assertSameEl(app.doc.activeElement, closeBtn, 'showClips() must not steal focus from outside #player-clips');

    // 5. Removing the focused last clip clamps focus to the previous sibling
    const clip102 = list.querySelector('[data-clip="102"]');
    clip102.focus();
    app.doc.getElementById('cut-remove').click();
    await until(() => list.children.length === 1, 'clip 102 removed');
    const remaining101 = list.querySelector('[data-clip="101"]');
    assertSameEl(app.doc.activeElement, remaining101, 'removing focused last clip should clamp focus to sibling');
    await tick();
  } finally {
    app.restore();
  }
});

test('chips() and showSources() preserve focus on toggle-on, toggle-off, and fallback when group hides', async () => {
  const tasks = [
    makeTask(1, { kind: 'video', site: 'youtube', title: 'YT Video' }),
    makeTask(2, { kind: 'picture', site: 'instagram', title: 'IG Photo' }),
  ];
  const app = await bootApp({ tasks });

  try {
    app.doc.getElementById('place-library').click();
    const kinds = app.doc.getElementById('narrow-kind');
    const sources = app.doc.getElementById('side-sources');
    await until(() => kinds.querySelectorAll('button').length === 2, 'two kind chips');
    await until(() => sources.querySelectorAll('button').length === 2, 'two source buttons');

    // 1. Kind chip toggle-on and toggle-off
    const videoChip = kinds.querySelector('[data-value="video"]');
    assert.ok(videoChip, 'expected video kind chip with data-value');
    videoChip.focus();
    videoChip.click();
    const videoPressed = kinds.querySelector('[data-value="video"]');
    assert.equal(videoPressed.getAttribute('aria-pressed'), 'true');
    assertSameEl(app.doc.activeElement, videoPressed, 'focus should stay on video chip when toggled on');

    videoPressed.click();
    const videoUnpressed = kinds.querySelector('[data-value="video"]');
    assert.equal(videoUnpressed.getAttribute('aria-pressed'), 'false');
    assertSameEl(app.doc.activeElement, videoUnpressed, 'focus should stay on video chip when toggled off');

    // 2. Source filter toggle-on and toggle-off
    const ytBtn = sources.querySelector('[data-site="youtube"]');
    assert.ok(ytBtn, 'expected youtube source button with data-site');
    ytBtn.focus();
    ytBtn.click();
    const ytPressed = sources.querySelector('[data-site="youtube"]');
    assert.equal(ytPressed.getAttribute('aria-pressed'), 'true');
    assertSameEl(app.doc.activeElement, ytPressed, 'focus should stay on youtube source button when toggled on');

    ytPressed.click();
    const ytUnpressed = sources.querySelector('[data-site="youtube"]');
    assert.equal(ytUnpressed.getAttribute('aria-pressed'), 'false');
    assertSameEl(app.doc.activeElement, ytUnpressed, 'focus should stay on youtube source button when toggled off');

    // 3. Re-render when focus is elsewhere must not steal focus
    const findInput = app.doc.getElementById('downloads-find');
    findInput.focus();
    kinds.querySelector('[data-value="picture"]').click();
    assertSameEl(app.doc.activeElement, findInput, 'chips() must not steal focus from #downloads-find');
    sources.querySelector('[data-site="instagram"]').click();
    assertSameEl(app.doc.activeElement, findInput, 'showSources() must not steal focus from #downloads-find');

    // 4. Unpressing a filter whose only item was removed hides the group and falls back predictably
    app.emit('download', { type: 'removed', id: 2 });
    await until(() => !kinds.hidden && !sources.hidden, 'selected filters stay shown while pressed');
    // Unpress kind filter -> only video remains -> #narrow-kind hides -> focus falls back to #downloads-find
    const picChip = kinds.querySelector('[data-value="picture"]');
    picChip.focus();
    picChip.click();
    assert.equal(kinds.hidden, true, '#narrow-kind should hide when fewer than two kinds remain');
    assertSameEl(app.doc.activeElement, findInput, 'chips() should fall back to #downloads-find when group hides');

    // Unpress source filter -> only youtube remains -> #side-sources hides -> focus falls back to #place-library
    const igBtn = sources.querySelector('[data-site="instagram"]');
    igBtn.focus();
    igBtn.click();
    assert.equal(sources.hidden, true, '#side-sources should hide when fewer than two sources remain');
    assertSameEl(app.doc.activeElement, app.doc.getElementById('place-library'), 'showSources() should fall back to #place-library when group hides');
    await tick();
  } finally {
    app.restore();
  }
});

test('the find box asks only about the downloads the view shows, again when the view changes', async () => {
  const tasks = [
    makeTask(1, { kind: 'video', site: 'youtube', title: 'Madison' }),
    makeTask(2, { kind: 'video', site: 'youtube', title: 'Medison', state: 'downloading' }),
  ];
  const app = await bootApp({ tasks });
  const asked = (cmd = 'find_downloads') => app.invokeCalls.filter((c) => c.cmd === cmd).map((c) => c.args.among);

  try {
    app.doc.getElementById('place-library').click();
    const box = app.doc.getElementById('downloads-find');
    box.value = 'medison';
    box.dispatchEvent(app.makeEvent('input'));
    await until(() => asked().length === 1, 'the names asked for');
    assert.equal(asked()[0], null, 'the list shows every download');
    await until(() => asked('search_lines').length === 1, 'the lines asked for');

    const views = app.doc.getElementById('downloads-view');
    views.querySelector('[data-view="grid"]').click();
    await until(() => asked().length === 2, 'the names asked for again in the grid');
    assert.deepEqual(asked()[1], [1], 'the grid holds only what is saved');
    assert.deepEqual(asked('search_lines'), [null, [1]], 'and so do the lines, by whose names they may be guessed at');

    // One saved meanwhile joins it
    app.emit('download', { type: 'changed', task: { ...tasks[1], state: 'completed' } });
    await until(() => asked().length === 3, 'the names asked for again once saved');
    assert.deepEqual([...asked()[2]].sort(), [1, 2]);
    await tick();
  } finally {
    app.restore();
  }
});

test('the lines are searched again when a download leaves the list or is renamed, keeping the focus on a line', async () => {
  const tasks = [makeTask(1, { title: 'Medison' }), makeTask(2, { title: 'Madison' })];
  const line = (start, text) => ({ id: 2, title: 'Madison', start, language: 'en', text, marks: [] });
  let hits = [line(1000, 'Madison one'), line(2000, 'Madison two')];
  const app = await bootApp({ tasks, invokeOverrides: { search_lines: () => ({ hits, total: hits.length, closest: true }) } });
  const asked = () => app.invokeCalls.filter((c) => c.cmd === 'search_lines').length;

  try {
    app.doc.getElementById('place-library').click();
    const box = app.doc.getElementById('downloads-find');
    box.value = 'medison';
    box.dispatchEvent(app.makeEvent('input'));
    const shown = () => app.doc.getElementById('downloads-lines').querySelectorAll('.lines__line');
    await until(() => shown().length === 2, 'the lines');
    const second = shown()[1];
    second.focus();

    // The lines nearest to the words depend on the names, so a name that changes asks for them again
    app.emit('download', { type: 'changed', task: { ...tasks[0], title: 'Another' } });
    await until(() => asked() === 2, 'the lines asked for again once renamed');
    await tick();
    assertSameEl(app.doc.activeElement, second, 'the same answer leaves the lines as they are');

    hits = [line(500, 'Madison before'), ...hits];
    app.emit('download', { type: 'removed', id: 1 });
    await until(() => shown().length === 3, 'the lines asked for again once removed');
    assertSameEl(app.doc.activeElement, shown()[2], 'the focus stays on its line');
  } finally {
    app.restore();
  }
});

test('showAi() moves focus to #ai-key (or #ai-service when hidden) after Remove it, and never steals focus', async () => {
  let aiState = {
    services: [
      { id: 'openai', name: 'OpenAI', key: true, local: false, keysAt: 'https://platform.openai.com/api-keys' },
      { id: 'ollama', name: 'Ollama', key: false, local: true, address: 'http://localhost:11434/v1' },
    ],
    settings: { service: 'openai', address: null, model: 'gpt-4o' },
    keys: ['openai'],
    running: [],
  };
  let refuseForget = false;
  let switchToLocalOnForget = false;

  const app = await bootApp({
    invokeOverrides: {
      ai_status: () => ({
        services: aiState.services.map((s) => ({ ...s })),
        settings: { ...aiState.settings },
        keys: [...aiState.keys],
        running: [...aiState.running],
      }),
      forget_ai_key: ({ service }) => {
        if (refuseForget) return Promise.reject('Could not remove key');
        aiState.keys = aiState.keys.filter((k) => k !== service);
        if (switchToLocalOnForget) aiState.settings.service = 'ollama';
        return null;
      },
      ai_models: () => [],
    },
  });

  try {
    app.doc.getElementById('settings-button').click();
    const aiKeyNote = app.doc.getElementById('ai-key-note');
    await until(() => aiKeyNote.querySelector('button')?.textContent === 'Remove it', 'Remove it button');

    // 1. Refused removal keeps focus on rebuilt Remove it button
    refuseForget = true;
    const removeBtn = aiKeyNote.querySelector('button');
    removeBtn.focus();
    removeBtn.click();
    await tick();
    const rebuiltRemove = aiKeyNote.querySelector('button');
    assert.equal(rebuiltRemove?.textContent, 'Remove it');
    assertSameEl(app.doc.activeElement, rebuiltRemove, 'focus should stay on Remove it when removal fails');

    // 2. Successful removal moves focus to #ai-key when #ai-key-box is visible
    refuseForget = false;
    rebuiltRemove.click();
    await until(() => aiKeyNote.querySelector('button')?.textContent !== 'Remove it', 'Remove it disappears');
    assertSameEl(app.doc.activeElement, app.doc.getElementById('ai-key'), 'focus should move to #ai-key after Remove it');

    // 3. When #ai-key-box becomes hidden on reload, focus falls back to #ai-service
    aiState.keys = ['openai'];
    // Re-open settings to trigger loadAi() with key present
    app.doc.getElementById('settings-close').click();
    app.doc.getElementById('settings-button').click();
    await until(() => aiKeyNote.querySelector('button')?.textContent === 'Remove it', 'Remove it restored');
    switchToLocalOnForget = true;
    const removeBtn2 = aiKeyNote.querySelector('button');
    removeBtn2.focus();
    assertSameEl(app.doc.activeElement, removeBtn2, 'removeBtn2 should be focused before click');
    removeBtn2.click();
    await until(() => app.doc.getElementById('ai-key-box').hidden === true, '#ai-key-box hides for local service');
    const aiServiceControl = app.doc.getElementById('ai-service-picker') ?? app.doc.getElementById('ai-service');
    assertSameEl(app.doc.activeElement, aiServiceControl, 'focus should fall back to #ai-service-picker when #ai-key-box hides');

    // 4. Background loadAi() while focus is elsewhere must not steal focus
    aiState.settings.service = 'openai';
    aiState.keys = ['openai'];
    const settingsClose = app.doc.getElementById('settings-close');
    settingsClose.focus();
    app.doc.getElementById('settings-close').click();
    app.doc.getElementById('settings-button').click();
    await until(() => aiKeyNote.querySelector('button')?.textContent === 'Remove it', 'Remove it re-rendered');
    assert.notEqual(app.doc.activeElement, app.doc.getElementById('ai-key'), 'showAi() must not steal focus when focus was outside #ai-key-note');
    await tick();
  } finally {
    app.restore();
  }
});

test('viewer and player dialogs reference active titles via aria-labelledby with Pictures/Player fallbacks', async () => {
  const app = await bootApp({
    tasks: [
      makeTask(1, { kind: 'picture', title: 'Sunset over bay', fileName: 'sunset.jpg', site: 'instagram', group: 'post-1' }),
      makeTask(2, { kind: 'picture', title: '', fileName: '', site: 'instagram', group: 'post-1' }),
      makeTask(3, { kind: 'video', title: 'Demo talk', fileName: 'demo.mp4', site: 'youtube' }),
      makeTask(4, { kind: 'video', title: '', fileName: '', site: 'youtube' }),
    ],
    invokeOverrides: {
      library_tiles: () => [{ title: 'Today', tiles: [{ key: 'post-1', name: 'Post 1', ids: [1, 2] }] }],
      download_sections: () => [{ title: 'Today', ids: [1, 2, 3, 4] }],
    },
  });

  try {
    assert.equal(app.doc.getElementById('viewer').getAttribute('aria-labelledby'), 'viewer-title');
    assert.equal(app.doc.getElementById('viewer').getAttribute('aria-label'), null);
    assert.equal(app.doc.getElementById('player').getAttribute('aria-labelledby'), 'player-title');
    assert.equal(app.doc.getElementById('player').getAttribute('aria-label'), null);

    // Open Library in Grid view and click the 2-picture post tile to open #viewer
    app.doc.getElementById('place-library').click();
    app.doc.querySelector('#downloads-view [data-view="grid"]').click();
    const grid = app.doc.getElementById('download-grid');
    await until(() => grid.querySelector('.tile'), 'the grid tile for the 2-picture post');
    grid.querySelector('.tile').click();
    assert.equal(app.doc.getElementById('viewer').hidden, false);
    assert.equal(app.doc.getElementById('viewer-title').textContent, 'Sunset over bay');

    // Step to unnamed picture -> falls back to 'Pictures'
    app.doc.getElementById('viewer-next').click();
    assert.equal(app.doc.getElementById('viewer-title').textContent, 'Pictures');
    app.doc.getElementById('viewer-close').click();
    assert.equal(app.doc.getElementById('viewer').hidden, true);

    // Switch to List view and open named/unnamed videos in player
    app.doc.querySelector('#downloads-view [data-view="list"]').click();
    const list = app.doc.getElementById('download-list');
    await until(() => list.querySelectorAll('.row').length === 4, 'library rows');

    const row3 = list.querySelector('[data-id="3"] .row__title');
    row3.click();
    assert.equal(app.doc.getElementById('player').hidden, false);
    assert.equal(app.doc.getElementById('player-title').textContent, 'Demo talk');
    app.doc.getElementById('player-close').click();

    const row4 = list.querySelector('[data-id="4"] .row__title');
    row4.click();
    assert.equal(app.doc.getElementById('player').hidden, false);
    assert.equal(app.doc.getElementById('player-title').textContent, 'Player');
    app.doc.getElementById('player-close').click();
    await tick();
  } finally {
    app.restore();
  }
});

test('#player-full syncs aria-pressed across click, F key, Escape, export, and closePlayer()', async () => {
  const app = await bootApp({
    tasks: [makeTask(1, { title: 'Clip demo', fileName: 'clip.mp4' })],
    invokeOverrides: {
      video_player_state: () => ({
        start: 0,
        chapters: [],
        made: null,
        highlights: null,
        clips: [{ id: 10, name: 'Intro', start: 0, end: 5000 }],
      }),
    },
  });

  try {
    await until(() => !app.doc.getElementById('home-hero').hidden, 'home hero');
    app.doc.getElementById('hero-play').click();
    await until(() => !app.doc.getElementById('player').hidden, 'player open');

    const fullBtn = app.doc.getElementById('player-full');
    const playerEl = app.doc.getElementById('player');
    assert.equal(fullBtn.getAttribute('aria-pressed'), 'false');

    // 1. Button click toggles on and off
    fullBtn.click();
    assert.equal(playerEl.classList.contains('player--full'), true);
    assert.equal(fullBtn.getAttribute('aria-pressed'), 'true');
    fullBtn.click();
    assert.equal(playerEl.classList.contains('player--full'), false);
    assert.equal(fullBtn.getAttribute('aria-pressed'), 'false');

    // 2. F key toggles on, Escape exits full window
    app.doc.dispatchEvent(app.makeEvent('keydown', { key: 'f', target: app.doc.getElementById('player-video') }));
    assert.equal(playerEl.classList.contains('player--full'), true);
    assert.equal(fullBtn.getAttribute('aria-pressed'), 'true');

    app.doc.dispatchEvent(app.makeEvent('keydown', { key: 'Escape', target: app.doc.getElementById('player-video') }));
    assert.equal(playerEl.classList.contains('player--full'), false);
    assert.equal(fullBtn.getAttribute('aria-pressed'), 'false');

    // 3. Opening export exits full window and resets aria-pressed
    fullBtn.click();
    assert.equal(fullBtn.getAttribute('aria-pressed'), 'true');
    await until(() => !app.doc.getElementById('player-export').hidden, 'export button visible');
    app.doc.getElementById('player-export').click();
    assert.equal(playerEl.classList.contains('player--full'), false);
    assert.equal(fullBtn.getAttribute('aria-pressed'), 'false');
    app.doc.getElementById('export-close').click();

    // 4. Closing player while in full window resets aria-pressed to 'false'
    fullBtn.click();
    assert.equal(fullBtn.getAttribute('aria-pressed'), 'true');
    app.doc.getElementById('player-close').click();
    assert.equal(playerEl.hidden, true);
    assert.equal(playerEl.classList.contains('player--full'), false);
    assert.equal(fullBtn.getAttribute('aria-pressed'), 'false');
    await tick();
  } finally {
    app.restore();
  }
});

test('.player__line exposes aria-pressed across Shift+Click, Shift+Enter, Shift+Space, Clear, and single-line click', async () => {
  const app = await bootApp({
    tasks: [makeTask(1, { title: 'Lines demo', fileName: 'lines.mp4' })],
    tracks: [
      makeTrack('en', [
        { start: 0, end: 2000, text: 'First line' },
        { start: 2000, end: 4000, text: 'Second line' },
        { start: 4000, end: 6000, text: 'Third line' },
      ]),
    ],
  });

  try {
    await openFromHome(app, 3);
    const lines = () => [...app.doc.getElementById('player-lines').querySelectorAll('.player__line')];
    assert.deepEqual(lines().map((b) => b.getAttribute('aria-pressed')), ['false', 'false', 'false']);

    // Single click sets anchor (no range picked yet)
    lines()[0].click();
    assert.deepEqual(lines().map((b) => b.getAttribute('aria-pressed')), ['false', 'false', 'false']);

    // Shift+Click picks range 0..2
    lines()[2].dispatchEvent(app.makeEvent('click', { shiftKey: true }));
    assert.deepEqual(lines().map((b) => b.getAttribute('aria-pressed')), ['true', 'true', 'true']);

    // Clear resets all aria-pressed to 'false'
    app.doc.getElementById('player-pick-clear').click();
    assert.deepEqual(lines().map((b) => b.getAttribute('aria-pressed')), ['false', 'false', 'false']);

    // Shift+Enter picks range 0..1
    lines()[0].click();
    lines()[1].dispatchEvent(app.makeEvent('keydown', { key: 'Enter', shiftKey: true }));
    assert.deepEqual(lines().map((b) => b.getAttribute('aria-pressed')), ['true', 'true', 'false']);

    // Single-line click clears range and resets aria-pressed
    lines()[2].click();
    assert.deepEqual(lines().map((b) => b.getAttribute('aria-pressed')), ['false', 'false', 'false']);

    // Shift+Space picks range 1..2 (anchor is 2)
    lines()[1].dispatchEvent(app.makeEvent('keydown', { key: ' ', shiftKey: true }));
    assert.deepEqual(lines().map((b) => b.getAttribute('aria-pressed')), ['false', 'true', 'true']);
    await tick();
  } finally {
    app.restore();
  }
});

test('.row__title is disabled for non-completed downloads and stays enabled for completed downloads (including active subtitle generation)', async () => {
  const app = await bootApp({
    tasks: [
      makeTask(1, { state: 'queued', fileName: 'queued.mp4' }),
      makeTask(2, { state: 'downloading', fileName: 'downloading.mp4' }),
      makeTask(3, { state: 'paused', fileName: 'paused.mp4' }),
      makeTask(4, { state: 'failed', fileName: 'failed.mp4' }),
      makeTask(5, { state: 'completed', fileName: 'completed.mp4' }),
    ],
    invokeOverrides: {
      download_sections: () => [{ title: 'Today', ids: [1, 2, 3, 4, 5] }],
    },
  });

  try {
    const list = app.doc.getElementById('download-list');
    await until(() => list.querySelectorAll('.row').length === 5, 'five download rows');

    const titleBtn = (id) => list.querySelector(`[data-id="${id}"] .row__title`);
    assert.equal(titleBtn(1).disabled, true, 'queued row title should be disabled');
    assert.equal(titleBtn(2).disabled, true, 'downloading row title should be disabled');
    assert.equal(titleBtn(3).disabled, true, 'paused row title should be disabled');
    assert.equal(titleBtn(4).disabled, true, 'failed row title should be disabled');
    assert.equal(titleBtn(5).disabled, false, 'completed row title should be enabled');

    // Completed download running background subtitle generation sets row.dataset.state = 'downloading'
    // while task.state stays 'completed': .row__title must remain enabled.
    app.emit('speech', { id: 5, state: 'listening', percent: 40 });
    await until(() => list.querySelector('[data-id="5"]').dataset.state === 'downloading', 'subtitle stage active');
    assert.equal(titleBtn(5).disabled, false, 'completed row title must stay enabled during subtitle generation');

    // Transitioning a downloading row to completed enables its title button.
    app.emit('download', {
      type: 'changed',
      task: makeTask(2, { state: 'completed', fileName: 'downloading.mp4' }),
    });
    await until(() => list.querySelector('[data-id="2"]').dataset.state === 'completed', 'row 2 completed');
    assert.equal(titleBtn(2).disabled, false, 'row title should enable when download completes');
    await tick();
  } finally {
    app.restore();
  }
});

test('clip Play buttons expose per-clip aria-label for named and unnamed clips', async () => {
  const app = await bootApp({
    tasks: [makeTask(1, { title: 'Clips demo', fileName: 'clips.mp4' })],
    invokeOverrides: {
      video_player_state: () => ({
        start: 0,
        chapters: [],
        made: null,
        highlights: null,
        clips: [
          { id: 11, name: 'Best moment', start: 5000, end: 15000 },
          { id: 12, name: '', start: 20000, end: 35000 },
        ],
      }),
    },
  });

  try {
    await until(() => !app.doc.getElementById('home-hero').hidden, 'home hero');
    app.doc.getElementById('hero-clip').click();
    const clipsList = app.doc.getElementById('player-clips');
    await until(() => clipsList.children.length === 2, 'two clips rendered');

    const play1 = clipsList.querySelector('[data-clip-play="11"]');
    const play2 = clipsList.querySelector('[data-clip-play="12"]');
    assert.equal(play1.textContent, 'Play');
    assert.equal(play1.getAttribute('aria-label'), 'Play clip “Best moment”');
    assert.equal(play2.textContent, 'Play');
    assert.equal(play2.getAttribute('aria-label'), 'Play clip 0:20 to 0:35');
    await tick();
  } finally {
    app.restore();
  }
});


