// The names the Library's find box keeps (`find_downloads`, `core::find` in the app): every word typed, in any order,
// whatever its case or accents; and when nothing holds them, the nearest names, which the list then says they are.
//
// `nameSearch` is tested with Node (`test/find.test.mjs`).

/**
 * Keeps the downloads whose names hold what the find box says. `invoke` is Tauri's; `changed()` is called when an
 * answer comes. Until an answer comes, what was kept before stays, so the list does not blink as it is typed
 * into. `among()` gives the downloads the list's chips keep (null: all).
 */
export function nameSearch({ invoke, among, changed }) {
  let query = '';
  let asked = 0;
  /** The last answer, as a set of downloads and whether they are only the nearest. Null: every download is kept. */
  let found = null;

  async function ask() {
    const mine = ++asked;
    if (!query.trim()) {
      found = null;
      return;
    }
    const answer = await invoke('find_downloads', { query, among: among() }).catch(() => null);
    // Something else was typed, or the list changed, while this was asked: that answer is the one to show.
    if (mine !== asked || !answer) return;
    found = { ids: new Set(answer.ids), closest: answer.closest };
    changed();
  }

  return {
    /** Finds `text`; every download at once when it is blank. */
    run(text) {
      query = text;
      return ask();
    },
    /** Finds the same words again: a download was added, renamed or taken off the list. */
    again() {
      return query.trim() ? ask() : undefined;
    },
    keeps: (id) => !found || found.ids.has(id),
    /** Whether what is kept is only the nearest to the words. */
    get closest() {
      return found?.closest ?? false;
    },
  };
}
