//! Finding by words in a list of names: what the Library's find box keeps. `Find.kt` is the phone's copy, held to the
//! same cases (`tests/fixtures/find.json`), and `search` finds lines of subtitles by the same rules.
//!
//! As typed first: every word of the query, in any order, each anywhere in the name, whatever its case, accents or
//! lettering ("ecole" finds "École", "full" finds "𝗙𝘂𝗹𝗹"), and across what splits a word ("spiderman" finds
//! "Spider-Man"). Only when nothing in the whole list holds the words as typed are misspellings forgiven, and then only
//! the names nearest to them are kept: a search that finds something never has guesses mixed into it.
//!
//! How much is forgiven follows a word's length (`slips`), as short words are near too many others: none under four
//! letters, one from four, two from eight, and a wrong first letter counts as two, being rare. A slip is a letter wrong,
//! missing, added, or swapped with the next. Numbers are never guessed at ("2024" is not "2023"), nor are scripts
//! written without spaces, nor addresses. `docs/FIND.md` has what these were chosen from.

use std::ops::Range;

use serde::Serialize;
use unicode_normalization::char::{decompose_compatible, is_combining_mark};

/// The letters from which one slip is forgiven in a word, from which the word may be only the start of the one in the
/// name (typing not finished), and from which two are forgiven.
const ONE_SLIP: usize = 4;
const ONE_SLIP_UNFINISHED: usize = 5;
const TWO_SLIPS: usize = 8;
/// The letters a word needs to be found while it is still being typed across split words ("spiderm" in "Spider-Man");
/// a shorter one must end where a word does ("us" finds "U.S.", not "U Sand").
const JOINED: usize = 4;

/// `text` as it is searched: lower case, without accents, fancy lettering as plain ("𝗙𝘂𝗹𝗹", "ｆｕｌｌ"), letters some
/// languages write as two ("ß", "æ") as two, any space or line break as one space, and nothing that does not show.
pub fn fold(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    fold_into(text, &mut out, |_| {});
    out
}

/// Folds `text` onto `out`, calling `each` with the number of bytes each of its characters became.
pub(crate) fn fold_into(text: &str, out: &mut String, mut each: impl FnMut(usize)) {
    for c in text.chars() {
        let before = out.len();
        if c.is_ascii() && !c.is_ascii_whitespace() {
            out.push(c.to_ascii_lowercase());
        } else if c.is_whitespace() {
            out.push(' ');
        } else if !is_unseen(c) {
            // Lower case before taking apart and after: "𝗙" has no lower case until it is an "F".
            c.to_lowercase().for_each(|lower| {
                decompose_compatible(lower, |part| part.to_lowercase().for_each(|part| fold_letter(part, out)));
            });
        }
        each(out.len() - before);
    }
}

fn fold_letter(letter: char, out: &mut String) {
    match letter {
        'ß' => out.push_str("ss"),
        'æ' => out.push_str("ae"),
        'œ' => out.push_str("oe"),
        'ø' => out.push('o'),
        'đ' | 'ð' => out.push('d'),
        'ł' => out.push('l'),
        'ı' => out.push('i'),
        'þ' => out.push_str("th"),
        '\u{2018}' | '\u{2019}' | '\u{02bc}' => out.push('\''),
        _ if is_accent(letter) => {}
        _ => out.push(letter),
    }
}

/// An accent, as taking a letter apart leaves it (the "´" of "é"): the combining marks Latin, Greek and Cyrillic
/// letters are written with. Other scripts' marks (Devanagari's vowel signs) are part of the word, and stay.
fn is_accent(c: char) -> bool {
    matches!(c, '\u{300}'..='\u{36f}' | '\u{1ab0}'..='\u{1aff}' | '\u{1dc0}'..='\u{1dff}' | '\u{20d0}'..='\u{20ff}' | '\u{fe20}'..='\u{fe2f}')
}

/// Characters that show nothing, which copied titles are full of: joiners, direction marks, soft hyphens, and the
/// selectors that say how an emoji is drawn.
fn is_unseen(c: char) -> bool {
    matches!(c, '\u{ad}' | '\u{200b}'..='\u{200f}' | '\u{202a}'..='\u{202e}' | '\u{2060}'..='\u{2069}' | '\u{fe00}'..='\u{fe0f}' | '\u{feff}')
}

/// Whether `c` is part of a word: a letter, a digit, or a mark written on one.
fn in_word(c: char) -> bool {
    c.is_alphanumeric() || is_combining_mark(c)
}

/// Signs that mean something beside a word, so are looked for with it: "50%", "C++", "#shorts".
fn is_sign(c: char) -> bool {
    matches!(c, '%' | '#' | '+' | '$' | '€' | '£' | '¥' | '₹' | '@' | '&')
}

/// Scripts written without spaces between words, where a "word" is a whole phrase and one character is much of its
/// meaning: a different one is another word, not a slip.
fn is_unspaced(c: char) -> bool {
    matches!(c, '\u{e00}'..='\u{eff}' | '\u{1000}'..='\u{109f}' | '\u{1780}'..='\u{17ff}' | '\u{3040}'..='\u{30ff}' | '\u{3400}'..='\u{9fff}' | '\u{f900}'..='\u{faff}' | '\u{20000}'..='\u{3ffff}')
}

/// The words of a folded text, as byte ranges of it: runs of letters, digits and marks, an apostrophe inside a word
/// being part of it ("don't").
pub(crate) fn words_in(folded: &str) -> Vec<Range<usize>> {
    let mut words: Vec<Range<usize>> = Vec::new();
    let mut start = None;
    let mut last = 0;
    for (at, c) in folded.char_indices() {
        if in_word(c) {
            start.get_or_insert(at);
            last = at + c.len_utf8();
        } else if !(c == '\'' && start.is_some() && last == at) {
            words.extend(start.take().map(|from| from..last));
        }
    }
    words.extend(start.map(|from| from..last));
    words
}

/// Something in a list, ready to be searched: its names, and beside them what is only searched as typed (an address,
/// whose jumble of letters would be near anything).
pub struct Text {
    folded: String,
    /// How much of `folded` is names.
    names: usize,
}

impl Text {
    pub fn new(names: &[&str], also: &[&str]) -> Text {
        let mut folded = String::new();
        // A line each: a break ends a word whatever comes next, and folding leaves none in a name.
        let mut add = |parts: &[&str]| {
            for part in parts {
                if !folded.is_empty() {
                    folded.push('\n');
                }
                fold_into(part, &mut folded, |_| {});
            }
            folded.len()
        };
        let names = add(names);
        add(also);
        Text { folded, names }
    }
}

/// One word looked for.
#[derive(Debug)]
struct Word {
    /// As typed, folded, without the punctuation at its ends.
    typed: String,
    /// Its letters and digits alone: "spider-man" is "spiderman", "#shorts" is "shorts".
    bare: Vec<char>,
    /// The same as one string; None for digits split by a point or colon, another number without it ("3.5" is not "35").
    plain: Option<String>,
    /// Whether it is also found across split words: not with a sign in it, which bare letters would lose ("R&B"), nor
    /// with digits split by a point or colon ("3.5" is not "35").
    joins: bool,
    slips: usize,
}

impl Word {
    /// None when it holds no letter or digit.
    fn new(typed: &str) -> Option<Word> {
        let typed = typed.trim_matches(|c| !in_word(c) && !is_sign(c));
        let bare: Vec<char> = typed.chars().filter(|c| in_word(*c)).collect();
        if bare.is_empty() {
            return None;
        }
        let letters: Vec<char> = typed.chars().collect();
        let split_number = letters.windows(3).any(|w| w[0].is_numeric() && !in_word(w[1]) && w[2].is_numeric());
        let joins = !split_number && !typed.contains(is_sign);
        let slips = slips(typed, &bare);
        Some(Word {
            typed: typed.to_string(),
            plain: (!split_number).then(|| bare.iter().collect()),
            bare,
            joins,
            slips,
        })
    }

    /// Whether `folded`, whose words are `words`, holds it as typed.
    fn is_in(&self, folded: &str, words: impl FnOnce() -> Vec<Range<usize>>) -> bool {
        folded.contains(&self.typed) || (self.joins && self.is_across(folded, &words()).is_some())
    }

    /// The places in `text`, of any length, where it may run across split words: each worth looking at the line it is in
    /// (`is_in`). Every place it does is among them; told without taking `text` apart into words, to be quick.
    fn may_run_across<'a>(&'a self, text: &'a str) -> impl Iterator<Item = usize> + 'a {
        let runs_from = |at: usize| {
            let mut left = self.bare.iter();
            for c in text[at..].chars().filter(|c| in_word(*c) || *c == '\n') {
                match left.next() {
                    None => break,
                    Some(letter) if *letter != c => return false,
                    Some(_) => {}
                }
            }
            left.next().is_none()
        };
        text.match_indices(self.bare[0])
            .map(|(at, _)| at)
            .filter(move |at| self.joins && !text[..*at].ends_with(in_word) && runs_from(*at))
    }

    /// The words of `folded` it runs across, from the start of the first: "spiderman" across "Spider-Man".
    fn is_across(&self, folded: &str, words: &[Range<usize>]) -> Option<Range<usize>> {
        let ends_anywhere = self.bare.len() >= JOINED;
        (0..words.len()).find_map(|first| {
            let mut left = self.bare.as_slice();
            for (i, word) in words[first..].iter().enumerate() {
                // Another name, or a number going on into the next ("35" is not "3.5").
                if i > 0 {
                    let before = &folded[..word.start];
                    let between = &folded[words[first + i - 1].end..word.start];
                    let split_number = folded[word.clone()].starts_with(char::is_numeric)
                        && before[..before.len() - between.len()].ends_with(char::is_numeric);
                    if between.contains('\n') || split_number {
                        return None;
                    }
                }
                let mut letters = folded[word.clone()].chars().filter(|c| *c != '\'');
                loop {
                    match (left.first(), letters.next()) {
                        (None, None) => return Some(first..first + i + 1),
                        (None, Some(_)) => return ends_anywhere.then_some(first..first + i + 1),
                        (Some(_), None) => break,
                        (Some(a), Some(b)) if *a == b => left = &left[1..],
                        _ => return None,
                    }
                }
            }
            None
        })
    }

    /// Where `folded`, whose words are `words`, holds it, its signs and punctuation let go.
    fn held(&self, folded: &str, words: &[Range<usize>]) -> Option<Range<usize>> {
        let find = |word: &str| folded.find(word).map(|at| at..at + word.len());
        find(&self.typed).or_else(|| find(self.plain.as_deref()?)).or_else(|| {
            let across = self.joins.then(|| self.is_across(folded, words)).flatten()?;
            Some(words[across.start].start..words[across.end - 1].end)
        })
    }

    /// The nearest to it of `words`, the words of `folded`, slips forgiven: how far, and where.
    fn nearest(&self, folded: &str, words: &[Range<usize>]) -> Option<(usize, Range<usize>)> {
        if self.slips == 0 {
            return None;
        }
        let mut best: Option<(usize, Range<usize>)> = None;
        let mut meet = |at: Range<usize>| {
            if let Some(far) = self.far(&folded[at.clone()]) {
                if best.as_ref().is_none_or(|(least, _)| far < *least) {
                    best = Some((far, at));
                }
            }
        };
        for (i, at) in words.iter().enumerate() {
            meet(at.clone());
            // It with the next as one ("spidrman" is near "Spider-Man"), and what follows an apostrophe in it ("ecolle"
            // is near "l'école").
            if let Some(next) = words.get(i + 1).filter(|next| !folded[at.end..next.start].contains('\n')) {
                meet(at.start..next.end);
            }
            for (apostrophe, _) in folded[at.clone()].match_indices('\'') {
                meet(at.start + apostrophe + 1..at.end);
            }
        }
        best
    }

    /// How far it is from `met`, a word (or two together) of a text. Nearly every word is told apart by being too short
    /// or by its first letters, which is quick; the slips are counted for the few left.
    fn far(&self, met: &str) -> Option<usize> {
        if met.len() + self.slips < self.bare.len() {
            return None;
        }
        let letters = || met.chars().filter(|c| in_word(*c));
        let (first, second) = (letters().next(), letters().nth(1));
        let (a, b) = (Some(self.bare[0]), self.bare.get(1).copied());
        // A wrong first letter is the only slip, so what follows it is right: one changed, put in, or left out.
        if first == a || self.slips > 1 && (second == b || second == a || first == b) {
            self.distance(&letters().collect::<Vec<char>>())
        } else {
            None
        }
    }

    /// How far it is from `word`, or from the start of it: twice the slips, and one more for only the start, so of two
    /// as near the whole word is nearer. None when it takes more slips than it is forgiven.
    fn distance(&self, word: &[char]) -> Option<usize> {
        let first = word.first()?;
        let forgiven = self.slips.checked_sub(usize::from(*first != self.bare[0]))?;
        if forgiven == 0 {
            return None;
        }
        let (whole, start) = slips_between(&self.bare, word, forgiven)?;
        let wrong_first = self.slips - forgiven;
        let unfinished = (self.bare.len() >= ONE_SLIP_UNFINISHED).then_some(start);
        let far = |slips: Option<usize>| slips.filter(|n| *n <= forgiven).map(|n| (n + wrong_first) * 2);
        far(whole).into_iter().chain(far(unfinished).map(|n| n + 1)).min()
    }
}

/// How many slips are forgiven in a word.
fn slips(typed: &str, bare: &[char]) -> usize {
    if typed.contains(['/', ':']) || bare.iter().any(|c| c.is_numeric() || is_unspaced(*c)) {
        return 0;
    }
    match bare.len() {
        TWO_SLIPS.. => 2,
        ONE_SLIP.. => 1,
        _ => 0,
    }
}

/// The slips between `typed` and `word`, and between `typed` and the nearest start of `word`: letters changed, left
/// out, put in, or swapped with the next. None once both are past `most`, and for the whole word when it is too long.
fn slips_between(typed: &[char], word: &[char], most: usize) -> Option<(Option<usize>, usize)> {
    if typed.len() > word.len() + most {
        return None;
    }
    // Letters past this are too many put in, for the whole word; only its start is still in play.
    let reach = word.len().min(typed.len() + most);
    let mut before = vec![0; reach + 1];
    let mut above: Vec<usize> = (0..=reach).collect();
    let mut row = vec![0; reach + 1];
    for (i, a) in typed.iter().enumerate() {
        row[0] = i + 1;
        for (j, b) in word[..reach].iter().enumerate() {
            let mut least = (above[j] + usize::from(a != b)).min(above[j + 1] + 1).min(row[j] + 1);
            if i > 0 && j > 0 && *a == word[j - 1] && typed[i - 1] == *b {
                least = least.min(before[j - 1] + 1);
            }
            row[j + 1] = least;
        }
        if row.iter().all(|slips| *slips > most) {
            return None;
        }
        std::mem::swap(&mut before, &mut above);
        std::mem::swap(&mut above, &mut row);
    }
    let whole = (reach == word.len()).then(|| above[reach]);
    above.iter().min().map(|start| (whole, *start))
}

/// What is looked for, taken apart once for a whole list.
#[derive(Debug)]
pub struct Query {
    /// Each word once, longest first.
    words: Vec<Word>,
    /// The query as typed when it has no words at all ("😂"): looked for as it is.
    signs: String,
}

impl Query {
    pub fn new(typed: &str) -> Query {
        let folded = fold(typed);
        let mut words: Vec<Word> = Vec::new();
        for word in folded.split(' ').filter_map(Word::new) {
            if !words.iter().any(|w| w.typed == word.typed) {
                words.push(word);
            }
        }
        words.sort_by_key(|w| std::cmp::Reverse(w.typed.len()));
        let signs = if words.is_empty() { folded.trim().to_string() } else { String::new() };
        Query { words, signs }
    }

    /// Whether `text` holds every word as typed. Everything holds an empty query.
    pub fn is_in(&self, text: &Text) -> bool {
        self.is_in_folded(&text.folded)
    }

    pub(crate) fn is_in_folded(&self, folded: &str) -> bool {
        folded.contains(&self.signs) && self.words.iter().all(|word| word.is_in(folded, || words_in(folded)))
    }

    /// The places in `text`, many lines folded, whose lines may hold every word as typed (`is_in_folded` tells): where
    /// the longest word is, in order. None for a query with no words.
    pub(crate) fn places_to_look(&self, text: &str) -> Vec<usize> {
        let Some(longest) = self.words.first() else { return Vec::new() };
        let mut places: Vec<usize> = text.match_indices(&longest.typed).map(|(at, _)| at).collect();
        places.extend(longest.may_run_across(text));
        places.sort_unstable();
        places
    }

    /// Where `folded`, which holds every word as typed, holds them, as byte ranges.
    pub(crate) fn places_in(&self, folded: &str) -> Vec<Range<usize>> {
        let mut at = Vec::new();
        for word in &self.words {
            let before = at.len();
            at.extend(folded.match_indices(&word.typed).map(|(at, met)| at..at + met.len()));
            if at.len() == before {
                at.extend(word.held(folded, &words_in(folded)));
            }
        }
        at
    }

    /// How near `folded` is, misspellings forgiven; None when some word is not in it even so, or when the query has no
    /// words.
    pub(crate) fn near(&self, folded: &str) -> Option<Near> {
        if self.words.is_empty() {
            return None;
        }
        let words = words_in(folded);
        let mut near = Near { far: 0, at: Vec::new() };
        for word in &self.words {
            let (far, at) = word.held(folded, &words).map(|at| (0, at)).or_else(|| word.nearest(folded, &words))?;
            near.far += far;
            near.at.push(at);
        }
        Some(near)
    }
}

/// What of a text is near a query: how far in all, and where, as byte ranges of the folded text.
pub(crate) struct Near {
    pub far: usize,
    pub at: Vec<Range<usize>>,
}

/// What a list keeps for a query: which of it, and whether those hold the words as typed or are only the nearest.
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize)]
pub struct Kept {
    /// Places in the list, in its order.
    pub at: Vec<usize>,
    pub closest: bool,
}

/// What of `texts` to keep for `query`: all that hold every word as typed; when none does, the nearest.
pub fn keep(query: &Query, texts: &[Text]) -> Kept {
    let at: Vec<usize> = (0..texts.len()).filter(|i| query.is_in(&texts[*i])).collect();
    if !at.is_empty() {
        return Kept { at, closest: false };
    }
    let far: Vec<Option<usize>> = texts.iter().map(|t| query.near(&t.folded[..t.names]).map(|near| near.far)).collect();
    let least = far.iter().flatten().min().copied();
    let at: Vec<usize> = (0..texts.len()).filter(|i| far[*i].is_some() && far[*i] == least).collect();
    Kept { closest: !at.is_empty(), at }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[derive(serde::Deserialize)]
    struct Cases {
        fold: Vec<Folded>,
        lists: Vec<List>,
    }

    #[derive(serde::Deserialize)]
    struct Folded {
        name: String,
        text: String,
        folded: String,
    }

    #[derive(serde::Deserialize)]
    struct List {
        name: String,
        query: String,
        items: Vec<String>,
        #[serde(default)]
        also: Vec<String>,
        kept: Vec<usize>,
        closest: bool,
    }

    fn cases() -> Cases {
        serde_json::from_str(include_str!("../tests/fixtures/find.json")).unwrap()
    }

    #[test]
    fn text_folds_as_the_shared_cases_say() {
        for case in cases().fold {
            assert_eq!(fold(&case.text), case.folded, "{}", case.name);
        }
    }

    #[test]
    fn lists_keep_what_the_shared_cases_say() {
        let mut wrong = Vec::new();
        for case in cases().lists {
            let texts: Vec<Text> = case
                .items
                .iter()
                .enumerate()
                .map(|(i, item)| {
                    Text::new(&[item], &case.also.get(i).map(String::as_str).into_iter().collect::<Vec<_>>())
                })
                .collect();
            let kept = keep(&Query::new(&case.query), &texts);
            if (&kept.at, kept.closest) != (&case.kept, case.closest) {
                wrong.push(format!("{}: {kept:?}, not {:?}", case.name, case.kept));
            }
        }
        assert!(wrong.is_empty(), "{wrong:#?}");
    }

    #[test]
    fn a_query_is_its_words_each_once_longest_first() {
        let words = |typed: &str| Query::new(typed).words.into_iter().map(|w| w.typed).collect::<Vec<_>>();
        assert_eq!(words("  the Walk, the PARK!  "), ["walk", "park", "the"]);
        assert_eq!(words("¿Qué?"), ["que"]);
        assert_eq!(words("salt & pepper"), ["pepper", "salt"]);
        assert!(words(" ... ").is_empty());
    }

    #[test]
    fn words_do_not_run_from_one_name_into_the_next() {
        let texts = [Text::new(&["Spider", "Man alive.mp4"], &[])];
        assert_eq!(keep(&Query::new("spiderman"), &texts), Kept::default());
        // Nor with a slip.
        assert_eq!(keep(&Query::new("spidrman"), &texts), Kept::default());
        assert_eq!(keep(&Query::new("alive spider"), &texts).at, [0]);
    }

    #[test]
    fn slips_are_counted_for_the_whole_word_and_for_the_start_of_it() {
        let count = |a: &str, b: &str, most| {
            slips_between(&a.chars().collect::<Vec<_>>(), &b.chars().collect::<Vec<_>>(), most)
        };
        assert_eq!(count("madison", "madison", 2), Some((Some(0), 0)));
        assert_eq!(count("medison", "madison", 2), Some((Some(1), 1)));
        assert_eq!(count("mdaison", "madison", 2), Some((Some(1), 1)));
        assert_eq!(count("madi", "madison", 2).unwrap().1, 0);
        assert_eq!(count("madisonn", "madison", 2), Some((Some(1), 1)));
        assert_eq!(count("xyz", "madison", 2), None);
        assert_eq!(count("madisonville", "madison", 2), None);
        // Many letters later, only the start can still be near.
        assert_eq!(count("photo", "photosynthesis", 1), Some((None, 0)));
    }
}
