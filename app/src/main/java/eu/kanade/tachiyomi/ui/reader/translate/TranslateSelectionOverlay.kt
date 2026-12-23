package eu.kanade.tachiyomi.ui.reader.translate

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlin.math.max
import kotlin.math.min

/**
 * The user-adjusted selection rectangle, as fractions of the captured page.
 * Only the text inside this rectangle is recognized and translated, and the
 * translation is drawn back inside exactly this rectangle.
 */
data class SelectionRect(
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float,
) {
    val right: Float get() = left + width
    val bottom: Float get() = top + height
}

/**
 * Full-screen selection mode: everything outside the rectangle is dimmed,
 * dragging inside the rectangle moves it, and dragging a corner handle
 * resizes it. The rectangle stays open after a translation so the reader can
 * move it to the next bubble and translate again; results accumulate.
 */
@Composable
fun TranslateSelectionOverlay(
    rect: SelectionRect,
    onRectChange: (SelectionRect) -> Unit,
    isTranslating: Boolean,
    hasResults: Boolean,
    onCancel: () -> Unit,
    onTranslateWholePage: () -> Unit,
    onTranslateSelection: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val screenWidthPx = with(density) { maxWidth.toPx() }
        val screenHeightPx = with(density) { maxHeight.toPx() }
        val leftPx = rect.left * screenWidthPx
        val topPx = rect.top * screenHeightPx
        val widthPx = rect.width * screenWidthPx
        val heightPx = rect.height * screenHeightPx
        val dim = Color.Black.copy(alpha = 0.45f)

        // Dim everything outside the selection so it is obvious which area
        // will be read.
        Box(
            modifier = Modifier
                .offset(x = 0.dp, y = 0.dp)
                .size(width = maxWidth, height = with(density) { topPx.toDp() })
                .background(dim),
        )
        Box(
            modifier = Modifier
                .offset(x = 0.dp, y = with(density) { (topPx + heightPx).toDp() })
                .size(
                    width = maxWidth,
                    height = with(density) { (screenHeightPx - topPx - heightPx).toDp() },
                )
                .background(dim),
        )
        Box(
            modifier = Modifier
                .offset(x = 0.dp, y = with(density) { topPx.toDp() })
                .size(
                    width = with(density) { leftPx.toDp() },
                    height = with(density) { heightPx.toDp() },
                )
                .background(dim),
        )
        Box(
            modifier = Modifier
                .offset(
                    x = with(density) { (leftPx + widthPx).toDp() },
                    y = with(density) { topPx.toDp() },
                )
                .size(
                    width = with(density) { (screenWidthPx - leftPx - widthPx).toDp() },
                    height = with(density) { heightPx.toDp() },
                )
                .background(dim),
        )

        // The selection itself: drag inside to move it.
        Box(
            modifier = Modifier
                .offset(
                    x = with(density) { leftPx.toDp() },
                    y = with(density) { topPx.toDp() },
                )
                .size(
                    width = with(density) { widthPx.toDp() },
                    height = with(density) { heightPx.toDp() },
                )
                .border(2.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(8.dp))
                .pointerInput(rect) {
                    detectDragGestures { change, dragAmount ->
                        change.consume()
                        onRectChange(
                            rect.copy(
                                left = (rect.left + dragAmount.x / screenWidthPx)
                                    .coerceIn(0f, 1f - rect.width),
                                top = (rect.top + dragAmount.y / screenHeightPx)
                                    .coerceIn(0f, 1f - rect.height),
                            ),
                        )
                    }
                },
        )

        // Corner handles resize the rectangle from that corner.
        val corners = listOf(
            Corner(isLeft = true, isTop = true),
            Corner(isLeft = false, isTop = true),
            Corner(isLeft = true, isTop = false),
            Corner(isLeft = false, isTop = false),
        )
        corners.forEach { corner ->
            val cornerXPx = if (corner.isLeft) leftPx else leftPx + widthPx
            val cornerYPx = if (corner.isTop) topPx else topPx + heightPx
            Box(
                modifier = Modifier
                    .offset(
                        x = with(density) { cornerXPx.toDp() } - HANDLE_TOUCH_SIZE / 2,
                        y = with(density) { cornerYPx.toDp() } - HANDLE_TOUCH_SIZE / 2,
                    )
                    .size(HANDLE_TOUCH_SIZE)
                    .pointerInput(rect, corner) {
                        detectDragGestures { change, dragAmount ->
                            change.consume()
                            onRectChange(
                                resize(
                                    rect = rect,
                                    corner = corner,
                                    dragXFraction = dragAmount.x / screenWidthPx,
                                    dragYFraction = dragAmount.y / screenHeightPx,
                                ),
                            )
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(HANDLE_SIZE)
                        .background(MaterialTheme.colorScheme.primary, CircleShape)
                        .border(2.dp, Color.White, CircleShape),
                )
            }
        }

        Text(
            text = "Geser kotak ke bubble, tarik sudutnya untuk mengubah ukuran",
            color = Color.White,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(horizontal = 24.dp, vertical = 12.dp)
                .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(12.dp))
                .padding(horizontal = 12.dp, vertical = 8.dp),
        )

        Row(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 12.dp, vertical = 12.dp)
                .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(16.dp))
                .padding(horizontal = 8.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onCancel, enabled = !isTranslating) {
                Text(if (hasResults) "Selesai" else "Batal", color = Color.White)
            }
            OutlinedButton(onClick = onTranslateWholePage, enabled = !isTranslating) {
                Text("Seluruh halaman")
            }
            Button(onClick = onTranslateSelection, enabled = !isTranslating) {
                Text(if (isTranslating) "Menerjemahkan..." else "Terjemahkan kotak ini")
            }
        }
    }
}

private data class Corner(val isLeft: Boolean, val isTop: Boolean)

private fun resize(
    rect: SelectionRect,
    corner: Corner,
    dragXFraction: Float,
    dragYFraction: Float,
): SelectionRect {
    var left = rect.left
    var top = rect.top
    var right = rect.right
    var bottom = rect.bottom
    if (corner.isLeft) {
        left = min(rect.right - MIN_SELECTION_WIDTH_FRACTION, max(0f, rect.left + dragXFraction))
    } else {
        right = max(rect.left + MIN_SELECTION_WIDTH_FRACTION, min(1f, rect.right + dragXFraction))
    }
    if (corner.isTop) {
        top = min(rect.bottom - MIN_SELECTION_HEIGHT_FRACTION, max(0f, rect.top + dragYFraction))
    } else {
        bottom = max(rect.top + MIN_SELECTION_HEIGHT_FRACTION, min(1f, rect.bottom + dragYFraction))
    }
    return SelectionRect(
        left = left,
        top = top,
        width = right - left,
        height = bottom - top,
    )
}

private val HANDLE_SIZE = 24.dp
private val HANDLE_TOUCH_SIZE = 48.dp
private const val MIN_SELECTION_WIDTH_FRACTION = 0.12f
private const val MIN_SELECTION_HEIGHT_FRACTION = 0.05f
