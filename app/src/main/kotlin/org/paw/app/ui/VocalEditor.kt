package org.paw.app.ui
import androidx.compose.ui.graphics.drawscope.clipRect

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.paw.app.SongController
import org.paw.app.model.*
import org.paw.app.notes
import org.paw.app.medianPitch
import org.paw.app.relativeTarget
import org.paw.app.detectedRanges
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import kotlin.math.*

internal fun pitch(hz:Float)=69f+12f*log2(hz/440f)
internal fun noteLabel(m:Float):String {
    val n=m.roundToInt()
    val cents=((m-n)*100).roundToInt()
    return notes[n.mod(12)].substringBefore('/')+(n/12-1)+(if(cents==0) "" else " %+.0f ct".format(cents.toFloat()))
}

@Composable
internal fun ColumnScope.VocalEditor(c:SongController,t:Track,fx:Effect,focus:Long?=null,focusClip:Int?=null) {
    val clips=t.clips.filterNot { it.isPattern }.sortedBy { it.start }
    if(clips.isEmpty()) {
        Text("Record or import a vocal on this track first.",style=BodyStyle)
        return
    }
    var clipId by remember(t.id) { mutableStateOf(focusClip ?: c.selectedClip?.takeIf { it.first==t.id }?.second
        ?: clips.firstOrNull { c.playheadFrame in it.start until it.end }?.id) }
    val clip=clips.find { it.id==clipId } ?: clips.first()
    val sr=c.song.sampleRate
    if(clips.size>1) Choice("Clip",clips.mapIndexed { i,a -> "${i+1} · "+formatShortTime(a.start,sr) },clips.indexOf(clip)) {
        clipId=clips[it].id
    }
    key(t.id,clip.id,clip.srcStart,clip.length) {
        ClipEditor(c,t,fx,clip,sr,focus.takeIf {clip.id==focusClip})
    }
}

@Composable
private fun ColumnScope.ClipEditor(c:SongController,t:Track,fx:Effect,clip:Clip,sr:Int,focus:Long?) {
    val data=c.pitchData(t.id,clip.take)
    var source by remember { mutableStateOf<FloatArray?>(null) }
    LaunchedEffect(data) { if(data!=null) source=data }
    val trace=data ?: source
    if(trace==null) {
        Text(if(fx.bypass || fx.mix==0f || fx.values[2]==0f) "Turn Tune on with nonzero strength and wet mix to analyze." else "Waiting for vocal analysis…",style=BodyStyle)
        return
    }
    val regions=t.pitchRegions.filter { it.take==clip.take }
    val keyNote=fx.values[0].toInt()
    val scale=fx.values[1].toInt()
    var snap by remember { mutableIntStateOf(2) }
    var selection by remember { mutableStateOf<PitchRegion?>(null) }
    var saved by remember { mutableStateOf<PitchRegion?>(null) }
    var mode by remember { mutableIntStateOf(0) }
    var original by remember { mutableStateOf(true) }
    var output by remember { mutableStateOf(true) }
    var context by remember { mutableIntStateOf(1) }
    val start=clip.srcStart
    val end=start+clip.length
    fun select(r:PitchRegion?) { saved=r;selection=r }
    // Reconcile a removed or replaced lock after transport undo/redo.
    LaunchedEffect(t.pitchRegions) {
        val old=saved
        if(old!=null && old !in regions) select(regions.find { old.start in it.start until it.end })
    }
    fun quantize(v:Float)=if(snap==2) v.coerceIn(24f,96f)
        else snapped(v,keyNote,if(snap==0) scale else 0)
    val detected by produceState(emptyList<LongRange>(),trace,clip) {
        value=kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { detectedRanges(trace,clip,sr) }
    }
    fun choose(frame:Long) {
        val existing=regions.find { frame in it.start until it.end }
        if(existing!=null) { select(existing);return }
        val note=detected.find {frame in it}
        val half=sr*15L/100
        val a=maxOf(start,note?.first ?: (frame-half),regions.filter { it.end<=frame }.maxOfOrNull { it.end } ?: start)
        val b=minOf(end,note?.let { it.last+1 } ?: (frame+half),regions.filter { it.start>frame }.minOfOrNull { it.start } ?: end)
        val raw=medianPitch(trace,a,b)
        if(raw==null || b<=a) { select(null);mode=0;return }
        saved=null
        selection=PitchRegion(clip.take,a,b,quantize(raw))
    }
    var focused by remember {mutableStateOf(false)}
    LaunchedEffect(focus,detected) {
        if(!focused && focus!=null && focus in clip.start until clip.end && detected.isNotEmpty()) {
            choose(start+focus-clip.start)
            focused=true
        }
    }
    fun lock(r:PitchRegion) {
        val base=t.pitchRegions.filterNot { it==saved }
        c.editPitch(t.id,base.overlay(r))
        select(r)
    }
    val r=selection
    Row(Modifier.horizontalScroll(rememberScrollState()).height(34.dp),horizontalArrangement=Arrangement.spacedBy(5.dp),verticalAlignment=Alignment.CenterVertically) {
        for(dir in listOf(-1,1)) {
            val note=if(dir<0) detected.lastOrNull {it.last<(r?.start ?: end)}
                else detected.firstOrNull {it.first>=(r?.end ?: start)}
            AppButton(if(dir<0) "‹ Note" else "Note ›",{note?.let {choose((it.first+it.last)/2)}},enabled=note!=null,padding=5.dp)
        }
        AppButton(if(fx.bypass) "Enable Tune" else "Bypass Tune",{
            c.setEffectState(t.id,0,!fx.bypass,fx.mix)
        },padding=5.dp)
        AppButton("Undo",{c.undo()},enabled=c.canUndo,padding=5.dp)
        AppButton("Redo",{c.redo()},enabled=c.canRedo,padding=5.dp)
        Toggle("Source",original,Colors.dim,{original=!original},size=28.dp)
        Toggle("Output",output,Colors.accent,{output=!output},size=28.dp)
        Text(when {
            fx.bypass || fx.mix==0f -> "Dry playback"
            data==null -> "Waiting for current output"
            else -> "Cyan measured · White target"
        },style=DimStyle)
        if(clipsShareTake(t,clip)) Text("Shared take edits",style=NameStyle)
    }
    PitchPlot(trace,output && data!=null,original,clip,sr,keyNote,scale,regions,r,mode,
        {c.playheadFrame},{ choose(it) },{ a,b,m ->
            val current=selection
            if(current!=null && b>a) selection=current.copy(start=a,end=b,midi=if(mode==3) quantize(m) else current.midi)
        },Modifier.weight(1f).fillMaxWidth())
    if(r==null) {
        Text("Tap a voiced phrase to select it. Pinch to zoom and drag to pan.",style=BodyStyle)
        return
    }
    val raw=remember(trace,r.start,r.end) {medianPitch(trace,r.start,r.end)}
    val measured=remember(data,r.start,r.end) {data?.let {medianPitch(it,r.start,r.end,true)}}
    val offset=raw?.let { ((r.midi-it)*100).roundToInt() }
    var entry by remember(r) {mutableStateOf<String?>(null)}
    if(raw!=null && entry!=null) {
        val target=entry?.toIntOrNull()?.let {relativeTarget(raw,it)}
        AlertDialog(onDismissRequest={entry=null},title={Text("Cents from original")},
            text={OutlinedTextField(entry.orEmpty(),{entry=it},singleLine=true,isError=target==null,
                label={Text(target?.let {noteLabel(it)} ?: "Enter signed whole cents in range")})},
            confirmButton={AppButton("Apply",{if(target!=null) lock(r.copy(midi=target));entry=null},enabled=target!=null)},
            dismissButton={AppButton("Cancel",{entry=null})})
    }
    Row(Modifier.horizontalScroll(rememberScrollState()).height(32.dp),verticalAlignment=Alignment.CenterVertically,
        horizontalArrangement=Arrangement.spacedBy(6.dp)) {
        InsetReadoutBox("Original "+(raw?.let {noteLabel(it)} ?: "—"))
        for(step in listOf(-10,-1,0,1,10)) {
            val target=if(raw!=null && offset!=null) relativeTarget(raw,offset+step) else null
            AppButton(if(step==0) offset?.let {"%+d ct".format(it)} ?: "—" else "%+d".format(step),{
                if(step==0) entry=offset.toString() else if(target!=null) lock(r.copy(midi=target))
            },enabled=if(step==0) raw!=null else target!=null,filled=step==0,padding=5.dp)
        }
        InsetReadoutBox("Target "+noteLabel(r.midi))
        InsetReadoutBox("Rendered "+(measured?.let {noteLabel(it)} ?: "—"),accentColor=Colors.accent)
        AppButton("Center note",{lock(r.copy(midi=round(r.midi)))},padding=6.dp)
    }
    Row(Modifier.horizontalScroll(rememberScrollState()).height(36.dp),verticalAlignment=Alignment.CenterVertically,
        horizontalArrangement=Arrangement.spacedBy(5.dp)) {
        Text((if(r==saved) "Locked   " else "Draft   ")+noteLabel(r.midi),style=MonoStyle)
        for(d in listOf(-1,1)) AppButton(if(d<0) "↓" else "↑",{
            val m=if(snap==2) (r.midi+d*.01f).coerceIn(24f,96f)
                else snapped(r.midi,keyNote,if(snap==0) scale else 0,d)
            lock(r.copy(midi=m))
        },Modifier.width(32.dp),padding=0.dp,fontSize=16.sp)
        AppButton("Lock",{lock(r)},filled=true,padding=8.dp)
        AppButton("Reset to AutoPitch",{
            c.editPitch(t.id,t.pitchRegions.filterNot { it==saved })
            select(null)
            mode=0
        },padding=8.dp)
        AppButton("Clear",{select(null);mode=0},padding=6.dp)
        val padding=sr.toLong()*(1 shl context)/2
        AppButton("Loop phrase",{
            val a=(clip.start+r.start-start-padding).coerceAtLeast(0)
            c.setLoopRegion(a,maxOf(a+sr,clip.start+r.end-start+padding))
            c.seek(a)
            if(c.status.transport==org.paw.app.TRANSPORT_STOPPED) c.playPause()
        },enabled=(data!=null || fx.bypass) && !c.status.recording && !c.status.recPending,padding=8.dp)
        Toggle("Solo",t.solo,Colors.green,{c.updateTrack(t.id){it.copy(solo=!it.solo)}})
        Text("%.2f – %.2f s".format((clip.start+r.start-start).toFloat()/sr,(clip.start+r.end-start).toFloat()/sr),style=MonoStyle)
    }
    Row(Modifier.horizontalScroll(rememberScrollState()).height(38.dp),verticalAlignment=Alignment.CenterVertically,
        horizontalArrangement=Arrangement.spacedBy(8.dp)) {
    Box(Modifier.width(174.dp)) { Choice("Gesture",listOf("Pan / zoom","Start","End","Pitch"),mode) { mode=it } }
    if(mode==1 || mode==2) Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        for(d in listOf(-1,1)) AppButton(if(d<0) "−10 ms" else "+10 ms",{
            val diff=d*sr/100L
            if(mode==1 && r.end>start) selection=r.copy(start=(r.start+diff).coerceIn(start,r.end-1))
            if(mode==2 && r.start<end) selection=r.copy(end=(r.end+diff).coerceIn(r.start+1,end))
        })
    }
    Box(Modifier.width(170.dp)) { Choice("Snap",listOf("In key","Semitone","Fine"),snap) { snap=it } }
    Box(Modifier.width(126.dp)) { Choice("Strength",listOf("0%","25%","50%","75%","100%"),r.strength/25) { lock(r.copy(strength=it*25)) } }
    val timings=listOf(10,30,70,120,200,350)
    Box(Modifier.width(196.dp)) { Choice("Smooth transition",timings.map { "$it ms" },timings.indexOf(r.smoothMs)) { lock(r.copy(smoothMs=timings[it])) } }
    val next=regions.find { it.start==r.end }
    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        AppButton("Split",{
            val mid=(r.start+r.end)/2
            val left=r.copy(end=mid)
            c.editPitch(t.id,t.pitchRegions.overlay(left).overlay(r.copy(start=mid)))
            select(left)
        },enabled=r==saved && r.end-r.start>sr/20)
        AppButton("Merge next",{ if(next!=null) lock(r.copy(end=next.end)) },enabled=r==saved && next!=null)
    }
    Box(Modifier.width(146.dp)) { Choice("Loop context",listOf("0.5 s","1 s","2 s","4 s"),context) { context=it } }
    }
}

private fun clipsShareTake(t:Track,clip:Clip)=t.clips.any { it.id!=clip.id && it.take==clip.take }
