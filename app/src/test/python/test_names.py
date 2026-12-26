"""`Names` picks what is worth scoring among thousands of names: never leaving out one `search.score` would have found."""
import random

from chaya_engine import search
from chaya_engine.names import Names


def picked(texts, typed):
    return Names([(text,) for text in texts]).like(search.words_of(typed), search.LOWEST_SCORE)


def test_every_name_that_scores_enough_is_picked():
    # Few letters, so that words are often nearly alike; the typos of a search are made of them too
    chance, enough, passed = random.Random(8), 0, 0
    for _ in range(1500):
        def word():
            return ''.join(chance.choice('abc') for _ in range(chance.randint(1, 9)))
        texts = [' '.join(word() for _ in range(chance.randint(1, 3))) for _ in range(25)]
        typed = [word() for _ in range(chance.randint(1, 3))]
        wanted = {n for n, text in enumerate(texts) if search.score(typed, text) >= search.LOWEST_SCORE}
        found = Names([(text,) for text in texts]).like(typed, search.LOWEST_SCORE)
        assert wanted <= found, (typed, [texts[n] for n in wanted - found])
        enough, passed = enough + len(wanted), passed + len(found)
    assert enough > 1000 and passed < 2 * enough, 'many to find, and few picked for nothing'


def test_each_way_a_name_may_be_typed_is_picked():
    texts = ['Big.Buck.Bunny.4K.mkv', 'BigBuckBunny.avi', 'bigbuckbunny512kb', 'Apollo 13', 'पुराने हिन्दी गाने', 'Amélie Poulain']
    assert picked(texts, 'big buck buny') >= {0, 1}
    assert picked(texts, 'big buck bunny') == {0, 1, 2}
    assert picked(texts, 'bigbuck bunny') == {0, 1, 2}
    assert picked(texts, 'apollo 11') <= {3}
    assert picked(texts, 'हिन्दी गाने') == {4}
    assert picked(texts, 'amelei') == {5}, 'two letters swapped'
    assert picked(texts, 'zebra') == picked([], 'zebra') == set()


def test_any_of_an_entrys_texts_may_answer():
    names = Names([('Moon', 'films/garden'), ('Sun', 'sun')])
    assert names.like(['garden'], 60) == {0}
    assert names.like(['sun'], 60) == {1}
