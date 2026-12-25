// One search by one plugin: Python itself, compiled to WebAssembly (Pyodide), in a worker of its own. What is in here has
// no files but its own in memory, no cookies and no way out but one: asking Chaya for a page, at `ask/`, which Chaya
// fetches or refuses (`plugins.py`). The plugin may take this worker over whole, and that is still all it has.
import { loadPyodide } from './pyodide/pyodide.mjs';

// A plugin that takes ever more memory is refused it here; without this it takes the browser's pages down with it.
const MOST_PAGES = 256 * 16; // of 64 KB: 256 MB
const grow = WebAssembly.Memory.prototype.grow;
WebAssembly.Memory.prototype.grow = function (by) {
  if (this.buffer.byteLength / 65536 + Number(by) > MOST_PAGES) throw new RangeError('Too much memory');
  return grow.call(this, by);
};

/** Asks Chaya for a page and waits for it, as a plugin expects. Said in the address: only that reaches the phone's app. */
function ask(run, request) {
  const call = new XMLHttpRequest();
  call.open('GET', `ask/${run}?${encodeURIComponent(request)}`, false);
  call.responseType = 'arraybuffer';
  call.send();
  // How long what is said of the page is, that, then the page (`plugins.Pages.answer`)
  const said = new Uint8Array(call.response);
  const start = 4 + new DataView(call.response).getUint32(0);
  return { about: new TextDecoder().decode(said.subarray(4, start)) || '{}', body: said.slice(start) };
}

self.onmessage = async ({ data: { run, name, source, query } }) => {
  const tell = (said) => self.postMessage(said);
  try {
    const [python, runner] = await Promise.all([
      loadPyodide({
        // No packages are loaded, so none are looked for
        lockFileContents: { info: { abi_version: '2026_0', arch: 'wasm32', platform: 'emscripten_5_0_3', python: '3.14.2' }, packages: {} },
        jsglobals: {},
        stdout: () => {},
        stderr: () => {},
      }),
      fetch('runner.py').then((answer) => answer.text()),
    ]);
    tell(JSON.stringify({ started: true }));
    python.registerJsModule('_chaya', { ask: (request) => ask(run, request), tell });
    python.globals.set('plugin', python.toPy({ name, source, query }));
    python.runPython(runner);
  } catch (error) {
    tell(JSON.stringify({ over: String(error.message || error).slice(-300) }));
  }
};
