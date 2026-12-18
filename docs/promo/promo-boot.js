// Runs in each app iframe before the mock: picks this scene's config from the stage.
(() => {
  const scene = new URLSearchParams(location.search).get('scene');
  let cfg = {};
  try { cfg = (parent.__SCENES__ && parent.__SCENES__[scene]) || {}; } catch {}
  if (window.__PROMO__) cfg = { ...window.__PROMO__, ...cfg };
  window.__PROMO__ = cfg;
  const store = { 'chaya.appearance': JSON.stringify({ theme: 'night', motion: 'system' }), 'chaya.player.second': 'es', 'chaya.style.es': JSON.stringify({ color: 'yellow' }), ...(cfg.storage || {}) };
  for (const [k, v] of Object.entries(store)) try { localStorage.setItem(k, v); } catch {}
})();
