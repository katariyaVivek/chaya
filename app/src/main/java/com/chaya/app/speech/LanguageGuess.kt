package com.chaya.app.speech

/**
 * Which language a transcript is in, from its letters and its commonest little words, for a model that hears several and
 * doesn't say which it heard (Cohere Transcribe, Parakeet): for the subtitle file's language and the line rules
 * ([SpeechLines]); "und" when it can't tell. Plain Kotlin; Windows' `speech::language` is the same but for Russian and
 * Ukrainian, which only Parakeet hears.
 */
object LanguageGuess {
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
    )

    fun of(text: String): String {
        val lower = text.lowercase()
        val letters = lower.filter { it.isLetter() }
        if (letters.isEmpty()) return "und"
        fun count(vararg ranges: CharRange) = letters.count { c -> ranges.any { c in it } }
        // A script that is a third of the letters is the language's own; the rest is names and borrowed words
        fun much(count: Int) = count * 3 > letters.length
        val kana = count('\u3040'..'\u30FF')
        val han = count('\u3400'..'\u4DBF', '\u4E00'..'\u9FFF')
        when {
            much(count('\u1100'..'\u11FF', '\uAC00'..'\uD7AF')) -> return "ko"
            // About half of written Japanese is kana; Chinese has none but in a name
            much(kana + han) -> return if (kana * 3 > han) "ja" else "zh"
            much(count('\u0370'..'\u03FF', '\u1F00'..'\u1FFF')) -> return "el"
            much(count('\u0600'..'\u06FF', '\u0750'..'\u077F')) -> return "ar"
        }
        val cyrillic = letters.count { it in 'а'..'я' || it in "ёіїєґ" }
        val words = lower.split(Regex("[^\\p{L}']+")).filter { it.isNotEmpty() }
        if (cyrillic * 2 > letters.length) {
            // Ukrainian has і, ї, є and ґ; Russian has ы, э and ъ
            val uk = letters.count { it in "іїєґ" }
            val ru = letters.count { it in "ыэъё" }
            if (uk != ru) return if (uk > ru) "uk" else "ru"
            return best(words, listOf("ru", "uk")) ?: "ru"
        }
        return best(words, common.keys.filter { it != "ru" && it != "uk" }) ?: "und"
    }

    private fun best(words: List<String>, among: List<String>): String? =
        among.map { lang -> lang to words.count { it in common.getValue(lang) } }
            .maxByOrNull { it.second }?.takeIf { it.second > 0 }?.first
}
