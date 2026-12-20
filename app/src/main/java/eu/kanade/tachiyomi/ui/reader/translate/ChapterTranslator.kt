package eu.kanade.tachiyomi.ui.reader.translate

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.loader.PageLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.min

/**
 * Downloads and translates a whole chapter page by page, rendering each
 * translation onto the page image and saving the result as a folder of images
 * (<output>/<manga>/<chapter>/001.jpg, ...), the same layout Mihon's local
 * source reads. Pages are paced so a long chapter spreads its translation
 * requests out instead of hitting provider rate limits in one burst. The
 * original chapter is only read, never modified.
 */
class ChapterTranslator(
    private val ocr: PageOcr = PageOcr(),
    private val provider: TranslationProvider = FallbackTranslationProvider(),
) {

    suspend fun translateChapter(
        pages: List<ReaderPage>,
        pageLoader: PageLoader,
        outputDir: File,
        sourceLanguage: String,
        targetLanguage: String,
        onProgress: (done: Int, total: Int) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        outputDir.mkdirs()
        pages.forEachIndexed { index, page ->
            val bitmap = loadPageBitmap(page, pageLoader)
            val translated = translateBitmap(bitmap, sourceLanguage, targetLanguage)
            val file = File(outputDir, "%03d.jpg".format(index + 1))
            FileOutputStream(file).use { out ->
                translated.compress(Bitmap.CompressFormat.JPEG, 90, out)
            }
            if (translated !== bitmap) translated.recycle()
            bitmap.recycle()
            onProgress(index + 1, pages.size)
            // Pace requests across the chapter; providers rate-limit bursts.
            if (index < pages.lastIndex) delay(PAGE_PACE_MS)
        }
        outputDir
    }

    private suspend fun loadPageBitmap(page: ReaderPage, pageLoader: PageLoader): Bitmap {
        if (page.status != Page.State.Ready) {
            pageLoader.loadPage(page)
            val state = withTimeoutOrNull(PAGE_LOAD_TIMEOUT_MS) {
                page.statusFlow.first { it is Page.State.Ready || it is Page.State.Error }
            }
            if (state !is Page.State.Ready) {
                throw IllegalStateException("Page ${page.number} failed to load")
            }
        }
        val stream = page.stream ?: throw IllegalStateException("Page ${page.number} has no image")
        return stream().use { input ->
            BitmapFactory.decodeStream(input)
                ?: throw IllegalStateException("Page ${page.number} image could not be decoded")
        }
    }

    private suspend fun translateBitmap(
        bitmap: Bitmap,
        sourceLanguage: String,
        targetLanguage: String,
    ): Bitmap {
        val ocrBlocks = withContext(Dispatchers.Default) {
            ocr.recognize(bitmap, sourceLanguage)
        }
        if (ocrBlocks.isEmpty()) return bitmap
        val translations = provider.translate(
            texts = ocrBlocks.map { it.text },
            sourceLanguage = sourceLanguage,
            targetLanguage = targetLanguage,
        )
        val blocks = toTranslatedBlocks(ocrBlocks, translations, bitmap)
        return withContext(Dispatchers.Default) {
            val result = bitmap.copy(Bitmap.Config.ARGB_8888, true)
            val canvas = Canvas(result)
            blocks.forEach { block -> drawBlock(canvas, block, result.width, result.height) }
            result
        }
    }

    /** Same box growth and font shrinking as the live overlay, drawn into the image. */
    private fun drawBlock(canvas: Canvas, block: TranslatedBlock, pageWidth: Int, pageHeight: Int) {
        val boxWidth = min(pageWidth * 0.92f, max(block.width * pageWidth * 1.35f, pageWidth * 0.22f))
        val boxHeight = min(pageHeight * 0.5f, max(block.height * pageHeight * 1.25f, pageHeight * 0.045f))
        val left = min(block.left * pageWidth, pageWidth - boxWidth).coerceAtLeast(0f)
        val top = min(block.top * pageHeight, pageHeight - boxHeight).coerceAtLeast(0f)
        val rect = RectF(left, top, left + boxWidth, top + boxHeight)

        val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        val radius = pageWidth * 0.012f
        canvas.drawRoundRect(rect, radius, radius, boxPaint)

        val padding = pageWidth * 0.01f
        val textWidth = (boxWidth - padding * 2).toInt().coerceAtLeast(1)
        var fontSize = pageWidth * MAX_FONT_FRACTION
        val minFontSize = pageWidth * MIN_FONT_FRACTION
        var layout = buildLayout(block.text, fontSize, textWidth)
        while (layout.height > boxHeight - padding * 2 && fontSize > minFontSize) {
            fontSize *= 0.9f
            layout = buildLayout(block.text, fontSize, textWidth)
        }
        canvas.save()
        canvas.clipRect(rect)
        canvas.translate(left + padding, top + padding)
        layout.draw(canvas)
        canvas.restore()
    }

    private fun buildLayout(text: String, fontSize: Float, width: Int): StaticLayout {
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = fontSize
        }
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setLineSpacing(0f, 1.15f)
            .build()
    }

    companion object {
        private const val PAGE_PACE_MS = 1_200L
        private const val PAGE_LOAD_TIMEOUT_MS = 60_000L
        private const val MAX_FONT_FRACTION = 0.035f
        private const val MIN_FONT_FRACTION = 0.016f

        /** Folder names come from manga/chapter titles, so strip path separators. */
        fun sanitize(name: String): String =
            name.replace(Regex("[/\\\\:*?\"<>|]"), "_").trim().ifEmpty { "untitled" }
    }
}
