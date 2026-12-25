// Finding files on the internet by name (`find_files`, `core::files` in the app). Words typed in the address bar offer
// *Find files*; each place is asked on its own, and Home lists what they find as it comes, closest names first, each
// with Save. A video's page is looked up as a pasted link is; a file's folder opens in the browser.
//
// The rules (`looksLikeWords`, `begin`, `answered`, `filesOf`, `detailOf`, `summary`) are plain functions, tested with
// Node (`test/files.test.mjs`); `fileSearch` puts them in the window.

/** Where files are looked for, in the order they are asked: the engine's name, and what the window calls it. */
export const PLACES = [['odcrawler', 'ODCrawler'], ['archive', 'Internet Archive'], ['eyedex', 'Eyedex'], ['sites', 'YouTube']];
const PLACE_NAMES = Object.fromEntries(PLACES);

export const FILE_KINDS = [
  [null, 'Everything'],
  ['video', 'Videos'],
  ['audio', 'Audio'],
  ['picture', 'Pictures'],
  ['document', 'Documents'],
  ['archive', 'ZIPs and apps'],
];

const PROBLEMS = {
  network: 'could not be reached',
  rate_limited: 'is busy, try again in a few minutes',
  unavailable: 'is not answering searches now',
};

const FILE_ICON = { video: 'i-video', audio: 'i-audio', picture: 'i-post', archive: 'i-zip' };

/** File names typed as they are ("ubuntu.iso") are words too, though a dot without spaces is otherwise a site. */
const FILE_NAME = /\.(mp4|mkv|avi|webm|mov|mp3|flac|m4a|ogg|wav|jpe?g|png|gif|webp|svg|pdf|epub|mobi|txt|docx?|odt|pptx?|xlsx?|csv|rar|7z|tar|gz|iso|img|apk|exe|msi|dmg)$/i;

/** Whether `text` can be a file's name, not a link, an account or a site. */
export function looksLikeWords(text) {
  const words = text.trim();
  if (!words || words.includes('/') || words.startsWith('@')) return false;
  return /\s/.test(words) || !words.includes('.') || FILE_NAME.test(words);
}

/** A new search: every place still looking. Its number is later than any before, a reloaded window's included. */
export function begin(words, kind, before = 0, now = Date.now()) {
  return {
    number: Math.max(before + 1, now),
    words: words.trim(),
    kind,
    answers: Object.fromEntries(PLACES.map(([place]) => [place, { state: 'looking' }])),
  };
}

/** `run` with one place's answer: `{ files }`, or `{ problem }`. */
export function answered(run, place, { files, problem }) {
  const answer = files ? { state: 'found', files } : { state: 'failed', problem: PROBLEMS[problem] ? problem : 'unavailable' };
  return { ...run, answers: { ...run.answers, [place]: answer } };
}

/** `run` with the places that failed looking again; what the others found is kept. */
export function again(run) {
  const answers = Object.entries(run.answers).map(([place, a]) => [place, a.state === 'failed' ? { state: 'looking' } : a]);
  return { ...run, answers: Object.fromEntries(answers) };
}

/** The places in `state`, in order. */
export function placesIn(run, state) {
  return PLACES.map(([place]) => place).filter((place) => run.answers[place].state === state);
}

/** Everything found so far, closest names first; of two as close, the place asked first. A file two places list shows once. */
export function filesOf(run) {
  const byUrl = new Map();
  for (const place of placesIn(run, 'found')) {
    for (const file of run.answers[place].files) if (!byUrl.has(file.url)) byUrl.set(file.url, { ...file, place });
  }
  return [...byUrl.values()].sort((a, b) => b.score - a.score);
}

/** What is said under a file's name: "851.5 MB · example.org · ODCrawler". */
export function detailOf(file, { size, clock }) {
  return [
    file.size ? size(file.size) : null,
    file.duration ? clock(file.duration) : null,
    file.title && file.title !== file.name ? file.title : null,
    file.host && file.place !== 'archive' && !file.link ? file.host : null,
    file.host?.endsWith('soundcloud.com') ? 'SoundCloud' : PLACE_NAMES[file.place],
  ].filter(Boolean).join(' · ');
}

/** What the search says of itself: null while any place looks with nothing found yet (the list says it is looking). */
export function summary(run) {
  const n = filesOf(run).length;
  if (n) return `${n} found, the closest names first`;
  if (placesIn(run, 'looking').length || !placesIn(run, 'found').length) return null;
  return run.kind ? 'Nothing found. Try fewer words, or Everything.' : 'Nothing found. Try fewer words, or another spelling.';
}

/** "Looking in Eyedex and YouTube…" for the places still looking; null when none is. */
export function lookingWords(run) {
  const names = placesIn(run, 'looking').map((place) => PLACE_NAMES[place]);
  if (!names.length) return null;
  const last = names.pop();
  return `Looking in ${names.length ? `${names.join(', ')} and ${last}` : last}…`;
}

/** "Eyedex could not be reached." for each place without an answer. */
export function problems(run) {
  return placesIn(run, 'failed').map((place) => `${PLACE_NAMES[place]} ${PROBLEMS[run.answers[place].problem]}.`);
}

/**
 * Puts the search in the window. `box` is Home's section, `offer` the address bar's *Find files*, `address` its field.
 * `invoke` is Tauri's; `saveButton(start, label, state)`, `pill(text, onClick)` and `finding(text)` make the window's
 * own controls; `openFolder(url)` opens a page and `lookUp(url)` looks a link up; `home()` shows Home; `size` and
 * `clock` write a size and a length; `shown(on)` hears whether the search is on Home.
 */
export function fileSearch({ box, offer, address, invoke, saveButton, pill, finding, openFolder, lookUp, home, size, clock, shown }) {
  const list = box.querySelector('.files__list');
  const kinds = box.querySelector('.files__kinds');
  const says = box.querySelector('.files__says');
  const looking = box.querySelector('.files__looking');
  const failed = box.querySelector('.files__failed');
  const template = document.getElementById('found-template');
  let run = null;
  let number = 0;
  /** The files on show, by address, so an answer that comes later keeps each button as it is. */
  let items = new Map();

  function search(words, kind = null) {
    run = begin(words, kind, number);
    number = run.number;
    items = new Map();
    list.replaceChildren();
    draw();
    PLACES.forEach(([place]) => ask(place));
  }

  async function ask(place) {
    const { number: mine, words, kind } = run;
    let answer;
    try {
      answer = { files: await invoke('find_files', { run: mine, place, words, kind }) };
    } catch (problem) {
      answer = { problem };
    }
    // Another search, or none, by the time it answered
    if (run?.number !== mine) return;
    run = answered(run, place, answer);
    draw();
  }

  function close() {
    run = null;
    number += 1;
    invoke('stop_finding_files', { run: number });
    items = new Map();
    list.replaceChildren();
    draw();
    address.focus();
  }

  function draw() {
    box.hidden = !run;
    shown(!!run);
    if (!run) return;
    box.querySelector('.files__title').textContent = `Files named “${run.words}”`;
    for (const chip of kinds.children) chip.setAttribute('aria-pressed', String((chip.dataset.value || null) === run.kind));
    const said = summary(run) ?? '';
    if (says.textContent !== said) says.textContent = said;
    const words = lookingWords(run);
    if (looking.dataset.words !== (words ?? '')) {
      looking.dataset.words = words ?? '';
      looking.replaceChildren(...(words ? [finding(words)] : []));
    }
    const wrong = problems(run);
    failed.hidden = wrong.length === 0;
    failed.querySelector('span').textContent = wrong.join(' ');
    drawFiles(filesOf(run));
  }

  function drawFiles(files) {
    for (const file of files) if (!items.has(file.url)) items.set(file.url, item(file));
    const order = files.map((file) => items.get(file.url));
    if (order.length === list.children.length && order.every((el, i) => list.children[i] === el)) return;
    // Moving one makes room for closer names; only the new ones make their entrance, and the focus stays where it was.
    const focused = list.contains(document.activeElement) ? document.activeElement : null;
    for (const el of list.children) el.style.animation = 'none';
    list.replaceChildren(...order);
    focused?.focus({ preventScroll: true });
  }

  function item(file) {
    const el = template.content.firstElementChild.cloneNode(true);
    el.querySelector('use').setAttribute('href', `#${FILE_ICON[file.kind] ?? 'i-file'}`);
    const name = el.querySelector('.found__name');
    name.textContent = file.name;
    name.title = file.name;
    el.querySelector('.found__meta').textContent = detailOf(file, { size, clock });
    const action = el.querySelector('.found__action');
    if (file.link) {
      action.append(pill('Look it up', () => lookUp(file.url)));
      return el;
    }
    if (file.folder) action.append(pill('Open folder', () => openFolder(file.folder)));
    action.append(saveButton(() => invoke('save_found_file', { url: file.url }), 'Save', el.querySelector('.found__state')));
    return el;
  }

  kinds.replaceChildren(
    ...FILE_KINDS.map(([value, label]) => {
      const chip = document.createElement('button');
      chip.type = 'button';
      chip.className = 'chip pressable';
      chip.dataset.value = value ?? '';
      chip.textContent = label;
      chip.addEventListener('click', () => run && run.kind !== value && search(run.words, value));
      return chip;
    }),
  );
  failed.append(
    pill('Try again', () => {
      const places = placesIn(run, 'failed');
      run = again(run);
      draw();
      places.forEach(ask);
    }),
  );
  box.querySelector('.files__close').addEventListener('click', close);

  /** The offer follows what is typed, never an address the window wrote there itself. */
  const showOffer = () => (offer.hidden = !looksLikeWords(address.value));
  address.addEventListener('input', showOffer);
  offer.addEventListener('click', () => {
    const words = address.value.trim();
    home();
    address.value = words;
    offer.hidden = true;
    search(words, run?.kind ?? null);
  });

  return { hideOffer: () => (offer.hidden = true) };
}
