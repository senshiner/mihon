package eu.kanade.tachiyomi.ui.reader.translate

import java.io.IOException

/**
 * Bing stays the primary provider; Google only runs when Bing fails, so a
 * Bing rejection (session, captcha, rate limit) does not lose the page. If
 * both fail, both reasons are reported for diagnosis.
 */
class FallbackTranslationProvider(
    private val primary: TranslationProvider = BingTranslationProvider(),
    private val fallback: TranslationProvider = GoogleTranslationProvider(),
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
