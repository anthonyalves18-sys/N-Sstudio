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
import kotlin.math.*

internal fun pitch(hz:Float)=69f+12f*log2(hz/440f)
internal fun noteLabel(m:Float):String {
    val n=m.roundToInt()
    val cents=((m-n)*100).roundToInt()
    return notes[n.mod(12)].substringBefore('/')+(n/12-1)+(if(cents==0) "" else " %+.0f ct".format(cents.toFloat()))
}

@Composable
internal fun VocalEditor(c:SongController,t:Track,fx:Effect) {
    val clips=t.clips.filterNot { it.isPattern }.sortedBy { it.start }
    if(clips.isEmpty()) {
        Text("Record or import a vocal on this track first.",style=BodyStyle)
        return
    }
    var clipId by remember(t.id) { mutableStateOf(c.selectedClip?.takeIf { it.first==t.id }?.second
        ?: clips.firstOrNull { c.playheadFrame in it.start until it.end }?.id) }
    val clip=clips.find { it.id==clipId } ?: clips.first()
    val sr=c.song.sampleRate
    if(clips.size>1) Choice("Clip",clips.mapIndexed { i,a -> "${i+1} · "+formatShortTime(a.start,sr) },clips.indexOf(clip)) {
        clipId=clips[it].id
    }
    key(t.id,clip.id,clip.srcStart,clip.length) {
        val data=c.pitchData(t.id,clip.take)
        var source by remember { mutableStateOf<FloatArray?>(null) }
        LaunchedEffect(data) { if(data!=null) source=data }
        val trace=data ?: source
        if(trace==null) {
            Text(if(fx.bypass || fx.mix==0f || fx.values[2]==0f) "Turn Tune on with nonzero strength and wet mix to analyze." else "Waiting for vocal analysis…",style=BodyStyle)
            return@key
        }
        val regions=t.pitchRegions.filter { it.take==clip.take }
        val keyNote=fx.values[0].toInt()
        val scale=fx.values[1].toInt()
        var snap by remember { mutableIntStateOf(0) }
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
        fun choose(frame:Long) {
            val existing=regions.find { frame in it.start until it.end }
            if(existing!=null) { select(existing);return }
            val hop=trace[0].toInt()
            val i=(frame/hop).toInt()
            val n=(trace.size-1)/3
            val voiced=(maxOf(0,i-15)..minOf(i+15,n-1)).map { trace[1+2*it] }.filter { it>0 }.sorted()
            if(voiced.isEmpty()) { select(null);mode=0;return }
            val half=sr*15L/100
            val a=maxOf(start,frame-half,regions.filter { it.end<=frame }.maxOfOrNull { it.end } ?: start)
            val b=minOf(end,frame+half,regions.filter { it.start>frame }.minOfOrNull { it.start } ?: end)
            if(b<=a) return
            saved=null
            selection=PitchRegion(clip.take,a,b,quantize(pitch(voiced[voiced.size/2])))
        }
        fun lock(r:PitchRegion) {
            val base=t.pitchRegions.filterNot { it==saved }
            c.editPitch(t.id,base.overlay(r))
            select(r)
        }
        val r=selection
        Row(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
            Toggle("Source",original,Colors.dim,{original=!original})
            Toggle("Output",output,Colors.accent,{output=!output})
            AppButton("Clear",{select(null);mode=0},padding=6.dp)
        }
        PitchPlot(trace,output && data!=null,original,clip,sr,keyNote,scale,regions,r,mode,
            {c.playheadFrame},::choose,{ a,b,m ->
                val current=selection ?: return@PitchPlot
                if(b>a) selection=current.copy(start=a,end=b,midi=quantize(m))
            })
        Text(if(data==null) "Source only · waiting for current output" else
            "Slate source   ·   Cyan measured output   ·   Dashed target",style=DimStyle)
        if(r==null) {
            Text("Tap a voiced phrase to select it. Pinch to zoom and drag to pan.",style=BodyStyle)
            return@key
        }
        Text((if(r==saved) "Locked   " else "Draft   ")+noteLabel(r.midi)+
            "   %.2f – %.2f s".format((r.start-start).toFloat()/sr,(r.end-start).toFloat()/sr),style=MonoStyle)
        Choice("Gesture",listOf("Pan / zoom","Start","End","Pitch"),mode) { mode=it }
        if(mode==1 || mode==2) Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            for(d in listOf(-1,1)) AppButton(if(d<0) "−10 ms" else "+10 ms",{
                val diff=d*sr/100L
                if(mode==1 && r.end>start) selection=r.copy(start=(r.start+diff).coerceIn(start,r.end-1))
                if(mode==2 && r.start<end) selection=r.copy(end=(r.end+diff).coerceIn(r.start+1,end))
            })
        }
        Choice("Snap",listOf("Scale","Chromatic","Free"),snap) { snap=it }
        Row(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
            for(d in listOf(-1,1)) AppButton(if(d<0) "↓" else "↑",{
                val m=if(snap==2) (r.midi+d*.1f).coerceIn(24f,96f)
                    else snapped(r.midi,keyNote,if(snap==0) scale else 0,d)
                lock(r.copy(midi=m))
            },Modifier.width(48.dp),padding=0.dp,fontSize=20.sp)
            AppButton("Lock",{lock(r)},filled=true,padding=8.dp)
            AppButton("Reset",{
                c.editPitch(t.id,t.pitchRegions.filterNot { it==saved })
                select(null)
            },padding=8.dp)
        }
        Text("Shifts are limited to one octave. Arrows lock a new note. Drag in Start, End or Pitch mode, then tap Lock. Edits affect all uses of this take on this track.",style=DimStyle)
        Choice("Strength",listOf("0%","25%","50%","75%","100%"),r.strength/25) { lock(r.copy(strength=it*25)) }
        val timings=listOf(10,30,70,120,200,350)
        Choice("Smooth transition",timings.map { "$it ms" },timings.indexOf(r.smoothMs)) { lock(r.copy(smoothMs=timings[it])) }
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
        Choice("Loop context",listOf("0.5 s","1 s","2 s","4 s"),context) { context=it }
        val padding=sr.toLong()*(1 shl context)/2
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            AppButton("Loop phrase",{
                val a=(clip.start+r.start-start-padding).coerceAtLeast(0)
                c.setLoopRegion(a,maxOf(a+sr,clip.start+r.end-start+padding))
                c.seek(a)
            },padding=8.dp)
            Toggle("Solo",t.solo,Colors.green,{c.updateTrack(t.id){it.copy(solo=!it.solo)}})
        }
        Text("Press Play to audition. Use Loop to stop repeating. The On switch compares against dry audio.",style=DimStyle)
    }
}
