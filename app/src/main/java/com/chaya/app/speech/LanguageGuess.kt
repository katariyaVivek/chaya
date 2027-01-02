package com.chaya.app.speech

/**
 * Which language a transcript is in, from its letters and its commonest little words, for a model that hears several and
 * doesn't say which it heard (Cohere Transcribe, Parakeet): for the subtitle file's language and the line rules
 * ([SpeechLines]); [UNKNOWN] when it can't tell. Plain Kotlin; Windows' `speech::language` tells only Cohere
 * Transcribe's languages apart, as it has no Parakeet.
 */
object LanguageGuess {
    /** What a file is tagged when its language can't be told. */
    const val UNKNOWN = "und"

    private val common = mapOf(
        "en" to setOf("the", "and", "is", "you", "that", "it", "of", "to", "what", "this", "i", "we", "was", "for"),
        "de" to setOf("der", "die", "und", "das", "ist", "nicht", "ich", "sie", "es", "ein", "zu", "mit", "wir", "auf"),
        "fr" to setOf("le", "la", "et", "les", "est", "je", "vous", "pas", "que", "une", "des", "il", "nous", "ce"),
        "es" to setOf("el", "la", "que", "y", "es", "los", "no", "en", "un", "por", "con", "para", "una", "se"),
        "it" to setOf("il", "che", "e", "di", "non", "la", "un", "è", "per", "sono", "con", "una", "mi", "ho"),
        "pt" to setOf("o", "que", "e", "não", "de", "um", "uma", "é", "com", "para", "os", "você", "eu", "se"),
        "nl" to setOf("de", "het", "een", "en", "is", "niet", "ik", "je", "dat", "van", "wat", "we", "zijn", "op"),
        "pl" to setOf("nie", "i", "w", "to", "się", "na", "jest", "że", "z", "co", "jak", "ja", "tak", "do"),
        "vi" to setOf("là", "và", "của", "có", "không", "tôi", "một", "được", "cho", "này", "những", "người", "bạn", "đã"),
        "ru" to setOf("и", "не", "в", "что", "на", "я", "это", "он", "с", "как", "мы", "вы", "но", "так"),
        "uk" to setOf("і", "не", "в", "що", "на", "я", "це", "він", "з", "як", "ми", "ви", "але", "так"),
        "bg" to setOf("и", "не", "в", "че", "на", "аз", "това", "той", "с", "как", "ние", "вие", "но", "са", "да", "се", "за", "от", "е", "ще"),
        "sv" to setOf("och", "att", "det", "är", "jag", "som", "på", "en", "av", "för", "inte", "med", "den", "har"),
        "da" to setOf("og", "at", "det", "er", "jeg", "som", "på", "en", "af", "for", "ikke", "med", "den", "har"),
        "fi" to setOf("ja", "on", "ei", "se", "että", "hän", "minä", "oli", "ovat", "mutta", "kun", "niin", "mitä", "joka"),
        "et" to setOf("ja", "on", "ei", "see", "et", "ta", "ma", "oli", "mis", "aga", "kui", "nii", "ka", "kes"),
        "cs" to setOf("a", "je", "se", "že", "na", "to", "v", "jsem", "si", "ale", "jak", "by", "co", "když"),
        "sk" to setOf("a", "je", "sa", "že", "na", "to", "v", "som", "si", "ale", "ako", "by", "čo", "keď"),
        "hr" to setOf("i", "je", "se", "da", "na", "to", "u", "sam", "što", "ali", "kako", "bi", "su", "za"),
        "sl" to setOf("in", "je", "se", "da", "na", "to", "v", "sem", "kaj", "ali", "kako", "bi", "so", "za"),
        "hu" to setOf("a", "az", "és", "nem", "hogy", "is", "egy", "van", "ez", "de", "meg", "volt", "már", "csak"),
        "ro" to setOf("și", "nu", "în", "este", "că", "o", "la", "pe", "cu", "un", "să", "din", "ce", "sunt"),
        "lt" to setOf("ir", "ne", "yra", "kad", "tai", "į", "su", "aš", "jis", "iš", "bet", "kaip", "buvo", "ar"),
        "lv" to setOf("un", "ir", "ne", "ka", "tas", "uz", "ar", "es", "viņš", "no", "bet", "kā", "bija", "par"),
        "mt" to setOf("u", "li", "ta", "huwa", "il", "ma", "dan", "fil", "kien", "għal", "hija", "jew", "minn", "biex"),
    )

    /** Letters that, among these languages, only it writes, or hardly any other does: each found counts as a word does. */
    private val letters = mapOf(
        "de" to "ß",
        "fr" to "êœùç",
        "es" to "ñ¿¡",
        "pt" to "ãõ",
        "it" to "ìò",
        "pl" to "łęśźń",
        "vi" to "ơưạảấầậắặẹếềệọốồộớờợụứừựỉịđ",
        "sv" to "å",
        "da" to "øæå",
        "et" to "õ",
        "cs" to "ěřů",
        "sk" to "ľĺŕôť",
        "hr" to "đć",
        "hu" to "őű",
        "ro" to "țșăţş",
        "lt" to "ėįųū",
        "lv" to "āēīķļņģ",
        "mt" to "ħġċ",
        "ru" to "ыэё",
        "uk" to "іїєґ",
        "bg" to "ъ",
    )

    private val cyrillic = setOf("ru", "uk", "bg")

    fun of(text: String): String {
        val lower = text.lowercase()
        val written = lower.filter { it.isLetter() }
        if (written.isEmpty()) return UNKNOWN
        fun count(vararg ranges: CharRange) = written.count { c -> ranges.any { c in it } }
        // A script that is a third of the letters is the language's own; the rest is names and borrowed words
        fun much(count: Int) = count * 3 > written.length
        val kana = count('\u3040'..'\u30FF')
        val han = count('\u3400'..'\u4DBF', '\u4E00'..'\u9FFF')
        when {
            much(count('\u1100'..'\u11FF', '\uAC00'..'\uD7AF')) -> return "ko"
            // About half of written Japanese is kana; Chinese has none but in a name
            much(kana + han) -> return if (kana * 3 > han) "ja" else "zh"
            much(count('\u0370'..'\u03FF', '\u1F00'..'\u1FFF')) -> return "el"
            much(count('\u0600'..'\u06FF', '\u0750'..'\u077F')) -> return "ar"
        }
        val words = lower.split(Regex("[^\\p{L}']+")).filter { it.isNotEmpty() }.groupingBy { it }.eachCount()
        val marks = lower.groupingBy { it }.eachCount()
        val isCyrillic = written.count { it in 'а'..'я' || it in "ёіїєґ" } * 2 > written.length
        val (language, score) = common.keys.filter { (it in cyrillic) == isCyrillic }.map { language ->
            language to common.getValue(language).sumOf { words[it] ?: 0 } + letters[language].orEmpty().sumOf { marks[it] ?: 0 }
        }.maxBy { it.second }
        return if (score > 0) language else if (isCyrillic) "ru" else UNKNOWN
    }
}
