package org.paw.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import org.paw.app.SongController
import org.paw.app.TUNE
import org.paw.app.model.MASTER_TRACK_ID
import org.paw.app.model.TRACK_BEAT
import org.paw.app.model.Track

// Desktop Console Mixer: dense vertical channel strips with inline FX insert
// slots, calibrated dB fader scales matching gainToPos/posToGain, honest
// single-channel peak meters + peak readout + clip latch, directly editable
// gain/pan values, M/S/R/I switches, and a pinned Master bus strip.

private val STRIP_GAP = 6.dp
private val STRIP_MIN_W = 96.dp
private val STRIP_MAX_W = 132.dp
private val STRIP_SHORT_W = 132.dp
private val StripShape = RoundedCornerShape(5.dp)

private enum class StripWidthMode(val label: String, val targetW: Dp) {
    Compact("Compact", 96.dp),
    Standard("Standard", 118.dp),
    Wide("Wide", 138.dp),
}

@Composable
fun MixerView(
    controller: SongController,
    ui: SongUi,
    short: Boolean,
) {
    ConsoleMixerContent(controller = controller, ui = ui, short = short, docked = false)
}

@Composable
internal fun ConsoleMixerContent(
    controller: SongController,
    ui: SongUi,
    short: Boolean,
    docked: Boolean = false,
) {
    val tracks = controller.song.tracks
    val strips = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var showInserts by remember { mutableStateOf(!docked && !short) }
    var channelPanelOverride by remember { mutableStateOf<Boolean?>(null) }
    var widthMode by remember { mutableStateOf(StripWidthMode.Standard) }

    val openTrack: (Int) -> Unit = {
        selectTrack(controller, ui, it)
        ui.open(SongPanel.Inspector(it))
    }
    val openFx: (Int) -> Unit = {
        selectTrack(controller, ui, it)
        ui.open(SongPanel.Inspector(it, InspectorTab.Fx))
    }
    val openPluginSlot: (Int, Int, String) -> Unit = { tid, slot, pid ->
        selectTrack(controller, ui, tid)
        ui.plugin = OpenFx(tid, slot, pid)
    }
    val addAudio = {
        controller.addTrack()
        scope.launch { strips.animateScrollToItem(controller.song.tracks.lastIndex) }
        Unit
    }
    val addBeat = {
        selectTrack(controller, ui, controller.addBeatTrack())
        scope.launch { strips.animateScrollToItem(controller.song.tracks.lastIndex) }
        Unit
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(Colors.bg)) {
        val defaultInspector = !docked && !short && maxWidth >= 900.dp
        val showChannelPanel = channelPanelOverride ?: defaultInspector
        val sideInspector = !docked && !short && showChannelPanel && maxWidth >= 780.dp
        val inspectorW = if (sideInspector) 236.dp else 0.dp
        val availableForStrips = (maxWidth - inspectorW).coerceAtLeast(220.dp)
        val stripW = computeStripWidth(availableForStrips, short, tracks.size, widthMode)
        // Keep the fader usable as the splitter moves. The FX shortcut remains
        // available when the rack cannot fit, and expanding restores the choice.
        val insertCount = when {
            short || maxHeight < 260.dp -> 0
            maxHeight < 290.dp -> 2
            docked || maxHeight < 360.dp -> 3
            else -> 5
        }

        Column(Modifier.fillMaxSize()) {
            // Industrial desktop console toolbar
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(if (docked) 26.dp else 30.dp)
                    .background(Colors.surface)
                    .padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    if (docked) "CONSOLE MIXER · ${tracks.size} CH + MASTER" else "CONSOLE MIXER",
                    style = LabelStyle.copy(fontSize = 10.sp, letterSpacing = 1.2.sp, color = Colors.text),
                    maxLines = 1,
                )
                if (!docked) {
                    Text(
                        "${tracks.size} tracks + Master",
                        style = MonoDimStyle,
                        maxLines = 1,
                    )
                }
                Spacer(Modifier.weight(1f))
                if (insertCount > 0) {
                    AppButton(
                        if (showInserts) "Hide inserts" else "Show inserts",
                        onClick = { showInserts = !showInserts },
                        filled = showInserts,
                        accent = if (showInserts) Colors.accent else Colors.dim,
                        height = 22.dp,
                        fontSize = 10.sp,
                        padding = 8.dp,
                    )
                }
                if (!docked && !short) {
                    AppButton(
                        "Channel",
                        onClick = { channelPanelOverride = !showChannelPanel },
                        filled = showChannelPanel,
                        accent = if (showChannelPanel) Colors.accent else Colors.dim,
                        height = 22.dp,
                        fontSize = 10.sp,
                        padding = 8.dp,
                    )
                    AppButton(
                        "Width: ${widthMode.label}",
                        onClick = {
                            val vals = StripWidthMode.entries
                            widthMode = vals[(widthMode.ordinal + 1) % vals.size]
                        },
                        height = 22.dp,
                        fontSize = 10.sp,
                        padding = 8.dp,
                    )
                    AppButton("+ Audio Track", onClick = addAudio, filled = true, accent = Colors.accent, height = 22.dp, fontSize = 10.sp, padding = 8.dp)
                    AppButton("+ Beat", onClick = addBeat, height = 22.dp, fontSize = 10.sp, padding = 6.dp)
                }
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(Colors.line))

            Row(Modifier.weight(1f).fillMaxWidth()) {
                LazyRow(
                    state = strips,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .pointerInput(strips) {
                            awaitPointerEventScope {
                                while (true) {
                                    val ev = awaitPointerEvent()
                                    if (ev.type == PointerEventType.Scroll) {
                                        val delta = ev.changes.firstOrNull()?.scrollDelta ?: Offset.Zero
                                        val dx = if (delta.x != 0f) delta.x else delta.y
                                        if (dx != 0f) {
                                            scope.launch { strips.scrollBy(dx * 48f) }
                                        }
                                    }
                                }
                            }
                        }
                        .scrollCues(strips, vertical = false),
                    contentPadding = PaddingValues(STRIP_GAP),
                    horizontalArrangement = Arrangement.spacedBy(STRIP_GAP),
                ) {
                    itemsIndexed(tracks, key = { _, t -> t.id }) { index, track ->
                        ConsoleStrip(
                            track = track,
                            channelNum = "%02d".format(index + 1),
                            controller = controller,
                            short = short,
                            docked = docked,
                            width = stripW,
                            selected = controller.selectedTrack == track.id,
                            master = false,
                            showInserts = showInserts && insertCount > 0,
                            insertSlots = insertCount,
                            onSelect = { selectTrack(controller, ui, track.id) },
                            onOpen = { openTrack(track.id) },
                            onFx = { openFx(track.id) },
                            onOpenPlugin = { slot, pid -> openPluginSlot(track.id, slot, pid) },
                        )
                    }
                }

                // Pinned Master Bus Strip
                Box(Modifier.width(1.dp).fillMaxHeight().background(Colors.lineHi))
                Box(
                    Modifier
                        .fillMaxHeight()
                        .background(Colors.surface)
                        .padding(STRIP_GAP),
                ) {
                    ConsoleStrip(
                        track = controller.song.master,
                        channelNum = "MST",
                        controller = controller,
                        short = short,
                        docked = docked,
                        width = (stripW + 6.dp).coerceAtMost(142.dp),
                        selected = controller.selectedTrack == MASTER_TRACK_ID,
                        master = true,
                        showInserts = showInserts && insertCount > 0,
                        insertSlots = insertCount,
                        onSelect = { selectTrack(controller, ui, MASTER_TRACK_ID) },
                        onOpen = { openTrack(MASTER_TRACK_ID) },
                        onFx = { openFx(MASTER_TRACK_ID) },
                        onOpenPlugin = { slot, pid -> openPluginSlot(MASTER_TRACK_ID, slot, pid) },
                    )
                }

                // Optional Selected-Channel Inspector utilizing unused horizontal space
                if (sideInspector) {
                    Box(Modifier.width(1.dp).fillMaxHeight().background(Colors.line))
                    SelectedChannelSummary(
                        controller = controller,
                        onOpenInspector = openTrack,
                        onOpenFx = openFx,
                        onOpenPlugin = openPluginSlot,
                        modifier = Modifier.width(inspectorW).fillMaxHeight(),
                    )
                }
            }
        }
    }
}

private fun computeStripWidth(width: Dp, short: Boolean, trackCount: Int, mode: StripWidthMode): Dp {
    if (short) return STRIP_SHORT_W
    val slots = (trackCount + 1).coerceAtLeast(2)
    val even = (width - STRIP_GAP * (slots + 2)) / slots
    return maxOf(mode.targetW, even.coerceIn(STRIP_MIN_W, STRIP_MAX_W)).coerceAtMost(146.dp)
}

@Composable
private fun ConsoleStrip(
    track: Track,
    channelNum: String,
    controller: SongController,
    short: Boolean,
    docked: Boolean,
    width: Dp,
    selected: Boolean,
    master: Boolean,
    showInserts: Boolean,
    insertSlots: Int,
    onSelect: () -> Unit,
    onOpen: () -> Unit,
    onFx: () -> Unit,
    onOpenPlugin: (Int, String) -> Unit,
) {
    var liveGain by remember { mutableStateOf<Float?>(null) }
    var livePan by remember { mutableStateOf<Float?>(null) }
    var editGain by remember(track.id) { mutableStateOf(false) }
    var editPan by remember(track.id) { mutableStateOf(false) }

    val gain = liveGain ?: track.gain
    val pan = livePan ?: track.pan
    val accentColor = if (master) Colors.accent else controller.colors.read(track.id)
    val dark = StudioTheme.dark
    val borderColor = when {
        selected -> Colors.accent.copy(alpha = 0.72f)
        master -> Colors.lineHi
        else -> Colors.line
    }
    val stripBrush = androidx.compose.ui.graphics.Brush.verticalGradient(
        when {
            !dark -> listOf(Colors.raised, Colors.panel)
            selected -> listOf(Color(0xFF292E37), Color(0xFF1E2229))
            master -> listOf(Color(0xFF21252D), Color(0xFF171A20))
            else -> listOf(Color(0xFF23272F), Color(0xFF191C22))
        },
    )

    if (editGain) {
        NumericEntryDialog(
            title = "${track.name} · Gain (dB)",
            initial = if (track.gain <= 0f) "-60.0" else "%.1f".format(20f * log10(track.gain)),
            hint = "-60.0 to +12.0 dB",
            onDismiss = { editGain = false },
            onReset = {
                controller.updateTrack(track.id) { it.copy(gain = 1f) }
                editGain = false
            },
            onApply = { raw ->
                raw.toFloatOrNull()?.let { db ->
                    val clamped = db.coerceIn(-60f, 12f)
                    val g = if (clamped <= -59.9f) 0f else 10f.pow(clamped / 20f)
                    controller.updateTrack(track.id) { it.copy(gain = g) }
                }
                editGain = false
            },
        )
    }

    if (editPan && !master) {
        NumericEntryDialog(
            title = "${track.name} · Pan (-100..+100)",
            initial = "${(track.pan * 100f).roundToInt()}",
            hint = "-100 (L) to +100 (R), 0 = Center",
            onDismiss = { editPan = false },
            onReset = {
                controller.updateTrack(track.id) { it.copy(pan = 0f) }
                editPan = false
            },
            onApply = { raw ->
                raw.toFloatOrNull()?.let { p ->
                    controller.updateTrack(track.id) { it.copy(pan = (p / 100f).coerceIn(-1f, 1f)) }
                }
                editPan = false
            },
        )
    }

    Column(
        Modifier
            .width(width)
            .fillMaxHeight()
            .clip(StripShape)
            .background(stripBrush)
            .border(1.dp, borderColor, StripShape)
            .clickable(onClick = onSelect)
            .padding(5.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        // 1. Subtle track accent rail + channel index & readable name
        Box(Modifier.fillMaxWidth().height(2.5.dp).clip(RoundedCornerShape(1.dp)).background(accentColor))
        Row(
            Modifier
                .fillMaxWidth()
                .height(20.dp)
                .clickable(onClick = onOpen),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(channelNum, style = MonoDimStyle.copy(fontSize = 9.5.sp, color = Colors.muted), maxLines = 1)
            Text(
                track.name,
                style = NameStyle.copy(
                    fontSize = 11.5.sp,
                    color = if (selected || master) Colors.text else Colors.text.copy(alpha = 0.92f),
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }

        // 2. Inline FX Insert Rack with readable sans names
        if (showInserts) {
            val nonTune = track.effects.mapIndexedNotNull { idx, fx ->
                if (fx.pluginId == TUNE) null else idx to fx
            }
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                for (row in 0 until insertSlots) {
                    val entry = nonTune.getOrNull(row)
                    if (entry != null) {
                        val (slotIdx, fx) = entry
                        val pName = controller.plugin(fx.pluginId)?.let { shortFxLabel(it.name) } ?: "FX"
                        val active = !fx.bypass && fx.mix > 0f
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .height(19.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(if (active) Colors.raised else Colors.surface)
                                .border(1.dp, if (active) Colors.lineHi.copy(alpha = 0.65f) else Colors.line, RoundedCornerShape(3.dp))
                                .clickable { onOpenPlugin(slotIdx, fx.pluginId) }
                                .padding(horizontal = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Box(
                                Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(if (active) Colors.green else Colors.muted)
                                    .clickable { controller.setEffectState(track.id, slotIdx, !fx.bypass, fx.mix) },
                            )
                            Text(
                                pName,
                                style = BodyStyle.copy(
                                    fontSize = 10.sp,
                                    fontWeight = if (active) FontWeight.Medium else FontWeight.Normal,
                                    color = if (active) Colors.text else Colors.muted,
                                ),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    } else {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(19.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(Colors.well)
                                .border(1.dp, Colors.line.copy(alpha = 0.45f), RoundedCornerShape(3.dp))
                                .clickable(onClick = onFx)
                                .padding(horizontal = 5.dp),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            Text("—", style = MonoDimStyle.copy(fontSize = 9.5.sp, color = Colors.muted))
                        }
                    }
                }
            }
        } else {
            // Compact FX pill in short landscape
            val count = track.effects.count { it.pluginId != TUNE }
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(21.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(if (count > 0) Colors.accentFill else Colors.well)
                    .border(1.dp, if (count > 0) Colors.accent else Colors.line, RoundedCornerShape(3.dp))
                    .clickable(onClick = onFx),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    if (count > 0) "FX $count" else "+ FX",
                    style = MonoStyle.copy(fontSize = 10.sp, color = if (count > 0) Colors.accent else Colors.dim),
                )
            }
        }

        // 3. Recessed Pan Control + Directly Editable Pan Readout
        if (!master) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(22.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(Colors.well)
                    .border(1.dp, Colors.line, RoundedCornerShape(3.dp))
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                PanSlider(controller, track.id, track.pan, Modifier.weight(1f), onLive = { livePan = it })
                Text(
                    formatPan(pan),
                    style = MonoStyle.copy(fontSize = 9.5.sp, textAlign = TextAlign.End),
                    maxLines = 1,
                    modifier = Modifier
                        .width(26.dp)
                        .pointerInput(track.id) {
                            detectTapGestures(
                                onTap = { editPan = true },
                                onDoubleTap = { controller.updateTrack(track.id) { it.copy(pan = 0f) } },
                            )
                        },
                )
            }
        } else if (!short) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(22.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(Colors.well)
                    .border(1.dp, Colors.line, RoundedCornerShape(3.dp))
                    .padding(horizontal = 5.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text("MAIN BUS", style = LabelStyle.copy(fontSize = 9.sp, letterSpacing = 1.sp, color = Colors.accent))
            }
        }

        // 4. Calibrated Fader + Exact dB Scale + Single-Channel Peak Meter + Clip Latch
        Row(
            Modifier.weight(1f).fillMaxWidth(),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FaderDbScale(Modifier.width(24.dp).fillMaxHeight())
            GainSlider(
                controller = controller,
                trackId = track.id,
                gain = track.gain,
                vertical = true,
                modifier = Modifier.fillMaxHeight(),
                onLive = { liveGain = it },
            )
            Spacer(Modifier.width(4.dp))
            ChannelPeakMeterColumn(controller, track.id, Modifier.fillMaxHeight())
        }

        // 5. Directly Editable Gain dB Readout + Live Single-Channel Peak dB Readout
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            Box(
                Modifier
                    .weight(1f)
                    .height(21.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(Colors.well)
                    .border(1.dp, Colors.line, RoundedCornerShape(3.dp))
                    .pointerInput(track.id) {
                        detectTapGestures(
                            onTap = { editGain = true },
                            onDoubleTap = { controller.updateTrack(track.id) { it.copy(gain = 1f) } },
                        )
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    if (gain <= 0f) "-∞" else "%+.1f".format(20f * log10(gain)),
                    style = MonoStyle.copy(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold),
                    maxLines = 1,
                )
            }
            LivePeakReadout(controller, track.id, Modifier.width(34.dp).height(21.dp))
        }

        // 6. M / S and R / I Switches — consistent vertical height across Audio, Beat, and Master strips
        if (master) {
            Toggle(
                "MUTE MASTER", track.mute, Colors.warn,
                modifier = Modifier.fillMaxWidth().height(21.dp),
                size = 21.dp,
                fontSize = 9.5.sp,
                onClick = { controller.updateTrack(track.id) { it.copy(mute = !it.mute) } },
            )
            if (!docked && !short) {
                Box(Modifier.fillMaxWidth().height(19.dp), contentAlignment = Alignment.Center) {
                    Text("STEREO OUT", style = MonoDimStyle.copy(fontSize = 8.5.sp, color = Colors.muted))
                }
            }
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Toggle(
                    "M", track.mute, Colors.warn,
                    modifier = Modifier.weight(1f).height(21.dp),
                    size = 21.dp,
                    fontSize = 10.sp,
                    onClick = { controller.updateTrack(track.id) { it.copy(mute = !it.mute) } },
                )
                Toggle(
                    "S", track.solo, Colors.green,
                    modifier = Modifier.weight(1f).height(21.dp),
                    size = 21.dp,
                    fontSize = 10.sp,
                    onClick = { controller.updateTrack(track.id) { it.copy(solo = !it.solo) } },
                )
            }
            if (!docked && !short) {
                if (track.kind != TRACK_BEAT) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Toggle(
                            "R", track.armed, Colors.red,
                            modifier = Modifier.weight(1f).height(19.dp),
                            size = 19.dp,
                            fontSize = 10.sp,
                            onClick = { controller.setArmed(track.id, !track.armed) },
                        )
                        Toggle(
                            "I", track.monitor, Colors.accent,
                            modifier = Modifier.weight(1f).height(19.dp),
                            size = 19.dp,
                            fontSize = 10.sp,
                            onClick = { controller.setMonitor(track.id, !track.monitor) },
                        )
                    }
                } else {
                    Box(Modifier.fillMaxWidth().height(19.dp), contentAlignment = Alignment.Center) {
                        Text("BEAT TRACK", style = MonoDimStyle.copy(fontSize = 8.5.sp, color = Colors.muted))
                    }
                }
            }
        }
    }
}

/** Exact dB ticks aligned to gainToPos / posToGain (-60..+12 dB, 0 dB at 0.833). */
@Composable
private fun FaderDbScale(modifier: Modifier = Modifier) {
    val marks = listOf(12f to "+12", 0f to "0", -6f to "-6", -12f to "-12", -24f to "-24", -48f to "-48")
    BoxWithConstraints(modifier) {
        val h = maxHeight
        val pad = 8.dp
        val travel = (h - pad * 2).coerceAtLeast(1.dp)
        for ((db, label) in marks) {
            if (db == -6f && travel < 156.dp) continue
            if ((db == 12f || db == -12f) && travel < 78.dp) continue
            if (db == -24f && travel < 40.dp) continue
            if (db != 0f && travel < 22.dp) continue
            val pos = ((db + 60f) / 72f).coerceIn(0f, 1f)
            val y = pad + travel * (1f - pos) - 6.dp
            Text(
                label,
                style = MonoDimStyle.copy(
                    fontSize = 9.5.sp,
                    color = if (db == 0f) Colors.accent else Colors.dim,
                    textAlign = TextAlign.End,
                ),
                maxLines = 1,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .offset(y = y.coerceIn(0.dp, (h - 11.dp).coerceAtLeast(0.dp)))
                    .padding(end = 2.dp),
            )
        }
    }
}

@Composable
private fun ChannelPeakMeterColumn(controller: SongController, trackId: Int, modifier: Modifier = Modifier) {
    val peak = if (trackId == MASTER_TRACK_ID) controller.masterPeak else controller.meters[trackId] ?: 0f
    var clipped by remember(trackId) { mutableStateOf(false) }
    if (peak >= 1f) clipped = true
    Column(modifier.width(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(5.dp)
                .clip(RoundedCornerShape(1.dp))
                .background(if (clipped) Colors.red else Colors.well)
                .border(1.dp, Colors.line, RoundedCornerShape(1.dp))
                .clickable { clipped = false },
        )
        LiveMeter(controller, trackId, Modifier.weight(1f).fillMaxWidth(), vertical = true, thickness = 10.dp)
    }
}

@Composable
private fun LivePeakReadout(controller: SongController, trackId: Int, modifier: Modifier = Modifier) {
    val peak = if (trackId == MASTER_TRACK_ID) controller.masterPeak else controller.meters[trackId] ?: 0f
    val label = if (peak <= 1e-4f) "-∞" else "%.0f".format(20f * log10(peak))
    Box(
        modifier
            .clip(RoundedCornerShape(2.dp))
            .background(Colors.well)
            .border(1.dp, Colors.line, RoundedCornerShape(2.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = MonoDimStyle.copy(
                fontSize = 9.sp,
                color = if (peak >= 1f) Colors.red else Colors.dim,
            ),
            maxLines = 1,
        )
    }
}

@Composable
private fun SelectedChannelSummary(
    controller: SongController,
    onOpenInspector: (Int) -> Unit,
    onOpenFx: (Int) -> Unit,
    onOpenPlugin: (Int, Int, String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tid = controller.selectedTrack ?: controller.song.tracks.firstOrNull()?.id ?: MASTER_TRACK_ID
    val track = controller.song.track(tid) ?: controller.song.master
    val isMaster = track.id == MASTER_TRACK_ID
    Column(
        modifier
            .background(Colors.panel)
            .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(if (isMaster) Colors.accent else controller.colors.read(track.id)),
            )
            Spacer(Modifier.width(6.dp))
            Text(track.name, style = NameStyle, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            AppButton("Edit", onClick = { onOpenInspector(track.id) }, height = 22.dp, fontSize = 10.sp, padding = 6.dp)
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(Colors.line))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ChannelStatTile("GAIN", formatDb(track.gain), Modifier.weight(1f))
            ChannelStatTile("PAN", if (isMaster) "MAIN" else formatPan(track.pan), Modifier.weight(1f))
        }
        if (!isMaster) {
            val peak = controller.meters[track.id] ?: 0f
            val peakTxt = if (peak <= 1e-4f) "-∞ dBFS" else "%.1f dBFS".format(20f * log10(peak))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ChannelStatTile("INPUT", inputBadge(track), Modifier.weight(1f))
                ChannelStatTile("PEAK", peakTxt, Modifier.weight(1f))
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(Colors.line))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("INSERT CHAIN", style = LabelStyle, modifier = Modifier.weight(1f))
            AppButton("+ Add", onClick = { onOpenFx(track.id) }, height = 21.dp, fontSize = 10.sp, padding = 7.dp)
        }
        val nonTune = track.effects.mapIndexedNotNull { i, fx -> if (fx.pluginId == TUNE) null else i to fx }
        if (nonTune.isEmpty()) {
            Text("No effects inserted.", style = DimStyle)
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                nonTune.forEachIndexed { idx, (slot, fx) ->
                    val name = controller.plugin(fx.pluginId)?.let { effectName(it.name) } ?: fx.pluginId
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .height(26.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(if (!fx.bypass) Colors.raised else Colors.surface)
                            .border(1.dp, Colors.line, RoundedCornerShape(3.dp))
                            .clickable { onOpenPlugin(track.id, slot, fx.pluginId) }
                            .padding(horizontal = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(Modifier.size(6.dp).clip(CircleShape).background(if (!fx.bypass) Colors.green else Colors.muted))
                        Text("%02d".format(idx + 1), style = MonoDimStyle.copy(fontSize = 9.5.sp))
                        Text(name, style = BodyStyle.copy(fontSize = 11.sp), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        Text("${(fx.mix * 100f).roundToInt()}%", style = MonoDimStyle.copy(fontSize = 9.5.sp, color = Colors.accent))
                    }
                }
            }
        }
    }
}

@Composable
private fun ChannelStatTile(label: String, value: String, modifier: Modifier = Modifier) {
    Column(
        modifier
            .clip(RoundedCornerShape(4.dp))
            .background(Colors.well)
            .border(1.dp, Colors.line, RoundedCornerShape(4.dp))
            .padding(horizontal = 7.dp, vertical = 5.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(label, style = LabelStyle.copy(fontSize = 8.5.sp, color = Colors.muted))
        Text(value, style = MonoStyle.copy(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

private fun shortFxLabel(rawName: String): String = when (val n = effectName(rawName)) {
    "7-band Parametric EQ" -> "Parametric EQ"
    "3-Band EQ" -> "3-Band EQ"
    "Dynamic EQ" -> "Dynamic EQ"
    "Resonance Suppressor" -> "Resonance"
    "Harmonic Exciter" -> "Harmonic Air"
    "Vocal Doubler" -> "Doubler"
    "Formant Shifter" -> "Formant"
    "Multiband Dynamics" -> "Multiband"
    "Compressor" -> "Compressor"
    "Saturation" -> "Saturation"
    "Noise Gate" -> "Noise Gate"
    else -> n.take(13)
}

@Composable
private fun NumericEntryDialog(
    title: String,
    initial: String,
    hint: String,
    onDismiss: () -> Unit,
    onReset: () -> Unit,
    onApply: (String) -> Unit,
) {
    var text by remember(title, initial) { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, style = NameStyle) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                singleLine = true,
                label = { Text(hint, style = DimStyle) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
            )
        },
        confirmButton = { TextButton(onClick = { onApply(text.trim()) }) { Text("Apply") } },
        dismissButton = {
            Row {
                TextButton(onClick = onReset) { Text("Reset") }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        },
    )
}
