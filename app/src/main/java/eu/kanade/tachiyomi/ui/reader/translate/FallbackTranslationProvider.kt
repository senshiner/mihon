package eu.kanade.tachiyomi.ui.reader.translate

import java.io.IOException

/**
 * Free endpoints rate-limit without warning, so providers are tried in order
 * until one answers: Google first, then DeepL, then Bing, which rejects many
 * non-browser clients, and finally on-device ML Kit, which needs no
 * network and cannot rate-limit. If all fail, every reason is reported for diagnosis.
 */
class FallbackTranslationProvider(
    private val providers: List<TranslationProvider> = listOf(
        GoogleTranslationProvider(),
        DeepLTranslationProvider(),
        BingTranslationProvider(),
        MlKitTranslationProvider(),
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
                val translated = provider.translate(texts, sourceLanguage, targetLanguage)
                // Some providers answer 200 with the source text untouched
                // (DeepL oneshot does this for unsupported targets). That is
                // a failure wearing a success costume: fall through.
                val unchanged = translated.size == texts.size && translated.indices.all { i ->
                    translated[i].trim().equals(texts[i].trim(), ignoreCase = true)
                }
                if (unchanged && texts.any { it.any(Char::isLetter) }) {
                    failures += "provider returned source text unchanged"
                    continue
                }
                return translated
            } catch (error: IOException) {
                failures += error.message ?: "translation failed"
            }
        }
        throw IOException(failures.joinToString("; fallback also failed: "))
    }
}
