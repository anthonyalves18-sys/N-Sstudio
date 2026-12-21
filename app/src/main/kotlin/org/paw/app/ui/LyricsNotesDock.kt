package org.paw.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import org.paw.app.SongController
import org.paw.app.TRANSPORT_STOPPED
import org.paw.app.model.LyricLine
import org.paw.app.model.SongNotes

// Dockable, collapsible Lyrics & Notes workspace mounted beneath the
// arrangement tracks. Opening it resizes the arrangement viewport rather than
// covering tracks, and it remains fully usable during recording and playback.

private enum class LyricsDockTab { Lyrics, Notes }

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
    modifier: Modifier = Modifier,
) {
    val song = controller.song
    val songNotes = song.songNotes
    val sr = song.sampleRate.coerceAtLeast(1)
    var tab by remember(controller) { mutableStateOf(LyricsDockTab.Lyrics) }
    var performanceMode by remember(controller) { mutableStateOf(false) }
    var syncScroll by remember(controller) { mutableStateOf(true) }
    var bulkEdit by remember(controller) { mutableStateOf(false) }
    var selectedLineId by remember(controller) { mutableStateOf<Int?>(null) }
    val listState = rememberLazyListState()

    val playheadMs = (controller.playheadFrame * 1000L) / sr
    val activeIdx = remember(songNotes.lyrics, playheadMs) { activeLyricIndex(songNotes.lyrics, playheadMs) }
    val rolling = controller.status.transport != TRANSPORT_STOPPED

    LaunchedEffect(activeIdx, syncScroll, rolling, tab) {
        if (syncScroll && tab == LyricsDockTab.Lyrics && activeIdx >= 0 && rolling) {
            val target = (activeIdx - 1).coerceAtLeast(0)
            listState.animateScrollToItem(target)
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
                // Advance selection to the next lyric line for fast real-time timestamp tapping
                val nextIdx = (targetIdx + 1).takeIf { it < updated.size }
                selectedLineId = nextIdx?.let { updated[it].id } ?: updated[targetIdx].id
                sn.copy(lyrics = updated)
            }
        }
    }

    Column(
        modifier
            .fillMaxWidth()
            .background(Colors.panel)
            .imePadding(),
    ) {
        // Compact workstation header strip
        Row(
            Modifier
                .fillMaxWidth()
                .height(30.dp)
                .background(Colors.surface)
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            // Tabs
            AppButton(
                "Lyrics",
                onClick = { tab = LyricsDockTab.Lyrics },
                filled = tab == LyricsDockTab.Lyrics,
                accent = if (tab == LyricsDockTab.Lyrics) Colors.accent else Colors.dim,
                height = 22.dp,
                fontSize = 10.sp,
                padding = 8.dp,
            )
            AppButton(
                "Notes",
                onClick = { tab = LyricsDockTab.Notes },
                filled = tab == LyricsDockTab.Notes,
                accent = if (tab == LyricsDockTab.Notes) Colors.accent else Colors.dim,
                height = 22.dp,
                fontSize = 10.sp,
                padding = 8.dp,
            )

            Box(Modifier.width(1.dp).height(16.dp).background(Colors.line))

            if (tab == LyricsDockTab.Lyrics) {
                AppButton(
                    if (performanceMode) "Perform ON" else "Perform",
                    onClick = { performanceMode = !performanceMode; if (performanceMode) bulkEdit = false },
                    filled = performanceMode,
                    accent = if (performanceMode) Colors.green else Colors.dim,
                    height = 22.dp,
                    fontSize = 10.sp,
                    padding = 7.dp,
                )
                AppButton(
                    if (syncScroll) "Sync ON" else "Sync",
                    onClick = { syncScroll = !syncScroll },
                    filled = syncScroll,
                    accent = if (syncScroll) Colors.accent else Colors.dim,
                    height = 22.dp,
                    fontSize = 10.sp,
                    padding = 7.dp,
                )
                AppButton(
                    "Stamp ${formatLyricStamp(playheadMs)}",
                    onClick = ::stampCurrentLine,
                    accent = Colors.warn,
                    height = 22.dp,
                    fontSize = 10.sp,
                    padding = 7.dp,
                )
                if (!performanceMode) {
                    AppButton("+ Line", onClick = { bulkEdit = false; addLine(false) }, height = 22.dp, fontSize = 10.sp, padding = 6.dp)
                    AppButton("+ Section", onClick = { bulkEdit = false; addLine(true) }, height = 22.dp, fontSize = 10.sp, padding = 6.dp)
                    AppButton(
                        if (bulkEdit) "Lines View" else "Bulk Edit",
                        onClick = { bulkEdit = !bulkEdit },
                        filled = bulkEdit,
                        accent = if (bulkEdit) Colors.accent else Colors.dim,
                        height = 22.dp,
                        fontSize = 10.sp,
                        padding = 6.dp,
                    )
                }
            }

            Box(Modifier.width(1.dp).height(16.dp).background(Colors.line))

            // Font size adjustment
            AppButton(
                "A−",
                onClick = { updateNotes { it.copy(fontSizeSp = (it.fontSizeSp - 2).coerceAtLeast(11)) } },
                height = 22.dp,
                fontSize = 10.sp,
                padding = 6.dp,
            )
            Text("${songNotes.fontSizeSp}sp", style = MonoDimStyle.copy(fontSize = 9.5.sp))
            AppButton(
                "A+",
                onClick = { updateNotes { it.copy(fontSizeSp = (it.fontSizeSp + 2).coerceAtMost(28)) } },
                height = 22.dp,
                fontSize = 10.sp,
                padding = 6.dp,
            )

            Spacer(Modifier.width(4.dp))
            AppButton("Hide", onClick = { ui.showLyricsDock = false }, accent = Colors.dim, height = 22.dp, fontSize = 10.sp, padding = 7.dp)
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(Colors.line))

        // Main dock body (independent scrolling from arrangement tracks)
        when (tab) {
            LyricsDockTab.Lyrics -> {
                if (bulkEdit && !performanceMode) {
                    var bulkText by remember(songNotes.lyrics.size) {
                        mutableStateOf(songNotes.lyrics.joinToString("\n") { it.text })
                    }
                    Column(Modifier.fillMaxSize().padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            "Paste or edit full lyrics below. Lines in [Brackets] become section headings.",
                            style = DimStyle.copy(fontSize = 10.5.sp),
                        )
                        Box(
                            Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(4.dp))
                                .background(Colors.well)
                                .border(1.dp, Colors.lineHi, RoundedCornerShape(4.dp))
                                .verticalScroll(rememberScrollState())
                                .padding(10.dp),
                        ) {
                            BasicTextField(
                                value = bulkText,
                                onValueChange = { next ->
                                    bulkText = next
                                    updateNotes { sn -> sn.copy(lyrics = parseBulkLyrics(next, sn.lyrics)) }
                                },
                                textStyle = BodyStyle.copy(
                                    fontSize = songNotes.fontSizeSp.sp,
                                    lineHeight = (songNotes.fontSizeSp * 1.42f).sp,
                                    color = Colors.text,
                                ),
                                cursorBrush = SolidColor(Colors.accent),
                                modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp),
                                decorationBox = { inner ->
                                    if (bulkText.isEmpty()) Text("[Verse 1]\nType or paste lyrics here…", style = DimStyle)
                                    inner()
                                },
                            )
                        }
                    }
                } else if (songNotes.lyrics.isEmpty()) {
                    Box(Modifier.fillMaxSize().padding(14.dp), contentAlignment = Alignment.Center) {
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
                                    .padding(horizontal = 8.dp, vertical = if (performanceMode) 7.dp else 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                // Timestamp badge (tap to seek if set, or capture current time in edit mode)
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
                                    BasicTextField(
                                        value = line.text,
                                        onValueChange = { txt ->
                                            selectedLineId = line.id
                                            updateNotes { sn ->
                                                sn.copy(lyrics = sn.lyrics.map { if (it.id == line.id) it.copy(text = txt) else it })
                                            }
                                        },
                                        textStyle = (if (line.isSection) NameStyle else BodyStyle).copy(
                                            fontSize = songNotes.fontSizeSp.sp,
                                            lineHeight = (songNotes.fontSizeSp * 1.35f).sp,
                                            color = if (line.isSection) Colors.accent else Colors.text,
                                        ),
                                        cursorBrush = SolidColor(Colors.accent),
                                        modifier = Modifier.weight(1f),
                                        decorationBox = { inner ->
                                            if (line.text.isEmpty()) {
                                                Text(
                                                    if (line.isSection) "[Section heading]" else "Lyric line…",
                                                    style = DimStyle.copy(fontSize = songNotes.fontSizeSp.sp),
                                                )
                                            }
                                            inner()
                                        },
                                    )
                                    // Section heading toggle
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
                Box(
                    Modifier
                        .fillMaxSize()
                        .padding(8.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(Colors.well)
                        .border(1.dp, Colors.lineHi, RoundedCornerShape(4.dp))
                        .verticalScroll(rememberScrollState())
                        .padding(10.dp),
                ) {
                    BasicTextField(
                        value = songNotes.notes,
                        onValueChange = { txt -> updateNotes { it.copy(notes = txt) } },
                        textStyle = BodyStyle.copy(
                            fontSize = songNotes.fontSizeSp.sp,
                            lineHeight = (songNotes.fontSizeSp * 1.42f).sp,
                            color = Colors.text,
                        ),
                        cursorBrush = SolidColor(Colors.accent),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp),
                        decorationBox = { inner ->
                            if (songNotes.notes.isEmpty()) {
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
