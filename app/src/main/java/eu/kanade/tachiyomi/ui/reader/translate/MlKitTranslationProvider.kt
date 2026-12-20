package eu.kanade.tachiyomi.ui.reader.translate

import com.google.android.gms.tasks.Task
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * On-device ML Kit translation. No network and no rate limit once the
 * language models are downloaded (about 30 MB per language, fetched on first
 * use), so it is the last fallback when every free online endpoint refuses.
 * Quality is below the online providers.
 */
class MlKitTranslationProvider : TranslationProvider {

    private val translators = mutableMapOf<Pair<String, String>, Translator>()

    override suspend fun translate(
        texts: List<String>,
        sourceLanguage: String,
        targetLanguage: String,
    ): List<String> {
        val source = resolveSource(sourceLanguage, texts)
            ?: throw IOException("ML Kit offline: unsupported source language $sourceLanguage")
        val target = TranslateLanguage.fromLanguageTag(targetLanguage.lowercase())
            ?: throw IOException("ML Kit offline: unsupported target language $targetLanguage")
        if (source == target) return texts

        val translator = synchronized(translators) {
            translators.getOrPut(source to target) {
                Translation.getClient(
                    TranslatorOptions.Builder()
                        .setSourceLanguage(source)
                        .setTargetLanguage(target)
                        .build(),
                )
            }
        }
        try {
            translator.downloadModelIfNeeded().awaitTask()
        } catch (error: Exception) {
            throw IOException("ML Kit offline: model download failed (${error.message})", error)
        }
        return texts.map { text ->
            if (text.isBlank()) {
                text
            } else {
                try {
                    translator.translate(text).awaitTask()
                } catch (error: Exception) {
                    throw IOException("ML Kit offline: translation failed (${error.message})", error)
                }
            }
        }
    }

    /**
     * ML Kit needs an explicit source language. When the setting is auto, the
     * script of the OCR text decides, which covers the manga, manhwa and
     * manhua cases the OCR scripts support.
     */
    private fun resolveSource(sourceLanguage: String, texts: List<String>): String? {
        if (sourceLanguage != TranslationProvider.AUTO) {
            return TranslateLanguage.fromLanguageTag(sourceLanguage.lowercase())
        }
        val joined = texts.joinToString(" ")
        return when {
            joined.any { it in '\u3040'..'\u30FF' } -> TranslateLanguage.JAPANESE
            joined.any { it in '\uAC00'..'\uD7AF' } -> TranslateLanguage.KOREAN
            joined.any { it in '\u4E00'..'\u9FFF' } -> TranslateLanguage.CHINESE
            joined.any { it.isLetter() } -> TranslateLanguage.ENGLISH
            else -> null
        }
    }

    private suspend fun <T> Task<T>.awaitTask(): T =
        suspendCancellableCoroutine { continuation ->
            addOnSuccessListener { continuation.resume(it) }
            addOnFailureListener { continuation.resumeWithException(it) }
        }
}
