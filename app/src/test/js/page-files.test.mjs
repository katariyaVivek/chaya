// The script that tells Android's app about the files a page saves:
//   app/src/main/assets/detection/chaya_page_files.js
// node --test app/src/test/js/page-files.test.mjs
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import vm from 'node:vm';

const source = readFileSync(new URL('../../main/assets/detection/chaya_page_files.js', import.meta.url), 'utf8');

/** A document as the script sees it, with the app at the other end of `ChayaFiles`. */
function page() {
  const said = [];
  const listeners = [];
  const started = [];
  class EventTarget { dispatchEvent(event) { started.push([this.href, event.type]); return true; } }
  class HTMLElement extends EventTarget { click() { started.push([this.href, 'click']); } }
  class HTMLAnchorElement extends HTMLElement {
    constructor(href, download) { super(); this.href = href; this.download = download; this.isConnected = false; }
    getAttribute(name) { return name === 'download' ? this.download ?? null : null; }
  }
  class FileReader {
    readAsDataURL(blob) {
      blob.arrayBuffer().then((bytes) => {
        this.result = `data:${blob.type};base64,${Buffer.from(bytes).toString('base64')}`;
        this.onload();
      });
    }
  }
  let made = 0;
  const URL = { createObjectURL: () => `blob:https://site.example/${++made}`, revokeObjectURL: () => undefined };
  const window = {
    ChayaFiles: { postMessage: (text) => said.push(JSON.parse(text)) },
    FileReader,
    setTimeout: () => 0,
    clearTimeout: () => undefined,
    addEventListener: (type, listener) => type === 'click' && listeners.push(listener),
  };
  const app = window.ChayaFiles;
  vm.runInNewContext(source, { window, URL, Blob, EventTarget, HTMLElement, HTMLAnchorElement, Map });
  return {
    said, started, URL, HTMLAnchorElement, HTMLElement, EventTarget, app,
    /** The person taps [link], or something inside it. */
    tap(link, inside = []) {
      link.isConnected = true;
      listeners.forEach((listener) => listener({ composedPath: () => [...inside, link] }));
    },
    async ask(message) {
      const before = said.length;
      app.onmessage({ data: JSON.stringify(message) });
      for (let i = 0; i < 50 && said.length === before; i++) await new Promise((r) => setTimeout(r, 1));
      return said.slice(before);
    },
  };
}

test('a file the page made is held, though the page takes its address back at once', async () => {
  const p = page();
  const address = p.URL.createObjectURL(new Blob(['the whole video'], { type: 'video/mp4' }));
  new p.HTMLAnchorElement(address, 'Clip.mp4').click(); // Never put in the page
  p.URL.revokeObjectURL(address);

  assert.deepEqual(p.said, [{ t: 'offer', id: 1, url: address, name: 'Clip.mp4', size: 15 }]);
  assert.deepEqual(p.started, [[address, 'click']], 'the click itself goes on');
  const [piece] = await p.ask({ id: 1, ask: 7, at: 4, length: 5 });
  assert.deepEqual({ ...piece, data: Buffer.from(piece.data, 'base64').toString() }, { t: 'piece', ask: 7, data: 'whole' });

  await p.ask({ id: 1, done: true });
  assert.deepEqual(await p.ask({ id: 1, ask: 8, at: 0, length: 5 }), [{ t: 'gone', ask: 8 }]);
});

test('the name on a tapped link is told, whatever was inside it', () => {
  const p = page();
  p.tap(new p.HTMLAnchorElement('https://cdn.example/f/9913', 'Talk.mp4'), [new p.HTMLElement()]);
  assert.deepEqual(p.said, [{ t: 'offer', id: 1, url: 'https://cdn.example/f/9913', name: 'Talk.mp4', size: -1 }]);
});

test('an event sent to a link that is not in the page counts as its click', () => {
  const p = page();
  const link = new p.HTMLAnchorElement(p.URL.createObjectURL(new Blob(['x'])), 'x.txt');
  link.dispatchEvent({ type: 'mouseover' });
  link.dispatchEvent({ type: 'click' });
  assert.equal(p.said.length, 1);
});

test('ordinary links and clicks tell the app nothing', () => {
  const p = page();
  p.tap(new p.HTMLAnchorElement('https://site.example/next'));
  p.tap(new p.HTMLElement());
  assert.deepEqual(p.said, []);
});

test('a data: address is not repeated whole', () => {
  const p = page();
  const address = `data:text/plain,${'a'.repeat(5000)}`;
  p.tap(new p.HTMLAnchorElement(address, 'notes.txt'));
  assert.equal(p.said[0].url, `${address.slice(0, 1000)}#${address.length}`);
});

/** The script run in a frame whose window.top is `top`: what it said, and whether it took over URL. */
function inFrame(top) {
  const said = [];
  const listeners = [];
  class EventTarget { dispatchEvent() { return true; } }
  class HTMLElement extends EventTarget { click() {} }
  class HTMLAnchorElement extends HTMLElement {
    constructor(href, download) { super(); this.href = href; this.download = download; this.isConnected = false; }
    getAttribute(name) { return name === 'download' ? this.download ?? null : null; }
  }
  const createObjectURL = () => 'blob:https://frame.example/1';
  const URL = { createObjectURL, revokeObjectURL: () => undefined };
  const window = {
    top,
    ChayaFiles: { postMessage: (text) => said.push(JSON.parse(text)) },
    FileReader: class {},
    setTimeout: () => 0,
    clearTimeout: () => undefined,
    addEventListener: (type, listener) => type === 'click' && listeners.push(listener),
  };
  vm.runInNewContext(source, { window, URL, Blob, EventTarget, HTMLElement, HTMLAnchorElement, Map });
  new HTMLAnchorElement('https://cdn.example/f', 'Clip.mp4').click();
  return { said, hooked: URL.createObjectURL !== createObjectURL, listeners: listeners.length };
}

test('a frame from another site does not hook URLs or post offers to ChayaFiles', () => {
  const other = { get document() { throw new Error('SecurityError'); } };
  assert.deepEqual(inFrame(other), { said: [], hooked: false, listeners: 0 });
});

test("a frame of the page's own site offers its files", () => {
  const { said, hooked } = inFrame({ document: {} });
  assert.equal(hooked, true);
  assert.deepEqual(said.map((s) => s.name), ['Clip.mp4']);
});
