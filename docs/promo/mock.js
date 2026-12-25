// A stand-in for Chaya's Rust side, so the real window renders in a plain browser with believable content.
(() => {
  const M = '/media/';
  const CDN = 'https://cdn.promo.test/';
  const now = Math.floor(Date.now() / 1000);
  const H = 3600, D = 86400;
  const listeners = {};
  const log = (window.__MOCKLOG = []);

  const T = (o) => ({
    choice: '1080p', kind: 'video', site: 'youtube', added: now - H, ended: now - H + 60, fileName: o.title + '.mp4',
    folder: 'C:\\Users\\You\\Downloads', thumbnail: null, group: null, state: 'completed', error: null, retryable: false,
    done: 100, total: 100, step: null, archive: null, own: false, ...o,
  });
  const MB = 1024 * 1024;
  const tasks = [
    T({ id: 1, title: 'Tears of Steel', choice: '1080p', site: 'youtube', thumbnail: CDN + 'tos_36.jpg', total: 412 * MB, done: 412 * MB, ended: now - 40 * 60 }),
    T({ id: 2, title: 'Sintel', choice: '1080p', site: 'youtube', thumbnail: CDN + 'sintel_09.jpg', total: 690 * MB, done: 690 * MB, ended: now - 2 * H }),
    T({ id: 3, title: 'Fjord at first light', kind: 'picture', choice: 'Original', site: 'pinterest', fileName: 'Fjord at first light.jpg', ended: now - 3 * H , done: 4404019, total: 4404019 }),
    T({ id: 4, title: 'Weekend up north', kind: 'picture', choice: 'Original', site: 'instagram', group: 'ig1', fileName: 'Weekend up north 1.jpg', ended: now - 4 * H , done: 3250585, total: 3250585 }),
    T({ id: 5, title: 'Weekend up north', kind: 'picture', choice: 'Original', site: 'instagram', group: 'ig1', fileName: 'Weekend up north 2.jpg', ended: now - 4 * H , done: 2936012, total: 2936012 }),
    T({ id: 6, title: 'Weekend up north', kind: 'picture', choice: 'Original', site: 'instagram', group: 'ig1', fileName: 'Weekend up north 3.jpg', ended: now - 4 * H , done: 3565158, total: 3565158 }),
    T({ id: 7, title: 'Desert, before the storm', choice: '720p', site: 'tiktok', thumbnail: CDN + 'sintel_19.jpg', ended: now - 5 * H , done: 39845888, total: 39845888 }),
    T({ id: 8, title: 'Tears of Steel', kind: 'audio', choice: 'Sound only', site: 'youtube', fileName: 'Tears of Steel.m4a', ended: now - 6 * H , done: 11534336, total: 11534336 }),
    T({ id: 9, title: 'The city, from above', choice: '1080p', site: 'x', thumbnail: CDN + 'tos_131.jpg', ended: now - D - 2 * H , done: 100663296, total: 100663296 }),
    T({ id: 10, title: 'Jellyfish', kind: 'picture', choice: 'Original', site: 'pinterest', fileName: 'Jellyfish.jpg', ended: now - D - 3 * H , done: 1992294, total: 1992294 }),
    T({ id: 11, title: 'Snow line', kind: 'picture', choice: 'Original', site: 'pinterest', fileName: 'Snow line.jpg', ended: now - D - 4 * H , done: 2306867, total: 2306867 }),
    T({ id: 12, title: 'The dragon’s cave', choice: '1080p', site: 'youtube', thumbnail: CDN + 'sintel_23.jpg', ended: now - D - 5 * H , done: 251658240, total: 251658240 }),
    T({ id: 13, title: '@wander.north', kind: 'archive', choice: 'All posts', site: 'instagram', fileName: 'wander.north (Instagram).zip', ended: now - D - 6 * H , done: 1300234240, total: 1300234240 }),
    T({ id: 14, title: 'Golden hour, Amsterdam', choice: '1080p', site: 'instagram', thumbnail: CDN + 'tos_118.jpg', ended: now - 2 * D , done: 92274688, total: 92274688 }),
    T({ id: 15, title: 'Strawberries', kind: 'picture', choice: 'Original', site: 'pinterest', fileName: 'Strawberries.jpg', ended: now - 2 * D , done: 2726297, total: 2726297 }),
    T({ id: 16, title: 'Lab notes', choice: '720p', site: 'x', thumbnail: CDN + 'tos_330.jpg', ended: now - 2 * D , done: 63963136, total: 63963136 }),
    T({ id: 17, title: 'Lioness', kind: 'picture', choice: 'Original', site: 'pinterest', fileName: 'Lioness.jpg', ended: now - 2 * D , done: 3460300, total: 3460300 }),
    T({ id: 18, title: 'Into the snow', choice: '1080p', site: 'youtube', thumbnail: CDN + 'sintel_05.jpg', ended: now - 3 * D , done: 325058560, total: 325058560 }),
    T({ id: 19, title: 'Sunset over the plains', kind: 'picture', choice: 'Original', site: 'pinterest', fileName: 'Sunset.jpg', ended: now - 3 * D , done: 3040870, total: 3040870 }),
    T({ id: 20, title: 'Old camera', kind: 'picture', choice: 'Original', site: 'instagram', fileName: 'Old camera.jpg', ended: now - 3 * D , done: 1782579, total: 1782579 }),
  ];
  const pictures = { 3: 'pics/p1015.jpg', 4: 'pics/p1036.jpg', 5: 'pics/p1043.jpg', 6: 'pics/p1044.jpg', 10: 'pics/p1069.jpg', 11: 'pics/p1036.jpg',
    15: 'pics/p1080.jpg', 17: 'pics/p1074.jpg', 19: 'pics/p1084.jpg', 20: 'pics/p250.jpg' };
  const posters = { 1: 'tos_36.jpg', 2: 'sintel_09.jpg', 7: 'sintel_19.jpg', 9: 'tos_131.jpg', 12: 'sintel_23.jpg', 14: 'tos_118.jpg', 16: 'tos_330.jpg', 18: 'sintel_05.jpg' };
  const videos = { 1: 'tos.mp4' };

  const cfg = (window.__PROMO__ = window.__PROMO__ || {});
  (cfg.extraTasks || []).forEach((t) => tasks.push(T(t)));
  if (cfg.hideTasks) tasks.splice(0, tasks.length, ...tasks.filter((t) => !cfg.hideTasks.includes(t.id)));
  if (cfg.onlyTasks) tasks.splice(0, tasks.length, ...tasks.filter((t) => cfg.onlyTasks.includes(t.id)));

  const byId = (id) => tasks.find((t) => t.id === id);
  const dayTitle = (secs) => {
    const d = Math.floor(secs / D), today = Math.floor(now / D);
    if (d === today) return 'Today';
    if (d === today - 1) return 'Yesterday';
    return new Date(secs * 1000).toLocaleDateString('en-GB', { day: 'numeric', month: 'short' });
  };
  function sections() {
    const out = [];
    const run = tasks.filter((t) => ['queued', 'downloading', 'paused'].includes(t.state)).sort((a, b) => b.added - a.added);
    if (run.length) out.push({ title: 'In progress', ids: run.map((t) => t.id) });
    const failed = tasks.filter((t) => t.state === 'failed');
    if (failed.length) out.push({ title: 'Needs attention', ids: failed.map((t) => t.id) });
    const saved = tasks.filter((t) => t.state === 'completed').sort((a, b) => (b.ended ?? b.added) - (a.ended ?? a.added));
    for (const t of saved) {
      const title = dayTitle(t.ended ?? t.added);
      const last = out[out.length - 1];
      if (last && last.title === title) last.ids.push(t.id);
      else out.push({ title, ids: [t.id] });
    }
    return out;
  }
  function tileDays(kept) {
    const saved = tasks.filter((t) => t.state === 'completed' && (!kept || kept.includes(t.id))).sort((a, b) => (b.ended ?? b.added) - (a.ended ?? a.added));
    const days = [];
    const groups = {};
    for (const t of saved) {
      const title = dayTitle(t.ended ?? t.added);
      let day = days[days.length - 1];
      if (!day || day.title !== title) days.push((day = { title, tiles: [] }));
      if (t.group && saved.filter((s) => s.group === t.group).length > 1) {
        if (groups[t.group]) { groups[t.group].ids.push(t.id); continue; }
        day.tiles.push((groups[t.group] = { key: 'post:' + t.group, ids: [t.id] }));
      } else day.tiles.push({ key: 'task:' + t.id, ids: [t.id] });
    }
    return days;
  }

  const lines = (cfg.lines || []);
  const tracks = () => (cfg.tracks || (cfg.spanish ? [window.__TOS__.en, window.__TOS__.es] : [window.__TOS__.en]));

  const handlers = {
    update_waiting: () => null,
    snap_layouts: () => null,
    list_downloads: () => tasks,
    download_sections: () => sections(),
    library_tiles: ({ kept }) => tileDays(kept),
    continue_watching: () => cfg.watching ?? { id: 1, at: 291, duration: 734 },
    keep_poster: () => null,
    list_tabs: () => cfg.tabs ?? { tabs: [], active: null },
    ad_blocking: () => ({ shield: cfg.shield ?? { site: '', enabled: true, blocking: false, blocked: 0, rules: 84213 }, updated: now - D }),
    speech_status: () => ({ available: true, card: true, used: 574 * MB,
      settings: { model: 'small', language: null, everyDownload: false, graphicsCard: true },
      models: [
        { id: 'base', name: 'Base', size: 148 * MB, note: 'Quick, good for clear speech', default: false, fetched: false, arrived: 0 },
        { id: 'small', name: 'Small', size: 488 * MB, note: 'Better with accents and noise', default: true, fetched: true, arrived: 0 },
        { id: 'large-v3-turbo', name: 'Large v3 Turbo', size: 1624 * MB, note: 'The best, on a graphics card', default: false, fetched: false, arrived: 0 },
      ], jobs: cfg.speechJobs ?? [] }),
    ai_status: () => ({ services: [], settings: { service: 'anthropic', address: null, model: 'claude-sonnet' }, keys: ['anthropic'], running: [] }),
    translator: () => cfg.translator ?? 'Claude',
    translations_status: () => [],
    exports_status: () => cfg.exports ?? [],
    copied_link: () => ({ on: true, quality: 'best', key: 'Ctrl+Alt+D', problem: null }),
    recognise_link: ({ text }) => {
      const t = text.trim();
      if (/youtu/.test(t)) return { kind: 'media', platform: 'youtube', id: 'x', url: t, site: 'YouTube', lookingFor: 'video' };
      if (/instagram\.com\/[a-z._]+\/?$/.test(t)) return { kind: 'account', platform: 'instagram', username: t.replace(/.*instagram\.com\/|\/$/g, ''), url: t, site: 'Instagram' };
      if (/instagram/.test(t)) return { kind: 'media', platform: 'instagram', id: 'p/x', url: t, site: 'Instagram', lookingFor: 'post' };
      if (/tiktok/.test(t)) return { kind: 'media', platform: 'tiktok', id: 'x', url: t, site: 'TikTok', lookingFor: 'video' };
      if (/pin/.test(t)) return { kind: 'media', platform: 'pinterest', id: 'x', url: t, site: 'Pinterest', lookingFor: 'pin' };
      if (/^https?:/.test(t)) return { kind: 'web', url: t };
      return { kind: 'text', text: t };
    },
    look_up: async () => {
      await new Promise((r) => setTimeout(r, cfg.lookupDelay ?? 0));
      return cfg.lookup ?? {
        kind: 'found', title: 'Tears of Steel', author: 'Blender Studio', duration: '12:14', thumbnail: CDN + 'tos_36.jpg',
        choices: [
          { label: '2160p', detail: '4K · MP4 · 1.9 GB', audioOnly: false },
          { label: '1080p', detail: 'MP4 · 412 MB', audioOnly: false },
          { label: '720p', detail: 'MP4 · 188 MB', audioOnly: false },
          { label: 'Sound only', detail: 'M4A · 11 MB', audioOnly: true },
        ], post: null, moreLater: false,
      };
    },
    download: (a) => (cfg.onDownload ? cfg.onDownload(a, window.MOCK) : []),
    account_signed_in: () => true,
    save_account: () => [],
    video_subtitles: () => tracks(),
    playback_start: () => cfg.playbackStart ?? 0,
    made_subtitles: () => cfg.made ?? { language: 'en', model: 'Small', on: 'card' },
    video_highlights: () => cfg.highlights === undefined ? window.__TOS__.highlights : cfg.highlights,
    video_clips: () => cfg.clips === undefined ? window.__TOS__.clips : cfg.clips,
    video_chapters: () => cfg.chapters === undefined ? window.__TOS__.chapters : cfg.chapters,
    video_translations: () => cfg.versions ?? (cfg.spanish ? [{ to: 'es', model: 'Claude', made: now - 600, whole: true, inFile: true, lines: 76 }] : []),
    sound_peaks: () => window.__TOS__.peaks,
    subtitle_undos: () => 0,
    playback_stopped: () => null,
    find_downloads: ({ query, among }) => {
      const words = query.toLowerCase().split(/\s+/).filter(Boolean);
      const named = tasks.filter((t) => (!among || among.includes(t.id)) && words.every((w) => `${t.title} ${t.fileName}`.toLowerCase().includes(w)));
      return { ids: named.map((t) => t.id), closest: false };
    },
    search_lines: () => cfg.search ?? { hits: [], total: 0 },
    page_media: () => cfg.pageMedia ?? { url: 'https://northwind.film/watch/arrival', items: [], ads: { site: 'northwind.film', enabled: true, blocking: true, blocked: 0, rules: 84213 } },
    open_page: ({ text }) => {
      const url = cfg.pageUrl ?? (/^https?:/.test(text) ? text : 'https://' + text);
      const emit = window.MOCK.emit;
      setTimeout(() => {
        emit('tabs', { tabs: [{ id: 1, title: 'lumen.video', url, loading: true }], active: 1 });
        emit('page', { tab: 1, type: 'loading', url });
        const host = document.getElementById('page');
        let f = document.getElementById('fakepage');
        if (!f) { f = document.createElement('iframe'); f.id = 'fakepage'; f.src = cfg.site ?? '/site/lumen.html'; Object.assign(f.style, { position: 'absolute', inset: '0', width: '100%', height: '100%', border: '0', borderRadius: 'inherit', background: '#fff', zIndex: 1 }); host.style.position = host.style.position || 'relative'; host.append(f); }
      }, 120);
      setTimeout(() => {
        emit('tabs', { tabs: [{ id: 1, title: cfg.pageTitle ?? 'Sintel — Lumen', url, loading: false }], active: 1 });
        emit('page', { tab: 1, type: 'loaded', url });
      }, 700);
      return url;
    },
    show_page: ({ visible }) => { const f = document.getElementById('fakepage'); if (f) f.style.visibility = visible ? 'visible' : 'hidden'; return null; },
    save_found: () => cfg.onSaveFound ? cfg.onSaveFound(window.MOCK) : [],
    look_up_found: () => handlers.look_up(),
    download_found: (a) => (cfg.onDownload ? cfg.onDownload(a, window.MOCK) : []),
    make_subtitles: () => { cfg.onMake?.(window.MOCK); return null; },
    translate_video: () => { cfg.onTranslate?.(window.MOCK); return null; },
    pause_download: ({ id }) => { cfg.onPause?.(id, window.MOCK); return null; },
    resume_download: ({ id }) => { cfg.onResume?.(id, window.MOCK); return null; },
    add_clips: ({ clips }) => { const have = cfg.clips ?? []; let n = Math.max(0, ...have.map((c) => c.id)); const made = clips.map((c) => ({ id: ++n, name: c.name, start: c.start, end: c.end })); cfg.clips = [...have, ...made]; return { clips: cfg.clips, ids: made.map((c) => c.id) }; },
    change_clip: ({ clip }) => { cfg.clips = (cfg.clips ?? []).map((c) => (c.id === clip.id ? { ...c, ...clip } : c)); return cfg.clips; },
    export_clips: (a) => { cfg.onExport?.(a, window.MOCK); return null; },
    place_page: () => null,
    page_picture: () => null,
    go_home: () => null,
    find_highlights: () => cfg.highlights,
  };

  window.__TAURI__ = {
    core: {
      invoke: async (cmd, args = {}) => {
        log.push([cmd, args]);
        const h = handlers[cmd];
        if (!h) { console.log('MOCK unknown', cmd, JSON.stringify(args).slice(0, 120)); return null; }
        return JSON.parse(JSON.stringify((await h(args)) ?? null));
      },
      convertFileSrc: (path, scheme) => {
        const p = String(path);
        if (p.startsWith('poster-')) { const id = +p.slice(7); return posters[id] ? M + posters[id] : M + 'missing.jpg'; }
        const id = +p;
        if (videos[id]) return M + videos[id];
        if (pictures[id]) return M + pictures[id];
        return M + 'missing';
      },
    },
    event: {
      listen: async (name, fn) => { (listeners[name] ||= []).push(fn); return () => {}; },
    },
    app: { getVersion: async () => '1.0.0' },
    window: { getCurrentWindow: () => new Proxy({}, { get: () => async () => null }) },
    webview: { getCurrentWebview: () => ({ onDragDropEvent: async () => () => {} }) },
  };
  window.MOCK = {
    tasks, handlers, cfg, byId,
    emit: (name, payload) => (listeners[name] || []).forEach((fn) => fn({ payload })),
    set(id, patch) { const t = byId(id); Object.assign(t, patch); this.emit('download', { type: 'changed', task: JSON.parse(JSON.stringify(t)) }); },
    progress(id, done, total, bytesPerSecond = 0) { const t = byId(id); t.done = done; t.total = total; this.emit('download', { type: 'progress', id, done, total, bytesPerSecond }); },
  };
})();
