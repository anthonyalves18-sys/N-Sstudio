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
    style: KnobStyle = KnobStyle.SculptedIndustrial,
    showTicks: Boolean = diameter >= 44.dp,
) {
    IndustrialDial(
        label = label,
        value = value,
        diameter = diameter,
        onMove = onMove,
        onCommit = onCommit,
        reset = reset,
        accent = accent,
        defaultFrac = defaultFrac,
        style = style,
        showTicks = showTicks,
    )
}
