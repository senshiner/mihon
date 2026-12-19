package eu.kanade.tachiyomi.ui.reader.translate

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** A translated block, positioned as fractions of the captured page size. */
data class TranslatedBlock(
    val text: String,
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float,
)

/**
 * Draws translated text over the page at the OCR block positions. Coordinates are
 * fractions of the captured bitmap, so the overlay follows the current window size;
 * it is cleared on page change because zooming or scrolling invalidates it.
 */
@Composable
fun AutoTranslateOverlay(
    blocks: List<TranslatedBlock>,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val screenWidth = with(density) { maxWidth.toPx() }
        val screenHeight = with(density) { maxHeight.toPx() }
        blocks.forEach { block ->
            Box(
                modifier = Modifier
                    .offset(
                        x = with(density) { (block.left * screenWidth).toDp() },
                        y = with(density) { (block.top * screenHeight).toDp() },
                    )
                    .size(
                        width = with(density) { (block.width * screenWidth).toDp() },
                        height = with(density) { (block.height * screenHeight).toDp() },
                    )
                    .background(Color.White.copy(alpha = 0.92f), RoundedCornerShape(4.dp))
                    .padding(horizontal = 4.dp, vertical = 2.dp),
            ) {
                Text(
                    text = block.text,
                    color = Color.Black,
                    fontSize = 13.sp,
                    lineHeight = 15.sp,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** Converts OCR blocks on [bitmap] plus their translations into overlay blocks. */
fun toTranslatedBlocks(
    ocrBlocks: List<OcrBlock>,
    translations: List<String>,
    bitmap: Bitmap,
): List<TranslatedBlock> {
    return ocrBlocks.mapIndexedNotNull { index, block ->
        val text = translations.getOrNull(index)?.trim().orEmpty()
        if (text.isEmpty()) return@mapIndexedNotNull null
        TranslatedBlock(
            text = text,
            left = block.bounds.left.toFloat() / bitmap.width,
            top = block.bounds.top.toFloat() / bitmap.height,
            width = block.bounds.width().toFloat() / bitmap.width,
            height = block.bounds.height().toFloat() / bitmap.height,
        )
    }
}
