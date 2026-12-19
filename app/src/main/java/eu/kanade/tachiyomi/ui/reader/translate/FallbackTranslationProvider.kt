package eu.kanade.tachiyomi.ui.reader.translate

import java.io.IOException

/**
 * Google is the primary provider because its free endpoint answers reliably;
 * Bing only runs when Google fails, since Bing rejects many non-browser
 * clients. If both fail, both reasons are reported for diagnosis.
 */
class FallbackTranslationProvider(
    private val primary: TranslationProvider = GoogleTranslationProvider(),
    private val fallback: TranslationProvider = BingTranslationProvider(),
) : TranslationProvider {

    override suspend fun translate(
        texts: List<String>,
        sourceLanguage: String,
        targetLanguage: String,
    ): List<String> {
        return try {
            primary.translate(texts, sourceLanguage, targetLanguage)
        } catch (primaryError: IOException) {
            try {
                fallback.translate(texts, sourceLanguage, targetLanguage)
            } catch (fallbackError: IOException) {
                throw IOException(
                    "${primaryError.message}; fallback also failed: ${fallbackError.message}",
                )
            }
        }
    }
}
