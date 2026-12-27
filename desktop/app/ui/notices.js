// Notices that answer one thing (`main.js`): the copied-link key. Each press used to add a notice beside the last,
// so "Nothing to save" stayed up beside "Saving “Origami”" and the window seemed to contradict itself.

/**
 * A place for one notice at a time: `put(notice)` takes the place of the one put before, which is taken away with
 * `remove(notice)`. `put(null)` only takes the last one away.
 */
export function noticeSlot(remove) {
  let shown = null;
  return (notice) => {
    if (shown && shown !== notice) remove(shown);
    shown = notice;
    return notice;
  };
}

/**
 * A place for one notice per key: `put(key, notice)` takes the place of the one put before for `key`,
 * which is taken away with `remove(notice)`. `clear(key)` (or `put(key, null)`) takes that key's notice away.
 */
export function keyedNoticeSlot(remove) {
  const shown = new Map();
  return {
    get(key) {
      return shown.get(key) ?? null;
    },
    put(key, notice) {
      const prev = shown.get(key);
      if (prev && prev !== notice) remove(prev);
      if (notice == null) shown.delete(key);
      else shown.set(key, notice);
      return notice;
    },
    clear(key) {
      const prev = shown.get(key);
      if (!prev) return;
      shown.delete(key);
      remove(prev);
    },
  };
}

/**
 * Something the person asked to take away, done only once `ms` have passed without Undo: the ✕ beside Show in folder
 * took a row off the list, or cancelled a download, at the first slip of the pointer. `undo()` takes it back, and says
 * whether it could (false once it was done).
 */
export function afterUndo(act, ms, clock = globalThis) {
  let timer = clock.setTimeout(() => {
    timer = null;
    act();
  }, ms);
  return {
    undo() {
      if (timer === null) return false;
      clock.clearTimeout(timer);
      timer = null;
      return true;
    },
  };
}
