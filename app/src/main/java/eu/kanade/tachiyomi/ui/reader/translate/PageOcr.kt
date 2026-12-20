package eu.kanade.tachiyomi.ui.reader.translate

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** One recognized text block, positioned in bitmap pixels. */
data class OcrBlock(
    val text: String,
    val bounds: Rect,
    val lineCount: Int,
)

/**
 * On-device ML Kit OCR. The recognizer follows the configured source language;
 * [TranslationProvider.AUTO] tries Japanese first because manga is the primary
 * use case, then falls back to the other scripts when nothing is found.
 */
class PageOcr {

    suspend fun recognize(bitmap: Bitmap, sourceLanguage: String): List<OcrBlock> {
        val scripts = when (sourceLanguage.lowercase()) {
            "ja" -> listOf(Script.JAPANESE)
            "ko" -> listOf(Script.KOREAN)
            "zh", "zh-tw" -> listOf(Script.CHINESE)
            TranslationProvider.AUTO -> listOf(Script.JAPANESE, Script.KOREAN, Script.CHINESE, Script.LATIN)
            else -> listOf(Script.LATIN)
        }
        for (script in scripts) {
            val blocks = recognizeWith(bitmap, script)
            if (blocks.isNotEmpty()) return blocks
        }
        return emptyList()
    }

    private suspend fun recognizeWith(bitmap: Bitmap, script: Script): List<OcrBlock> {
        val recognizer = script.createRecognizer()
        try {
            val result = suspendCancellableCoroutine { continuation ->
                recognizer.process(InputImage.fromBitmap(bitmap, 0))
                    .addOnSuccessListener { continuation.resume(it) }
                    .addOnFailureListener { continuation.resumeWithException(it) }
            }
            return result.textBlocks.mapNotNull { block ->
                val bounds = block.boundingBox ?: return@mapNotNull null
                val text = block.text.replace('\n', ' ').trim()
                if (text.isEmpty()) null else OcrBlock(text, bounds, block.lines.size.coerceAtLeast(1))
            }
        } finally {
            recognizer.close()
        }
    }

    private enum class Script {
        JAPANESE,
        KOREAN,
        CHINESE,
        LATIN,
        ;

        fun createRecognizer(): TextRecognizer = when (this) {
            JAPANESE -> TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
            KOREAN -> TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
            CHINESE -> TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
            LATIN -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        }
    }
}
