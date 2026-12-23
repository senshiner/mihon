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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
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
    provider: TranslationProvider = FallbackTranslationProvider(),
) {

    private val pageTranslator = PageContextTranslator(provider)

    /**
     * Translates an already downloaded chapter, given as its folder of page
     * images or as a CBZ file, whichever the download was saved as.
     *
     * @return where the translated chapter ended up, for the completion notice
     */
    suspend fun translateDownloadedChapter(
        chapterFile: UniFile,
        outputDir: File,
        mangaTitle: String,
        chapterName: String,
        localSourceDir: UniFile?,
        sourceLanguage: String,
        targetLanguage: String,
        userGlossary: TranslationGlossary = TranslationGlossary(emptyMap()),
        glossaryFile: File? = null,
        onProgress: (done: Int, total: Int) -> Unit,
    ): String = withContext(Dispatchers.IO) {
        val pageBitmaps = readPageBitmaps(chapterFile)
        if (pageBitmaps.isEmpty()) {
            throw IllegalStateException("Downloaded chapter has no page images")
        }
        outputDir.mkdirs()
        // Locked terms for this series: the user's glossary wins, then terms
        // collected from earlier chapters, then names found on these pages.
        val glossaryTerms = linkedMapOf<String, String>()
        glossaryFile?.takeIf { it.isFile }?.let { file ->
            glossaryTerms += TranslationGlossary.parse(file.readText()).toMap()
        }
        glossaryTerms += userGlossary.toMap()
        val memory = mutableMapOf<String, String>()
        val previousPages = ArrayDeque<List<String>>()
        pageBitmaps.forEachIndexed { index, bitmap ->
            val translated = translateBitmap(
                bitmap,
                sourceLanguage,
                targetLanguage,
                glossaryTerms,
                previousPages.flatten(),
                memory,
            ) { pageDialogue ->
                previousPages.addLast(pageDialogue)
                while (previousPages.size > PREVIOUS_CONTEXT_PAGES) previousPages.removeFirst()
            }
            val file = File(outputDir, "%03d.jpg".format(index + 1))
            FileOutputStream(file).use { out ->
                translated.compress(Bitmap.CompressFormat.JPEG, 90, out)
            }
            if (translated !== bitmap) translated.recycle()
            bitmap.recycle()
            onProgress(index + 1, pageBitmaps.size)
            // Pace requests across the chapter; providers rate-limit bursts.
            if (index < pageBitmaps.lastIndex) delay(PAGE_PACE_MS)
        }
        glossaryFile?.let { file ->
            runCatching {
                file.parentFile?.mkdirs()
                file.writeText(TranslationGlossary(glossaryTerms).format())
            }
        }
        packageChapter(outputDir, mangaTitle, chapterName, localSourceDir, targetLanguage)
    }

    private fun readPageBitmaps(chapterFile: UniFile): List<Bitmap> {
        if (chapterFile.isDirectory) {
            // Walk recursively and try decoding every file: downloaded
            // pages can sit in a subfolder or carry an unusual extension,
            // and a name filter would report an empty chapter.
            val files = mutableListOf<UniFile>()
            fun collect(dir: UniFile) {
                dir.listFiles().orEmpty().forEach { child ->
                    if (child.isDirectory) {
                        collect(child)
                    } else if (child.isFile) {
                        files += child
                    }
                }
            }
            collect(chapterFile)
            val bitmaps = files.sortedBy { it.name }.mapNotNull { file ->
                runCatching {
                    file.openInputStream().use { BitmapFactory.decodeStream(it) }
                }.getOrNull()
            }
            if (bitmaps.isNotEmpty()) return bitmaps
            // An empty folder can shadow the CBZ saved next to it.
            val cbz = runCatching {
                chapterFile.parentFile?.findFile((chapterFile.name ?: "") + ".cbz")
            }.getOrNull()
            if (cbz != null) return readPageBitmaps(cbz)
            return emptyList()
        }
        val entries = mutableListOf<Pair<String, ByteArray>>()
        ZipInputStream(chapterFile.openInputStream()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                val name = entry.name
                if (!entry.isDirectory) {
                    entries += name to zip.readBytes()
                }
                entry = zip.nextEntry
            }
        }
        return entries.sortedBy { it.first }.mapNotNull { (_, bytes) ->
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }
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

    private suspend fun translateBitmap(
        bitmap: Bitmap,
        sourceLanguage: String,
        targetLanguage: String,
        glossaryTerms: MutableMap<String, String>,
        previousContext: List<String>,
        memory: MutableMap<String, String>,
        onDialogue: (List<String>) -> Unit,
    ): Bitmap {
        val ocrBlocks = withContext(Dispatchers.Default) {
            ocr.recognize(bitmap, sourceLanguage)
        }
        onDialogue(
            PageContextTranslator.readingOrder(ocrBlocks, sourceLanguage).map { it.text },
        )
        if (ocrBlocks.isEmpty()) return bitmap
        // Lock name-like words as they are before translating, so their
        // spelling survives every page and, via the glossary file, chapter.
        TranslationGlossary.collectNames(ocrBlocks.map { it.text }).forEach { name ->
            glossaryTerms.putIfAbsent(name, name)
        }
        val translated = pageTranslator.translate(
            ocrBlocks,
            sourceLanguage,
            targetLanguage,
            glossary = TranslationGlossary(glossaryTerms),
            previousContext = previousContext,
            memory = memory,
        )
        val blocks = toTranslatedBlocks(
            translated.map { it.first },
            translated.map { it.second },
            bitmap,
        )
        return withContext(Dispatchers.Default) {
            val result = bitmap.copy(Bitmap.Config.ARGB_8888, true)
            val canvas = Canvas(result)
            blocks.forEach { block -> drawBlock(canvas, result, block) }
            result
        }
    }

    /**
     * Same small pill labels as the live overlay, drawn into the image: one
     * opaque rounded label per wrapped line, sized close to the
     * original lettering instead of one big box over the whole bubble.
     */
    private fun drawBlock(canvas: Canvas, bitmap: Bitmap, block: TranslatedBlock) {
        val pageWidth = bitmap.width
        val pageHeight = bitmap.height
        val blockWidth = block.width * pageWidth
        val blockHeight = block.height * pageHeight
        val wrapWidth = min(
            pageWidth * MAX_WIDTH_FRACTION,
            max(blockWidth * WIDTH_GROWTH, pageWidth * MIN_WIDTH_FRACTION),
        )
        val maxHeight = max(blockHeight * HEIGHT_GROWTH, pageHeight * 0.4f)
        val paddingX = pageWidth * PILL_PADDING_X_FRACTION
        val paddingY = pageWidth * PILL_PADDING_Y_FRACTION
        val textWidth = (wrapWidth - paddingX * 2).toInt().coerceAtLeast(1)

        // Shrink until the whole text fits the height budget and every line
        // fits the wrap width, so no word is ever clipped.
        var fontSize = (block.lineHeight * pageHeight * FONT_LINE_RATIO)
            .coerceIn(pageWidth * MIN_FONT_FRACTION, pageWidth * MAX_FONT_FRACTION)
        var layout = buildLayout(block.text, fontSize, textWidth)
        while (
            fontSize > pageWidth * MIN_FONT_FRACTION &&
            (
                layout.height + paddingY * 2 * layout.lineCount > maxHeight ||
                    (0 until layout.lineCount).any { layout.getLineWidth(it) > textWidth }
                )
        ) {
            fontSize *= 0.9f
            layout = buildLayout(block.text, fontSize, textWidth)
        }

        // Cover only with the colour already around the lettering, sampled
        // from the block border, so artwork outside the text keeps its own
        // colour instead of getting a white patch.
        val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = sampleBorderColor(bitmap, block)
            alpha = (PILL_ALPHA * 255).toInt()
        }
        val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = fontSize
        }
        val lines = (0 until layout.lineCount).mapNotNull { line ->
            val lineText = block.text.substring(layout.getLineStart(line), layout.getLineEnd(line)).trim()
            if (lineText.isEmpty()) {
                null
            } else {
                lineText to (layout.getLineBottom(line) - layout.getLineTop(line)).toFloat()
            }
        }
        if (lines.isEmpty()) return
        // The pill stack covers at least the original block, centered on it,
        // so the source lettering does not show around the labels.
        val measuredStackHeight = lines.sumOf { (_, lineHeight) ->
            (lineHeight + paddingY * 2).toDouble()
        }.toFloat()
        val stackHeight = max(measuredStackHeight, blockHeight)
        val extraPerPill = (stackHeight - measuredStackHeight) / lines.size
        val minPillWidth = min(blockWidth, pageWidth * MAX_WIDTH_FRACTION)
        val centerX = (block.left + block.width / 2f) * pageWidth
        val centerY = (block.top + block.height / 2f) * pageHeight
        var lineTop = min(centerY - stackHeight / 2f, pageHeight - stackHeight).coerceAtLeast(0f)
        for ((lineText, lineHeight) in lines) {
            val pillWidth = max(textPaint.measureText(lineText) + paddingX * 2, minPillWidth)
            val pillHeight = lineHeight + paddingY * 2 + extraPerPill
            val pillLeft = min(centerX - pillWidth / 2f, pageWidth - pillWidth).coerceAtLeast(0f)
            val rect = RectF(pillLeft, lineTop, pillLeft + pillWidth, lineTop + pillHeight)
            val radius = pillHeight / 2f
            canvas.drawRoundRect(rect, radius, radius, pillPaint)
            val metrics = textPaint.fontMetrics
            val baseline = lineTop + pillHeight / 2f - (metrics.ascent + metrics.descent) / 2f
            val textLeft = pillLeft + (pillWidth - textPaint.measureText(lineText)) / 2f
            canvas.drawText(lineText, textLeft, baseline, textPaint)
            lineTop += pillHeight
        }
    }

    private fun buildLayout(text: String, fontSize: Float, width: Int): StaticLayout {
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = fontSize
        }
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(0f, LINE_HEIGHT_RATIO)
            .build()
    }

    companion object {
        private const val COMIC_INFO_FILE = "ComicInfo.xml"
        private const val COVER_FILE = "cover.jpg"
        private const val PAGE_PACE_MS = 1_200L
        private const val PREVIOUS_CONTEXT_PAGES = 2
        private const val MAX_FONT_FRACTION = 0.04f
        private const val MIN_FONT_FRACTION = 0.012f
        private const val PILL_PADDING_X_FRACTION = 0.012f
        private const val PILL_PADDING_Y_FRACTION = 0.002f

        /** Folder names come from manga/chapter titles, so strip path separators. */
        fun sanitize(name: String): String =
            name.replace(Regex("[/\\\\:*?\"<>|]"), "_").trim().ifEmpty { "untitled" }
    }

    private fun sampleBorderColor(bitmap: Bitmap, block: TranslatedBlock): Int {
        val left = (block.left * bitmap.width).toInt().coerceIn(0, bitmap.width - 1)
        val top = (block.top * bitmap.height).toInt().coerceIn(0, bitmap.height - 1)
        val right = ((block.left + block.width) * bitmap.width).toInt()
            .coerceIn(left, bitmap.width - 1)
        val bottom = ((block.top + block.height) * bitmap.height).toInt()
            .coerceIn(top, bitmap.height - 1)
        val samples = mutableListOf<Int>()
        val stepX = max(1, (right - left) / 24)
        val stepY = max(1, (bottom - top) / 24)
        var x = left
        while (x <= right) {
            samples += bitmap.getPixel(x, top)
            samples += bitmap.getPixel(x, bottom)
            x += stepX
        }
        var y = top
        while (y <= bottom) {
            samples += bitmap.getPixel(left, y)
            samples += bitmap.getPixel(right, y)
            y += stepY
        }
        if (samples.isEmpty()) return Color.WHITE
        fun median(values: List<Int>) = values.sorted()[values.size / 2]
        return Color.rgb(
            median(samples.map { Color.red(it) }),
            median(samples.map { Color.green(it) }),
            median(samples.map { Color.blue(it) }),
        )
    }
}
