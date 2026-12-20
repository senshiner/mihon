package eu.kanade.tachiyomi.ui.reader.translate

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Free DeepL oneshot endpoint. It takes the whole page as a text array in one
 * request, which keeps request count low, but it is not a public API and
 * rate-limits aggressively, so it sits between Google and Bing in the chain.
 */
class DeepLTranslationProvider(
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
        val payload = buildJsonObject {
            put(
                "text",
                buildJsonArray { texts.forEach { add(JsonPrimitive(it)) } },
            )
            put("target_lang", targetLanguage.toDeepLLanguage())
            if (sourceLanguage != TranslationProvider.AUTO) {
                put("source_lang", sourceLanguage.toDeepLLanguage())
            }
        }
        val request = Request.Builder()
            .url(ENDPOINT)
            .header("Authorization", "None")
            .header("User-Agent", USER_AGENT)
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val responseBody = requestMutex.withLock {
            executeWithBackoff(request)
        }
        return parseResponse(responseBody, texts.size)
            ?: throw IOException("DeepL translation returned an unexpected response")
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
                throw IOException("DeepL translation failed: HTTP $code")
            }
            return body
        }
    }

    /** Response: `{"translations":[{"detected_source_language":"EN","text":"..."}]}`. */
    private fun parseResponse(body: String, expected: Int): List<String>? {
        val root = runCatching { json.parseToJsonElement(body) }.getOrNull() as? JsonObject
            ?: return null
        val translations = root["translations"] as? JsonArray ?: return null
        val texts = translations.mapNotNull { entry ->
            ((entry as? JsonObject)?.get("text") as? JsonPrimitive)?.content
        }
        return texts.takeIf { it.size == expected }
    }

    private fun String.toDeepLLanguage(): String = when (lowercase()) {
        "zh", "zh-tw" -> "ZH"
        "en" -> "EN"
        "pt" -> "PT"
        else -> uppercase()
    }

    companion object {
        private const val ENDPOINT = "https://oneshot-free.www.deepl.com/v1/translate"
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/120.0.0.0 Mobile Safari/537.36"
        private val JSON_MEDIA_TYPE = "application/json".toMediaType()
        private const val MAX_CHARS_PER_REQUEST = 4000
        private const val MIN_REQUEST_GAP_MS = 350L
        private const val RATE_LIMIT_BACKOFF_MS = 2000L
        private const val HTTP_TOO_MANY_REQUESTS = 429
    }
}
