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
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.max
import kotlin.math.min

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
 *
 * Boxes are opaque and grown a little past the OCR bounds, and the font shrinks
 * until the whole translation fits, so the original text never shows through and
 * long translations are not clipped to a few huge letters.
 */
@Composable
fun AutoTranslateOverlay(
    blocks: List<TranslatedBlock>,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val textMeasurer = rememberTextMeasurer()
        val screenWidthPx = with(density) { maxWidth.toPx() }
        val screenHeightPx = with(density) { maxHeight.toPx() }
        blocks.forEach { block ->
            // Grow narrow speech-bubble blocks so wrapped text has room, then
            // keep the box on screen by shifting it back from the right edge.
            val boxWidthPx = min(
                screenWidthPx * 0.92f,
                max(block.width * screenWidthPx * 1.35f, screenWidthPx * 0.22f),
            )
            val boxHeightPx = min(
                screenHeightPx * 0.5f,
                max(block.height * screenHeightPx * 1.25f, screenHeightPx * 0.045f),
            )
            val leftPx = min(block.left * screenWidthPx, screenWidthPx - boxWidthPx)
                .coerceAtLeast(0f)
            val topPx = min(block.top * screenHeightPx, screenHeightPx - boxHeightPx)
                .coerceAtLeast(0f)
            val fontSize = remember(block.text, boxWidthPx, boxHeightPx) {
                var size = MAX_FONT_SIZE
                while (size > MIN_FONT_SIZE) {
                    val measured = textMeasurer.measure(
                        text = block.text,
                        style = TextStyle(fontSize = size.sp, lineHeight = (size * 1.15f).sp),
                        constraints = Constraints(
                            maxWidth = (boxWidthPx - with(density) { 12.dp.toPx() })
                                .toInt().coerceAtLeast(1),
                        ),
                    )
                    if (measured.size.height <= boxHeightPx - with(density) { 8.dp.toPx() }) {
                        break
                    }
                    size -= 0.5f
                }
                size
            }
            Box(
                modifier = Modifier
                    .offset(
                        x = with(density) { leftPx.toDp() },
                        y = with(density) { topPx.toDp() },
                    )
                    .size(
                        width = with(density) { boxWidthPx.toDp() },
                        height = with(density) { boxHeightPx.toDp() },
                    )
                    .background(Color.White, RoundedCornerShape(6.dp))
                    .padding(horizontal = 6.dp, vertical = 4.dp),
            ) {
                Text(
                    text = block.text,
                    color = Color.Black,
                    fontSize = fontSize.sp,
                    lineHeight = (fontSize * 1.15f).sp,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

private const val MAX_FONT_SIZE = 15f
private const val MIN_FONT_SIZE = 8f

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
