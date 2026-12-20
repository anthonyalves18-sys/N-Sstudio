package org.paw.app.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.*
import kotlinx.coroutines.*
import org.json.JSONObject
import org.paw.app.*
import org.paw.app.model.*
import kotlin.math.*

internal val traceColors = listOf(Ceramic.cyan, Ceramic.amber, Color(0xFFBAA1FF), Color(0xFF80D99B),
    Color(0xFFFF899B), Color(0xFF8AB4FF), Color(0xFFEAF28F), Color(0xFFEEACFF))

@Composable
internal fun AnalysisWindow(c: SongController, ui: SongUi, tl: TimelineState) {
    val song = c.song
    val tracks = listOf(song.master) + song.tracks.filter { it.clips.isNotEmpty() }
    val selection = c.selectedClip
    val clip = selection?.let { (t,id) -> song.track(t)?.clips?.find { it.id == id && !it.isPattern } }
    val scope = rememberCoroutineScope()
    var primary by remember { mutableIntStateOf(ui.analysisTrack?.takeIf { id -> tracks.any { it.id == id } } ?: MASTER_TRACK_ID) }
    var isolated by remember { mutableStateOf(false) }
    var overlays by remember { mutableStateOf(emptyList<Int>()) }
    var tap by remember { mutableStateOf(Tap.Post) }
    var fft by remember { mutableIntStateOf(4096) }
    var voice by remember { mutableStateOf(false) }
    var from by remember { mutableStateOf("0") }
    fun time(f: Long) = (f.toDouble()/song.sampleRate).fixed(6)
    var until by remember { mutableStateOf(time(song.endFrame)) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var setup by remember { mutableStateOf(true) }
    val result = ui.analysis
    fun close() { ui.analyzing = false; ui.analysisTrack = null }
    StudioSheet("Mix Analysis   /   Offline", ::close, 864.dp) {
        if (setup) {
            ToolStrip {
                tracks.forEach { t ->
                    KeyCap(if (t.id == MASTER_TRACK_ID) "Mix / master" else t.name, primary == t.id && !isolated) {
                        primary = t.id
                        overlays = overlays - primary
                        isolated = false
                    }
                }
                if (clip != null) KeyCap("Selected clip",isolated) {
                    primary = selection.first
                    overlays = overlays-primary
                    isolated = true
                    from = time(clip.start)
                    until = time(clip.end)
                }
            }
            ToolStrip {
                Tap.entries.forEach { option -> KeyCap(option.label,option == tap) { tap = option } }
                for (n in listOf(4096,8192)) KeyCap("FFT " + n,fft == n) { fft = n }
                if (primary != MASTER_TRACK_ID) KeyCap("Solo voice",voice) { voice = !voice }
            }
            Text(if (primary == MASTER_TRACK_ID) "Pre = full mix feeding the master. Post = master output."
                else "Pre = clip gain before tuning and inserts. Post = solo track after FX and fader.", style = DimStyle)
            ToolStrip {
                Text("OVERLAY", style = LabelStyle)
                tracks.filter { it.id != primary }.forEach { t ->
                    KeyCap(t.name,t.id in overlays, t.id in overlays || overlays.size < 3) {
                        overlays = if (t.id in overlays) overlays-t.id else overlays+t.id
                    }
                }
            }
            ToolStrip {
                KeyCap("Whole song") { from = "0"; until = time(song.endFrame) }
                KeyCap("Loop", enabled = song.loopEnd > song.loopStart) { from = time(song.loopStart); until = time(song.loopEnd) }
                if (clip != null) KeyCap("Clip time") { from = time(clip.start); until = time(clip.end) }
                KeyCap("From head") { from = time(c.playheadFrame) }
            }
            StudioInput("Start (s)", from) { from = it }
            StudioInput("End (s)", until) { until = it }
            val a = from.secondsFrame(song.sampleRate)
            val b = until.secondsFrame(song.sampleRate)
            val canRun = !busy && c.engineerIdle() && a != null && b != null && a < b && b <= song.endFrame+RATE*120
            ToolStrip {
                if (c.status.transport != TRANSPORT_STOPPED) KeyCap("Stop transport") { c.stopAll() }
                KeyCap(if (busy) "Analyzing…" else "Analyze",true,canRun) {
                    if (a == null || b == null) return@KeyCap
                    val config = AnalysisRequest(primary, if (isolated) clip?.id else null, overlays, Span(a,b),tap,fft,voice)
                    busy = true
                    error = ""
                    scope.launch {
                        try {
                            ui.analysis = c.analyze(config)
                            ui.scannedSong = song
                            setup = false
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { error = e.message ?: "Analysis failed" }
                        finally { busy = false }
                    }
                }
                if (result != null) KeyCap("Last scan") { setup = false }
            }
            if (error.isNotEmpty()) Text(error,style = DimStyle.copy(color = Colors.red))
            if (song.endFrame == 0L) Text("Record or import audio first.",style = DimStyle)
            if (a == null || b == null || b <= a || b > song.endFrame + RATE*120)
                Text("Choose a nonempty range ending within 120 s of the last clip.",style = DimStyle)
        } else if (result != null) {
            val s = result.request.span
            ToolStrip {
                KeyCap("New scan") { setup = true }
                Text((s.from.toDouble()/RATE).fixed(3) + " – " + (s.until.toDouble()/RATE).fixed(3) +
                    " s   ·   FFT " + result.request.resolution,style = MonoDimStyle)
            }
            if (ui.scannedSong != song) Text("Mix changed since this scan. Analyze again for current levels.",style = DimStyle.copy(color=Colors.warn))
            AnalysisReport(result, seek = { frame ->
                close()
                ui.mode = SongMode.Tracks
                ui.close()
                c.seek(frame)
                tl.showFrame(frame)
            }, eq = { trace,hz ->
                val t = c.song.track(trace.id)
                if (t != null) {
                    val slot = t.effects.indexOfFirst { it.pluginId == "builtin:nos_eq7" }
                    close()
                    selectTrack(c,ui,t.id)
                    ui.panel = SongPanel.Inspector(t.id,InspectorTab.Fx)
                    if (slot >= 0) {
                        ui.eqFocus = t.id to hz
                        ui.plugin = OpenFx(t.id,slot,"builtin:nos_eq7")
                    } else c.message = "Add EQ-7 to " + t.name + " to see the spectrum there."
                }
            })
        }
    }
}

internal fun DrawScope.drawSpectrumLine(values: FloatArray, color: Color, floor: Float = -96f, weight: Float = 1.35f) {
    val path = Path()
    values.forEachIndexed { i, level ->
        val y = (level/floor).coerceIn(0f,1f)*size.height
        val x = i.toFloat()*size.width/values.lastIndex
        if (i == 0) path.moveTo(x,y) else path.lineTo(x,y)
    }
    drawPath(path,color,style=Stroke(weight.dp.toPx()))
}

@Composable
internal fun AnalysisReport(scan: Scan, seek: (Long)->Unit, eq: (Trace, Float)->Unit) {
    val lines = scan.traces
    var focus by remember(scan) { mutableIntStateOf(0) }
    var smooth by remember { mutableIntStateOf(0) }
    var hold by remember { mutableStateOf(false) }
    var overlap by remember { mutableStateOf(false) }
    var freeze by remember { mutableStateOf(false) }
    var average by remember { mutableStateOf(true) }
    var bucket by remember(scan) { mutableIntStateOf(0) }
    var cursor by remember { mutableIntStateOf(203) }
    val chosen = lines[focus]
    val spec = chosen.spectrum
    val hz = spectrumHz(cursor.toFloat())
    val readAt = scan.request.span.from + bucket.toLong()*spec.sliceFrames
    LaunchedEffect(freeze,average,scan) {
        if (!freeze && !average) while (isActive) {
            delay(maxOf(30L,spec.sliceFrames*1000L/RATE))
            bucket = (bucket+1)%spec.slices.size
        }
    }
    val curves = remember(scan, bucket, smooth, average) {
        lines.map { t -> smoothSpectrum(if (average) t.spectrum.mean else t.spectrum.slices[bucket], smooth) }
    }
    ToolStrip {
        KeyCap(if (average) "Average" else "Scan",true) { average = !average; freeze = false }
        KeyCap(if (freeze) "Resume" else "Freeze",freeze,!average) { freeze = !freeze }
        KeyCap("Peak hold",hold) { hold = !hold }
        KeyCap("Smooth " + when (smooth) { 0 -> "off"; 2 -> "1/8 oct"; else -> "1/3 oct" }) {
            smooth = when (smooth) { 0 -> 2; 2 -> 6; else -> 0 }
        }
        if (lines.size>1) KeyCap("Overlap",overlap) { overlap = !overlap }
        KeyCap("Open FX / EQ-7") { eq(chosen,hz) }
    }
    Column(Modifier.background(Ceramic.graphite).padding(8.dp), verticalArrangement=Arrangement.spacedBy(4.dp)) {
        ToolStrip {
            Text(hz.fixed(1)+" Hz  ",style = MonoStyle.copy(color=Ceramic.porcelain))
            lines.forEachIndexed { i,t ->
                val value = curves[i][cursor]
                Text((if (focus == i) "● " else "○ ") + t.title + "  " + (if (value <= -119.9f) "—" else value.fixed(1)) + " dBFS",
                    Modifier.clickable { focus=i }.padding(3.dp),style=MonoStyle.copy(color=traceColors[i],fontSize=10.sp))
            }
        }
        Row(Modifier.fillMaxWidth().height(176.dp)) {
            Column(Modifier.width(28.dp).fillMaxHeight(),verticalArrangement=Arrangement.SpaceBetween) {
                listOf("0","−24","−48","−72","−96").forEach {
                    Text(it, style=MonoDimStyle.copy(color=Ceramic.silver,fontSize=9.sp))
                }
            }
            Column(Modifier.weight(1f)) {
                Canvas(Modifier.fillMaxWidth().weight(1f).clipToBounds().background(Color(0xFF10161E)).pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        fun pick(x: Float) { cursor = ((COLUMNS-1)*x/size.width).roundToInt().coerceIn(0,COLUMNS-1) }
                        pick(down.position.x)
                        down.consume()
                        drag(down.id) { change -> pick(change.position.x); change.consume() }
                    }
                }) {
                    for (i in 0..4) {
                        val y = size.height*i/4
                        drawLine(Ceramic.slate.copy(alpha=.4f),Offset(0f,y),Offset(size.width,y))
                    }
                    for (f in listOf(20,50,100,200,500,1000,2000,5000,10000,20000)) {
                        val x = log10(f/20f)*size.width/3f
                        drawLine(Ceramic.slate.copy(alpha=.4f),Offset(x,0f),Offset(x,size.height))
                    }
                    if (overlap) for (j in 0 until COLUMNS) {
                        val l = curves[focus][j]
                        val other = curves.indices.filter { it != focus }.maxOfOrNull { curves[it][j] } ?: -120f
                        if (min(l,other)>-60f) {
                            val x = j*size.width/(COLUMNS-1)
                            drawLine(Ceramic.red.copy(alpha=.26f),Offset(x,size.height),
                                Offset(x,-min(l,other)*size.height/96),size.width/COLUMNS+1f)
                        }
                    }
                    lines.forEachIndexed { i, trace ->
                        if (hold) drawSpectrumLine(trace.spectrum.hold,traceColors[i].copy(alpha=.45f),weight=.85f)
                        drawSpectrumLine(curves[i],traceColors[i],weight=if (i==focus) 1.65f else 1.1f)
                    }
                    val x = cursor*size.width/(COLUMNS-1)
                    drawLine(Ceramic.porcelain,Offset(x,0f),Offset(x,size.height),1.dp.toPx())
                }
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                    listOf("20","63","200","632","2k","6.3k","20k").forEach {
                        Text(it,style=MonoDimStyle.copy(color=Ceramic.silver,fontSize=9.sp))
                    }
                }
            }
        }
    }
    if (!average) ToolStrip {
        KeyCap("‹") { freeze=true; bucket=(bucket-1).coerceAtLeast(0) }
        KeyCap("›") { freeze=true; bucket=(bucket+1).coerceAtMost(spec.slices.lastIndex) }
        Text((readAt.toDouble()/RATE).fixed(3)+" s",style=MonoStyle)
        KeyCap("Go to time") { seek(readAt) }
    }
    if (overlap) Text("Shading marks shared energy above −60 dBFS in the displayed curves. Overlap alone cannot establish masking.",style=DimStyle)
    ToolStrip {
        lines.forEachIndexed { i,t -> KeyCap(t.title,focus==i) { focus=i } }
    }
    MeterReadout(chosen, scan.request.span, seek) { freq ->
        cursor = (log10(freq/20f)*(COLUMNS-1)/3).roundToInt().coerceIn(0,COLUMNS-1)
    }
}

@Composable
private fun MeterReadout(trace: Trace, span: Span, seek: (Long)->Unit, mark: (Float)->Unit) {
    val r = trace.reading
    val s = trace.spectrum
    val raw = trace.source
    val m = remember(r) { JSONObject(r.metrics) }
    @Composable fun row(title: String, value: String) {
        Row(Modifier.fillMaxWidth().background(Colors.raised).padding(horizontal=7.dp,vertical=4.dp)) {
            Text(title,Modifier.weight(1f),style=DimStyle)
            Text(value,style=MonoStyle)
        }
    }
    val signal = r.peak>0
    fun db(key: String) = if (signal) m.getDouble(key).fixed() else "—"
    val short = m.getJSONArray("shortLUFS_3s_step1s")
    val loudest = (0 until short.length()).maxByOrNull { short.getDouble(it) }
    row("Integrated", if (r.lufs <= -70.0) "—" else r.lufs.fixed()+" LUFS")
    row("Short-term max · 3 s", if (loudest == null || !signal) "—" else short.getDouble(loudest).fixed()+" LUFS")
    row("Sample peak",db("samplePeakDBFS")+" dBFS")
    row("True peak · 4× estimate",if (signal) r.estimatedPeakDB().fixed()+" dBTP" else "—")
    row("RMS",db("rmsDBFS")+" dBFS")
    row("Crest factor",db("crestDB")+" dB")
    row("Dynamics · 100 ms RMS P90−P10",if (span.size < RATE || !signal) "—"
        else (m.getDouble("p90_100msRmsDB")-m.getDouble("p10_100msRmsDB")).fixed()+" dB")
    row("Stereo correlation",if (m.optBoolean("correlationDefined")) db("correlation") else "—")
    row("Mono fold-down change",db("monoCompatibilityLossDB")+" dB")
    if (raw != null) {
        val sourceLabel = if (raw.confirmedClipRuns > 0) "Clipping evidence" else raw.classification.label
        Text("Source windows   ·   " + sourceLabel + "   ·   " + raw.confirmedClipRuns + " near-rail runs",
            style = BodyStyle.copy(color = if (raw.confirmedClipRuns > 0) Colors.red else Colors.dim))
        if (raw.confirmedClipRuns > 0) Text("Source contains repeated same-sign samples at the digital limit. Lowering a fader cannot recover any information already lost upstream.",style=DimStyle)
        if (raw.floatOverFrames>0) Text("Float source above unity on " + raw.floatOverFrames + " frames. Gain reduction can recover float overs.",style = DimStyle)
    }
    val stats = trace.stats
    if (stats.overFrames>0) {
        Text("Processing overload on " + stats.overFrames + " frames before PCM conversion. Reduce the level and rescan. The plotted render is limited to 16-bit PCM.",style=BodyStyle.copy(color=Colors.red))
    } else Text("No output samples above unity before PCM conversion. Near-rail frames  " + r.clipped, style=DimStyle)
    if (r.estimatedPeakDB()>0) Text("Estimated intersample overs can occur even below digital full scale.",style=DimStyle.copy(color=Colors.warn))
    ToolStrip {
        if (stats.firstOver >= 0) KeyCap("First overload") { seek(stats.firstOver) }
        if (loudest != null && signal) KeyCap("Loudest 3 s") { seek(span.from+loudest*RATE) }
        if (s.highFrame != null) KeyCap("Strongest 5–10 kHz") { seek(span.from+s.highFrame) }
    }
    if (s.bands.isNotEmpty()) {
        Text("SPECTRAL ENERGY   /   % OF 20 Hz – 20 kHz",style=LabelStyle)
        val labels = listOf("20–100","100–300","300–1k","1–3k","3–5k","5–10k","10–20k")
        ToolStrip {
            s.bands.forEachIndexed { i, percent ->
                Column(Modifier.width(72.dp).background(Colors.raised).padding(5.dp)) {
                    Text(labels[i],style=MonoDimStyle)
                    Text(percent.fixed(1)+"%",style=MonoStyle)
                    Box(Modifier.fillMaxWidth((percent/100).toFloat().coerceIn(0f,1f)).height(3.dp).background(productionInk))
                }
            }
        }
        Text("5–10 kHz energy is a sibilance indicator on isolated vocals. Cymbals and distortion also contribute.",style=DimStyle)
    }
    val resonances = m.getJSONArray("resonantPeaks")
    if (s.dominantHz != null) {
        Text("Strongest FFT bin and local band peaks",style=NameStyle)
        ToolStrip {
            KeyCap(s.dominantHz.fixed(1)+" Hz") { mark(s.dominantHz.toFloat()) }
            for (i in 0 until resonances.length()) {
                val p = resonances.getJSONObject(i)
                KeyCap(p.getInt("hz").toString()+" Hz  +"+p.getDouble("promDB").fixed(1)+" dB") { mark(p.getInt("hz").toFloat()) }
            }
        }
        Text("Band prominence is relative to neighboring probes. Select a peak to position the cursor.",style=DimStyle)
    }
    m.optJSONArray("pitchPerSecond_medianHz_voiced50msCount_medianAbsStepCents")?.let { rows ->
        val cents = (0 until rows.length()).mapNotNull { rows.optJSONArray(it)?.optInt(2)?.takeIf { v -> v>=0 } }.sorted()
        row("Pitch · median within-second step",cents.getOrNull(cents.size/2)?.let { it.toString()+" ct / 50 ms" } ?: "—")
        Text("Monophonic estimate. Slides, vibrato and intended note changes contribute.",style=DimStyle)
    }
}
