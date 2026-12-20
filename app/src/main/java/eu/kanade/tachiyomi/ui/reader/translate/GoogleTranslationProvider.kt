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
            executeWithBackoff(request)
        }

        val translated = parseResponse(responseBody)
            ?: throw IOException("Google translation returned an unexpected response")
        val parts = translated.split(SEPARATOR_PATTERN).map { it.trim() }
        if (parts.size != texts.size && texts.size > 1) {
            return texts.map { translateChunk(listOf(it), sourceLanguage, targetLanguage).first() }
        }
        return parts
    }

    /** One retry after a pause when rate-limited; a second 429 fails over. */
    private suspend fun executeWithBackoff(request: Request): String {
        var attempt = 0
        while (true) {
            val wait = MIN_REQUEST_GAP_MS - (System.currentTimeMillis() - lastRequestAt)
            if (wait > 0) delay(wait)
            lastRequestAt = System.currentTimeMillis()
            val (code, body) = client.newCall(request).execute().use { response ->
                response.code to response.body.string()
            }
            if (code == HTTP_TOO_MANY_REQUESTS && attempt == 0) {
                attempt++
                delay(RATE_LIMIT_BACKOFF_MS)
                continue
            }
            if (code !in 200..299) {
                throw IOException("Google translation failed: HTTP $code")
            }
            return body
        }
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

        // A unique marker survives translation better than a plain newline, which
        // Google often eats, forcing one request per block.
        private const val SEPARATOR = "\n@@@\n"
        private val SEPARATOR_PATTERN = Regex("\\s*@@@\\s*")
        private const val MAX_CHARS_PER_REQUEST = 1800
        private const val MIN_REQUEST_GAP_MS = 350L
        private const val RATE_LIMIT_BACKOFF_MS = 2000L
        private const val HTTP_TOO_MANY_REQUESTS = 429
    }
}
