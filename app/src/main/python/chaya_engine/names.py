"""Which of many names are worth scoring for a search.

`search.score` compares every typed word with every word of one name, too slow for a site's 20,000 names while somebody
waits. `Names` keeps the words of all of them by their length, those of one length in one long string, which Python goes
through at the speed of memory. A misspelled word is found by its pieces: a word with up to two wrong letters, cut in
three, has at least one piece as it was typed. `like` leaves out only names that could not reach the score asked for, so
the results are the same as if each were scored.
"""
from array import array

from . import search as s


class Names:
    def __init__(self, texts):
        """[texts]: for each entry, in order, the texts any one of which may answer a search."""
        lengths = {}
        for place, spellings in enumerate(texts):
            before = None
            for text in spellings:
                words = s.words_of(text)
                if words == before:
                    continue
                before = words
                # Two words of the name may be typed as one, as `search.score` has it
                for word in (*words, *map(str.__add__, words, words[1:])):
                    if len(word) not in lengths:
                        lengths[len(word)] = ([], array('I'))
                    held, places = lengths[len(word)]
                    held.append(word)
                    places.append(place)
        self._lengths = {length: (''.join(held), places) for length, (held, places) in lengths.items()}

    def like(self, words, lowest):
        """The places of the entries that `search.score` could give [lowest] or more for [words]."""
        weights = s.weights_of(words)
        reached = {}
        for word, weight in zip(words, weights):
            for place, likeness in self._like_word(word).items():
                reached[place] = reached.get(place, 0) + likeness * weight
        enough = (lowest - 0.5) / 100 * sum(weights) - 1e-6
        found = {place for place, points in reached.items() if points >= enough}
        together = ''.join(words)
        if len(words) > 1 and len(together) >= 6:
            found.update(place for place, _ in self._holding(together))
        return found

    def _like_word(self, word):
        """How like [word] the likest word of each entry is, for those with one that is."""
        best = {}
        size, most = len(word), s.typos_allowed(word)
        for length, (held, places) in self._lengths.items():
            if length == size or (length > size and size >= 3):
                for at in _starts(held, word, length, 0, 0):
                    best[places[at // length]] = 1.0 if length == size else max(best.get(places[at // length], 0), 0.9)
            if abs(length - size) <= most and most:
                for at in {at for piece, start in _pieces(word, most)
                           for at in _starts(held, piece, length, start - most, start + most)}:
                    place = places[at // length]
                    if best.get(place, 0) < 1:
                        likeness = s.likeness(word, held[at:at + length])
                        if likeness > best.get(place, 0):
                            best[place] = likeness
        return best

    def _holding(self, together):
        """The entries with a word that has [together] anywhere in it."""
        for length, (held, places) in self._lengths.items():
            if length >= len(together):
                for at in _starts(held, together, length, 0, length):
                    yield places[at // length], at


def _starts(held, piece, length, first, last):
    """Where the words of [length] in [held] start that have [piece] beginning at their [first] to [last] letter."""
    last = min(last, length - len(piece))
    at = held.find(piece)
    while at >= 0:
        letter = at % length
        if first <= letter <= last:
            yield at - letter
        at = held.find(piece, at + 1)


def _pieces(word, most):
    """The pieces of [word], with where each starts, one of which any word within [most] typos of it has: each wrong letter
    spoils one, but for two letters swapped across a cut, so the pieces of [word] with those swapped are there too."""
    cuts = [round(len(word) * n / (most + 1)) for n in range(most + 2)]
    spellings = {word}
    for cut in cuts[1:-1]:
        spellings |= {w[:cut - 1] + w[cut] + w[cut - 1] + w[cut + 1:] for w in spellings}
    return {(w[a:b], a) for w in spellings for a, b in zip(cuts, cuts[1:])}
