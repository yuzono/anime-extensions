package eu.kanade.tachiyomi.animeextension.all.duckstreams

import java.util.Locale

internal data class StreamLanguage(
    val code: String,
    val label: String,
)

private val LANGUAGE_ALIASES = mapOf(
    "en" to "en", "eng" to "en", "english" to "en",
    "ja" to "ja", "jpn" to "ja", "japanese" to "ja",
    "zh" to "zh", "zho" to "zh", "chi" to "zh", "chinese" to "zh", "mandarin" to "zh",
    "ko" to "ko", "kor" to "ko", "korean" to "ko",
    "hi" to "hi", "hin" to "hi", "hindi" to "hi",
    "fr" to "fr", "fre" to "fr", "fra" to "fr", "french" to "fr",
    "de" to "de", "ger" to "de", "deu" to "de", "german" to "de",
    "es" to "es", "spa" to "es", "spanish" to "es",
    "it" to "it", "ita" to "it", "italian" to "it",
    "pt" to "pt", "por" to "pt", "portuguese" to "pt", "brazilian" to "pt",
    "ru" to "ru", "rus" to "ru", "russian" to "ru",
    "ar" to "ar", "ara" to "ar", "arabic" to "ar",
    "nl" to "nl", "dut" to "nl", "nld" to "nl", "dutch" to "nl",
    "pl" to "pl", "pol" to "pl", "polish" to "pl",
    "tr" to "tr", "tur" to "tr", "turkish" to "tr",
    "th" to "th", "tha" to "th", "thai" to "th",
    "vi" to "vi", "vie" to "vi", "vietnamese" to "vi",
    "id" to "id", "ind" to "id", "indonesian" to "id",
    "ms" to "ms", "may" to "ms", "msa" to "ms", "malay" to "ms",
    "sv" to "sv", "swe" to "sv", "swedish" to "sv",
    "da" to "da", "dan" to "da", "danish" to "da",
    "no" to "no", "nor" to "no", "norwegian" to "no",
    "fi" to "fi", "fin" to "fi", "finnish" to "fi",
    "uk" to "uk", "ukr" to "uk", "ukrainian" to "uk",
    "he" to "he", "heb" to "he", "hebrew" to "he",
    "el" to "el", "gre" to "el", "ell" to "el", "greek" to "el",
    "fa" to "fa", "per" to "fa", "fas" to "fa", "persian" to "fa",
    "bn" to "bn", "ben" to "bn", "bengali" to "bn",
    "ta" to "ta", "tam" to "ta", "tamil" to "ta",
    "ur" to "ur", "urd" to "ur", "urdu" to "ur",
    "ro" to "ro", "rum" to "ro", "ron" to "ro", "romanian" to "ro",
    "cs" to "cs", "cze" to "cs", "ces" to "cs", "czech" to "cs",
    "hu" to "hu", "hun" to "hu", "hungarian" to "hu",
    "hr" to "hr", "hrv" to "hr", "croatian" to "hr",
    "sr" to "sr", "srp" to "sr", "serbian" to "sr",
)

private val LANGUAGE_LABELS = mapOf(
    "en" to "English", "ja" to "Japanese", "zh" to "Chinese", "ko" to "Korean",
    "hi" to "Hindi", "fr" to "French", "de" to "German", "es" to "Spanish",
    "it" to "Italian", "pt" to "Portuguese", "ru" to "Russian", "ar" to "Arabic",
    "nl" to "Dutch", "pl" to "Polish", "tr" to "Turkish", "th" to "Thai",
    "vi" to "Vietnamese", "id" to "Indonesian", "ms" to "Malay", "sv" to "Swedish",
    "da" to "Danish", "no" to "Norwegian", "fi" to "Finnish", "uk" to "Ukrainian",
    "he" to "Hebrew", "el" to "Greek", "fa" to "Persian", "bn" to "Bengali",
    "ta" to "Tamil", "ur" to "Urdu", "ro" to "Romanian", "cs" to "Czech",
    "hu" to "Hungarian", "hr" to "Croatian", "sr" to "Serbian",
)

private val LANGUAGE_TOKEN_REGEX = Regex(
    "(?i)(?<![a-z0-9])([a-z]{2,3}|english|japanese|chinese|mandarin|korean|hindi|french|german|spanish|italian|portuguese|brazilian|russian|arabic|dutch|polish|turkish|thai|vietnamese|indonesian|malay|swedish|danish|norwegian|finnish|ukrainian|hebrew|greek|persian|bengali|tamil|urdu|romanian|czech|hungarian|croatian|serbian)(?![a-z0-9])",
)
private val SUBTITLE_MARKER_REGEX = Regex("(?i)^[ \\t\\]\\[(){}._-]*(?:sub|subs|subtitle|subtitles)\\b")
private val SUBTITLE_SECTION_MARKER_REGEX = Regex("(?i)(?:^|[\\s|;,/(\\[])(?:sub|subs|subtitle|subtitles)\\s*[:=-]")
private val AUDIO_SECTION_MARKER_REGEX = Regex("(?i)(?:^|[\\s|;,/(\\[])(?:audio|dub|language|lang)\\s*[:=-]")
private val AMBIGUOUS_SHORT_CODES = setOf("hi", "he", "it", "no")
private val LANGUAGE_CODE_REGEX = Regex("[a-z]{2,3}")
private val DUAL_AUDIO_REGEX = Regex("(?i)\\b(?:dual[ -]?audio|multi[ -]?audio)\\b")
private val EXPLICIT_LANG_BEFORE_REGEX = Regex("(?i)(?:language|lang|audio|dub)\\s*[:=]?\\s*$")
private val EXPLICIT_LANG_AFTER_REGEX = Regex("(?i)^\\s*(?:audio|dub)\\b")

internal fun detectStreamLanguages(texts: List<String>): List<StreamLanguage> {
    val found = LinkedHashMap<String, StreamLanguage>()
    for (text in texts) {
        for (match in LANGUAGE_TOKEN_REGEX.findAll(text)) {
            val rawToken = match.value.lowercase(Locale.ROOT)
            val code = LANGUAGE_ALIASES[rawToken] ?: continue
            if (rawToken in AMBIGUOUS_SHORT_CODES && match.value != match.value.uppercase(Locale.ROOT)) {
                val beforeText = text.substring(0, match.range.first)
                val before = beforeText.takeLast(1)
                val afterText = text.substring(match.range.last + 1)
                val after = afterText.take(1)
                val wrapped = before in setOf("[", "(", "{", "_") && after in setOf("]", ")", "}", "_")
                val explicitContext = EXPLICIT_LANG_BEFORE_REGEX.containsMatchIn(beforeText) ||
                    EXPLICIT_LANG_AFTER_REGEX.containsMatchIn(afterText)
                if (!wrapped && !explicitContext) continue
            }
            val lineStart = text.lastIndexOf('\n', (match.range.first - 1).coerceAtLeast(0))
                .let { idx -> if (match.range.first == 0 || idx < 0) 0 else idx + 1 }
            val lineBefore = text.substring(lineStart, match.range.first)
            val lastSubSection = SUBTITLE_SECTION_MARKER_REGEX.findAll(lineBefore).lastOrNull()?.range?.first ?: -1
            val lastAudioSection = AUDIO_SECTION_MARKER_REGEX.findAll(lineBefore).lastOrNull()?.range?.first ?: -1
            if (lastSubSection > lastAudioSection) continue
            val followingText = text.substring(match.range.last + 1)
            if (SUBTITLE_MARKER_REGEX.containsMatchIn(followingText)) continue
            if (code !in found) {
                found[code] = StreamLanguage(code, LANGUAGE_LABELS[code] ?: code.uppercase(Locale.ROOT))
            }
        }
    }
    return found.values.toList()
}

internal fun preferredLanguageMatches(
    languages: List<StreamLanguage>,
    preferredLanguage: String,
): Boolean {
    val priority = languagePriority(preferredLanguage)
    if (priority.isEmpty()) return false
    return languages.any { it.code in priority }
}

internal fun languageCode(value: String): String? {
    val base = value.trim().lowercase(Locale.ROOT)
        .substringBefore('[')
        .substringBefore('(')
        .trim()
        .replace('_', '-')
        .substringBefore('-')
        .substringBefore(' ')
    return LANGUAGE_ALIASES[base] ?: base.takeIf { LANGUAGE_CODE_REGEX.matches(it) }
}

/** Parses a preference list such as `en, ja` into distinct language codes in priority order. */
internal fun languagePriority(value: String): List<String> = value.split(',', ';', '|', ' ', '\t', '\n')
    .mapNotNull { languageCode(it) }
    .distinct()

internal fun languagePriorityRank(language: String, priority: List<String>): Int {
    if (priority.isEmpty()) return 0
    val code = languageCode(language) ?: return priority.size
    val index = priority.indexOf(code)
    return if (index >= 0) index else priority.size
}

internal val LANGUAGE_TAG_REGEX = Regex("(?i)^[a-z]{2,3}(?:[-_][a-z0-9]{2,8})*$")

internal fun isValidLanguageTag(value: String): Boolean = value.isBlank() || LANGUAGE_TAG_REGEX.matches(value.trim())

/** Accepts blank (inherit) or a comma/space separated priority list such as `en, ja, pt-BR`. */
internal fun isValidLanguagePriorityList(value: String): Boolean {
    val trimmed = value.trim()
    if (trimmed.isEmpty()) return true
    val tokens = trimmed.split(',', ';', '|', ' ', '\t', '\n')
        .map(String::trim)
        .filter(String::isNotEmpty)
    return tokens.isNotEmpty() && tokens.all { LANGUAGE_TAG_REGEX.matches(it) }
}

internal fun String.matchesLanguage(language: String): Boolean = languageCode(this) != null && languageCode(this) == languageCode(language)

internal fun languageLabel(
    languages: List<StreamLanguage>,
    texts: List<String>,
    compact: Boolean = false,
): String? {
    val labels = languages.map { if (compact) it.code.uppercase(Locale.ROOT) else it.label }.distinct()
    val dualAudio = texts.any { DUAL_AUDIO_REGEX.containsMatchIn(it) }
    val separator = if (compact) "/" else " / "
    return when {
        labels.isEmpty() && dualAudio -> "Dual audio"
        labels.isEmpty() -> null
        dualAudio -> "${labels.joinToString(separator)} • Dual audio"
        else -> labels.joinToString(separator)
    }
}
