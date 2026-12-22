//! Subtitle lines that follow the speech, from the words whisper.cpp heard and when each was said: whisper.cpp's own
//! segments run to fifteen seconds and two hundred characters, more than anyone reads in one go. The rules are
//! Vimpo's (docs/vimpo-reference.md §4). What was said is first cut where a sentence ends and at clear pauses;
//! whatever is still longer than five seconds or about forty characters is cut again at its best gap between two
//! words, and the halves again, until every line fits. A gap scores higher after a comma, at a longer pause, before a
//! word that starts a clause ("and", "but", "because") or a preposition, and when it leaves the halves alike; lower
//! after a word that leads into the next ("the", "of", "to"), between an adjective and its noun, and when it leaves a
//! half too short. A piece too small to read on its own joins a neighbour. Each line shows 0.2 s before its first
//! word and stays 0.3 s after its last, and at least a second where there is room.
//!
//! The word lists are English's first, then those of other languages Chaya's people use, including Chinese and
//! Japanese (with a two-token window for multi-character words split across whisper.cpp's BPE tokens).

use crate::subtitles::Line;

use super::whisper::{is_marker, Segment, Transcript, Word};

/// A line longer than this is cut, unless it is one word.
const MOST_CHARS: usize = 44;
/// A CJK line longer than this is cut, unless it is one word.
const MOST_CHARS_CJK: usize = 20;
/// Milliseconds. A line said over longer than this is cut, unless it is one word.
const LONGEST: u64 = 5_000;
/// A pause this long between two words ends a line, unless the word before leads into the next ("of", "the"): then
/// only a pause twice as long does.
const CLEAR_PAUSE: u64 = 700;
/// A half shorter than this scores low: a line of two words flashes by.
const TOO_SHORT: usize = 12;
const TOO_SHORT_CJK: usize = 5;
/// A piece this short, or said this quickly, joins a neighbour when the two fit on one line.
const TINY_CHARS: usize = 10;
const TINY_CHARS_CJK: usize = 4;
const TINY_TIME: u64 = 600;
/// How much earlier than its first word a line shows, and how much longer than its last it stays.
const EARLY: u64 = 200;
const LATE: u64 = 300;
/// A line stays on screen at least this long, where the next one leaves room.
const SHORTEST_SHOWN: u64 = 1_000;

/// Whether `language` is written without spaces between words.
pub(super) fn is_unspaced(language: &str) -> bool {
    matches!(language, "zh" | "ja" | "th" | "lo" | "my" | "km" | "yue" | "bo")
}

/// Whether `c` opens a bracket or quotation that belongs with the token after it, not the one before.
pub(super) fn is_opening_punct(c: char) -> bool {
    matches!(c, '(' | '[' | '{' | '（' | '【' | '《' | '「' | '『' | '“' | '‘' | '‹' | '«')
}

/// Whether `c` is a Unicode combining mark (General Category `Mn`, `Mc`, or `Me`) that must stay attached to its base
/// character, including `ccc == 0` marks such as Thai `U+0E31` and `U+0E35`.
pub(super) fn is_combining_mark(c: char) -> bool {
    if c < '\u{0300}' {
        return false;
    }
    COMBINING_MARK_RANGES
        .binary_search_by(|&(start, end)| {
            if c < start {
                std::cmp::Ordering::Greater
            } else if c > end {
                std::cmp::Ordering::Less
            } else {
                std::cmp::Ordering::Equal
            }
        })
        .is_ok()
}

/// Inclusive ranges of Unicode General Category `Mn`, `Mc`, and `Me` code points (Unicode 15.0).
const COMBINING_MARK_RANGES: &[(char, char)] = &[
    ('\u{0300}', '\u{036F}'),
    ('\u{0483}', '\u{0489}'),
    ('\u{0591}', '\u{05BD}'),
    ('\u{05BF}', '\u{05BF}'),
    ('\u{05C1}', '\u{05C2}'),
    ('\u{05C4}', '\u{05C5}'),
    ('\u{05C7}', '\u{05C7}'),
    ('\u{0610}', '\u{061A}'),
    ('\u{064B}', '\u{065F}'),
    ('\u{0670}', '\u{0670}'),
    ('\u{06D6}', '\u{06DC}'),
    ('\u{06DF}', '\u{06E4}'),
    ('\u{06E7}', '\u{06E8}'),
    ('\u{06EA}', '\u{06ED}'),
    ('\u{0711}', '\u{0711}'),
    ('\u{0730}', '\u{074A}'),
    ('\u{07A6}', '\u{07B0}'),
    ('\u{07EB}', '\u{07F3}'),
    ('\u{07FD}', '\u{07FD}'),
    ('\u{0816}', '\u{0819}'),
    ('\u{081B}', '\u{0823}'),
    ('\u{0825}', '\u{0827}'),
    ('\u{0829}', '\u{082D}'),
    ('\u{0859}', '\u{085B}'),
    ('\u{0898}', '\u{089F}'),
    ('\u{08CA}', '\u{08E1}'),
    ('\u{08E3}', '\u{0903}'),
    ('\u{093A}', '\u{093C}'),
    ('\u{093E}', '\u{094F}'),
    ('\u{0951}', '\u{0957}'),
    ('\u{0962}', '\u{0963}'),
    ('\u{0981}', '\u{0983}'),
    ('\u{09BC}', '\u{09BC}'),
    ('\u{09BE}', '\u{09C4}'),
    ('\u{09C7}', '\u{09C8}'),
    ('\u{09CB}', '\u{09CD}'),
    ('\u{09D7}', '\u{09D7}'),
    ('\u{09E2}', '\u{09E3}'),
    ('\u{09FE}', '\u{09FE}'),
    ('\u{0A01}', '\u{0A03}'),
    ('\u{0A3C}', '\u{0A3C}'),
    ('\u{0A3E}', '\u{0A42}'),
    ('\u{0A47}', '\u{0A48}'),
    ('\u{0A4B}', '\u{0A4D}'),
    ('\u{0A51}', '\u{0A51}'),
    ('\u{0A70}', '\u{0A71}'),
    ('\u{0A75}', '\u{0A75}'),
    ('\u{0A81}', '\u{0A83}'),
    ('\u{0ABC}', '\u{0ABC}'),
    ('\u{0ABE}', '\u{0AC5}'),
    ('\u{0AC7}', '\u{0AC9}'),
    ('\u{0ACB}', '\u{0ACD}'),
    ('\u{0AE2}', '\u{0AE3}'),
    ('\u{0AFA}', '\u{0AFF}'),
    ('\u{0B01}', '\u{0B03}'),
    ('\u{0B3C}', '\u{0B3C}'),
    ('\u{0B3E}', '\u{0B44}'),
    ('\u{0B47}', '\u{0B48}'),
    ('\u{0B4B}', '\u{0B4D}'),
    ('\u{0B55}', '\u{0B57}'),
    ('\u{0B62}', '\u{0B63}'),
    ('\u{0B82}', '\u{0B82}'),
    ('\u{0BBE}', '\u{0BC2}'),
    ('\u{0BC6}', '\u{0BC8}'),
    ('\u{0BCA}', '\u{0BCD}'),
    ('\u{0BD7}', '\u{0BD7}'),
    ('\u{0C00}', '\u{0C04}'),
    ('\u{0C3C}', '\u{0C3C}'),
    ('\u{0C3E}', '\u{0C44}'),
    ('\u{0C46}', '\u{0C48}'),
    ('\u{0C4A}', '\u{0C4D}'),
    ('\u{0C55}', '\u{0C56}'),
    ('\u{0C62}', '\u{0C63}'),
    ('\u{0C81}', '\u{0C83}'),
    ('\u{0CBC}', '\u{0CBC}'),
    ('\u{0CBE}', '\u{0CC4}'),
    ('\u{0CC6}', '\u{0CC8}'),
    ('\u{0CCA}', '\u{0CCD}'),
    ('\u{0CD5}', '\u{0CD6}'),
    ('\u{0CE2}', '\u{0CE3}'),
    ('\u{0CF3}', '\u{0CF3}'),
    ('\u{0D00}', '\u{0D03}'),
    ('\u{0D3B}', '\u{0D3C}'),
    ('\u{0D3E}', '\u{0D44}'),
    ('\u{0D46}', '\u{0D48}'),
    ('\u{0D4A}', '\u{0D4D}'),
    ('\u{0D57}', '\u{0D57}'),
    ('\u{0D62}', '\u{0D63}'),
    ('\u{0D81}', '\u{0D83}'),
    ('\u{0DCA}', '\u{0DCA}'),
    ('\u{0DCF}', '\u{0DD4}'),
    ('\u{0DD6}', '\u{0DD6}'),
    ('\u{0DD8}', '\u{0DDF}'),
    ('\u{0DF2}', '\u{0DF3}'),
    ('\u{0E31}', '\u{0E31}'),
    ('\u{0E34}', '\u{0E3A}'),
    ('\u{0E47}', '\u{0E4E}'),
    ('\u{0EB1}', '\u{0EB1}'),
    ('\u{0EB4}', '\u{0EBC}'),
    ('\u{0EC8}', '\u{0ECE}'),
    ('\u{0F18}', '\u{0F19}'),
    ('\u{0F35}', '\u{0F35}'),
    ('\u{0F37}', '\u{0F37}'),
    ('\u{0F39}', '\u{0F39}'),
    ('\u{0F3E}', '\u{0F3F}'),
    ('\u{0F71}', '\u{0F84}'),
    ('\u{0F86}', '\u{0F87}'),
    ('\u{0F8D}', '\u{0F97}'),
    ('\u{0F99}', '\u{0FBC}'),
    ('\u{0FC6}', '\u{0FC6}'),
    ('\u{102B}', '\u{103E}'),
    ('\u{1056}', '\u{1059}'),
    ('\u{105E}', '\u{1060}'),
    ('\u{1062}', '\u{1064}'),
    ('\u{1067}', '\u{106D}'),
    ('\u{1071}', '\u{1074}'),
    ('\u{1082}', '\u{108D}'),
    ('\u{108F}', '\u{108F}'),
    ('\u{109A}', '\u{109D}'),
    ('\u{135D}', '\u{135F}'),
    ('\u{1712}', '\u{1715}'),
    ('\u{1732}', '\u{1734}'),
    ('\u{1752}', '\u{1753}'),
    ('\u{1772}', '\u{1773}'),
    ('\u{17B4}', '\u{17D3}'),
    ('\u{17DD}', '\u{17DD}'),
    ('\u{180B}', '\u{180D}'),
    ('\u{180F}', '\u{180F}'),
    ('\u{1885}', '\u{1886}'),
    ('\u{18A9}', '\u{18A9}'),
    ('\u{1920}', '\u{192B}'),
    ('\u{1930}', '\u{193B}'),
    ('\u{1A17}', '\u{1A1B}'),
    ('\u{1A55}', '\u{1A5E}'),
    ('\u{1A60}', '\u{1A7C}'),
    ('\u{1A7F}', '\u{1A7F}'),
    ('\u{1AB0}', '\u{1ACE}'),
    ('\u{1B00}', '\u{1B04}'),
    ('\u{1B34}', '\u{1B44}'),
    ('\u{1B6B}', '\u{1B73}'),
    ('\u{1B80}', '\u{1B82}'),
    ('\u{1BA1}', '\u{1BAD}'),
    ('\u{1BE6}', '\u{1BF3}'),
    ('\u{1C24}', '\u{1C37}'),
    ('\u{1CD0}', '\u{1CD2}'),
    ('\u{1CD4}', '\u{1CE8}'),
    ('\u{1CED}', '\u{1CED}'),
    ('\u{1CF4}', '\u{1CF4}'),
    ('\u{1CF7}', '\u{1CF9}'),
    ('\u{1DC0}', '\u{1DFF}'),
    ('\u{20D0}', '\u{20F0}'),
    ('\u{2CEF}', '\u{2CF1}'),
    ('\u{2D7F}', '\u{2D7F}'),
    ('\u{2DE0}', '\u{2DFF}'),
    ('\u{302A}', '\u{302F}'),
    ('\u{3099}', '\u{309A}'),
    ('\u{A66F}', '\u{A672}'),
    ('\u{A674}', '\u{A67D}'),
    ('\u{A69E}', '\u{A69F}'),
    ('\u{A6F0}', '\u{A6F1}'),
    ('\u{A802}', '\u{A802}'),
    ('\u{A806}', '\u{A806}'),
    ('\u{A80B}', '\u{A80B}'),
    ('\u{A823}', '\u{A827}'),
    ('\u{A82C}', '\u{A82C}'),
    ('\u{A880}', '\u{A881}'),
    ('\u{A8B4}', '\u{A8C5}'),
    ('\u{A8E0}', '\u{A8F1}'),
    ('\u{A8FF}', '\u{A8FF}'),
    ('\u{A926}', '\u{A92D}'),
    ('\u{A947}', '\u{A953}'),
    ('\u{A980}', '\u{A983}'),
    ('\u{A9B3}', '\u{A9C0}'),
    ('\u{A9E5}', '\u{A9E5}'),
    ('\u{AA29}', '\u{AA36}'),
    ('\u{AA43}', '\u{AA43}'),
    ('\u{AA4C}', '\u{AA4D}'),
    ('\u{AA7B}', '\u{AA7D}'),
    ('\u{AAB0}', '\u{AAB0}'),
    ('\u{AAB2}', '\u{AAB4}'),
    ('\u{AAB7}', '\u{AAB8}'),
    ('\u{AABE}', '\u{AABF}'),
    ('\u{AAC1}', '\u{AAC1}'),
    ('\u{AAEB}', '\u{AAEF}'),
    ('\u{AAF5}', '\u{AAF6}'),
    ('\u{ABE3}', '\u{ABEA}'),
    ('\u{ABEC}', '\u{ABED}'),
    ('\u{FB1E}', '\u{FB1E}'),
    ('\u{FE00}', '\u{FE0F}'),
    ('\u{FE20}', '\u{FE2F}'),
    ('\u{101FD}', '\u{101FD}'),
    ('\u{102E0}', '\u{102E0}'),
    ('\u{10376}', '\u{1037A}'),
    ('\u{10A01}', '\u{10A03}'),
    ('\u{10A05}', '\u{10A06}'),
    ('\u{10A0C}', '\u{10A0F}'),
    ('\u{10A38}', '\u{10A3A}'),
    ('\u{10A3F}', '\u{10A3F}'),
    ('\u{10AE5}', '\u{10AE6}'),
    ('\u{10D24}', '\u{10D27}'),
    ('\u{10EAB}', '\u{10EAC}'),
    ('\u{10EFD}', '\u{10EFF}'),
    ('\u{10F46}', '\u{10F50}'),
    ('\u{10F82}', '\u{10F85}'),
    ('\u{11000}', '\u{11002}'),
    ('\u{11038}', '\u{11046}'),
    ('\u{11070}', '\u{11070}'),
    ('\u{11073}', '\u{11074}'),
    ('\u{1107F}', '\u{11082}'),
    ('\u{110B0}', '\u{110BA}'),
    ('\u{110C2}', '\u{110C2}'),
    ('\u{11100}', '\u{11102}'),
    ('\u{11127}', '\u{11134}'),
    ('\u{11145}', '\u{11146}'),
    ('\u{11173}', '\u{11173}'),
    ('\u{11180}', '\u{11182}'),
    ('\u{111B3}', '\u{111C0}'),
    ('\u{111C9}', '\u{111CC}'),
    ('\u{111CE}', '\u{111CF}'),
    ('\u{1122C}', '\u{11237}'),
    ('\u{1123E}', '\u{1123E}'),
    ('\u{11241}', '\u{11241}'),
    ('\u{112DF}', '\u{112EA}'),
    ('\u{11300}', '\u{11303}'),
    ('\u{1133B}', '\u{1133C}'),
    ('\u{1133E}', '\u{11344}'),
    ('\u{11347}', '\u{11348}'),
    ('\u{1134B}', '\u{1134D}'),
    ('\u{11357}', '\u{11357}'),
    ('\u{11362}', '\u{11363}'),
    ('\u{11366}', '\u{1136C}'),
    ('\u{11370}', '\u{11374}'),
    ('\u{11435}', '\u{11446}'),
    ('\u{1145E}', '\u{1145E}'),
    ('\u{114B0}', '\u{114C3}'),
    ('\u{115AF}', '\u{115B5}'),
    ('\u{115B8}', '\u{115C0}'),
    ('\u{115DC}', '\u{115DD}'),
    ('\u{11630}', '\u{11640}'),
    ('\u{116AB}', '\u{116B7}'),
    ('\u{1171D}', '\u{1172B}'),
    ('\u{1182C}', '\u{1183A}'),
    ('\u{11930}', '\u{11935}'),
    ('\u{11937}', '\u{11938}'),
    ('\u{1193B}', '\u{1193E}'),
    ('\u{11940}', '\u{11940}'),
    ('\u{11942}', '\u{11943}'),
    ('\u{119D1}', '\u{119D7}'),
    ('\u{119DA}', '\u{119E0}'),
    ('\u{119E4}', '\u{119E4}'),
    ('\u{11A01}', '\u{11A0A}'),
    ('\u{11A33}', '\u{11A39}'),
    ('\u{11A3B}', '\u{11A3E}'),
    ('\u{11A47}', '\u{11A47}'),
    ('\u{11A51}', '\u{11A5B}'),
    ('\u{11A8A}', '\u{11A99}'),
    ('\u{11C2F}', '\u{11C36}'),
    ('\u{11C38}', '\u{11C3F}'),
    ('\u{11C92}', '\u{11CA7}'),
    ('\u{11CA9}', '\u{11CB6}'),
    ('\u{11D31}', '\u{11D36}'),
    ('\u{11D3A}', '\u{11D3A}'),
    ('\u{11D3C}', '\u{11D3D}'),
    ('\u{11D3F}', '\u{11D45}'),
    ('\u{11D47}', '\u{11D47}'),
    ('\u{11D8A}', '\u{11D8E}'),
    ('\u{11D90}', '\u{11D91}'),
    ('\u{11D93}', '\u{11D97}'),
    ('\u{11EF3}', '\u{11EF6}'),
    ('\u{11F00}', '\u{11F01}'),
    ('\u{11F03}', '\u{11F03}'),
    ('\u{11F34}', '\u{11F3A}'),
    ('\u{11F3E}', '\u{11F42}'),
    ('\u{13440}', '\u{13440}'),
    ('\u{13447}', '\u{13455}'),
    ('\u{16AF0}', '\u{16AF4}'),
    ('\u{16B30}', '\u{16B36}'),
    ('\u{16F4F}', '\u{16F4F}'),
    ('\u{16F51}', '\u{16F87}'),
    ('\u{16F8F}', '\u{16F92}'),
    ('\u{16FE4}', '\u{16FE4}'),
    ('\u{16FF0}', '\u{16FF1}'),
    ('\u{1BC9D}', '\u{1BC9E}'),
    ('\u{1CF00}', '\u{1CF2D}'),
    ('\u{1CF30}', '\u{1CF46}'),
    ('\u{1D165}', '\u{1D169}'),
    ('\u{1D16D}', '\u{1D172}'),
    ('\u{1D17B}', '\u{1D182}'),
    ('\u{1D185}', '\u{1D18B}'),
    ('\u{1D1AA}', '\u{1D1AD}'),
    ('\u{1D242}', '\u{1D244}'),
    ('\u{1DA00}', '\u{1DA36}'),
    ('\u{1DA3B}', '\u{1DA6C}'),
    ('\u{1DA75}', '\u{1DA75}'),
    ('\u{1DA84}', '\u{1DA84}'),
    ('\u{1DA9B}', '\u{1DA9F}'),
    ('\u{1DAA1}', '\u{1DAAF}'),
    ('\u{1E000}', '\u{1E006}'),
    ('\u{1E008}', '\u{1E018}'),
    ('\u{1E01B}', '\u{1E021}'),
    ('\u{1E023}', '\u{1E024}'),
    ('\u{1E026}', '\u{1E02A}'),
    ('\u{1E08F}', '\u{1E08F}'),
    ('\u{1E130}', '\u{1E136}'),
    ('\u{1E2AE}', '\u{1E2AE}'),
    ('\u{1E2EC}', '\u{1E2EF}'),
    ('\u{1E4EC}', '\u{1E4EF}'),
    ('\u{1E8D0}', '\u{1E8D6}'),
    ('\u{1E944}', '\u{1E94A}'),
    ('\u{E0100}', '\u{E01EF}'),
];

/// The subtitle lines for what whisper.cpp heard.
pub fn lines(transcript: &Transcript) -> Vec<Line> {
    let spoken = transcript.segments.iter().filter(|s| !s.text.is_empty() && !is_marker(&s.text));
    let words = Words::of(&transcript.language);
    // whisper.cpp's segments end where its window of sound does as often as where a sentence does ("overlook the" |
    // "dangers of travel"), so its words are taken as one stream.
    let owned: Vec<Word>;
    let all: Vec<&Word> = if words.unspaced {
        owned = collect_unspaced(spoken, &words);
        owned.iter().collect()
    } else {
        spoken.flat_map(|s| &s.words).filter(|w| !w.text.trim().is_empty()).collect()
    };
    let mut pieces = Vec::new();
    let mut from = 0;
    for at in 1..=all.len() {
        let cut = at == all.len()
            || words.ends_sentence(&all[at - 1].text)
            || pause(all[at - 1], all[at]) >= CLEAR_PAUSE * if leads_before(&all, at, &words) { 2 } else { 1 };
        if cut {
            split(&all, from, at, &words, &mut pieces);
            from = at;
        }
    }
    let pieces = join_tiny(&all, pieces, &words);
    shown(
        pieces
            .into_iter()
            .map(|(from, to)| (all[from].start, all[to - 1].end, text(&all[from..to], words.unspaced)))
            .collect(),
    )
}

/// Collects unspaced words across segments, expanding empty-word or oversized single-word segments into character
/// units with proportional timestamps so punctuation and character-budget splitting still apply.
fn collect_unspaced<'a>(segments: impl Iterator<Item = &'a Segment>, words: &Words) -> Vec<Word> {
    let mut out = Vec::new();
    for segment in segments {
        let non_empty: Vec<&Word> = segment.words.iter().filter(|w| !w.text.trim().is_empty()).collect();
        if non_empty.is_empty() {
            if segment.end > segment.start && !segment.text.trim().is_empty() {
                let whole =
                    Word { text: segment.text.trim().to_string(), start: segment.start, end: segment.end, p: 1.0 };
                expand_unspaced(&whole, words, &mut out);
            }
        } else {
            for word in non_empty {
                expand_unspaced(word, words, &mut out);
            }
        }
    }
    out
}

/// Expands an oversized or multi-sentence unspaced `Word` into atomic units with proportional timestamps.
fn expand_unspaced(word: &Word, words: &Words, out: &mut Vec<Word>) {
    let trimmed = word.text.trim();
    let len = trimmed.chars().count();
    let duration = word.end.saturating_sub(word.start);
    let internal_sentence =
        trimmed.chars().take(len.saturating_sub(1)).any(|c| matches!(c, '。' | '？' | '！' | '?' | '!' | '…'));
    if len <= 1 || (len <= words.max_chars && duration <= LONGEST && !internal_sentence) {
        out.push(word.clone());
        return;
    }
    let units = split_unspaced_units(&word.text);
    if units.len() <= 1 {
        out.push(word.clone());
        return;
    }
    let total: usize = units.iter().map(|u| u.trim().chars().count().max(1)).sum();
    let mut seen = 0usize;
    let last_idx = units.len() - 1;
    for (i, unit) in units.into_iter().enumerate() {
        let weight = unit.trim().chars().count().max(1);
        let u_start = word.start + (duration.saturating_mul(seen as u64)) / total as u64;
        seen += weight;
        let u_end = if i == last_idx {
            word.end.max(u_start)
        } else {
            (word.start + (duration.saturating_mul(seen as u64)) / total as u64).max(u_start)
        };
        out.push(Word { text: unit, start: u_start, end: u_end, p: word.p });
    }
}

/// Splits an unspaced string into atomic units: contiguous ASCII words stay together, each non-ASCII character is its
/// own unit, trailing punctuation and combining marks attach to the previous unit, and opening punctuation attaches to
/// the next unit.
fn split_unspaced_units(text: &str) -> Vec<String> {
    let mut units: Vec<String> = Vec::new();
    let mut pending_space = false;
    let mut pending_open = String::new();
    let chars: Vec<char> = text.chars().collect();
    let mut i = 0;
    while i < chars.len() {
        let c = chars[i];
        if c.is_whitespace() {
            pending_space = !units.is_empty();
            i += 1;
            continue;
        }
        if is_opening_punct(c) {
            if pending_space && pending_open.is_empty() {
                pending_open.push(' ');
                pending_space = false;
            }
            pending_open.push(c);
            i += 1;
            continue;
        }
        if !c.is_alphanumeric() || is_combining_mark(c) {
            if let Some(last) = units.last_mut() {
                last.push(c);
            } else {
                pending_open.push(c);
            }
            i += 1;
            continue;
        }
        let mut unit = String::new();
        if pending_space {
            unit.push(' ');
            pending_space = false;
        }
        if !pending_open.is_empty() {
            unit.push_str(&pending_open);
            pending_open.clear();
        }
        if c.is_ascii_alphanumeric() {
            while i < chars.len() {
                let ch = chars[i];
                if ch.is_ascii_alphanumeric()
                    || matches!(ch, '\'' | '-')
                    || (ch == '.' && i + 1 < chars.len() && chars[i + 1].is_ascii_digit())
                {
                    unit.push(ch);
                    i += 1;
                } else {
                    break;
                }
            }
        } else {
            unit.push(c);
            i += 1;
        }
        units.push(unit);
    }
    if !pending_open.is_empty() {
        if let Some(last) = units.last_mut() {
            last.push_str(&pending_open);
        } else {
            units.push(pending_open);
        }
    }
    units
}

/// The silence between two words, in milliseconds.
fn pause(before: &Word, after: &Word) -> u64 {
    after.start.saturating_sub(before.end)
}

fn text(words: &[&Word], unspaced: bool) -> String {
    if !unspaced {
        return words.iter().map(|w| w.text.trim()).collect::<Vec<_>>().join(" ");
    }
    let mut out = String::new();
    for w in words {
        let part = w.text.trim_end();
        let trimmed = part.trim_start();
        if trimmed.is_empty() {
            continue;
        }
        if out.is_empty() {
            out.push_str(trimmed);
        } else {
            let needs_space = part.starts_with(char::is_whitespace)
                || (out.chars().last().is_some_and(|c| c.is_ascii_alphanumeric())
                    && trimmed.chars().next().is_some_and(|c| c.is_ascii_alphanumeric()));
            if needs_space {
                out.push(' ');
            }
            out.push_str(trimmed);
        }
    }
    out
}

fn chars(words: &[&Word], unspaced: bool) -> usize {
    if !unspaced {
        return words.iter().map(|w| w.text.trim().chars().count()).sum::<usize>() + words.len().saturating_sub(1);
    }
    let mut count = 0usize;
    let mut prev_last: Option<char> = None;
    for w in words {
        let part = w.text.trim_end();
        let trimmed = part.trim_start();
        if trimmed.is_empty() {
            continue;
        }
        if let Some(last) = prev_last {
            if part.starts_with(char::is_whitespace)
                || (last.is_ascii_alphanumeric() && trimmed.chars().next().is_some_and(|c| c.is_ascii_alphanumeric()))
            {
                count += 1;
            }
        }
        count += trimmed.chars().count();
        prev_last = trimmed.chars().last();
    }
    count
}

fn fits(words: &[&Word], rules: &Words) -> bool {
    let time = words.last().map_or(0, |w| w.end).saturating_sub(words.first().map_or(0, |w| w.start));
    words.len() <= 1 || (chars(words, rules.unspaced) <= rules.max_chars && time <= LONGEST)
}

/// Cuts words `from..to` into pieces that fit, at the best gap and then each half's, onto `pieces`.
fn split(all: &[&Word], from: usize, to: usize, words: &Words, pieces: &mut Vec<(usize, usize)>) {
    if fits(&all[from..to], words) {
        pieces.push((from, to));
        return;
    }
    let best = (from + 1..to)
        .map(|at| (at, score(&all[from..to], at - from, words)))
        .fold((from + 1, f32::MIN), |best, gap| if gap.1 > best.1 { gap } else { best })
        .0;
    split(all, from, best, words, pieces);
    split(all, best, to, words, pieces);
}

fn is_punctuated(text: &str) -> bool {
    let last = text.trim_end().chars().last().unwrap_or(' ');
    !last.is_alphanumeric()
}

fn leads_before(line: &[&Word], at: usize, words: &Words) -> bool {
    let prev = bare(&line[at - 1].text);
    if words.leads_on(&prev) {
        return true;
    }
    if words.unspaced && at >= 2 && !is_punctuated(&line[at - 2].text) {
        let prev2 = format!("{}{prev}", bare(&line[at - 2].text));
        if words.leads_on(&prev2) {
            return true;
        }
    }
    false
}

/// How good a place the gap before `line[at]` is to end a line.
fn score(line: &[&Word], at: usize, words: &Words) -> f32 {
    let (before, after) = (line[at - 1], line[at]);
    let last = before.text.trim_end().chars().last().unwrap_or(' ');
    let marked = !last.is_alphanumeric();
    let mut score = 0.0;
    if words.ends_sentence(&before.text) {
        score += 5.0;
    } else if matches!(last, ';' | ':' | '—' | '–' | '；' | '：') {
        score += 3.5;
    } else if matches!(last, ',' | '،' | '、' | '，') {
        score += 3.0;
    }
    // A point for each quarter second of silence, up to four.
    score += (pause(before, after) as f32 / 250.0).min(4.0);
    let (prev, next) = (bare(&before.text), bare(&after.text));
    let next2 = (words.unspaced && at + 1 < line.len() && !is_punctuated(&after.text))
        .then(|| format!("{next}{}", bare(&line[at + 1].text)));
    if words.starts_clause(&next) || next2.as_deref().is_some_and(|w| words.starts_clause(w)) {
        score += 2.0;
    } else if words.prepositions.contains(&next.as_str()) {
        score += 1.0;
    }
    if !marked && leads_before(line, at, words) {
        score -= 4.0;
    }
    if words.follows_on(&next) || next2.as_deref().is_some_and(|w| words.follows_on(w)) {
        score -= 4.0;
    }
    if !marked && words.adjective_before_noun(&prev, &next) {
        score -= 2.0;
    }
    let (a, b) = (chars(&line[..at], words.unspaced), chars(&line[at..], words.unspaced));
    score += 2.0 * (1.0 - a.abs_diff(b) as f32 / (a + b).max(1) as f32);
    if a.min(b) < words.too_short {
        score -= 4.0;
    }
    score
}

/// A word as the lists hold it: lower case, without the punctuation around it.
fn bare(word: &str) -> String {
    word.trim_matches(|c: char| !c.is_alphanumeric() && c != '\'').to_lowercase()
}

/// Joins each piece too small to read on its own to the neighbour it is closer to in time, when the two fit.
fn join_tiny(all: &[&Word], mut pieces: Vec<(usize, usize)>, rules: &Words) -> Vec<(usize, usize)> {
    let tiny = |(from, to): (usize, usize)| {
        let words = &all[from..to];
        chars(words, rules.unspaced) < rules.tiny_chars
            || words[words.len() - 1].end.saturating_sub(words[0].start) < TINY_TIME
    };
    let mut i = 0;
    while i < pieces.len() {
        if !tiny(pieces[i]) {
            i += 1;
            continue;
        }
        let (from, to) = pieces[i];
        let joined = |a: usize, b: usize| fits(&all[a..b], rules);
        let before = (i > 0 && joined(pieces[i - 1].0, to)).then(|| pause(all[from - 1], all[from]));
        let after = (i + 1 < pieces.len() && joined(from, pieces[i + 1].1)).then(|| pause(all[to - 1], all[to]));
        match (before, after) {
            (Some(b), a) if a.is_none_or(|a| b <= a) => {
                pieces[i - 1].1 = to;
                pieces.remove(i);
                i -= 1;
            }
            (_, Some(_)) => {
                pieces[i + 1].0 = from;
                pieces.remove(i);
            }
            _ => i += 1,
        }
    }
    pieces
}

/// The lines as shown: each from a little before its first word to a little after its last, and at least a second
/// where the next leaves room; never over the next, nor ending before its own last word.
fn shown(said: Vec<(u64, u64, String)>) -> Vec<Line> {
    let mut lines: Vec<Line> = said
        .iter()
        .map(|(start, end, text)| {
            let start = start.saturating_sub(EARLY);
            Line { start, end: (end + LATE).max(start + SHORTEST_SHOWN), text: text.clone() }
        })
        .collect();
    for i in 1..lines.len() {
        if lines[i - 1].end > lines[i].start {
            // The next line comes in early, unless the one before is still being said.
            let cut = lines[i].start.max(said[i - 1].1);
            lines[i - 1].end = cut;
            lines[i].start = cut;
        }
        lines[i].end = lines[i].end.max(lines[i].start + 1);
    }
    lines
}

/// The words a language's lines are cut by.
struct Words {
    /// Written without spaces between words.
    unspaced: bool,
    /// Maximum characters per line.
    max_chars: usize,
    /// A half shorter than this scores low.
    too_short: usize,
    /// A piece shorter than this joins a neighbour when the two fit.
    tiny_chars: usize,
    /// Words that start a clause: a line may well start with them.
    clause: &'static [&'static str],
    /// Words that lead into the next ("the", "of", "to"): a line should not end with them.
    leading: &'static [&'static str],
    /// Prepositions, which a line may start with ("| with our space shuttle"), if less well than a clause.
    prepositions: &'static [&'static str],
    /// Words that follow on from the one before (Hindi's postpositions): a line should not start with them.
    following: &'static [&'static str],
    /// Words that end a sentence with a point, but are not a sentence's end ("Mr.", "Dr.").
    abbreviations: &'static [&'static str],
    /// English only: adjectives, kept on a line with their noun.
    adjectives: &'static [&'static str],
}

impl Words {
    /// The lists for `language` ("en"), or none for a language Chaya has none for.
    fn of(language: &str) -> Words {
        let none = Words {
            unspaced: false,
            max_chars: MOST_CHARS,
            too_short: TOO_SHORT,
            tiny_chars: TINY_CHARS,
            clause: &[],
            leading: &[],
            prepositions: &[],
            following: &[],
            abbreviations: &[],
            adjectives: &[],
        };
        match language {
            "zh" | "yue" => Words {
                unspaced: true,
                max_chars: MOST_CHARS_CJK,
                too_short: TOO_SHORT_CJK,
                tiny_chars: TINY_CHARS_CJK,
                clause: &[
                    "但是",
                    "所以",
                    "其实",
                    "其實",
                    "比如说",
                    "比如說",
                    "比如",
                    "因为",
                    "因為",
                    "如果",
                    "虽然",
                    "雖然",
                    "不过",
                    "不過",
                    "而且",
                    "然后",
                    "然後",
                    "或者",
                    "可是",
                    "因此",
                    "只要",
                    "既然",
                    "无论",
                    "無論",
                    "另外",
                    "同时",
                    "同時",
                    "那么",
                    "那麼",
                    "接着",
                    "接著",
                    "于是",
                    "於是",
                    "但係",
                    "跟住",
                    "同埋",
                ],
                leading: &[
                    "的", "这个", "這個", "那个", "那個", "这", "這", "那", "一", "每", "某", "很", "最", "更", "太",
                    "非常", "比较", "比較", "在", "把", "被", "给", "給", "从", "從", "向", "对", "對", "和", "与",
                    "與", "跟", "不", "没", "沒", "没有", "沒有", "别", "別", "会", "會", "能", "要", "想", "可以",
                    "应该", "應該", "两", "兩", "几", "幾", "嘅", "呢個", "嗰個", "喺",
                ],
                following: &[
                    "个", "個", "的", "地", "得", "了", "着", "著", "过", "過", "吗", "嗎", "呢", "吧", "啊", "呀",
                    "嘛", "哦", "哈", "们", "們", "时候", "時候", "之后", "之後", "之前", "里面", "裡面", "上面",
                    "下面", "嘅", "咗", "緊", "咩", "啦",
                ],
                ..none
            },
            "ja" => Words {
                unspaced: true,
                max_chars: MOST_CHARS_CJK,
                too_short: TOO_SHORT_CJK,
                tiny_chars: TINY_CHARS_CJK,
                clause: &[
                    "でも",
                    "しかし",
                    "だから",
                    "なので",
                    "それで",
                    "そして",
                    "また",
                    "それから",
                    "すると",
                    "ところが",
                    "ただし",
                    "あるいは",
                    "または",
                    "もし",
                    "ただ",
                    "つまり",
                    "たとえば",
                    "例えば",
                    "実は",
                    "じつは",
                    "それに",
                    "しかも",
                    "なぜなら",
                ],
                leading: &["この", "その", "あの", "どの", "とても", "すごく", "かなり", "もう", "まだ", "一番", "第"],
                following: &[
                    "は",
                    "が",
                    "を",
                    "に",
                    "で",
                    "と",
                    "へ",
                    "の",
                    "も",
                    "や",
                    "か",
                    "ね",
                    "よ",
                    "わ",
                    "ぞ",
                    "ぜ",
                    "な",
                    "さ",
                    "から",
                    "まで",
                    "より",
                    "だけ",
                    "しか",
                    "ほど",
                    "くらい",
                    "ぐらい",
                    "など",
                    "って",
                    "という",
                    "です",
                    "ます",
                    "でした",
                    "ました",
                    "ません",
                    "ない",
                    "たい",
                    "ている",
                    "てる",
                    "ていた",
                    "て",
                    "たり",
                    "ながら",
                    "ので",
                    "のに",
                    "けど",
                    "けれど",
                    "けれども",
                    "ば",
                    "たら",
                    "なら",
                    "さん",
                    "くん",
                    "ちゃん",
                    "様",
                    "さま",
                    "たち",
                    "達",
                ],
                ..none
            },
            "th" | "lo" | "my" | "km" | "bo" => Words { unspaced: true, ..none },
            "en" => Words {
                unspaced: false,
                max_chars: MOST_CHARS,
                too_short: TOO_SHORT,
                tiny_chars: TINY_CHARS,
                clause: &[
                    "and", "but", "because", "or", "so", "which", "when", "while", "if", "although", "though", "since",
                    "unless", "until", "where", "whereas", "who", "whose", "yet", "then", "before", "after",
                ],
                leading: &[
                    "the", "a", "an", "of", "to", "in", "on", "at", "for", "with", "by", "from", "into", "onto",
                    "about", "my", "your", "his", "her", "its", "our", "their", "this", "these", "those", "that's",
                    "i", "i'm", "i've", "i'll", "i'd", "we're", "you're", "they're", "it's", "is", "are", "was",
                    "were", "be", "been", "very", "really", "some", "any", "every", "each", "no", "not", "and", "or",
                    "but", "can", "could", "will", "would", "should", "must", "might", "may", "do", "does", "did",
                    "don't", "didn't", "doesn't", "can't", "won't", "have", "has", "had", "as", "than", "more", "most",
                    "less", "such", "how", "what", "which", "who", "whose",
                ],
                prepositions: &[
                    // Not "to", which leads into a verb as often ("has come | to seem").
                    "of", "in", "on", "at", "for", "with", "by", "from", "into", "onto", "about", "over", "under",
                    "through", "across", "against", "among", "beyond", "without", "within", "during", "like",
                ],
                following: &["'s", "n't"],
                abbreviations: &[
                    "mr", "mrs", "ms", "dr", "prof", "st", "sr", "jr", "vs", "etc", "e.g", "i.e", "u.s", "u.k", "no",
                    "vol", "approx", "inc", "ltd", "co", "mt", "ft",
                ],
                adjectives: &[
                    "new",
                    "old",
                    "good",
                    "great",
                    "big",
                    "small",
                    "little",
                    "long",
                    "short",
                    "high",
                    "low",
                    "young",
                    "important",
                    "few",
                    "last",
                    "first",
                    "next",
                    "other",
                    "own",
                    "same",
                    "right",
                    "wrong",
                    "different",
                    "large",
                    "best",
                    "better",
                    "worse",
                    "worst",
                    "bad",
                    "real",
                    "whole",
                    "free",
                    "full",
                    "easy",
                    "hard",
                    "early",
                    "late",
                    "major",
                    "main",
                    "only",
                    "true",
                    "simple",
                    "open",
                    "close",
                    "nice",
                    "beautiful",
                    "huge",
                    "tiny",
                    "entire",
                    "certain",
                    "special",
                    "strong",
                    "clear",
                    "black",
                    "white",
                    "red",
                    "blue",
                    "green",
                    "dark",
                    "light",
                    "deep",
                    "hot",
                    "cold",
                    "fast",
                    "slow",
                    "rich",
                    "poor",
                    "single",
                    "local",
                    "national",
                    "public",
                    "private",
                    "human",
                    "social",
                    "political",
                    "american",
                    "several",
                    "many",
                    "much",
                    "two",
                    "three",
                    "four",
                    "five",
                    "six",
                    "seven",
                    "eight",
                    "nine",
                    "ten",
                    "hundred",
                    "thousand",
                    "million",
                    "billion",
                ],
            },
            "es" => Words {
                clause: &["y", "pero", "porque", "o", "aunque", "cuando", "mientras", "si", "donde", "pues", "sino"],
                leading: &[
                    "el", "la", "los", "las", "un", "una", "unos", "unas", "de", "del", "a", "al", "en", "con", "por",
                    "para", "sin", "sobre", "mi", "tu", "su", "mis", "tus", "sus", "nuestro", "nuestra", "este",
                    "esta", "ese", "esa", "que", "no", "muy", "más", "y", "o", "lo", "se", "me", "te", "le",
                ],
                prepositions: &["de", "a", "en", "con", "por", "para", "sin", "sobre", "desde", "hasta", "entre"],
                abbreviations: &["sr", "sra", "dr", "dra", "etc", "ud", "uds"],
                ..none
            },
            "pt" => Words {
                clause: &["e", "mas", "porque", "ou", "embora", "quando", "enquanto", "se", "onde", "pois"],
                leading: &[
                    "o", "a", "os", "as", "um", "uma", "de", "do", "da", "dos", "das", "em", "no", "na", "nos", "nas",
                    "com", "por", "para", "pelo", "pela", "sem", "meu", "minha", "seu", "sua", "este", "esta", "esse",
                    "essa", "que", "não", "muito", "mais", "e", "ou", "se", "me", "te", "lhe",
                ],
                prepositions: &["de", "em", "com", "por", "para", "sem", "sobre", "desde", "até", "entre"],
                abbreviations: &["sr", "sra", "dr", "dra", "etc"],
                ..none
            },
            "fr" => Words {
                clause: &["et", "mais", "parce", "ou", "donc", "car", "quand", "lorsque", "si", "puisque", "alors"],
                leading: &[
                    "le", "la", "les", "l'", "un", "une", "des", "de", "du", "d'", "à", "au", "aux", "en", "dans",
                    "sur", "avec", "pour", "par", "sans", "mon", "ma", "mes", "ton", "ta", "tes", "son", "sa", "ses",
                    "notre", "votre", "leur", "ce", "cette", "ces", "que", "qu'", "ne", "très", "plus", "et", "ou",
                    "je", "tu", "il", "elle", "on", "nous", "vous", "ils", "elles", "se", "me", "te",
                ],
                prepositions: &["de", "à", "en", "dans", "sur", "avec", "pour", "par", "sans", "chez", "vers", "entre"],
                abbreviations: &["m", "mme", "dr", "etc"],
                ..none
            },
            "it" => Words {
                clause: &["e", "ma", "perché", "o", "anche", "quando", "mentre", "se", "dove", "però", "quindi"],
                leading: &[
                    "il", "lo", "la", "i", "gli", "le", "un", "uno", "una", "di", "del", "della", "a", "al", "alla",
                    "da", "in", "nel", "nella", "con", "su", "per", "tra", "fra", "mio", "mia", "suo", "sua", "questo",
                    "questa", "quel", "quella", "che", "non", "molto", "più", "e", "o", "si",
                ],
                prepositions: &["di", "a", "da", "in", "con", "su", "per", "tra", "fra", "senza", "verso"],
                abbreviations: &["sig", "dott", "ecc"],
                ..none
            },
            "de" => Words {
                clause: &["und", "aber", "weil", "oder", "denn", "dass", "wenn", "als", "obwohl", "während", "sondern"],
                leading: &[
                    "der", "die", "das", "den", "dem", "des", "ein", "eine", "einen", "einem", "einer", "eines", "von",
                    "zu", "zum", "zur", "in", "im", "an", "am", "auf", "mit", "für", "bei", "aus", "nach", "über",
                    "unter", "mein", "meine", "dein", "sein", "seine", "ihr", "ihre", "unser", "dieser", "diese",
                    "dieses", "nicht", "sehr", "und", "oder", "ich", "du", "er", "sie", "es", "wir",
                ],
                prepositions: &[
                    "von", "zu", "in", "an", "auf", "mit", "für", "bei", "aus", "nach", "über", "unter", "ohne",
                ],
                abbreviations: &["hr", "fr", "dr", "z.b", "usw", "bzw", "ca", "nr"],
                ..none
            },
            "hi" => Words {
                clause: &["और", "लेकिन", "क्योंकि", "या", "तो", "जब", "अगर", "जो", "कि", "मगर", "इसलिए"],
                leading: &["यह", "वह", "ये", "वो", "एक", "मेरा", "मेरी", "मेरे", "आपका", "आपकी", "उसका", "उसकी", "बहुत"],
                // Postpositions and the verb's helpers come after the word they go with.
                following: &[
                    "का",
                    "की",
                    "के",
                    "में",
                    "से",
                    "को",
                    "ने",
                    "पर",
                    "तक",
                    "है",
                    "हैं",
                    "था",
                    "थी",
                    "थे",
                    "हूँ",
                    "हो",
                    "गया",
                    "गई",
                    "रहा",
                    "रही",
                    "रहे",
                    "वाला",
                    "वाली",
                    "वाले",
                    "भी",
                    "ही",
                ],
                ..none
            },
            _ => none,
        }
    }

    fn ends_sentence(&self, word: &str) -> bool {
        let word = word.trim_end_matches(['"', '\'', '”', '’', ')', ']', '»', '」', '』', '）', '】', '》']);
        let Some(last) = word.chars().last() else { return false };
        match last {
            '?' | '!' | '…' | '।' | '॥' | '؟' | '。' | '？' | '！' => true,
            '.' => {
                let bare = word.trim_end_matches('.').trim_start_matches(|c: char| !c.is_alphanumeric());
                let lower = bare.to_lowercase();
                // "Mr." and "U.S." are not a sentence's end, nor is a single letter ("John F. Kennedy").
                !(self.abbreviations.contains(&lower.as_str()) || bare.chars().count() == 1 || bare.contains('.'))
            }
            _ => false,
        }
    }

    fn starts_clause(&self, word: &str) -> bool {
        self.clause.contains(&word)
    }

    fn leads_on(&self, word: &str) -> bool {
        self.leading.contains(&word)
    }

    fn follows_on(&self, word: &str) -> bool {
        self.following.contains(&word)
    }

    /// `prev` is an adjective (or a number) and `next` could be its noun: not a word the lists know the part of.
    fn adjective_before_noun(&self, prev: &str, next: &str) -> bool {
        if self.adjectives.is_empty() {
            return false;
        }
        let adjective = self.adjectives.contains(&prev)
            || prev.chars().all(|c| c.is_ascii_digit())
            || (prev.len() > 5
                && ["ful", "ous", "ive", "able", "ible", "less", "ical", "ish"].iter().any(|s| prev.ends_with(s)));
        let noun = !(next.is_empty()
            || self.leading.contains(&next)
            || self.clause.contains(&next)
            || self.adjectives.contains(&next));
        adjective && noun
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::speech::whisper::Segment;

    /// Words said one after another from `start`, each over `each` milliseconds, with `gap` between them.
    fn said(text: &str, start: u64, each: u64, gap: u64) -> Vec<Word> {
        let mut at = start;
        text.split(' ')
            .map(|w| {
                let word = Word { text: w.into(), start: at, end: at + each, p: 0.9 };
                at += each + gap;
                word
            })
            .collect()
    }

    fn transcript(language: &str, segments: Vec<Vec<Word>>) -> Transcript {
        let unspaced = Words::of(language).unspaced;
        let segments = segments
            .into_iter()
            .map(|words| Segment {
                start: words[0].start,
                end: words[words.len() - 1].end,
                text: text(&words.iter().collect::<Vec<_>>(), unspaced),
                words,
            })
            .collect();
        Transcript { language: language.into(), segments }
    }

    fn texts(lines: &[Line]) -> Vec<&str> {
        lines.iter().map(|l| l.text.as_str()).collect()
    }

    /// The score of the gap after `word` (its first appearance) in `text`, said evenly.
    fn gap_after(text: &str, word: &str) -> f32 {
        let words = said(text, 0, 300, 50);
        let line: Vec<&Word> = words.iter().collect();
        let at = line.iter().position(|w| w.text == word).unwrap() + 1;
        score(&line, at, &Words::of("en"))
    }

    #[test]
    fn a_line_that_fits_is_left_whole() {
        let t = transcript("en", vec![said("Ask not what your country can do for you.", 0, 300, 50)]);
        assert_eq!(texts(&lines(&t)), ["Ask not what your country can do for you."]);
    }

    #[test]
    fn sentences_end_lines_but_mr_and_initials_do_not() {
        let t = transcript("en", vec![said("It rained all day. Then Mr. Smith and John F. Kennedy came.", 0, 250, 20)]);
        assert_eq!(texts(&lines(&t)), ["It rained all day.", "Then Mr. Smith and John F. Kennedy came."]);
    }

    #[test]
    fn a_clear_pause_ends_a_line() {
        let mut words = said("we waited for the bus", 0, 250, 20);
        words.extend(said("and nobody came at all", 3_000, 250, 20));
        let t = transcript("en", vec![words]);
        assert_eq!(texts(&lines(&t)), ["we waited for the bus", "and nobody came at all"]);
    }

    #[test]
    fn a_pause_after_of_or_the_ends_a_line_only_when_it_is_long() {
        let mut words = said("we are all thinking of", 0, 250, 20);
        words.extend(said("the families", 2_080, 400, 20));
        assert_eq!(texts(&lines(&transcript("en", vec![words]))), ["we are all thinking of the families"]);
        let mut words = said("we are all thinking of", 0, 250, 20);
        words.extend(said("the families", 3_000, 400, 20));
        assert_eq!(texts(&lines(&transcript("en", vec![words]))), ["we are all thinking of", "the families"]);
    }

    #[test]
    fn a_gap_before_a_preposition_scores_higher_than_inside_a_noun() {
        let text = "Mission Control lost contact with our space shuttle Columbia.";
        assert!(gap_after(text, "contact") > gap_after(text, "space"));
        assert!(gap_after(text, "contact") > gap_after(text, "lost"));
    }

    #[test]
    fn a_comma_scores_higher_than_no_comma() {
        let text = "the people who came yesterday, saw everything we built for them";
        assert!(gap_after(text, "yesterday,") > gap_after(text, "came"));
        assert!(gap_after(text, "yesterday,") > gap_after(text, "saw"));
    }

    #[test]
    fn a_longer_pause_scores_higher() {
        let en = Words::of("en");
        let with_pause = |pause: u64| {
            let mut words = said("one two three", 0, 250, 20);
            words.extend(said("four five six", 790 + pause, 250, 20));
            words
        };
        let gap = |words: &[Word]| score(&words.iter().collect::<Vec<_>>(), 3, &en);
        assert!(gap(&with_pause(300)) > gap(&with_pause(20)));
        assert!(gap(&with_pause(600)) > gap(&with_pause(300)));
    }

    #[test]
    fn a_gap_before_and_but_because_scores_higher() {
        let text = "she wanted to stay much longer but the train was leaving soon";
        assert!(gap_after(text, "longer") > gap_after(text, "much"));
        assert!(gap_after(text, "longer") > gap_after(text, "but"));
    }

    #[test]
    fn a_gap_after_the_of_or_to_scores_lower() {
        let text = "we drove all the way down to the river every single summer";
        assert!(gap_after(text, "the") < gap_after(text, "all"));
        assert!(gap_after(text, "to") < gap_after(text, "down"));
    }

    #[test]
    fn a_gap_between_an_adjective_and_its_noun_scores_lower() {
        let text = "they all came to see the beautiful house we built last summer";
        assert!(gap_after(text, "beautiful") < gap_after(text, "house"));
        let text = "they built three houses near the lake";
        assert!(gap_after(text, "three") < gap_after(text, "houses"));
    }

    #[test]
    fn balanced_halves_score_higher_and_a_half_too_short_scores_lowest() {
        let text = "alpha bravo charlie delta echo foxtrot golf hotel india juliet";
        assert!(gap_after(text, "echo") > gap_after(text, "charlie"));
        assert!(gap_after(text, "charlie") > gap_after(text, "alpha"));
        assert!(gap_after(text, "india") < gap_after(text, "golf"));
    }

    #[test]
    fn a_long_sentence_is_cut_until_every_line_fits() {
        let t = transcript(
            "en",
            vec![said(
                "and so my fellow Americans the time has come for all of us to ask what we can do for our \
                 country and what our country can do for the world we share with everyone else",
                0,
                280,
                30,
            )],
        );
        let lines = lines(&t);
        assert!(lines.len() >= 4, "{:?}", texts(&lines));
        for line in &lines {
            assert!(line.text.chars().count() <= MOST_CHARS, "{}", line.text);
            assert!(line.end - line.start <= LONGEST + EARLY + LATE, "{line:?}");
            for word in ["the", "of", "to", "our"] {
                assert!(!line.text.ends_with(&format!(" {word}")), "{}", line.text);
            }
        }
        assert_eq!(texts(&lines).join(" "), t.segments[0].text);
    }

    #[test]
    fn a_tiny_piece_joins_its_closer_neighbour() {
        let mut first = said("Yes.", 0, 300, 0);
        first.extend(said("I think we should go there", 350, 250, 20));
        let t = transcript("en", vec![first, said("Right now, before it rains.", 4_000, 250, 20)]);
        assert_eq!(texts(&lines(&t)), ["Yes. I think we should go there", "Right now, before it rains."]);
    }

    #[test]
    fn lines_show_early_and_stay_late_without_overlapping() {
        let t = transcript(
            "en",
            vec![said("The first line here.", 1_000, 250, 20), said("And the second one.", 2_200, 250, 20)],
        );
        let lines = lines(&t);
        assert_eq!(lines[0].start, 800, "0.2 s early");
        // The first line's last word ends at 2,060: the second, due at 2,000, comes in then.
        assert_eq!(lines[0].end, 2_060);
        assert_eq!(lines[1].start, 2_060);
        assert_eq!(lines[1].end, 2_200 + 4 * 270 - 20 + 300, "0.3 s late");
        let lone = transcript("en", vec![said("Hi there.", 5_000, 150, 0)]);
        let lone = super::lines(&lone);
        assert_eq!((lone[0].start, lone[0].end), (4_800, 5_800), "at least a second where there is room");
    }

    #[test]
    fn hindi_does_not_start_a_line_with_a_postposition() {
        let words = Words::of("hi");
        let s = said("हम सब ने मिलकर इस देश को आगे बढ़ाया है और हम आगे भी", 0, 300, 50);
        let line: Vec<&Word> = s.iter().collect();
        let before_ko = line.iter().position(|w| w.text == "को").unwrap();
        assert!(score(&line, before_ko, &words) < score(&line, before_ko + 1, &words));
        let before_aur = line.iter().position(|w| w.text == "और").unwrap();
        assert!(score(&line, before_aur, &words) > score(&line, before_aur - 1, &words));
        assert!(words.ends_sentence("है।"));
    }

    #[test]
    fn chinese_boosts_clause_openers_and_guards_de_demonstratives_and_yi_ge() {
        let zh = Words::of("zh");
        // Clause opener split across two BPE tokens ("但" + "是") still gets boosted.
        let s = said("我 很 喜 欢 这 部 电 影 但 是 时 间 太 长 了 所 以 没 看 完", 0, 200, 20);
        let line: Vec<&Word> = s.iter().collect();
        let before_danshi = line.iter().position(|w| w.text == "但").unwrap();
        assert!(score(&line, before_danshi, &zh) > score(&line, before_danshi - 1, &zh));
        assert!(score(&line, before_danshi, &zh) > score(&line, before_danshi + 1, &zh));

        // Never break right after "的", after "这个" (even split as "这" + "个"), or between "一" and "个".
        let de = said("我 们 喜 欢 的 电 影 在 周 末 上 映 了", 0, 200, 20);
        let de_line: Vec<&Word> = de.iter().collect();
        let after_de = de_line.iter().position(|w| w.text == "的").unwrap() + 1;
        assert!(score(&de_line, after_de, &zh) < score(&de_line, after_de + 2, &zh));

        let zhege = said("我 们 都 觉 得 这 个 问 题 真 的 非 常 重 要", 0, 200, 20);
        let zhege_line: Vec<&Word> = zhege.iter().collect();
        let after_zhege = zhege_line.iter().position(|w| w.text == "个").unwrap() + 1;
        let before_zhege = zhege_line.iter().position(|w| w.text == "这").unwrap();
        assert!(score(&zhege_line, after_zhege, &zh) < score(&zhege_line, before_zhege, &zh));

        let yige = said("他 们 找 到 一 个 好 办 法 解 决 问 题", 0, 200, 20);
        let yige_line: Vec<&Word> = yige.iter().collect();
        let between_yi_ge = yige_line.iter().position(|w| w.text == "一").unwrap() + 1;
        assert!(score(&yige_line, between_yi_ge, &zh) < score(&yige_line, between_yi_ge - 1, &zh));
        assert!(score(&yige_line, between_yi_ge, &zh) < score(&yige_line, between_yi_ge + 2, &zh));

        // End-to-end splitting of a long Chinese utterance with openers ("但是", "所以", "其实", "比如说").
        let long = said(
            "今 天 天 气 真 的 非 常 好 我 们 去 公 园 散 步 但 是 下 午 可 能 会 下 雨 所 以 还 是 带 把 伞 吧",
            0,
            200,
            20,
        );
        let result = lines(&transcript("zh", vec![long]));
        assert!(result.len() >= 2, "{:?}", texts(&result));
        for line in &result {
            assert!(line.text.chars().count() <= MOST_CHARS_CJK, "{}", line.text);
            assert!(line.end - line.start <= LONGEST + EARLY + LATE, "{line:?}");
            assert!(!line.text.ends_with('的'), "{}", line.text);
            assert!(!line.text.ends_with("这个") && !line.text.ends_with("那个"), "{}", line.text);
        }
        assert!(result.iter().any(|l| l.text.starts_with("但是")), "{:?}", texts(&result));
    }

    #[test]
    fn japanese_avoids_breaking_before_particles_and_boosts_conjunctions() {
        let ja = Words::of("ja");
        let s = said("今日 は とても いい 天気 です でも 午後 から 雨 が 降る かも しれません", 0, 200, 20);
        let line: Vec<&Word> = s.iter().collect();
        let before_wa = line.iter().position(|w| w.text == "は").unwrap();
        let before_demo = line.iter().position(|w| w.text == "でも").unwrap();
        let before_kara = line.iter().position(|w| w.text == "から").unwrap();
        assert!(score(&line, before_wa, &ja) < score(&line, before_wa + 1, &ja));
        assert!(score(&line, before_kara, &ja) < score(&line, before_kara + 1, &ja));
        assert!(score(&line, before_demo, &ja) > score(&line, before_demo - 1, &ja));

        let result = lines(&transcript("ja", vec![s]));
        assert!(result.len() >= 2, "{:?}", texts(&result));
        assert!(result.iter().any(|l| l.text.starts_with("でも")), "{:?}", texts(&result));
        for l in &result {
            assert!(!l.text.starts_with('は') && !l.text.starts_with("から"), "{}", l.text);
        }
    }

    #[test]
    fn thai_splits_on_clear_pauses() {
        let mut words = said("วัน นี้ อา กาศ ดี มาก", 0, 200, 20);
        words.extend(said("เรา ไป เดิน เล่น ที่ สวน กัน เถอะ", 3_000, 200, 20));
        let result = lines(&transcript("th", vec![words]));
        assert_eq!(texts(&result), ["วันนี้อากาศดีมาก", "เราไปเดินเล่นที่สวนกันเถอะ"]);
    }

    #[test]
    fn is_combining_mark_matches_mn_mc_and_me_including_ccc_zero() {
        // Mn with ccc=0 (Other_Alphabetic in Unicode)
        assert!(is_combining_mark('\u{0E31}')); // Thai Mai Han-Akat
        assert!(is_combining_mark('\u{0E35}')); // Thai Sara Ii
        assert!(is_combining_mark('\u{0EB1}')); // Lao Mai Kan
                                                // Mn with ccc != 0
        assert!(is_combining_mark('\u{0E49}')); // Thai Mai Tho
        assert!(is_combining_mark('\u{0301}')); // Combining Acute Accent
                                                // Mc (spacing combining marks, ccc=0)
        assert!(is_combining_mark('\u{1031}')); // Myanmar Vowel Sign E
        assert!(is_combining_mark('\u{17B6}')); // Khmer Vowel Sign Aa
                                                // Me (enclosing marks)
        assert!(is_combining_mark('\u{20DD}')); // Combining Enclosing Circle
                                                // Non-combining characters
        assert!(!is_combining_mark('ว'));
        assert!(!is_combining_mark('\u{0E32}')); // Thai Sara Aa (Lo)
        assert!(!is_combining_mark('\u{0E33}')); // Thai Sara Am (Lo)
        assert!(!is_combining_mark('a'));
        assert!(!is_combining_mark(' '));
        assert!(!is_combining_mark('('));
    }

    #[test]
    fn split_unspaced_units_keeps_combining_marks_attached_to_base_characters() {
        // Thai U+0E31 (ั) and U+0E35 (ี) are Unicode Mn with ccc=0 and Other_Alphabetic; stacked with tone mark U+0E49 (้).
        assert_eq!(split_unspaced_units("วันนี้"), ["วั", "น", "นี้"]);
        assert_eq!(split_unspaced_units("ที่"), ["ที่"]);
        // Leading combining mark with no preceding unit falls back into pending_open.
        assert_eq!(split_unspaced_units("\u{0E31}ก"), ["\u{0E31}ก"]);
        assert_eq!(split_unspaced_units("\u{0E31}"), ["\u{0E31}"]);
    }

    #[test]
    fn thai_long_segment_budget_splitting_never_orphans_combining_marks() {
        // Long Thai segment (empty words) triggers expand_unspaced -> split_unspaced_units and budget splitting.
        // 25 repetitions = 50 code points, so the balanced midpoint (25) lands directly on U+0E31 if marks split off.
        let segment_text = "วั".repeat(25);
        let t = Transcript {
            language: "th".into(),
            segments: vec![Segment { start: 0, end: 8_000, text: segment_text.clone(), words: vec![] }],
        };
        let result = lines(&t);
        assert!(result.len() >= 2, "{:?}", texts(&result));
        for l in &result {
            let first = l.text.chars().next().unwrap();
            assert!(!is_combining_mark(first), "orphaned mark in {:?}", l.text);
            assert!(l.text.chars().count() <= MOST_CHARS, "{}", l.text);
        }
        assert_eq!(texts(&result).join(""), segment_text);
    }

    #[test]
    fn unspaced_single_word_or_empty_word_segments_fall_back_to_budget_splitting() {
        // Cloud provider returning empty `words` with a long Chinese segment.
        let t = Transcript {
            language: "zh".into(),
            segments: vec![Segment {
                start: 0,
                end: 8_000,
                text: "今天天气非常好我们想去公园散步但是下午可能会下雨所以还是在家休息吧".into(),
                words: vec![],
            }],
        };
        let result = lines(&t);
        assert!(result.len() >= 2, "{:?}", texts(&result));
        for l in &result {
            assert!(l.text.chars().count() <= MOST_CHARS_CJK, "{}", l.text);
            assert!(l.end - l.start <= LONGEST + EARLY + LATE, "{l:?}");
        }
        assert_eq!(texts(&result).join(""), t.segments[0].text);
    }

    #[test]
    fn unspaced_preserves_spaces_around_embedded_latin_words_and_numbers() {
        let words = vec![
            Word { text: "我".into(), start: 0, end: 200, p: 0.9 },
            Word { text: "用".into(), start: 200, end: 400, p: 0.9 },
            Word { text: " ChatGPT".into(), start: 400, end: 900, p: 0.9 },
            Word { text: " 写".into(), start: 900, end: 1_100, p: 0.9 },
            Word { text: "代码".into(), start: 1_100, end: 1_500, p: 0.9 },
        ];
        let result = lines(&transcript("zh", vec![words]));
        assert_eq!(texts(&result), ["我用 ChatGPT 写代码"]);
    }

    #[test]
    fn shared_parity_fixture_matches_lines_score_bare_and_ends_sentence() {
        let fixture: serde_json::Value =
            serde_json::from_str(include_str!("../../tests/fixtures/speech-parity.json")).unwrap();
        for case in fixture["lines_cases"].as_array().unwrap() {
            let name = case["name"].as_str().unwrap();
            let language = case["language"].as_str().unwrap().to_string();
            let segments: Vec<Segment> = case["segments"]
                .as_array()
                .unwrap()
                .iter()
                .map(|s| Segment {
                    start: s["start"].as_u64().unwrap(),
                    end: s["end"].as_u64().unwrap(),
                    text: s["text"].as_str().unwrap().to_string(),
                    words: s["words"]
                        .as_array()
                        .unwrap()
                        .iter()
                        .map(|w| Word {
                            text: w["text"].as_str().unwrap().to_string(),
                            start: w["start"].as_u64().unwrap(),
                            end: w["end"].as_u64().unwrap(),
                            p: w["p"].as_f64().unwrap() as f32,
                        })
                        .collect(),
                })
                .collect();
            let expected: Vec<&str> =
                case["expected_lines"].as_array().unwrap().iter().map(|v| v.as_str().unwrap()).collect();
            let result = lines(&Transcript { language, segments });
            assert_eq!(texts(&result), expected, "{name}: lines");
        }
        for case in fixture["score_cases"].as_array().unwrap() {
            let name = case["name"].as_str().unwrap();
            let words = Words::of(case["language"].as_str().unwrap());
            let at = case["at"].as_u64().unwrap() as usize;
            let make_line = |arr: &serde_json::Value| -> Vec<Word> {
                arr.as_array()
                    .unwrap()
                    .iter()
                    .enumerate()
                    .map(|(i, v)| Word {
                        text: v.as_str().unwrap().to_string(),
                        start: i as u64 * 350,
                        end: i as u64 * 350 + 300,
                        p: 0.9,
                    })
                    .collect()
            };
            let a = make_line(&case["line_a"]);
            let b = make_line(&case["line_b"]);
            let refs_a: Vec<&Word> = a.iter().collect();
            let refs_b: Vec<&Word> = b.iter().collect();
            let sa = score(&refs_a, at, &words);
            let sb = score(&refs_b, at, &words);
            assert!((sa - sb).abs() < 1e-5, "{name}: score {sa} != {sb}");
        }
        for case in fixture["bare_cases"].as_array().unwrap() {
            let input = case["input"].as_str().unwrap();
            let expected = case["expected"].as_str().unwrap();
            assert_eq!(bare(input), expected, "bare({input:?})");
        }
        for case in fixture["ends_sentence_cases"].as_array().unwrap() {
            let words = Words::of(case["language"].as_str().unwrap());
            let word = case["word"].as_str().unwrap();
            let expected = case["expected"].as_bool().unwrap();
            assert_eq!(words.ends_sentence(word), expected, "ends_sentence({word:?})");
        }
    }

    #[test]
    fn the_silences_whisper_cpp_marks_are_left_out() {
        let mut t = transcript("en", vec![said("Hello there everyone.", 0, 300, 20)]);
        t.segments.push(Segment { start: 2_000, end: 9_000, text: "[BLANK_AUDIO]".into(), words: vec![] });
        assert_eq!(texts(&lines(&t)), ["Hello there everyone."]);
    }
}
