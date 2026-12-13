package org.paw.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.*

// Relative vertical interaction adapted from atsushieno/compose-audio-controls,
// ImageStripKnob (MIT, see assets/licenses). Original vector rendering.
@Composable
internal fun Dial(label: String, value: Float, diameter: Dp, onMove: (Float)->Unit,
                  onCommit: ()->Unit, reset: ()->Unit) {
    val density = LocalDensity.current
    var position by remember { mutableFloatStateOf(value) }
    val drag = rememberDraggableState { pixels ->
        position = (position - pixels / (density.density * 160f)).coerceIn(0f,1f)
        onMove(position)
    }
    val latestReset by rememberUpdatedState(reset)
    Canvas(Modifier.size(diameter).semantics {
        contentDescription = label
        progressBarRangeInfo = ProgressBarRangeInfo(value,0f..1f)
        setProgress { onMove(it.coerceIn(0f,1f)); onCommit(); true }
    }.pointerInput(Unit) { detectTapGestures(onDoubleTap = { latestReset() }) }
        .draggable(drag, Orientation.Vertical, onDragStarted = { position=value }, onDragStopped = { onCommit() })) {
        val r=size.minDimension/2
        val v=value.coerceIn(0f,1f)
        fun polar(angle: Float, scale: Float): Offset {
            val a=angle*PI/180
            return center+Offset(cos(a).toFloat(),sin(a).toFloat())*(r*scale)
        }
        val arcSize=Size(r*1.64f,r*1.64f)
        val origin=center-Offset(r*.82f,r*.82f)
        val stroke=Stroke(r*.077f,cap=StrokeCap.Round)
        for (i in 0..30) {
            val a=135f+i*9f
            drawLine(if(i%5==0) Colors.dim else Ceramic.slate,polar(a,if(i%5==0) .90f else .94f),polar(a,.98f),1.dp.toPx())
        }
        drawArc(Ceramic.silver,135f,270f,false,origin,arcSize,style=stroke)
        drawArc(Ceramic.cyan,135f,270*v,false,origin,arcSize,style=stroke)
        drawCircle(Brush.radialGradient(listOf(Ceramic.graphite.copy(alpha=.55f),Color.Transparent),
            center+Offset(r*.035f,r*.11f),r*.86f),r*.87f,center+Offset(r*.035f,r*.11f))
        drawCircle(Brush.linearGradient(listOf(Color.White,Ceramic.silver,Ceramic.slate)),r*.69f)
        drawCircle(Brush.linearGradient(listOf(Color.White,Ceramic.porcelain,Ceramic.ceramic)),r*.64f)
        drawCircle(Color.White.copy(alpha=.74f),r*.61f,style=Stroke(1.dp.toPx()))
        val angle=135f+270*v
        drawLine(Ceramic.ink,polar(angle,.40f),polar(angle,.58f),r*.065f,StrokeCap.Round)
        drawCircle(Color.White,r*.037f,polar(angle,.82f))
    }
}
