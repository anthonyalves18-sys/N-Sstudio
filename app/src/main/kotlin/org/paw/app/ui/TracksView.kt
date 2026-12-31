package org.paw.app.ui
import org.paw.app.TUNE
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.isAltPressed
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerInput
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
import org.paw.app.midi.frameToTick
import org.paw.app.model.INPUT_CH2
import org.paw.app.model.INPUT_NONE
import org.paw.app.model.INPUT_STEREO
import org.paw.app.model.InputDevice
import org.paw.app.model.MASTER_TRACK_ID
import org.paw.app.model.SnapGrid
import org.paw.app.model.TRACK_BEAT
import org.paw.app.model.Track
import org.paw.app.model.barStartFrame

internal fun tracksHeaderWidth(compact: Boolean): Dp = if (compact) 136.dp else 192.dp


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
    val offsets = heights.mapIndexed { i,h ->
        val t = song.tracks[i]
        h + ui.takeLanesHeight(t) + ui.autoHeight(t)
    }.runningFold(with(density) { ui.autoHeight(song.master).toPx() }) { y,h -> y+with(density){h.roundToPx()} }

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
                    .pointerInput(tl, controller, headerPx) {
                        awaitPointerEventScope {
                            while (true) {
                                val ev = awaitPointerEvent()
                                if (ev.type == androidx.compose.ui.input.pointer.PointerEventType.Scroll) {
                                    val change = ev.changes.firstOrNull() ?: continue
                                    val delta = change.scrollDelta
                                    val mods = ev.keyboardModifiers
                                    val ctrlOrAlt = mods.isCtrlPressed || mods.isAltPressed
                                    val shift = mods.isShiftPressed
                                    if (ctrlOrAlt && delta.y != 0f) {
                                        val cx = (change.position.x - headerPx).coerceIn(0f, tl.laneWidthPx.coerceAtLeast(1f))
                                        val factor = if (delta.y < 0f) 1.25f else 1f / 1.25f
                                        releaseFollow(tl, controller)
                                        tl.zoom(factor, cx)
                                        change.consume()
                                    } else if (shift && delta.y != 0f) {
                                        releaseFollow(tl, controller)
                                        tl.pan(-delta.y * 64f)
                                        change.consume()
                                    } else if (delta.x != 0f) {
                                        releaseFollow(tl, controller)
                                        tl.pan(-delta.x * 64f)
                                        change.consume()
                                    }
                                }
                            }
                        }
                    }
                    .emptyAreaGestures(tl, controller, headerPx) { lanesBottom - laneScroll.value }
                    .scrollCues(laneScroll, vertical = true)
                    .verticalScroll(laneScroll),
            ) {
                Lanes(controller, ui, song.master, tl, headerW)
                androidx.compose.runtime.LaunchedEffect(ui.scrollLane) {
                    val wanted = ui.scrollLane ?: return@LaunchedEffect
                    val t = song.track(wanted.id) ?: return@LaunchedEffect
                    val i = song.tracks.indexOf(t)
                    val trackTop = if (i < 0) 0f else offsets[i] + with(density) { heights[i].toPx() }
                    val extraOffsetDp = if (t.id in ui.expandedExtraLanes && ui.activeAutoKey(t) != wanted) {
                        val extraIdx = ui.extraAutoLanes(t).indexOfFirst { it.key(t.id) == wanted }
                        if (extraIdx >= 0) AutomationLayoutMetrics.ACTIVE_LANE_DP + extraIdx * AutomationLayoutMetrics.EXTRA_LANE_DP else 0
                    } else 0
                    laneScroll.animateScrollTo((trackTop + with(density) { extraOffsetDp.dp.toPx() }).toInt().coerceAtLeast(0))
                    ui.scrollLane = null
                }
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
                                if (track.kind == org.paw.app.model.TRACK_INSTRUMENT) {
                                    MidiClipsLaneOverlay(track, controller, ui, tl, Modifier.fillMaxSize())
                                }
                            }
                        }
                        TakeLanes(controller, ui, track, tl, peaks, headerW)
                        Lanes(controller, ui, track, tl, headerW)
                    }
                }
            }
        }
    }
}

@Composable
private fun MidiClipsLaneOverlay(
    track: Track,
    controller: SongController,
    ui: SongUi,
    tl: TimelineState,
    modifier: Modifier,
) {
    val song = controller.song
    val currentTrack by rememberUpdatedState(track)
    Canvas(
        modifier.pointerInput(track.id) {
            detectTapGestures(
                onTap = { pos ->
                    val frame = tl.frameAt(pos.x)
                    val tick = song.frameToTick(frame)
                    val hit = currentTrack.midiClips.firstOrNull { tick in it.startTick..it.endTick }
                    selectTrack(controller, ui, currentTrack.id)
                    if (hit != null) {
                        controller.selectedMidiClip = currentTrack.id to hit.id
                    }
                    ui.openMidiEditor(currentTrack.id)
                },
                onDoubleTap = { pos ->
                    val frame = tl.frameAt(pos.x)
                    val tick = song.frameToTick(frame)
                    val hit = currentTrack.midiClips.firstOrNull { tick in it.startTick..it.endTick }
                    selectTrack(controller, ui, currentTrack.id)
                    if (hit != null) controller.selectedMidiClip = currentTrack.id to hit.id
                    if (ui.midiEditorTrackId == currentTrack.id && ui.midiEditorMaximized) {
                        ui.midiEditorMaximized = false
                    } else {
                        ui.openMidiEditor(currentTrack.id, maximize = true)
                    }
                },
            )
        },
    ) {
        val fpt = song.framesPerTick
        val selMidi = controller.selectedMidiClip
        for (mc in track.midiClips) {
            val x0 = tl.pxOf(Math.round(mc.startTick * fpt))
            val x1 = tl.pxOf(Math.round(mc.endTick * fpt))
            if (x1 < 0f || x0 > size.width) continue
            val left = x0.coerceAtLeast(0f)
            val width = (x1 - left).coerceAtLeast(6f).coerceAtMost(size.width - left)
            val isSel = selMidi?.first == track.id && selMidi.second == mc.id
            val fill = if (track.instrument?.frozen == true) androidx.compose.ui.graphics.Color(0xFF3A4E59).copy(alpha = 0.55f)
            else if (isSel) androidx.compose.ui.graphics.Color(0xFF5D89A3).copy(alpha = 0.58f)
            else androidx.compose.ui.graphics.Color(0xFF4F758C).copy(alpha = 0.42f)
            drawRect(fill, Offset(left, 3f), androidx.compose.ui.geometry.Size(width, (size.height - 6f).coerceAtLeast(4f)))
            drawRect(
                if (isSel) Colors.accent else Colors.accent.copy(alpha = 0.70f),
                Offset(left, 3f),
                androidx.compose.ui.geometry.Size(width, (size.height - 6f).coerceAtLeast(4f)),
                style = androidx.compose.ui.graphics.drawscope.Stroke(if (isSel) 1.8f else 1.1f),
            )
            val notes = mc.effectiveNotes()
            if (notes.isNotEmpty()) {
                val lo = notes.minOf { it.pitch }.coerceAtMost(48)
                val hi = notes.maxOf { it.pitch }.coerceAtLeast(lo + 12)
                val span = (hi - lo).coerceAtLeast(12).toFloat()
                for (n in notes) {
                    val nx0 = tl.pxOf(Math.round((mc.startTick + n.startTick) * fpt))
                    val nx1 = tl.pxOf(Math.round((mc.startTick + n.endTick) * fpt))
                    if (nx1 < 0f || nx0 > size.width) continue
                    val ny = size.height - 8f - ((n.pitch - lo) / span) * (size.height - 16f).coerceAtLeast(4f)
                    drawLine(androidx.compose.ui.graphics.Color(0xFFD5EAF5), Offset(nx0.coerceAtLeast(0f), ny), Offset(nx1.coerceAtMost(size.width), ny), strokeWidth = 2.2f)
                }
            }
        }
    }
}

@Composable
private fun RulerBlock(controller: SongController, ui: SongUi, tl: TimelineState, headerW: Dp, wide: Boolean) {
    Row(
        Modifier
            .fillMaxWidth()
            .height(36.dp)
            .background(Colors.surface),
    ) {
        Row(
            Modifier
                .width(headerW)
                .fillMaxHeight()
                .background(Colors.surface)
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Tool(org.paw.app.R.drawable.lc_plus, "New audio track", ink = Colors.text, size = 22.dp) { controller.addTrack() }
            // One-tap Add Guitar -> immediately opens in-context live roll + miniature MPK!
            Box(
                Modifier
                    .semantics { contentDescription = "Add Guitar track" }
                    .height(22.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(Colors.accentFill)
                    .border(1.dp, Colors.accent.copy(alpha = 0.7f), RoundedCornerShape(2.dp))
                    .clickable {
                        val id = controller.addInstrumentTrack(org.paw.app.model.PATCH_GLASS_STRUM)
                        selectTrack(controller, ui, id)
                        ui.openMidiEditor(id)
                    }
                    .padding(horizontal = 5.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text("+Gtr", style = MonoStyle.copy(fontSize = 9.sp, color = Colors.accent), maxLines = 1)
            }
            Tool(org.paw.app.R.drawable.lc_maximize_2, "Fit song", ink = Colors.text, size = 22.dp) {
                tl.fitTo(maxOf(controller.song.endFrame, FIT_MIN_SECONDS * controller.song.sampleRate))
            }
            if (wide) {
                Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    listOf("S", "M", "L").forEachIndexed { idx, lbl ->
                        val active = ui.laneSize == idx
                        Box(
                            Modifier
                                .size(16.dp, 20.dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(if (active) Colors.accentFill else Colors.raised)
                                .border(1.dp, if (active) Colors.accent else Colors.line, RoundedCornerShape(2.dp))
                                .clickable { ui.laneSize = idx },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(lbl, style = MonoStyle.copy(fontSize = 8.5.sp, color = if (active) Colors.accent else Colors.dim))
                        }
                    }
                }
            }
            AutomationSwitch(controller, ui, controller.song.master)
            SnapButton(ui, Modifier.weight(1f))
        }
        Box(Modifier.width(1.dp).fillMaxHeight().background(Colors.line))
        Column(Modifier.weight(1f)) {
            Overview(tl, controller, Modifier.fillMaxWidth().height(12.dp))
            Ruler(tl, controller, ui, Modifier.fillMaxWidth().height(24.dp))
        }
    }
    Box(Modifier.fillMaxWidth().height(1.dp).background(Colors.line))
}

@Composable
private fun SnapButton(ui: SongUi, modifier: Modifier) {
    val shape = RoundedCornerShape(2.dp)
    val on = ui.snap != SnapGrid.Off
    Box(
        modifier
            .height(22.dp)
            .clip(shape)
            .background(if (on) Colors.accentFill else Colors.raised)
            .border(1.dp, if (on) Colors.accent else Colors.line, shape)
            .clickable {
                ui.snap = when (ui.snap) {
                    SnapGrid.Bar -> SnapGrid.Beat
                    SnapGrid.Beat -> SnapGrid.Off
                    SnapGrid.Off -> SnapGrid.Bar
                }
            }
            .padding(horizontal = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            ui.snap.name,
            style = MonoStyle.copy(color = if (on) Colors.accent else Colors.dim, fontSize = 10.sp),
            maxLines = 1,
        )
    }
}

internal fun requestDeleteTrack(controller: SongController, ui: SongUi, track: Track) {
    if (track.id == MASTER_TRACK_ID) return
    val itemCount = track.clips.size + track.midiClips.size + track.samples.size
    if (itemCount > 0) {
        ui.confirmDeleteTrackId = track.id
    } else {
        if (controller.removeTrack(track.id) && ui.midiEditorTrackId == track.id) {
            ui.closeMidiEditor()
        }
    }
}

// -------------------------------------------------------------- track header --

@OptIn(ExperimentalFoundationApi::class)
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
    var menuOpen by remember { mutableStateOf(false) }
    var pocketOpen by remember(track.id) { mutableStateOf(false) }
    val beat = track.kind == TRACK_BEAT
    val inst = track.kind == org.paw.app.model.TRACK_INSTRUMENT
    val open: (Boolean) -> Unit = { focusInput ->
        selectTrack(controller, ui, track.id)
        if (inst && !focusInput) {
            ui.openMidiEditor(track.id)
        } else {
            ui.open(SongPanel.Inspector(track.id, focusInput = focusInput))
        }
    }
    val tune = track.effects.firstOrNull { it.pluginId == TUNE }
    val fx = track.effects.filterNot { it.pluginId == TUNE }
    val trackIdx = controller.song.tracks.indexOfFirst { it.id == track.id } + 1

    Row(
        modifier
            .background(if (selected) Colors.raised else Colors.panel)
            // DeX right-click opens track context menu with Delete Track
            .pointerInput(track.id) {
                awaitPointerEventScope {
                    while (true) {
                        val ev = awaitPointerEvent()
                        if (ev.type == androidx.compose.ui.input.pointer.PointerEventType.Press && ev.buttons.isSecondaryPressed) {
                            menuOpen = true
                            ev.changes.forEach { it.consume() }
                        }
                    }
                }
            }
            .combinedClickable(
                onClick = {
                    controller.tapTrack(ui, track.id)
                    if (inst) ui.openMidiEditor(track.id)
                },
                onLongClick = { menuOpen = true },
            )
            .drawBehind {
                drawLine(Colors.line, Offset(0f, size.height - 1f), Offset(size.width, size.height - 1f), 1f)
            },
    ) {
        Box(Modifier.width(4.dp).fillMaxHeight().background(controller.colors.read(track.id)))
        Column(
            Modifier
                .weight(1f)
                .fillMaxHeight()
                .padding(horizontal = 5.dp, vertical = 3.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            // Top row: track index + name + automation + accessible overflow menu (⋮)
            Row(Modifier.fillMaxWidth().height(18.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                Text("%02d".format(trackIdx.coerceAtLeast(1)), style = MonoDimStyle.copy(fontSize = 9.sp, color = Colors.muted), maxLines = 1)
                Text(
                    track.name,
                    Modifier.weight(1f).clickable { open(false) },
                    style = NameStyle.copy(fontSize = 11.sp, color = if (selected) Colors.accent else Colors.text),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                AutomationSwitch(controller, ui, track)
                if (inst && wide) {
                    val openNow = ui.midiEditorTrackId == track.id
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(2.dp))
                            .background(if (openNow) Colors.accentFill else Colors.well)
                            .border(1.dp, if (openNow) Colors.accent else Colors.line, RoundedCornerShape(2.dp))
                            .clickable { ui.openMidiEditor(track.id) }
                            .padding(horizontal = 4.dp, vertical = 1.dp),
                    ) {
                        Text(if (track.instrument?.frozen == true) "FRZ" else "MIDI", style = MonoStyle.copy(fontSize = 8.sp, color = Colors.accent))
                    }
                } else if (!beat && wide) {
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(2.dp))
                            .background(Colors.well)
                            .border(1.dp, Colors.line, RoundedCornerShape(2.dp))
                            .clickable { open(true) }
                            .padding(horizontal = 4.dp, vertical = 1.dp),
                    ) {
                        Text(inputBadge(track), style = MonoDimStyle.copy(fontSize = 8.sp))
                    }
                }
                // Accessible Track Overflow Menu (⋮) exposing Delete Track on every non-master track!
                Box {
                    Box(
                        Modifier
                            .size(18.dp, 18.dp)
                            .semantics { contentDescription = "Track options ${track.name}" }
                            .clip(RoundedCornerShape(2.dp))
                            .clickable { menuOpen = true },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("⋮", style = NameStyle.copy(fontSize = 12.sp, color = Colors.dim))
                    }
                    if (menuOpen || pocketOpen) {
                        val sources = controller.song.tracks.filter {
                            it.id != track.id && it.kind == org.paw.app.model.TRACK_AUDIO
                        }
                        DropdownMenu(menuOpen || pocketOpen, {
                            menuOpen = false
                            pocketOpen = false
                        }, containerColor = Colors.panel) {
                            if (pocketOpen) {
                                PocketOptions(controller, track, sources) { pocketOpen = false }
                                return@DropdownMenu
                            }
                            val source = sources.find { it.id == track.pocketSource }
                            DropdownMenuItem(
                                text = { Text(source?.let { "Vocal Pocket · " + it.name } ?: "Vocal Pocket",
                                    style = BodyStyle.copy(color = if (source == null) Colors.text else Colors.accent)) },
                                onClick = {
                                    if (source == null && sources.size == 1) {
                                        controller.updateTrack(track.id) { it.copy(pocketSource = sources.first().id) }
                                    }
                                    menuOpen = false
                                    pocketOpen = true
                                },
                            )
                            if (inst) {
                                DropdownMenuItem(
                                    text = { Text("Open MIDI Editor", style = BodyStyle) },
                                    onClick = {
                                        menuOpen = false
                                        selectTrack(controller, ui, track.id)
                                        ui.openMidiEditor(track.id)
                                    },
                                )
                            }
                            DropdownMenuItem(
                                text = { Text("Track Inspector / FX", style = BodyStyle) },
                                onClick = {
                                    menuOpen = false
                                    selectTrack(controller, ui, track.id)
                                    ui.open(SongPanel.Inspector(track.id))
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Delete Track", style = BodyStyle.copy(color = Colors.red)) },
                                onClick = {
                                    menuOpen = false
                                    requestDeleteTrack(controller, ui, track)
                                },
                            )
                        }
                    }
                }
            }

            // Second row: always-visible compact R/I/M/S micro-switches + Tune / Editor / Takes
            Row(
                Modifier.fillMaxWidth().height(20.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (!beat) {
                        Toggle("R", track.armed, Colors.red, { controller.setArmed(track.id, !track.armed) }, Modifier.size(19.dp, 18.dp), size = 18.dp, fontSize = 9.sp)
                        if (!inst) {
                            Toggle("I", track.monitor, Colors.accent, { controller.setMonitor(track.id, !track.monitor) }, Modifier.size(19.dp, 18.dp), size = 18.dp, fontSize = 9.sp)
                        }
                    }
                    Toggle("M", track.mute, Colors.warn, { controller.updateTrack(track.id) { it.copy(mute = !it.mute) } }, Modifier.size(19.dp, 18.dp), size = 18.dp, fontSize = 9.sp)
                    Toggle("S", track.solo, Colors.green, { controller.updateTrack(track.id) { it.copy(solo = !it.solo) } }, Modifier.size(19.dp, 18.dp), size = 18.dp, fontSize = 9.sp)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (inst) {
                        val isOpen = ui.midiEditorTrackId == track.id
                        Text(
                            if (isOpen) "Editing" else "Edit",
                            style = MonoStyle.copy(fontSize = 9.sp, color = if (isOpen) Colors.accent else Colors.text),
                            modifier = Modifier.clickable {
                                selectTrack(controller, ui, track.id)
                                ui.openMidiEditor(track.id)
                            },
                        )
                    } else if (!beat && wide) {
                        val tuneOn = tune != null && !tune.bypass && tune.mix > 0f
                        Text(
                            "Tune",
                            style = MonoDimStyle.copy(fontSize = 9.sp, color = if (tuneOn) Colors.accent else Colors.muted),
                            modifier = Modifier.clickable {
                                selectTrack(controller, ui, track.id)
                                ui.open(SongPanel.Inspector(track.id, InspectorTab.Fx))
                                ui.plugin = OpenFx(track.id, 0, TUNE)
                            },
                        )
                    }
                    if (!beat && track.takeLanes.isNotEmpty()) {
                        val openTakes = track.id in ui.openTakeLanes
                        Text(
                            "Takes ${track.takeLanes.size}",
                            style = MonoStyle.copy(
                                fontSize = 9.sp,
                                color = if (openTakes || controller.auditionTake[track.id] != null) Colors.green else Colors.accent,
                            ),
                            modifier = Modifier.clickable {
                                if (openTakes) ui.openTakeLanes -= track.id else ui.openTakeLanes += track.id
                            },
                        )
                    }
                    val fxOn = fx.any { !it.bypass && it.mix > 0f }
                    Text(
                        if (fx.isEmpty()) "FX" else "FX ${fx.size}",
                        style = MonoStyle.copy(fontSize = 9.sp, color = if (fxOn) Colors.accent else Colors.muted),
                        modifier = Modifier.clickable {
                            selectTrack(controller, ui, track.id)
                            ui.open(SongPanel.Inspector(track.id, InspectorTab.Fx))
                        },
                    )
                }
            }

            // Expanded row: inline gain slider + dB readout
            if (expanded) {
                Row(Modifier.fillMaxWidth().height(22.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    GainSlider(controller, track.id, track.gain, Modifier.weight(1f))
                    Text(formatDb(track.gain), style = MonoDimStyle.copy(fontSize = 9.sp), maxLines = 1)
                }
            }
        }
        LiveMeter(controller, track.id, Modifier.fillMaxHeight(), vertical = true, thickness = 5.dp)
    }
}

@Composable
private fun LaneLink(name:String, active:Boolean?, action:()->Unit) {
    Box(Modifier.width(if(name=="FX") 28.dp else 40.dp).height(26.dp).clickable(onClick=action),contentAlignment=Alignment.Center) {
        Column(horizontalAlignment=Alignment.CenterHorizontally) {
            Text(name,style=ButtonStyle.copy(fontSize=11.sp,color=if(active==true) Colors.accent else Colors.dim))
            Box(Modifier.padding(top=1.dp).width(18.dp).height(3.dp).clip(RoundedCornerShape(2.dp))
                .background(when(active){true->Colors.accent;false->Colors.warn;null->Colors.lineHi}))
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

@Composable
private fun PocketOptions(controller: SongController, track: Track, sources: List<Track>, close: () -> Unit) {
    val depth = track.pocketDepth
    val active = sources.any { it.id == track.pocketSource }
    fun set(source: Int = track.pocketSource, amount: Int = depth) {
        controller.updateTrack(track.id) { it.copy(pocketSource = source, pocketDepth = amount) }
    }
    @Composable
    fun choice(label: String, selected: Boolean, action: () -> Unit) {
        DropdownMenuItem(
            text = {
                Text(if (selected) "✓ $label" else label,
                    style = BodyStyle.copy(color = if (selected) Colors.accent else Colors.text))
            },
            onClick = action,
        )
    }
    Text("Vocal Pocket · ${track.name}", style = BodyStyle, modifier = Modifier.padding(16.dp))
    if (active) {
        choice("Off", false) { set(source = 0); close() }
        choice("Mids only", depth > 0) { set(amount = kotlin.math.abs(depth)) }
        choice("Whole beat", depth < 0) { set(amount = -kotlin.math.abs(depth)) }
        for ((db, name) in listOf(2 to "Light", 3 to "Normal", 6 to "Strong")) {
            choice("$name · up to $db dB", kotlin.math.abs(depth) == db) {
                set(amount = if (depth < 0) -db else db)
            }
        }
    }
    Text(if (sources.isEmpty()) "Add a vocal track first" else "Choose the vocal that triggers the dip",
        style = MonoDimStyle, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
    for (src in sources) {
        val number = controller.song.tracks.indexOfFirst { it.id == src.id } + 1
        choice("$number · ${src.name}", src.id == track.pocketSource) { set(source = src.id) }
    }
    choice("Done", false, close)
}
