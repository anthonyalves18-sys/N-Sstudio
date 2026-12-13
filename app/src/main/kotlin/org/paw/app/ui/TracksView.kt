package org.paw.app.ui
import org.paw.app.TUNE
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.paw.app.PeakData
import org.paw.app.SongController
import org.paw.app.TRANSPORT_STOPPED
import org.paw.app.model.INPUT_CH2
import org.paw.app.model.INPUT_NONE
import org.paw.app.model.INPUT_STEREO
import org.paw.app.model.InputDevice
import org.paw.app.model.MASTER_TRACK_ID
import org.paw.app.model.SnapGrid
import org.paw.app.model.TRACK_BEAT
import org.paw.app.model.Track
import org.paw.app.model.barStartFrame

internal fun tracksHeaderWidth(compact: Boolean): Dp = if (compact) 108.dp else 132.dp

private val OVERVIEW_ROW_H = 48.dp
private val TRACKS_RULER_H = 28.dp
private val WIDE_RULER_H = 48.dp
private val ZOOM_W = 100.dp

/** Makes [trackId] the one the panels act on, and the one Beats opens on
 *  when it is a beat track. */
internal fun selectTrack(controller: SongController, ui: SongUi, trackId: Int) {
    if(controller.selectedClip?.first!=trackId) controller.selectedClip=null
    controller.selectedTrack = trackId
    if (controller.song.track(trackId)?.kind == TRACK_BEAT && ui.beatsTrack != trackId) {
        ui.beatsTrack = trackId
        if (controller.song.pattern(ui.beatsPattern)?.track != trackId) ui.beatsPattern = null
    }
}

internal fun SongController.clearTimelineSelection() {
    selectedClip = null
    selectedTrack = null
}

internal fun SongController.tapTrack(ui: SongUi, id: Int) {
    val deselect = selectedTrack == id && selectedClip == null
    clearTimelineSelection()
    if (!deselect) selectTrack(this, ui, id)
}

internal fun SongController.tapLane(ui: SongUi, id: Int, clipId: Int?) {
    if (clipId == null) {
        clearTimelineSelection()
    } else if (selectedClip == (id to clipId)) {
        if(song.track(id)?.kind==TRACK_BEAT) selectedClip=null else clearTimelineSelection()
    } else {
        selectTrack(this, ui, id)
        selectedClip = id to clipId
    }
}

// --------------------------------------------------------------- tracks view --

@Composable
internal fun TracksView(
    controller: SongController,
    ui: SongUi,
    tl: TimelineState,
    peaks: Map<String, PeakData>,
    compact: Boolean,
    short: Boolean,
) {
    val song = controller.song
    val headerW = tracksHeaderWidth(compact)
    val focus = controller.selectedClip?.first ?: controller.selectedTrack
    val resting = listOf(52,58,84)[ui.laneSize]
    val heights = song.tracks.map { track ->
        key(track.id) {
            val edit = 116
            animateDpAsState((if(track.id==focus) edit else resting).dp,
                tween(165),label="Lane focus").value
        }
    }
    // Prefix offsets keep viewport culling correct during the animation.
    val density=LocalDensity.current
    val offsets=heights.runningFold(0f) { y,h -> y+with(density){h.roundToPx()} }

    Column(Modifier.fillMaxSize()) {

        RulerBlock(controller, ui, tl, headerW, wide = !compact)

        BoxWithConstraints(Modifier.weight(1f)) {


            val laneScroll = rememberScrollState()
            var viewportPx by remember { mutableIntStateOf(0) }

            // The timeline continues under the last track: grid and playhead
            // run the full height, so leftover space reads as workspace. It
            // is as wide as the lanes, so it also reports their width when
            // there are none.
            Canvas(
                Modifier
                    .fillMaxSize()
                    .padding(start = headerW)
                    .onSizeChanged { tl.laneWidthPx = it.width.toFloat() },
            ) {
                drawGrid(tl, song, ui.clockAsTime)
                val px = tl.pxOf(controller.playheadFrame)
                if (px in 0f..size.width) {
                    drawLine(Colors.accent, Offset(px, 0f), Offset(px, size.height), strokeWidth = 2f)
                }
            }

            val headerPx = with(LocalDensity.current) { headerW.toPx() }
            // The gesture outlives this composition, so it reads where the
            // lanes end through state rather than from the first values.
            val lanesBottom by rememberUpdatedState(offsets.last())
            Column(
                Modifier
                    .fillMaxSize()
                    .onSizeChanged { viewportPx = it.height }
                    .emptyAreaGestures(tl, controller, headerPx) { lanesBottom - laneScroll.value }
                    .scrollCues(laneScroll, vertical = true)
                    .verticalScroll(laneScroll),
            ) {
                song.tracks.forEachIndexed { index, track ->
                    key(track.id) {
                        val selected = focus == track.id
                        Row(Modifier.fillMaxWidth().height(heights[index])) {
                            TrackHeader(
                                track, controller, ui, selected, wide = !compact, expanded=heights[index] >= 112.dp,
                                modifier = Modifier.width(headerW).fillMaxHeight(),
                            )
                            Box(Modifier.weight(1f).fillMaxHeight()) {
                                ClipLane(
                                    track, controller, ui, tl, peaks,
                                    laneScroll, offsets[index], viewportPx,
                                    trackSelected = selected,
                                    modifier = Modifier.fillMaxSize(),
                                )
                                // Only while nothing on the lane is selected: the ghost would
                                // sit on a selected clip's trim grips.
                                if (selected && track.kind == TRACK_BEAT && controller.selectedClip?.first != track.id) {
                                    PatternGhost(controller, ui, tl, track)
                                }
                            }
                        }
                    }
                }

            }
        }
    }
}

@Composable
private fun RulerBlock(controller: SongController, ui: SongUi, tl: TimelineState, headerW: Dp, wide: Boolean) {
    Row(Modifier.fillMaxWidth().height(42.dp)) {
        Row(Modifier.width(headerW).fillMaxHeight().background(Colors.panel),verticalAlignment=Alignment.CenterVertically) {
            Tool(org.paw.app.R.drawable.lc_plus,"New audio track",ink=Ceramic.ink) {controller.addTrack()}
            Tool(org.paw.app.R.drawable.lc_maximize_2,"Fit song",ink=Ceramic.ink) {
                tl.fitTo(maxOf(controller.song.endFrame,FIT_MIN_SECONDS*controller.song.sampleRate))
            }
            SnapButton(ui,Modifier.weight(1f))
        }
        Column(Modifier.weight(1f)) {
            Overview(tl,controller,Modifier.fillMaxWidth().height(14.dp))
            Ruler(tl,controller,ui,Modifier.fillMaxWidth().height(28.dp))
        }
    }
}

@Composable
private fun SnapButton(ui: SongUi, modifier: Modifier) {
    val shape = RoundedCornerShape(Dimens.corner)
    val on = ui.snap != SnapGrid.Off
    Column(
        modifier
            .heightIn(min = Dimens.touch)
            .clip(shape)
            .background(if (on) Colors.accent.copy(alpha = 0.12f) else Colors.panel)
            .border(1.dp, if (on) Colors.accent.copy(alpha = 0.55f) else Colors.line, shape)
            .clickable {
                ui.snap = when (ui.snap) {
                    SnapGrid.Bar -> SnapGrid.Beat
                    SnapGrid.Beat -> SnapGrid.Off
                    SnapGrid.Off -> SnapGrid.Bar
                }
            },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text("SNAP", style = LabelStyle.copy(fontSize = 8.sp, letterSpacing = 1.sp), maxLines = 1)
        Text(
            ui.snap.name,
            style = ButtonStyle.copy(color = if (on) Colors.accent else Colors.dim, fontSize = 13.sp),
            maxLines = 1,
        )
    }
}

// -------------------------------------------------------------- track header --

/**
 * The lane's left panel: name, input, arm / monitor / mute / solo, and the
 * level meter down the right edge. The name opens the track's inspector and
 * the input button opens it at the input list; the rest of the header only
 * selects the track, so a near miss on a toggle never covers the song.
 */
@Composable
private fun TrackHeader(
    track: Track,
    controller: SongController,
    ui: SongUi,
    selected: Boolean,
    expanded: Boolean,
    wide: Boolean,
    modifier: Modifier = Modifier,
) {
    val open: (Boolean) -> Unit = { focusInput ->
        selectTrack(controller, ui, track.id)
        ui.open(SongPanel.Inspector(track.id, focusInput = focusInput))
    }
    val beat = track.kind == TRACK_BEAT
    val tune=track.effects.firstOrNull { it.pluginId==TUNE }
    val fx=track.effects.filterNot { it.pluginId==TUNE }
    val links: @Composable () -> Unit = {
        if(!beat) LaneLink("Tune",tune?.let { !it.bypass && it.mix>0 && it.values.getOrNull(2)!=0f }) {
            selectTrack(controller,ui,track.id)
            ui.open(SongPanel.Inspector(track.id,InspectorTab.Fx))
            ui.plugin=OpenFx(track.id,0,TUNE)
        }
        LaneLink("FX",if(fx.isEmpty()) null else fx.any { !it.bypass && it.mix>0 }) {
            selectTrack(controller,ui,track.id)
            ui.open(SongPanel.Inspector(track.id,InspectorTab.Fx))
        }
    }
    Row(modifier.background(if(selected) Colors.raised else Colors.panel)
        .clickable { controller.tapTrack(ui,track.id) }.padding(vertical=2.dp)) {
        Box(Modifier.width(4.dp).fillMaxHeight().background(controller.colors.read(track.id)))
        Column(Modifier.weight(1f).padding(horizontal=2.dp).fillMaxHeight(),verticalArrangement=Arrangement.SpaceEvenly) {
            Row(Modifier.height(22.dp),verticalAlignment=Alignment.CenterVertically) {
                Text(track.name,Modifier.weight(1f).padding(start=3.dp),style=NameStyle.copy(fontSize=12.sp),maxLines=1,overflow=TextOverflow.Ellipsis)
                Tool(org.paw.app.R.drawable.lc_ellipsis,"Track inspector",ink=Ceramic.ink,size=22.dp) {open(false)}
            }
            Row(Modifier.height(26.dp),verticalAlignment=Alignment.CenterVertically) {
                links()
                Text(listOfNotNull(if(track.armed) "R" else null,if(track.monitor) "I" else null,
                    if(track.mute) "M" else null,if(track.solo) "S" else null).joinToString(""),
                    style=MonoDimStyle.copy(fontSize=10.sp,color=if(track.armed) Colors.red else Ceramic.ink),maxLines=1)
            }
            if(expanded) {
                Row(Modifier.height(26.dp)) { GainSlider(controller,track.id,track.gain,Modifier.weight(1f)) }
                Row(Modifier.height(30.dp)) {
                    if(!beat) InputToggles(track,controller)
                    MixToggles(track,controller)
                }
            }
        }
        LiveMeter(controller,track.id,Modifier.fillMaxHeight(),vertical=true,thickness=4.dp)
    }
}

@Composable
private fun LaneLink(name:String, active:Boolean?, action:()->Unit) {
    Box(Modifier.width(if(name=="FX") 28.dp else 40.dp).height(26.dp).clickable(onClick=action),contentAlignment=Alignment.Center) {
        Column(horizontalAlignment=Alignment.CenterHorizontally) {
            Text(name,style=ButtonStyle.copy(fontSize=11.sp,color=if(active==true) Ceramic.ink else Colors.dim))
            Box(Modifier.padding(top=1.dp).width(18.dp).height(3.dp).clip(RoundedCornerShape(2.dp))
                .background(when(active){true->Ceramic.cyan;false->Ceramic.amber;null->Ceramic.silver}))
        }
    }
}

@Composable
private fun RowScope.InputToggles(track: Track, controller: SongController) {
    Toggle("", track.armed, Colors.red, icon = ArmGlyph, modifier = Modifier.weight(1f).height(Dimens.touch), onClick = {
        controller.setArmed(track.id, !track.armed)
    })
    MonitorToggle(track, controller, Dimens.touch, Modifier.weight(1f).height(Dimens.touch))
}

@Composable
private fun RowScope.MixToggles(track: Track, controller: SongController) {
    Toggle("M", track.mute, Colors.warn, modifier = Modifier.weight(1f).height(Dimens.touch), onClick = {
        controller.updateTrack(track.id) { it.copy(mute = !it.mute) }
    })
    Toggle("S", track.solo, Colors.green, modifier = Modifier.weight(1f).height(Dimens.touch), onClick = {
        controller.updateTrack(track.id) { it.copy(solo = !it.solo) }
    })
}

/** Software input monitoring: the armed input through the chain to the mix. */
@Composable
internal fun MonitorToggle(track: Track, controller: SongController, size: Dp, modifier: Modifier = Modifier) {
    Toggle("", track.monitor, Colors.green, size = size, modifier = modifier, icon = HeadphonesGlyph, onClick = {
        controller.setMonitor(track.id, !track.monitor)
    })
}

// Levels move at the poll rate, so the read lives in its own composable: a
// meter change repaints one bar instead of recomposing a whole header.
@Composable
internal fun LiveMeter(
    controller: SongController,
    trackId: Int,
    modifier: Modifier = Modifier,
    vertical: Boolean = false,
    thickness: Dp = 8.dp,
) {
    MeterBar(
        if (trackId == MASTER_TRACK_ID) controller.masterPeak
        else controller.meters[trackId] ?: 0f,
        modifier,
        hold = controller.meterHold,
        resetKey = controller.status.transport != TRANSPORT_STOPPED,
        vertical = vertical,
        thickness = thickness,
    )
}

// The badge names the channel, "1", "2", "1+2", or "MIC" for the phone's
// own microphone; the device itself is in the top bar.
internal fun inputBadge(track: Track): String {
    val device = track.inputDevice
    if (device == InputDevice.None || track.inputMode == INPUT_NONE) return "OFF"
    if (device == InputDevice.Mic) return "MIC"
    return when (track.inputMode) {
        INPUT_CH2 -> "2"
        INPUT_STEREO -> "1+2"
        else -> "1"
    }
}

// ------------------------------------------------------------- pattern ghost --

/**
 * On the selected beat lane: one tap puts the pattern Beats last showed (or
 * the track's first) at the first free bar from the playhead on. Reads the playhead, so it
 * lives apart from the lane and only it follows the clock. While a finger is
 * on it the bar holds still, so the target cannot move under the tap.
 */
@Composable
private fun BoxScope.PatternGhost(controller: SongController, ui: SongUi, tl: TimelineState, track: Track) {
    val patterns = controller.patternsFor(track.id)
    val pattern = patterns.find { it.id == ui.beatsPattern } ?: patterns.firstOrNull() ?: return
    val press = remember { MutableInteractionSource() }
    val pressed by press.collectIsPressedAsState()
    // The first bar the pattern fits without covering a clip, so the ghost
    // steps past each clip it places instead of stacking another on it.
    val live = controller.freeBarFor(track.id, pattern.id)
    val held = remember(pressed) { live }
    val bar = if (pressed) held else live
    val x = tl.pxOf(controller.song.barStartFrame(bar))
    if (x < 0f || x > tl.laneWidthPx - with(LocalDensity.current) { 48.dp.toPx() }) return
    val shape = RoundedCornerShape(Dimens.corner)
    Box(
        Modifier
            .align(Alignment.BottomStart)
            .offset { IntOffset(x.toInt(), 0) }
            .padding(start = 2.dp, bottom = 6.dp)
            .height(Dimens.touch)
            .clip(shape)
            .background(Colors.bg.copy(alpha = 0.88f))
            .drawBehind {
                drawRoundRect(
                    Colors.accent,
                    cornerRadius = CornerRadius(Dimens.corner.toPx()),
                    style = Stroke(1.5.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 7f))),
                )
            }
            .clickable(press, LocalIndication.current) { controller.placePatternAt(track.id, pattern.id, bar) }
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text("+ ${pattern.name}", style = ButtonStyle.copy(color = Colors.accent), maxLines = 1)
    }
}

// ------------------------------------------------------------ overlays -------

/**
 * Appears only while the playhead is off screen, as an arrow on the lane edge it
 * went past; one tap brings the view back and re-engages follow. Reads the
 * playhead itself so only this chip recomposes per tick.
 */
@Composable
internal fun BoxScope.PlayheadChip(controller: SongController, tl: TimelineState, compact: Boolean) {
    val ph = controller.playheadFrame
    if (!tl.isOffscreen(ph)) return
    val left = tl.pxOf(ph) < 0f
    val headerW = tracksHeaderWidth(compact)
    val shape = RoundedCornerShape(Dimens.corner)
    Box(
        Modifier
            .align(if (left) Alignment.CenterStart else Alignment.CenterEnd)
            .padding(start = if (left) headerW + 6.dp else 0.dp, end = if (left) 0.dp else 6.dp)
            .size(width = 40.dp, height = 40.dp)
            .background(Colors.bg, shape)
            .background(Colors.accent.copy(alpha = 0.22f), shape)
            .border(1.dp, Colors.accent, shape)
            .clickable {
                tl.follow = true
                tl.showFrame(controller.playheadFrame)
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            if (left) "◀" else "▶",
            style = ButtonStyle.copy(color = Colors.accent, fontSize = 14.sp),
        )
    }
}

@Composable
internal fun MessageBanner(controller: SongController, modifier: Modifier) {
    val msg = controller.message ?: return
    val shape = RoundedCornerShape(Dimens.corner)
    Box(
        modifier
            .background(Colors.raised, shape)
            .border(1.dp, Colors.line, shape)
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        // Neutral: the same line carries news, refusals and errors, and the
        // text says which.
        Text(msg, style = BodyStyle.copy(color = Colors.text), maxLines = 2)
    }
}
