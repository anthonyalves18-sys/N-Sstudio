package org.paw.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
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
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.animation.core.animateFloat
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.paw.app.AppPrefs
import org.paw.app.PeakData
import org.paw.app.estimatedPeakDB
import org.paw.app.SongController
import org.paw.app.TRANSPORT_RECORDING
import org.paw.app.TRANSPORT_STOPPED
import org.paw.app.model.Clip
import org.paw.app.model.INPUT_CH2
import org.paw.app.model.INPUT_NONE
import org.paw.app.model.INPUT_STEREO
import org.paw.app.model.MASTER_TRACK_ID
import org.paw.app.model.MIN_CLIP_FRAMES
import org.paw.app.model.TRACK_BEAT
import org.paw.app.model.InputDevice
import org.paw.app.model.Track

// The song workspace. One mode fills the middle (Tracks, Mix or Beats), and at
// most one panel opens over it: over the whole workspace in portrait, as a
// column on the right when the window is wide. The transport stays at the
// top through all of it, so nothing a musician opens stops the song or
// hides the playhead. Mode switches share the menu rail. While a clip is
// selected its actions sit at the bottom.


/** Fit never zooms in closer than this, so a short song still has room. */
internal const val FIT_MIN_SECONDS = 20L

/** Width of a panel beside the workspace when the window is wide. */
private val PANEL_W = 340.dp

@Composable
fun SongScreen(
    controller: SongController,
    onBack: () -> Unit,
    onOpenSettings: () -> Unit,
    onRename: (String) -> Boolean = { false },
    ui: SongUi = remember(controller) { SongUi() },
    files:StudioFiles=StudioFiles(),
    tl: TimelineState = remember(controller) { TimelineState() },
) {
    val context = LocalContext.current
    val prefs = remember(context) { AppPrefs.of(context) }
    val savedZoom = remember(controller) { prefs.zoomFor(controller.projectDir.name) }
    remember(tl) { savedZoom?.let { tl.framesPerPx = it } }
    // A song opened for the first time shows all of itself, not the first
    // few seconds; an empty one shows enough room for a take.
    LaunchedEffect(tl) {
        if (savedZoom != null) return@LaunchedEffect
        snapshotFlow { tl.laneWidthPx }.first { it > 0f }
        tl.fitTo(maxOf(controller.song.endFrame, FIT_MIN_SECONDS * controller.song.sampleRate))
    }
    // Zoom survives leaving the song; the write sits out the pinch.
    LaunchedEffect(tl) {
        snapshotFlow { tl.framesPerPx }.collectLatest { fpp ->
            delay(400)
            prefs.setZoomFor(controller.projectDir.name, fpp)
        }
    }
    val song = controller.song

    // Waveform peaks, loaded off the UI thread and keyed by take path.
    val peaks = remember(controller) { mutableStateMapOf<String, PeakData>() }
    val takeSet = remember(song.tracks) {
        song.tracks.flatMapTo(mutableSetOf()) { t -> t.clips.map { it.take } }
    }
    LaunchedEffect(takeSet) {
        for (take in takeSet) {
            if (take !in peaks) {
                controller.peaksFor(take)?.let { peaks[take] = it }
            }
        }
    }

    // Watched as a flow: reading the playhead in composition here would
    // recompose the whole screen per tick.
    LaunchedEffect(controller, tl) {
        snapshotFlow { controller.playheadFrame }.collect { ph ->
            if (!tl.follow || controller.status.transport == TRANSPORT_STOPPED) return@collect
            val w = tl.laneWidthPx
            if (w <= 0f) return@collect
            val px = tl.pxOf(ph)
            if (controller.followSmooth) {
                if (px < 0f || px > w * 0.5f) {
                    tl.originFrame = (ph - (w * 0.5f * tl.framesPerPx).toLong()).coerceAtLeast(0L)
                }
            } else if (px < 0f || px > w * 0.88f) {
                tl.originFrame = (ph - (w * 0.12f * tl.framesPerPx).toLong()).coerceAtLeast(0L)
            }
        }
    }

    // Transient messages clear themselves.
    LaunchedEffect(controller.message) {
        if (controller.message != null) {
            delay(4000)
            controller.message = null
        }
    }

    // Back unwinds the screen one layer at a time before it leaves the song:
    // dialogs, floating plugin windows, side panels, MIDI inspector, floating MIDI
    // editor, clip selection, docked MIDI editor, then back to Tracks.
    val clipSelected = controller.selectedClip != null && ui.mode == SongMode.Tracks
    val canStepBack = ui.confirmDeleteTrackId != null ||
        ui.windows.hasVisibleWindows ||
        ui.panel != null ||
        ui.midiInspectorTab != null ||
        ui.midiEditorFloating ||
        clipSelected ||
        ui.midiEditorTrackId != null ||
        ui.mode != SongMode.Tracks
    val stepBack: () -> Unit = {
        when {
            ui.confirmDeleteTrackId != null -> ui.confirmDeleteTrackId = null
            ui.windows.closeFocused() -> Unit
            ui.panel != null -> ui.close()
            ui.soundsOpen -> ui.soundsOpen = false
            ui.midiInspectorTab != null -> ui.midiInspectorTab = null
            ui.midiEditorFloating -> ui.closeMidiEditor()
            clipSelected -> controller.selectedClip = null
            ui.midiEditorTrackId != null -> ui.closeMidiEditor()
            ui.mode != SongMode.Tracks -> ui.mode = SongMode.Tracks
            else -> onBack()
        }
    }
    BackHandler(enabled = canStepBack, onBack = stepBack)

    BoxWithConstraints(Modifier.fillMaxSize().background(Colors.bg)) {
        val screenW = maxWidth
        val screenH = maxHeight
        val compact = screenW < COMPACT_WIDTH
        val short = screenH < SHORT_HEIGHT && screenW >= 640.dp
        val panel = ui.panel
        val imeBottomDp = with(LocalDensity.current) { WindowInsets.ime.getBottom(this).toDp() }
        val imeVisible = imeBottomDp > 0.dp

        // Single IME inset application at root via safeDrawingPadding() so top bar and
        // TransportBar stay anchored while the workspace beneath resizes cleanly.
        Column(Modifier.fillMaxSize().then(desktopKeys(controller, onBack, ui, tl)).background(Colors.well).safeDrawingPadding()) {
            SongTopBar(controller, ui, onBack, onOpenSettings, onRename, files, tl)
            TransportBar(controller, ui, tl)
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val workspaceW = maxWidth.value
                val workspaceH = maxHeight.value
                val lyricsLayout = if (ui.showLyricsDock) {
                    computeLyricsDockLayout(
                        workspaceHeightDp = workspaceH,
                        savedDockHeightDp = ui.lyricsDockHeightDp,
                        short = short,
                        imeVisible = imeVisible,
                    )
                } else null
                val hideSecondary = lyricsLayout?.hideSecondaryChrome == true
                val activeMidiEditorId = ui.midiEditorTrackId?.takeIf { id ->
                    song.track(id)?.kind == org.paw.app.model.TRACK_INSTRUMENT
                }
                val midiDocked = activeMidiEditorId != null &&
                    !ui.midiEditorFloating &&
                    !ui.midiEditorMinimized &&
                    ui.mode == SongMode.Tracks &&
                    !hideSecondary &&
                    !(ui.showLyricsDock && imeVisible)
                val midiMaximized = midiDocked && ui.midiEditorMaximized

                Column(Modifier.fillMaxSize().background(Colors.bg)) {
                    if (lyricsLayout == null || lyricsLayout.showArrangement) {
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            Row(Modifier.fillMaxSize()) {
                                Box(Modifier.weight(1f).fillMaxHeight()) {
                                    when {
                                        midiMaximized && activeMidiEditorId != null -> {
                                            LiveMidiEditorPanel(
                                                controller = controller,
                                                ui = ui,
                                                trackId = activeMidiEditorId,
                                                compact = compact,
                                                floating = false,
                                                modifier = Modifier.fillMaxSize(),
                                            )
                                        }
                                        ui.mode == SongMode.Tracks -> {
                                            TracksView(controller, ui, tl, peaks, compact, short)
                                            PlayheadChip(controller, tl, compact)
                                        }
                                        ui.mode == SongMode.Mix -> MixerView(controller, ui, short)
                                        ui.mode == SongMode.Beats -> BeatsMode(controller, ui, compact, short)
                                        ui.mode == SongMode.PianoRoll -> {
                                            val instId = activeMidiEditorId ?: controller.activeInstrumentTrack()?.id
                                            if (instId != null) {
                                                LiveMidiEditorPanel(
                                                    controller = controller,
                                                    ui = ui,
                                                    trackId = instId,
                                                    compact = compact,
                                                    floating = false,
                                                    modifier = Modifier.fillMaxSize(),
                                                )
                                            } else {
                                                PianoRollWorkspace(controller, ui, compact)
                                            }
                                        }
                                    }
                                    if (panel != null && compact) {
                                        PanelHost(controller, ui, tl, compact, Modifier.fillMaxSize().blockTouches())
                                    }
                                    MessageBanner(
                                        controller,
                                        Modifier.align(Alignment.BottomCenter).padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                                    )
                                }
                                if (panel != null && !compact) {
                                    val dens = LocalDensity.current.density
                                    val clampedPanelW = ui.panelWidthDp.coerceIn(220f, (screenW.value * 0.45f).coerceAtLeast(240f))
                                    // Draggable vertical workspace splitter
                                    Box(
                                        Modifier
                                            .width(5.dp)
                                            .fillMaxHeight()
                                            .background(Colors.well)
                                            .pointerInput(dens) {
                                                detectHorizontalDragGestures { change, dx ->
                                                    change.consume()
                                                    ui.panelWidthDp = (ui.panelWidthDp - dx / dens).coerceIn(220f, 440f)
                                                }
                                            },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Box(Modifier.width(1.dp).fillMaxHeight().background(Colors.lineHi))
                                    }
                                    PanelHost(controller, ui, tl, compact, Modifier.width(clampedPanelW.dp).fillMaxHeight())
                                }
                            }
                        }
                    }

                    // In-context docked Live MIDI Editor + Miniature MPK mini IV directly below the arrangement
                    if (midiDocked && !midiMaximized && activeMidiEditorId != null) {
                        val dens = LocalDensity.current.density
                        val minMidiH = when {
                            compact -> 220f
                            short -> 210f
                            else -> 250f
                        }
                        val minArrH = if (compact) 128f else 150f
                        val maxMidiH = (workspaceH - minArrH).coerceAtLeast(minMidiH)
                        val clampedMidiH = ui.midiEditorHeightDp.coerceIn(minMidiH, maxMidiH)
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .background(Colors.well)
                                .pointerInput(dens, minMidiH, maxMidiH) {
                                    detectVerticalDragGestures { change, dy ->
                                        change.consume()
                                        ui.midiEditorHeightDp = (ui.midiEditorHeightDp - dy / dens).coerceIn(minMidiH, maxMidiH)
                                    }
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(Modifier.width(38.dp).height(2.dp).clip(RoundedCornerShape(1.dp)).background(Colors.lineHi))
                        }
                        Box(Modifier.fillMaxWidth().height(clampedMidiH.dp)) {
                            LiveMidiEditorPanel(
                                controller = controller,
                                ui = ui,
                                trackId = activeMidiEditorId,
                                compact = compact,
                                floating = false,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }

                    // Collapsible bottom Lyrics & Notes dock (resizes arrangement viewport cleanly on Folded, Unfolded, and DeX)
                    if (lyricsLayout != null) {
                        val dens = LocalDensity.current.density
                        if (lyricsLayout.showArrangement && !imeVisible) {
                            val minLyricsH = if (short) 110f else 140f
                            val maxLyricsH = (workspaceH * 0.56f).coerceAtLeast(minLyricsH)
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .height(6.dp)
                                    .background(Colors.well)
                                    .pointerInput(dens, minLyricsH, maxLyricsH) {
                                        detectVerticalDragGestures { change, dy ->
                                            change.consume()
                                            ui.lyricsDockHeightDp = (ui.lyricsDockHeightDp - dy / dens).coerceIn(minLyricsH, maxLyricsH)
                                        }
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Box(Modifier.width(34.dp).height(2.dp).clip(RoundedCornerShape(1.dp)).background(Colors.lineHi))
                            }
                        }
                        Box(
                            if (lyricsLayout.showArrangement) Modifier.fillMaxWidth().height(lyricsLayout.dockHeightDp.dp)
                            else Modifier.weight(1f).fillMaxWidth(),
                        ) {
                            LyricsNotesDock(
                                controller = controller,
                                ui = ui,
                                tl = tl,
                                imeVisible = imeVisible,
                                compactEditor = lyricsLayout.compactEditor,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }

                    // Optional collapsible bottom Console Mixer dock with draggable horizontal splitter
                    if (!hideSecondary && ui.showBottomMixer && ui.mode == SongMode.Tracks && !compact && !short && !midiDocked) {
                        val dens = LocalDensity.current.density
                        val maxDockH = (workspaceH * 0.56f).coerceAtLeast(240f)
                        val clampedDockH = ui.bottomMixerHeightDp.coerceIn(240f, maxDockH)
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .background(Colors.well)
                                .pointerInput(dens, maxDockH) {
                                    detectVerticalDragGestures { change, dy ->
                                        change.consume()
                                        ui.bottomMixerHeightDp = (ui.bottomMixerHeightDp - dy / dens).coerceIn(240f, maxDockH)
                                    }
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(Modifier.width(34.dp).height(2.dp).clip(RoundedCornerShape(1.dp)).background(Colors.lineHi))
                        }
                        Box(Modifier.fillMaxWidth().height(clampedDockH.dp)) {
                            ConsoleMixerContent(controller = controller, ui = ui, short = false, docked = true)
                        }
                    }
                    if (!hideSecondary && ui.showTouchController && !midiDocked && !(ui.showLyricsDock && imeVisible)) {
                        TouchControllerBar(controller = controller, ui = ui)
                    }
                }

                // Floating Live MIDI Editor (moves Roll + Miniature MPK together, strictly clamped inside workspace)
                if (activeMidiEditorId != null && ui.midiEditorFloating && !ui.midiEditorMinimized) {
                    val maxW = (workspaceW - 16f).coerceAtLeast(300f)
                    val maxH = (workspaceH - 16f).coerceAtLeast(240f)
                    val minW = 360f.coerceAtMost(maxW)
                    val minH = 270f.coerceAtMost(maxH)
                    val clampedW = ui.midiEditorFloatW.coerceIn(minW, maxW)
                    val clampedH = ui.midiEditorFloatH.coerceIn(minH, maxH)
                    val clampedX = ui.midiEditorFloatX.coerceIn(8f, (workspaceW - clampedW - 8f).coerceAtLeast(8f))
                    val clampedY = ui.midiEditorFloatY.coerceIn(8f, (workspaceH - clampedH - 8f).coerceAtLeast(8f))
                    Box(
                        Modifier
                            .padding(start = clampedX.dp, top = clampedY.dp)
                            .width(clampedW.dp)
                            .height(clampedH.dp)
                            .border(1.5.dp, Colors.accent.copy(alpha = 0.7f), RoundedCornerShape(4.dp))
                            .clip(RoundedCornerShape(4.dp)),
                    ) {
                        LiveMidiEditorPanel(
                            controller = controller,
                            ui = ui,
                            trackId = activeMidiEditorId,
                            compact = clampedW < 520f,
                            floating = true,
                            onDragFloat = { dx, dy ->
                                ui.midiEditorFloatX = (clampedX + dx).coerceIn(8f, (workspaceW - clampedW - 8f).coerceAtLeast(8f))
                                ui.midiEditorFloatY = (clampedY + dy).coerceIn(8f, (workspaceH - clampedH - 8f).coerceAtLeast(8f))
                            },
                            onResizeFloat = { dw, dh ->
                                ui.midiEditorFloatW = (clampedW + dw).coerceIn(minW, maxW)
                                ui.midiEditorFloatH = (clampedH + dh).coerceIn(minH, maxH)
                            },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }

                // Floating desktop plugin windows span the workspace below Transport/MenuBar.
                // Minimized dock is anchored bottom-left and auto-hides while browsing effects.
                PluginWindowLayer(controller, ui)
            }
            // Clip actions belong to the timeline; a panel over it or active lyrics keyboard hides them temporarily.
            if (clipSelected && (panel == null || !compact) && !(ui.showLyricsDock && imeVisible)) {
                ClipBar(controller, ui, tl, compact, Modifier.fillMaxWidth())
            }
        }
        BeatAnalysisSheet(controller)

        // Populated-track Delete Track confirmation dialog
        ui.confirmDeleteTrackId?.let { targetId ->
            val target = song.track(targetId)
            if (target == null || target.id == MASTER_TRACK_ID) {
                LaunchedEffect(targetId) { ui.confirmDeleteTrackId = null }
            } else {
                val counts = buildList {
                    if (target.clips.isNotEmpty()) add("${target.clips.size} audio clip${if (target.clips.size == 1) "" else "s"}")
                    if (target.midiClips.isNotEmpty()) add("${target.midiClips.size} MIDI clip${if (target.midiClips.size == 1) "" else "s"}")
                    if (target.samples.isNotEmpty()) add("${target.samples.size} kit sample${if (target.samples.size == 1) "" else "s"}")
                    if (target.effects.isNotEmpty()) add("${target.effects.size} FX")
                }.joinToString(", ")
                StudioSheet("Delete Track   /   ${target.name}", { ui.confirmDeleteTrackId = null }, 400.dp) {
                    Text(
                        "Delete \"${target.name}\"" + if (counts.isNotEmpty()) " ($counts)?" else "?",
                        style = NameStyle.copy(color = Colors.text),
                    )
                    Text(
                        "This removes the track from the arrangement. Undo restores the track, its clips, MIDI, automation, and FX in one step.",
                        style = DimStyle,
                    )
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    ) {
                        AppButton("Cancel", { ui.confirmDeleteTrackId = null }, height = 28.dp, fontSize = 11.sp, padding = 10.dp)
                        AppButton(
                            "Delete Track",
                            {
                                val removed = controller.removeTrack(target.id)
                                if (removed) {
                                    if (ui.midiEditorTrackId == target.id) ui.closeMidiEditor()
                                    if ((ui.panel as? SongPanel.Inspector)?.trackId == target.id) ui.panel = null
                                    if ((ui.panel as? SongPanel.Instrument)?.trackId == target.id) ui.panel = null
                                }
                                ui.confirmDeleteTrackId = null
                            },
                            height = 28.dp,
                            fontSize = 11.sp,
                            padding = 10.dp,
                            accent = Colors.red,
                            filled = true,
                        )
                    }
                }
            }
        }
    }
}

/** A quarter arc going round the share button while a mixdown renders. */
@Composable
private fun ExportSpinner() {
    val turn = androidx.compose.animation.core.rememberInfiniteTransition(label = "export")
    val angle by turn.animateFloat(
        0f, 360f,
        androidx.compose.animation.core.infiniteRepeatable(androidx.compose.animation.core.tween(900, easing = androidx.compose.animation.core.LinearEasing)),
        label = "export",
    )
    Canvas(Modifier.size(30.dp)) {
        drawArc(Colors.accent, angle, 100f, useCenter = false, style = androidx.compose.ui.graphics.drawscope.Stroke(2.dp.toPx()))
    }
}

/** Swallows whatever the content above it leaves, so nothing falls through. */
private fun Modifier.blockTouches(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) {
            awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Final)
                .changes.forEach { it.consume() }
        }
    }
}

/** Tracks · Mix · Beats, the three places a song is worked on. */
@Composable
private fun SongTopBar(
    controller: SongController,
    ui: SongUi,
    onBack: () -> Unit,
    onOpenSettings: () -> Unit,
    onRename: (String) -> Boolean,
    files: StudioFiles,tl: TimelineState,
) {
    val song = controller.song
    val scope = rememberCoroutineScope()
    val hasAudio = remember(song) { song.endFrame > 0 }
    var filename by remember(controller) { mutableStateOf<String?>(null) }
    val canExport = hasAudio && !controller.exporting && !controller.status.recording && !controller.status.recPending
    filename?.let { input ->
        var tail by remember { mutableStateOf("Auto") }
        var custom by remember { mutableStateOf("8.0") }
        val valid = org.paw.app.exportName(input)
        val seconds = if (tail == "Custom") custom.replace(',', '.').toDoubleOrNull()?.takeIf { it in .05..120.0 }
            else if (tail == "Auto") 0.0 else tail.toDouble()
        StudioSheet("Export   /   Stereo WAV", { filename = null }) {
            StudioInput("Filename",input) { filename = it }
            Text(if (valid == null) "Choose a valid filename" else "Music/NôS Studio/" + valid, style = DimStyle)
            Text("Effects tail   ·   seconds", style = NameStyle)
            ToolStrip {
                listOf("Auto","1","3","5","10","Custom").forEach { mode ->
                    KeyCap(mode, mode == tail) { tail = mode }
                }
            }
            if (tail == "Custom") StudioInput("0.05–120 s",custom) { custom = it }
            if (tail == "Auto") Text("Wait for decay below −90 dBFS, up to 60 seconds.", style = DimStyle)
            val frames = song.endFrame + ((seconds ?: 0.0)*song.sampleRate).toLong()
            Text("PCM 16-bit   ·   " + song.sampleRate + " Hz   ·   " +
                ((frames*4+44)/1048576.0).fixed(1) + " MiB" + (if (tail == "Auto") " + tail" else " estimated"), style = MonoDimStyle)
            KeyCap("Export without normalization",true, canExport && valid != null && seconds != null) {
                filename = null
                scope.launch { controller.exportMixdown(input, Math.round((seconds ?: 0.0)*1000).toInt()) }
            }
        }
    }
    controller.exportSummary?.let { s ->
        StudioSheet("Saved   /   " + s.name, { controller.exportSummary = null }) {
            Text("Stereo WAV   ·   16-bit PCM   ·   " + s.rate + " Hz", style = NameStyle)
            Text(((s.bytes-44)/4.0/s.rate).fixed(3) + " s    " + (s.bytes / 1048576.0).fixed(2) + " MiB", style = MonoStyle)
            val tp = s.reading.estimatedPeakDB()
            Text("Integrated    " + (if (s.reading.lufs <= -70) "—" else s.reading.lufs.fixed() + " LUFS"), style = MonoStyle)
            Text("Est. true peak    " + (if (s.reading.peak > 0) tp.fixed() + " dBTP" else "—"), style = MonoStyle)
            if (s.stats.overFrames > 0) Text("Output clipped on " + s.stats.overFrames + " frames. Lower the master and export again.",
                style = BodyStyle.copy(color = Colors.red))
            else if (s.reading.clipped > 0) Text("Near full scale on " + s.reading.clipped + " frames.",style = DimStyle)
            if (tp > 0.0) Text("Estimated intersample overs. Check playback headroom.",style = BodyStyle.copy(color = Colors.warn))
            if (s.stats.limitReached) Text("Reached the 60 s tail limit. Use Custom for a longer decay.", style = DimStyle)
            ToolStrip {
                KeyCap("Share", true) { controller.lastExport = s.uri; controller.exportSummary = null }
                KeyCap("Done") { controller.exportSummary = null }
            }
        }
    }
    DesktopMenu(controller,ui,files,tl,onBack,onOpenSettings,onRename,canExport) {
        filename=org.paw.app.suggestedName(song.name)
    }
}
fun shortDeviceName(name: String): String {
    val short = name.split(" ").lastOrNull()?.takeIf { it.length in 2..5 }
        ?: name.take(5).trimEnd()
    return short.uppercase()
}
