//! Which language a transcript is in, from its letters and its commonest little words, for a model that hears several
//! and does not say which it heard (Cohere Transcribe): it names the subtitle file and decides how lines are cut. Only
//! the languages that model knows are told apart. The phone's `LanguageGuess`, with more languages.

/// The commonest little words of the languages written in Latin letters.
const COMMON: [(&str, &[&str]); 9] = [
    ("en", &["the", "and", "is", "you", "that", "it", "of", "to", "what", "this", "i", "we", "was", "for"]),
    ("de", &["der", "die", "und", "das", "ist", "nicht", "ich", "sie", "es", "ein", "zu", "mit", "wir", "auf"]),
    ("fr", &["le", "la", "et", "les", "est", "je", "vous", "pas", "que", "une", "des", "il", "nous", "ce"]),
    ("es", &["el", "la", "que", "y", "es", "los", "no", "en", "un", "por", "con", "para", "una", "se"]),
    ("it", &["il", "che", "e", "di", "non", "la", "un", "è", "per", "sono", "con", "una", "mi", "ho"]),
    ("pt", &["o", "que", "e", "não", "de", "um", "uma", "é", "com", "para", "os", "você", "eu", "se"]),
    ("nl", &["de", "het", "een", "en", "is", "niet", "ik", "je", "dat", "van", "wat", "we", "zijn", "op"]),
    ("pl", &["nie", "i", "w", "to", "się", "na", "jest", "że", "z", "co", "jak", "ja", "tak", "do"]),
    ("vi", &["là", "và", "của", "có", "không", "tôi", "một", "được", "cho", "này", "những", "người", "bạn", "đã"]),
];

/// The language `text` is in ("en"), or "" when it can't be told.
pub fn guess(text: &str) -> &'static str {
    let text = text.to_lowercase();
    let (mut letters, mut kana, mut han, mut hangul, mut greek, mut arabic) = (0, 0, 0, 0, 0, 0);
    for c in text.chars().filter(|c| c.is_alphabetic()) {
        letters += 1;
        match c {
            '\u{3040}'..='\u{30FF}' => kana += 1,
            '\u{3400}'..='\u{4DBF}' | '\u{4E00}'..='\u{9FFF}' => han += 1,
            '\u{1100}'..='\u{11FF}' | '\u{AC00}'..='\u{D7AF}' => hangul += 1,
            '\u{0370}'..='\u{03FF}' | '\u{1F00}'..='\u{1FFF}' => greek += 1,
            '\u{0600}'..='\u{06FF}' | '\u{0750}'..='\u{077F}' => arabic += 1,
            _ => {}
        }
    }
    // A script that is a third of the letters is the language's own; the rest is names and borrowed words.
    let much = |count: usize| count * 3 > letters;
    if letters == 0 {
        return "";
    }
    if much(hangul) {
        return "ko";
    }
    if much(kana + han) {
        // About half of written Japanese is kana; Chinese has none but in a name.
        return if kana * 3 > han { "ja" } else { "zh" };
    }
    if much(greek) {
        return "el";
    }
    if much(arabic) {
        return "ar";
    }
    let words: Vec<&str> = text.split(|c: char| !c.is_alphabetic() && c != '\'').filter(|w| !w.is_empty()).collect();
    let count = |common: &[&str]| words.iter().filter(|w| common.contains(w)).count();
    // The first of those that tie, so the answer never depends on their order of arrival.
    COMMON
        .iter()
        .map(|(language, common)| (*language, count(common)))
        .fold(("", 0), |best, next| if next.1 > best.1 { next } else { best })
        .0
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn each_language_cohere_knows_is_told_from_a_sentence_of_it() {
        for (language, said) in [
            ("en", "And so, my fellow Americans, ask not what your country can do for you."),
            ("de", "Für die besten Aussichten auf Hongkong sollten Sie die Insel verlassen."),
            ("fr", "Je ne sais pas ce que vous voulez, mais nous avons une idée."),
            ("es", "No sé lo que quieres, pero los niños están en la casa con una amiga."),
            ("it", "Non so che cosa vuoi, ma la casa è vicina e sono con una amica."),
            ("pt", "Eu não sei o que você quer, mas a casa é perto e vou com uma amiga."),
            ("nl", "Ik weet niet wat je wilt, maar het huis is dichtbij en we zijn op tijd."),
            ("pl", "Nie wiem, co to jest, ale dom jest blisko i ja się nie boję."),
            ("vi", "Tôi không biết bạn muốn gì, nhưng đây là một ngôi nhà của những người bạn."),
            ("el", "Δεν ξέρω τι θέλεις, αλλά το σπίτι είναι κοντά στο Google."),
            ("ar", "لا أعرف ماذا تريد، لكن البيت قريب."),
            ("ko", "다리 및 수직 간격은 15m이며, 공사는 2011년 8월에 마무리되었으며"),
            ("ja", "インターネットで対的環境コースについて検索すると、おそらく現地企業の住所が出てくるでしょう"),
            ("zh", "这座桥的垂直净空高度为15米，于2011年8月竣工。"),
        ] {
            assert_eq!(guess(said), language, "{said}");
        }
    }

    #[test]
    fn nothing_to_tell_it_by_is_no_language() {
        assert_eq!(guess(""), "");
        assert_eq!(guess("15 - 2011!"), "");
        assert_eq!(guess("Pikachu Charizard"), "");
    }

    #[test]
    fn a_borrowed_name_does_not_change_the_language() {
        assert_eq!(guess("我们用 iPhone 和 Google 看东京のラーメン，这个很好吃，我们都很喜欢这家店"), "zh");
        assert_eq!(guess("The word 東京 is the name of the city, and it is in Japan."), "en");
    }
}
