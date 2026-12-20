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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * A translated block, positioned as fractions of the captured page size.
 * [lineHeight] is the height of one original OCR line, also as a fraction,
 * so the translation can be sized close to the lettering it replaces.
 */
data class TranslatedBlock(
    val text: String,
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float,
    val lineHeight: Float,
)

/**
 * Draws translated text over the page at the OCR block positions, as small
 * opaque pill labels, one per wrapped line, like Google Lens.
 * Coordinates are fractions of the captured bitmap, so the overlay follows
 * the current window size; it is cleared on page change because zooming or
 * scrolling invalidates it.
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
        val paddingXPx = with(density) { PILL_PADDING_X.toPx() }
        val paddingYPx = with(density) { PILL_PADDING_Y.toPx() }
        blocks.forEach { block ->
            val blockWidthPx = block.width * screenWidthPx
            val blockHeightPx = block.height * screenHeightPx
            // Wrap up to twice as wide as the original block, with a floor so
            // narrow vertical-text bubbles still get readable lines. Wider
            // lines mean fewer, cleaner breaks and no clipped long words.
            val wrapWidthPx = min(
                screenWidthPx * MAX_WIDTH_FRACTION,
                max(blockWidthPx * WIDTH_GROWTH, screenWidthPx * MIN_WIDTH_FRACTION),
            )
            val maxHeightPx = max(blockHeightPx * HEIGHT_GROWTH, screenHeightPx * 0.4f)
            val layout = remember(block.text, wrapWidthPx, maxHeightPx, block.lineHeight) {
                // Start near the original line height, then shrink until the
                // whole text fits the height budget and every line fits the
                // wrap width, so no word is ever clipped.
                var fontSizePx = (block.lineHeight * screenHeightPx * FONT_LINE_RATIO)
                    .coerceIn(with(density) { MIN_FONT_SIZE.toPx() }, with(density) { MAX_FONT_SIZE.toPx() })
                var measured = measureLines(textMeasurer, density, block.text, fontSizePx, wrapWidthPx, paddingXPx)
                while (
                    fontSizePx > with(density) { MIN_FONT_SIZE.toPx() } &&
                    (
                        stackHeightPx(measured, paddingYPx) > maxHeightPx ||
                            widestLinePx(measured) > wrapWidthPx - paddingXPx * 2
                        )
                ) {
                    fontSizePx *= 0.9f
                    measured = measureLines(textMeasurer, density, block.text, fontSizePx, wrapWidthPx, paddingXPx)
                }
                fontSizePx to measured
            }
            val (fontSizePx, measured) = layout
            val centerXPx = (block.left + block.width / 2f) * screenWidthPx
            val centerYPx = (block.top + block.height / 2f) * screenHeightPx
            // The pill stack covers at least the original block, centered on
            // it, so the source lettering does not show around the labels.
            val stackHeightTotalPx = max(stackHeightPx(measured, paddingYPx), blockHeightPx)
            val extraPerPillPx = (stackHeightTotalPx - stackHeightPx(measured, paddingYPx)) / measured.lineCount
            val minPillWidthPx = min(blockWidthPx, screenWidthPx * MAX_WIDTH_FRACTION)
            var lineTopPx = min(centerYPx - stackHeightTotalPx / 2f, screenHeightPx - stackHeightTotalPx)
                .coerceAtLeast(0f)
            for (line in 0 until measured.lineCount) {
                val lineText = measured.layoutInput.text.substring(
                    measured.getLineStart(line),
                    measured.getLineEnd(line),
                ).trim()
                if (lineText.isEmpty()) continue
                // Safety margin plus rounding up: re-measuring the trimmed
                // line in the pill must never shave off its last letter.
                val lineWidthPx: Float = measured.getLineRight(line) - measured.getLineLeft(line)
                val pillWidthPx = max(
                    lineWidthPx + paddingXPx * 2 + with(density) { 8.dp.toPx() },
                    minPillWidthPx,
                )
                val pillHeightPx = measured.getLineBottom(line) - measured.getLineTop(line) +
                    paddingYPx * 2 + extraPerPillPx
                val pillLeftPx = min(centerXPx - pillWidthPx / 2f, screenWidthPx - pillWidthPx)
                    .coerceAtLeast(0f)
                Box(
                    modifier = Modifier
                        .offset(
                            x = with(density) { pillLeftPx.toDp() },
                            y = with(density) { lineTopPx.toDp() },
                        )
                        .size(
                            width = with(density) { ceil(pillWidthPx).toDp() },
                            height = with(density) { ceil(pillHeightPx).toDp() },
                        )
                        .background(Color.White.copy(alpha = PILL_ALPHA), RoundedCornerShape(percent = 50))
                        .padding(horizontal = PILL_PADDING_X, vertical = PILL_PADDING_Y),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = lineText,
                        color = Color.Black,
                        // Must match measureLines exactly: the Material default
                        // style is wider (letter spacing), which clipped the
                        // last letters inside the fixed-size pill.
                        style = TextStyle(
                            fontSize = with(density) { fontSizePx.toSp() },
                            lineHeight = with(density) { (fontSizePx * LINE_HEIGHT_RATIO).toSp() },
                            letterSpacing = 0.sp,
                        ),
                        maxLines = 1,
                        softWrap = false,
                    )
                }
                lineTopPx += pillHeightPx
            }
        }
    }
}

private fun stackHeightPx(
    measured: androidx.compose.ui.text.TextLayoutResult,
    paddingYPx: Float,
): Float = (0 until measured.lineCount).sumOf { line ->
    (measured.getLineBottom(line) - measured.getLineTop(line) + paddingYPx * 2).toDouble()
}.toFloat()

private fun widestLinePx(measured: androidx.compose.ui.text.TextLayoutResult): Float =
    if (measured.lineCount == 0) {
        0f
    } else {
        (0 until measured.lineCount).maxOf { line: Int ->
            measured.getLineRight(line) - measured.getLineLeft(line)
        }
    }

private fun measureLines(
    textMeasurer: TextMeasurer,
    density: Density,
    text: String,
    fontSizePx: Float,
    wrapWidthPx: Float,
    paddingXPx: Float,
) = textMeasurer.measure(
    text = text,
    style = TextStyle(
        fontSize = with(density) { fontSizePx.toSp() },
        lineHeight = with(density) { (fontSizePx * LINE_HEIGHT_RATIO).toSp() },
        letterSpacing = 0.sp,
    ),
    constraints = Constraints(maxWidth = (wrapWidthPx - paddingXPx * 2).toInt().coerceAtLeast(1)),
)

// Shared with the chapter renderer so both look the same.
internal const val PILL_ALPHA = 0.98f
internal const val WIDTH_GROWTH = 2.5f
internal const val MIN_WIDTH_FRACTION = 0.45f
internal const val MAX_WIDTH_FRACTION = 0.92f
internal const val HEIGHT_GROWTH = 2f
internal const val FONT_LINE_RATIO = 0.8f
internal const val LINE_HEIGHT_RATIO = 1.05f

private val PILL_PADDING_X = 6.dp
private val PILL_PADDING_Y = 1.dp
private val MIN_FONT_SIZE = 6.dp
private val MAX_FONT_SIZE = 18.dp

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
            lineHeight = block.bounds.height().toFloat() / block.lineCount / bitmap.height,
        )
    }
}
