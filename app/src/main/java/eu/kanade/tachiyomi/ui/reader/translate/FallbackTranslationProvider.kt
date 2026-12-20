package eu.kanade.tachiyomi.ui.reader.translate

import java.io.IOException

/**
 * Free endpoints rate-limit without warning, so providers are tried in order
 * until one answers: Google first, then DeepL, then Bing, which rejects many
 * non-browser clients. If all fail, every reason is reported for diagnosis.
 */
class FallbackTranslationProvider(
    private val providers: List<TranslationProvider> = listOf(
        GoogleTranslationProvider(),
        DeepLTranslationProvider(),
        BingTranslationProvider(),
    ),
) : TranslationProvider {

    override suspend fun translate(
        texts: List<String>,
        sourceLanguage: String,
        targetLanguage: String,
    ): List<String> {
        val failures = mutableListOf<String>()
        for (provider in providers) {
            try {
                return provider.translate(texts, sourceLanguage, targetLanguage)
            } catch (error: IOException) {
                failures += error.message ?: "translation failed"
            }
        }
        throw IOException(failures.joinToString("; fallback also failed: "))
    }
}
