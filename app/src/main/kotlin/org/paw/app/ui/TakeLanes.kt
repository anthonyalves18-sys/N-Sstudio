package org.paw.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import org.paw.app.PeakData
import org.paw.app.SongController
import org.paw.app.model.MIN_CLIP_FRAMES
import org.paw.app.model.TakeLaneItem
import org.paw.app.model.Track
import org.paw.app.model.snapFrame

private const val TAKE_HEADER_DP = 28
private const val TAKE_ROW_DP = 44

internal fun SongUi.takeLanesHeight(track: Track): Dp {
    if (track.id !in openTakeLanes || track.takeLanes.isEmpty()) return 0.dp
    return (TAKE_HEADER_DP + track.takeLanes.size * TAKE_ROW_DP).dp
}

/**
 * Collapsible non-destructive take lanes beneath a track.
 * Users can audition individual takes, swipe horizontally across any take lane to comp
 * a region into the composite performance, promote a full take, and configure comp crossfades.
 */
@Composable
internal fun TakeLanes(
    controller: SongController,
    ui: SongUi,
    track: Track,
    tl: TimelineState,
    peaks: Map<String, PeakData>,
    headerW: Dp,
) {
    if (track.id !in ui.openTakeLanes || track.takeLanes.isEmpty()) return
    val auditionId = controller.auditionTake[track.id]

    Column(
        Modifier
            .fillMaxWidth()
            .background(Colors.well)
            .border(1.dp, Colors.line),
    ) {
        // Take lanes toolbar: crossfade selector + audition status + collapse
        Row(
            Modifier
                .fillMaxWidth()
                .height(TAKE_HEADER_DP.dp)
                .background(Colors.surface)
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Text(
                "${track.name} · TAKES (${track.takeLanes.size})",
                style = LabelStyle.copy(fontSize = 9.5.sp, color = Colors.accent),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text("Swipe any take lane to comp", style = DimStyle.copy(fontSize = 9.5.sp), maxLines = 1)
            Text("XFade:", style = MonoDimStyle.copy(fontSize = 9.5.sp))
            listOf(0, 5, 8, 15, 25).forEach { ms ->
                KeyCap("${ms}ms", track.compCrossfadeMs == ms) {
                    controller.setCompCrossfadeMs(track.id, ms)
                }
            }
            if (auditionId != null) {
                KeyCap("Exit Audition", true) { controller.clearAuditionTake(track.id) }
            }
            KeyCap("Hide") { ui.openTakeLanes -= track.id }
        }

        // One aligned sub-lane per recorded take
        for (item in track.takeLanes) {
            key(item.id) {
                TakeLaneRow(
                    controller = controller,
                    ui = ui,
                    track = track,
                    item = item,
                    tl = tl,
                    peakData = peaks[item.take],
                    headerW = headerW,
                    auditioning = auditionId == item.id,
                )
            }
        }
    }
}

@Composable
private fun TakeLaneRow(
    controller: SongController,
    ui: SongUi,
    track: Track,
    item: TakeLaneItem,
    tl: TimelineState,
    peakData: PeakData?,
    headerW: Dp,
    auditioning: Boolean,
) {
    val activeRegions = remember(track.compRegions, item.id) {
        track.compRegions.filter { it.takeItemId == item.id }
    }
    var swipeRange by remember(item.id) { mutableStateOf<LongRange?>(null) }

    Row(
        Modifier
            .fillMaxWidth()
            .height(TAKE_ROW_DP.dp)
            .border(0.5.dp, Colors.line.copy(alpha = 0.65f)),
    ) {
        // Left header cell aligned with main track header
        Row(
            Modifier
                .width(headerW)
                .fillMaxHeight()
                .background(if (auditioning) Colors.accentFill else Colors.panel)
                .padding(horizontal = 6.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    item.label.ifBlank { "Take ${item.id}" },
                    style = MonoStyle.copy(
                        fontSize = 10.sp,
                        color = if (auditioning || activeRegions.isNotEmpty()) Colors.text else Colors.dim,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    if (auditioning) "AUDITION"
                    else if (activeRegions.isNotEmpty()) "${activeRegions.size} active"
                    else "inactive",
                    style = MonoDimStyle.copy(
                        fontSize = 8.5.sp,
                        color = if (auditioning) Colors.green else if (activeRegions.isNotEmpty()) Colors.accent else Colors.muted,
                    ),
                    maxLines = 1,
                )
            }
            Box(
                Modifier
                    .height(22.dp)
                    .clip(RoundedCornerShape(Dimens.corner))
                    .background(if (auditioning) Colors.green else Colors.raised)
                    .border(1.dp, if (auditioning) Colors.green else Colors.line, RoundedCornerShape(Dimens.corner))
                    .clickable { controller.toggleAuditionTake(track.id, item.id) }
                    .padding(horizontal = 5.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text("Aud", style = MonoStyle.copy(fontSize = 9.sp, color = if (auditioning) Colors.bg else Colors.text))
            }
            Box(
                Modifier
                    .height(22.dp)
                    .clip(RoundedCornerShape(Dimens.corner))
                    .background(Colors.raised)
                    .border(1.dp, Colors.line, RoundedCornerShape(Dimens.corner))
                    .clickable { controller.useFullTake(track.id, item.id) }
                    .padding(horizontal = 5.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text("Full", style = MonoStyle.copy(fontSize = 9.sp, color = Colors.dim))
            }
        }

        // Right timeline lane with aligned waveform and swipe-to-comp gesture
        Canvas(
            Modifier
                .weight(1f)
                .fillMaxHeight()
                .clipToBounds()
                .background(Colors.bg)
                .pointerInput(track.id, item.id, tl, ui.snap) {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        val startF = controller.song.snapFrame(
                            tl.frameAt(down.position.x).coerceIn(item.start, item.end),
                            ui.snap,
                        )
                        down.consume()
                        var endF = startF
                        var dragged = false
                        do {
                            val ev = awaitPointerEvent()
                            val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                            if (abs(ch.position.x - down.position.x) > viewConfiguration.touchSlop) {
                                dragged = true
                            }
                            endF = controller.song.snapFrame(
                                tl.frameAt(ch.position.x).coerceIn(item.start, item.end),
                                ui.snap,
                            )
                            if (dragged) {
                                swipeRange = minOf(startF, endF)..maxOf(startF, endF)
                            }
                            ch.consume()
                        } while (ch.pressed)
                        val r = swipeRange
                        swipeRange = null
                        if (dragged && r != null && (r.last - r.first) >= MIN_CLIP_FRAMES) {
                            controller.selectCompRegion(track.id, item.id, r.first, r.last)
                        } else if (!dragged) {
                            // Single tap promotes the take across a 1-bar slice or auditions if tapped on header.
                            val span = max(MIN_CLIP_FRAMES, controller.song.sampleRate.toLong())
                            val tapStart = startF.coerceIn(item.start, item.end)
                            val tapEnd = (tapStart + span).coerceAtMost(item.end)
                            if (tapEnd - tapStart >= MIN_CLIP_FRAMES) {
                                controller.selectCompRegion(track.id, item.id, tapStart, tapEnd)
                            }
                        }
                    }
                },
        ) {
            drawGrid(tl, controller.song, ui.clockAsTime)
            val x0 = tl.pxOf(item.start)
            val x1 = tl.pxOf(item.end)
            val top = 3f
            val bot = size.height - 3f
            if (x1 >= 0f && x0 <= size.width && x1 > x0) {
                val clipL = x0.coerceAtLeast(0f)
                val clipR = x1.coerceAtMost(size.width)
                // Base muted take body
                drawRect(
                    Colors.panel.copy(alpha = 0.72f),
                    topLeft = Offset(clipL, top),
                    size = Size(clipR - clipL, bot - top),
                )
                // Highlighted active comp regions belonging to this take
                for (r in activeRegions) {
                    val rx0 = tl.pxOf(r.start).coerceIn(clipL, clipR)
                    val rx1 = tl.pxOf(r.end).coerceIn(clipL, clipR)
                    if (rx1 > rx0) {
                        drawRect(
                            Colors.accent.copy(alpha = 0.30f),
                            topLeft = Offset(rx0, top),
                            size = Size(rx1 - rx0, bot - top),
                        )
                        drawRect(
                            Colors.accent,
                            topLeft = Offset(rx0, top),
                            size = Size(rx1 - rx0, bot - top),
                            style = Stroke(1.5f),
                        )
                    }
                }
                // Live swipe preview
                swipeRange?.let { r ->
                    val sx0 = tl.pxOf(r.first).coerceIn(clipL, clipR)
                    val sx1 = tl.pxOf(r.last).coerceIn(clipL, clipR)
                    if (sx1 > sx0) {
                        drawRect(
                            Colors.warn.copy(alpha = 0.35f),
                            topLeft = Offset(sx0, top),
                            size = Size(sx1 - sx0, bot - top),
                        )
                        drawRect(
                            Colors.warn,
                            topLeft = Offset(sx0, top),
                            size = Size(sx1 - sx0, bot - top),
                            style = Stroke(1.5f),
                        )
                    }
                }
                // Simple peak waveform preview aligned to timeline
                if (peakData != null && peakData.data.size >= 2 && peakData.bucketFrames > 0) {
                    val midY = (top + bot) * 0.5f
                    val halfH = (bot - top) * 0.44f
                    val buckets = peakData.data.size / 2
                    val startPx = clipL.toInt()
                    val endPx = clipR.toInt()
                    val step = 2
                    for (px in startPx until endPx step step) {
                        val f = tl.frameAt(px.toFloat())
                        val src = item.srcStart + (f - item.start)
                        val b = (src / peakData.bucketFrames).toInt()
                        if (b !in 0 until buckets) continue
                        val lo = peakData.data[b * 2].toFloat() / 127f
                        val hi = peakData.data[b * 2 + 1].toFloat() / 127f
                        val inComp = activeRegions.any { f in it.start until it.end } || auditioning
                        val col = if (inComp) Colors.text.copy(alpha = 0.90f) else Colors.dim.copy(alpha = 0.55f)
                        drawLine(
                            col,
                            Offset(px.toFloat(), midY - hi * halfH),
                            Offset(px.toFloat(), midY - lo * halfH),
                            strokeWidth = 1.2f,
                        )
                    }
                }
                drawRect(
                    if (auditioning) Colors.green else Colors.line,
                    topLeft = Offset(clipL, top),
                    size = Size(clipR - clipL, bot - top),
                    style = Stroke(if (auditioning) 1.8f else 1f),
                )
            }
            val headX = tl.pxOf(controller.playheadFrame)
            if (headX in 0f..size.width) {
                drawLine(Colors.text.copy(alpha = 0.85f), Offset(headX, 0f), Offset(headX, size.height), strokeWidth = 1.3f)
            }
        }
    }
}
