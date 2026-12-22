package eu.kanade.tachiyomi.ui.reader.translate

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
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

    /**
     * Recognizes and translates only the text inside the rectangle the
     * reader adjusted by hand. The result carries that exact rectangle, so
     * the overlay draws the translation back inside the same box.
     * Returns null when no text is found inside the rectangle.
     */
    suspend fun translateSelection(
        bitmap: Bitmap,
        rect: SelectionRect,
        sourceLanguage: String,
        targetLanguage: String,
    ): TranslatedBlock? {
        val cropLeft = (rect.left * bitmap.width).toInt().coerceIn(0, bitmap.width - 1)
        val cropTop = (rect.top * bitmap.height).toInt().coerceIn(0, bitmap.height - 1)
        val cropWidth = (rect.width * bitmap.width).toInt()
            .coerceIn(1, bitmap.width - cropLeft)
        val cropHeight = (rect.height * bitmap.height).toInt()
            .coerceIn(1, bitmap.height - cropTop)
        val crop = Bitmap.createBitmap(bitmap, cropLeft, cropTop, cropWidth, cropHeight)
        // Small bubbles recognize poorly at capture size; upscale the crop so
        // ML Kit sees lettering closer to the size it was trained on.
        val ocrBitmap = if (cropWidth < OCR_MIN_WIDTH_PX) {
            val scale = OCR_MIN_WIDTH_PX.toFloat() / cropWidth
            Bitmap.createScaledBitmap(
                crop,
                OCR_MIN_WIDTH_PX,
                (cropHeight * scale).toInt().coerceAtLeast(1),
                true,
            )
        } else {
            crop
        }
        val ocrBlocks = withContext(Dispatchers.Default) {
            ocr.recognize(ocrBitmap, sourceLanguage)
        }
        if (ocrBlocks.isEmpty()) return null
        val ordered = PageContextTranslator.readingOrder(ocrBlocks, sourceLanguage)
        val combinedText = ordered.joinToString(" ") { it.text }.trim()
        if (combinedText.isEmpty()) return null
        val lineCount = ordered.sumOf { it.lineCount }.coerceAtLeast(1)
        val singleBlock = OcrBlock(
            text = combinedText,
            bounds = Rect(0, 0, ocrBitmap.width, ocrBitmap.height),
            lineCount = lineCount,
        )
        val translated = pageTranslator.translate(
            blocks = listOf(singleBlock),
            sourceLanguage = sourceLanguage,
            targetLanguage = targetLanguage,
        )
        val text = translated.firstOrNull()?.second?.trim().orEmpty()
        if (text.isEmpty()) return null
        return TranslatedBlock(
            text = text,
            left = rect.left,
            top = rect.top,
            width = rect.width,
            height = rect.height,
            lineHeight = rect.height / lineCount,
            exactBox = true,
        )
    }

    fun clearCache() {
        cache.clear()
    }

    companion object {
        private const val CHROME_TOP_FRACTION = 0.14f
        private const val CHROME_BOTTOM_FRACTION = 0.88f
        private const val OCR_MIN_WIDTH_PX = 900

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
