package eu.kanade.tachiyomi.ui.reader.translate

import androidx.compose.foundation.Canvas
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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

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
 *
 * The rectangle lives in local state and the gesture detectors are keyed
 * once, reading and writing that state directly. Hoisting the rectangle to
 * the activity and re-keying pointerInput on every change restarted the
 * drag detector on each move event, which made dragging stutter badly.
 */
@Composable
fun TranslateSelectionOverlay(
    initialRect: SelectionRect,
    isTranslating: Boolean,
    hasResults: Boolean,
    onCancel: () -> Unit,
    onReset: () -> Unit,
    onTranslateSelection: (SelectionRect) -> Unit,
    onRectChange: (SelectionRect) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val rectState = remember { mutableStateOf(initialRect) }
    LaunchedEffect(rectState.value) { onRectChange(rectState.value) }
    val rect = rectState.value
    val primary = MaterialTheme.colorScheme.primary

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val screenWidthPx = with(density) { maxWidth.toPx() }
        val screenHeightPx = with(density) { maxHeight.toPx() }

        // Dim everything outside the selection and draw its border in one
        // canvas pass, so a drag only redraws instead of relayouting boxes.
        Canvas(modifier = Modifier.fillMaxSize()) {
            val current = rectState.value
            val leftPx = current.left * size.width
            val topPx = current.top * size.height
            val widthPx = current.width * size.width
            val heightPx = current.height * size.height
            val dim = Color.Black.copy(alpha = 0.45f)
            drawRect(dim, Offset.Zero, Size(size.width, topPx))
            drawRect(
                dim,
                Offset(0f, topPx + heightPx),
                Size(size.width, size.height - topPx - heightPx),
            )
            drawRect(dim, Offset(0f, topPx), Size(leftPx, heightPx))
            drawRect(
                dim,
                Offset(leftPx + widthPx, topPx),
                Size(size.width - leftPx - widthPx, heightPx),
            )
            drawRect(
                color = primary,
                topLeft = Offset(leftPx, topPx),
                size = Size(widthPx, heightPx),
                style = Stroke(width = 2.dp.toPx()),
            )
        }

        // The selection itself: drag inside to move it. The offset lambda
        // runs in the layout phase, so moving does not recompose the box.
        Box(
            modifier = Modifier
                .offset {
                    val current = rectState.value
                    IntOffset(
                        (current.left * screenWidthPx).roundToInt(),
                        (current.top * screenHeightPx).roundToInt(),
                    )
                }
                .size(
                    width = with(density) { (rect.width * screenWidthPx).toDp() },
                    height = with(density) { (rect.height * screenHeightPx).toDp() },
                )
                .pointerInput(Unit) {
                    detectDragGestures { change, dragAmount ->
                        change.consume()
                        val current = rectState.value
                        rectState.value = current.copy(
                            left = (current.left + dragAmount.x / screenWidthPx)
                                .coerceIn(0f, 1f - current.width),
                            top = (current.top + dragAmount.y / screenHeightPx)
                                .coerceIn(0f, 1f - current.height),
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
            Box(
                modifier = Modifier
                    .offset {
                        val current = rectState.value
                        val cornerXPx = if (corner.isLeft) {
                            current.left * screenWidthPx
                        } else {
                            current.right * screenWidthPx
                        }
                        val cornerYPx = if (corner.isTop) {
                            current.top * screenHeightPx
                        } else {
                            current.bottom * screenHeightPx
                        }
                        IntOffset(
                            (cornerXPx - HANDLE_TOUCH_SIZE.toPx() / 2).roundToInt(),
                            (cornerYPx - HANDLE_TOUCH_SIZE.toPx() / 2).roundToInt(),
                        )
                    }
                    .size(HANDLE_TOUCH_SIZE)
                    .pointerInput(corner) {
                        detectDragGestures { change, dragAmount ->
                            change.consume()
                            rectState.value = resize(
                                rect = rectState.value,
                                corner = corner,
                                dragXFraction = dragAmount.x / screenWidthPx,
                                dragYFraction = dragAmount.y / screenHeightPx,
                            )
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(HANDLE_SIZE)
                        .background(primary, CircleShape)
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
            if (hasResults) {
                TextButton(onClick = onReset, enabled = !isTranslating) {
                    Text("Reset", color = Color.White)
                }
            }
            Button(
                onClick = { onTranslateSelection(rectState.value) },
                enabled = !isTranslating,
            ) {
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
