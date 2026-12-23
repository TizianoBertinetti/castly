package com.personal.castly.core.stream

/**
 * Qué se entiende del nombre y el idioma de una pista de audio o subtítulos. Lo comparten HLS, DASH y
 * los subtítulos que da la página, para que las tres fuentes elijan con el mismo criterio.
 */
internal object TrackLanguage {

    private val SPANISH_CODE = Regex("""(^|[^a-z])(es|spa)([^a-z]|$)""")
    private val SPANISH_WORDS = listOf("españ", "espan", "spanish", "latino", "castellano")
    private val LATIN_CODES = setOf("es-419", "es-mx", "es-ar", "es-la", "es-us", "es-co", "es-cl", "es-pe", "es-uy")

    /** Audio que describe la imagen o la comenta: nunca es el que se quiere escuchar por defecto. */
    private val SECONDARY_WORDS = listOf(
        "audiodescrip", "audio descrip", "descriptive", "descripción de audio", "described video", "commentary", "comentarios"
    )
    private val FORCED_WORDS = listOf("forced", "forzad")

    /** Nombres que pone el empaquetador ("stream_9", "audio_1") y no le dicen nada a nadie. */
    private val GENERIC_NAME = Regex("""^(stream|track|audio|aac|subtitles?|subs?|text|default|und|undefined|null)?[\s_.#-]*\d*$""")

    fun isSecondaryName(name: String?): Boolean = name.orEmpty().lowercase().let { n -> SECONDARY_WORDS.any { it in n } }

    fun isForcedName(name: String?): Boolean = name.orEmpty().lowercase().let { n -> FORCED_WORDS.any { it in n } }

    fun isGenericName(name: String?): Boolean = GENERIC_NAME.matches(name.orEmpty().trim().lowercase())

    /** 3 = español latino, 2 = otro español, 0 = otro idioma o no se sabe. */
    fun spanishLevel(language: String?, name: String?): Int {
        val lang = language.orEmpty().trim().lowercase().replace('_', '-')
        val label = name.orEmpty().lowercase()
        val spanish = lang == "es" || lang == "esp" || lang.startsWith("es-") || lang.startsWith("spa") ||
            SPANISH_WORDS.any { it in label } || SPANISH_WORDS.any { it in lang } || SPANISH_CODE.containsMatchIn(label)
        return when {
            !spanish -> 0
            lang in LATIN_CODES || LATIN_CODES.any { it in label } || "latin" in label || "latin" in lang || "419" in label -> 3
            else -> 2
        }
    }

    /** El nombre para mostrar: el del sitio si dice algo; si no, el idioma. */
    fun displayName(name: String?, language: String?, fallback: String): String =
        name?.trim()?.takeIf { !isGenericName(it) } ?: readableLanguageLabel(language) ?: name?.trim()?.takeIf { it.isNotEmpty() } ?: fallback

    /** Distingue etiquetas repetidas agregando los canales o un número. */
    fun uniqueLabels(labels: List<Pair<String, Int?>>): List<String> {
        val repeated = labels.groupingBy { it.first }.eachCount()
        val used = HashMap<String, Int>()
        return labels.map { (label, channels) ->
            val named = if (repeated.getValue(label) > 1 && channels != null && channels > 2) "$label (${channels - 1}.1)" else label
            val n = (used[named] ?: 0) + 1
            used[named] = n
            if (n == 1) named else "$named $n"
        }
    }

    // Palabras muy frecuentes que casi no existen en los otros idiomas
    private val COMMON_WORDS = mapOf(
        "es" to setOf("que", "los", "las", "una", "por", "está", "pero", "qué", "muy", "aquí", "usted", "bien", "esto", "eso", "y", "el"),
        "en" to setOf("the", "you", "and", "is", "it", "that", "what", "this", "was", "are", "have", "not"),
        "pt" to setOf("não", "você", "uma", "isso", "está", "mas", "muito", "são", "os", "ele", "em", "um"),
        "fr" to setOf("je", "vous", "est", "les", "pas", "c'est", "une", "des", "et", "il", "nous", "dans"),
        "it" to setOf("che", "non", "è", "il", "sono", "una", "per", "di", "questo", "della", "ho", "gli"),
        "de" to setOf("ich", "sie", "das", "ist", "nicht", "und", "die", "der", "wir", "ein", "zu", "es")
    )
    private val WORD = Regex("""[\p{L}']+""")

    /** Idioma de unos subtítulos que la página no identificó; null si no queda claro. */
    fun guess(cues: List<Subtitles.Cue>): String? {
        val words = cues.asSequence().take(400).flatMap { WORD.findAll(it.text.lowercase()) }.map { it.value }.take(3_000).toList()
        if (words.size < 30) return null
        val ranked = COMMON_WORDS.map { (lang, common) -> lang to words.count { it in common } }.sortedByDescending { it.second }
        val (lang, hits) = ranked[0]
        return lang.takeIf { hits * 100 >= words.size * 8 && hits * 10 >= ranked[1].second * 13 }
    }
}
