package org.paw.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import org.paw.app.SongController
import org.paw.app.TRANSPORT_STOPPED
import org.paw.app.midi.frameToTick
import org.paw.app.model.*

/**
 * In-context Live MIDI Editor directly above the compact playable miniature MPK mini IV.
 *
 * Replaces full-screen tab-hopping:
 *  - Arrangement stays visible above (unless explicitly maximized).
 *  - Default visible controls: patch selector, Record / 1st Note, Snap, Roll Mode (Notes/Drums/Both),
 *    optional Inspector toggle (closed by default), Float/Maximize, MPK Collapse, and pinned Close.
 *  - Draws live growing notes during recording straight from [SongController.midiRecorder],
 *    direct note editing (draw, move, resize, multi-select, duplicate, erase, velocity),
 *    and mirrors live MIDI on the anchored [MiniMpkView].
 */
@Composable
internal fun LiveMidiEditorPanel(
    controller: SongController,
    ui: SongUi,
    trackId: Int,
    compact: Boolean,
    floating: Boolean = false,
    onDragFloat: ((dxDp: Float, dyDp: Float) -> Unit)? = null,
    onResizeFloat: ((dwDp: Float, dhDp: Float) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val song = controller.song
    val track = song.track(trackId)?.takeIf { it.kind == TRACK_INSTRUMENT } ?: run {
        LaunchedEffect(trackId) { ui.closeMidiEditor() }
        return
    }
    val cfg = track.instrument ?: InstrumentConfig()
    val patchDef = SHOEGAZE_PATCHES.find { it.id == cfg.patchId } ?: SHOEGAZE_PATCHES.first()
    val isLegacy014Guitar = cfg.patchId in PATCH_GLASS_STRUM..PATCH_WALL_OF_GUITARS &&
        cfg.paramValue(INST_GUITAR_ENGINE) >= 0.5f

    var snapTicks by remember { mutableIntStateOf(240) } // 0=Off, 240=1/16, 480=1/8, 960=1/4
    var showVelocityLane by remember { mutableStateOf(false) } // Collapsed by default!
    var patchMenuOpen by remember { mutableStateOf(false) }

    // Auto-reveal drum lanes when pads are struck without stealing focus or shifting melodic notes!
    LaunchedEffect(controller.lastPadActivityMs) {
        if (controller.lastPadActivityMs > 0L && ui.midiRollMode == MidiRollMode.Notes) {
            ui.midiRollMode = MidiRollMode.Both
        }
    }

    // Center initial view on playing range (or active clip's pitch center)
    val initialCenterPitch = remember(trackId) {
        val allNotes = track.midiClips.flatMap { it.notes }.filter { it.channel != 9 }
        if (allNotes.isNotEmpty()) ((allNotes.minOf { it.pitch } + allNotes.maxOf { it.pitch }) / 2).coerceIn(36, 78)
        else 56 // Guitar middle range (G#3 / E2..E4)
    }
    var topPitch by remember(trackId) { mutableIntStateOf((initialCenterPitch + 10).coerceIn(48, 92)) }
    var visibleSemitones by remember { mutableIntStateOf(if (compact) 16 else 20) }
    var originTick by remember(trackId) {
        val firstClipStart = controller.selectedMidiClip
            ?.takeIf { it.first == trackId }
            ?.let { (_, cid) -> track.midiClips.find { it.id == cid }?.startTick }
            ?: track.midiClips.firstOrNull()?.startTick
            ?: 0L
        mutableLongStateOf(firstClipStart)
    }
    var pxPerTick by remember { mutableFloatStateOf(if (compact) 0.09f else 0.13f) }
    var followPlayhead by remember { mutableStateOf(true) }
    var selectedNoteIds by remember(trackId) { mutableStateOf<Set<Int>>(emptySet()) }

    var timing by remember(trackId) { mutableStateOf(false) }
    if (timing) TimingPanel(controller, track, selectedNoteIds) { timing = false }
    val density = LocalDensity.current
    val shape = RoundedCornerShape(3.dp)

    // Read live pass tick so Canvas updates every frame while recording or playing!
    val liveTickRev = controller.liveMidiPassTick
    val playheadTick = song.frameToTick(controller.playheadFrame)
    val rolling = controller.status.transport != TRANSPORT_STOPPED
    val livePass = remember(liveTickRev, controller.midiRecording, playheadTick, track.id) {
        if (controller.midiRecording) controller.midiRecorder.liveSnapshot(track.id, playheadTick, song.beatsPerBar)
        else null
    }

    // Follow playback automatically unless user manually panned
    LaunchedEffect(playheadTick, rolling, followPlayhead) {
        if (followPlayhead && rolling) {
            val viewTicks = (600f / pxPerTick).toLong().coerceAtLeast(TICKS_PER_QUARTER * 2L)
            if (playheadTick < originTick || playheadTick > originTick + (viewTicks * 0.82f).toLong()) {
                originTick = (playheadTick - (viewTicks * 0.15f).toLong()).coerceAtLeast(0L)
            }
        }
    }

    // Subtle playback echo notes (read-only visual feedback during playback, never generates MIDI!)
    val playbackEchoPitches = remember(playheadTick, rolling, track.midiClips) {
        if (!rolling) emptySet()
        else buildSet {
            for (c in track.midiClips) {
                for (n in c.effectiveNotes()) {
                    val s = c.startTick + n.startTick
                    val e = c.startTick + n.endTick
                    if (playheadTick in s..e && n.channel != 9) add(n.pitch)
                }
            }
        }
    }

    Column(
        modifier
            .background(Colors.surface)
            .border(if (floating) 1.5.dp else 1.dp, if (floating) Colors.accent.copy(alpha = 0.7f) else Colors.line, shape),
    ) {
        // ---- Compact Single-Row Header (pinned outside scroll; Close × always reachable!) ----
        Row(
            Modifier
                .fillMaxWidth()
                .height(34.dp)
                .background(Colors.panel)
                .then(
                    if (floating && onDragFloat != null) {
                        Modifier.pointerInput(density) {
                            detectDragGestures { change, drag ->
                                change.consume()
                                onDragFloat(drag.x / density.density, drag.y / density.density)
                            }
                        }
                    } else Modifier,
                )
                .padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            EditorPill("Sounds", ui.soundsOpen, Colors.accent, "Browse sounds") { ui.soundsOpen = !ui.soundsOpen }
            // 1. Patch Selector (never lists legacy waveguide!)
            Box {
                Box(
                    Modifier
                        .semantics { contentDescription = "Select instrument patch" }
                        .clip(shape)
                        .background(Colors.raised)
                        .border(1.dp, Colors.lineHi, shape)
                        .clickable { patchMenuOpen = true }
                        .padding(horizontal = 7.dp, vertical = 4.dp),
                ) {
                    Text(
                        (if (cfg.patchId == PATCH_VOCAL_HAZE) cfg.chromaticSample?.label?.take(16) ?: cfg.zones.firstOrNull()?.label?.take(16) else null)
                            ?.let { "$it ▾" } ?: "${patchDef.name} ▾",
                        style = NameStyle.copy(fontSize = 11.sp, color = Colors.text),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                DropdownMenu(patchMenuOpen, { patchMenuOpen = false }, containerColor = Colors.panel) {
                    for (p in SHOEGAZE_PATCHES) {
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text(
                                        p.name,
                                        style = NameStyle.copy(
                                            fontSize = 11.sp,
                                            color = if (p.id == cfg.patchId) Colors.accent else Colors.text,
                                        ),
                                    )
                                    Text(p.summary, style = DimStyle.copy(fontSize = 9.sp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            },
                            onClick = {
                                patchMenuOpen = false
                                controller.setInstrumentPatch(track.id, p.id)
                            },
                        )
                    }
                }
            }

            // 2. One-tap MIDI Record & Start-on-First-Note
            EditorPill(
                label = if (controller.midiRecording) "● REC" else "● Rec",
                active = controller.midiRecording,
                activeColor = Colors.red,
                desc = "Record MIDI",
            ) { controller.toggleMidiEditorRecord(track.id) }

            EditorPill(
                label = if (compact) "1st" else "1st Note",
                active = controller.midiStartOnFirstNote,
                activeColor = Colors.warn,
                desc = "Start recording on first note",
            ) { controller.toggleStartOnFirstNote(track.id) }

            EditorPill(if (compact) "Rec Q" else "Record Q", cfg.recordQEnabled, Colors.accent, "Toggle Record Q") {
                controller.toggleRecordQ(track.id)
            }
            EditorPill(if (cfg.recordQEnabled) "${grids[cfg.recordQ.gridTicks]} · ${(cfg.recordQ.strength*100).toInt()}%" else "Timing",
                false, Colors.accent, "Quantize selection") { timing = true }
            // 3. Snap toggle
            val snapLbl = when (snapTicks) {
                0 -> "Free"
                960 -> "1/4"
                480 -> "1/8"
                else -> "1/16"
            }
            EditorPill(snapLbl, snapTicks > 0, Colors.accent, "Snap grid") {
                snapTicks = when (snapTicks) {
                    240 -> 480
                    480 -> 960
                    960 -> 0
                    else -> 240
                }
            }

            // 4. Roll Mode (Notes / Drums / Both)
            EditorPill(ui.midiRollMode.label, ui.midiRollMode != MidiRollMode.Notes, Colors.accent, "Roll mode") {
                ui.midiRollMode = when (ui.midiRollMode) {
                    MidiRollMode.Notes -> MidiRollMode.Both
                    MidiRollMode.Both -> MidiRollMode.Drums
                    MidiRollMode.Drums -> MidiRollMode.Notes
                }
            }

            // Optional secondary Inspector toggle (closed by default!)
            if (!compact) {
                EditorPill("Inspect", ui.midiInspectorTab != null, Colors.accent, "Toggle instrument inspector") {
                    ui.midiInspectorTab = if (ui.midiInspectorTab == null) MidiInspectorTab.Sound else null
                }
            }

            // Return-to-playhead chip (appears ONLY when manual pan suspended follow)
            if (!followPlayhead) {
                EditorPill("▶ Playhead", true, Colors.accent, "Return to playhead") {
                    followPlayhead = true
                    originTick = (playheadTick - TICKS_PER_QUARTER).coerceAtLeast(0L)
                }
            }

            // Retrospective Keep (only when a phrase is buffered during playback)
            if (!controller.midiRecording && controller.retrospectiveAvailable && !compact) {
                EditorPill("Keep", true, Colors.green, "Keep last played MIDI phrase") {
                    controller.keepLastPhrase(track.id)
                }
            }

            // Collapse MPK, Float/Dock, Maximize, and Pinned Close ×
            EditorPill(if (ui.midiMpkCollapsed) "MPK+" else "MPK", !ui.midiMpkCollapsed, Colors.accent, "Toggle miniature MPK") {
                ui.midiMpkCollapsed = !ui.midiMpkCollapsed
            }
            if (!compact) {
                EditorPill(if (floating) "Dock" else "Float", floating, Colors.accent, "Float or dock MIDI editor") {
                    ui.midiEditorFloating = !ui.midiEditorFloating
                    if (ui.midiEditorFloating) ui.midiEditorMaximized = false
                }
                EditorPill(if (ui.midiEditorMaximized) "◳" else "⤢", ui.midiEditorMaximized, Colors.accent, "Maximize or restore MIDI editor") {
                    ui.midiEditorMaximized = !ui.midiEditorMaximized
                    if (ui.midiEditorMaximized) ui.midiEditorFloating = false
                }
            }
            }
            Box(
                Modifier
                    .size(34.dp, 26.dp)
                    .semantics { contentDescription = "Close MIDI editor" }
                    .clip(shape)
                    .background(Colors.raised)
                    .border(1.dp, Colors.lineHi, shape)
                    .clickable { if (ui.soundsOpen) ui.soundsOpen = false else ui.closeMidiEditor() },
                contentAlignment = Alignment.Center,
            ) {
                Text("×", style = NameStyle.copy(fontSize = 15.sp, color = Colors.text))
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(Colors.line))

        if (ui.soundsOpen) {
            SoundsDrawer(controller, track) { ui.soundsOpen = false }
            return@Column
        }
        // Explicit non-intrusive Audition/Upgrade banner for legacy v0.14.0 guitar projects ONLY
        if (isLegacy014Guitar) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(Colors.warn.copy(alpha = 0.12f))
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    "Legacy 0.14 guitar track preserved · sample pack ready",
                    style = MonoStyle.copy(fontSize = 9.sp, color = Colors.warn),
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    EditorPill("Audition Sampled", false, Colors.accent, "Audition sampled guitar") {
                        controller.toggleLegacyGuitarAudition(track.id)
                    }
                    EditorPill("Upgrade", true, Colors.accent, "Upgrade to sampled guitar") {
                        controller.upgradeLegacyGuitarTrack(track.id)
                    }
                }
            }
        }

        // ---- Main Body: Resizable Live Note Canvas + Optional Side Inspector ----
        Row(Modifier.weight(1f).fillMaxWidth()) {
            Column(Modifier.weight(1f).fillMaxHeight()) {
                // Live Piano Roll / Drum Lanes Grid
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    LiveRollCanvas(
                        controller = controller,
                        track = track,
                        rollMode = ui.midiRollMode,
                        livePass = livePass,
                        playbackEchoPitches = playbackEchoPitches,
                        playheadTick = playheadTick,
                        topPitch = topPitch,
                        visibleSemitones = visibleSemitones,
                        originTick = originTick,
                        pxPerTick = pxPerTick,
                        snapTicks = snapTicks,
                        selectedNoteIds = selectedNoteIds,
                        onSelectNotes = { selectedNoteIds = it },
                        onPan = { dTick, dSemis ->
                            if (dTick != 0L) {
                                followPlayhead = false
                                originTick = (originTick + dTick).coerceAtLeast(0L)
                            }
                            if (dSemis != 0) {
                                topPitch = (topPitch + dSemis).coerceIn(36, 96)
                            }
                        },
                        onZoom = { factor ->
                            pxPerTick = (pxPerTick * factor).coerceIn(0.03f, 0.50f)
                        },
                        modifier = Modifier.fillMaxSize(),
                    )

                    // Compact selection action bar (appears ONLY when notes are selected)
                    if (selectedNoteIds.isNotEmpty()) {
                        Row(
                            Modifier
                                .align(Alignment.TopEnd)
                                .padding(top = 20.dp, end = 6.dp)
                                .clip(shape)
                                .background(Colors.panel.copy(alpha = 0.94f))
                                .border(1.dp, Colors.lineHi, shape)
                                .padding(horizontal = 5.dp, vertical = 3.dp),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("${selectedNoteIds.size} sel", style = MonoStyle.copy(fontSize = 9.sp, color = Colors.accent))
                            EditorPill("Dup", false, Colors.accent, "Duplicate selected notes") {
                                duplicateSelectedNotes(controller, track, selectedNoteIds, snapTicks.coerceAtLeast(240).toLong())
                            }
                            EditorPill("Del", false, Colors.red, "Delete selected notes") {
                                deleteSelectedNotes(controller, track, selectedNoteIds)
                                selectedNoteIds = emptySet()
                            }
                            EditorPill("×", false, Colors.dim, "Clear note selection") {
                                selectedNoteIds = emptySet()
                            }
                        }
                    }

                    // Bottom-left Velocity lane toggle chip (velocity lane starts collapsed by default)
                    Box(
                        Modifier
                            .align(Alignment.BottomStart)
                            .padding(4.dp),
                    ) {
                        EditorPill(if (showVelocityLane) "Vel ▾" else "Vel ▸", showVelocityLane, Colors.accent, "Toggle velocity lane") {
                            showVelocityLane = !showVelocityLane
                        }
                    }
                }

                // Optional Velocity Lane (collapsed by default!)
                if (showVelocityLane) {
                    VelocityStrip(
                        controller = controller,
                        track = track,
                        originTick = originTick,
                        pxPerTick = pxPerTick,
                        selectedNoteIds = selectedNoteIds,
                        modifier = Modifier.fillMaxWidth().height(42.dp),
                    )
                }
            }

            // Optional Secondary Inspector (Sound / FX / Mapping — strictly closed by default!)
            val activeTab = ui.midiInspectorTab
            if (activeTab != null && !compact) {
                Box(Modifier.width(1.dp).fillMaxHeight().background(Colors.line))
                MidiSecondaryInspector(
                    controller = controller,
                    ui = ui,
                    track = track,
                    activeTab = activeTab,
                    onTab = { ui.midiInspectorTab = it },
                    modifier = Modifier.width(230.dp).fillMaxHeight(),
                )
            }
        }

        // ---- Bottom Anchored Miniature Akai MPK mini IV (collapsible) ----
        if (!ui.midiMpkCollapsed) {
            Box(Modifier.fillMaxWidth().height(1.dp).background(Colors.line))
            Box(Modifier.fillMaxWidth().padding(4.dp)) {
                MiniMpkView(
                    controller = controller,
                    trackId = track.id,
                    compact = compact,
                )
            }
        }

        // Resize corner grip when floating on wide / DeX screens
        if (floating && onResizeFloat != null) {
            Row(
                Modifier.fillMaxWidth().height(12.dp).background(Colors.panel),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier
                        .size(24.dp, 12.dp)
                        .pointerInput(density) {
                            detectDragGestures { change, drag ->
                                change.consume()
                                onResizeFloat(drag.x / density.density, drag.y / density.density)
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text("◢", style = MonoStyle.copy(fontSize = 8.sp, color = Colors.muted))
                }
            }
        }
    }
}

@Composable
private fun EditorPill(
    label: String,
    active: Boolean,
    activeColor: Color,
    desc: String,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(2.dp)
    Box(
        Modifier
            .semantics { contentDescription = desc }
            .height(22.dp)
            .clip(shape)
            .background(if (active) activeColor.copy(alpha = 0.22f) else Colors.raised)
            .border(1.dp, if (active) activeColor else Colors.line, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = MonoStyle.copy(
                fontSize = 9.5.sp,
                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                color = if (active) activeColor else Colors.text,
            ),
            maxLines = 1,
        )
    }
}

@Composable
private fun LiveRollCanvas(
    controller: SongController,
    track: Track,
    rollMode: MidiRollMode,
    livePass: org.paw.app.midi.LivePassSnapshot?,
    playbackEchoPitches: Set<Int>,
    playheadTick: Long,
    topPitch: Int,
    visibleSemitones: Int,
    originTick: Long,
    pxPerTick: Float,
    snapTicks: Int,
    selectedNoteIds: Set<Int>,
    onSelectNotes: (Set<Int>) -> Unit,
    onPan: (dTick: Long, dSemis: Int) -> Unit,
    onZoom: (Float) -> Unit,
    modifier: Modifier,
) {
    val song = controller.song
    val beatsPerBar = song.beatsPerBar.coerceAtLeast(1)
    val barTicks = TICKS_PER_QUARTER * beatsPerBar.toLong()
    val gutterW = 46f
    val rulerH = 18f

    // Build visible row descriptors depending on Notes / Drums / Both mode
    val drumCount = when (rollMode) {
        MidiRollMode.Notes -> 0
        MidiRollMode.Drums -> 8
        MidiRollMode.Both -> 4 // Kick, Snare, Closed Hat, Open Hat (compact named drum lanes below notes!)
    }
    val melodicRows = if (rollMode == MidiRollMode.Drums) 0 else visibleSemitones
    val totalRows = (melodicRows + drumCount).coerceAtLeast(1)

    // Drag editing state (move body or resize right/left edge)
    var dragClipId by remember { mutableStateOf<Int?>(null) }
    var dragNoteId by remember { mutableStateOf<Int?>(null) }
    var dragEdge by remember { mutableIntStateOf(0) } // 0=pan, 1=move, 2=resizeRight, 3=resizeLeft
    var dragOrigStart by remember { mutableLongStateOf(0L) }
    var dragOrigLen by remember { mutableLongStateOf(240L) }
    var dragOrigPitch by remember { mutableIntStateOf(60) }
    var dragAccumX by remember { mutableFloatStateOf(0f) }
    var dragAccumY by remember { mutableFloatStateOf(0f) }

    val liveKeys = controller.liveKeys
    val livePads = controller.livePads
    val stoppedPreviews = controller.stoppedPreviewNotes

    fun snapTick(t: Long): Long {
        if (snapTicks <= 0) return t.coerceAtLeast(0L)
        return ((t.toDouble() / snapTicks).roundToLong() * snapTicks).coerceAtLeast(0L)
    }

    fun rowForPitch(pitch: Int, channel: Int): Int {
        if (channel == 9 && drumCount > 0) {
            val pad = (pitch - 36).coerceIn(0, drumCount - 1)
            return melodicRows + pad
        }
        if (rollMode == MidiRollMode.Drums) {
            val pad = (pitch - 36).coerceIn(0, drumCount - 1)
            return pad
        }
        return topPitch - pitch
    }

    fun pitchAndChannelForRow(row: Int): Pair<Int, Int> {
        if (row >= melodicRows && drumCount > 0) {
            val pad = (row - melodicRows).coerceIn(0, 15)
            return (36 + pad) to 9
        }
        return (topPitch - row).coerceIn(0, 127) to 0
    }

    val currentTrack by rememberUpdatedState(track)
    val currentOrigin by rememberUpdatedState(originTick)
    val currentPxPerTick by rememberUpdatedState(pxPerTick)
    val currentTopPitch by rememberUpdatedState(topPitch)
    val currentSelected by rememberUpdatedState(selectedNoteIds)

    Box(modifier.background(Color(0xFF111316))) {
        Canvas(
            Modifier
                .fillMaxSize()
                .semantics { contentDescription = "Live MIDI note grid" }
                .pointerInput(Unit) {
                    // DeX mouse wheel zoom & scroll
                    awaitPointerEventScope {
                        while (true) {
                            val ev = awaitPointerEvent()
                            if (ev.type == PointerEventType.Scroll) {
                                val chg = ev.changes.firstOrNull() ?: continue
                                val d = chg.scrollDelta
                                if (ev.keyboardModifiers.isCtrlPressed && d.y != 0f) {
                                    onZoom(if (d.y < 0f) 1.22f else 1f / 1.22f)
                                    chg.consume()
                                } else if (ev.keyboardModifiers.isShiftPressed && d.y != 0f) {
                                    onPan((d.y * 240f / currentPxPerTick).toLong(), 0)
                                    chg.consume()
                                } else if (d.x != 0f) {
                                    onPan((d.x * 240f / currentPxPerTick).toLong(), 0)
                                    chg.consume()
                                } else if (d.y != 0f) {
                                    onPan(0L, if (d.y > 0f) -1 else 1)
                                    chg.consume()
                                }
                            }
                        }
                    }
                }
                .pointerInput(totalRows, melodicRows, drumCount, snapTicks) {
                    detectTapGestures(
                        onTap = { pos ->
                            if (pos.x <= gutterW || pos.y <= rulerH) return@detectTapGestures
                            val rowH = ((size.height - rulerH) / totalRows.toFloat()).coerceAtLeast(10f)
                            val row = ((pos.y - rulerH) / rowH).toInt().coerceIn(0, totalRows - 1)
                            val tick = currentOrigin + ((pos.x - gutterW) / currentPxPerTick).toLong()
                            val (pitch, ch) = pitchAndChannelForRow(row)

                            // Hit test existing notes across all clips on track
                            for (clip in currentTrack.midiClips) {
                                val hit = clip.effectiveNotes().firstOrNull { n ->
                                    val absS = clip.startTick + n.startTick
                                    val absE = clip.startTick + n.endTick
                                    n.pitch == pitch && (n.channel == 9) == (ch == 9) && tick in (absS - 40L)..(absE + 40L)
                                }
                                if (hit != null) {
                                    controller.selectedMidiClip = currentTrack.id to clip.id
                                    onSelectNotes(
                                        if (hit.id in currentSelected) currentSelected - hit.id else setOf(hit.id),
                                    )
                                    return@detectTapGestures
                                }
                            }
                            // Empty cell tap -> draw new note directly (auto-creating clip if needed!)
                            val clipId = currentTrack.midiClips.firstOrNull { tick in it.startTick..it.endTick }?.id
                                ?: currentTrack.midiClips.firstOrNull()?.id
                                ?: controller.ensureMidiClip(currentTrack.id)?.id
                            val clip = controller.song.track(currentTrack.id)?.midiClips?.find { it.id == clipId }
                                ?: return@detectTapGestures
                            val snapped = snapTick(tick)
                            val relStart = (snapped - clip.startTick).coerceAtLeast(0L)
                            val len = snapTicks.coerceAtLeast(240).toLong()
                            controller.addMidiNote(currentTrack.id, clip.id, pitch, relStart, len, 100, ch)
                            onSelectNotes(emptySet())
                        },
                        onDoubleTap = { pos ->
                            if (pos.x <= gutterW || pos.y <= rulerH) return@detectTapGestures
                            val rowH = ((size.height - rulerH) / totalRows.toFloat()).coerceAtLeast(10f)
                            val row = ((pos.y - rulerH) / rowH).toInt().coerceIn(0, totalRows - 1)
                            val tick = currentOrigin + ((pos.x - gutterW) / currentPxPerTick).toLong()
                            val (pitch, ch) = pitchAndChannelForRow(row)
                            for (clip in currentTrack.midiClips) {
                                val hit = clip.effectiveNotes().firstOrNull { n ->
                                    n.pitch == pitch && (n.channel == 9) == (ch == 9) && tick in (clip.startTick + n.startTick)..(clip.startTick + n.endTick)
                                }
                                if (hit != null) {
                                    controller.deleteMidiNote(currentTrack.id, clip.id, hit.id)
                                    onSelectNotes(currentSelected - hit.id)
                                    return@detectTapGestures
                                }
                            }
                        },
                    )
                }
                .pointerInput(totalRows, melodicRows, drumCount, snapTicks) {
                    detectDragGestures(
                        onDragStart = { start ->
                            dragAccumX = 0f
                            dragAccumY = 0f
                            dragNoteId = null
                            dragClipId = null
                            dragEdge = 0
                            if (start.x > gutterW && start.y > rulerH) {
                                val rowH = ((size.height - rulerH) / totalRows.toFloat()).coerceAtLeast(10f)
                                val row = ((start.y - rulerH) / rowH).toInt().coerceIn(0, totalRows - 1)
                                val tick = currentOrigin + ((start.x - gutterW) / currentPxPerTick).toLong()
                                val (pitch, ch) = pitchAndChannelForRow(row)
                                for (clip in currentTrack.midiClips) {
                                    val hit = clip.effectiveNotes().firstOrNull { n ->
                                        val absS = clip.startTick + n.startTick
                                        val absE = clip.startTick + n.endTick
                                        n.pitch == pitch && (n.channel == 9) == (ch == 9) && tick in (absS - 40L)..(absE + 40L)
                                    }
                                    if (hit != null) {
                                        controller.selectedMidiClip = currentTrack.id to clip.id
                                        dragClipId = clip.id
                                        dragNoteId = hit.id
                                        dragOrigStart = hit.startTick
                                        dragOrigLen = hit.lengthTicks
                                        dragOrigPitch = hit.pitch
                                        val noteRightX = gutterW + ((clip.startTick + hit.endTick) - currentOrigin) * currentPxPerTick
                                        val noteLeftX = gutterW + ((clip.startTick + hit.startTick) - currentOrigin) * currentPxPerTick
                                        dragEdge = when {
                                            abs(start.x - noteRightX) <= 18f -> 2
                                            abs(start.x - noteLeftX) <= 14f && (noteRightX - noteLeftX) > 36f -> 3
                                            else -> 1
                                        }
                                        onSelectNotes(setOf(hit.id))
                                        controller.beginGesture()
                                        break
                                    }
                                }
                            }
                        },
                        onDrag = { change, drag ->
                            change.consume()
                            dragAccumX += drag.x
                            dragAccumY += drag.y
                            val cid = dragClipId
                            val nid = dragNoteId
                            if (cid != null && nid != null && dragEdge > 0) {
                                val rowH = ((size.height - rulerH) / totalRows.toFloat()).coerceAtLeast(10f)
                                val dTick = (dragAccumX / currentPxPerTick).toLong()
                                val dPitch = -(dragAccumY / rowH).roundToInt()
                                val minLen = 60L
                                when (dragEdge) {
                                    1 -> { // Move note
                                        val nextStart = snapTick((dragOrigStart + dTick).coerceAtLeast(0L))
                                        val nextPitch = (dragOrigPitch + dPitch).coerceIn(0, 127)
                                        controller.editMidiNote(currentTrack.id, cid, nid, pitch = nextPitch, startTick = nextStart, recordUndo = false)
                                    }
                                    2 -> { // Resize right edge
                                        val nextLen = snapTick((dragOrigLen + dTick).coerceAtLeast(minLen)).coerceAtLeast(minLen)
                                        controller.editMidiNote(currentTrack.id, cid, nid, lengthTicks = nextLen, recordUndo = false)
                                    }
                                    3 -> { // Resize left edge
                                        val origEnd = dragOrigStart + dragOrigLen
                                        val nextStart = snapTick((dragOrigStart + dTick).coerceIn(0L, origEnd - minLen))
                                        val nextLen = (origEnd - nextStart).coerceAtLeast(minLen)
                                        controller.editMidiNote(currentTrack.id, cid, nid, startTick = nextStart, lengthTicks = nextLen, recordUndo = false)
                                    }
                                }
                            } else {
                                // Pan grid (suspends follow automatically!)
                                val dTick = (-drag.x / currentPxPerTick).toLong()
                                val rowH = ((size.height - rulerH) / totalRows.toFloat()).coerceAtLeast(10f)
                                val dSemi = if (abs(dragAccumY) >= rowH) {
                                    val steps = (dragAccumY / rowH).toInt()
                                    dragAccumY -= steps * rowH
                                    steps
                                } else 0
                                onPan(dTick, dSemi)
                            }
                        },
                        onDragEnd = { dragNoteId = null; dragClipId = null; dragEdge = 0 },
                        onDragCancel = { dragNoteId = null; dragClipId = null; dragEdge = 0 },
                    )
                },
        ) {
            val gridW = (size.width - gutterW).coerceAtLeast(1f)
            val gridH = (size.height - rulerH).coerceAtLeast(1f)
            val rowH = gridH / totalRows.toFloat()

            // 1. Horizontal rows & pitch/drum gutter
            for (r in 0 until totalRows) {
                val y = rulerH + r * rowH
                val isDrumRow = r >= melodicRows && drumCount > 0
                val (pitch, _) = pitchAndChannelForRow(r)
                val black = !isDrumRow && ((pitch % 12) in setOf(1, 3, 6, 8, 10))
                val isLiveRow = if (isDrumRow) {
                    livePads[pitch - 36]?.active == true
                } else {
                    liveKeys.containsKey(pitch)
                }
                val isEchoRow = !isDrumRow && pitch in playbackEchoPitches

                val rowBg = when {
                    isLiveRow -> Colors.accent.copy(alpha = 0.16f)
                    isEchoRow -> Colors.accent.copy(alpha = 0.08f)
                    isDrumRow -> Color(0xFF15171C)
                    black -> Color(0xFF0E1013)
                    else -> Color(0xFF14161A)
                }
                drawRect(rowBg, Offset(gutterW, y), Size(gridW, rowH))
                drawLine(Color(0xFF1E2127), Offset(gutterW, y), Offset(size.width, y), 0.7f)

                // Gutter key / drum label block
                val gutterBg = when {
                    isLiveRow -> Colors.accent
                    isDrumRow -> Color(0xFF1C1F25)
                    black -> Color(0xFF14161A)
                    else -> Color(0xFF23262C)
                }
                drawRect(gutterBg, Offset(0f, y), Size(gutterW - 1f, rowH - 0.5f))
                if (isDrumRow && r == melodicRows && melodicRows > 0) {
                    drawLine(Colors.accent.copy(alpha = 0.6f), Offset(0f, y), Offset(size.width, y), 1.5f)
                }
            }

            // 2. Quiet vertical beat/bar grid lines + bar ruler
            drawRect(Colors.panel, Offset(0f, 0f), Size(size.width, rulerH))
            val endTick = originTick + (gridW / pxPerTick).toLong() + TICKS_PER_QUARTER
            val stepTicks = if (pxPerTick > 0.16f) TICKS_PER_QUARTER / 4L else TICKS_PER_QUARTER.toLong()
            var t = (originTick / stepTicks) * stepTicks
            while (t <= endTick) {
                val x = gutterW + (t - originTick) * pxPerTick
                if (x >= gutterW && x <= size.width) {
                    val isBar = (t % barTicks) == 0L
                    val isBeat = (t % TICKS_PER_QUARTER) == 0L
                    drawLine(
                        color = when {
                            isBar -> Color(0xFF343942)
                            isBeat -> Color(0xFF23272E)
                            else -> Color(0xFF1A1D22)
                        },
                        start = Offset(x, if (isBar) 0f else rulerH),
                        end = Offset(x, size.height),
                        strokeWidth = if (isBar) 1.2f else 0.7f,
                    )
                }
                t += stepTicks
            }
            drawLine(Colors.line, Offset(0f, rulerH), Offset(size.width, rulerH), 1f)
            drawLine(Colors.line, Offset(gutterW, 0f), Offset(gutterW, size.height), 1f)

            // 3. Active recording region cue (auto-created without needing "+ Create 4-Bar Clip"!)
            if (livePass != null) {
                val rx0 = (gutterW + (livePass.regionStartTick - originTick) * pxPerTick).coerceAtLeast(gutterW)
                val rx1 = (gutterW + (maxOf(livePass.regionEndTick, playheadTick) - originTick) * pxPerTick).coerceAtMost(size.width)
                if (rx1 > rx0) {
                    drawRect(Colors.red.copy(alpha = 0.08f), Offset(rx0, rulerH), Size(rx1 - rx0, gridH))
                    drawLine(Colors.red.copy(alpha = 0.75f), Offset(rx0, rulerH + 1f), Offset(rx1, rulerH + 1f), 2f)
                }
            }

            // Helper to draw a note bar cleanly
            fun drawBar(pitch: Int, channel: Int, startT: Long, endT: Long, velocity: Int, color: Color, border: Color, isDrum: Boolean) {
                val r = rowForPitch(pitch, channel)
                if (r !in 0 until totalRows) return
                val x0 = gutterW + (startT - originTick) * pxPerTick
                val rawW = (endT - startT).coerceAtLeast(45L) * pxPerTick
                val x1 = x0 + if (isDrum) rawW.coerceAtLeast(10f) else rawW.coerceAtLeast(6f)
                if (x1 < gutterW || x0 > size.width) return
                val left = x0.coerceAtLeast(gutterW)
                val w = (x1.coerceAtMost(size.width) - left).coerceAtLeast(4f)
                val y = rulerH + r * rowH + 1.5f
                val h = (rowH - 3f).coerceAtLeast(4f)
                val alpha = (0.55f + 0.45f * (velocity / 127f)).coerceIn(0.45f, 1f)
                drawRoundRect(color.copy(alpha = alpha), Offset(left, y), Size(w, h), CornerRadius(2.5f, 2.5f))
                drawRoundRect(border, Offset(left, y), Size(w, h), CornerRadius(2.5f, 2.5f), style = Stroke(1.1f))
            }

            // 4. Saved MIDI clips notes
            val isRolling = controller.status.transport != TRANSPORT_STOPPED
            for (clip in track.midiClips) {
                for (n in clip.effectiveNotes()) {
                    val absS = clip.startTick + n.startTick
                    val absE = clip.startTick + n.endTick
                    val isDrum = n.channel == 9
                    val sel = n.id in selectedNoteIds && controller.selectedMidiClip == (track.id to clip.id)
                    val echoing = isRolling && playheadTick in absS..absE
                    val fill = when {
                        sel -> Color(0xFFE0B46A)
                        echoing -> Colors.accent
                        isDrum -> Color(0xFFD06A52)
                        else -> Color(0xFF7098AE)
                    }
                    val stroke = when {
                        sel -> Color(0xFFFFE5B4)
                        echoing -> Color(0xFFEAF6FF)
                        else -> Color(0xFF9AC0D4)
                    }
                    drawBar(n.pitch, n.channel, absS, absE, n.velocity, fill, stroke, isDrum)
                }
            }

            // 5. Completed notes of ongoing recording pass (visible immediately before Stop!)
            if (livePass != null) {
                for (n in livePass.completedNotes) {
                    val isDrum = n.channel == 9
                    drawBar(n.pitch, n.channel, n.startTick, n.endTick, n.velocity, Colors.red.copy(alpha = 0.82f), Color(0xFFFFC1BA), isDrum)
                }
                // 6. Active held notes growing live from their real start tick to playhead!
                for (an in livePass.activeNotes) {
                    val isDrum = an.channel == 9
                    val curEnd = maxOf(playheadTick, an.startTick + 60L)
                    drawBar(an.pitch, an.channel, an.startTick, curEnd, an.velocity, Colors.red, Color(0xFFFFE2DE), isDrum)
                }
            } else if (controller.status.transport == TRANSPORT_STOPPED) {
                // Short local timing preview when stopped (temporary, never saved!)
                val nowMs = System.currentTimeMillis()
                val baseT = playheadTick
                for (sp in stoppedPreviews) {
                    val ageEnd = (nowMs - sp.endMs).coerceAtLeast(0L)
                    if (ageEnd > 3500L) continue
                    val durTicks = ((sp.endMs - sp.startMs).coerceIn(60L, 2000L) * TICKS_PER_QUARTER / 500L)
                    val endOffset = (ageEnd * TICKS_PER_QUARTER / 500L)
                    val st = (baseT + TICKS_PER_QUARTER * 2L - endOffset - durTicks).coerceAtLeast(0L)
                    drawBar(sp.pitch, sp.channel, st, st + durTicks, sp.velocity, Colors.accent.copy(alpha = 0.45f), Colors.accent, sp.channel == 9)
                }
                for (lk in liveKeys.values) {
                    val durTicks = ((nowMs - lk.startedMs).coerceIn(80L, 3000L) * TICKS_PER_QUARTER / 500L)
                    val st = (baseT + TICKS_PER_QUARTER * 2L - durTicks).coerceAtLeast(0L)
                    drawBar(lk.pitch, lk.channel, st, st + durTicks, lk.velocity, Colors.accent, Color(0xFFEAF6FF), false)
                }
            }

            // 7. Thin crisp playhead line
            val px = gutterW + (playheadTick - originTick) * pxPerTick
            if (px in gutterW..size.width) {
                drawLine(
                    color = if (controller.midiRecording) Colors.red else Colors.accent,
                    start = Offset(px, 0f),
                    end = Offset(px, size.height),
                    strokeWidth = 1.6f,
                )
            }
        }

        // Crisp gutter pitch & drum labels + bar numbers overlay
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val hDp = maxHeight.value
            val rulerDp = rulerH / LocalDensity.current.density
            val rowDp = ((hDp - rulerDp) / totalRows.toFloat()).coerceAtLeast(8f)

            // Bar numbers in top ruler
            val startBar = (originTick / barTicks).toInt()
            val maxBars = ((maxWidth.value * LocalDensity.current.density / pxPerTick) / barTicks).toInt() + 2
            for (b in startBar..(startBar + maxBars)) {
                val xPx = gutterW + (b * barTicks - originTick) * pxPerTick
                if (xPx >= gutterW && xPx < maxWidth.value * LocalDensity.current.density - 20f) {
                    Text(
                        "${b + 1}",
                        modifier = Modifier.offset(x = (xPx / LocalDensity.current.density + 3f).dp, y = 2.dp),
                        style = MonoStyle.copy(fontSize = 8.5.sp, color = Colors.dim),
                    )
                }
            }

            // Gutter pitch names & named drum lanes
            for (r in 0 until totalRows) {
                val isDrumRow = r >= melodicRows && drumCount > 0
                val (pitch, _) = pitchAndChannelForRow(r)
                val showLabel = isDrumRow || pitch % 12 == 0 || pitch % 12 == 4 || pitch % 12 == 7 || rowDp >= 13f
                if (showLabel) {
                    val lbl = if (isDrumRow) DEFAULT_PAD_LABELS.getOrElse(pitch - 36) { "Pad" }.take(6) else midiNoteName(pitch)
                    Text(
                        lbl,
                        modifier = Modifier
                            .offset(x = 3.dp, y = (rulerDp + r * rowDp + 1f).dp)
                            .width(38.dp),
                        style = MonoStyle.copy(
                            fontSize = if (rowDp < 12f) 7.sp else 8.sp,
                            color = if (liveKeys.containsKey(pitch) || (isDrumRow && livePads[pitch - 36]?.active == true)) Color(0xFF0E1012) else Colors.dim,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Clip,
                    )
                }
            }

            // Off-screen active pitch edge indicators
            val loVisible = topPitch - melodicRows + 1
            if (melodicRows > 0 && liveKeys.keys.any { it > topPitch }) {
                Text(
                    "▲ higher",
                    modifier = Modifier.align(Alignment.TopStart).padding(start = 50.dp, top = 20.dp)
                        .clip(RoundedCornerShape(2.dp)).background(Colors.accent).padding(horizontal = 4.dp, vertical = 1.dp),
                    style = MonoStyle.copy(fontSize = 8.sp, color = Color(0xFF0E1012), fontWeight = FontWeight.Bold),
                )
            }
            if (melodicRows > 0 && liveKeys.keys.any { it < loVisible }) {
                Text(
                    "▼ lower",
                    modifier = Modifier.align(Alignment.BottomStart).padding(start = 50.dp, bottom = 26.dp)
                        .clip(RoundedCornerShape(2.dp)).background(Colors.accent).padding(horizontal = 4.dp, vertical = 1.dp),
                    style = MonoStyle.copy(fontSize = 8.sp, color = Color(0xFF0E1012), fontWeight = FontWeight.Bold),
                )
            }
        }
    }
}

@Composable
private fun VelocityStrip(
    controller: SongController,
    track: Track,
    originTick: Long,
    pxPerTick: Float,
    selectedNoteIds: Set<Int>,
    modifier: Modifier,
) {
    val gutterW = 46f
    Canvas(
        modifier
            .background(Color(0xFF0E1013))
            .border(1.dp, Colors.line)
            .pointerInput(track.id, originTick, pxPerTick) {
                detectTapGestures { pos ->
                    if (pos.x <= gutterW) return@detectTapGestures
                    val tick = originTick + ((pos.x - gutterW) / pxPerTick).toLong()
                    val vel = ((1f - (pos.y / size.height.coerceAtLeast(1))).coerceIn(0.05f, 1f) * 127f).roundToInt().coerceIn(1, 127)
                    for (clip in track.midiClips) {
                        val hit = clip.notes.minByOrNull { abs((clip.startTick + it.startTick) - tick) }
                        if (hit != null && abs((clip.startTick + hit.startTick) - tick) < (18f / pxPerTick).toLong()) {
                            controller.editMidiNote(track.id, clip.id, hit.id, velocity = vel, recordUndo = true)
                            return@detectTapGestures
                        }
                    }
                }
            },
    ) {
        drawLine(Colors.line, Offset(gutterW, 0f), Offset(gutterW, size.height), 1f)
        for (clip in track.midiClips) {
            for (n in clip.effectiveNotes()) {
                val x = gutterW + ((clip.startTick + n.startTick) - originTick) * pxPerTick
                if (x < gutterW || x > size.width) continue
                val h = (n.velocity / 127f) * (size.height - 6f)
                val col = if (n.id in selectedNoteIds) Color(0xFFE0B46A) else Colors.accent
                drawLine(col, Offset(x, size.height - 2f), Offset(x, size.height - 2f - h), strokeWidth = 3f)
                drawCircle(col, 2.5f, Offset(x, size.height - 2f - h))
            }
        }
    }
}

/**
 * Compact optional secondary inspector with small tabs: Sound / FX / Mapping (closed by default).
 */
@Composable
private fun MidiSecondaryInspector(
    controller: SongController,
    ui: SongUi,
    track: Track,
    activeTab: MidiInspectorTab,
    onTab: (MidiInspectorTab) -> Unit,
    modifier: Modifier,
) {
    val cfg = track.instrument ?: InstrumentConfig()
    val isGuitar = cfg.patchId in PATCH_GLASS_STRUM..PATCH_WALL_OF_GUITARS
    val shape = RoundedCornerShape(2.dp)

    Column(modifier.background(Colors.panel)) {
        // Tab bar (pinned outside scroll)
        Row(
            Modifier.fillMaxWidth().background(Colors.surface).padding(horizontal = 6.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            for (t in MidiInspectorTab.entries) {
                EditorPill(t.label, t == activeTab, Colors.accent, "Inspector ${t.label} tab") { onTab(t) }
            }
            Spacer(Modifier.weight(1f))
            Box(
                Modifier.size(22.dp).clip(shape).background(Colors.raised).clickable { ui.midiInspectorTab = null },
                contentAlignment = Alignment.Center,
            ) {
                Text("×", style = MonoStyle.copy(fontSize = 11.sp, color = Colors.dim))
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(Colors.line))

        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            when (activeTab) {
                MidiInspectorTab.Sound -> {
                    if (cfg.patchId == PATCH_VOCAL_HAZE && (cfg.chromaticSample != null || cfg.zones.isNotEmpty())) {
                        Text("ONE-KEY CHORD", style = MonoStyle.copy(fontSize = 8.5.sp, color = Colors.muted))
                        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            SampleChordMode.entries.forEach { mode ->
                                EditorPill(mode.label, mode == cfg.sampleChordMode, Colors.accent, "One-key " + mode.label) {
                                    if (!cfg.frozen && mode != cfg.sampleChordMode) {
                                        controller.updateTrack(track.id) { t ->
                                            t.copy(instrument = t.instrument?.copy(sampleChordMode = mode))
                                        }
                                    }
                                }
                            }
                        }
                        Text(when {
                            cfg.frozen -> "Unfreeze to change chords."
                            cfg.sampleChordMode == SampleChordMode.POWER -> "Power plays 1 + 8. Turn off MPK Chords."
                            cfg.sampleChordMode == SampleChordMode.NOS -> "Turn off MPK Chords to avoid stacking chords."
                            else -> "One note per key. Existing clips keep their notes."
                        }, style = DimStyle)
                    }
                    if (isGuitar) {
                        // True bypass + level-matched audition
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            val ampByp = cfg.paramValue(INST_AMP_BYPASS) >= 0.5f
                            val ambByp = cfg.paramValue(INST_AMBIENCE_BYPASS) >= 0.5f
                            val matchOn = cfg.paramValue(INST_LEVEL_MATCH) >= 0.5f
                            EditorPill(if (ampByp) "Dry Src" else "Amp+Cab", ampByp, Colors.warn, "Bypass Amp and Cabinet IR") {
                                controller.setInstrumentParam(track.id, INST_AMP_BYPASS, if (ampByp) 0f else 1f)
                            }
                            EditorPill(if (ambByp) "Dry Amb" else "Amb On", ambByp, Colors.warn, "Bypass Ambience") {
                                controller.setInstrumentParam(track.id, INST_AMBIENCE_BYPASS, if (ambByp) 0f else 1f)
                            }
                            EditorPill("Match", matchOn, Colors.green, "Level-matched audition") {
                                controller.setInstrumentParam(track.id, INST_LEVEL_MATCH, if (matchOn) 0f else 1f)
                            }
                        }

                        // Cabinet IR selector (Darwin's Cat CC BY 4.0)
                        Text("CABINET IR (DARWIN'S CAT)", style = MonoStyle.copy(fontSize = 8.5.sp, color = Colors.muted))
                        val curIr = cfg.paramValue(INST_CAB_IR).roundToInt().coerceIn(0, CAB_IR_NAMES.lastIndex)
                        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                            CAB_IR_NAMES.forEachIndexed { idx, name ->
                                EditorPill(name.substringBefore(" ("), curIr == idx, Colors.accent, "Cabinet IR $name") {
                                    controller.setInstrumentParam(track.id, INST_CAB_IR, idx.toFloat())
                                }
                            }
                        }

                        // Articulation: Picked / Muted / Sustained
                        Text("ARTICULATION", style = MonoStyle.copy(fontSize = 8.5.sp, color = Colors.muted))
                        val curArt = cfg.paramValue(INST_ARTICULATION).roundToInt().coerceIn(0, 2)
                        Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                            ARTICULATION_NAMES.forEachIndexed { idx, name ->
                                EditorPill(name, curArt == idx, Colors.accent, "Articulation $name") {
                                    controller.setInstrumentParam(track.id, INST_ARTICULATION, idx.toFloat())
                                }
                            }
                        }

                        // Voicing: Exact / 6-String / One-Key Chord (+ shape & inversion!)
                        Text("VOICING", style = MonoStyle.copy(fontSize = 8.5.sp, color = Colors.muted))
                        val curV = cfg.paramValue(INST_GUITAR_VOICING).roundToInt().coerceIn(0, 2)
                        Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                            listOf("Exact", "6-Str", "1-Key").forEachIndexed { idx, lbl ->
                                EditorPill(lbl, curV == idx, Colors.accent, "Voicing $lbl") {
                                    controller.setInstrumentParam(track.id, INST_GUITAR_VOICING, idx.toFloat())
                                }
                            }
                        }
                        if (curV == 2) {
                            val sh = cfg.paramValue(INST_CHORD_SHAPE).roundToInt().coerceIn(0, CHORD_SHAPE_NAMES.lastIndex)
                            val inv = cfg.paramValue(INST_CHORD_INVERSION).roundToInt().coerceIn(0, 2)
                            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                                CHORD_SHAPE_NAMES.forEachIndexed { idx, n ->
                                    EditorPill(n, sh == idx, Colors.accent, "Chord $n") {
                                        controller.setInstrumentParam(track.id, INST_CHORD_SHAPE, idx.toFloat())
                                    }
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                                CHORD_INVERSION_NAMES.forEachIndexed { idx, n ->
                                    EditorPill(n, inv == idx, Colors.accent, "Inversion $n") {
                                        controller.setInstrumentParam(track.id, INST_CHORD_INVERSION, idx.toFloat())
                                    }
                                }
                            }
                        }
                    }

                    CompactParamRow(controller, track.id, cfg, INST_PICK_BRIGHTNESS)
                    CompactParamRow(controller, track.id, cfg, INST_DRIVE)
                    CompactParamRow(controller, track.id, cfg, INST_CAB_TONE)
                    CompactParamRow(controller, track.id, cfg, INST_STRUM_SPREAD_MS)
                    if (cfg.patchId == PATCH_REVERSE_BLOOM) {
                        val bufRev = cfg.paramValue(INST_REVERSE_MODE) >= 0.5f
                        EditorPill(
                            if (bufRev) "Reverse: Buffered (180 ms)" else "Reverse: Swell (0 ms)",
                            bufRev,
                            Colors.accent,
                            "Toggle Reverse Bloom mode",
                        ) {
                            controller.setInstrumentParam(track.id, INST_REVERSE_MODE, if (bufRev) 0f else 1f)
                        }
                    }
                    Text(
                        controller.guitarBankStatus.ifEmpty { "Sample pack preloading..." },
                        style = MonoStyle.copy(fontSize = 8.sp, color = Colors.muted),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                MidiInspectorTab.Fx -> {
                    CompactParamRow(controller, track.id, cfg, INST_REVERB_DECAY)
                    CompactParamRow(controller, track.id, cfg, INST_REVERB_WET)
                    CompactParamRow(controller, track.id, cfg, INST_WASH_BLEND)
                    CompactParamRow(controller, track.id, cfg, INST_REVERB_PRE_DRIVE)
                    CompactParamRow(controller, track.id, cfg, INST_CHORUS_WET)
                    CompactParamRow(controller, track.id, cfg, INST_DELAY_WET)
                    CompactParamRow(controller, track.id, cfg, INST_VOCAL_SPACE)
                    EditorPill("Track FX Chain…", false, Colors.accent, "Open Track FX Inspector") {
                        ui.open(SongPanel.Inspector(track.id, InspectorTab.Fx))
                    }
                }

                MidiInspectorTab.Mapping -> {
                    Text("MIDI CHANNEL FILTER", style = MonoStyle.copy(fontSize = 8.5.sp, color = Colors.muted))
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                        listOf(0, 1, 2, 10).forEach { ch ->
                            EditorPill(if (ch == 0) "Omni" else "Ch $ch", cfg.midiChannelFilter == ch, Colors.accent, "MIDI Channel $ch") {
                                controller.setInstrumentConfig(track.id, cfg.copy(midiChannelFilter = ch))
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        EditorPill(if (controller.midiOverdub) "Mode: Overdub" else "Mode: Replace", controller.midiOverdub, Colors.accent, "Toggle MIDI overdub") {
                            controller.midiOverdub = !controller.midiOverdub
                        }
                        EditorPill("Panic", false, Colors.red, "MIDI Panic") { controller.panicInstruments() }
                    }
                    EditorPill("MIDI Ports & Learn Setup…", false, Colors.accent, "Open MIDI Setup") {
                        ui.togglePanel(SongPanel.Midi)
                    }
                }
            }
        }
    }
}

@Composable
private fun CompactParamRow(
    controller: SongController,
    trackId: Int,
    cfg: InstrumentConfig,
    paramIndex: Int,
) {
    val def = INST_PARAM_DEFS[paramIndex]
    val v = cfg.paramValue(paramIndex)
    val norm = if (def.max > def.min) ((v - def.min) / (def.max - def.min)).coerceIn(0f, 1f) else 0f
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(def.name, style = LabelStyle.copy(fontSize = 9.5.sp, color = Colors.dim), maxLines = 1)
            Text(def.formatValue(v), style = MonoStyle.copy(fontSize = 9.5.sp, color = Colors.text))
        }
        Box(
            Modifier
                .fillMaxWidth()
                .height(14.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(Colors.well)
                .border(1.dp, Colors.line, RoundedCornerShape(2.dp))
                .pointerInput(trackId, paramIndex) {
                    detectTapGestures { pos ->
                        val f = (pos.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                        controller.setInstrumentParam(trackId, paramIndex, def.min + f * (def.max - def.min))
                    }
                }
                .pointerInput(trackId, paramIndex) {
                    detectDragGestures(
                        onDragStart = { controller.beginGesture() },
                        onDrag = { change, _ ->
                            change.consume()
                            val f = (change.position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                            val nv = def.min + f * (def.max - def.min)
                            controller.previewInstrumentParam(trackId, paramIndex, nv)
                            controller.setInstrumentParam(trackId, paramIndex, nv, recordUndo = false)
                        },
                    )
                },
        ) {
            Box(
                Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(norm)
                    .background(Colors.accent.copy(alpha = 0.55f)),
            )
        }
    }
}

private fun duplicateSelectedNotes(
    controller: SongController,
    track: Track,
    ids: Set<Int>,
    offsetTicks: Long,
) {
    for (clip in track.midiClips) {
        if (controller.selectedMidiClip != (track.id to clip.id)) continue
        val matches = clip.notes.filter { it.id in ids }
        for (n in matches) {
            controller.addMidiNote(track.id, clip.id, n.pitch, n.startTick + offsetTicks, n.lengthTicks, n.velocity, n.channel)
        }
    }
}

private fun deleteSelectedNotes(
    controller: SongController,
    track: Track,
    ids: Set<Int>,
) {
    for (clip in track.midiClips) {
        if (controller.selectedMidiClip != (track.id to clip.id)) continue
        val matches = clip.notes.filter { it.id in ids }
        for (n in matches) {
            controller.deleteMidiNote(track.id, clip.id, n.id)
        }
    }
}
