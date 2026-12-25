package org.paw.app.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import org.paw.app.SongController
import org.paw.app.model.*
import kotlin.math.roundToInt

internal val grids = linkedMapOf(960 to "1/4",640 to "1/4T",480 to "1/8",320 to "1/8T",240 to "1/16",160 to "1/16T",120 to "1/32",80 to "1/32T")

@Composable
internal fun SoundControl(name: String, v: Float, range: ClosedFloatingPointRange<Float>, change: (Float)->Unit) {
    Row(Modifier.fillMaxWidth().height(40.dp),verticalAlignment=Alignment.CenterVertically) {
        Text(name, Modifier.width(136.dp),style=MonoStyle.copy(color=Colors.text,fontSize=11.sp))
        Slider(v.coerceIn(range),change,Modifier.weight(1f),valueRange=range)
    }
}

@Composable
internal fun TimingPanel(c: SongController, track: Track, ids: Set<Int>, close: () -> Unit) {
    val cfg = track.instrument ?: return
    var q by remember { mutableStateOf(cfg.recordQ) }
    val clips = track.midiClips
    var target by remember { mutableStateOf(c.selectedMidiClip?.takeIf { it.first==track.id }?.second) }
    val clip = if (ids.isEmpty()) clips.find { it.id == target } else clips.firstOrNull { it.notes.any { n -> n.id in ids } }
    Dialog(onDismissRequest=close) {
        Column(Modifier.background(Colors.panel).padding(14.dp).verticalScroll(rememberScrollState()), verticalArrangement=Arrangement.spacedBy(6.dp)) {
            Text("Timing · "+track.name,style=NameStyle.copy(color=Colors.text))
            ToolStrip { grids.forEach { (ticks,label) -> KeyCap(label,q.gridTicks==ticks) { q=q.copy(gridTicks=ticks) } } }
            SoundControl("Strength ${(q.strength*100).roundToInt()}%",q.strength,0f..1f) { q=q.copy(strength=it) }
            SoundControl("Swing ${(q.swing*100).roundToInt()}%",q.swing,0f..0.5f) { q=q.copy(swing=it) }
            SoundControl("Strum ${q.groupTicks} ticks",q.groupTicks.toFloat(),0f..120f) { q=q.copy(groupTicks=it.roundToInt(),preserveStrums=it>=1) }
            KeyCap("Correct lengths",q.lengths) { q=q.copy(lengths=!q.lengths) }
            AppButton("Set Record Q · ${grids[q.gridTicks]}", {
                c.updateTrack(track.id,false) { it.copy(instrument=cfg.copy(recordQ=q,recordQEnabled=q.strength>0)) }
                close()
            },Modifier.fillMaxWidth(),accent=Colors.accent,filled=true)
            Text(if (ids.isEmpty()) "Choose clip" else "${ids.size} selected notes",style=DimStyle)
            if (ids.isEmpty()) ToolStrip {
                for (item in clips) KeyCap("${item.name} #${item.id}",item==clip) { target=item.id }
            }
            ToolStrip {
                KeyCap("Original",enabled=clip!=null) { clip?.let { c.quantizeSelection(track.id,it.id,ids,MidiQuantize()) }; close() }
                KeyCap("Quantize selection",enabled=clip!=null) { clip?.let { c.quantizeSelection(track.id,it.id,ids,q) }; close() }
                KeyCap("Close") { close() }
            }
        }
    }
}
