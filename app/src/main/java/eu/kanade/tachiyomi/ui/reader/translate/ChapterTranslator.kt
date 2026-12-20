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
import com.hippo.unifile.UniFile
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
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.max
import kotlin.math.min

/**
 * Downloads and translates a whole chapter page by page, rendering each
 * translation onto the page image and packaging the result as a CBZ in
 * Mihon's local source (local/<manga> (Translated)/<chapter>.cbz, with
 * ComicInfo.xml and a cover), so it shows up in the library like any other
 * manga. When the local source folder is not accessible, the translated
 * pages stay as a folder of images instead. Pages are paced so a long
 * chapter spreads its translation
 * requests out instead of hitting provider rate limits in one burst. The
 * original chapter is only read, never modified.
 */
class ChapterTranslator(
    private val ocr: PageOcr = PageOcr(),
    private val provider: TranslationProvider = FallbackTranslationProvider(),
) {

    /**
     * @return where the translated chapter ended up, for the completion toast
     */
    suspend fun translateChapter(
        pages: List<ReaderPage>,
        pageLoader: PageLoader,
        outputDir: File,
        mangaTitle: String,
        chapterName: String,
        localSourceDir: UniFile?,
        sourceLanguage: String,
        targetLanguage: String,
        onProgress: (done: Int, total: Int) -> Unit,
    ): String = withContext(Dispatchers.IO) {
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
        packageChapter(outputDir, mangaTitle, chapterName, localSourceDir, targetLanguage)
    }

    /**
     * Writes the translated pages as a CBZ into the local source. The staging
     * folder of images is kept whenever packaging is not possible, so a
     * finished translation is never lost.
     */
    private fun packageChapter(
        stagingDir: File,
        mangaTitle: String,
        chapterName: String,
        localSourceDir: UniFile?,
        targetLanguage: String,
    ): String {
        val pageFiles = stagingDir.listFiles { file -> file.extension == "jpg" }
            ?.sortedBy { it.name }
            .orEmpty()
        if (localSourceDir == null || pageFiles.isEmpty()) return stagingDir.absolutePath

        val mangaDirName = sanitize(mangaTitle) + " (Translated)"
        val chapterFileName = sanitize(chapterName) + ".cbz"
        val comicInfo = comicInfoXml(mangaTitle, chapterName, targetLanguage)
        var cbz: UniFile? = null
        return try {
            val mangaDir = localSourceDir.findFile(mangaDirName)?.takeIf { it.isDirectory }
                ?: localSourceDir.createDirectory(mangaDirName)
                ?: return stagingDir.absolutePath

            mangaDir.findFile(chapterFileName)?.delete()
            cbz = mangaDir.createFile(chapterFileName) ?: return stagingDir.absolutePath
            ZipOutputStream(cbz.openOutputStream()).use { zip ->
                pageFiles.forEach { pageFile ->
                    zip.putNextEntry(ZipEntry(pageFile.name))
                    pageFile.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
                zip.putNextEntry(ZipEntry(COMIC_INFO_FILE))
                zip.write(comicInfo.toByteArray())
                zip.closeEntry()
            }

            // Local source reads the cover and details from the manga folder.
            if (mangaDir.findFile(COVER_FILE) == null) {
                mangaDir.createFile(COVER_FILE)?.openOutputStream()?.use { out ->
                    pageFiles.first().inputStream().use { it.copyTo(out) }
                }
            }
            if (mangaDir.findFile(COMIC_INFO_FILE) == null) {
                mangaDir.createFile(COMIC_INFO_FILE)?.openOutputStream()?.use { out ->
                    out.write(comicInfo.toByteArray())
                }
            }

            stagingDir.deleteRecursively()
            "local/$mangaDirName/$chapterFileName"
        } catch (error: Exception) {
            cbz?.delete()
            stagingDir.absolutePath
        }
    }

    private fun comicInfoXml(mangaTitle: String, chapterName: String, targetLanguage: String): String {
        fun escape(value: String): String = value
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
        return """
            |<?xml version="1.0" encoding="utf-8"?>
            |<ComicInfo xmlns:xsd="http://www.w3.org/2001/XMLSchema" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance">
            |  <Title>${escape(chapterName)}</Title>
            |  <Series>${escape(mangaTitle)} (Translated)</Series>
            |  <Summary>Automatically translated chapter. The original chapter is unchanged.</Summary>
            |  <Translator>Auto translate</Translator>
            |  <LanguageISO>${escape(targetLanguage)}</LanguageISO>
            |</ComicInfo>
            """.trimMargin()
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
        private const val COMIC_INFO_FILE = "ComicInfo.xml"
        private const val COVER_FILE = "cover.jpg"
        private const val PAGE_PACE_MS = 1_200L
        private const val PAGE_LOAD_TIMEOUT_MS = 60_000L
        private const val MAX_FONT_FRACTION = 0.035f
        private const val MIN_FONT_FRACTION = 0.016f

        /** Folder names come from manga/chapter titles, so strip path separators. */
        fun sanitize(name: String): String =
            name.replace(Regex("[/\\\\:*?\"<>|]"), "_").trim().ifEmpty { "untitled" }
    }
}
