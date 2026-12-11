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
