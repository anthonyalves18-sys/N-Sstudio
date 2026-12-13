package org.paw.app.ui
import org.paw.app.R
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.layout.Box

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.paw.app.SongController
import org.paw.app.TRANSPORT_RECORDING
import org.paw.app.TRANSPORT_STOPPED
import org.paw.app.model.MASTER_TRACK_ID
import org.paw.app.model.barBeatAt

// The transport under the thumb: clock, tempo, click, loop, and the three big buttons.

// ---------------------------------------------------------------- transport --

@Composable
internal fun TransportBar(
    controller: SongController,
    ui: SongUi,
    tl: TimelineState,
    compact: Boolean,
    short: Boolean,
) {
    val status = controller.status
    val song = controller.song
    val rolling = status.transport != TRANSPORT_STOPPED

    // Every start of the transport follows the playhead again, whatever a
    // pan during the last take turned off.
    LaunchedEffect(controller, tl) {
        snapshotFlow { controller.status.transport != TRANSPORT_STOPPED }
            .collect { if (it) tl.follow = true }
    }

    Row(Modifier.fillMaxWidth().height(42.dp).horizontalScroll(rememberScrollState()),
        horizontalArrangement=Arrangement.spacedBy(3.dp,Alignment.CenterHorizontally),
        verticalAlignment=Alignment.CenterVertically) {
        Tool(R.drawable.lc_skip_back,"Return to start") {
            tl.follow=true
            controller.seek(0)
            if(!rolling) tl.originFrame=0
        }
        Tool(if(rolling) R.drawable.lc_square else R.drawable.lc_play,if(rolling) "Stop" else "Play",true) {controller.playPause()}
        Tool(R.drawable.lc_circle,if(status.recording) "Recording" else "Record",status.recording,Ceramic.red) {controller.toggleRecord()}
        Tool(R.drawable.lc_repeat,"Loop",song.loopEnabled) {toggleLoop(controller)}
        Tool(R.drawable.lc_metronome,"Metronome",controller.clickEnabled) {controller.setClick(!controller.clickEnabled)}
        TransportClock(controller,ui)
        TempoButton(song.tempoBpm,song.beatsPerBar,song.beatUnit) {ui.open(SongPanel.Tempo)}
        Tool(R.drawable.lc_undo_2,"Undo",enabled=controller.canUndo) {controller.undo()}
        Tool(R.drawable.lc_redo_2,"Redo",enabled=controller.canRedo) {controller.redo()}
        Tool(R.drawable.lc_folder_open,"Takes and import") {ui.open(SongPanel.Takes)}
        Tool(R.drawable.lc_zoom_out,"Zoom out") {tl.zoom(1/1.6f,tl.laneWidthPx/2f)}
        Tool(R.drawable.lc_zoom_in,"Zoom in") {tl.zoom(1.6f,tl.laneWidthPx/2f)}
    }
    LiveMeter(controller,MASTER_TRACK_ID,Modifier.fillMaxWidth(),thickness=3.dp)
}

@Composable
private fun TempoButton(bpm: Float, beatsPerBar: Int, beatUnit: Int, onClick: () -> Unit) {
    val shape = RoundedCornerShape(Dimens.corner)
    Column(
        Modifier
            .heightIn(min = 32.dp)
            .clip(shape)
            .background(Ceramic.midnight)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 0.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            "%.0f".format(bpm),
            style = MonoStyle.copy(color=Ceramic.porcelain,fontSize = 15.sp, fontWeight = FontWeight.Bold),
            maxLines = 1,
        )
        Text("BPM · $beatsPerBar/$beatUnit", style = LabelStyle.copy(color=Ceramic.silver,fontSize = 9.sp, letterSpacing = 0.5.sp), maxLines = 1)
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

// The only thing on the bar that moves with the transport, so it reads the
// playhead on its own: a tick repaints the clock, not the whole bar. Bars and
// beats by default; a tap switches it, and the ruler with it, to time.
@Composable
private fun TransportClock(controller: SongController, ui: SongUi) {
    val song = controller.song
    val status = controller.status
    val color = if (status.recording) Ceramic.red else Ceramic.porcelain
    Row(
        Modifier
            .heightIn(min = 32.dp)
            .widthIn(min = 96.dp)
            .background(Color.Black.copy(alpha=.22f),RoundedCornerShape(10.dp))
            .clip(RoundedCornerShape(Dimens.corner))
            .clickable { ui.clockAsTime = !ui.clockAsTime }
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // During count-in the clock shows the beats left, where the musician
        // is already looking.
        if (status.countdown > 0 && status.transport == TRANSPORT_RECORDING) {
            val fpb = controller.framesPerBeat
            val beatsLeft = ((status.countdown + fpb - 1) / fpb).toInt()
            Text("· $beatsLeft ·", style = ClockStyle.copy(color = Colors.red))
        } else if (ui.clockAsTime) {
            Text(formatTime(controller.playheadFrame, song.sampleRate), style = ClockStyle.copy(color = color))
        } else {
            val bb = song.barBeatAt(controller.playheadFrame)
            Text("${bb.bar}.${bb.beat}", style = ClockStyle.copy(color = color))
            Text(
                ".%02d".format(bb.sub),
                style = ClockStyle.copy(color = color.copy(alpha = 0.6f), fontSize = 17.sp),
                modifier = Modifier.padding(bottom = 3.dp),
            )
        }
    }
}

