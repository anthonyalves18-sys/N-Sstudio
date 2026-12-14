package org.paw.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

// Relative vertical interaction adapted from atsushieno/compose-audio-controls,
// ImageStripKnob (MIT, see assets/licenses). Original vector rendering.
// Supports double-click reset and Shift-drag fine precision (0.2x sensitivity).
@Composable
internal fun Dial(
    label: String,
    value: Float,
    diameter: Dp,
    onMove: (Float) -> Unit,
    onCommit: () -> Unit,
    reset: () -> Unit,
    accent: Color = Colors.accent,
    defaultFrac: Float? = null,
) {
    val density = LocalDensity.current
    val currentVal by rememberUpdatedState(value)
    val latestMove by rememberUpdatedState(onMove)
    val latestCommit by rememberUpdatedState(onCommit)
    val latestReset by rememberUpdatedState(reset)
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    var fineMode by remember { mutableStateOf(false) }

    val dark = StudioTheme.dark
    val trackBg = if (dark) Color(0xFF2B3342) else Colors.line
    val rimStroke = if (hovered) Colors.lineHi else if (dark) Color(0xFF3B4558) else Colors.line
    val wellFill = if (dark) Color(0xFF171B23) else Colors.well
    val capTop = if (dark) Color(0xFF353E4E) else Color(0xFFFFFFFF)
    val capBot = if (dark) Color(0xFF1E242E) else Color(0xFFD5DCE4)
    val detentColor = if (dark) Color(0xFF6E7C94) else Colors.dim

    Canvas(
        Modifier
            .size(diameter)
            .hoverable(interaction)
            .semantics {
                contentDescription = label
                progressBarRangeInfo = ProgressBarRangeInfo(value, 0f..1f)
                setProgress { latestMove(it.coerceIn(0f, 1f)); latestCommit(); true }
            }
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val ev = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                        fineMode = ev.keyboardModifiers.isShiftPressed
                    }
                }
            }
            .pointerInput(Unit) {
                detectTapGestures(onDoubleTap = { latestReset() })
            }
            .pointerInput(density) {
                var pos = 0f
                detectVerticalDragGestures(
                    onDragStart = { pos = currentVal },
                    onDragEnd = { latestCommit() },
                    onDragCancel = { latestCommit() },
                ) { change, dy ->
                    change.consume()
                    val scale = if (fineMode) 0.2f else 1f
                    pos = (pos - (dy * scale) / (density.density * 150f)).coerceIn(0f, 1f)
                    latestMove(pos)
                }
            },
    ) {
        val r = size.minDimension / 2f
        val v = value.coerceIn(0f, 1f)
        fun polar(angle: Float, scale: Float): Offset {
            val a = angle * PI / 180.0
            return center + Offset(cos(a).toFloat(), sin(a).toFloat()) * (r * scale)
        }
        val arcRad = r * 0.84f
        val arcSize = Size(arcRad * 2f, arcRad * 2f)
        val origin = center - Offset(arcRad, arcRad)
        val stroke = Stroke(maxOf(2.dp.toPx(), r * 0.095f), cap = StrokeCap.Round)

        // Default-value detent notch on the outer ring
        defaultFrac?.let { df ->
            val da = 135f + 270f * df.coerceIn(0f, 1f)
            drawLine(detentColor, polar(da, 0.88f), polar(da, 1.0f), 1.4.dp.toPx())
        }

        // Background 270° track & active value arc
        drawArc(trackBg, 135f, 270f, false, origin, arcSize, style = stroke)
        if (v > 0.004f) {
            drawArc(accent, 135f, 270f * v, false, origin, arcSize, style = stroke)
        }

        // Machined recessed bezel & anodized cap
        drawCircle(wellFill, r * 0.67f)
        drawCircle(rimStroke, r * 0.67f, style = Stroke(1.1.dp.toPx()))
        drawCircle(
            Brush.verticalGradient(listOf(capTop, capBot), center.y - r * 0.56f, center.y + r * 0.56f),
            r * 0.56f,
        )

        // Pointer needle
        val angle = 135f + 270f * v
        drawLine(accent, polar(angle, 0.22f), polar(angle, 0.54f), maxOf(1.8.dp.toPx(), r * 0.075f), StrokeCap.Round)
    }
}
