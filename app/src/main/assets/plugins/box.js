// The page of the box that search plugins run in (plugins/PluginBox.kt), told what to run by Chaya and by nobody else.
// It starts a worker for each plugin and passes on what the worker says. A worker can be ended whatever it is doing.
'use strict';

const running = new Map();

// More than the app takes of one plugin (`MOST_ROWS`, `LONGEST_ROW`)
const MOST_TOLD = 600;
const LONGEST = 32000;

const chaya = (run, said) => window.chayaPlugins.postMessage(JSON.stringify({ run, said }));

/** Runs a plugin. [plugin] has its `name`, `source` and the `query`. */
function start(run, plugin) {
  const worker = new Worker('worker.js', { type: 'module' });
  running.set(run, worker);
  let told = 0;
  worker.onmessage = ({ data }) => {
    if (typeof data !== 'string') return;
    // One that floods is ended: the app itself has to hear each of these
    if (++told <= MOST_TOLD && data.length <= LONGEST) return chaya(run, data);
    worker.onmessage = null;
    stop(run);
    chaya(run, JSON.stringify({ over: 'It said too much' }));
  };
  // A phone whose WebView is too old for it, say
  worker.onerror = (error) => chaya(run, JSON.stringify({ over: `The plugin box: ${error.message}` }));
  worker.postMessage({ run, ...plugin });
}

function stop(run) {
  running.get(run)?.terminate();
  running.delete(run);
}
