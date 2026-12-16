// Deleting one language's subtitles from next to a video, in the player's Subtitles tab: what it says.

/**
 * The button for deleting the subtitles shown (`shown`, a language code or null for a file that names none), and the
 * question asked before, which says what stays (`others`, the video's other languages). `name` gives a language's
 * name ("Spanish").
 */
export function deleteWords(shown, others, name) {
  // A file that names no language is just "the subtitles"
  const language = shown ? `${name(shown)} ` : '';
  const left = others.map(name);
  const after =
    left.length === 0
      ? 'The video will have no subtitles; you can make new ones.'
      : `${listed(left)} ${left.length === 1 ? 'stays' : 'stay'}, so pick ${left.length === 1 ? 'it' : 'one'} to show.`;
  return {
    button: shown ? `Delete ${language}subtitles` : 'Delete these subtitles',
    ask: `Delete the ${language}subtitles file next to the video? ${after} Translations made from it are kept.`,
  };
}

function listed(names) {
  if (names.length <= 2) return names.join(' and ');
  return `${names.slice(0, -1).join(', ')} and ${names.at(-1)}`;
}
