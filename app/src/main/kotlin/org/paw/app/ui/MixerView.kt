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

private val STRIP_GAP = 5.dp
private val STRIP_MIN_W = 86.dp
private val STRIP_MAX_W = 114.dp
private val STRIP_SHORT_W = 132.dp
private val StripShape = RoundedCornerShape(Dimens.corner)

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
    var showInserts by remember { mutableStateOf(!short) }
    var showChannelPanel by remember { mutableStateOf(false) }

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

    Column(Modifier.fillMaxSize().background(Colors.bg)) {
        // Compact desktop console toolbar
        Row(
            Modifier
                .fillMaxWidth()
                .height(if (docked) 24.dp else 28.dp)
                .background(Colors.surface)
                .border(0.dp, Color.Transparent)
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                if (docked) "Docked Console Mixer · ${tracks.size} Ch + Master" else "Console Mixer",
                style = NameStyle.copy(fontSize = 11.sp),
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
            if (!short) {
                AppButton(
                    "Inserts",
                    onClick = { showInserts = !showInserts },
                    filled = showInserts,
                    accent = if (showInserts) Colors.accent else Colors.dim,
                    height = 20.dp,
                    fontSize = 10.sp,
                    padding = 7.dp,
                )
            }
            if (!docked && !short) {
                AppButton(
                    "Channel",
                    onClick = { showChannelPanel = !showChannelPanel },
                    filled = showChannelPanel,
                    accent = if (showChannelPanel) Colors.accent else Colors.dim,
                    height = 20.dp,
                    fontSize = 10.sp,
                    padding = 7.dp,
                )
                AppButton("+ Audio", onClick = addAudio, height = 20.dp, fontSize = 10.sp, padding = 7.dp)
                AppButton("+ Beat", onClick = addBeat, height = 20.dp, fontSize = 10.sp, padding = 7.dp)
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(Colors.line))

        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val sideInspector = !docked && !short && showChannelPanel && maxWidth >= 780.dp
            val inspectorW = if (sideInspector) 220.dp else 0.dp
            val availableForStrips = (maxWidth - inspectorW).coerceAtLeast(220.dp)
            val stripW = computeStripWidth(availableForStrips, short, tracks.size)
            val insertCount = if (docked) 3 else 5

            Row(Modifier.fillMaxSize()) {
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
                            showInserts = showInserts && !short,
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
                        width = (stripW + 4.dp).coerceAtMost(122.dp),
                        selected = controller.selectedTrack == MASTER_TRACK_ID,
                        master = true,
                        showInserts = showInserts && !short,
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

private fun computeStripWidth(width: Dp, short: Boolean, trackCount: Int): Dp {
    if (short) return STRIP_SHORT_W
    val slots = (trackCount + 1).coerceAtLeast(2)
    val even = (width - STRIP_GAP * (slots + 2)) / slots
    return even.coerceIn(STRIP_MIN_W, STRIP_MAX_W)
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
    val borderColor = when {
        selected -> Colors.accent
        master -> Colors.accent.copy(alpha = 0.65f)
        else -> Colors.line
    }
    val bgColor = when {
        selected -> Colors.raised
        master -> Colors.panel
        else -> Colors.panel
    }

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
            .background(bgColor)
            .border(1.dp, borderColor, StripShape)
            .clickable(onClick = onSelect)
            .padding(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        // 1. Track color bar + channel index & name
        Box(Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(1.dp)).background(accentColor))
        Row(
            Modifier
                .fillMaxWidth()
                .height(18.dp)
                .clickable(onClick = onOpen),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(channelNum, style = MonoDimStyle.copy(fontSize = 9.sp, color = Colors.muted), maxLines = 1)
            Text(
                track.name,
                style = NameStyle.copy(
                    fontSize = 11.sp,
                    color = if (selected || master) Colors.accent else Colors.text,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }

        // 2. Inline FX Insert Rack
        if (showInserts) {
            val nonTune = track.effects.mapIndexedNotNull { idx, fx ->
                if (fx.pluginId == TUNE) null else idx to fx
            }
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                for (row in 0 until insertSlots) {
                    val entry = nonTune.getOrNull(row)
                    if (entry != null) {
                        val (slotIdx, fx) = entry
                        val pName = controller.plugin(fx.pluginId)?.let { shortFxLabel(it.name) } ?: "FX"
                        val active = !fx.bypass && fx.mix > 0f
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .height(17.dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(if (active) Colors.raised else Colors.surface)
                                .border(1.dp, Colors.line, RoundedCornerShape(2.dp))
                                .clickable { onOpenPlugin(slotIdx, fx.pluginId) }
                                .padding(horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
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
                                style = MonoStyle.copy(
                                    fontSize = 9.sp,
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
                                .height(16.dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(Colors.well)
                                .clickable(onClick = onFx)
                                .padding(horizontal = 4.dp),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            Text("—", style = MonoDimStyle.copy(fontSize = 9.sp, color = Colors.muted))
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
                    .height(20.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(if (count > 0) Colors.accentFill else Colors.well)
                    .border(1.dp, if (count > 0) Colors.accent else Colors.line, RoundedCornerShape(2.dp))
                    .clickable(onClick = onFx),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    if (count > 0) "FX $count" else "+ FX",
                    style = MonoStyle.copy(fontSize = 10.sp, color = if (count > 0) Colors.accent else Colors.dim),
                )
            }
        }

        // 3. Pan Slider + Directly Editable Pan Readout
        if (!master) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(20.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(Colors.well)
                    .border(1.dp, Colors.line, RoundedCornerShape(2.dp))
                    .padding(horizontal = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                PanSlider(controller, track.id, track.pan, Modifier.weight(1f), onLive = { livePan = it })
                Text(
                    formatPan(pan),
                    style = MonoStyle.copy(fontSize = 9.sp, textAlign = TextAlign.End),
                    maxLines = 1,
                    modifier = Modifier
                        .width(24.dp)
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
                    .height(20.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(Colors.well)
                    .border(1.dp, Colors.line, RoundedCornerShape(2.dp))
                    .padding(horizontal = 5.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text("MAIN BUS", style = MonoDimStyle.copy(fontSize = 9.sp, color = Colors.accent))
            }
        }

        // 4. Calibrated Fader + Exact dB Scale + Single-Channel Peak Meter + Clip Latch
        Row(
            Modifier.weight(1f).fillMaxWidth(),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FaderDbScale(Modifier.width(22.dp).fillMaxHeight())
            GainSlider(
                controller = controller,
                trackId = track.id,
                gain = track.gain,
                vertical = true,
                modifier = Modifier.fillMaxHeight(),
                onLive = { liveGain = it },
            )
            Spacer(Modifier.width(3.dp))
            ChannelPeakMeterColumn(controller, track.id, Modifier.fillMaxHeight())
        }

        // 5. Directly Editable Gain dB Readout + Live Single-Channel Peak dB Readout
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            Box(
                Modifier
                    .weight(1f)
                    .height(20.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(Colors.well)
                    .border(1.dp, Colors.line, RoundedCornerShape(2.dp))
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
                    style = MonoStyle.copy(fontSize = 10.sp),
                    maxLines = 1,
                )
            }
            LivePeakReadout(controller, track.id, Modifier.width(30.dp).height(20.dp))
        }

        // 6. M / S and R / I Switches
        if (master) {
            Toggle(
                "M", track.mute, Colors.warn,
                modifier = Modifier.fillMaxWidth().height(20.dp),
                size = 20.dp,
                fontSize = 10.sp,
                onClick = { controller.updateTrack(track.id) { it.copy(mute = !it.mute) } },
            )
        } else {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                Toggle(
                    "M", track.mute, Colors.warn,
                    modifier = Modifier.weight(1f).height(20.dp),
                    size = 20.dp,
                    fontSize = 10.sp,
                    onClick = { controller.updateTrack(track.id) { it.copy(mute = !it.mute) } },
                )
                Toggle(
                    "S", track.solo, Colors.green,
                    modifier = Modifier.weight(1f).height(20.dp),
                    size = 20.dp,
                    fontSize = 10.sp,
                    onClick = { controller.updateTrack(track.id) { it.copy(solo = !it.solo) } },
                )
            }
            if (!docked && !short && track.kind != TRACK_BEAT) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    Toggle(
                        "R", track.armed, Colors.red,
                        modifier = Modifier.weight(1f).height(18.dp),
                        size = 18.dp,
                        fontSize = 10.sp,
                        onClick = { controller.setArmed(track.id, !track.armed) },
                    )
                    Toggle(
                        "I", track.monitor, Colors.accent,
                        modifier = Modifier.weight(1f).height(18.dp),
                        size = 18.dp,
                        fontSize = 10.sp,
                        onClick = { controller.setMonitor(track.id, !track.monitor) },
                    )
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
            val pos = ((db + 60f) / 72f).coerceIn(0f, 1f)
            val y = pad + travel * (1f - pos) - 6.dp
            Text(
                label,
                style = MonoDimStyle.copy(
                    fontSize = 8.sp,
                    color = if (db == 0f) Colors.accent else Colors.muted,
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
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Gain", style = DimStyle)
            Text(formatDb(track.gain), style = MonoStyle)
        }
        if (!isMaster) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Pan", style = DimStyle)
                Text(formatPan(track.pan), style = MonoStyle)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Input", style = DimStyle)
                Text(inputBadge(track), style = MonoStyle)
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(Colors.line))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("INSERTS", style = LabelStyle, modifier = Modifier.weight(1f))
            AppButton("+ FX", onClick = { onOpenFx(track.id) }, height = 20.dp, fontSize = 10.sp, padding = 6.dp)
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
                            .height(24.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(if (!fx.bypass) Colors.raised else Colors.surface)
                            .border(1.dp, Colors.line, RoundedCornerShape(2.dp))
                            .clickable { onOpenPlugin(track.id, slot, fx.pluginId) }
                            .padding(horizontal = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(Modifier.size(6.dp).clip(CircleShape).background(if (!fx.bypass) Colors.green else Colors.muted))
                        Text("%02d".format(idx + 1), style = MonoDimStyle.copy(fontSize = 9.sp))
                        Text(name, style = BodyStyle, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        Text("${(fx.mix * 100f).roundToInt()}%", style = MonoDimStyle.copy(fontSize = 9.sp, color = Colors.accent))
                    }
                }
            }
        }
    }
}

private fun shortFxLabel(rawName: String): String = when (val n = effectName(rawName)) {
    "7-band Parametric EQ" -> "EQ7"
    "3-Band EQ" -> "EQ3"
    "Dynamic EQ" -> "DynEQ"
    "Resonance Suppressor" -> "Soothe"
    "Harmonic Exciter" -> "Air"
    "Vocal Doubler" -> "Doubler"
    "Formant Shifter" -> "Formant"
    "Multiband Dynamics" -> "MBComp"
    "Compressor" -> "Comp"
    "Saturation" -> "Sat"
    "Noise Gate" -> "Gate"
    else -> n.take(9)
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
