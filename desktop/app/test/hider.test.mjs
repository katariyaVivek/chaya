// hider.js: Chaya for Windows' cosmetic ad hider, injected at document start and driven by the app via window[KEY].
// Built as ads.rs builds it and run in an isolated Node vm context against a mock DOM.
// node --test test/*.test.mjs
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import vm from 'node:vm';

const KEY = '__chaya_hide_test_key__';
const hiderSrc = readFileSync(new URL('../src-tauri/src/hider.js', import.meta.url), 'utf8');
// Function replacer avoids special `$` replacement patterns, matching bridge.test.mjs and ads.rs's hider().
const script = hiderSrc.replace('__CHAYA_HIDE_KEY__', () => KEY);

class FakeNode {
  constructor(nodeType, { id, classes } = {}) {
    this.nodeType = nodeType;
    if (id !== undefined) this.id = id;
    if (classes !== undefined) this.classList = [...classes];
  }
}

class FakeElement extends FakeNode {
  constructor(tag = 'div', { id, classes = [], children = [] } = {}) {
    super(1);
    this.tagName = tag.toUpperCase();
    this.id = id === undefined ? '' : id;
    this._hasIdAttr = id !== undefined;
    this.classList = [...classes];
    this.children = [];
    this.textContent = '';
    for (const child of children) this.appendChild(child);
  }

  appendChild(child) {
    this.children.push(child);
    return child;
  }

  querySelectorAll(selector) {
    assert.equal(selector, '[id],[class]');
    const out = [];
    const visit = (node) => {
      for (const child of node.children) {
        if (child.nodeType === 1) {
          if (child._hasIdAttr || child.classList.length > 0) out.push(child);
          visit(child);
        }
      }
    };
    visit(this);
    return out;
  }
}

/**
 * Loads hider.js into a fresh vm context with a mock document, location, and MutationObserver.
 */
function load({
  href = 'https://www.example.com/article?id=42',
  documentElement = new FakeElement('html'),
  head = new FakeElement('head'),
  withMutationObserver = true,
  beforeRun,
} = {}) {
  const observers = [];
  const createdElements = [];

  class FakeMutationObserver {
    constructor(callback) {
      this.callback = callback;
      this.observations = [];
      observers.push(this);
    }
    observe(target, options) {
      this.observations.push({ target, options });
    }
    emit(mutations) {
      this.callback(mutations, this);
    }
  }

  const document = {
    documentElement,
    head,
    createElement(tag) {
      const el = new FakeElement(tag);
      createdElements.push(el);
      return el;
    },
  };

  const sandbox = {
    document,
    location: { href },
  };
  if (withMutationObserver) {
    sandbox.MutationObserver = FakeMutationObserver;
  }

  const context = vm.createContext(sandbox);
  context.window = context;

  if (beforeRun) beforeRun(context);
  vm.runInContext(script, context);

  return {
    context,
    document,
    observers,
    createdElements,
    ask(action, doc, css) {
      return context[KEY](action, doc, css);
    },
    names() {
      return JSON.parse(context[KEY]('names'));
    },
    run(code) {
      return vm.runInContext(code, context);
    },
    emitAdded(addedNodes) {
      assert.ok(observers.length > 0, 'MutationObserver should be registered before emitting mutations');
      observers[observers.length - 1].emit([{ addedNodes }]);
    },
  };
}

test('stays idle until names is first asked, then scans documentElement and descendants once', () => {
  const root = new FakeElement('html', {
    id: 'page-root',
    classes: ['theme-dark'],
    children: [
      new FakeElement('div', { id: 'hero-ad', classes: ['promo', 'sticky'] }),
      new FakeElement('form', { id: { nodeName: 'INPUT' }, classes: ['keep-class'] }),
      new FakeElement('span', { id: '', classes: [] }),
    ],
  });

  const page = load({ href: 'https://news.example/story', documentElement: root });

  assert.equal(page.observers.length, 0, 'does not observe DOM before the app asks');

  const first = page.names();
  assert.equal(typeof first.doc, 'string');
  assert.ok(first.doc.length > 0, 'doc nonce is non-empty');
  assert.equal(first.url, 'https://news.example/story');
  assert.deepEqual(first.names, ['#page-root', '.theme-dark', '#hero-ad', '.promo', '.sticky', '.keep-class']);

  assert.equal(page.observers.length, 1);
  assert.equal(page.observers[0].observations.length, 1);
  assert.equal(page.observers[0].observations[0].target, root);
  assert.deepEqual({ ...page.observers[0].observations[0].options }, { childList: true, subtree: true });

  const second = page.names();
  assert.equal(second.doc, first.doc);
  assert.deepEqual(second.names, []);
  assert.equal(page.observers.length, 1, 'does not attach a second observer on subsequent asks');
});

test('batches pending names at MAX_ASK = 4000 across calls', () => {
  const classes = Array.from({ length: 4500 }, (_, i) => `c${i}`);
  const root = new FakeElement('html', {
    children: [new FakeElement('div', { classes })],
  });

  const page = load({ documentElement: root });

  const batch1 = page.names();
  const batch2 = page.names();
  const batch3 = page.names();

  assert.equal(batch1.names.length, 4000);
  assert.equal(batch2.names.length, 500);
  assert.deepEqual(batch3.names, []);
  assert.equal(batch2.doc, batch1.doc);

  const expected = classes.map((c) => `.${c}`);
  assert.deepEqual([...batch1.names, ...batch2.names], expected);
});

test('reports dynamically added elements via MutationObserver and ignores non-element nodes', () => {
  const page = load();
  assert.deepEqual(page.names().names, []);

  const dynamicTree = new FakeElement('section', {
    id: 'late-banner',
    classes: ['ad-wrap'],
    children: [
      new FakeElement('aside', { id: 'nested-slot', classes: ['sponsored'] }),
    ],
  });
  const textNode = new FakeNode(3, { id: 'text-id', classes: ['text-class'] });
  const commentNode = new FakeNode(8, { id: 'comment-id', classes: ['comment-class'] });

  page.emitAdded([textNode, dynamicTree, commentNode]);

  const reply = page.names();
  assert.deepEqual(reply.names, ['#late-banner', '.ad-wrap', '#nested-slot', '.sponsored']);
  assert.deepEqual(page.names().names, []);
});

test('deduplicates names and enforces the MAX_SEEN = 50000 cap', () => {
  const root = new FakeElement('html', {
    children: [
      new FakeElement('div', { id: 'dup', classes: ['repeat', 'repeat'] }),
      new FakeElement('div', { id: 'dup', classes: ['repeat', 'unique'] }),
    ],
  });
  const dedupPage = load({ documentElement: root });
  assert.deepEqual(dedupPage.names().names, ['#dup', '.repeat', '.unique']);

  dedupPage.emitAdded([new FakeElement('div', { id: 'dup', classes: ['repeat', 'fresh'] })]);
  assert.deepEqual(dedupPage.names().names, ['.fresh']);

  // Verify the 50,000 cap across initial scan + subsequent mutations.
  const classes = Array.from({ length: 50005 }, (_, i) => `k${i}`);
  const cappedRoot = new FakeElement('html', {
    children: [new FakeElement('div', { classes })],
  });
  const cappedPage = load({ documentElement: cappedRoot });

  const collected = [];
  for (let i = 0; i < 20; i++) {
    const { names } = cappedPage.names();
    if (names.length === 0) break;
    collected.push(...names);
  }
  assert.equal(collected.length, 50000);
  assert.equal(collected[0], '.k0');
  assert.equal(collected[49999], '.k49999');

  cappedPage.emitAdded([new FakeElement('div', { id: 'after-cap', classes: ['after-cap-class'] })]);
  assert.deepEqual(cappedPage.names().names, []);
});

test('handles prototype property names and ignores Object.prototype pollution via Object.create(null)', () => {
  const root = new FakeElement('html', {
    children: [
      new FakeElement('div', {
        id: 'toString',
        classes: ['__proto__', 'constructor', 'hasOwnProperty', 'valueOf', 'ad-slot'],
      }),
      new FakeElement('div', { id: '__proto__', classes: ['toString'] }),
    ],
  });

  const page = load({
    documentElement: root,
    beforeRun(context) {
      vm.runInContext(`
        Object.prototype['.ad-slot'] = 1;
        Object.prototype['#toString'] = 1;
        Object.prototype['.__proto__'] = 1;
      `, context);
    },
  });

  assert.deepEqual(page.names().names, [
    '#toString',
    '.__proto__',
    '.constructor',
    '.hasOwnProperty',
    '.valueOf',
    '.ad-slot',
    '#__proto__',
    '.toString',
  ]);
  assert.deepEqual(page.names().names, []);
});

test('hide appends a style tag to document.head for a matching doc nonce and rejects invalid calls', () => {
  const page = load();
  const { doc } = page.names();

  assert.equal(page.ask('hide', 'wrong-nonce', '.ad { display: none; }'), '');
  assert.equal(page.ask('hide', undefined, '.ad { display: none; }'), '');
  assert.equal(page.ask('hide', doc, null), '');
  assert.equal(page.ask('hide', doc, 123), '');
  assert.equal(page.ask('hide', doc, { css: '.ad {}' }), '');
  assert.equal(page.ask('unknown', doc, '.ad { display: none; }'), '');
  assert.equal(page.createdElements.length, 0);
  assert.equal(page.document.head.children.length, 0);

  const css = '.ad-banner, #promo { display: none !important; }';
  assert.equal(page.ask('hide', doc, css), '');
  assert.equal(page.document.head.children.length, 1);
  const style = page.document.head.children[0];
  assert.equal(style.tagName, 'STYLE');
  assert.equal(style.textContent, css);
  assert.equal(page.document.documentElement.children.length, 0);
});

test('hide falls back to document.documentElement when document.head is null', () => {
  const page = load({ head: null });
  const { doc } = page.names();

  const css = '#popup { display: none !important; }';
  assert.equal(page.ask('hide', doc, css), '');
  assert.equal(page.document.documentElement.children.length, 1);
  const style = page.document.documentElement.children[0];
  assert.equal(style.tagName, 'STYLE');
  assert.equal(style.textContent, css);
});

test('handles names and hide safely before document.documentElement exists, then starts watching once attached', () => {
  const page = load({ documentElement: null, head: null });

  const early = page.names();
  assert.equal(typeof early.doc, 'string');
  assert.ok(early.doc.length > 0);
  assert.deepEqual(early.names, []);
  assert.equal(page.observers.length, 0);

  assert.equal(page.ask('hide', early.doc, '.ad { display: none; }'), '');
  assert.equal(page.createdElements.length, 0);

  const root = new FakeElement('html', {
    id: 'late-root',
    children: [new FakeElement('div', { classes: ['late-ad'] })],
  });
  page.document.documentElement = root;

  const afterAttach = page.names();
  assert.equal(afterAttach.doc, early.doc);
  assert.deepEqual(afterAttach.names, ['#late-root', '.late-ad']);
  assert.equal(page.observers.length, 1);
});

test('is idempotent on double injection, locks window[KEY], and resists page JSON.stringify tampering', () => {
  const root = new FakeElement('html', {
    children: [new FakeElement('div', { id: 'sponsor', classes: ['banner'] })],
  });
  const page = load({ documentElement: root });

  const originalFn = page.context[KEY];
  const { doc } = page.names();

  // Re-injecting the script into the same window must not throw or replace window[KEY] / DOC.
  assert.doesNotThrow(() => page.run(script));
  assert.equal(page.context[KEY], originalFn);
  assert.equal(page.names().doc, doc);

  // window[KEY] descriptor must be non-enumerable, non-writable, and non-configurable.
  const desc = Object.getOwnPropertyDescriptor(page.context, KEY);
  assert.equal(desc.enumerable, false);
  assert.equal(desc.writable, false);
  assert.equal(desc.configurable, false);
  assert.equal(Object.keys(page.context).includes(KEY), false);

  page.run(`
    try { window[${JSON.stringify(KEY)}] = () => 'tampered'; } catch (_) {}
    try { delete window[${JSON.stringify(KEY)}]; } catch (_) {}
  `);
  assert.equal(page.context[KEY], originalFn);
  assert.throws(() => page.run(`
    Object.defineProperty(window, ${JSON.stringify(KEY)}, { value: () => 'redefined' });
  `), { name: 'TypeError' });

  // Overwriting JSON.stringify after injection must not hijack or break names().
  page.context.hijackCalls = 0;
  page.run(`
    JSON.stringify = function () {
      hijackCalls++;
      return '{"hijacked":true}';
    };
  `);
  page.emitAdded([new FakeElement('div', { id: 'after-tamper' })]);
  const reply = page.names();
  assert.equal(page.context.hijackCalls, 0);
  assert.equal(reply.doc, doc);
  assert.deepEqual(reply.names, ['#after-tamper']);
});
