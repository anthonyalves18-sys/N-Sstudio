package org.paw.app.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Popup
import org.paw.app.AppPrefs
import org.paw.app.R
import org.paw.app.SongController
import org.paw.app.model.ProjectStore

data class StudioFiles(
    val recent: List<ProjectStore.Entry> = emptyList(),
    val open: (ProjectStore.Entry) -> Unit = {},
    val create: () -> Unit = {},
    val scale: Int = 100,
    val resize: (Int) -> Unit = {},
    val saveAs: (String) -> Unit = {},
)

@Composable
internal fun Tool(
    icon: Int,
    desc: String,
    active: Boolean = false,
    ink: Color = Colors.text,
    size: Dp = 26.dp,
    enabled: Boolean = true,
    action: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hover by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()
    val shape = RoundedCornerShape(3.dp)
    Box(
        Modifier
            .size(size)
            .clip(shape)
            .background(
                when {
                    pressed -> Colors.well
                    active -> Colors.accentFill
                    hover -> Colors.hover
                    else -> Color.Transparent
                },
            )
            .border(
                1.dp,
                when {
                    active -> Colors.accent
                    hover -> Colors.lineHi
                    else -> Color.Transparent
                },
                shape,
            )
            .hoverable(interaction)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                onClickLabel = desc,
                onClick = action,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painterResource(icon),
            desc,
            Modifier.size(size * 0.56f),
            tint = when {
                !enabled -> Colors.muted
                active && ink == Ceramic.porcelain -> Ceramic.cyan
                active -> Colors.accent
                (hover || pressed) && ink == Ceramic.porcelain -> Colors.text
                else -> ink
            },
        )
        if (hover) Popup(alignment = Alignment.BottomStart, offset = IntOffset(0, 44)) {
            Text(
                desc,
                Modifier
                    .clip(RoundedCornerShape(2.dp))
                    .background(Colors.well)
                    .border(1.dp, Colors.lineHi, RoundedCornerShape(2.dp))
                    .padding(horizontal = 6.dp, vertical = 3.dp),
                style = LabelStyle.copy(color = Colors.text, fontSize = 10.sp),
            )
        }
    }
}

@Composable
internal fun desktopKeys(
    c: SongController,
    library: () -> Unit,
    ui: SongUi? = null,
    tl: TimelineState? = null,
): Modifier {
    val focus = remember(c) { FocusRequester() }
    LaunchedEffect(focus) { focus.requestFocus() }
    return Modifier.focusRequester(focus).onKeyEvent {
        if (it.type != KeyEventType.KeyDown) return@onKeyEvent false
        when {
            ui?.soundsOpen == true && it.key != Key.Escape -> return@onKeyEvent false
            it.key == Key.Spacebar -> c.playPause()
            it.key == Key.Escape && ui != null -> {
                when {
                    ui.confirmDeleteTrackId != null -> ui.confirmDeleteTrackId = null
                    ui.windows.closeFocused() -> Unit
                    ui.panel != null -> ui.panel = null
                    ui.soundsOpen -> ui.soundsOpen = false
                    ui.midiInspectorTab != null -> ui.midiInspectorTab = null
                    ui.midiEditorFloating -> ui.closeMidiEditor()
                    c.selectedClip != null -> c.selectedClip = null
                    ui.midiEditorTrackId != null -> ui.closeMidiEditor()
                }
            }
            !it.isCtrlPressed && !it.isAltPressed -> when (it.key) {
                Key.R -> c.toggleRecord()
                Key.C -> c.setClick(!c.clickEnabled)
                Key.L -> {
                    val s = c.song
                    if (s.loopEnd > s.loopStart) c.setLoopEnabled(!s.loopEnabled)
                }
                Key.MoveHome -> {
                    tl?.follow = true
                    val target = c.smartRewind()
                    if (target == 0L) tl?.originFrame = 0L
                    else if (tl?.isOffscreen(target) == true) tl.showFrame(target)
                }
                Key.One -> ui?.let { u -> u.mode = SongMode.Tracks }
                Key.Two -> ui?.let { u -> u.mode = SongMode.Mix }
                Key.Three -> ui?.let { u -> u.mode = SongMode.Beats }
                Key.Four -> ui?.let { u ->
                    val instId = c.activeInstrumentTrack()?.id ?: c.addInstrumentTrack()
                    u.openMidiEditor(instId)
                }
                Key.Equals, Key.NumPadAdd -> tl?.zoom(1.4f, tl.laneWidthPx / 2f)
                Key.Minus, Key.NumPadSubtract -> tl?.zoom(1 / 1.4f, tl.laneWidthPx / 2f)
                Key.Delete, Key.Backspace -> c.selectedClip?.let { (t, id) -> c.deleteClip(t, id) }
                else -> return@onKeyEvent false
            }
            it.isCtrlPressed -> when {
                it.key == Key.Z && !it.isShiftPressed -> c.undo()
                it.key == Key.Y || it.key == Key.Z -> c.redo()
                it.key == Key.M -> ui?.analyzing = true
                it.key == Key.B -> ui?.comparing = true
                it.key == Key.P -> c.panicInstruments()
                it.key == Key.S -> c.flushProject()
                it.key == Key.O -> library()
                it.key == Key.D -> c.selectedClip?.let { (t, id) -> c.duplicateClip(t, id) }
                else -> return@onKeyEvent false
            }
            else -> return@onKeyEvent false
        }
        true
    }.focusable()
}

@Composable
internal fun DesktopMenu(
    c: SongController,
    ui: SongUi,
    files: StudioFiles,
    tl: TimelineState,
    library: () -> Unit,
    settings: () -> Unit,
    rename: (String) -> Boolean,
    canExport: Boolean,
    export: () -> Unit,
) {
    val context = LocalContext.current
    val prefs = remember(context) { AppPrefs.of(context) }
    var engineer by remember { mutableStateOf(false) }
    if (ui.comparing) ComparisonWindow(c,ui)
    if (ui.analyzing) AnalysisWindow(c, ui, tl)
    if (engineer && prefs.aiEnabled) EngineerWindow(c, ui, tl) { engineer = false }
    var menu by remember { mutableStateOf("") }
    var title by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        if (it.isNotEmpty()) c.importRecordings(it)
    }
    val midiPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            }.getOrNull()?.let { bytes -> c.importSmf(bytes) }
        }
    }
    if (title.isNotEmpty()) AlertDialog(
        onDismissRequest = { title = "" },
        title = { Text(title) },
        text = { OutlinedTextField(name, { name = it }, singleLine = true, label = { Text("Project name") }) },
        confirmButton = {
            TextButton(enabled = name.isNotBlank(), onClick = {
                if (title == "Save as") { files.saveAs(name.trim()); title = "" }
                else if (rename(name.trim())) title = "" else c.message = "Cannot rename this project"
            }) { Text("Save") }
        },
        dismissButton = { TextButton({ title = "" }) { Text("Cancel") } },
    )
    @Composable
    fun item(label: String, enabled: Boolean = true, run: () -> Unit) {
        DropdownMenuItem(
            text = { Text(label, style = BodyStyle) },
            enabled = enabled,
            modifier = Modifier.height(30.dp),
            onClick = { menu = ""; run() },
        )
    }
    BoxWithConstraints(Modifier.fillMaxWidth().background(Colors.well)) {
        val wide = maxWidth >= 520.dp
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth().height(28.dp).background(Ceramic.graphite).padding(horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (wide) {
                    Text(
                        "NôS",
                        Modifier.padding(horizontal = 6.dp),
                        style = TitleStyle.copy(color = Ceramic.cyan, fontSize = 13.sp),
                    )
                }
                for (label in listOf("File", "Edit", "View")) Box {
                    Text(
                        label,
                        Modifier.clickable { menu = label }.padding(horizontal = 6.dp, vertical = 4.dp),
                        style = NameStyle.copy(color = Ceramic.porcelain, fontSize = 11.sp),
                    )
                    DropdownMenu(menu == label, { menu = "" }, containerColor = Colors.panel) {
                        when (label) {
                            "File" -> {
                                item("New project", run = files.create)
                                item("Open project    Ctrl+O", run = library)
                                item("Save    Ctrl+S") { c.flushProject() }
                                item("Save as") { title = "Save as"; name = c.song.name + " copy" }
                                item("Rename") { title = "Rename"; name = c.song.name }
                                item("Import audio") { picker.launch(arrayOf("audio/*")) }
                                item("Import MIDI (.mid)") { midiPicker.launch(arrayOf("audio/midi", "audio/x-midi", "*/*")) }
                                item("Export MIDI (.mid)", c.song.tracks.any { it.midiClips.isNotEmpty() }) {
                                    val bytes = c.exportSmf(type0 = false)
                                    val out = java.io.File(c.projectDir, "${c.song.name.replace(Regex("[^a-zA-Z0-9._-]"), "_")}.mid")
                                    out.writeBytes(bytes)
                                    c.message = "Exported ${out.name} (${bytes.size} B)"
                                }
                                item("Export audio", canExport, export)
                                item("Manage projects", run = library)
                                if (files.recent.isNotEmpty()) {
                                    HorizontalDivider(color = Colors.line)
                                    Text("Recent projects", Modifier.padding(10.dp), style = DimStyle)
                                    files.recent.forEach { entry -> item(entry.name) { files.open(entry) } }
                                }
                            }
                            "Edit" -> {
                                item("Undo    Ctrl+Z", c.canUndo) { c.undo() }
                                item("Redo    Ctrl+Y", c.canRedo) { c.redo() }
                                item("Duplicate clip    Ctrl+D", c.selectedClip != null) {
                                    c.selectedClip?.let { (t, id) -> c.duplicateClip(t, id) }
                                }
                                item("Add Guitar (Sampled)") {
                                    val id = c.addInstrumentTrack(org.paw.app.model.PATCH_GLASS_STRUM)
                                    selectTrack(c, ui, id)
                                    ui.openMidiEditor(id)
                                }
                                item("Add audio track") { c.addTrack() }
                                item("Add beat track") { selectTrack(c, ui, c.addBeatTrack()) }
                                val selTrackObj = c.selectedTrack?.let { c.song.track(it) }
                                    ?.takeIf { it.id != org.paw.app.model.MASTER_TRACK_ID }
                                item(
                                    if (selTrackObj != null) "Delete track (${selTrackObj.name})" else "Delete track",
                                    enabled = selTrackObj != null && !c.status.recording && !c.midiRecording,
                                ) {
                                    selTrackObj?.let { requestDeleteTrack(c, ui, it) }
                                }
                                item("Takes") { ui.togglePanel(SongPanel.Takes) }
                            }
                            else -> {
                                listOf(SongMode.Tracks, SongMode.Mix, SongMode.Beats).forEach { m ->
                                    item(m.name) { ui.mode = m }
                                }
                                item(if (ui.midiEditorTrackId != null) "Hide Live MIDI Editor" else "Show Live MIDI Editor") {
                                    if (ui.midiEditorTrackId != null) {
                                        ui.closeMidiEditor()
                                    } else {
                                        val id = c.activeInstrumentTrack()?.id ?: c.addInstrumentTrack()
                                        selectTrack(c, ui, id)
                                        ui.openMidiEditor(id)
                                    }
                                }
                                item(if (ui.showLyricsDock) "Hide Lyrics & Notes" else "Show Lyrics & Notes") {
                                    ui.showLyricsDock = !ui.showLyricsDock
                                }
                                item(if (ui.showBottomMixer) "Hide Docked Mixer" else "Show Docked Mixer") {
                                    ui.showBottomMixer = !ui.showBottomMixer
                                }
                                item(if (ui.showAutoOverlay) "Automation overlay: ON" else "Automation overlay: OFF") {
                                    ui.showAutoOverlay = !ui.showAutoOverlay
                                }
                                item(if (ui.autoFollowsClips) "Automation follows clips: ON" else "Automation follows clips: OFF") {
                                    ui.autoFollowsClips = !ui.autoFollowsClips
                                }
                                item("Track height   " + listOf("S", "M", "L")[ui.laneSize]) {
                                    ui.laneSize = (ui.laneSize + 1) % 3
                                }
                                if (ui.windows.windows.isNotEmpty()) {
                                    item("Close all FX windows") { ui.windows.closeAll() }
                                }
                                HorizontalDivider(color = Colors.line)
                                item(if (StudioTheme.dark) "Theme: Switch to Ceramic Refined" else "Theme: Switch to Modern Industrial") {
                                    prefs.updateDarkTheme(!StudioTheme.dark)
                                }
                                item("Mix Analysis   Ctrl+M") { ui.analyzing = true }
                                item("Compare / snapshots   Ctrl+B") { ui.comparing = true }
                                if (prefs.aiEnabled) item("AI Producer") { engineer = true }
                                item("MIDI & MPK mini IV Setup") { ui.togglePanel(SongPanel.Midi) }
                                item("Audio I/O") { ui.togglePanel(SongPanel.Io) }
                                item("Settings", run = settings)
                                HorizontalDivider(color = Colors.line)
                                listOf(75, 85, 90, 100, 110, 125, 150).forEach { n ->
                                    item("Scale   $n%", files.scale != n) { files.resize(n) }
                                }
                            }
                        }
                    }
                }
                if (wide) {
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(2.dp))
                            .background(Ceramic.cyan.copy(alpha = .1f))
                            .border(1.dp, Ceramic.cyan.copy(alpha = .65f), RoundedCornerShape(2.dp))
                            .clickable(onClickLabel = "Mix Analysis") { ui.analyzing = true }
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        Text("Mix Analysis", style = MonoStyle.copy(color = Ceramic.cyan, fontSize = 10.sp))
                    }
                    Text(
                        "A/B",
                        Modifier.clickable { ui.comparing = true }.padding(horizontal = 6.dp, vertical = 4.dp),
                        style = MonoStyle.copy(color = Ceramic.cyan, fontSize = 11.sp),
                    )
                }
                Text(
                    c.song.name,
                    Modifier.weight(1f).padding(horizontal = 8.dp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = NameStyle.copy(color = Ceramic.porcelain, fontSize = 11.sp),
                )
                if (wide || c.saveStatus == "Save failed") {
                    Text(
                        "● ${c.saveStatus}",
                        Modifier.padding(end = 6.dp),
                        style = MonoDimStyle.copy(
                            fontSize = 10.sp,
                            color = if (c.saveStatus == "Save failed") Colors.red else Color(0xFF69D4B4),
                        ),
                        maxLines = 1,
                    )
                }
                AppButton(
                    "Lyrics",
                    onClick = { ui.showLyricsDock = !ui.showLyricsDock },
                    filled = ui.showLyricsDock,
                    accent = if (ui.showLyricsDock) Ceramic.cyan else Ceramic.porcelain,
                    height = 20.dp,
                    fontSize = 10.sp,
                    padding = 6.dp,
                )
                if (wide) {
                    AppButton(
                        "Dock",
                        onClick = { ui.showBottomMixer = !ui.showBottomMixer },
                        filled = ui.showBottomMixer,
                        accent = if (ui.showBottomMixer) Colors.accent else Colors.dim,
                        height = 20.dp,
                        fontSize = 10.sp,
                        padding = 6.dp,
                    )
                }
                Tool(R.drawable.lc_panels_top_left, "Arrangement (1)", ui.mode == SongMode.Tracks, ink = Ceramic.porcelain, size = 22.dp) {
                    ui.mode = SongMode.Tracks
                }
                Tool(R.drawable.lc_sliders_vertical, "Mixer (2)", ui.mode == SongMode.Mix, ink = Ceramic.porcelain, size = 22.dp) {
                    ui.mode = SongMode.Mix
                }
                if (wide) Tool(R.drawable.lc_settings_2, "Settings", ink = Ceramic.porcelain, size = 22.dp, action = settings)
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(Colors.line))
        }
    }
}
