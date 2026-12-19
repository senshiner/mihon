package eu.kanade.tachiyomi.ui.reader.translate

/**
 * Translates OCR text blocks. Implementations may hit the network, so callers must
 * invoke this off the main thread.
 */
interface TranslationProvider {

    /**
     * @param texts source texts, in order
     * @param sourceLanguage BCP-47-ish code, or [AUTO] to detect
     * @param targetLanguage language code to translate into
     * @return translated texts in the same order and size as [texts]
     */
    suspend fun translate(texts: List<String>, sourceLanguage: String, targetLanguage: String): List<String>

    companion object {
        const val AUTO = "auto"
    }
}
