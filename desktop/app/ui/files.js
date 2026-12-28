// Finding files on the internet by name (`find_files`, `core::files` in the app). Words typed in the address bar offer
// *Find files*; each place is asked on its own, and Home lists what they find as it comes, closest names first, each
// or the newest, each with its picture and Save. A video's page is looked up as a pasted link is; a file's folder opens
// in the browser, and a torrent in the PC's torrent app. The person can list sites of their own to be searched too.
//
// The rules (`looksLikeWords`, `begin`, `answered`, `filesOf`, `detailOf`, `summary`, `siteAddress`…) are plain
// functions, tested with Node (`test/files.test.mjs`); `fileSearch` puts them in the window.

const OF_ANY_KIND = ['video', 'audio', 'picture', 'document', 'archive'];

/** Where files are looked for, in the order they are asked: the engine's name, what the window calls it, and the kinds
 * it holds; it is not asked for any other. */
export const PLACES = [
  ['mine', 'your sites', OF_ANY_KIND],
  ['odcrawler', 'ODCrawler', OF_ANY_KIND],
  ['archive', 'Internet Archive', OF_ANY_KIND],
  ['eyedex', 'Eyedex', OF_ANY_KIND],
  ['sites', 'YouTube', ['video', 'audio']],
  ['dailymotion', 'Dailymotion', ['video']],
  ['peertube', 'PeerTube', ['video']],
  ['audius', 'Audius', ['audio']],
  ['nasa', 'NASA', ['picture', 'video', 'audio']],
  ['fdroid', 'F-Droid', ['archive']],
  ['arxiv', 'arXiv', ['document']],
  ['torrents', 'Torrents', OF_ANY_KIND],
];
const PLACE_NAMES = Object.fromEntries(PLACES);
/** Where the server a file is on says more than the place's name does. */
const SHOWS_HOST = ['mine', 'odcrawler', 'eyedex'];

/** As many as the engine reads (`own_sites.MOST_SITES`). */
const MOST_SITES = 20;

export const FILE_KINDS = [
  [null, 'Everything'],
  ['video', 'Videos'],
  ['audio', 'Audio'],
  ['picture', 'Pictures'],
  ['document', 'Documents'],
  ['archive', 'ZIPs and apps'],
];

const PROBLEMS = {
  network: ['could not be reached', 'could not be reached'],
  rate_limited: ['is busy, try again in a few minutes', 'are busy, try again in a few minutes'],
  unavailable: ['is not answering searches now', 'are not answering searches now'],
};

const SITE_PROBLEMS = {
  network: 'Could not be reached',
  rate_limited: 'Is busy, Chaya tries again at the next search',
  unavailable: 'Does not let Chaya read it',
  empty: 'Nothing to read without signing in or running its scripts',
  not_a_plugin: 'Is not a search plugin Chaya can run',
};

const FILE_ICON = { video: 'i-video', audio: 'i-audio', picture: 'i-post', archive: 'i-zip' };

/** File names typed as they are ("ubuntu.iso") are words too, though a dot without spaces is otherwise a site. */
const FILE_NAME = /\.(mp4|mkv|avi|webm|mov|mp3|flac|m4a|ogg|wav|jpe?g|png|gif|webp|svg|pdf|epub|mobi|txt|docx?|odt|pptx?|xlsx?|csv|rar|7z|tar|gz|iso|img|apk|exe|msi|dmg)$/i;

/** Where the window keeps the person's own sites. */
const SITES_KEY = 'chaya.files.sites';

/** Whether `text` can be a file's name, not a link, an account or a site. */
export function looksLikeWords(text) {
  const words = text.trim();
  if (!words || words.includes('/') || words.startsWith('@')) return false;
  return /\s/.test(words) || !words.includes('.') || FILE_NAME.test(words);
}

/** The places to ask: those that hold `kind`, the person's sites when there are any, or `onlyMine` those alone. */
export function placesFor({ kind = null, onlyMine = false, sites = [] }) {
  return PLACES.filter(([place, , kinds]) => (!kind || kinds.includes(kind)) && (place === 'mine' ? sites.length > 0 : !onlyMine)).map(
    ([place]) => place,
  );
}

/** A new search: every place it asks still looking. Its number is later than any before, a reloaded window's included. */
export function begin(words, { kind = null, newest = false, onlyMine = false, sites = [] } = {}, before = 0, now = Date.now()) {
  const query = { words: words.trim(), kind, newest, sites };
  return {
    number: Math.max(before + 1, now),
    query,
    onlyMine,
    answers: Object.fromEntries(placesFor({ kind, onlyMine, sites }).map((place) => [place, { state: 'looking' }])),
  };
}

/** `run` with one place's answer: `{ files }`, or `{ problem }`. */
export function answered(run, place, { files, problem }) {
  const answer = files ? { state: 'found', files } : { state: 'failed', problem: PROBLEMS[problem] ? problem : 'unavailable' };
  return { ...run, answers: { ...run.answers, [place]: answer } };
}

/** `run` with what is remembered of the person's sites, to show while they are asked; nothing once they have answered. */
export function knownAlready(run, files) {
  if (run.answers.mine?.state !== 'looking' || !files.length) return run;
  return { ...run, answers: { ...run.answers, mine: { state: 'looking', files } } };
}

/** `run` with the places that failed looking again; what the others found is kept. */
export function again(run) {
  const answers = Object.entries(run.answers).map(([place, a]) => [place, a.state === 'failed' ? { state: 'looking' } : a]);
  return { ...run, answers: Object.fromEntries(answers) };
}

/** The places in `state`, in order. */
export function placesIn(run, state) {
  return PLACES.map(([place]) => place).filter((place) => run.answers[place]?.state === state);
}

/** Everything found so far, closest names first, or the latest with undated ones last; of two alike, the place asked
 * first. A file two places list shows once, a torrent as the one more people share. */
export function filesOf(run) {
  const listed = new Map();
  for (const [place] of PLACES) {
    for (const file of run.answers[place]?.files ?? []) {
      const same = /^magnet:.*[?&]xt=urn:btih:(\w+)/i.exec(file.url)?.[1].toLowerCase() ?? file.url;
      if (!listed.has(same) || (file.seeds ?? 0) > (listed.get(same).seeds ?? 0)) listed.set(same, { ...file, place });
    }
  }
  const latest = run.query.newest ? (a, b) => (b.date ?? 0) - (a.date ?? 0) : () => 0;
  return [...listed.values()].sort((a, b) => latest(a, b) || b.score - a.score);
}

/** "24 Dec", or "Dec 2024" for what is older than ten months: a site may tell only how many months or years ago it was. */
export function dateLabel(seconds, now = new Date()) {
  const day = new Date(seconds * 1000);
  const recent = new Date(now);
  recent.setMonth(recent.getMonth() - 10);
  return day.toLocaleDateString('en-GB', day > recent ? { day: 'numeric', month: 'short' } : { month: 'short', year: 'numeric' });
}

/** What is said under a file's name: "851.5 MB · 24 Dec · example.org · ODCrawler". */
export function detailOf(file, { size, clock, date = dateLabel }) {
  return [
    file.size ? size(file.size) : null,
    file.duration ? clock(file.duration) : null,
    file.seeds != null ? (file.seeds === 1 ? '1 seed' : `${file.seeds} seeds`) : null,
    file.date ? date(file.date) : null,
    file.title && file.title !== file.name ? file.title : null,
    file.host && SHOWS_HOST.includes(file.place) ? file.host : null,
    file.place === 'mine' ? null : file.host?.endsWith('soundcloud.com') ? 'SoundCloud' : PLACE_NAMES[file.place],
  ].filter(Boolean).join(' · ');
}

/** What the search says of itself: null while any place looks with nothing found yet (the list says it is looking). */
export function summary(run) {
  const n = filesOf(run).length;
  if (n) return `${n} found, the ${run.query.newest ? 'newest' : 'closest names'} first`;
  if (placesIn(run, 'looking').length || !placesIn(run, 'found').length) return null;
  return run.query.kind ? 'Nothing found. Try fewer words, or Everything.' : 'Nothing found. Try fewer words, or another spelling.';
}

/** "Looking in Eyedex and YouTube…" for the places still looking; null when none is. */
export function lookingWords(run) {
  const places = placesIn(run, 'looking');
  return places.length ? `Looking in ${named(places)}…` : null;
}

/** Up to three places by name; of more, how many. */
function named(places) {
  if (places.length > 3) return `${places.length} places`;
  const names = places.map((place) => PLACE_NAMES[place]);
  const last = names.pop();
  return names.length ? `${names.join(', ')} and ${last}` : last;
}

/** What #find-files does and who receives the words: its tooltip, and its description for a screen reader. */
export function offerDescription(sites = []) {
  const names = PLACES.filter(([place]) => place !== 'mine' || sites.length > 0).map(([, name]) => name);
  const last = names.pop();
  const list = names.length ? `${names.join(', ')} and ${last}` : last;
  return `Find files on the internet with this name. ${list} receive the words.`;
}

/** A sentence for each reason places have no answer: "Eyedex and NASA could not be reached." */
export function problems(run) {
  const byProblem = Map.groupBy(placesIn(run, 'failed'), (place) => run.answers[place].problem);
  return [...byProblem].map(([problem, places]) => {
    const many = places.length > 1 || places[0] === 'mine';
    const said = `${named(places)} ${PROBLEMS[problem][many ? 1 : 0]}.`;
    return said.startsWith('your') ? `Y${said.slice(1)}` : said;
  });
}

/** What was typed as a site's full address, as the engine writes it; null when it is no site's. */
export function siteAddress(typed) {
  const said = typed.trim().split('#')[0];
  if (!said || /\s/.test(said)) return null;
  try {
    const url = new URL(said.includes('://') ? said : `https://${said}`);
    return ['http:', 'https:'].includes(url.protocol) && url.hostname.includes('.') ? url.href : null;
  } catch {
    return null;
  }
}

/** Whether `address` is a Python file on GitHub, which the engine runs as a search plugin (`plugins.is_plugin`) and the
 * person is warned of first. Any address the engine takes for one is one here. */
export function isPlugin(address) {
  const url = new URL(address);
  return ['github.com', 'www.github.com', 'raw.githubusercontent.com'].includes(url.hostname) && url.pathname.endsWith('.py');
}

/** Search plugins offered by name, each at the very version whose code was read and run before it was put here, so its
 * author changing it changes nothing. The phone has the same (`MySites.SUGGESTED`). */
export const SUGGESTED = {
  'Internet Archive torrents':
    'https://raw.githubusercontent.com/OyunErbabi/qBittorrent-Internet-Archive-Search-Plugin/3aa532ebdb4692ee3bd34340dc82923b6ad0f182/internetarchive.py',
};

/** Said before a plugin is added. */
const PLUGIN_WARNING =
  'This is a search plugin: a program somebody else wrote. Chaya runs it sealed off from your files, downloads and sign-ins. ' +
  'It does see the words you search for, and can send them to any site. Press Add again to add it.';

/** Why `address` cannot be added to `sites`; null when it can. */
export function siteRefused(address, sites) {
  if (!address) return "That is not a site's address.";
  if (sites.includes(address)) return 'That site is listed already.';
  return sites.length >= MOST_SITES ? `Chaya reads ${MOST_SITES} sites at most. Remove one first.` : null;
}

/** What is said under a site: `known` is the engine's word on it, or null while it is being read. */
export function siteWords(known) {
  if (!known) return 'Reading it…';
  if (known.problem) return SITE_PROBLEMS[known.problem] ?? SITE_PROBLEMS.unavailable;
  if (known.plugin) return 'Search plugin';
  return `${known.count === 1 ? '1 file or page' : `${known.count.toLocaleString()} files and pages`}${known.whole ? '' : ' so far'}`;
}

/** A site's address as people say it: "example.org/films"; a plugin by its name and author: "moonsite, by someone". */
export function siteName(address) {
  if (isPlugin(address)) {
    const steps = new URL(address).pathname.split('/');
    const suggested = Object.entries(SUGGESTED).find(([, its]) => its === address)?.[0];
    return suggested ?? `${steps.at(-1).replace(/\.py$/, '')}, by ${steps[1]}`;
  }
  return address.replace(/^https?:\/\/(www\.)?/, '').replace(/\/$/, '');
}

/**
 * Puts the search in the window. `box` is Home's section, `offer` the address bar's *Find files*, `address` its field.
 * `invoke` is Tauri's; `saveButton(start, label, state)`, `pill(text, onClick)` and `finding(text)` make the window's
 * own controls; `openFolder(url)` opens a page and `lookUp(url, place)` shows in `place` what it can be saved as; `home()` shows Home; `size` and
 * `clock` write a size and a length; `shown(on)` hears whether the search is on Home; `remembered(key, fallback)` and
 * `remember(key, value)` keep the person's sites in the window's storage.
 */
export function fileSearch({ box, offer, address, invoke, saveButton, pill, finding, openFolder, lookUp, cancelLookUp, home, size, clock, shown, remembered, remember }) {
  const list = box.querySelector('.files__found');
  const kinds = box.querySelector('.files__kinds');
  const says = box.querySelector('.files__summary');
  const looking = box.querySelector('.files__looking');
  const failed = box.querySelector('.files__failed');
  const template = document.getElementById('found-template');
  const mine = box.querySelector('.files__sites');
  const mineList = mine.querySelector('ul');
  const mineField = mine.querySelector('input');
  const mineWrong = mine.querySelector('.files__site-wrong');
  const offerHint = offer.getAttribute('aria-describedby') ? document.getElementById(offer.getAttribute('aria-describedby')) : null;
  let run = null;
  let number = 0;
  /** What is searched for besides the words. */
  let choice = { kind: null, newest: false, onlyMine: false };
  let sites = readSites();
  function updateOfferHint() {
    const says = offerDescription(sites);
    offer.title = says;
    if (offerHint) offerHint.textContent = says;
  }
  updateOfferHint();
  /** What the engine says of each site, by address. */
  let known = new Map();
  let readings = 0;
  /** The files on show, by address, so an answer that comes later keeps each button as it is. */
  let items = new Map();
  let inlineStates = 0;

  const TABBABLE = 'a[href], button, input, select, textarea, [tabindex]';

  function isVisibleFocusable(el) {
    if (!el || !el.isConnected || el.disabled) return false;
    if (el.tabIndex < 0) return false;
    const ti = el.getAttribute('tabindex');
    if (ti !== null && Number(ti) < 0) return false;
    for (let cur = el; cur; cur = cur.parentElement) {
      if (cur.hidden || cur.inert) return false;
      if (document.body.classList.contains('finding-files') && (cur.classList.contains('hero') || cur.classList.contains('shelf'))) {
        return false;
      }
    }
    if (typeof el.getClientRects === 'function') return el.getClientRects().length > 0;
    return el.offsetParent !== null;
  }

  function tabbablesIn(root) {
    return root ? [...root.querySelectorAll(TABBABLE)].filter(isVisibleFocusable) : [];
  }

  function inlineToggleOf(row) {
    const place = row?.querySelector('.found__state');
    if (!place?.id) return null;
    const toggle = row.querySelector('.found__action button[aria-controls]');
    return toggle && toggle.getAttribute('aria-controls') === place.id ? toggle : null;
  }

  function isInlineOpen(row) {
    const place = row?.querySelector('.found__state');
    const toggle = inlineToggleOf(row);
    return Boolean(toggle && (place?.querySelector('.card') || toggle.getAttribute('aria-expanded') === 'true'));
  }

  function collapseRow(row, { restoreFocus = true } = {}) {
    const place = row?.querySelector('.found__state');
    const toggle = inlineToggleOf(row);
    if (!place || !toggle) return false;
    if (!place.querySelector('.card') && toggle.getAttribute('aria-expanded') !== 'true') return false;
    cancelLookUp?.(place);
    if (restoreFocus || place.contains(document.activeElement)) toggle.focus();
    place.replaceChildren();
    toggle.setAttribute('aria-expanded', 'false');
    return true;
  }

  function collapseInline() {
    if (!run) return false;
    const activeRow = document.activeElement?.closest?.('.found__item');
    if (activeRow && list.contains(activeRow) && isInlineOpen(activeRow)) {
      return collapseRow(activeRow, { restoreFocus: true });
    }
    for (const row of list.children) {
      if (isInlineOpen(row)) return collapseRow(row, { restoreFocus: true });
    }
    return false;
  }

  function findNextFocusableAfter(row) {
    const rows = [...list.children];
    const idx = rows.indexOf(row);
    for (let i = idx + 1; i < rows.length; i++) {
      const next = tabbablesIn(rows[i].querySelector('.found__action'))[0] ?? tabbablesIn(rows[i])[0];
      if (next) return next;
    }
    if (!failed.hidden) {
      const retry = tabbablesIn(failed)[0];
      if (retry) return retry;
    }
    const all = tabbablesIn(document.body);
    let lastInBox = -1;
    for (let i = 0; i < all.length; i++) {
      if (box.contains(all[i])) lastInBox = i;
    }
    if (lastInBox >= 0 && lastInBox + 1 < all.length) return all[lastInBox + 1];
    return all.find((el) => !row.contains(el)) ?? address;
  }

  function findPrevFocusableBefore(row) {
    const rows = [...list.children];
    const idx = rows.indexOf(row);
    for (let i = idx - 1; i >= 0; i--) {
      const prevRow = rows[i];
      if (isInlineOpen(prevRow)) {
        const prevPlace = prevRow.querySelector('.found__state');
        const inside = tabbablesIn(prevPlace);
        const target = inside.at(-1) ?? prevPlace.querySelector('.card');
        if (target) return target;
      }
      const prevActions = tabbablesIn(prevRow.querySelector('.found__action'));
      if (prevActions.length) return prevActions.at(-1);
    }
    const inBox = tabbablesIn(box);
    let beforeList = null;
    for (const el of inBox) {
      if (list.contains(el)) break;
      beforeList = el;
    }
    return beforeList ?? address;
  }

  list.addEventListener('keydown', (event) => {
    if (event.key !== 'Tab' || event.altKey || event.ctrlKey || event.metaKey) return;
    const active = document.activeElement;
    const row = active?.closest?.('.found__item');
    if (!row || !list.contains(row)) return;
    const place = row.querySelector('.found__state');
    const action = row.querySelector('.found__action');
    const toggle = inlineToggleOf(row);
    const card = place?.querySelector('.card') ?? null;

    if (place?.contains(active)) {
      const inside = tabbablesIn(place);
      if (event.shiftKey) {
        if (toggle && (active === card || inside.length === 0 || active === inside[0])) {
          event.preventDefault();
          toggle.focus();
        }
      } else if (inside.length === 0 || active === inside.at(-1)) {
        event.preventDefault();
        findNextFocusableAfter(row)?.focus();
      }
      return;
    }

    if (action?.contains(active)) {
      const actions = tabbablesIn(action);
      if (!event.shiftKey) {
        if (toggle && active === toggle && card) {
          event.preventDefault();
          (tabbablesIn(place)[0] ?? card).focus();
          return;
        }
        const rows = [...list.children];
        const nextRow = rows[rows.indexOf(row) + 1];
        if (active === actions.at(-1) && nextRow && isInlineOpen(nextRow)) {
          event.preventDefault();
          findNextFocusableAfter(row)?.focus();
        }
      } else if (active === actions[0]) {
        const rows = [...list.children];
        const prevRow = rows[rows.indexOf(row) - 1];
        if (card || (prevRow && isInlineOpen(prevRow))) {
          event.preventDefault();
          findPrevFocusableBefore(row)?.focus();
        }
      }
    }
  });

  function readSites() {
    try {
      const kept = JSON.parse(remembered(SITES_KEY, '[]'));
      return Array.isArray(kept) ? kept.filter((site) => siteAddress(String(site)) === site) : [];
    } catch {
      return [];
    }
  }

  function search(words) {
    run = begin(words, { ...choice, onlyMine: choice.onlyMine && sites.length > 0, sites }, number);
    number = run.number;
    items = new Map();
    list.replaceChildren();
    draw();
    placesIn(run, 'looking').forEach(ask);
  }

  async function ask(place) {
    const { number: mine, query } = run;
    if (place === 'mine') {
      // The sites themselves are being asked, and say what is wrong
      invoke('find_files', { run: mine, place: 'known', query }).catch(() => []).then((files) => {
        if (run?.number !== mine) return;
        run = knownAlready(run, files);
        draw();
      });
    }
    let answer;
    try {
      answer = { files: await invoke('find_files', { run: mine, place, query }) };
    } catch (problem) {
      answer = { problem };
    }
    // Another search, or none, by the time it answered
    if (run?.number !== mine) return;
    run = answered(run, place, answer);
    draw();
  }

  function close() {
    if (!mine.hidden) {
      pendingPlugin = null;
      mineWrong.textContent = '';
      mineField.removeAttribute('aria-invalid');
      mine.hidden = true;
      manage.setAttribute('aria-expanded', 'false');
    }
    run = null;
    number += 1;
    cancelLookUp?.();
    invoke('stop_finding_files', { run: number });
    items = new Map();
    list.replaceChildren();
    looking.dataset.words = '';
    looking.replaceChildren();
    address.focus();
    draw();
  }

  function draw() {
    box.hidden = !run;
    shown(!!run);
    if (!run) return;
    box.querySelector('.files__title').textContent = `Files named “${run.query.words}”`;
    for (const chip of kinds.children) chip.setAttribute('aria-pressed', String(chip.isOn()));
    onlyMine.hidden = sites.length === 0;
    const said = summary(run) ?? '';
    if (says.textContent !== said) says.textContent = said;
    const words = lookingWords(run);
    if (looking.dataset.words !== (words ?? '')) {
      looking.dataset.words = words ?? '';
      if (!words) {
        looking.replaceChildren();
      } else {
        const text = looking.querySelector('.finding__text');
        if (text) {
          text.textContent = words;
        } else {
          const badge = finding(words);
          badge.removeAttribute('role');
          looking.replaceChildren(badge);
        }
      }
    }
    const wrong = problems(run);
    if (wrong.length === 0 && failed.contains(document.activeElement)) {
      (list.querySelector('.found__action button:not([disabled])') ?? list.querySelector('button:not([disabled])') ?? box.querySelector('.files__close')).focus();
    }
    failed.hidden = wrong.length === 0;
    failed.querySelector('span').textContent = wrong.join(' ');
    drawFiles(filesOf(run));
  }

  function drawFiles(files) {
    for (const file of files) {
      const shown = items.get(file.url);
      if (shown) describe(shown, file);
      else items.set(file.url, item(file));
    }
    const order = files.map((file) => items.get(file.url));
    if (order.length === list.children.length && order.every((el, i) => list.children[i] === el)) return;
    // Moving one makes room for closer names; only the new ones make their entrance, and the focus stays where it was.
    const focused = list.contains(document.activeElement) ? document.activeElement : null;
    for (const el of list.children) el.style.animation = 'none';
    list.replaceChildren(...order);
    focused?.focus({ preventScroll: true });
  }

  /** What is said of `file`: a later answer may know more of it than the first, such as its size or picture. */
  function describe(el, file) {
    const name = el.querySelector('.found__name');
    const meta = el.querySelector('.found__meta');
    const detail = detailOf(file, { size, clock });
    if (name.textContent !== file.name) {
      name.textContent = file.name;
      name.title = file.name;
    }
    if (meta.textContent !== detail) meta.textContent = detail;
    if (file.thumbnail?.startsWith('https://') && el.pictured !== file.thumbnail) {
      el.pictured = file.thumbnail;
      el.querySelector('.found__icon img')?.remove();
      // The kind's icon stays under it, and shows when the picture cannot be had
      const picture = document.createElement('img');
      picture.alt = '';
      picture.loading = 'lazy';
      picture.referrerPolicy = 'no-referrer';
      picture.addEventListener('error', () => picture.remove());
      picture.src = file.thumbnail;
      el.querySelector('.found__icon').append(picture);
    }
  }

  function item(file) {
    const el = template.content.firstElementChild.cloneNode(true);
    el.querySelector('use').setAttribute('href', `#${file.page ? 'i-page' : (FILE_ICON[file.kind] ?? 'i-file')}`);
    describe(el, file);
    const action = el.querySelector('.found__action');
    if (file.url.startsWith('magnet:')) {
      const state = el.querySelector('.found__state');
      const open = () => {
        state.replaceChildren();
        invoke('open_torrent', { url: file.url }).catch((why) => {
          const said = document.createElement('p');
          said.className = 'found__why';
          said.textContent = why;
          state.replaceChildren(said);
        });
      };
      // Each name keeps the words the button shows, so saying them to voice control presses it
      const openBtn = pill('Open in torrent app', open);
      openBtn.setAttribute('aria-label', `Open in torrent app: ${file.name}`);
      action.append(openBtn);
      return el;
    }
    if (file.page || file.link) {
      const place = el.querySelector('.found__state');
      place.removeAttribute('role');
      place.removeAttribute('aria-live');
      place.removeAttribute('aria-atomic');
      const stateId = `found-state-${++inlineStates}`;
      place.id = stateId;
      const pageBtn = pill('Open page', () => openFolder(file.url));
      pageBtn.setAttribute('aria-label', `Open page for ${file.name}`);
      const saveBtn = pill('Save…', () => {
        if (saveBtn.getAttribute('aria-expanded') === 'true' || place.querySelector('.card')) {
          collapseRow(el, { restoreFocus: true });
          return;
        }
        saveBtn.setAttribute('aria-expanded', 'true');
        lookUp(file.url, place);
      });
      saveBtn.setAttribute('aria-label', `Save ${file.name}…`);
      saveBtn.setAttribute('aria-controls', stateId);
      saveBtn.setAttribute('aria-expanded', 'false');
      action.append(pageBtn, saveBtn);
      return el;
    }
    if (file.folder) {
      const folderBtn = pill('Open folder', () => openFolder(file.folder));
      folderBtn.setAttribute('aria-label', `Open folder for ${file.name}`);
      action.append(folderBtn);
    }
    action.append(saveButton(() => invoke('save_found_file', { url: file.url }), 'Save', el.querySelector('.found__state'), { accessibleSubject: file.name }));
    return el;
  }

  /** A chip that is on while `isOn`; pressed, the search is made again with `next()` chosen. */
  function chip(label, isOn, next) {
    const el = document.createElement('button');
    el.type = 'button';
    el.className = 'chip pressable';
    el.textContent = label;
    el.isOn = isOn;
    el.addEventListener('click', () => {
      choice = { ...choice, ...next() };
      if (run) search(run.query.words);
    });
    return el;
  }

  const newest = chip('Newest first', () => choice.newest, () => ({ newest: !choice.newest }));
  const onlyMine = chip('Only your sites', () => choice.onlyMine, () => ({ onlyMine: !choice.onlyMine }));
  onlyMine.hidden = true;
  kinds.replaceChildren(
    newest,
    onlyMine,
    ...FILE_KINDS.map(([value, label]) => chip(label, () => choice.kind === value, () => ({ kind: value }))),
  );

  // The person's own sites: listed here, kept by the window, read by the engine

  const adding = mine.querySelector('form');
  const mineAdd = adding.querySelector('button[type="submit"]');
  const suggestedBox = mine.querySelector('.files__suggested');
  /** The plugin address awaiting confirmation after PLUGIN_WARNING was shown; null otherwise. */
  let pendingPlugin = null;

  function drawSites() {
    const active = document.activeElement;
    let focusSnapshot = null;
    if (suggestedBox.contains(active)) {
      const buttons = [...suggestedBox.querySelectorAll('button[data-suggested-site]')];
      focusSnapshot = { kind: 'suggested', address: active.dataset.suggestedSite, index: buttons.indexOf(active) };
    } else if (mineList.contains(active)) {
      const buttons = [...mineList.querySelectorAll('button[data-remove-site]')];
      focusSnapshot = { kind: 'remove', address: active.dataset.removeSite, index: buttons.indexOf(active) };
    }

    suggestedBox.replaceChildren(
      ...Object.entries(SUGGESTED)
        .filter(([, address]) => !sites.includes(address))
        .map(([name, address]) => {
          const btn = pill(`Suggested plugin: ${name}`, (event) => {
            // The second half of a double-click is not an answer to a warning nobody has read yet
            if (event.detail > 1) return;
            if (pendingPlugin !== address) pendingPlugin = null;
            mineField.removeAttribute('aria-invalid');
            mineField.value = address;
            adding.requestSubmit();
          });
          btn.dataset.suggestedSite = address;
          return btn;
        }),
    );
    mineList.replaceChildren(
      ...sites.map((address) => {
        const row = document.createElement('li');
        row.className = 'files__site';
        const words = document.createElement('div');
        words.className = 'found__body';
        for (const [name, text] of [['found__name', siteName(address)], ['found__meta num', siteWords(known.get(address) ?? null)]]) {
          const line = document.createElement('p');
          line.className = name;
          line.textContent = text;
          words.append(line);
        }
        const remove = pill('Remove', () => {
          setSites(sites.filter((site) => site !== address));
          mineField.focus();
        });
        remove.setAttribute('aria-label', `Remove ${siteName(address)}`);
        remove.dataset.removeSite = address;
        row.append(words, remove);
        return row;
      }),
    );

    if (focusSnapshot) {
      if (focusSnapshot.kind === 'suggested') {
        const buttons = [...suggestedBox.querySelectorAll('button[data-suggested-site]')];
        const target =
          buttons.find((b) => b.dataset.suggestedSite === focusSnapshot.address) ??
          buttons[Math.min(Math.max(focusSnapshot.index, 0), buttons.length - 1)] ??
          mineField;
        target.focus({ preventScroll: true });
      } else if (focusSnapshot.kind === 'remove') {
        const buttons = [...mineList.querySelectorAll('button[data-remove-site]')];
        const target =
          buttons.find((b) => b.dataset.removeSite === focusSnapshot.address) ??
          buttons[Math.min(Math.max(focusSnapshot.index, 0), buttons.length - 1)] ??
          mineField;
        target.focus({ preventScroll: true });
      }
    }
  }

  function setSites(next) {
    sites = next;
    if (!sites.length) choice.onlyMine = false;
    remember(SITES_KEY, JSON.stringify(sites));
    onlyMine.hidden = sites.length === 0;
    updateOfferHint();
    lookAtSites();
  }

  /** Reads on in every site; what was known of one stays on show meanwhile. */
  async function lookAtSites() {
    const reading = ++readings;
    const asked = sites;
    known = new Map([...known].filter(([address]) => asked.includes(address)));
    drawSites();
    const said = await invoke('read_sites', { sites: asked }).catch(() => []);
    // Another was added or removed meanwhile: that reading says it all
    if (reading !== readings) return;
    for (const site of said) known.set(site.address, site);
    for (const address of asked) if (!known.has(address)) known.set(address, { problem: 'unavailable' });
    drawSites();
  }

  const manage = box.querySelector('.files__manage');
  function closeSites() {
    if (mine.hidden) return;
    const returnFocus = mine.contains(document.activeElement) || !document.activeElement || document.activeElement === document.body;
    pendingPlugin = null;
    mineWrong.textContent = '';
    mineField.removeAttribute('aria-invalid');
    if (returnFocus) manage.focus();
    mine.hidden = true;
    manage.setAttribute('aria-expanded', 'false');
  }
  manage.addEventListener('click', () => {
    if (!mine.hidden) {
      closeSites();
      return;
    }
    mine.hidden = false;
    manage.setAttribute('aria-expanded', 'true');
    lookAtSites();
    mineField.focus();
  });
  // Enter held down shows the warning, which moves to Add; its repeats must not press Add
  mine.addEventListener('keydown', (event) => {
    if (event.key === 'Enter' && event.repeat) event.preventDefault();
  });
  mineField.addEventListener('input', () => {
    mineWrong.textContent = '';
    mineField.removeAttribute('aria-invalid');
    pendingPlugin = null;
  });
  adding.addEventListener('submit', (event) => {
    event.preventDefault();
    if (!mineField.value.trim()) return;
    const address = siteAddress(mineField.value);
    const refused = siteRefused(address, sites);
    if (refused) {
      pendingPlugin = null;
      mineField.setAttribute('aria-invalid', 'true');
      mineWrong.textContent = refused;
      return;
    }
    // Add pressed again under the warning is the answer to it
    if (isPlugin(address) && pendingPlugin !== address) {
      pendingPlugin = address;
      mineField.removeAttribute('aria-invalid');
      mineWrong.textContent = PLUGIN_WARNING;
      mineAdd.focus();
      return;
    }
    pendingPlugin = null;
    mineField.removeAttribute('aria-invalid');
    mineWrong.textContent = '';
    mineField.value = '';
    setSites([...sites, address]);
  });

  failed.append(
    pill('Try again', () => {
      if (!run) return;
      const places = placesIn(run, 'failed');
      run = again(run);
      draw();
      places.forEach(ask);
    }),
  );
  box.querySelector('.files__close').addEventListener('click', close);

  function hideOffer() {
    if (document.activeElement === offer) address.focus();
    offer.hidden = true;
  }

  /** The offer follows what is typed, never an address the window wrote there itself. */
  const showOffer = () => (offer.hidden = !looksLikeWords(address.value));
  address.addEventListener('input', showOffer);
  offer.addEventListener('click', () => {
    const words = address.value.trim();
    if (!words) {
      hideOffer();
      return;
    }
    address.focus();
    home();
    address.value = words;
    address.focus();
    offer.hidden = true;
    search(words);
  });

  return {
    hideOffer,
    isOpen: () => Boolean(run),
    close,
    isSitesOpen: () => Boolean(run) && !mine.hidden,
    closeSites,
    collapseInline,
  };
}
