package org.paw.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.paw.app.SongController
import org.paw.app.model.*
import kotlin.math.roundToInt

/**
 * Controller-free on-screen Touch Keyboard & 8-Pad Bank A/B Grid with Pitch Bend
 * (tremolo arm) and Mod Wheel (clean -> swelling wash) controls.
 */
@Composable
internal fun TouchControllerBar(
    controller: SongController,
    ui: SongUi,
    modifier: Modifier = Modifier,
) {
    val inst = controller.activeInstrumentTrack()
    val trackId = inst?.id ?: return
    val cfg = inst.instrument ?: InstrumentConfig()
    var showPads by remember { mutableStateOf(false) }
    var padBankB by remember { mutableStateOf(false) }
    var baseOctave by remember { mutableIntStateOf(3) } // C3 = MIDI 48
    var bend by remember { mutableFloatStateOf(0f) }
    var mod by remember { mutableFloatStateOf(0f) }
    var sustain by remember { mutableStateOf(false) }

    Column(
        modifier
            .fillMaxWidth()
            .background(Colors.surface)
            .border(1.dp, Colors.line)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        // Control strip
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                inst.name,
                style = MonoStyle.copy(fontSize = 10.sp, color = Colors.accent, fontWeight = FontWeight.Bold),
            )
            KeyCap("Keys", !showPads) { showPads = false }
            KeyCap("Pads", showPads) { showPads = true }
            if (!showPads) {
                KeyCap("Oct−") { baseOctave = (baseOctave - 1).coerceIn(1, 6) }
                Text("C$baseOctave", style = MonoStyle.copy(fontSize = 10.sp))
                KeyCap("Oct+") { baseOctave = (baseOctave + 1).coerceIn(1, 6) }
                KeyCap("Sus", sustain) {
                    sustain = !sustain
                    controller.sendLiveMidi(trackId, MIDI_EV_CC, 0, 64, if (sustain) 127 else 0, if (sustain) 1f else 0f)
                }
            } else {
                KeyCap("Bank A", !padBankB) { padBankB = false }
                KeyCap("Bank B", padBankB) { padBankB = true }
            }
            Spacer(Modifier.weight(1f))
            KeyCap("Panic") { controller.panicInstruments() }
            KeyCap("×") { ui.showTouchController = false }
        }

        // Pitch Bend (tremolo dip, springs back to 0) + Mod Wheel (clean -> wash)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Glide", style = MonoDimStyle.copy(fontSize = 9.sp))
                Slider(
                    value = bend,
                    onValueChange = {
                        bend = it
                        controller.sendLiveMidi(trackId, MIDI_EV_PITCH_BEND, 0, 0, 0, it)
                    },
                    onValueChangeFinished = {
                        bend = 0f
                        controller.sendLiveMidi(trackId, MIDI_EV_PITCH_BEND, 0, 0, 0, 0f)
                    },
                    valueRange = -1f..1f,
                    modifier = Modifier.weight(1f).height(20.dp),
                    colors = SliderDefaults.colors(thumbColor = Colors.accent, activeTrackColor = Colors.accent, inactiveTrackColor = Colors.line),
                )
            }
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Wash", style = MonoDimStyle.copy(fontSize = 9.sp))
                Slider(
                    value = mod,
                    onValueChange = {
                        mod = it
                        val ccVal = (it * 127f).roundToInt().coerceIn(0, 127)
                        controller.sendLiveMidi(trackId, MIDI_EV_CC, 0, 1, ccVal, it)
                    },
                    valueRange = 0f..1f,
                    modifier = Modifier.weight(1f).height(20.dp),
                    colors = SliderDefaults.colors(thumbColor = Colors.accent, activeTrackColor = Colors.accent, inactiveTrackColor = Colors.line),
                )
            }
        }

        if (!showPads) {
            // 15-white-key + accidentals compact velocity-sensitive touch keyboard
            val whiteOffsets = intArrayOf(0, 2, 4, 5, 7, 9, 11, 12, 14, 16, 17, 19, 21, 23, 24)
            val baseNote = (baseOctave + 1) * 12
            val pressedNotes = remember { mutableStateMapOf<Int, Boolean>() }

            Box(Modifier.fillMaxWidth().height(76.dp)) {
                Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    for (off in whiteOffsets) {
                        val midi = (baseNote + off).coerceIn(0, 127)
                        val down = pressedNotes[midi] == true
                        Box(
                            Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(bottomStart = 3.dp, bottomEnd = 3.dp))
                                .background(if (down) Colors.accent else Color(0xFFD7DADE))
                                .border(1.dp, Colors.well, RoundedCornerShape(bottomStart = 3.dp, bottomEnd = 3.dp))
                                .pointerInput(trackId, midi) {
                                    awaitEachGesture {
                                        val downEv = awaitFirstDown(requireUnconsumed = false)
                                        val vel = ((downEv.position.y / size.height.coerceAtLeast(1)) * 0.65f + 0.35f).coerceIn(0.25f, 1f)
                                        pressedNotes[midi] = true
                                        controller.sendLiveMidi(trackId, MIDI_EV_NOTE_ON, 0, midi, (vel * 127).roundToInt(), vel)
                                        waitForUpOrCancellation()
                                        pressedNotes.remove(midi)
                                        controller.sendLiveMidi(trackId, MIDI_EV_NOTE_OFF, 0, midi, 0, 0f)
                                    }
                                },
                            contentAlignment = Alignment.BottomCenter,
                        ) {
                            if (off % 12 == 0) {
                                Text("C${baseOctave + off / 12}", style = MonoStyle.copy(fontSize = 8.sp, color = Color(0xFF1A1C1F)))
                            }
                        }
                    }
                }
            }
        } else {
            // 2x4 8-Pad Grid (Bank A: 36..43, Bank B: 44..51)
            val bankOffset = if (padBankB) 8 else 0
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                for (r in 0..1) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        for (c in 0..3) {
                            val slot = bankOffset + r * 4 + c
                            val note = 36 + slot
                            val custom = cfg.padSamples[slot]
                            val label = custom?.label?.ifBlank { "Slice" } ?: DEFAULT_PAD_LABELS.getOrElse(slot) { "Pad ${slot + 1}" }
                            var hit by remember { mutableStateOf(false) }
                            val padShape = RoundedCornerShape(3.dp)
                            Box(
                                Modifier
                                    .weight(1f)
                                    .height(40.dp)
                                    .clip(padShape)
                                    .background(if (hit) Colors.accentFill else Colors.well)
                                    .border(1.dp, if (hit) Colors.accent else if (custom != null) Colors.accent.copy(alpha = 0.55f) else Colors.line, padShape)
                                    .pointerInput(trackId, note) {
                                        awaitEachGesture {
                                            awaitFirstDown(requireUnconsumed = false)
                                            hit = true
                                            controller.sendLiveMidi(trackId, MIDI_EV_NOTE_ON, 9, note, 112, 112f / 127f)
                                            waitForUpOrCancellation()
                                            hit = false
                                            controller.sendLiveMidi(trackId, MIDI_EV_NOTE_OFF, 9, note, 0, 0f)
                                        }
                                    }
                                    .padding(4.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text(label, style = LabelStyle.copy(fontSize = 9.5.sp), maxLines = 1)
                                    Text("N$note", style = MonoDimStyle.copy(fontSize = 8.sp))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
