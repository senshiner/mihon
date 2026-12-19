package eu.kanade.tachiyomi.ui.reader.translate

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Free Bing web translator client, the same unofficial endpoint the Edge browser
 * translation feature uses. It needs no API key, but it is not a public API:
 * Microsoft can change or block it at any time, so this stays behind
 * [TranslationProvider] and every failure surfaces to the reader instead of
 * silently dropping text.
 */
class BingTranslationProvider(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build(),
) : TranslationProvider {

    private val json = Json { ignoreUnknownKeys = true }
    private val requestMutex = Mutex()
    private var lastRequestAt = 0L

    override suspend fun translate(
        texts: List<String>,
        sourceLanguage: String,
        targetLanguage: String,
    ): List<String> = withContext(Dispatchers.IO) {
        if (texts.isEmpty()) return@withContext emptyList()

        val results = MutableList(texts.size) { "" }
        // Bing rejects very long single requests; chunk by total characters and
        // keep requests serialized with a small gap to stay under its rate limit.
        var index = 0
        while (index < texts.size) {
            val chunk = mutableListOf<Int>()
            var chars = 0
            while (index < texts.size && chars + texts[index].length <= MAX_CHARS_PER_REQUEST) {
                chars += texts[index].length
                chunk += index
                index++
            }
            if (chunk.isEmpty()) {
                chunk += index
                index++
            }
            val translated = translateChunk(chunk.map { texts[it] }, sourceLanguage, targetLanguage)
            chunk.forEachIndexed { position, originalIndex ->
                results[originalIndex] = translated.getOrElse(position) { texts[originalIndex] }
            }
        }
        results
    }

    private suspend fun translateChunk(
        texts: List<String>,
        sourceLanguage: String,
        targetLanguage: String,
    ): List<String> {
        val body = FormBody.Builder()
            .add("fromLang", sourceLanguage.toBingLanguage())
            .add("to", targetLanguage.toBingLanguage())
            .add("text", texts.joinToString(SEPARATOR))
            .build()
        val request = Request.Builder()
            .url(ENDPOINT)
            .header("User-Agent", USER_AGENT)
            .post(body)
            .build()

        val responseBody = requestMutex.withLock {
            val wait = MIN_REQUEST_GAP_MS - (System.currentTimeMillis() - lastRequestAt)
            if (wait > 0) delay(wait)
            lastRequestAt = System.currentTimeMillis()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("Bing translation failed: HTTP ${response.code}")
                }
                response.body.string()
            }
        }

        val translated = parseResponse(responseBody)
            ?: throw IOException("Bing translation returned an unexpected response")
        val parts = translated.split(SEPARATOR)
        // The separator can be eaten by translation; fall back to per-text calls
        // only when the split does not line up, so ordering is never guessed.
        if (parts.size != texts.size && texts.size > 1) {
            return texts.map { translateChunk(listOf(it), sourceLanguage, targetLanguage).first() }
        }
        return parts
    }

    private fun parseResponse(body: String): String? {
        val root = runCatching { json.parseToJsonElement(body) }.getOrNull() ?: return null
        val first = (root as? JsonArray)?.firstOrNull() as? JsonObject ?: return null
        val translations = first["translations"]?.jsonArray ?: return null
        return translations.firstOrNull()?.jsonObject?.get("text")?.jsonPrimitive?.content
    }

    private fun String.toBingLanguage(): String = when (lowercase()) {
        TranslationProvider.AUTO -> "auto-detect"
        "zh" -> "zh-Hans"
        "zh-tw" -> "zh-Hant"
        else -> lowercase()
    }

    companion object {
        private const val ENDPOINT = "https://www.bing.com/ttranslatev3?isVertical=1"
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/120.0 Mobile Safari/537.36 EdgA/120.0"
        private const val SEPARATOR = "\n"
        private const val MAX_CHARS_PER_REQUEST = 900
        private const val MIN_REQUEST_GAP_MS = 350L
    }
}
