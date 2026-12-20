package eu.kanade.tachiyomi.ui.reader.translate

/**
 * Locked terms for one series: character names, places, techniques and
 * honorifics that must come out the same on every page and chapter.
 *
 * Terms are written one per line as `original = translation`. Before a text
 * is sent to a provider, each locked term is swapped for an inert
 * placeholder the provider passes through untouched, then swapped back to
 * the locked translation afterwards, so a name can never drift in spelling
 * halfway through a chapter.
 */
class TranslationGlossary(terms: Map<String, String>) {

    // Longest first, so a multi-word term wins over a word inside it.
    private val terms = terms.entries
        .filter { it.key.isNotBlank() && it.value.isNotBlank() }
        .sortedByDescending { it.key.length }

    val isEmpty: Boolean get() = terms.isEmpty()

    fun toMap(): Map<String, String> = terms.associate { it.key to it.value }

    fun format(): String = terms.joinToString("\n") { "${it.key} = ${it.value}" }

    /** Replaces locked terms with placeholders; pair with [restore]. */
    fun protect(text: String): String {
        var result = text
        terms.forEachIndexed { index, (original, _) ->
            result = termPattern(original).replace(result, placeholder(index))
        }
        return result
    }

    fun restore(text: String): String {
        var result = text
        terms.forEachIndexed { index, (_, translation) ->
            result = result.replace(placeholder(index), translation, ignoreCase = true)
        }
        return result
    }

    companion object {
        fun parse(text: String): TranslationGlossary {
            val terms = linkedMapOf<String, String>()
            text.lineSequence().forEach { line ->
                val separator = line.indexOf('=')
                if (separator <= 0) return@forEach
                val original = line.substring(0, separator).trim()
                val translation = line.substring(separator + 1).trim()
                if (original.isNotEmpty() && translation.isNotEmpty()) {
                    terms[original] = translation
                }
            }
            return TranslationGlossary(terms)
        }

        /**
         * Name-like words worth locking as they are: capitalised words that
         * appear mid-sentence, where English capitalisation marks a proper
         * noun, or that keep recurring capitalised across the page.
         */
        fun collectNames(texts: List<String>): Set<String> {
            val midSentence = mutableSetOf<String>()
            val counts = mutableMapOf<String, Int>()
            texts.forEach { text ->
                var sentenceStart = true
                TOKEN_PATTERN.findAll(text).forEach { match ->
                    val token = match.value
                    if (NAME_PATTERN.matches(token) && token !in COMMON_WORDS) {
                        counts[token] = (counts[token] ?: 0) + 1
                        if (!sentenceStart) midSentence += token
                    }
                    sentenceStart = token.endsWith('.') || token.endsWith('!') || token.endsWith('?')
                }
            }
            return midSentence + counts.filterValues { it >= 3 }.keys
        }

        private fun placeholder(index: Int): String = "ZXQG${index}QXZ"

        private fun termPattern(original: String): Regex {
            val escaped = Regex.escape(original)
            // Word boundaries only make sense around Latin letters; CJK
            // terms match as plain substrings.
            val latin = original.any { it in 'a'..'z' || it in 'A'..'Z' }
            return if (latin) {
                Regex("""(?<![A-Za-z])$escaped(?![A-Za-z])""", RegexOption.IGNORE_CASE)
            } else {
                Regex(escaped)
            }
        }

        private val TOKEN_PATTERN = Regex("""\S+""")
        private val NAME_PATTERN = Regex("""[A-Z][a-z]{2,}""")
        private val COMMON_WORDS = setOf(
            "The", "And", "But", "What", "When", "Where", "Why", "How", "You",
            "Your", "This", "That", "With", "From", "Have", "Will", "Just",
        )
    }
}
