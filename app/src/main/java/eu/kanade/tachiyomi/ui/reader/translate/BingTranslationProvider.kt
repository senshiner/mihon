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
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Free Bing web translator client, the same unofficial endpoint the Bing
 * Translator web page uses. It needs no API key, but it is not a public API:
 * Microsoft can change or block it at any time, so this stays behind
 * [TranslationProvider] and every failure surfaces to the reader instead of
 * silently dropping text.
 *
 * The endpoint rejects bare requests with `{"statusCode":400}`; it only
 * answers with the session values (IG, IID, abuse-prevention key/token) and
 * cookies scraped from the translator page, so those are fetched first and
 * cached until they expire.
 */
class BingTranslationProvider(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .cookieJar(InMemoryCookieJar())
        .build(),
) : TranslationProvider {

    private val json = Json { ignoreUnknownKeys = true }
    private val requestMutex = Mutex()
    private var lastRequestAt = 0L
    private var session: Session? = null
    private var lastErrorDetail: String? = null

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
        val translated = requestTranslation(texts, sourceLanguage, targetLanguage, refreshSession = false)
            // A cached session can be rejected before its stated expiry; fetch a
            // fresh one and retry exactly once instead of failing the page.
            ?: requestTranslation(texts, sourceLanguage, targetLanguage, refreshSession = true)
            ?: throw IOException(
                "Bing translation failed" + (lastErrorDetail?.let { ": $it" } ?: ""),
            )
        val parts = translated.split(SEPARATOR)
        // The separator can be eaten by translation; fall back to per-text calls
        // only when the split does not line up, so ordering is never guessed.
        if (parts.size != texts.size && texts.size > 1) {
            return texts.map { translateChunk(listOf(it), sourceLanguage, targetLanguage).first() }
        }
        return parts
    }

    /** Returns the translated text, or null when Bing rejects the session. */
    private suspend fun requestTranslation(
        texts: List<String>,
        sourceLanguage: String,
        targetLanguage: String,
        refreshSession: Boolean,
    ): String? = requestMutex.withLock {
        val activeSession = if (refreshSession) {
            fetchSession()
        } else {
            session?.takeIf { it.expiresAt > System.currentTimeMillis() } ?: fetchSession()
        }
        session = activeSession

        val body = FormBody.Builder()
            .add("fromLang", sourceLanguage.toBingLanguage())
            .add("text", texts.joinToString(SEPARATOR))
            .add("to", targetLanguage.toBingLanguage())
            .add("token", activeSession.token)
            .add("key", activeSession.key)
            .build()
        val request = Request.Builder()
            .url("$ENDPOINT&IG=${activeSession.ig}&IID=${activeSession.iid}")
            .header("User-Agent", USER_AGENT)
            .header("Referer", TRANSLATOR_PAGE)
            .post(body)
            .build()

        val wait = MIN_REQUEST_GAP_MS - (System.currentTimeMillis() - lastRequestAt)
        if (wait > 0) delay(wait)
        lastRequestAt = System.currentTimeMillis()
        client.newCall(request).execute().use { response ->
            val responseBody = response.body.string()
            if (!response.isSuccessful) {
                lastErrorDetail = "HTTP ${response.code}" + describeBody(responseBody)
                return@withLock null
            }
            parseResponse(responseBody).also { translated ->
                if (translated == null) {
                    lastErrorDetail = "HTTP ${response.code}" + describeBody(responseBody)
                }
            }
        }
    }

    private fun fetchSession(): Session {
        val request = Request.Builder()
            .url(TRANSLATOR_PAGE)
            .header("User-Agent", USER_AGENT)
            .build()
        val page = client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("Bing translation failed: HTTP ${response.code}")
            }
            response.body.string()
        }
        val ig = IG_REGEX.find(page)?.groupValues?.get(1)
        val iid = IID_REGEX.find(page)?.groupValues?.get(1)
        val abuse = ABUSE_REGEX.find(page)
        if (ig == null || iid == null || abuse == null) {
            throw IOException(
                "Bing translation failed: no session in translator page" +
                    " (IG=${ig != null}, IID=${iid != null}, token=${abuse != null})",
            )
        }
        val (key, token, expiry) = abuse.destructured
        val now = System.currentTimeMillis()
        val expiryValue = expiry.toLongOrNull() ?: SESSION_FALLBACK_TTL_MS
        // The page gives either an epoch expiry or a lifetime in milliseconds.
        val expiresAt = if (expiryValue > now) expiryValue else now + expiryValue
        return Session(ig = ig, iid = iid, key = key, token = token, expiresAt = expiresAt)
    }

    /** Extracts Bing's own error fields so the toast says why it failed. */
    private fun describeBody(body: String): String {
        val root = runCatching { json.parseToJsonElement(body) }.getOrNull() as? JsonObject
            ?: return if (body.isBlank()) " (empty body)" else " (unparseable body)"
        val details = listOfNotNull(
            root["statusCode"]?.let { "statusCode=${(it as? JsonPrimitive)?.content}" },
            root["ShowCaptcha"]?.let { "ShowCaptcha=${(it as? JsonPrimitive)?.content}" },
            root["errorMessage"]?.let { (it as? JsonPrimitive)?.content }
                ?.takeIf { it.isNotBlank() }?.let { "errorMessage=$it" },
        )
        return if (details.isEmpty()) " (unexpected body)" else " (${details.joinToString(", ")})"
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

    private data class Session(
        val ig: String,
        val iid: String,
        val key: String,
        val token: String,
        val expiresAt: Long,
    )

    /** Bing ties the session to the cookies set by the translator page. */
    private class InMemoryCookieJar : CookieJar {
        private val cookies = mutableMapOf<String, List<Cookie>>()

        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            this.cookies[url.host] = cookies
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            return cookies[url.host].orEmpty()
                .filter { it.expiresAt > System.currentTimeMillis() }
        }
    }

    companion object {
        private const val TRANSLATOR_PAGE = "https://www.bing.com/translator"
        private const val ENDPOINT = "https://www.bing.com/ttranslatev3?isVertical=1"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/120.0.0.0 Safari/537.36 Edg/120.0.0.0"
        private const val SEPARATOR = "\n"
        private const val MAX_CHARS_PER_REQUEST = 900
        private const val MIN_REQUEST_GAP_MS = 350L
        private const val SESSION_FALLBACK_TTL_MS = 3_600_000L
        private val IG_REGEX = Regex("""IG:"([^"]+)"""")
        private val IID_REGEX = Regex("""data-iid="([^"]+)"""")
        private val ABUSE_REGEX = Regex(
            """params_AbusePreventionHelper\s*=\s*\[\s*(\d+)\s*,\s*"([^"]+)"\s*,\s*(\d+)\s*]""",
        )
    }
}
