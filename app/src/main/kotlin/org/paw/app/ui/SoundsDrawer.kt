package org.paw.app.ui

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import kotlinx.coroutines.*
import kotlin.math.roundToInt
import org.json.JSONObject
import org.paw.app.SongController
import org.paw.app.midi.TransportAction
import org.paw.app.model.*
import org.paw.app.sounds.*

@Composable
private fun SoundButton(label: String, active: Boolean = false, enabled: Boolean = true, click: () -> Unit) {
    AppButton(label,click,enabled=enabled,accent=if(active) Colors.accent else Colors.text,
        filled=active,height=34.dp,fontSize=11.sp,padding=9.dp)
}

@Composable
private fun Strip(body: @Composable RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(5.dp),content=body)
}

@Composable
private fun Field(value: String, hint: String, modifier: Modifier = Modifier, onEdit: (String)->Unit) {
    Box(modifier.background(Colors.well).padding(horizontal=9.dp,vertical=7.dp)) {
        if (value.isEmpty()) Text(hint,style=DimStyle.copy(fontSize=12.sp))
        BasicTextField(value,onEdit,Modifier.fillMaxWidth(),singleLine=true,
            cursorBrush=SolidColor(Colors.accent),textStyle=BodyStyle.copy(color=Colors.text,fontSize=12.sp))
    }
}

@Composable
internal fun SoundsDrawer(c: SongController, track: Track, close: () -> Unit) {
    val context = LocalContext.current
    val cfg = track.instrument ?: return
    val scope = rememberCoroutineScope()
    val prefs = remember { context.getSharedPreferences("sound-browser",0) }
    var notice by remember { mutableStateOf("") }
    var skipped by remember { mutableStateOf<List<String>>(emptyList()) }
    var activeJob by remember { mutableStateOf<Job?>(null) }
    var retry by remember { mutableStateOf<Pair<Uri,Boolean>?>(null) }
    var sounds by remember { mutableStateOf<List<Sound>>(emptyList()) }
    var maps by remember { mutableStateOf<List<KitMap>>(emptyList()) }
    var category by remember { mutableStateOf("All") }
    var source by remember { mutableStateOf("") }
    var directory by remember { mutableStateOf("") }
    var search by remember { mutableStateOf("") }
    var filters by remember { mutableStateOf(false) }
    var stars by remember { mutableStateOf(prefs.getStringSet("stars",emptySet()).orEmpty().toSet()) }
    var recent by remember { mutableStateOf(prefs.getString("recent","").orEmpty().split("|").filter { it.isNotEmpty() }) }
    var selected by remember { mutableStateOf<Sound?>(null) }
    var edit by remember { mutableStateOf(InstrumentSampleBinding("")) }
    var details by remember { mutableStateOf(false) }
    var mapping by remember { mutableStateOf(false) }
    var waiting by remember { mutableStateOf(false) }
    var trying by remember { mutableStateOf(false) }
    var pad by remember { mutableIntStateOf(-1) }
    var level by remember { mutableFloatStateOf(.42f) }
    var keyText by remember { mutableStateOf("") }
    var bpm by remember { mutableStateOf("") }
    var chord by remember { mutableStateOf(SampleChordMode.SINGLE) }
    var attack by remember { mutableFloatStateOf(2f) }
    var release by remember { mutableFloatStateOf(120f) }
    var sliceCount by remember { mutableIntStateOf(16) }
    var sliceIndex by remember { mutableIntStateOf(1) }
    var sliceEditor by remember { mutableStateOf(false) }
    var bars by remember { mutableIntStateOf(1) }
    val cuts=remember(selected,edit.srcStart,edit.length,sliceCount) {
        mutableStateListOf<Long>().apply { for (i in 0..sliceCount) add(edit.length*i/sliceCount) }
    }
    fun slice(i:Int)=edit.copy(srcStart=edit.srcStart+cuts[i],length=cuts[i+1]-cuts[i],gated=false,loop=false)
    var origin by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf("") }
    val list = rememberLazyListState()
    val player = remember { Preview(c.projectDir,scope) { notice=it } }
    val focus = remember { FocusRequester() }
    val busy = c.midiRecording || c.midiStartOnFirstNote || c.status.recording || c.status.recPending
    val blocked = busy || cfg.frozen
    val filtered = remember(sounds,category,search,source,directory,stars,recent) {
        val hits = sounds.filter { s ->
            (source.isBlank() || s.kit==source) && (directory.isBlank() || s.folder==directory) &&
            (search.isBlank() || s.path.contains(search,true)) && when (category) {
                "All" -> true
                "Favorites" -> s.take in stars
                "Recent" -> s.take in recent
                else -> s.category == category
            }
        }
        if (category=="Recent") hits.sortedBy { recent.indexOf(it.take) } else hits
    }

    fun stop() { player.stop(); trying=false; waiting=false }
    fun tryKey(key: Int, velocity: Float) {
        val pitches = chord.pitches(key, edit.high, cfg.paramValue(INST_CHORD_SHAPE).toInt(),
            cfg.paramValue(INST_CHORD_INVERSION).toInt())
        player.playKeys(edit, key, pitches, velocity)
    }
    fun back() {
        when {
            waiting -> waiting=false
            details || mapping -> { details=false; mapping=false; confirm="" }
            filters -> filters=false
            else -> { stop(); close() }
        }
    }
    fun select(s: Sound) {
        stop()
        selected=s; notice=""; confirm=""; details=false; mapping=false
        edit=s.bind()
        keyText=prefs.getString(s.take+"key",s.key).orEmpty()
        bpm=prefs.getString(s.take+"tempo",s.bpm?.toString().orEmpty()).orEmpty()
        sliceEditor=false; sliceCount=16; sliceIndex=1
        bars=(edit.length.toDouble()*(bpm.toIntOrNull()?.coerceIn(30,300) ?: 120) /
            (SAMPLE_RATE*60.0*c.song.beatsPerBar.coerceAtLeast(1))).roundToInt().coerceIn(1,64)
        val suggestion = (0..15).firstOrNull { it !in cfg.padSamples && it !in cfg.lockedPads }
        pad=if (s.trigger) suggestion ?: 0 else -1
        chord=if (cfg.patchId == PATCH_VOCAL_HAZE) cfg.sampleChordMode else SampleChordMode.SINGLE
        recent=(listOf(s.take)+recent).distinct().take(32)
        prefs.edit().putString("recent",recent.joinToString("|")).apply()
        if (!busy) player.play(edit)
    }
    fun commit(next: InstrumentConfig) {
        if (blocked) return
        val bindings = next.padSamples.values + next.zones + listOfNotNull(next.chromaticSample)
        if (bindings.sumOf { it.length } > SAMPLE_RATE * 180L) {
            notice="Map exceeds 180 s · trim or place on timeline"; return
        }
        if (bindings.any { !File(c.projectDir,it.take).isFile }) {
            notice="Missing sound · reimport the original kit or replace its slot"; return
        }
        stop()
        c.setInstrumentConfig(track.id,next)
        close()
    }
    fun load(zones: List<InstrumentSampleBinding> = emptyList()) {
        if ((selected==null && zones.isEmpty()) || blocked || waiting) return
        if (pad >= 0 && zones.isEmpty()) {
            if (pad in cfg.lockedPads) { notice="Unlock this pad first"; return }
            if (pad in cfg.padSamples && confirm!="pad$pad") { confirm="pad$pad"; notice="Pad occupied · confirm Replace"; return }
            commit(cfg.copy(padSamples=cfg.padSamples+(pad to edit.copy(gated=edit.gated || edit.loop))))
        } else {
            if ((cfg.chromaticSample!=null || cfg.zones.isNotEmpty()) && confirm!="keys") {
                confirm="keys"; notice="Keys occupied · confirm Replace"; return
            }
            val base = if (cfg.patchId == PATCH_VOCAL_HAZE && (cfg.chromaticSample?.take?.startsWith("kits/")==true || cfg.zones.isNotEmpty())) cfg
                else cfg.withPatch(PATCH_VOCAL_HAZE).withParam(INST_DRIVE,0f).withParam(INST_WASH_BLEND,0f)
                    .withParam(INST_CHORUS_WET,0f).withParam(INST_DELAY_WET,0f).withParam(INST_REVERB_WET,0f)
            commit(base.copy(chromaticSample=if(zones.isEmpty()) edit else null,zones=zones,
                sampleChordMode=chord,keyRangeLow=if(zones.isEmpty()) edit.low else 0,keyRangeHigh=if(zones.isEmpty()) edit.high else 127)
                .withParam(INST_SAMPLE_ROOT,edit.rootNote.toFloat()).withParam(INST_SAMPLE_LOOP,0f)
                .withParam(INST_SAMPLE_REVERSE,0f).withParam(INST_ATTACK_MS,attack).withParam(INST_RELEASE_MS,release))
        }
    }
    fun browse(delta: Int) {
        if (filtered.isEmpty()) return
        val i=(filtered.indexOfFirst { it == selected }+delta).coerceIn(0,filtered.lastIndex)
        select(filtered[i])
        scope.launch { list.scrollToItem(i) }
    }
    suspend fun refresh() {
        val (library, layouts)=withContext(Dispatchers.IO) {
            val all=loadSounds(c.projectDir)
            all to loadKitMaps(c.projectDir,all)
        }
        sounds=library
        maps=layouts
    }
    fun beginImport(uri: Uri, folder: Boolean) {
        if (activeJob!=null || busy) return
        stop(); skipped=emptyList(); notice="Opening…"; retry=uri to folder
        activeJob=scope.launch {
            try {
                val result=importKit(context,c.projectDir,uri,folder) { notice=it }
                refresh()
                category="All"; source=""; directory=""; search=""; filters=false
                if (result.duplicate) c.refreshKitSamples()
                skipped=result.skipped
                notice="${result.count} sounds · ${if (result.duplicate) "already imported" else "ready"} · ${skipped.size} skipped"
                retry=null
            } catch (e: CancellationException) { notice="Cancelled" }
            catch (e: Exception) { notice=e.message ?: "Cannot import this kit" }
            finally { activeJob=null }
        }
    }
    val picker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let { u -> beginImport(u,false) } }
    val tree=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { it?.let { u -> beginImport(u,true) } }
    val midi=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri!=null) scope.launch {
            try {
                val bytes=withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)!!.use { stream ->
                        val out=java.io.ByteArrayOutputStream()
                        val b=ByteArray(8192)
                        while (true) {
                            val n=stream.read(b)
                            if (n<0) break
                            require(out.size()+n <= 4194304) { "MIDI file too large" }
                            out.write(b,0,n)
                        }
                        out.toByteArray()
                    }
                }
                c.importSmf(bytes); close()
            } catch (e: Exception) { notice=e.message ?: "Cannot read MIDI" }
        }
    }
    LaunchedEffect(Unit) {
        focus.requestFocus()
        refresh()
    }
    LaunchedEffect(busy) { if (busy) stop() }
    LaunchedEffect(category,source,directory,search) { list.scrollToItem(0) }
    DisposableEffect(c,track.id) {
        c.stopSoundPreview={ stop() }
        onDispose { player.stop(); c.stopSoundPreview=null; c.soundControl=null; c.soundInput=null }
    }
    SideEffect {
        c.soundInput={ e ->
            if (selected==null || (!waiting && !trying)) false
            else if (e.type==MIDI_EV_NOTE_ON) {
                if (waiting) {
                    if (e.channel==9 && e.data1 !in 36..51) notice="Pads need channel 10 · notes 36–51"
                    else {
                        pad=if (e.channel==9) e.data1-36 else -1
                        if (pad<0) edit=edit.copy(low=e.data1,high=e.data1,rootNote=e.data1)
                        waiting=false; confirm=""; mapping=true
                        notice="Assigned · choose Load to commit"
                    }
                } else if (e.channel!=9 && pad<0) tryKey(e.data1,e.data2/127f)
                else player.play(edit,e.data1,e.data2/127f,false)
                true
            } else {
                if (e.type==MIDI_EV_NOTE_OFF && edit.gated) player.release(e.data1)
                true
            }
        }
        c.soundControl={ action ->
            if (!busy) when (action) {
                TransportAction.BROWSE_PREV -> browse(-1)
                TransportAction.BROWSE_NEXT -> browse(1)
                TransportAction.BROWSE_LOAD -> load()
                else -> Unit
            }
        }
    }
    BackHandler { back() }
    Column(Modifier.fillMaxSize().background(Colors.panel).padding(horizontal=9.dp,vertical=4.dp)
        .onPreviewKeyEvent {
            if (it.type!=KeyEventType.KeyDown) false
            else when(it.key) {
                Key.Escape -> { back(); true }
                Key.DirectionDown -> { browse(1); true }
                Key.DirectionUp -> { browse(-1); true }
                Key.Enter -> { if (!filters && !details) load(); true }
                else -> false
            }
        }.focusRequester(focus).focusable(),verticalArrangement=Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
            Text("Sounds",style=NameStyle.copy(color=Colors.text,fontSize=15.sp))
            if (activeJob==null) {
                SoundButton("Import kit",true,!busy) { picker.launch(arrayOf("*/*")) }
                SoundButton("Filter",filters) { filters=!filters; mapping=false; details=false }
            } else SoundButton("Cancel") { activeJob?.cancel() }
            Spacer(Modifier.weight(1f))
            SoundButton(if (details || mapping || filters || waiting) "Back" else "×") { back() }
        }
        if (notice.isNotBlank() || blocked) {
            Strip {
                Text(when { busy -> "Recording · preview paused"; cfg.frozen -> "Unfreeze to edit"; else -> notice },
                    style=MonoStyle.copy(color=Colors.warn,fontSize=10.sp),maxLines=1)
                if (retry!=null && activeJob==null) SoundButton("Retry") { retry?.let { beginImport(it.first,it.second) } }
                if (skipped.isNotEmpty()) SoundButton("Reasons") { filters=true }
            }
        }
        if (filters) {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                Field(search,"Search files and folders",Modifier.fillMaxWidth()) { search=it }
                Strip {
                    SoundButton("Open folder",enabled=activeJob==null && !busy) { tree.launch(null) }
                    SoundButton("Import MIDI",enabled=!busy) { midi.launch(arrayOf("*/*")) }
                    SoundButton("Show ${filtered.size} results",true) { filters=false }
                }
                Strip {
                    SoundButton("All kits",source.isEmpty()) { source=""; directory="" }
                    sounds.map { it.kit }.distinct().forEach { kit ->
                        SoundButton(kit.take(40),kit==source) { source=kit; directory="" }
                    }
                }
                Strip {
                    SoundButton("All folders",directory.isEmpty()) { directory="" }
                    sounds.filter { source.isEmpty() || source==it.kit }.map { it.folder }.distinct().forEach { dir ->
                        if (dir.isNotEmpty()) SoundButton(dir.takeLast(32),dir==directory) { directory=dir }
                    }
                }
                SoundControl("Preview ${(level*100).toInt()}%",level,0f..1f) { level=it; player.volume=it }
                val saved = prefs.getString("padMap-"+c.projectDir.name,null)
                Strip {
                    SoundButton("Save pad kit",enabled=cfg.padSamples.isNotEmpty()) {
                        prefs.edit().putString("padMap-"+c.projectDir.name,cfg.toJson().toString()).apply()
                        notice="Pad kit saved for this project"
                    }
                    SoundButton("Recall pad kit",enabled=saved!=null && !blocked) {
                        val map=instrumentConfigFromJson(JSONObject(saved!!)) ?: return@SoundButton
                        commit(cfg.copy(padSamples=map.padSamples+cfg.padSamples.filterKeys { it in cfg.lockedPads }))
                    }
                }
                for ((i,map) in maps.withIndex()) {
                    Strip {
                        SoundButton(if (confirm=="sfz$i") "Confirm keys" else "Load SFZ",enabled=!blocked && map.zones.isNotEmpty()) {
                            if (confirm=="sfz$i") {
                                edit=map.zones.first(); chord=SampleChordMode.SINGLE; waiting=false
                                confirm="keys"; load(map.zones)
                            } else {
                                confirm="sfz$i"; notice="Replace key map · ${map.zones.size} regions · pads unchanged"
                            }
                        }
                        Text(map.name,style=NameStyle.copy(color=Colors.text))
                    }
                    if (map.warnings.isNotEmpty()) Text("Skipped · "+map.warnings.joinToString(),style=DimStyle)
                }
                for (item in skipped) Text(item,style=DimStyle)
            }
            return@Column
        }
        val s=selected
        if (s==null || (!details && !mapping)) {
            Strip {
                val cats=listOf("All","Guitars","Drums","Bass","Keys","Loops","Stems","FX","Unsorted","Favorites","Recent")
                for (cat in cats) if (cat in listOf("All","Favorites","Recent") || sounds.any { it.category==cat })
                    SoundButton(cat,cat==category) { category=cat }
            }
            if (filtered.isEmpty()) {
                Column(Modifier.weight(1f).fillMaxWidth(),verticalArrangement=Arrangement.Center,horizontalAlignment=Alignment.CenterHorizontally) {
                    Text(if(sounds.isEmpty()) "Bring in a RAR, ZIP or audio file" else "No matches",style=NameStyle.copy(color=Colors.text))
                    if (sounds.isEmpty()) SoundButton("Choose folder",enabled=!busy) { tree.launch(null) }
                }
            } else LazyColumn(Modifier.weight(1f).fillMaxWidth(),state=list) {
                items(filtered) { item ->
                    Row(Modifier.fillMaxWidth().background(if(s==item) Colors.raised else Colors.panel)
                        .clickable { select(item) }.height(42.dp).padding(horizontal=7.dp),
                        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(9.dp)) {
                        Text("▶",color=if (item==s) Colors.accent else Colors.dim,fontSize=11.sp)
                        Column(Modifier.weight(1f)) {
                            Text(item.name,style=NameStyle.copy(color=if (item==s) Colors.accent else Colors.text,fontSize=12.sp),
                                maxLines=1,overflow=TextOverflow.Ellipsis)
                            Text(item.folder.substringAfterLast('/').ifEmpty { item.category },style=DimStyle.copy(fontSize=10.sp),
                                maxLines=1,overflow=TextOverflow.Ellipsis)
                        }
                        Text(when { item.bpm!=null -> "${item.bpm} bpm"; item.root!=null && item.confidence>=58 -> noteName(item.root); else -> item.category },
                            style=MonoStyle.copy(color=Colors.dim,fontSize=11.sp))
                        Text(if (item.take in stars) "★" else "☆",Modifier.clickable {
                            stars=if (item.take in stars) stars-item.take else stars+item.take
                            prefs.edit().putStringSet("stars",stars).apply()
                        }.padding(7.dp),color=Colors.accent,fontSize=16.sp)
                    }
                }
            }
        } else Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(4.dp)) {
            if (mapping) {
                Text("Keys on channel 1 · pads on 10, notes 36–51. Use separate channels if they overlap.",style=DimStyle)
                Strip {
                    SoundButton(if (waiting) "Cancel" else "Assign by press",waiting,!blocked) {
                        trying=false; player.stop(); waiting=!waiting
                    }
                    SoundButton("All keys",pad<0) { pad=-1; edit=edit.copy(low=0,high=127,gated=true); confirm=""; waiting=false }
                }
                if (pad<0) {
                    Strip {
                        SampleChordMode.entries.forEach { mode ->
                            SoundButton(mode.label, chord == mode) {
                                player.stop()
                                chord=mode
                            }
                        }
                    }
                    if (chord != SampleChordMode.SINGLE)
                        Text(if (chord == SampleChordMode.POWER) "Power plays 1 + 8. Turn off MPK Chords."
                             else "Turn off MPK Chords to avoid stacking chords.", style=DimStyle)
                }
                if (waiting) Text("Press a key or pad…",color=Colors.accent)
                for (bank in 0..1) Strip {
                    repeat(8) { i ->
                        val ix=bank*8+i
                        SoundButton(padLabel(ix)+(if(ix in cfg.lockedPads) " •" else ""),pad==ix) {
                            pad=ix; waiting=false; confirm=""; edit=edit.copy(gated=false)
                        }
                    }
                }
                if (pad>=0) {
                    Text(cfg.padSamples[pad]?.label ?: "Open pad",style=DimStyle)
                    Strip {
                        SoundButton(if (pad in cfg.lockedPads) "Unlock" else "Lock",enabled=!blocked) {
                            c.updateTrack(track.id) { it.copy(instrument=cfg.copy(lockedPads=if (pad in cfg.lockedPads) cfg.lockedPads-pad else cfg.lockedPads+pad)) }
                        }
                        SoundButton("Clear",enabled=pad !in cfg.lockedPads && !blocked) { commit(cfg.copy(padSamples=cfg.padSamples-pad)) }
                        SoundButton(if (confirm=="kit") "Replace unlocked" else "Suggest A/B",enabled=!blocked) {
                            val proposed=suggestedPads(sounds.filter { it.kit==s.kit },cfg.lockedPads)
                            if (proposed.isEmpty()) notice="No available drums"
                            else if (confirm=="kit") commit(cfg.copy(padSamples=cfg.padSamples+proposed))
                            else { confirm="kit"; notice=proposed.entries.sortedBy { it.key }.joinToString(" · ") { padLabel(it.key)+" "+it.value.label } }
                        }
                        SoundButton("Chop",sliceEditor,!blocked && edit.length>=1600) {
                            sliceEditor=!sliceEditor; confirm=""
                        }
                    }
                    if (sliceEditor && edit.length>=1600) {
                        Strip {
                            for (n in listOf(2,4,8,16)) SoundButton("$n pads",sliceCount==n) {
                                sliceCount=n; sliceIndex=1; confirm=""
                            }
                            SoundButton(if (confirm=="slice") "Confirm slices" else "Load slices",enabled=!blocked) {
                                if (confirm=="slice") commit(cfg.copy(padSamples=cfg.padSamples+(0 until sliceCount)
                                    .filterNot { it in cfg.lockedPads }.associateWith { slice(it) }))
                                else { confirm="slice"; notice="Replace unlocked pads from A1 · original speed" }
                            }
                        }
                        Strip {
                            for (i in 1 until sliceCount) SoundButton("Cut $i",sliceIndex==i) { sliceIndex=i }
                        }
                        val index=sliceIndex.coerceIn(1,sliceCount-1)
                        val left=cuts[index-1]+32L
                        val right=cuts[index+1]-32L
                        if (right>left) SoundControl("Cut $index · ${cuts[index]/48} ms",cuts[index].toFloat(),left.toFloat()..right.toFloat()) {
                            cuts[index]=it.toLong().coerceIn(left,right)
                        }
                        Strip {
                            for (i in 0 until sliceCount) SoundButton("▶ "+padLabel(i),enabled=!busy) { player.play(slice(i)) }
                        }
                    }
                } else {
                    SoundControl("Low "+noteName(edit.low),edit.low.toFloat(),0f..127f) { edit=edit.copy(low=it.roundToInt().coerceAtMost(edit.high)) }
                    SoundControl("High "+noteName(edit.high),edit.high.toFloat(),0f..127f) { edit=edit.copy(high=it.roundToInt().coerceAtLeast(edit.low)) }
                    val family=sounds.filter { it.folder==s.folder && it.kit==s.kit && it.category==s.category && !it.trigger }.take(32)
                    Strip {
                        SoundButton(if (confirm=="family") "Confirm zones" else "Map ${family.size} nearby strikes",enabled=family.size>1 && !blocked) {
                            if (confirm=="family") { confirm="keys"; load(family.map { it.bind() }) }
                            else { confirm="family"; notice=family.joinToString { noteName(it.root!!) + " " + it.name } }
                        }
                        SoundButton("Add zone",enabled=!blocked && cfg.zones.size<32) {
                            confirm="keys"; load((cfg.zones.ifEmpty { listOfNotNull(cfg.chromaticSample) }+edit).take(32))
                        }
                    }
                    Text("Nearest root wins. Matching roots alternate. Wide stretches change the tone.",style=DimStyle)
                    SoundControl("Min vel ${edit.minVelocity}",edit.minVelocity.toFloat(),1f..127f) { edit=edit.copy(minVelocity=it.roundToInt().coerceAtMost(edit.maxVelocity)) }
                    SoundControl("Max vel ${edit.maxVelocity}",edit.maxVelocity.toFloat(),1f..127f) { edit=edit.copy(maxVelocity=it.roundToInt().coerceAtLeast(edit.minVelocity)) }
                }
            } else {
                Text("Suggested pitch · ${s.root?.let(::noteName) ?: "unknown"} · ${s.confidence}% confidence",style=DimStyle)
                SoundControl("Root "+noteName(edit.rootNote),edit.rootNote.toFloat(),0f..127f) { edit=edit.copy(rootNote=it.roundToInt()) }
                SoundControl("Tune ${edit.fineTuneCents.roundToInt()} ct",edit.fineTuneCents,-100f..100f) { edit=edit.copy(fineTuneCents=it) }
                Strip {
                    SoundButton("Reverse",edit.reverse) { edit=edit.copy(reverse=!edit.reverse) }
                    SoundButton(if(edit.gated) "Gate" else "One-shot",edit.gated) { edit=edit.copy(gated=!edit.gated,loop=false) }
                    SoundButton("Sustain loop",edit.loop) { edit=edit.copy(loop=!edit.loop,gated=true) }
                }
                SoundControl("Gain ${(edit.gain*100).toInt()}%",edit.gain,0f..2f) { edit=edit.copy(gain=it) }
                SoundControl("Pan ${(edit.pan*100).toInt()}",edit.pan,-1f..1f) { edit=edit.copy(pan=it) }
                val end=edit.srcStart+edit.length
                SoundControl("Start ${edit.srcStart/48} ms",edit.srcStart.toFloat(),0f..s.frames.toFloat()) {
                    val start=it.toLong().coerceAtMost(end-2)
                    edit=edit.copy(srcStart=start,length=end-start)
                }
                SoundControl("End ${end/48} ms",end.toFloat(),0f..s.frames.toFloat()) { edit=edit.copy(length=(it.toLong()-edit.srcStart).coerceIn(2L,s.frames-edit.srcStart)) }
                SoundControl("Fade ${edit.fadeFrames/48} ms",edit.fadeFrames.toFloat(),0f..4800f) { edit=edit.copy(fadeFrames=it.toInt()) }
                if (edit.loop) SoundControl("Blend ${edit.crossfade/48} ms",edit.crossfade.toFloat(),0f..4800f) { edit=edit.copy(crossfade=it.toInt()) }
                if (pad<0) {
                    SoundControl("Attack ${attack.toInt()} ms",attack,1f..600f) { attack=it }
                    SoundControl("Release ${release.toInt()} ms",release,10f..2000f) { release=it }
                }
                Row(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                    Field(keyText,"Key / mode",Modifier.weight(1f)) { keyText=it; prefs.edit().putString(s.take+"key",it).apply() }
                    Field(bpm,"BPM",Modifier.weight(1f)) { bpm=it; prefs.edit().putString(s.take+"tempo",it).apply() }
                }
                if (s.category=="Loops") {
                    SoundControl("$bars bars",bars.toFloat(),1f..64f) { bars=it.roundToInt() }
                    val measured=(bars*60.0*SAMPLE_RATE*c.song.beatsPerBar/edit.length).roundToInt()
                    Strip {
                        SoundButton("Use trim · $measured BPM",enabled=measured in 30..300) {
                            bpm=measured.toString(); prefs.edit().putString(s.take+"tempo",bpm).apply()
                        }
                        Text("Set song BPM to follow this loop",style=DimStyle)
                    }
                }
                Strip {
                    SoundButton("Set song BPM",enabled=!busy && (bpm.toIntOrNull() ?: 0) in 30..300) { c.setTempo(bpm.toFloat()) }
                    SoundButton(if(origin) "At start" else "At playhead",origin) { origin=!origin }
                    SoundButton("Place audio",enabled=!busy) { c.placeSounds(listOf(edit),if(origin) 0L else c.playheadFrame); close() }
                    val stems=sounds.filter { it.kit==s.kit && it.folder==s.folder }
                    if (s.category=="Stems") SoundButton(if(confirm=="stems") "Confirm stems" else "Place ${stems.size} stems",enabled=stems.size<=32 && !busy) {
                        if (confirm=="stems") { c.placeSounds(stems.map { it.bind() },if(origin) 0L else c.playheadFrame); close() }
                        else { confirm="stems"; notice="All files in this folder · original timing" }
                    }
                }
                Text("Placement keeps original speed and audio, using the trim only. Stems keep leading silence.",style=DimStyle)
            }
        }
        if (s!=null) {
            if (trying && !busy) Strip {
                if (pad<0) {
                    for (key in edit.rootNote..minOf(127,edit.rootNote+12)) {
                        SoundButton(noteName(key),key==edit.rootNote) { tryKey(key,.8f) }
                    }
                } else for (vel in listOf(32,64,96,127)) {
                    SoundButton("Hit $vel") { player.play(edit,velocity=vel/127f) }
                }
            }
            Row(Modifier.fillMaxWidth().height(30.dp).background(Colors.well).padding(horizontal=7.dp),
                verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(7.dp)) {
                Text(s.name,Modifier.weight(1f),style=NameStyle.copy(color=Colors.text,fontSize=11.sp),maxLines=1,overflow=TextOverflow.Ellipsis)
                val ink=Colors.accent
                Canvas(Modifier.width(84.dp).height(25.dp)) {
                    s.peaks.forEachIndexed { i,v ->
                        val x=i*size.width/s.peaks.size
                        val h=size.height*.48f*v/100
                        drawLine(ink,Offset(x,size.height/2-h),Offset(x,size.height/2+h),1.5f)
                    }
                }
                Text(if (pad>=0) padLabel(pad) else noteName(edit.rootNote)+" · "+s.confidence+"%",style=MonoStyle.copy(color=ink,fontSize=10.sp))
            }
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(5.dp)) {
                SoundButton(if (confirm=="keys" || confirm=="pad$pad") "Replace" else "Load",true,!blocked && !waiting) { load() }
                Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(5.dp)) {
                    SoundButton("▶",enabled=!busy) { player.play(edit) }
                    SoundButton("Stop") { stop() }
                    SoundButton(if(pad<0) "Try keys" else "Try pads",trying,!busy) { player.stop(); trying=!trying; waiting=false }
                    SoundButton("Assign",mapping) { mapping=!mapping; details=false; waiting=false; confirm="" }
                    SoundButton("Edit",details) { details=!details; mapping=false; waiting=false; confirm="" }
                }
            }
        }
    }
}

private fun padLabel(i: Int) = (if (i<8) "A" else "B") + (i%8+1)
