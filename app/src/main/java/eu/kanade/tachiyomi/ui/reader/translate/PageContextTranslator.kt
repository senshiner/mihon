package eu.kanade.tachiyomi.ui.reader.translate

import java.io.IOException
import kotlin.math.min

/**
 * Translates a whole page as one conversation instead of isolated bubbles, so
 * words whose meaning depends on their neighbours (phrasal verbs, pronouns,
 * tone) are resolved with the surrounding dialogue in view.
 *
 * Blocks are first put in reading order, then sent as a single numbered text
 * through the provider chain. The numbers map each translated segment back to
 * its block. When a provider mangles the markers so the mapping cannot be
 * trusted, that group falls back to translating its blocks one by one.
 */
class PageContextTranslator(
    private val provider: TranslationProvider = FallbackTranslationProvider(),
) {

    /**
     * @return blocks in reading order paired with their translations
     */
    suspend fun translate(
        blocks: List<OcrBlock>,
        sourceLanguage: String,
        targetLanguage: String,
        glossary: TranslationGlossary = TranslationGlossary(emptyMap()),
        previousContext: List<String> = emptyList(),
        memory: MutableMap<String, String> = mutableMapOf(),
    ): List<Pair<OcrBlock, String>> {
        if (blocks.isEmpty()) return emptyList()
        val ordered = readingOrder(blocks.map { it.copy(text = normalizeOcrText(it.text)) }, sourceLanguage)
        val results = mutableListOf<Pair<OcrBlock, String>>()
        for (group in contextGroups(ordered)) {
            val translations = translateGroupInContext(
                group,
                sourceLanguage,
                targetLanguage,
                glossary,
                previousContext,
            ) ?: provider.translate(
                texts = group.map { glossary.protect(it.text) },
                sourceLanguage = sourceLanguage,
                targetLanguage = targetLanguage,
            ).map { glossary.restore(it) }
            group.forEachIndexed { index, block ->
                // A line seen before in this chapter keeps its first
                // translation, so repeated lines never change wording.
                val translation = memory.getOrPut(block.text) {
                    translations.getOrElse(index) { block.text }
                }
                results += block to translation
            }
        }
        return results
    }

    /**
     * One request carrying every block of the group, each preceded by its
     * number marker. Returns null when the reply cannot be mapped back
     * exactly, so the caller can fall back instead of misplacing text.
     */
    private suspend fun translateGroupInContext(
        group: List<OcrBlock>,
        sourceLanguage: String,
        targetLanguage: String,
        glossary: TranslationGlossary,
        previousContext: List<String>,
    ): List<String>? {
        // Earlier pages ride along as unnumbered context the provider reads
        // but the parser discards, so pronouns and tone carry across pages
        // without the context ever landing in a bubble.
        val context = previousContext.joinToString("\n").takeLast(MAX_PREVIOUS_CONTEXT_CHARS)
        val numbered = group.mapIndexed { index, block ->
            marker(index + 1) + "\n" + glossary.protect(block.text)
        }.joinToString("\n")
        val request = if (context.isBlank()) numbered else context + "\n" + numbered
        val reply = try {
            provider.translate(
                texts = listOf(request),
                sourceLanguage = sourceLanguage,
                targetLanguage = targetLanguage,
            ).firstOrNull()
        } catch (error: IOException) {
            // The per-block fallback gets its own chance through the chain;
            // if that also fails, its error is the one worth reporting.
            return null
        } ?: return null
        return parseNumbered(reply, group.size)?.map { glossary.restore(it) }
    }

    private fun parseNumbered(reply: String, expected: Int): List<String>? {
        val allMatches = MARKER_PATTERN.findAll(reply).toList()
        val firstIndex = allMatches.indexOfFirst { it.groupValues[1] == "1" }
        if (firstIndex < 0) return null
        val matches = allMatches.drop(firstIndex)
        if (matches.size != expected) return null
        val numbers = matches.map { it.groupValues[1].toIntOrNull() }
        if (numbers != (1..expected).toList()) return null
        val segments = matches.mapIndexed { index, match ->
            val start = match.range.last + 1
            val end = matches.getOrNull(index + 1)?.range?.first ?: reply.length
            reply.substring(start, end).trim()
        }
        // A blank segment means the provider dropped or merged a bubble;
        // mapping the rest would put words in the wrong bubbles.
        if (segments.any { it.isEmpty() }) return null
        return segments
    }

    /**
     * Splits a long page into consecutive groups that fit one request, so
     * nearby bubbles still share context without exceeding provider limits.
     */
    private fun contextGroups(ordered: List<OcrBlock>): List<List<OcrBlock>> {
        val groups = mutableListOf<List<OcrBlock>>()
        var group = mutableListOf<OcrBlock>()
        var chars = 0
        for (block in ordered) {
            val blockChars = block.text.length + MARKER_CHARS
            if (group.isNotEmpty() && chars + blockChars > MAX_CONTEXT_CHARS) {
                groups += group
                group = mutableListOf()
                chars = 0
            }
            group += block
            chars += blockChars
        }
        if (group.isNotEmpty()) groups += group
        return groups
    }

    /**
     * Comic lettering is usually all caps, and machine translators handle
     * shouting text badly: idioms go literal ("make the train" became a
     * training session) and the result comes back in caps too. Sentence-case
     * mostly-uppercase text before sending it, and rejoin words hyphenated
     * across lines.
     */
    private fun normalizeOcrText(text: String): String {
        val rejoined = fixIdioms(
            text.replace(Regex("-\\s+"), "").replace(Regex("\\s+"), " ").trim(),
        )
        val letters = rejoined.filter { it.isLetter() }
        if (letters.isEmpty()) return rejoined
        val uppercaseRatio = letters.count { it.isUpperCase() }.toFloat() / letters.length
        if (uppercaseRatio < 0.7f) return rejoined
        val lowered = rejoined.lowercase()
        return lowered.replaceFirstChar { it.uppercaseChar() }
    }

    /**
     * A few English idioms machine translators reliably mangle word by word.
     * Rewriting them to their plain meaning first ("make the 9 o'clock
     * train" -> "catch the 9 o'clock train") fixes the whole sentence.
     */
    private fun fixIdioms(text: String): String {
        var result = text
        result = result.replace(
            Regex("(?i)\\bmake (the [^,.!?]*?\\b(?:train|bus|flight|plane|ferry|tram))\\b"),
            "catch \$1",
        )
        result = result.replace(Regex("(?i)\\bmake it in time\\b"), "arrive in time")
        result = result.replace(
            Regex("(?i)\\bmiss the (train|bus|flight|plane|ferry|tram)\\b"),
            "be too late for the \$1",
        )
        result = IdiomDictionary.apply(result)
        return result
    }

    companion object {
        // Fits the strictest provider in the chain (Bing rejects long single
        // requests) while covering a typical page of dialogue in one group.
        private const val MAX_CONTEXT_CHARS = 900
        private const val MAX_PREVIOUS_CONTEXT_CHARS = 400
        private const val MARKER_CHARS = 12
        private val MARKER_PATTERN = Regex("""@@@\s*(\d+)\s*@@@""")

        private fun marker(number: Int): String = "@@@$number@@@"

        /**
         * Top to bottom by row; within a row right to left for Japanese manga
         * and left to right otherwise. Tall vertical text columns overlap
         * into one row, which the right-to-left sort then reads in column
         * order.
         */
        fun readingOrder(blocks: List<OcrBlock>, sourceLanguage: String): List<OcrBlock> {
            val rightToLeft = when (sourceLanguage.lowercase()) {
                "ja" -> true
                TranslationProvider.AUTO -> blocks.any { block ->
                    block.text.any { it in '\u3040'..'\u30FF' }
                }
                else -> false
            }
            val rows = mutableListOf<MutableList<OcrBlock>>()
            for (block in blocks.sortedBy { it.bounds.top }) {
                val row = rows.lastOrNull()
                if (row != null && row.any { sharesRow(it, block) }) {
                    row += block
                } else {
                    rows += mutableListOf(block)
                }
            }
            return rows.flatMap { row ->
                if (rightToLeft) {
                    row.sortedByDescending { it.bounds.left }
                } else {
                    row.sortedBy { it.bounds.left }
                }
            }
        }

        private fun sharesRow(first: OcrBlock, second: OcrBlock): Boolean {
            val overlap = min(first.bounds.bottom, second.bounds.bottom) -
                maxOf(first.bounds.top, second.bounds.top)
            val shorterHeight = min(first.bounds.height(), second.bounds.height())
            return shorterHeight > 0 && overlap > shorterHeight / 2
        }
    }
}
