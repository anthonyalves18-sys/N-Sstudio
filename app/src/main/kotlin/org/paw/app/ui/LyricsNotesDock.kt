package org.paw.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import org.paw.app.SongController
import org.paw.app.TRANSPORT_STOPPED
import org.paw.app.model.LyricLine
import org.paw.app.model.SongNotes

// Dockable, collapsible Lyrics & Notes workspace mounted beneath the
// arrangement tracks. Opening it resizes the arrangement viewport rather than
// covering tracks, and it remains fully usable during recording, playback, and
// software-keyboard editing (single IME inset handled at workspace root).

private enum class LyricsDockTab { Lyrics, Notes }

/**
 * Pure layout calculation for the Lyrics & Notes dock inside the workspace area
 * (below the top bar and TransportBar, after single-level IME inset handling).
 * Guarantees the dock stays readable and editable across folded portrait/landscape,
 * unfolded Galaxy Z Fold, and Samsung DeX while restoring [savedDockHeightDp] when
 * the software keyboard closes.
 */
internal data class LyricsDockLayout(
    val dockHeightDp: Float,
    val showArrangement: Boolean,
    val compactEditor: Boolean,
    val hideSecondaryChrome: Boolean,
)

internal fun computeLyricsDockLayout(
    workspaceHeightDp: Float,
    savedDockHeightDp: Float,
    short: Boolean,
    imeVisible: Boolean,
): LyricsDockLayout {
    val safeWorkspace = workspaceHeightDp.coerceAtLeast(80f)
    if (!imeVisible) {
        val minH = if (short) 110f else 140f
        val maxH = (safeWorkspace * 0.56f).coerceAtLeast(minH).coerceAtMost(safeWorkspace)
        return LyricsDockLayout(
            dockHeightDp = savedDockHeightDp.coerceIn(minH, maxH),
            showArrangement = true,
            compactEditor = safeWorkspace < 260f,
            hideSecondaryChrome = false,
        )
    }
    // Software keyboard is visible: prioritize keeping top bar + Transport anchored
    // and giving the focused lyrics/notes editor enough height so the active line
    // and caret remain clearly visible above the keyboard.
    if (safeWorkspace < 220f) {
        // Very tight vertical viewport (e.g., folded phone landscape + keyboard):
        // switch to compact dedicated editor occupying the workspace beneath Transport.
        return LyricsDockLayout(
            dockHeightDp = safeWorkspace,
            showArrangement = false,
            compactEditor = true,
            hideSecondaryChrome = true,
        )
    }
    // Shrink arrangement viewport to a compact strip while expanding the dock cleanly.
    val minArrangement = 72f
    val maxDock = (safeWorkspace - minArrangement - 6f).coerceAtLeast(130f)
    val desiredDock = maxOf(savedDockHeightDp, safeWorkspace * 0.62f)
    val dockH = desiredDock.coerceIn(130f, maxDock)
    return LyricsDockLayout(
        dockHeightDp = dockH,
        showArrangement = true,
        compactEditor = dockH < 170f,
        hideSecondaryChrome = true,
    )
}

internal fun formatLyricStamp(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val mins = totalSec / 60L
    val secs = totalSec % 60L
    val tenths = ((ms % 1000L) / 100L).coerceIn(0L, 9L)
    return "%02d:%02d.%d".format(Locale.US, mins, secs, tenths)
}

/** Returns the index of the latest lyric line whose timestamp <= [playheadMs], or -1. */
internal fun activeLyricIndex(lines: List<LyricLine>, playheadMs: Long): Int {
    var bestIdx = -1
    var bestMs = -1L
    for (i in lines.indices) {
        val ts = lines[i].timestampMs ?: continue
        if (ts <= playheadMs && ts >= bestMs) {
            bestMs = ts
            bestIdx = i
        }
    }
    return bestIdx
}

/** Parses multiline pasted lyrics into structured lines, auto-detecting `[Section]` headers. */
internal fun parseBulkLyrics(raw: String, existing: List<LyricLine>): List<LyricLine> {
    val rows = raw.lines()
    var nextId = (existing.maxOfOrNull { it.id } ?: 0) + 1
    return rows.mapIndexed { idx, text ->
        val trimmed = text.trim()
        val isSec = trimmed.startsWith("[") && trimmed.endsWith("]") && trimmed.length >= 3
        val prev = existing.getOrNull(idx)
        LyricLine(
            id = prev?.id ?: nextId++,
            text = text,
            timestampMs = prev?.timestampMs,
            isSection = isSec,
        )
    }
}

@Composable
internal fun LyricsNotesDock(
    controller: SongController,
    ui: SongUi,
    tl: TimelineState,
    imeVisible: Boolean = false,
    compactEditor: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val song = controller.song
    val songNotes = song.songNotes
    val sr = song.sampleRate.coerceAtLeast(1)
    var tabName by rememberSaveable(controller.projectDir.absolutePath) { mutableStateOf(LyricsDockTab.Lyrics.name) }
    val tab = remember(tabName) { runCatching { LyricsDockTab.valueOf(tabName) }.getOrDefault(LyricsDockTab.Lyrics) }
    var performanceMode by rememberSaveable(controller.projectDir.absolutePath) { mutableStateOf(false) }
    var syncScroll by rememberSaveable(controller.projectDir.absolutePath) { mutableStateOf(true) }
    var bulkEdit by rememberSaveable(controller.projectDir.absolutePath) { mutableStateOf(false) }
    var selectedLineId by rememberSaveable(controller.projectDir.absolutePath) { mutableStateOf<Int?>(null) }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current

    val playheadMs = (controller.playheadFrame * 1000L) / sr
    val activeIdx = remember(songNotes.lyrics, playheadMs) { activeLyricIndex(songNotes.lyrics, playheadMs) }
    val rolling = controller.status.transport != TRANSPORT_STOPPED

    LaunchedEffect(activeIdx, syncScroll, rolling, tab, imeVisible) {
        if (syncScroll && !imeVisible && tab == LyricsDockTab.Lyrics && activeIdx >= 0 && rolling) {
            val target = (activeIdx - 1).coerceAtLeast(0)
            listState.animateScrollToItem(target)
        }
    }

    // Keep the selected lyric line scrolled into view whenever the keyboard opens or selection changes.
    LaunchedEffect(imeVisible, selectedLineId, tab, bulkEdit) {
        if (imeVisible && tab == LyricsDockTab.Lyrics && !bulkEdit && selectedLineId != null) {
            val idx = songNotes.lyrics.indexOfFirst { it.id == selectedLineId }
            if (idx >= 0) listState.animateScrollToItem(idx)
        }
    }

    fun updateNotes(transform: (SongNotes) -> SongNotes) {
        controller.updateSongNotes(transform(controller.song.songNotes))
    }

    fun nextLineId(lines: List<LyricLine>): Int = (lines.maxOfOrNull { it.id } ?: 0) + 1

    fun addLine(section: Boolean, initialText: String = "") {
        updateNotes { sn ->
            val id = nextLineId(sn.lyrics)
            selectedLineId = id
            val label = if (section && initialText.isEmpty()) "[Verse ${sn.lyrics.count { it.isSection } + 1}]" else initialText
            sn.copy(lyrics = sn.lyrics + LyricLine(id = id, text = label, isSection = section))
        }
        val target = controller.song.songNotes.lyrics.lastIndex.coerceAtLeast(0)
        scope.launch { listState.animateScrollToItem(target) }
    }

    fun stampCurrentLine() {
        val stampMs = (controller.playheadFrame * 1000L) / sr
        updateNotes { sn ->
            if (sn.lyrics.isEmpty()) {
                val id = 1
                selectedLineId = id
                sn.copy(lyrics = listOf(LyricLine(id = id, text = "", timestampMs = stampMs)))
            } else {
                val targetIdx = sn.lyrics.indexOfFirst { it.id == selectedLineId }
                    .takeIf { it >= 0 }
                    ?: sn.lyrics.indexOfFirst { !it.isSection && it.timestampMs == null }
                        .takeIf { it >= 0 }
                    ?: 0
                val updated = sn.lyrics.mapIndexed { i, line ->
                    if (i == targetIdx) line.copy(timestampMs = stampMs) else line
                }
                val nextIdx = (targetIdx + 1).takeIf { it < updated.size }
                selectedLineId = nextIdx?.let { updated[it].id } ?: updated[targetIdx].id
                sn.copy(lyrics = updated)
            }
        }
    }

    // No nested .imePadding() here: SongScreen handles WindowInsets.ime once at workspace root.
    BoxWithConstraints(
        modifier
            .fillMaxWidth()
            .background(Colors.panel),
    ) {
        val tight = compactEditor || maxHeight < 155.dp
        val headerH = if (tight) 26.dp else 30.dp
        val btnH = if (tight) 20.dp else 22.dp

        Column(Modifier.fillMaxSize()) {
            // Compact workstation header strip
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(headerH)
                    .background(Colors.surface)
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                AppButton(
                    "Lyrics",
                    onClick = { tabName = LyricsDockTab.Lyrics.name },
                    filled = tab == LyricsDockTab.Lyrics,
                    accent = if (tab == LyricsDockTab.Lyrics) Colors.accent else Colors.dim,
                    height = btnH,
                    fontSize = 10.sp,
                    padding = 8.dp,
                )
                AppButton(
                    "Notes",
                    onClick = { tabName = LyricsDockTab.Notes.name },
                    filled = tab == LyricsDockTab.Notes,
                    accent = if (tab == LyricsDockTab.Notes) Colors.accent else Colors.dim,
                    height = btnH,
                    fontSize = 10.sp,
                    padding = 8.dp,
                )

                Box(Modifier.width(1.dp).height(14.dp).background(Colors.line))

                if (tab == LyricsDockTab.Lyrics) {
                    if (!tight) {
                        AppButton(
                            if (performanceMode) "Perform ON" else "Perform",
                            onClick = { performanceMode = !performanceMode; if (performanceMode) bulkEdit = false },
                            filled = performanceMode,
                            accent = if (performanceMode) Colors.green else Colors.dim,
                            height = btnH,
                            fontSize = 10.sp,
                            padding = 7.dp,
                        )
                        AppButton(
                            if (syncScroll) "Sync ON" else "Sync",
                            onClick = { syncScroll = !syncScroll },
                            filled = syncScroll,
                            accent = if (syncScroll) Colors.accent else Colors.dim,
                            height = btnH,
                            fontSize = 10.sp,
                            padding = 7.dp,
                        )
                    }
                    AppButton(
                        "Stamp ${formatLyricStamp(playheadMs)}",
                        onClick = ::stampCurrentLine,
                        accent = Colors.warn,
                        height = btnH,
                        fontSize = 10.sp,
                        padding = 7.dp,
                    )
                    if (!performanceMode) {
                        AppButton("+ Line", onClick = { bulkEdit = false; addLine(false) }, height = btnH, fontSize = 10.sp, padding = 6.dp)
                        AppButton("+ Section", onClick = { bulkEdit = false; addLine(true) }, height = btnH, fontSize = 10.sp, padding = 6.dp)
                        AppButton(
                            if (bulkEdit) "Lines View" else "Bulk Edit",
                            onClick = { bulkEdit = !bulkEdit },
                            filled = bulkEdit,
                            accent = if (bulkEdit) Colors.accent else Colors.dim,
                            height = btnH,
                            fontSize = 10.sp,
                            padding = 6.dp,
                        )
                    }
                }

                if (!tight) {
                    Box(Modifier.width(1.dp).height(14.dp).background(Colors.line))
                    AppButton(
                        "A−",
                        onClick = { updateNotes { it.copy(fontSizeSp = (it.fontSizeSp - 2).coerceAtLeast(11)) } },
                        height = btnH,
                        fontSize = 10.sp,
                        padding = 6.dp,
                    )
                    Text("${songNotes.fontSizeSp}sp", style = MonoDimStyle.copy(fontSize = 9.5.sp))
                    AppButton(
                        "A+",
                        onClick = { updateNotes { it.copy(fontSizeSp = (it.fontSizeSp + 2).coerceAtMost(28)) } },
                        height = btnH,
                        fontSize = 10.sp,
                        padding = 6.dp,
                    )
                }

                Spacer(Modifier.width(4.dp))
                if (imeVisible) {
                    AppButton(
                        "Done",
                        onClick = {
                            focusManager.clearFocus()
                            keyboard?.hide()
                        },
                        accent = Colors.accent,
                        filled = true,
                        height = btnH,
                        fontSize = 10.sp,
                        padding = 8.dp,
                    )
                }
                AppButton(
                    "Hide",
                    onClick = {
                        focusManager.clearFocus()
                        keyboard?.hide()
                        ui.showLyricsDock = false
                    },
                    accent = Colors.dim,
                    height = btnH,
                    fontSize = 10.sp,
                    padding = 7.dp,
                )
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(Colors.line))

            // Main dock body (independent scrolling from arrangement tracks)
            when (tab) {
                LyricsDockTab.Lyrics -> {
                    if (bulkEdit && !performanceMode) {
                        val joined = remember(songNotes.lyrics) {
                            songNotes.lyrics.joinToString("\n") { it.text }
                        }
                        var bulkField by remember(controller.projectDir.absolutePath) {
                            mutableStateOf(TextFieldValue(joined, TextRange(joined.length)))
                        }
                        LaunchedEffect(joined) {
                            if (bulkField.text != joined) {
                                val sel = bulkField.selection
                                val s = sel.start.coerceIn(0, joined.length)
                                val e = sel.end.coerceIn(0, joined.length)
                                bulkField = TextFieldValue(joined, TextRange(s, e))
                            }
                        }
                        val bulkScroll = rememberScrollState()
                        var bulkLayout by remember { mutableStateOf<TextLayoutResult?>(null) }
                        LaunchedEffect(bulkField.text, bulkField.selection, imeVisible) {
                            val layout = bulkLayout ?: return@LaunchedEffect
                            val offset = bulkField.selection.end.coerceIn(0, bulkField.text.length)
                            val rect = layout.getCursorRect(offset)
                            val target = (rect.top - 36f).roundToInt().coerceAtLeast(0)
                            if (rect.bottom > bulkScroll.value + bulkScroll.viewportSize - 16 || rect.top < bulkScroll.value) {
                                bulkScroll.animateScrollTo(target.coerceAtMost(bulkScroll.maxValue))
                            }
                        }
                        Column(
                            Modifier.fillMaxSize().padding(if (tight) 4.dp else 8.dp),
                            verticalArrangement = Arrangement.spacedBy(if (tight) 3.dp else 6.dp),
                        ) {
                            if (!tight) {
                                Text(
                                    "Paste or edit full lyrics below. Lines in [Brackets] become section headings.",
                                    style = DimStyle.copy(fontSize = 10.5.sp),
                                )
                            }
                            Box(
                                Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(Colors.well)
                                    .border(1.dp, Colors.lineHi, RoundedCornerShape(4.dp))
                                    .verticalScroll(bulkScroll)
                                    .padding(if (tight) 6.dp else 10.dp),
                            ) {
                                BasicTextField(
                                    value = bulkField,
                                    onValueChange = { next ->
                                        bulkField = next
                                        updateNotes { sn -> sn.copy(lyrics = parseBulkLyrics(next.text, sn.lyrics)) }
                                    },
                                    onTextLayout = { bulkLayout = it },
                                    textStyle = BodyStyle.copy(
                                        fontSize = songNotes.fontSizeSp.sp,
                                        lineHeight = (songNotes.fontSizeSp * 1.42f).sp,
                                        color = Colors.text,
                                    ),
                                    cursorBrush = SolidColor(Colors.accent),
                                    modifier = Modifier.fillMaxWidth().heightIn(min = if (tight) 72.dp else 120.dp),
                                    decorationBox = { inner ->
                                        if (bulkField.text.isEmpty()) Text("[Verse 1]\nType or paste lyrics here…", style = DimStyle)
                                        inner()
                                    },
                                )
                            }
                        }
                    } else if (songNotes.lyrics.isEmpty()) {
                        Box(Modifier.fillMaxSize().padding(if (tight) 8.dp else 14.dp), contentAlignment = Alignment.Center) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("No lyrics for this project yet.", style = DimStyle)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    AppButton("+ Add Section", onClick = { addLine(true, "[Verse 1]") }, accent = Colors.accent, filled = true)
                                    AppButton("+ Add Lyric Line", onClick = { addLine(false) })
                                    AppButton("Paste Lyrics", onClick = { bulkEdit = true })
                                }
                            }
                        }
                    } else {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxSize().padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            itemsIndexed(songNotes.lyrics, key = { _, line -> line.id }) { idx, line ->
                                val isActive = idx == activeIdx
                                val isSelected = line.id == selectedLineId
                                val rowBg = when {
                                    isActive -> Colors.accentFill
                                    line.isSection -> Colors.surface
                                    isSelected && !performanceMode -> Colors.raised
                                    else -> Colors.bg.copy(alpha = 0.45f)
                                }
                                val rowBorder = when {
                                    isActive -> Colors.accent
                                    isSelected && !performanceMode -> Colors.lineHi
                                    else -> Colors.line.copy(alpha = 0.6f)
                                }
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(4.dp))
                                        .background(rowBg)
                                        .border(1.dp, rowBorder, RoundedCornerShape(4.dp))
                                        .clickable {
                                            selectedLineId = line.id
                                            if (performanceMode && line.timestampMs != null && !controller.status.recording && !controller.status.recPending) {
                                                val target = (line.timestampMs * sr) / 1000L
                                                controller.seek(target, updateReturnPoint = true)
                                                tl.showFrame(target)
                                            }
                                        }
                                        .padding(horizontal = 8.dp, vertical = if (performanceMode) 7.dp else if (tight) 4.dp else 5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    val ts = line.timestampMs
                                    Box(
                                        Modifier
                                            .clip(RoundedCornerShape(3.dp))
                                            .background(if (ts != null) Colors.well else Colors.surface)
                                            .border(1.dp, if (isActive) Colors.accent else Colors.line, RoundedCornerShape(3.dp))
                                            .clickable(
                                                onClickLabel = if (ts != null) "Seek to ${formatLyricStamp(ts)}" else "Stamp current time",
                                            ) {
                                                if (ts != null) {
                                                    if (!controller.status.recording && !controller.status.recPending) {
                                                        val target = (ts * sr) / 1000L
                                                        controller.seek(target, updateReturnPoint = true)
                                                        tl.showFrame(target)
                                                    }
                                                } else if (!performanceMode) {
                                                    val stamp = (controller.playheadFrame * 1000L) / sr
                                                    updateNotes { sn ->
                                                        sn.copy(lyrics = sn.lyrics.map { if (it.id == line.id) it.copy(timestampMs = stamp) else it })
                                                    }
                                                }
                                            }
                                            .padding(horizontal = 6.dp, vertical = 3.dp),
                                    ) {
                                        Text(
                                            if (ts != null) formatLyricStamp(ts) else if (performanceMode) "—" else "+0:00",
                                            style = MonoStyle.copy(
                                                fontSize = 10.sp,
                                                color = if (isActive) Colors.accent else if (ts != null) Colors.text else Colors.muted,
                                            ),
                                        )
                                    }

                                    if (performanceMode) {
                                        Text(
                                            line.text.ifBlank { " " },
                                            style = (if (line.isSection) LabelStyle else BodyStyle).copy(
                                                fontSize = if (line.isSection) (songNotes.fontSizeSp - 2).coerceAtLeast(10).sp else songNotes.fontSizeSp.sp,
                                                lineHeight = (songNotes.fontSizeSp * 1.4f).sp,
                                                fontWeight = if (line.isSection || isActive) FontWeight.Bold else FontWeight.Normal,
                                                color = when {
                                                    line.isSection -> Colors.accent
                                                    isActive -> Colors.text
                                                    else -> Colors.text.copy(alpha = 0.85f)
                                                },
                                            ),
                                            modifier = Modifier.weight(1f),
                                        )
                                    } else {
                                        var lineField by remember(line.id) {
                                            mutableStateOf(TextFieldValue(line.text, TextRange(line.text.length)))
                                        }
                                        LaunchedEffect(line.text) {
                                            if (lineField.text != line.text) {
                                                val s = lineField.selection.start.coerceIn(0, line.text.length)
                                                val e = lineField.selection.end.coerceIn(0, line.text.length)
                                                lineField = TextFieldValue(line.text, TextRange(s, e))
                                            }
                                        }
                                        BasicTextField(
                                            value = lineField,
                                            onValueChange = { next ->
                                                lineField = next
                                                selectedLineId = line.id
                                                updateNotes { sn ->
                                                    sn.copy(lyrics = sn.lyrics.map { if (it.id == line.id) it.copy(text = next.text) else it })
                                                }
                                            },
                                            textStyle = (if (line.isSection) NameStyle else BodyStyle).copy(
                                                fontSize = songNotes.fontSizeSp.sp,
                                                lineHeight = (songNotes.fontSizeSp * 1.35f).sp,
                                                color = if (line.isSection) Colors.accent else Colors.text,
                                            ),
                                            cursorBrush = SolidColor(Colors.accent),
                                            modifier = Modifier
                                                .weight(1f)
                                                .onFocusChanged { state ->
                                                    if (state.isFocused) {
                                                        selectedLineId = line.id
                                                        scope.launch { listState.animateScrollToItem(idx) }
                                                    }
                                                },
                                            decorationBox = { inner ->
                                                if (lineField.text.isEmpty()) {
                                                    Text(
                                                        if (line.isSection) "[Section heading]" else "Lyric line…",
                                                        style = DimStyle.copy(fontSize = songNotes.fontSizeSp.sp),
                                                    )
                                                }
                                                inner()
                                            },
                                        )
                                        Text(
                                            if (line.isSection) "SEC" else "L",
                                            style = MonoDimStyle.copy(
                                                fontSize = 9.sp,
                                                color = if (line.isSection) Colors.accent else Colors.muted,
                                            ),
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(2.dp))
                                                .background(Colors.well)
                                                .clickable(onClickLabel = "Toggle section heading") {
                                                    updateNotes { sn ->
                                                        sn.copy(lyrics = sn.lyrics.map {
                                                            if (it.id == line.id) it.copy(isSection = !it.isSection) else it
                                                        })
                                                    }
                                                }
                                                .padding(horizontal = 4.dp, vertical = 2.dp),
                                        )
                                        if (ts != null) {
                                            Text(
                                                "⊘",
                                                style = MonoDimStyle.copy(fontSize = 11.sp),
                                                modifier = Modifier
                                                    .clickable(onClickLabel = "Clear timestamp") {
                                                        updateNotes { sn ->
                                                            sn.copy(lyrics = sn.lyrics.map {
                                                                if (it.id == line.id) it.copy(timestampMs = null) else it
                                                            })
                                                        }
                                                    }
                                                    .padding(horizontal = 2.dp),
                                            )
                                        }
                                        Text(
                                            "×",
                                            style = MonoStyle.copy(fontSize = 12.sp, color = Colors.red),
                                            modifier = Modifier
                                                .clickable(onClickLabel = "Delete line") {
                                                    updateNotes { sn -> sn.copy(lyrics = sn.lyrics.filterNot { it.id == line.id }) }
                                                }
                                                .padding(horizontal = 3.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                LyricsDockTab.Notes -> {
                    var notesField by remember(controller.projectDir.absolutePath) {
                        mutableStateOf(TextFieldValue(songNotes.notes, TextRange(songNotes.notes.length)))
                    }
                    LaunchedEffect(songNotes.notes) {
                        if (notesField.text != songNotes.notes) {
                            val s = notesField.selection.start.coerceIn(0, songNotes.notes.length)
                            val e = notesField.selection.end.coerceIn(0, songNotes.notes.length)
                            notesField = TextFieldValue(songNotes.notes, TextRange(s, e))
                        }
                    }
                    val notesScroll = rememberScrollState()
                    var notesLayout by remember { mutableStateOf<TextLayoutResult?>(null) }
                    LaunchedEffect(notesField.text, notesField.selection, imeVisible) {
                        val layout = notesLayout ?: return@LaunchedEffect
                        val offset = notesField.selection.end.coerceIn(0, notesField.text.length)
                        val rect = layout.getCursorRect(offset)
                        val target = (rect.top - 36f).roundToInt().coerceAtLeast(0)
                        if (rect.bottom > notesScroll.value + notesScroll.viewportSize - 16 || rect.top < notesScroll.value) {
                            notesScroll.animateScrollTo(target.coerceAtMost(notesScroll.maxValue))
                        }
                    }
                    Box(
                        Modifier
                            .fillMaxSize()
                            .padding(if (tight) 4.dp else 8.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(Colors.well)
                            .border(1.dp, Colors.lineHi, RoundedCornerShape(4.dp))
                            .verticalScroll(notesScroll)
                            .padding(if (tight) 6.dp else 10.dp),
                    ) {
                        BasicTextField(
                            value = notesField,
                            onValueChange = { next ->
                                notesField = next
                                updateNotes { it.copy(notes = next.text) }
                            },
                            onTextLayout = { notesLayout = it },
                            textStyle = BodyStyle.copy(
                                fontSize = songNotes.fontSizeSp.sp,
                                lineHeight = (songNotes.fontSizeSp * 1.42f).sp,
                                color = Colors.text,
                            ),
                            cursorBrush = SolidColor(Colors.accent),
                            modifier = Modifier.fillMaxWidth().heightIn(min = if (tight) 72.dp else 120.dp),
                            decorationBox = { inner ->
                                if (notesField.text.isEmpty()) {
                                    Text(
                                        "Project notes — mic chain, key/BPM ideas, vocal comp reminders, mix references…",
                                        style = DimStyle.copy(fontSize = songNotes.fontSizeSp.sp),
                                    )
                                }
                                inner()
                            },
                        )
                    }
                }
            }
        }
    }
}
