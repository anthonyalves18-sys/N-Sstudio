package org.paw.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.log10
import org.paw.app.R
import org.paw.app.SongController
import org.paw.app.TRANSPORT_RECORDING
import org.paw.app.TRANSPORT_STOPPED
import org.paw.app.model.MASTER_TRACK_ID
import org.paw.app.model.barBeatAt
import org.paw.app.notes
import org.paw.app.scales

// Unified Graphite Console transport bar across every workspace.

@Composable
internal fun TransportBar(
    controller: SongController,
    ui: SongUi,
    tl: TimelineState,
) {
    val status = controller.status
    val song = controller.song
    val rolling = status.transport != TRANSPORT_STOPPED

    LaunchedEffect(controller, tl) {
        snapshotFlow { controller.status.transport != TRANSPORT_STOPPED }
            .collect { if (it) tl.follow = true }
    }

    var editTimestamp by androidx.compose.runtime.remember(controller) { androidx.compose.runtime.mutableStateOf(false) }

    if (editTimestamp) {
        TimestampEntryDialog(
            song = song,
            currentFrame = controller.playheadFrame,
            clockAsTime = ui.clockAsTime,
            onToggleClockMode = { ui.clockAsTime = !ui.clockAsTime },
            onDismiss = { editTimestamp = false },
            onSeek = { target ->
                tl.follow = true
                controller.seek(target, updateReturnPoint = true)
                if (target == 0L) tl.originFrame = 0L
                else if (tl.isOffscreen(target)) tl.showFrame(target)
            },
        )
    }

    Column(Modifier.fillMaxWidth().background(Colors.surface)) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val wide = maxWidth >= 680.dp
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(36.dp)
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Tool(
                    R.drawable.lc_skip_back,
                    if (controller.returnPointFrame > 0L) "Smart Rewind (return point / start)" else "Return to start",
                    ink = if (controller.returnPointFrame > 0L) Colors.accent else Colors.text,
                    size = 26.dp,
                    enabled = !status.recording && !status.recPending,
                ) {
                    tl.follow = true
                    val target = controller.smartRewind()
                    if (target == 0L) tl.originFrame = 0L
                    else if (!rolling || tl.isOffscreen(target)) tl.showFrame(target)
                }
                Tool(
                    if (rolling) R.drawable.lc_square else R.drawable.lc_play,
                    if (rolling) "Stop" else "Play",
                    active = rolling,
                    ink = Colors.text,
                    size = 26.dp,
                ) { controller.playPause() }
                Tool(
                    R.drawable.lc_circle,
                    if (status.recording || controller.midiRecording) "Recording" else "Record",
                    active = status.recording || controller.midiRecording,
                    ink = Colors.red,
                    size = 26.dp,
                ) { controller.toggleRecord() }
                val hasMidiOrInst = song.tracks.any { it.kind == org.paw.app.model.TRACK_INSTRUMENT } || controller.midiPorts.isNotEmpty()
                if (hasMidiOrInst) {
                    KeyCap(if (controller.midiOverdub) "OVR" else "REP", controller.midiOverdub) {
                        controller.midiOverdub = !controller.midiOverdub
                    }
                    KeyCap("Panic", false) { controller.panicInstruments() }
                }
                if (controller.retrospectiveAvailable) {
                    KeyCap("Keep", true) { controller.keepLastPhrase() }
                }
                val monitorDimActive = controller.recBackingDimDb < -0.5f &&
                    song.tracks.any {
                        it.armed && it.inputMode != org.paw.app.model.INPUT_NONE &&
                            (status.recording || it.monitor)
                    }
                if (monitorDimActive) {
                    KeyCap("Dim ${controller.recBackingDimDb.toInt()}dB", true) {
                        ui.open(SongPanel.Io)
                    }
                }
                Tool(R.drawable.lc_repeat, "Loop", song.loopEnabled, ink = Colors.text, size = 26.dp) {
                    toggleLoop(controller)
                }
                Tool(R.drawable.lc_metronome, "Metronome", controller.clickEnabled, ink = Colors.text, size = 26.dp) {
                    controller.setClick(!controller.clickEnabled)
                }

                Spacer(Modifier.width(4.dp))
                // Recessed desktop LCD readout (position + time + BPM + meter + key)
                TransportLcd(
                    controller = controller,
                    ui = ui,
                    wide = wide,
                    onEditTimestamp = {
                        if (!status.recording && !status.recPending) editTimestamp = true
                    },
                )
                Spacer(Modifier.width(4.dp))

                Tool(R.drawable.lc_undo_2, "Undo", enabled = controller.canUndo, ink = Colors.text, size = 26.dp) {
                    controller.undo()
                }
                Tool(R.drawable.lc_redo_2, "Redo", enabled = controller.canRedo, ink = Colors.text, size = 26.dp) {
                    controller.redo()
                }
                Tool(R.drawable.lc_folder_open, "Takes and import", ink = Colors.text, size = 26.dp) {
                    ui.open(SongPanel.Takes)
                }
                Tool(R.drawable.lc_zoom_out, "Zoom out", ink = Colors.text, size = 26.dp) {
                    tl.zoom(1 / 1.6f, tl.laneWidthPx / 2f)
                }
                Tool(R.drawable.lc_zoom_in, "Zoom in", ink = Colors.text, size = 26.dp) {
                    tl.zoom(1.6f, tl.laneWidthPx / 2f)
                }
                if (wide) {
                    Spacer(Modifier.width(4.dp))
                    MasterMiniMeter(controller)
                }
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(Colors.line))
    }
}

@Composable
private fun TransportLcd(
    controller: SongController,
    ui: SongUi,
    wide: Boolean,
    onEditTimestamp: () -> Unit,
) {
    val song = controller.song
    val status = controller.status
    val shape = RoundedCornerShape(3.dp)
    val clockColor = if (status.recording) Colors.red else Colors.text
    val keyName = notes.getOrElse(song.projectKey.mod(12)) { "C" }.substringBefore('/')
    val scaleShort = when (song.projectScale) {
        1 -> "Maj"
        2 -> "Min"
        else -> "Chr"
    }

    Row(
        Modifier
            .height(28.dp)
            .clip(shape)
            .background(Colors.well)
            .border(1.dp, Colors.lineHi.copy(alpha = 0.65f), shape)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        // Primary clock: tap to enter an exact timestamp numerically
        Row(
            Modifier.clickable(onClickLabel = "Enter exact timestamp", onClick = onEditTimestamp),
            verticalAlignment = Alignment.Bottom,
        ) {
            if (status.countdown > 0 && status.transport == TRANSPORT_RECORDING) {
                val fpb = controller.framesPerBeat
                val beatsLeft = ((status.countdown + fpb - 1) / fpb).toInt()
                Text("· $beatsLeft ·", style = ClockStyle.copy(color = Colors.red, fontSize = 15.sp))
            } else if (ui.clockAsTime) {
                Text(formatTime(controller.playheadFrame, song.sampleRate), style = ClockStyle.copy(color = clockColor, fontSize = 15.sp))
            } else {
                val bb = song.barBeatAt(controller.playheadFrame)
                Text("%03d.%02d".format(bb.bar, bb.beat), style = ClockStyle.copy(color = clockColor, fontSize = 15.sp))
                Text(".%02d".format(bb.sub), style = MonoDimStyle.copy(color = Colors.muted, fontSize = 11.sp))
            }
        }

        if (wide) {
            Box(Modifier.width(1.dp).height(14.dp).background(Colors.line))
            val secondary = if (ui.clockAsTime) {
                val bb = song.barBeatAt(controller.playheadFrame)
                "Bar %d.%d".format(bb.bar, bb.beat)
            } else {
                formatTime(controller.playheadFrame, song.sampleRate)
            }
            Text(
                secondary,
                style = MonoDimStyle.copy(fontSize = 11.sp),
                maxLines = 1,
                modifier = Modifier.clickable(onClickLabel = "Switch clock format") { ui.clockAsTime = !ui.clockAsTime },
            )
        }

        Box(Modifier.width(1.dp).height(14.dp).background(Colors.line))

        // Tempo / Meter / Key readout (opens Tempo panel)
        Row(
            Modifier.clickable { ui.open(SongPanel.Tempo) },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Text(
                "%.1f".format(song.tempoBpm),
                style = MonoStyle.copy(color = Colors.accent, fontSize = 12.sp, fontWeight = FontWeight.Bold),
                maxLines = 1,
            )
            Text(
                "BPM · ${song.beatsPerBar}/${song.beatUnit}" + if (wide) " · $keyName $scaleShort" else "",
                style = MonoDimStyle.copy(fontSize = 10.5.sp),
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun MasterMiniMeter(controller: SongController) {
    val peak = controller.masterPeak
    val dbText = if (peak <= 1e-4f) "-∞ dB" else "%+.1f dB".format(20f * log10(peak))
    Column(
        Modifier
            .width(86.dp)
            .height(26.dp)
            .clip(RoundedCornerShape(2.dp))
            .background(Colors.well)
            .border(1.dp, Colors.line, RoundedCornerShape(2.dp))
            .padding(horizontal = 5.dp, vertical = 3.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        LiveMeter(controller, MASTER_TRACK_ID, Modifier.fillMaxWidth(), vertical = false, thickness = 5.dp)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("MST", style = MonoDimStyle.copy(fontSize = 8.sp, color = Colors.muted))
            Text(dbText, style = MonoStyle.copy(fontSize = 8.sp, color = if (peak >= 1f) Colors.red else Colors.text))
        }
    }
}

/**
 * Loop with no region marked yet makes one instead of doing nothing: around
 * the selected clip if there is one, else around the whole song.
 */
private fun toggleLoop(controller: SongController) {
    val song = controller.song
    if (song.loopEnd > song.loopStart) {
        controller.setLoopEnabled(!song.loopEnabled)
        return
    }
    val sel = controller.selectedClip?.let { (t, c) -> song.track(t)?.clips?.find { it.id == c } }
    when {
        sel != null -> controller.setLoopRegion(sel.start, sel.end)
        song.endFrame > 0 -> controller.setLoopRegion(0L, song.endFrame)
        else -> controller.message = "Nothing to loop yet"
    }
}
