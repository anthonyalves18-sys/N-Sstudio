package org.paw.app.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.*
import kotlinx.coroutines.*
import org.paw.app.*
import org.paw.app.model.*
import kotlin.math.log10
import kotlin.random.Random

@Composable
internal fun ComparisonWindow(c: SongController, ui: SongUi) {
    StudioSheet("A/B   /   MIX SNAPSHOTS", { ui.comparing = false }, 570.dp) { Comparison(c,ui) }
}

@Composable
internal fun Comparison(c: SongController, ui: SongUi) {
    val song = c.song
    val tracks = song.tracks + song.master
    val shelf = remember(c) { SnapshotShelf(c.projectDir) }
    val scope = rememberCoroutineScope()
    var versions by remember { mutableStateOf(emptyList<SnapshotEntry>()) }
    var deleting by remember { mutableStateOf<SnapshotEntry?>(null) }
    var name by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var active by remember { mutableStateOf<ListenGains?>(null) }
    var paused by remember { mutableStateOf(false) }
    var cursor by remember { mutableLongStateOf(0) }
    var side by remember { mutableIntStateOf(0) }
    var blind by remember { mutableStateOf(false) }
    var flip by remember { mutableIntStateOf(0) }
    var matched by remember { mutableStateOf(true) }
    val plugin = ui.plugin
    var target by remember { mutableStateOf(CompareTarget(if (plugin != null) CompareScope.Plugin else CompareScope.Mix,
        plugin?.trackId ?: c.selectedTrack ?: tracks.first().id,plugin?.slot ?: 0)) }
    val track = song.track(target.track) ?: song.master
    val loopValid = song.loopEnd-song.loopStart >= 480
    var loop by remember { mutableStateOf(loopValid && song.loopEnabled) }
    val range = if (loop && loopValid) Span(song.loopStart,song.loopEnd) else Span(0,song.endFrame+3L*RATE)
    val canEdit = !busy && active == null
    val ready = canEdit && c.engineerIdle() && song.endFrame>0
    fun label(i: Int) = if (blind) (if (i==0) "X" else "Y") else (if (i==0) "A" else "B")
    fun version(i: Int) = if ((i xor flip) == 0) ui.versionA else ui.versionB
    fun task(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        note = ""
        scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { note = e.message ?: "Could not complete comparison." }
            finally { busy = false }
        }
    }
    fun stop() {
        c.pairCommand(-2)
        active = null
        paused = false
    }
    fun keep(v: Print, what: CompareTarget) {
        task {
            if (active != null) stop()
            c.retain(v,what)
            note = "Kept " + v.name + " · " + what.kind.name + ". Changes can be undone."
            blind = false
            flip = 0
        }
    }
    LaunchedEffect(shelf) {
        try { versions = withContext(Dispatchers.IO) { shelf.entries() } }
        catch (e: Exception) { note = e.message ?: "Could not open snapshots." }
    }
    DisposableEffect(c) { onDispose { if (active != null) c.pairCommand(-2) } }
    LaunchedEffect(active) {
        if (active != null) while (isActive) {
            val pos = c.pairCommand(2)
            if (pos < 0) { active = null; note = "Audio route changed or comparison ended."; break }
            cursor = range.from+pos
            delay(50)
        }
    }

    if (active == null) {
        if (!blind) {
            ToolStrip {
                for (i in 0..1) KeyCap("Capture " + label(i),version(i)!=null,ready) {
                    task {
                        val v = c.offline { base, local -> Print(name.ifBlank { "Version " + label(i) },base,sourceDigest(local.project,base)) }
                        if (i==0) ui.versionA=v else ui.versionB=v
                        note = label(i) + " captured. Close this window to continue editing."
                    }
                }
                if (!c.engineerIdle() && !busy) KeyCap("Stop transport") { c.stopAll() }
            }
            Text("A   " + (ui.versionA?.name ?: "Empty") + "     /     B   " + (ui.versionB?.name ?: "Empty"),style=MonoStyle)
        }
        Text("Compare in the current mix",style=NameStyle)
        ToolStrip {
            for (kind in CompareScope.entries) KeyCap(kind.name,kind==target.kind,canEdit) {
                target=target.copy(kind=kind,track=if (kind==CompareScope.Track && track.id==MASTER_TRACK_ID)
                    song.tracks.firstOrNull()?.id ?: MASTER_TRACK_ID else track.id)
            }
        }
        if (target.kind !in listOf(CompareScope.Mix,CompareScope.Master)) {
            ToolStrip {
                for (t in tracks) if (t.id!=MASTER_TRACK_ID || target.kind!=CompareScope.Track)
                    KeyCap(t.name,t.id==target.track,canEdit) { target=target.copy(track=t.id,slot=0) }
            }
            if (target.kind==CompareScope.Plugin) ToolStrip {
                if (track.effects.isEmpty()) Text("Select a track with inserts.",style=DimStyle)
                track.effects.forEachIndexed { i,fx ->
                    KeyCap((i+1).toString()+" · "+(c.plugin(fx.pluginId)?.name ?: fx.pluginId),i==target.slot,canEdit) {
                        target=target.copy(slot=i)
                    }
                }
            }
        }
        ToolStrip {
            KeyCap("Song",!loop,canEdit) { loop=false }
            KeyCap("Loop",loop,loopValid && canEdit) { loop=true }
            KeyCap("LUFS match",matched,canEdit) { matched=!matched }
            KeyCap("Blind",blind,canEdit && ui.versionA!=null && ui.versionB!=null) {
                blind=!blind
                flip=if (blind) Random.nextInt(2) else 0
                note=""
            }
        }
        Text((range.from.toDouble()/RATE).fixed()+" – "+(range.until.toDouble()/RATE).fixed()+
            " s  ·  Matching affects playback only.",style=MonoDimStyle.copy(fontSize=10.sp))
        ToolStrip {
            KeyCap(if (busy) "Working…" else "Listen",true,ready && ui.versionA!=null && ui.versionB!=null &&
                (target.kind != CompareScope.Plugin || target.slot in track.effects.indices)) {
                task {
                    side=flip
                    paused=false
                    cursor=range.from
                    active=c.listen(requireNotNull(ui.versionA),requireNotNull(ui.versionB),target,range,matched,side)
                }
            }
            if (!blind) for (i in 0..1) KeyCap("Keep "+label(i),enabled=ready && version(i)!=null) {
                keep(requireNotNull(version(i)),target)
            }
        }
        if (song.endFrame==0L) Text("Record or import audio to start.",style=DimStyle)
    } else {
        val g = requireNotNull(active)
        Text(target.kind.name+"   /   "+(cursor.toDouble()/RATE).fixed(3)+" s",style=NameStyle)
        Box(Modifier.fillMaxWidth().height(4.dp).background(Colors.well)) {
            Box(Modifier.fillMaxHeight().fillMaxWidth(((cursor-range.from).toFloat()/range.size).coerceIn(0f,1f)).background(Ceramic.cyan))
        }
        ToolStrip {
            for (i in 0..1) KeyCap("  "+label(i)+"  ",side==(i xor flip) && !paused) {
                side=i xor flip
                paused=false
                c.pairCommand(side)
            }
            KeyCap(if (paused) "Resume" else "Pause",paused) {
                paused=!paused
                c.pairCommand(if (paused) -1 else side)
            }
            KeyCap("Stop") { stop() }
        }
        if (g.overload) Text("At least one render clipped before matching. Check master levels.",style=DimStyle.copy(color=Colors.red))
        Text(when {
            !matched -> "Original levels"
            !g.matched -> "Too short or quiet for LUFS matching. Original levels."
            blind -> "Matched playback"
            else -> "Audition trims   A " + (20*log10(g.a)).fixed(1)+" dB   B "+(20*log10(g.b)).fixed(1)+" dB"
        },style=MonoDimStyle)
        ToolStrip {
            for (i in 0..1) KeyCap("Keep "+label(i),enabled=!busy) { keep(requireNotNull(version(i)),target) }
            if (blind) KeyCap("Reveal") {
                note = if (flip==0) "X = A   /   Y = B" else "X = B   /   Y = A"
                blind=false
                flip=0
            }
        }
    }
    if (note.isNotBlank()) Text(note,style=DimStyle.copy(color=productionInk))
    if (canEdit && !blind) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(Colors.lineHi))
        Text("Saved snapshots   /   full mix",style=NameStyle)
        StudioInput("Name",name) { name=it.take(80) }
        ToolStrip {
            for (i in 0..2) KeyCap("Save "+if (i==2) "current" else label(i),enabled=ready && name.isNotBlank() &&
                (i==2 || version(i)!=null)) {
                task {
                    val v = if (i==2) c.offline { base, local -> Print(name,base,sourceDigest(local.project,base)) }
                        else requireNotNull(version(i)).copy(name=name)
                    versions=withContext(Dispatchers.IO) { shelf.save(v); shelf.entries() }
                    name=""
                }
            }
        }
        for (v in versions) {
            Text(v.name,style=MonoStyle)
            ToolStrip {
                for (i in 0..1) KeyCap("Load "+label(i)) {
                    task {
                        val saved=withContext(Dispatchers.IO) { shelf.read(v) }
                        if (i==0) ui.versionA=saved else ui.versionB=saved
                    }
                }
                KeyCap("Recall",enabled=ready) {
                    task {
                        val saved=withContext(Dispatchers.IO) { shelf.read(v) }
                        c.retain(saved,CompareTarget())
                        note="Recalled "+v.name+". Changes can be undone."
                    }
                }
                KeyCap(if (deleting==v) "Confirm delete" else "Delete",deleting==v) {
                    if (deleting!=v) deleting=v else task {
                        versions=withContext(Dispatchers.IO) { shelf.delete(v); shelf.entries() }
                        deleting=null
                    }
                }
                if (deleting==v) KeyCap("Cancel") { deleting=null }
            }
        }
    }
}
