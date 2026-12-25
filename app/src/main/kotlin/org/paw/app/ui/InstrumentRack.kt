package org.paw.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import org.paw.app.SongController
import org.paw.app.midi.HardwarePage
import org.paw.app.model.*
import kotlin.math.roundToInt

/**
 * Shoegaze Instrument Rack panel: 7+ offline patches, live 8-knob hardware page
 * readout with soft-takeover pickup indicators, reverb-before-drive routing,
 * guitar voicing/strum/bend controls, chromatic & pad sample bindings, and
 * reversible Freeze / Bounce / Stem actions.
 */
@Composable
internal fun InstrumentRackPanel(
    controller: SongController,
    ui: SongUi,
    trackId: Int,
    modifier: Modifier = Modifier,
) {
    val track = controller.song.track(trackId) ?: return
    val cfg = track.instrument ?: InstrumentConfig()
    val scope = rememberCoroutineScope()
    val scroll = rememberScrollState()
    val shape = RoundedCornerShape(3.dp)

    Column(
        modifier
            .background(Colors.surface),
    ) {
        // Pinned header OUTSIDE scroll: Close × is always reachable regardless of scroll/font scale!
        Row(
            Modifier
                .fillMaxWidth()
                .background(Colors.panel)
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    "${track.name} · Instrument",
                    style = NameStyle.copy(fontWeight = FontWeight.Bold),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val patch = SHOEGAZE_PATCHES.find { it.id == cfg.patchId } ?: SHOEGAZE_PATCHES.first()
                Text(
                    patch.summary,
                    style = DimStyle.copy(fontSize = 10.sp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                KeyCap("Editor", false) {
                    controller.selectedTrack = trackId
                    ui.openMidiEditor(trackId)
                }
                KeyCap("MIDI", false) { ui.togglePanel(SongPanel.Midi) }
                Box(
                    Modifier
                        .size(width = 36.dp, height = 30.dp)
                        .clip(shape)
                        .background(Colors.raised)
                        .border(1.dp, Colors.lineHi, shape)
                        .clickable { ui.panel = null },
                    contentAlignment = Alignment.Center,
                ) {
                    Text("×", style = NameStyle.copy(fontSize = 16.sp, color = Colors.text))
                }
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(Colors.line))

        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(scroll)
                .padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {

        // 7 Starting Patches (+ Room Kit) strip
        Text("SHOEGAZE PATCHES (OFFLINE)", style = MonoDimStyle.copy(fontSize = 9.5.sp))
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            for (patch in SHOEGAZE_PATCHES) {
                val active = cfg.patchId == patch.id
                Box(
                    Modifier
                        .clip(shape)
                        .background(if (active) Colors.accentFill else Colors.well)
                        .border(1.dp, if (active) Colors.accent else Colors.line, shape)
                        .clickable { controller.setInstrumentPatch(trackId, patch.id) }
                        .padding(horizontal = 8.dp, vertical = 5.dp),
                ) {
                    Column {
                        Text(
                            patch.name,
                            style = LabelStyle.copy(
                                color = if (active) Colors.accent else Colors.text,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                                fontSize = 11.sp,
                            ),
                        )
                        Text(patch.category, style = MonoDimStyle.copy(fontSize = 8.5.sp))
                    }
                }
            }
        }

        // Hardware Knob Page (K1-K8 live names/values + soft-takeover pickup badges)
        Column(
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(Colors.well)
                .border(1.dp, Colors.line, shape)
                .padding(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("MPK KNOBS · ${controller.activeHardwarePage.label.uppercase()} PAGE", style = MonoStyle.copy(fontSize = 10.sp, color = Colors.accent))
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    KeyCap("Shoegaze", controller.activeHardwarePage == HardwarePage.SHOEGAZE) {
                        controller.setHardwarePage(HardwarePage.SHOEGAZE)
                    }
                    KeyCap("Mix", controller.activeHardwarePage == HardwarePage.MIX) {
                        controller.setHardwarePage(HardwarePage.MIX)
                    }
                }
            }
            val pairs = controller.hardwareKnobLabelsAndValues()
            val pickups = controller.knobPickups
            for (rowIdx in 0..1) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (col in 0..3) {
                        val idx = rowIdx * 4 + col
                        val (lbl, valueStr) = pairs.getOrElse(idx) { "K${idx + 1}" to "—" }
                        val caught = pickups.getOrNull(idx)?.caught ?: true
                        Column(
                            Modifier
                                .weight(1f)
                                .clip(shape)
                                .background(Colors.surface)
                                .border(1.dp, if (!caught) Colors.warn else Colors.line, shape)
                                .padding(horizontal = 5.dp, vertical = 4.dp),
                        ) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("K${idx + 1}", style = MonoDimStyle.copy(fontSize = 8.5.sp))
                                if (!caught) Text("PICK", style = MonoStyle.copy(fontSize = 8.sp, color = Colors.warn))
                            }
                            Text(lbl, style = LabelStyle.copy(fontSize = 9.5.sp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(valueStr, style = MonoStyle.copy(fontSize = 10.sp, color = Colors.accent), maxLines = 1)
                        }
                    }
                }
            }
        }

        // Core Shoegaze Controls (K1-K8 + Vocal Space)
        Text("TONE, GUITAR & SHOEGAZE CHAIN", style = MonoDimStyle.copy(fontSize = 9.5.sp))
        val sliderParams = intArrayOf(
            INST_PICK_BRIGHTNESS, INST_STRUM_SPREAD_MS, INST_DRIVE, INST_CAB_TONE,
            INST_CHORUS_DEPTH, INST_DELAY_FEEDBACK, INST_REVERB_DECAY, INST_WASH_BLEND,
            INST_VOCAL_SPACE, INST_MUTE_ATTACK, INST_BEND_RANGE_CENTS,
        )
        for (pIdx in sliderParams) {
            val def = INST_PARAM_DEFS[pIdx]
            val cur = cfg.paramValue(pIdx)
            InstParamSlider(
                def = def,
                value = cur,
                onPreview = { controller.previewInstrumentParam(trackId, pIdx, it) },
                onCommit = { controller.setInstrumentParam(trackId, pIdx, it, recordUndo = true) },
            )
        }

        // Routing, Voicing & Mode Switches
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            val revPre = cfg.paramValue(INST_REVERB_PRE_DRIVE) >= 0.5f
            KeyCap(if (revPre) "Route: Rev → Drive" else "Route: Drive → Rev", revPre) {
                controller.setInstrumentParam(trackId, INST_REVERB_PRE_DRIVE, if (revPre) 0f else 1f)
            }
            val voicing = cfg.paramValue(INST_GUITAR_VOICING).roundToInt()
            val voiceLabel = when (voicing) {
                1 -> "Voicing: 6-String"
                2 -> "Voicing: 1-Key Chord"
                else -> "Voicing: Exact Keys"
            }
            KeyCap(voiceLabel, voicing > 0) {
                controller.setInstrumentParam(trackId, INST_GUITAR_VOICING, ((voicing + 1) % 3).toFloat())
            }
            val dir = cfg.paramValue(INST_STRUM_DIR).roundToInt()
            KeyCap(when (dir) { 1 -> "Strum: Up"; 2 -> "Strum: Alt"; else -> "Strum: Down" }, true) {
                controller.setInstrumentParam(trackId, INST_STRUM_DIR, ((dir + 1) % 3).toFloat())
            }
            val revBuf = cfg.paramValue(INST_REVERSE_MODE) >= 0.5f
            KeyCap(if (revBuf) "Reverse: Buffered 180ms" else "Reverse: Zero-Lat Swell", revBuf) {
                controller.setInstrumentParam(trackId, INST_REVERSE_MODE, if (revBuf) 0f else 1f)
            }
            val hq = cfg.paramValue(INST_QUALITY_MODE) >= 0.5f
            KeyCap(if (hq) "DSP: Quality (24v)" else "DSP: Low-Lat (16v)", hq) {
                controller.setInstrumentParam(trackId, INST_QUALITY_MODE, if (hq) 0f else 1f)
            }
        }

        // Chromatic Sample & Pad Bindings summary
        Column(
            Modifier.fillMaxWidth().clip(shape).background(Colors.well).border(1.dp, Colors.line, shape).padding(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text("USER SAMPLES & PAD SLOTS (PROTECTED FROM CLEANUP)", style = MonoDimStyle.copy(fontSize = 9.sp))
            val chr = cfg.chromaticSample
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Vocal Haze Source: ${chr?.label?.ifBlank { chr.take } ?: "Built-in haze pad (select a vocal clip → Vocal Haze)"}",
                    style = LabelStyle.copy(fontSize = 10.sp),
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (chr != null) {
                    KeyCap(if (cfg.paramValue(INST_SAMPLE_REVERSE) >= 0.5f) "Rev ON" else "Rev", cfg.paramValue(INST_SAMPLE_REVERSE) >= 0.5f) {
                        val cur = cfg.paramValue(INST_SAMPLE_REVERSE) >= 0.5f
                        controller.setInstrumentParam(trackId, INST_SAMPLE_REVERSE, if (cur) 0f else 1f)
                    }
                }
            }
            if (cfg.padSamples.isNotEmpty()) {
                for ((slot, binding) in cfg.padSamples.toSortedMap()) {
                    val bank = if (slot < 8) "A${slot + 1}" else "B${slot - 7}"
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "Pad $bank: ${binding.label.ifBlank { binding.take }} ${if (binding.reverse) "[REV]" else ""}",
                            style = MonoStyle.copy(fontSize = 9.5.sp),
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        KeyCap("Clear", false) {
                            controller.setInstrumentConfig(trackId, cfg.copy(padSamples = cfg.padSamples - slot))
                        }
                    }
                }
            } else {
                Text("Select any audio clip on the timeline and tap '→ Rev Pad B7' to trigger reversed vocal slices.", style = DimStyle.copy(fontSize = 9.5.sp))
            }
        }

        // Freeze, Bounce, Stem & Touch Controller actions
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            KeyCap(if (cfg.frozen) "Unfreeze MIDI" else "Freeze Track", cfg.frozen, enabled = !controller.exporting) {
                scope.launch { controller.toggleFreezeInstrumentTrack(trackId) }
            }
            KeyCap("Bounce to WAV", false, enabled = !controller.exporting && track.midiClips.isNotEmpty()) {
                scope.launch { controller.bounceInstrumentToAudioTrack(trackId) }
            }
            KeyCap("Export Stem", false, enabled = !controller.exporting) {
                scope.launch { controller.exportTrackStem(trackId) }
            }
            KeyCap(if (ui.showTouchController) "Hide Keys/Pads" else "Show Keys/Pads", ui.showTouchController) {
                ui.showTouchController = !ui.showTouchController
            }
        }

        // RT Diagnostics strip
        val st = controller.status
        Text(
            "Voices: ${st.activeVoices} · CB: ${st.callbackUs} µs · Xruns: ${st.xruns} · MIDI drops: ${st.midiDropped}",
            style = MonoDimStyle.copy(fontSize = 9.sp),
        )
        }
    }
}

@Composable
private fun InstParamSlider(
    def: InstParamDef,
    value: Float,
    onPreview: (Float) -> Unit,
    onCommit: (Float) -> Unit,
) {
    var local by remember(value) { mutableFloatStateOf(value) }
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(def.name, style = LabelStyle.copy(fontSize = 10.sp))
            Text(def.formatValue(local), style = MonoStyle.copy(fontSize = 10.sp, color = Colors.accent))
        }
        Slider(
            value = local.coerceIn(def.min, def.max),
            onValueChange = {
                local = it
                onPreview(it)
            },
            onValueChangeFinished = { onCommit(local) },
            valueRange = def.min..def.max,
            modifier = Modifier.fillMaxWidth().height(24.dp),
            colors = SliderDefaults.colors(
                thumbColor = Colors.accent,
                activeTrackColor = Colors.accent,
                inactiveTrackColor = Colors.line,
            ),
        )
    }
}
