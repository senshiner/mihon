package eu.kanade.tachiyomi.ui.reader.translate

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Runs OCR plus translation for one captured page and caches the result per page
 * and language pair, so revisiting a page does not spend another translation request.
 */
class AutoTranslateController(
    private val ocr: PageOcr = PageOcr(),
    provider: TranslationProvider = FallbackTranslationProvider(),
) {

    private val pageTranslator = PageContextTranslator(provider)

    private val cache = mutableMapOf<String, List<TranslatedBlock>>()

    suspend fun translatePage(
        pageKey: String,
        bitmap: Bitmap,
        sourceLanguage: String,
        targetLanguage: String,
    ): List<TranslatedBlock> {
        val cacheKey = "$pageKey|$sourceLanguage|$targetLanguage"
        cache[cacheKey]?.let { return it }

        val ocrBlocks = withContext(Dispatchers.Default) {
            // The capture is the whole window, so drop blocks in the top and
            // bottom reader chrome (title, chapter, page indicator) instead of
            // translating the app UI along with the page.
            ocr.recognize(bitmap, sourceLanguage).filter { block ->
                val centerY = block.bounds.centerY().toFloat() / bitmap.height
                centerY in CHROME_TOP_FRACTION..CHROME_BOTTOM_FRACTION
            }
        }
        if (ocrBlocks.isEmpty()) {
            cache[cacheKey] = emptyList()
            return emptyList()
        }
        val translated = pageTranslator.translate(ocrBlocks, sourceLanguage, targetLanguage)
        val blocks = toTranslatedBlocks(
            translated.map { it.first },
            translated.map { it.second },
            bitmap,
        )
        cache[cacheKey] = blocks
        return blocks
    }

    fun clearCache() {
        cache.clear()
    }

    companion object {
        private const val CHROME_TOP_FRACTION = 0.14f
        private const val CHROME_BOTTOM_FRACTION = 0.88f

        /**
         * Captures what is currently rendered. This works for every viewer
         * (pager and webtoon) without touching their internals; the trade-off is
         * that the overlay matches the visible area only and is cleared when the
         * page changes, since zooming or scrolling would misalign it.
         */
        fun capture(view: View): Bitmap? {
            if (view.width == 0 || view.height == 0) return null
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            return bitmap
        }
    }
}
