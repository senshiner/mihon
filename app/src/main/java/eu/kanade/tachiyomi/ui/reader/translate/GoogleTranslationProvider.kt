package eu.kanade.tachiyomi.ui.reader.translate

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Free Google Translate web endpoint, used only as a fallback when Bing
 * rejects the request. Like Bing's, this is not a public API and can change
 * or rate-limit at any time, so failures surface instead of dropping text.
 */
class GoogleTranslationProvider(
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
        val url = ENDPOINT.toHttpUrl().newBuilder()
            .addQueryParameter("client", "gtx")
            .addQueryParameter("sl", sourceLanguage.toGoogleLanguage())
            .addQueryParameter("tl", targetLanguage.toGoogleLanguage())
            .addQueryParameter("dt", "t")
            .addQueryParameter("q", texts.joinToString(SEPARATOR))
            .build()
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .build()

        val responseBody = requestMutex.withLock {
            val wait = MIN_REQUEST_GAP_MS - (System.currentTimeMillis() - lastRequestAt)
            if (wait > 0) delay(wait)
            lastRequestAt = System.currentTimeMillis()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("Google translation failed: HTTP ${response.code}")
                }
                response.body.string()
            }
        }

        val translated = parseResponse(responseBody)
            ?: throw IOException("Google translation returned an unexpected response")
        val parts = translated.split(SEPARATOR).map { it.trim() }
        if (parts.size != texts.size && texts.size > 1) {
            return texts.map { translateChunk(listOf(it), sourceLanguage, targetLanguage).first() }
        }
        return parts
    }

    /** Response is a nested array: `[[["translated","source",...],...],...]`. */
    private fun parseResponse(body: String): String? {
        val root = runCatching { json.parseToJsonElement(body) }.getOrNull() as? JsonArray
            ?: return null
        val segments = root.firstOrNull() as? JsonArray ?: return null
        val translated = segments.mapNotNull { segment ->
            ((segment as? JsonArray)?.firstOrNull() as? JsonPrimitive)?.content
        }
        return translated.joinToString("").takeIf { it.isNotEmpty() }
    }

    private fun String.toGoogleLanguage(): String = when (lowercase()) {
        TranslationProvider.AUTO -> "auto"
        "zh" -> "zh-CN"
        "zh-tw" -> "zh-TW"
        else -> lowercase()
    }

    companion object {
        private const val ENDPOINT = "https://translate.googleapis.com/translate_a/single"
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/120.0.0.0 Mobile Safari/537.36"
        private const val SEPARATOR = "\n"
        private const val MAX_CHARS_PER_REQUEST = 1500
        private const val MIN_REQUEST_GAP_MS = 350L
    }
}
