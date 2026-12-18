// Renders the stage frame by frame: node render.cjs --from 0 --to 8 --out out.mp4 [--every 1] [--stills dir]
const { chromium } = require('playwright');
const { spawn } = require('child_process');
const path = require('path');
const fs = require('fs');

const arg = (k, d) => { const i = process.argv.indexOf('--' + k); return i > 0 ? process.argv[i + 1] : d; };
const FPS = 30;
const from = +arg('from', 0), to = arg('to'), out = arg('out', 'out.mp4');
const stills = arg('stills'); const every = +arg('every', 1);
const shots = (arg('shots') || '').split(',').filter(Boolean).map((x) => { const [t, name] = x.split(':'); return { f: Math.round(+t * FPS), name }; });
const preroll = +arg('preroll', 0); // start stepping this many seconds before `from` (default: from the very start)

(async () => {
  const browser = await chromium.launch({ args: ['--autoplay-policy=no-user-gesture-required', '--force-color-profile=srgb', '--disable-gpu-vsync'] });
  const ctx = await browser.newContext({ viewport: { width: 1920, height: 1080 }, deviceScaleFactor: 1, colorScheme: 'dark' });
  await ctx.route('https://cdn.promo.test/**', (route) => {
    const f = path.join(__dirname, 'media', route.request().url().replace('https://cdn.promo.test/', ''));
    route.fulfill({ path: f, contentType: 'image/jpeg' });
  });
  await ctx.clock.install({ time: new Date('2026-11-28T15:20:00') });
  const page = await ctx.newPage();
  page.on('console', (m) => { const t = m.text(); if (!/Failed to load resource|MOCK unknown (snap|keep)/.test(t)) console.log('  console:', t.slice(0, 240)); });
  page.on('pageerror', (e) => console.log('  pageerror:', e.message));
  await page.goto('http://localhost:8765/stage/stage.html' + (arg('only') ? '?only=' + arg('only') + (process.argv.includes('--flat') ? '&flat=1' : '') : ''));
  // Let the iframes load and the app settle, on the fake clock.
  for (let i = 0; i < 200; i++) {
    const ok = await page.evaluate(() => window.stage && Promise.race([window.stage.ready.then(() => true), new Promise((r) => setTimeout(() => r(false), 0))]));
    if (ok) break;
    await page.clock.runFor(50);
    await page.waitForTimeout(30);
  }
  await page.clock.runFor(3000);
  await page.waitForTimeout(300);
  const duration = await page.evaluate(() => window.stage.duration);
  const end = to != null ? +to : duration;
  const start = preroll ? Math.max(0, from - preroll) : 0;
  console.log(`duration ${duration.toFixed(2)}s, rendering ${from}–${end}`);

  let ff;
  if (!stills) {
    ff = spawn('ffmpeg', ['-v', 'error', '-y', '-f', 'image2pipe', '-framerate', String(FPS / every), '-i', '-', '-c:v', 'libx264', '-preset', 'medium', '-crf', '14', '-pix_fmt', 'yuv420p', '-r', String(FPS), out], { stdio: ['pipe', 'inherit', 'inherit'] });
  } else fs.mkdirSync(stills, { recursive: true });
  const t0 = Date.now();
  const events = [];
  let clockMs = 0;
  const first = Math.round(start * FPS), last = Math.round(end * FPS);
  for (let f = first; f < last; f++) {
    const t = f / FPS;
    const target = Math.round(t * 1000);
    if (target > clockMs) { await page.clock.runFor(target - clockMs); clockMs = target; }
    const cmds = await page.evaluate((t) => window.stage.frame(t), t);
    for (const c of cmds) {
      if (!c.move) events.push({ t, ...c });
      if (c.move) await page.mouse.move(c.move[0], c.move[1]);
      if (c.click) { await page.mouse.down(); await page.mouse.up(); }
      if (c.down) await page.mouse.down();
      if (c.up) await page.mouse.up();
      if (c.insert) await page.keyboard.insertText(c.insert);
      if (c.type) await page.keyboard.type(c.type);
      if (c.press) await page.keyboard.press(c.press);
      if (c.wheel) await page.mouse.wheel(0, c.wheel);
    }
    for (let i = 0; i < 60 && (await page.evaluate(() => window.stage.pending())); i++) await page.waitForTimeout(40);
    for (const sh of shots) if (sh.f === f) {
      fs.mkdirSync(path.join(__dirname, 'plates'), { recursive: true });
      await page.screenshot({ path: path.join(__dirname, 'plates', sh.name + '.png'), clip: { x: 96, y: 0, width: 1728, height: 1080 } });
      console.log('  plate', sh.name);
    }
    if (shots.length && f > Math.max(...shots.map((x) => x.f))) break;
    if (shots.length) continue;
    if (f >= Math.round(from * FPS) && (f - Math.round(from * FPS)) % every === 0) {
      const buf = await page.screenshot({ type: 'png', animations: 'allow', caret: 'initial' });
      if (stills) fs.writeFileSync(path.join(stills, `f${String(f).padStart(5, '0')}.png`), buf);
      else await new Promise((r) => (ff.stdin.write(buf) ? r() : ff.stdin.once('drain', r)));
      if (f % 30 === 0) process.stdout.write(`  t=${t.toFixed(1)}s ${((Date.now() - t0) / 1000).toFixed(0)}s elapsed\n`);
    }
  }
  if (ff) { ff.stdin.end(); await new Promise((r) => ff.on('close', r)); }
  fs.writeFileSync(path.join(__dirname, arg('events', 'events.json')), JSON.stringify({ scenes: await page.evaluate(() => window.stage.scenes).catch(() => []), events }, null, 1));
  await browser.close();
  console.log('done', out, ((Date.now() - t0) / 1000).toFixed(0) + 's');
})();
