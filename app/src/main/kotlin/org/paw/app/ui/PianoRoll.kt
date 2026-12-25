package org.paw.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.paw.app.SongController
import org.paw.app.midi.frameToTick
import org.paw.app.model.*
import kotlin.math.roundToInt
import kotlin.math.roundToLong

private val NOTE_NAMES = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")
private val MAJOR_INTERVALS = setOf(0, 2, 4, 5, 7, 9, 11)
private val MINOR_INTERVALS = setOf(0, 2, 3, 5, 7, 8, 10)

enum class ExpressionLane(val label: String) {
    VELOCITY("Velocity"),
    PITCH_BEND("Pitch Bend"),
    MOD_WHEEL("Mod CC1"),
    SUSTAIN("Sustain CC64"),
    PRESSURE("Aftertouch"),
}

/**
 * Responsive Touch + Mouse Piano Roll workspace:
 * - Fold folded: full-width piano roll with compact top controls.
 * - Fold unfolded & DeX: two-pane Piano Roll + Shoegaze Instrument Rack side by side.
 */
@Composable
internal fun PianoRollWorkspace(
    controller: SongController,
    ui: SongUi,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    val song = controller.song
    val instTracks = remember(song.tracks) { song.tracks.filter { it.kind == TRACK_INSTRUMENT } }
    val activeTrack = controller.activeInstrumentTrack()
        ?: instTracks.firstOrNull()

    if (activeTrack == null) {
        Box(modifier.fillMaxSize().background(Colors.bg), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("No instrument tracks yet", style = TitleStyle)
                Text("Add a Shoegaze Instrument Track to play with MPK mini IV or touch keys.", style = DimStyle)
                KeyCap("+ Add Shoegaze Guitar", true) {
                    val id = controller.addInstrumentTrack(PATCH_GLASS_STRUM)
                    controller.ensureMidiClip(id)
                }
            }
        }
        return
    }

    val clip = remember(activeTrack, controller.selectedMidiClip) {
        val selId = controller.selectedMidiClip?.takeIf { it.first == activeTrack.id }?.second
        activeTrack.midiClips.find { it.id == selId } ?: activeTrack.midiClips.firstOrNull()
    }

    var selectedNotes by remember(activeTrack.id, clip?.id) { mutableStateOf(emptySet<Int>()) }
    var snapTicks by remember { mutableIntStateOf(TICKS_PER_QUARTER / 4) } // 1/16 default
    var pxPerBeat by remember { mutableFloatStateOf(72f) }
    var rowHeightDp by remember { mutableFloatStateOf(16f) }
    var expressionLane by remember { mutableStateOf(ExpressionLane.VELOCITY) }
    var showScaleHighlight by remember { mutableStateOf(true) }

    val minPitch = 36 // C2
    val maxPitch = 84 // C6
    val pitchCount = maxPitch - minPitch + 1
    val totalTicks = (clip?.lengthTicks ?: (TICKS_PER_QUARTER * song.beatsPerBar * 4L)).coerceAtLeast(TICKS_PER_QUARTER * 4L)
    val totalBeats = (totalTicks.toFloat() / TICKS_PER_QUARTER).coerceAtLeast(4f)
    val hScroll = rememberScrollState()
    val vScroll = rememberScrollState(initial = 260)

    Row(modifier.fillMaxSize().background(Colors.bg)) {
        Column(Modifier.weight(1f).fillMaxHeight()) {
            // Top Piano Roll toolbar
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(Colors.surface)
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 8.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    activeTrack.name,
                    style = MonoStyle.copy(color = Colors.accent, fontWeight = FontWeight.Bold, fontSize = 11.sp),
                )
                if (clip == null) {
                    KeyCap("+ Create 4-Bar Clip", true) { controller.ensureMidiClip(activeTrack.id) }
                } else {
                    // Snap selector (Off, 1/4, 1/8, 1/8T, 1/16)
                    val snaps = listOf(0 to "Off", 960 to "1/4", 480 to "1/8", 320 to "1/8T", 240 to "1/16")
                    for ((t, lbl) in snaps) {
                        KeyCap(lbl, snapTicks == t) { snapTicks = t }
                    }
                    KeyCap("Scale", showScaleHighlight) { showScaleHighlight = !showScaleHighlight }
                    KeyCap("Quant", clip.quantize.strength > 0f) {
                        val nextQ = if (clip.quantize.strength > 0f) clip.quantize.copy(strength = 0f)
                        else clip.quantize.copy(gridTicks = if (snapTicks > 0) snapTicks else 240, strength = 0.8f, preserveStrums = true)
                        controller.setMidiClipQuantize(activeTrack.id, clip.id, nextQ)
                    }
                    if (selectedNotes.isNotEmpty()) {
                        KeyCap("−1", false) { controller.transposeMidiNotes(activeTrack.id, clip.id, selectedNotes, -1) }
                        KeyCap("+1", false) { controller.transposeMidiNotes(activeTrack.id, clip.id, selectedNotes, +1) }
                        KeyCap("+12", false) { controller.transposeMidiNotes(activeTrack.id, clip.id, selectedNotes, +12) }
                        KeyCap("Dup", false) { controller.duplicateMidiNotes(activeTrack.id, clip.id, selectedNotes, TICKS_PER_QUARTER.toLong()) }
                        KeyCap("Del", false) {
                            controller.deleteMidiNotes(activeTrack.id, clip.id, selectedNotes)
                            selectedNotes = emptySet()
                        }
                    }
                }
                if (controller.retrospectiveAvailable) {
                    KeyCap("Keep Phrase", true) { controller.keepLastPhrase(activeTrack.id) }
                }
                KeyCap("−Z") { pxPerBeat = (pxPerBeat / 1.35f).coerceIn(32f, 220f) }
                KeyCap("+Z") { pxPerBeat = (pxPerBeat * 1.35f).coerceIn(32f, 220f) }
                KeyCap(if (ui.showTouchController) "Hide Keys" else "Keys/Pads", ui.showTouchController) {
                    ui.showTouchController = !ui.showTouchController
                }
                if (compact) {
                    KeyCap("Rack") { ui.open(SongPanel.Instrument(activeTrack.id)) }
                }
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(Colors.line))

            // Main Piano Grid (Keyboard rail + scrollable note canvas)
            Row(Modifier.weight(1f).fillMaxWidth()) {
                // Left piano pitch rail (tap to audition note!)
                Column(Modifier.width(42.dp).fillMaxHeight().verticalScroll(vScroll).background(Colors.well)) {
                    for (pitch in maxPitch downTo minPitch) {
                        val pc = pitch % 12
                        val isBlack = pc in setOf(1, 3, 6, 8, 10)
                        val inScale = isPitchInProjectScale(pitch, song.projectKey, song.projectScale)
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(rowHeightDp.dp)
                                .background(if (isBlack) Color(0xFF17191C) else Color(0xFF282B30))
                                .border(0.5.dp, Colors.line)
                                .clickable {
                                    controller.sendLiveMidi(activeTrack.id, MIDI_EV_NOTE_ON, 0, pitch, 100, 100f / 127f)
                                    controller.sendLiveMidi(activeTrack.id, MIDI_EV_NOTE_OFF, 0, pitch, 0, 0f)
                                }
                                .padding(horizontal = 3.dp),
                            contentAlignment = Alignment.CenterEnd,
                        ) {
                            val showLabel = pc == 0 || (showScaleHighlight && inScale && pc == song.projectKey)
                            if (showLabel) {
                                Text(
                                    "${NOTE_NAMES[pc]}${(pitch / 12) - 1}",
                                    style = MonoStyle.copy(
                                        fontSize = 8.sp,
                                        color = if (pc == song.projectKey && showScaleHighlight) Colors.accent else Colors.muted,
                                    ),
                                )
                            }
                        }
                    }
                }

                // Interactive note grid canvas
                val gridWidthDp = (totalBeats * pxPerBeat).dp
                val gridHeightDp = (pitchCount * rowHeightDp).dp
                val effectiveNotes = remember(clip) { clip?.effectiveNotes().orEmpty() }
                val playheadTick = song.frameToTick(controller.playheadFrame)

                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .horizontalScroll(hScroll)
                        .verticalScroll(vScroll),
                ) {
                    Canvas(
                        Modifier
                            .width(gridWidthDp)
                            .height(gridHeightDp)
                            .pointerInput(activeTrack.id, clip, snapTicks, pxPerBeat, rowHeightDp) {
                                detectTapGestures { offset ->
                                    val c = clip ?: controller.ensureMidiClip(activeTrack.id) ?: return@detectTapGestures
                                    val rowPx = rowHeightDp.dp.toPx()
                                    val beatPx = pxPerBeat.dp.toPx()
                                    val rowIdx = (offset.y / rowPx).toInt().coerceIn(0, pitchCount - 1)
                                    val pitch = maxPitch - rowIdx
                                    val rawTick = ((offset.x / beatPx) * TICKS_PER_QUARTER).roundToLong().coerceAtLeast(0L)

                                    // Hit-test existing note first to select/toggle
                                    val hit = c.notes.firstOrNull { n ->
                                        n.pitch == pitch && rawTick in n.startTick..n.endTick
                                    }
                                    if (hit != null) {
                                        selectedNotes = if (hit.id in selectedNotes) selectedNotes - hit.id else setOf(hit.id)
                                    } else {
                                        val snapped = if (snapTicks > 0) ((rawTick / snapTicks) * snapTicks) else rawTick
                                        val len = (if (snapTicks > 0) snapTicks else TICKS_PER_QUARTER / 2).toLong()
                                        val nid = controller.addMidiNote(activeTrack.id, c.id, pitch, snapped, len, 102)
                                        if (nid > 0) selectedNotes = setOf(nid)
                                        controller.sendLiveMidi(activeTrack.id, MIDI_EV_NOTE_ON, 0, pitch, 102, 102f / 127f)
                                        controller.sendLiveMidi(activeTrack.id, MIDI_EV_NOTE_OFF, 0, pitch, 0, 0f)
                                    }
                                }
                            },
                    ) {
                        val rowPx = rowHeightDp.dp.toPx()
                        val beatPx = pxPerBeat.dp.toPx()

                        // Pitch lane shading (scale highlight!)
                        for (i in 0 until pitchCount) {
                            val pitch = maxPitch - i
                            val inScale = isPitchInProjectScale(pitch, song.projectKey, song.projectScale)
                            val rowColor = when {
                                showScaleHighlight && !inScale -> Color(0xFF111214)
                                (pitch % 12) in setOf(1, 3, 6, 8, 10) -> Color(0xFF15171A)
                                else -> Color(0xFF1A1D21)
                            }
                            drawRect(rowColor, Offset(0f, i * rowPx), Size(size.width, rowPx))
                            drawLine(Color(0xFF23262B), Offset(0f, i * rowPx), Offset(size.width, i * rowPx), strokeWidth = 1f)
                        }

                        // Bar & Beat vertical lines
                        val beatsInt = totalBeats.roundToInt()
                        for (b in 0..beatsInt) {
                            val x = b * beatPx
                            val isBar = b % song.beatsPerBar == 0
                            drawLine(
                                if (isBar) Color(0xFF3E444D) else Color(0xFF262A30),
                                Offset(x, 0f),
                                Offset(x, size.height),
                                strokeWidth = if (isBar) 1.5f else 1f,
                            )
                        }

                        // Draw MIDI notes
                        for (n in effectiveNotes) {
                            if (n.pitch !in minPitch..maxPitch) continue
                            val row = maxPitch - n.pitch
                            val x = (n.startTick.toFloat() / TICKS_PER_QUARTER) * beatPx
                            val w = ((n.lengthTicks.toFloat() / TICKS_PER_QUARTER) * beatPx).coerceAtLeast(6f)
                            val y = row * rowPx + 1f
                            val h = (rowPx - 2f).coerceAtLeast(4f)
                            val sel = n.id in selectedNotes
                            val fill = if (sel) Color(0xFFB4D2E4) else Color(0xFF6B8DA3).copy(alpha = 0.55f + 0.45f * (n.velocity / 127f))
                            drawRect(fill, Offset(x, y), Size(w, h))
                            drawRect(if (sel) Color.White else Color(0xFF9AC0D6), Offset(x, y), Size(w, h), style = androidx.compose.ui.graphics.drawscope.Stroke(1f))
                        }

                        // Playhead line
                        val relTick = playheadTick - (clip?.startTick ?: 0L)
                        if (relTick >= 0) {
                            val px = (relTick.toFloat() / TICKS_PER_QUARTER) * beatPx
                            drawLine(Color(0xFFE05252), Offset(px, 0f), Offset(px, size.height), strokeWidth = 2f)
                        }
                    }
                }
            }

            // Bottom Expression Lane (Velocity / Pitch Bend / Mod CC1 / Sustain / Aftertouch)
            Box(Modifier.fillMaxWidth().height(1.dp).background(Colors.line))
            Column(Modifier.fillMaxWidth().height(76.dp).background(Colors.well).padding(4.dp)) {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (lane in ExpressionLane.entries) {
                        KeyCap(lane.label, expressionLane == lane) { expressionLane = lane }
                    }
                }
                Canvas(Modifier.fillMaxSize().padding(top = 4.dp)) {
                    val c = clip ?: return@Canvas
                    val scaleX = size.width / totalTicks.toFloat().coerceAtLeast(1f)
                    when (expressionLane) {
                        ExpressionLane.VELOCITY -> {
                            for (n in c.effectiveNotes()) {
                                val x = n.startTick * scaleX
                                val h = (n.velocity / 127f) * size.height
                                drawLine(Colors.accent, Offset(x, size.height), Offset(x, size.height - h), strokeWidth = 4f)
                            }
                        }
                        ExpressionLane.PITCH_BEND -> {
                            drawLine(Colors.line, Offset(0f, size.height / 2f), Offset(size.width, size.height / 2f), 1f)
                            for (b in c.bends) {
                                val x = b.tick * scaleX
                                val y = size.height * (0.5f - b.value * 0.48f)
                                drawCircle(Colors.accent, 3f, Offset(x, y))
                            }
                        }
                        ExpressionLane.MOD_WHEEL -> {
                            for (cc in c.cc.filter { it.cc == 1 }) {
                                val x = cc.tick * scaleX
                                val h = (cc.value / 127f) * size.height
                                drawLine(Colors.accent, Offset(x, size.height), Offset(x, size.height - h), strokeWidth = 3f)
                            }
                        }
                        ExpressionLane.SUSTAIN -> {
                            for (cc in c.cc.filter { it.cc == 64 }) {
                                val x = cc.tick * scaleX
                                val h = if (cc.value >= 64) size.height * 0.85f else 4f
                                drawLine(Color(0xFF799E88), Offset(x, size.height), Offset(x, size.height - h), strokeWidth = 4f)
                            }
                        }
                        ExpressionLane.PRESSURE -> {
                            for (p in c.pressures) {
                                val x = p.tick * scaleX
                                val h = p.value * size.height
                                drawLine(Colors.warn, Offset(x, size.height), Offset(x, size.height - h), strokeWidth = 3f)
                            }
                        }
                    }
                }
            }
        }

        // Fold Unfolded / DeX side-by-side Shoegaze Instrument Rack pane!
        if (!compact) {
            Box(Modifier.width(1.dp).fillMaxHeight().background(Colors.line))
            InstrumentRackPanel(
                controller = controller,
                ui = ui,
                trackId = activeTrack.id,
                modifier = Modifier.width(300.dp).fillMaxHeight(),
            )
        }
    }
}

private fun isPitchInProjectScale(pitch: Int, projectKey: Int, projectScale: Int): Boolean {
    val rel = ((pitch - projectKey) % 12 + 12) % 12
    return when (projectScale) {
        1 -> rel in MAJOR_INTERVALS
        2 -> rel in MINOR_INTERVALS
        else -> true
    }
}
