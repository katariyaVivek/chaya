// Renders every scene as its own segment, a few at a time, then joins them and writes events.json for the score.
// node all.cjs [--jobs 3] [--scenes a,b,c]
const { spawn } = require('child_process');
const fs = require('fs');
const path = require('path');
const arg = (k, d) => { const i = process.argv.indexOf('--' + k); return i > 0 ? process.argv[i + 1] : d; };
const ORDER = ['intro', 'paste', 'sites', 'account', 'browse', 'downloads', 'grid', 'player', 'search', 'copied', 'wall', 'titles', 'outro'];
const want = arg('scenes') ? arg('scenes').split(',') : ORDER;
const jobs = +arg('jobs', 3);
const dir = path.join(__dirname, 'segments');
fs.mkdirSync(dir, { recursive: true });

function render(name) {
  return new Promise((resolve) => {
    const t0 = Date.now();
    const p = spawn('node', ['render.cjs', '--only', name, '--out', path.join(dir, name + '.mp4'), '--events', path.join('segments', name + '.json')], { cwd: __dirname });
    const log = fs.createWriteStream(path.join(dir, name + '.log'));
    p.stdout.pipe(log); p.stderr.pipe(log);
    p.on('close', (code) => { console.log(`${name}: ${code === 0 ? 'ok' : 'FAILED ' + code} in ${((Date.now() - t0) / 60000).toFixed(1)} min`); resolve(code); });
  });
}

(async () => {
  const queue = [...want].sort((a, b) => (b === 'player') - (a === 'player'));
  const running = new Set();
  while (queue.length || running.size) {
    while (queue.length && running.size < jobs) {
      const name = queue.shift();
      const p = render(name).then(() => running.delete(p));
      running.add(p);
    }
    await Promise.race(running);
  }
  // The timeline: each scene's start, and its events at their place in the whole
  let t = 0;
  const scenes = [], events = [];
  for (const name of ORDER) {
    const f = path.join(dir, name + '.json');
    if (!fs.existsSync(f)) { console.log('missing', name); continue; }
    const seg = JSON.parse(fs.readFileSync(f, 'utf8'));
    const dur = seg.scenes[0].dur;
    scenes.push({ name, start: t, dur });
    for (const e of seg.events) events.push({ ...e, t: e.t + t });
    t += dur;
  }
  fs.writeFileSync(path.join(__dirname, 'events.json'), JSON.stringify({ scenes, events }, null, 1));
  fs.writeFileSync(path.join(dir, 'list.txt'), ORDER.map((n) => `file '${n}.mp4'`).join('\n') + '\n');
  console.log('timeline', t.toFixed(2), 's');
})();
