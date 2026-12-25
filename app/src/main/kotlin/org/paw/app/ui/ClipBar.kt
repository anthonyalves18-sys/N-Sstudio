package org.paw.app.ui
import org.paw.app.R

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.paw.app.SongController
import org.paw.app.model.Clip
import org.paw.app.model.MIN_CLIP_FRAMES
import org.paw.app.model.Track
import org.paw.app.model.barBeatAt
import org.paw.app.model.snapFrame

// Actions for the selected clip, over the transport while a clip is selected.
// Every action is on show at once: one row when the window is wide, two on a
// phone held upright. The pattern list and the takes under a clip swap into
// the same place instead of opening anything over the song.

private enum class ClipPage { Main, Patterns, Takes }

/** Narrower than this, the actions take two rows. */
private val ONE_ROW_W = 600.dp

@Composable
internal fun ClipBar(
    controller: SongController,
    ui: SongUi,
    tl: TimelineState,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    val sel = controller.selectedClip ?: return
    val (trackId, clipId) = sel
    val song = controller.song
    val track = song.track(trackId) ?: return
    val clip = track.clips.find { it.id == clipId } ?: return
    var page by remember(sel) { mutableStateOf(ClipPage.Main) }
    val rowH = 30.dp
    if (ui.gainEditor == sel) ClipGainEditor(controller, ui, trackId, clip)

    BoxWithConstraints(
        modifier
            .background(Colors.surface)
            .drawBehind { drawLine(Colors.accent.copy(alpha = 0.65f), Offset(0f, 0f), Offset(size.width, 0f), 1.dp.toPx()) },
    ) {
        val oneRow = maxWidth >= ONE_ROW_W
        when (page) {
            ClipPage.Main -> {
                val first: @Composable RowScope.() -> Unit = {
                    IconButton(CloseGlyph, onClick = { controller.selectedClip = null }, tint = Colors.dim)
                    if (oneRow) {
                        val b0 = song.barBeatAt(clip.start)
                        val b1 = song.barBeatAt(clip.end)
                        Text(
                            "${track.name} · ${b0.bar}.${b0.beat}–${b1.bar}.${b1.beat}",
                            style = MonoStyle.copy(color = Colors.accent, fontSize = 11.sp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f).padding(horizontal = 4.dp),
                        )
                    }
                    if (clip.isPattern) PatternMain(controller, ui, track, clip) { page = it }
                    else EditActions(controller, ui, track, clip)
                }
                val second: @Composable RowScope.() -> Unit = {
                    if (clip.isPattern) EditActions(controller, ui, track, clip)
                    else {
                        AppButton(
                            "Analyze",
                            accent = Colors.accent,
                            height = 24.dp,
                            fontSize = 10.sp,
                            padding = 8.dp,
                            onClick = {
                                val label = clip.take.substringAfterLast('/').removePrefix("import_").removeSuffix(".wav")
                                controller.analyzeAudioTake(clip.take, label, clip.srcStart, clip.length)
                            },
                        )
                        AppButton(
                            "Sample to kit",
                            accent = Colors.accent,
                            height = 24.dp,
                            fontSize = 10.sp,
                            padding = 8.dp,
                            onClick = { ui.open(SongPanel.SampleToKit(track.id, clip.id)) },
                        )
                        AppButton(
                            "Vocal Haze",
                            accent = Colors.accent,
                            height = 24.dp,
                            fontSize = 10.sp,
                            padding = 8.dp,
                            onClick = { controller.assignClipToVocalHaze(track.id, clip.id) },
                        )
                        AppButton(
                            "Rev Pad B7",
                            accent = Colors.accent,
                            height = 24.dp,
                            fontSize = 10.sp,
                            padding = 8.dp,
                            onClick = { controller.assignClipToPad(track.id, clip.id, padSlot = 14, reverse = true) },
                        )
                    }
                    PlaceActions(controller, track, clip) { page = it }
                }
                if (oneRow) {
                    BarRow(rowH) { first(); second() }
                } else {
                    Column(Modifier.padding(bottom = 2.dp)) {
                        BarRow(rowH, content = first)
                        BarRow(rowH, content = second)
                    }
                }
            }
            ClipPage.Patterns -> PatternsPage(controller, track, clip, rowH) { page = it }
            ClipPage.Takes -> TakesPage(controller, ui, track, clip, compact, rowH) { page = it }
        }
    }
}

/** Split, Duplicate and Delete. */
@Composable
private fun RowScope.EditActions(controller: SongController, ui: SongUi, track: Track, clip: Clip) {
    if (!clip.isPattern) {
        val sel = track.id to clip.id
        val selecting = ui.gainSelecting == sel
        KeyCap(if (selecting) "Drag word…" else clip.gainDb.fixed(1) + " dB", selecting) {
            ui.gainSpan = null
            ui.gainSelecting = null
            ui.gainEditor = sel
        }
    }
    val at = controller.song.snapFrame(controller.playheadFrame, ui.snap)
    Tool(
        R.drawable.lc_scissors, "Split at playhead", ink = Colors.text, size = 24.dp,
        enabled = at > clip.start + MIN_CLIP_FRAMES && at < clip.end - MIN_CLIP_FRAMES,
    ) {
        controller.splitClip(track.id, clip.id, at)
    }
    Tool(R.drawable.lc_copy, "Duplicate", ink = Colors.text, size = 24.dp) { controller.duplicateClip(track.id, clip.id) }
    Tool(R.drawable.lc_trash, "Delete clip", ink = Colors.red, size = 24.dp) { controller.deleteClip(track.id, clip.id) }
}

/** Loop over the clip, move it a track up or down, and the takes under it. */
@Composable
private fun RowScope.PlaceActions(controller: SongController, track: Track, clip: Clip, go: (ClipPage) -> Unit) {
    val song = controller.song
    val idx = song.tracks.indexOfFirst { it.id == track.id }
    fun canMoveTo(i: Int) = song.tracks.getOrNull(i)?.kind == track.kind
    val under = controller.clipsUnder(track.id, clip.id)
    AppButton(
        "Loop clip",
        height = 24.dp,
        fontSize = 10.sp,
        padding = 8.dp,
        onClick = { controller.setLoopRegion(clip.start, clip.end) },
    )
    AppButton(
        "▲", enabled = canMoveTo(idx - 1), height = 24.dp, fontSize = 10.sp, padding = 0.dp,
        modifier = Modifier.width(24.dp).semantics { contentDescription = "Move up a track" },
        onClick = { controller.moveClipToTrack(track.id, clip.id, -1) },
    )
    AppButton(
        "▼", enabled = canMoveTo(idx + 1), height = 24.dp, fontSize = 10.sp, padding = 0.dp,
        modifier = Modifier.width(Dimens.touch).semantics { contentDescription = "Move down a track" },
        onClick = { controller.moveClipToTrack(track.id, clip.id, 1) })
    if (under.isNotEmpty()) {
        AppButton("Takes ${under.size}", fontSize = 12.sp, padding = 4.dp, modifier = Modifier.weight(1.2f),
            onClick = { go(ClipPage.Takes) })
    }
}

@Composable
private fun BarRow(height: Dp, content: @Composable RowScope.() -> Unit) {
    Row(
        Modifier.fillMaxWidth().height(height).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        content = content,
    )
}

@Composable
private fun PageBack(onClick: () -> Unit) {
    IconButton(ChevronLeftGlyph, onClick = onClick, tint = Colors.dim, modifier = Modifier.semantics { contentDescription = "Back" })
}

// Splits at the playhead, on the snap grid. The one control that depends on
// where the playhead is; reading it here keeps the rest of the bar off the
// transport's clock.
/** Pattern ▾, its repeats with − and +, and Edit. */
@Composable
private fun RowScope.PatternMain(
    controller: SongController,
    ui: SongUi,
    track: Track,
    clip: Clip,
    go: (ClipPage) -> Unit,
) {
    val pattern = controller.song.pattern(clip.pattern)
    AppButton(
        "${pattern?.name ?: "Pattern"} ▾",
        onClick = { go(ClipPage.Patterns) },
        accent = Colors.accent,
        modifier = Modifier.weight(1f),
        fontSize = 12.sp,
        padding = 6.dp,
    )
    val n = controller.patternRepeats(clip)
    Row(verticalAlignment = Alignment.CenterVertically) {
        AppButton("−", enabled = n > 1, onClick = { controller.setPatternRepeats(track.id, clip.id, n - 1) },
            modifier = Modifier.width(Dimens.touch), fontSize = 16.sp, padding = 0.dp)
        Text(
            "×$n",
            style = MonoStyle.copy(fontSize = 13.sp),
            maxLines = 1,
            modifier = Modifier.widthIn(min = 30.dp).padding(horizontal = 3.dp),
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
        AppButton("+", onClick = { controller.setPatternRepeats(track.id, clip.id, n + 1) },
            modifier = Modifier.width(Dimens.touch), fontSize = 16.sp, padding = 0.dp)
    }
    AppButton("Edit", onClick = { ui.openBeats(track.id, clip.pattern) }, fontSize = 12.sp, padding = 10.dp)
}

/** The track's patterns to swap in, and a fresh copy for this clip alone. */
@Composable
private fun PatternsPage(controller: SongController, track: Track, clip: Clip, rowH: Dp, go: (ClipPage) -> Unit) {
    val scroll = rememberScrollState()
    Row(
        Modifier.fillMaxWidth().height(rowH).scrollCues(scroll, vertical = false, color = Colors.panel)
            .horizontalScroll(scroll).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        PageBack { go(ClipPage.Main) }
        for (p in controller.patternsFor(track.id)) {
            val current = p.id == clip.pattern
            AppButton(
                p.name,
                filled = current,
                accent = if (current) Colors.accent else Colors.text,
                fontSize = 12.sp,
                padding = 12.dp,
                onClick = {
                    if (!current) controller.setClipPattern(track.id, clip.id, p.id)
                    go(ClipPage.Main)
                },
            )
        }
        AppButton("+ New variation", accent = Colors.accent, fontSize = 12.sp, padding = 12.dp, onClick = {
            controller.makeVariation(track.id, clip.id)
            go(ClipPage.Main)
        })
    }
}

/**
 * The older takes this clip covers, newest first. Bringing one to the top
 * selects it, so the clip it replaced is in its own list to bring back.
 */
@Composable
private fun TakesPage(
    controller: SongController,
    ui: SongUi,
    track: Track,
    clip: Clip,
    compact: Boolean,
    rowH: Dp,
    go: (ClipPage) -> Unit,
) {
    val under = controller.clipsUnder(track.id, clip.id)
    val song = controller.song
    // Where each take sits, in whatever the clock reads.
    fun at(frame: Long): String =
        if (ui.clockAsTime) formatShortTime(frame, song.sampleRate)
        else song.barBeatAt(frame).let { "${it.bar}.${it.beat}" }
    val bring: (Clip) -> Unit = { c ->
        controller.bringClipToTop(track.id, c.id)
        controller.selectedClip = track.id to c.id
    }
    if (compact) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
            BarRow(rowH) {
                PageBack { go(ClipPage.Main) }
                Text("UNDER THIS CLIP", style = LabelStyle, maxLines = 1)
            }
            for (c in under.take(4)) {
                Row(
                    Modifier.fillMaxWidth().height(rowH).padding(start = 8.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(takeLabel(c.take), style = NameStyle.copy(fontSize = 13.sp), maxLines = 1,
                            overflow = TextOverflow.Ellipsis)
                        Text(
                            "${at(c.start)} to ${at(c.end)}",
                            style = MonoDimStyle.copy(fontSize = 11.sp),
                            maxLines = 1,
                        )
                    }
                    AppButton("Bring to top", accent = Colors.accent, fontSize = 12.sp, padding = 12.dp, onClick = { bring(c) })
                }
            }
        }
    } else {
        Row(
            Modifier.fillMaxWidth().height(rowH).horizontalScroll(rememberScrollState()).padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            PageBack { go(ClipPage.Main) }
            for (c in under) {
                Text(takeLabel(c.take), style = NameStyle.copy(fontSize = 12.sp), maxLines = 1)
                Text(at(c.start), style = MonoDimStyle.copy(fontSize = 11.sp), maxLines = 1)
                AppButton("Bring to top", accent = Colors.accent, fontSize = 12.sp, padding = 10.dp, onClick = { bring(c) })
            }
        }
    }
}

private val TakeName = Regex("""take_\d{8}-(\d{2})(\d{2})(\d{2})_t(\d+)""")

/** "audio/take_20260805-141210_t1.wav" reads as "Take 14:12:10 · 1". */
internal fun takeLabel(take: String): String {
    val file = take.substringAfterLast('/').substringBeforeLast('.')
    val m = TakeName.matchEntire(file) ?: return file
    val (h, min, s, t) = m.destructured
    return "Take $h:$min:$s · $t"
}

@Composable
private fun ClipGainEditor(c: SongController, ui: SongUi, trackId: Int, clip: Clip) {
    val rate = c.song.sampleRate
    var region by remember { mutableStateOf(ui.gainSpan != null) }
    var from by remember { mutableStateOf(((ui.gainSpan?.first ?: clip.start).toDouble()/rate).fixed(6)) }
    var until by remember { mutableStateOf(((ui.gainSpan?.last ?: clip.end).toDouble()/rate).fixed(6)) }
    var level by remember(region) { mutableStateOf(if (region) "0" else clip.gainDb.fixed(3)) }
    fun close() { ui.gainSpan = null; ui.gainEditor = null; ui.gainSelecting = null }
    StudioSheet("Clip gain   /   before FX", ::close) {
        ToolStrip {
            KeyCap("Clip", !region) { region = false }
            KeyCap("Range", region) { region = true }
            KeyCap("Select on wave") {
                close()
                ui.gainSelecting = trackId to clip.id
            }
            val l = maxOf(clip.start,c.song.loopStart)
            val r = minOf(clip.end,c.song.loopEnd)
            KeyCap("Use loop", enabled = r-l >= 3) {
                from = (l.toDouble()/rate).fixed(6)
                until = (r.toDouble()/rate).fixed(6)
                region = true
            }
        }
        if (region) {
            StudioInput("Start (s)", from) { from = it }
            StudioInput("End (s)", until) { until = it }
            Text("Range offsets add to clip gain. Edges ramp over up to 5 ms.", style = DimStyle)
        }
        var keypadOpen by remember { mutableStateOf(false) }
        if (keypadOpen) {
            val initVal = parseFx(level, -36f, 18f, false) ?: if (region) 0f else clip.gainDb
            NumericParameterEditor(
                title = if (region) "Range Offset" else "Clip Gain",
                subtitle = "Pre-FX",
                initial = initVal,
                min = -36f,
                max = 18f,
                defaultValue = 0f,
                unit = "dB",
                integer = false,
                onDismiss = { keypadOpen = false },
                onApply = { db -> level = formatNumericDisplay(db, false, "dB") },
            )
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            androidx.compose.foundation.layout.Box(Modifier.weight(1f)) {
                StudioInput(if (region) "Offset (dB)" else "Gain (dB)", level) { level = it }
            }
            KeyCap("Keypad") { keypadOpen = true }
        }
        val a = from.secondsFrame(rate)
        val b = until.secondsFrame(rate)
        val db = parseFx(level,-36f,18f,false)
        val ok = a != null && b != null && a >= clip.start && b <= clip.end && b-a >= 3
        Text("−36 to +18 dB   ·   Clip " + (clip.start.toDouble()/rate).fixed(3) + " – " +
            (clip.end.toDouble()/rate).fixed(3) + " s", style = MonoDimStyle)
        ToolStrip {
            KeyCap("Apply", true, db != null && (!region || ok)) {
                if (db != null) c.gainEdit(trackId, if (region && a != null && b != null) clip.gainRegion(a,b,db) else clip.copy(gainDb = db))
                close()
            }
            KeyCap("Unity") { c.gainEdit(trackId, clip.copy(gainDb = 0f)); close() }
            KeyCap("Reset all") { c.gainEdit(trackId, clip.copy(gainDb = 0f, gainRanges = emptyList())); close() }
        }
        clip.gainRanges.forEach { r ->
            val start = clip.start + r.from-clip.srcStart
            val end = clip.start + r.until-clip.srcStart
            if (start < clip.end && end > clip.start) ToolStrip {
                KeyCap("Remove") { c.gainEdit(trackId,clip.copy(gainRanges = clip.gainRanges-r)) }
                Text((maxOf(start,clip.start).toDouble()/rate).fixed(3) + " – " +
                    (minOf(end,clip.end).toDouble()/rate).fixed(3) + " s    " + r.db.fixed() + " dB", style = MonoStyle)
            }
        }
    }
}
