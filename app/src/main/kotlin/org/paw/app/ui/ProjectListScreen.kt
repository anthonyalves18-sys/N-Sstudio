package org.paw.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.graphics.*
import androidx.compose.ui.draw.clip
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.animation.animateContentSize

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.paw.app.model.ProjectStore

// The song list. Tap a song to open it; everything else about a song lives
// behind its own menu. The one primary action on the screen is New song,
// which makes the song and opens it straight away: naming can wait.

/** What a song row shows: its facts, its actions, a rename field, or the delete choice. */
enum class SongRowMode { Idle, Actions, Renaming, Deleting }

@Composable
fun ProjectListScreen(
    entries: List<ProjectStore.Entry>,
    summaries: Map<java.io.File, ProjectStore.Summary> = emptyMap(),
    onOpen: (ProjectStore.Entry) -> Unit,
    onCreate: () -> Unit,
    onRename: (ProjectStore.Entry, String) -> Boolean,
    onDelete: (ProjectStore.Entry, Boolean) -> Unit,
    onOpenSettings: () -> Unit,
    loading: Boolean = false,
    initialRow: Pair<String, SongRowMode>? = null,
) {
    val empty = !loading && entries.isEmpty()
    var search by rememberSaveable { mutableStateOf("") }
    var alphabetical by rememberSaveable { mutableStateOf(false) }
    val matches = remember(entries,search,alphabetical) {
        val result=entries.filter { it.name.contains(search.trim(),true) }
        if(alphabetical) result.sortedBy { it.name.lowercase() } else result.sortedByDescending { it.lastModified }
    }
    BoxWithConstraints(Modifier.fillMaxSize().background(Ceramic.graphite).safeDrawingPadding(),
        contentAlignment=Alignment.TopCenter) {
        val compact = maxWidth < COMPACT_WIDTH
        val pad=if(compact) 16.dp else 32.dp
        Column(Modifier.widthIn(max=920.dp).fillMaxSize()) {
            Row(Modifier.fillMaxWidth().background(Brush.horizontalGradient(listOf(Ceramic.graphite,Ceramic.midnight)))
                .padding(horizontal=pad, vertical=16.dp),verticalAlignment=Alignment.CenterVertically) {
                StudioMark(Modifier.size(40.dp))
                HSpace(12.dp)
                Text("NôS Studio",style=TitleStyle.copy(color=Color.White,fontSize=24.sp,letterSpacing=(-.6).sp),
                    modifier=Modifier.weight(1f),maxLines=1)
                if(!empty && !compact) {
                    AppButton("+  New project",onCreate,filled=true,enabled=!loading)
                    HSpace(16.dp)
                }
                IconButton(SettingsGlyph,onOpenSettings,tint=Ceramic.porcelain)
            }
            Column(Modifier.fillMaxSize().clip(RoundedCornerShape(topStart=24.dp,topEnd=24.dp))
                .background(Brush.verticalGradient(listOf(Ceramic.porcelain,Ceramic.ceramic)))
                .padding(horizontal=pad)) {
            if(!empty && !loading) {
                Row(Modifier.padding(top=12.dp),verticalAlignment=Alignment.CenterVertically) {
                    Text("Projects",style=TitleStyle.copy(fontSize=24.sp),modifier=Modifier.weight(1f))
                    Text(if(alphabetical) "A – Z  ↓" else "Recent  ↓",
                        style=NameStyle.copy(color=Ceramic.ink),
                        modifier=Modifier.clickable { alphabetical=!alphabetical }.padding(vertical=14.dp))
                }
                BasicTextField(search,{search=it},singleLine=true,textStyle=BodyStyle,
                    modifier=Modifier.fillMaxWidth().height(48.dp).clip(RoundedCornerShape(16.dp))
                        .background(Ceramic.silver.copy(alpha=.42f)).padding(horizontal=12.dp),
                    decorationBox={ input ->
                        Row(verticalAlignment=Alignment.CenterVertically) {
                            Canvas(Modifier.size(18.dp)) {
                                drawCircle(Colors.dim,size.width*.32f,center*.82f,style=androidx.compose.ui.graphics.drawscope.Stroke(1.6.dp.toPx()))
                                drawLine(Colors.dim,center*1.3f,center*1.85f,1.6.dp.toPx(),StrokeCap.Round)
                            }
                            HSpace(10.dp)
                            Box(Modifier.weight(1f)) {
                                if(search.isEmpty()) Text("Search projects",style=DimStyle)
                                input()
                            }
                            if(search.isNotEmpty()) IconButton(CloseGlyph,{search=""})
                        }
                    })
                VSpace(16.dp)
            }
            val listState = rememberLazyListState()
            when {
                loading -> Text("Moving songs to Documents/NôS Studio…", style = DimStyle)
                empty -> FirstRun(onCreate, Modifier.weight(1f).fillMaxWidth())
                matches.isEmpty() -> Box(Modifier.weight(1f).fillMaxWidth(),contentAlignment=Alignment.Center) {
                    Text("No matching projects",style=NameStyle)
                }
                else -> LazyColumn(
                    Modifier.weight(1f).scrollCues(listState, vertical = true),
                    state = listState,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    contentPadding = PaddingValues(bottom = 16.dp),
                ) {
                    items(matches, key = { it.dir.absolutePath }) { entry ->
                        val start = initialRow?.takeIf { it.first == entry.name }?.second ?: SongRowMode.Idle
                        SongRow(entry, summaries[entry.dir], compact, start, onOpen, onRename, onDelete)
                    }
                }
            }
            // On a phone held upright the one primary action sits under the
            // thumb.
            if (!empty && compact) {
                AppButton(
                    "+  New project", accent = Colors.accent, filled = true, height = Dimens.touchBig,
                    fontSize = 15.sp, enabled = !loading, onClick = onCreate,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                )
            }
        }
    }
    }
}

/** No songs yet: an empty arrangement and the one thing to do about it. */
@Composable
private fun FirstRun(onCreate: () -> Unit, modifier: Modifier) {
    Column(
        modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        StudioMark(Modifier.size(76.dp))
        VSpace(20.dp)
        Text("Your first session",style=TitleStyle)
        Text("Record a take or import a backing track.",style=DimStyle)
        VSpace(20.dp)
        AppButton(
            "+  New project", accent = Colors.accent, filled = true, height = Dimens.touchBig,
            fontSize = 15.sp, padding = 28.dp, onClick = onCreate,
        )
        // Keeps the group a little above centre, where the eye lands.
        VSpace(8.dp)
    }
}

// One song row. Idle: open on tap, ⋮ at the end. The ⋮ opens a row of
// actions under the facts; renaming swaps the name for a text field;
// deleting swaps the row for the choice of what happens to the recordings.
@Composable
private fun SongRow(
    entry: ProjectStore.Entry,
    summary: ProjectStore.Summary?,
    compact: Boolean,
    initialMode: SongRowMode,
    onOpen: (ProjectStore.Entry) -> Unit,
    onRename: (ProjectStore.Entry, String) -> Boolean,
    onDelete: (ProjectStore.Entry, Boolean) -> Unit,
) {
    var mode by remember(entry.dir) { mutableStateOf(initialMode) }
    var name by remember(entry.dir) { mutableStateOf(entry.name) }
    var nameTaken by remember(entry.dir) { mutableStateOf(false) }

    Column(
        Modifier
            .fillMaxWidth()
            .panel().animateContentSize()
            .let { if (mode == SongRowMode.Idle) it.clickable { onOpen(entry) } else it }
            .padding(start = 14.dp, end = 6.dp, top = 16.dp, bottom = 16.dp),
    ) {
        when (mode) {
            SongRowMode.Deleting -> {
                Text(
                    "Delete “${entry.name}”?",
                    style = BodyStyle.copy(color = Colors.red),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                VSpace(8.dp)
                // Stacked in a narrow window, all one width so they read as one choice.
                val w = if (compact) Modifier.fillMaxWidth() else Modifier
                val buttons: @Composable () -> Unit = {
                    AppButton("Delete song and recordings", accent = Colors.red, filled = true, fontSize = 12.sp,
                        modifier = w, onClick = { onDelete(entry, false) })
                    AppButton("Delete song, keep recordings", accent = Colors.accent, fontSize = 12.sp,
                        modifier = w, onClick = { onDelete(entry, true) })
                    AppButton("Cancel", accent = Colors.dim, fontSize = 12.sp, modifier = w,
                        onClick = { mode = SongRowMode.Idle })
                }
                if (compact) {
                    Column(Modifier.padding(end = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) { buttons() }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { buttons() }
                }
            }
            SongRowMode.Renaming -> {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    NameField(name, {
                        name = it
                        nameTaken = false
                    }, Modifier.weight(1f))
                    AppButton("Save", accent = Colors.accent, filled = true, enabled = name.isNotBlank(), onClick = {
                        if (onRename(entry, name)) mode = SongRowMode.Idle else nameTaken = true
                    })
                    AppButton("Cancel", accent = Colors.dim, onClick = { mode = SongRowMode.Idle; name = entry.name })
                }
                if (nameTaken) {
                    Text("A song with that name already exists", style = DimStyle.copy(color = Colors.red),
                        modifier = Modifier.padding(top = 6.dp))
                }
            }
            SongRowMode.Idle, SongRowMode.Actions -> {
                val open = mode == SongRowMode.Actions
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 44.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SongThumbnail(summary, Modifier.size(width = if(compact) 60.dp else 112.dp, height = 60.dp))
                    HSpace(12.dp)
                    Column(Modifier.weight(1f)) {
                        Text(
                            entry.name,
                            style = NameStyle.copy(fontSize = 16.sp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        VSpace(4.dp)
                        summary?.let { Text(songFacts(it),style=MonoDimStyle,maxLines=1) }
                        Text(editedAt(entry.lastModified),style=DimStyle,maxLines=1)
                    }
                    IconButton(
                        MoreGlyph,
                        tint = if (open) Colors.accent else Colors.dim,
                        modifier = Modifier.padding(start = 4.dp),
                        onClick = { mode = if (open) SongRowMode.Idle else SongRowMode.Actions },
                    )
                }
                if (open) {
                    VSpace(8.dp)
                    Row(
                        Modifier.fillMaxWidth().padding(end = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        AppButton("Rename", onClick = { name = entry.name; mode = SongRowMode.Renaming },
                            modifier = Modifier.weight(1f))
                        AppButton("Delete…", accent = Colors.red, onClick = { mode = SongRowMode.Deleting },
                            modifier = Modifier.weight(1f))
                        AppButton("Cancel", accent = Colors.dim, onClick = { mode = SongRowMode.Idle },
                            modifier = Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

/** "4 tracks, 1:23" for a song with audio, "empty" before the first take. */
private fun songFacts(s: ProjectStore.Summary): String {
    val n = s.clips.size
    val tracks = if (n == 1) "1 track" else "$n tracks"
    return if (s.lengthFrames > 0) "$tracks · ${formatShortTime(s.lengthFrames, s.sampleRate)}"
    else "$tracks · empty"
}

/** The date without its year when it is this year's. */
private fun editedAt(millis: Long): String {
    val cal = java.util.Calendar.getInstance()
    val year = cal.get(java.util.Calendar.YEAR)
    cal.timeInMillis = millis
    val pattern = if (cal.get(java.util.Calendar.YEAR) == year) "d MMM HH:mm" else "d MMM yyyy"
    return SimpleDateFormat(pattern, Locale.US).format(Date(millis))
}

/**
 * The song's arrangement in miniature: a row per track, its clips as bars
 * along the song's length. Beat tracks draw in the accent, as on the timeline.
 */
@Composable
private fun SongThumbnail(summary: ProjectStore.Summary?, modifier: Modifier) {
    Canvas(modifier.clip(RoundedCornerShape(12.dp)).background(Brush.linearGradient(listOf(Ceramic.midnight,Ceramic.graphite)))) {
        val pad = 5.dp.toPx()
        val s = summary
        if (s == null || s.clips.isEmpty() || s.lengthFrames <= 0L) {
            // Nothing recorded yet: the empty lanes, so the box still reads
            // as a song and not as a missing image.
            val lanes = (s?.clips?.size ?: 2).coerceIn(1, 6)
            val rowH = (size.height - 2 * pad) / lanes
            for (i in 1 until lanes) {
                val y = pad + i * rowH
                drawLine(Ceramic.slate, Offset(pad, y), Offset(size.width - pad, y))
            }
            return@Canvas
        }
        val w = size.width - 2 * pad
        val rowH = ((size.height - 2 * pad) / s.clips.size).coerceAtMost(7.dp.toPx())
        val top = (size.height - rowH * s.clips.size) / 2f
        s.clips.forEachIndexed { i, clips ->
            val color = if (i in s.patternTracks) Ceramic.amber else if(i%2==0) Ceramic.cyan else Ceramic.green
            for ((a, b) in clips) {
                val x0 = pad + a.toFloat() / s.lengthFrames * w
                val x1 = pad + b.toFloat() / s.lengthFrames * w
                drawRect(
                    color,
                    topLeft = Offset(x0, top + i * rowH + rowH * 0.15f),
                    size = Size((x1 - x0).coerceAtLeast(1.5f), rowH * 0.7f),
                )
            }
        }
    }
}

@Composable
private fun StudioMark(modifier: Modifier) {
    Canvas(modifier.clip(RoundedCornerShape(30)).background(Ceramic.ink)) {
        val u=size.width/12
        for(i in 0..4) {
            val x=(2.4f+i*1.8f)*u
            val h=listOf(1f,2.3f,3.6f,1.9f,.8f)[i]*u
            drawLine(if(i==2) Color.White else Ceramic.cyan,Offset(x,center.y-h),Offset(x,center.y+h),u,StrokeCap.Round)
        }
    }
}

private val SettingsGlyph: Glyph = { c ->
    val u=size.width/20
    for(i in 0..2) {
        val y=(4+6*i)*u
        val x=listOf(7,14,9)[i]*u
        drawLine(c,Offset(u,y),Offset(19*u,y),1.5f*u,StrokeCap.Round)
        drawCircle(Ceramic.midnight,2.5f*u,Offset(x,y))
        drawCircle(c,2.1f*u,Offset(x,y),style=androidx.compose.ui.graphics.drawscope.Stroke(1.5f*u))
    }
}
