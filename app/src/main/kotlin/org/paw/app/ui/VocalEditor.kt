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

private fun pitch(hz:Float)=69f+12f*log2(hz/440f)
private fun noteLabel(m:Float):String {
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
            if(voiced.isEmpty()) { select(null);return }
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
        Text("Arrows lock a new note. Drag in Start, End or Pitch mode, then tap Lock. Edits affect all uses of this take on this track.",style=DimStyle)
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

// Interleaved source Hz / intended note, followed by measured output Hz.
@Composable
internal fun PitchPlot(trace:FloatArray,output:Boolean,original:Boolean,clip:Clip,sr:Int,
                       keyNote:Int,scale:Int,regions:List<PitchRegion>,selection:PitchRegion?,mode:Int,
                       playhead:()->Long,choose:(Long)->Unit,change:(Long,Long,Float)->Unit) {
    val hop=trace[0].toInt()
    val n=(trace.size-1)/3
    val start=clip.srcStart
    val end=start+clip.length
    var span by remember { mutableFloatStateOf(minOf(clip.length.toFloat(),sr*5f)) }
    var origin by remember { mutableFloatStateOf(start.toFloat()) }
    val incoming by rememberUpdatedState(selection)
    val update by rememberUpdatedState(change)
    val tap by rememberUpdatedState(choose)
    val tick=remember { android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        typeface=android.graphics.Typeface.MONOSPACE
    } }
    val mid=remember(trace,start,end) {
        val voiced=(maxOf(0,(start/hop).toInt()) until minOf(n,(end/hop).toInt())).map {trace[2*it+1]}
            .filter { it>0 }.sorted()
        if(voiced.isEmpty()) 60 else pitch(voiced[voiced.size/2]).roundToInt()
    }
    var centerNote by remember(mid) { mutableIntStateOf(mid) }
    val rows=16
    val low=centerNote-rows/2
    Canvas(Modifier.fillMaxWidth().height(248.dp).clip(RoundedCornerShape(14.dp))
        .background(Ceramic.graphite)
        .pointerInput(mode,start,end) {
            detectTapGestures { pos ->
                val left=40.dp.toPx()
                if(pos.x>left) tap((origin+span*(pos.x-left)/(size.width-left)).toLong().coerceIn(start,end-1))
            }
        }
        .pointerInput(mode,start,end) {
            if(mode==0) detectTransformGestures { focus,pan,zoom,_ ->
                val w=(size.width-40.dp.toPx()).coerceAtLeast(1f)
                val next=(span/zoom).coerceIn(minOf(sr*.25f,clip.length.toFloat()),clip.length.toFloat())
                origin=(origin+(span-next)*(focus.x-40.dp.toPx())/w-pan.x*next/w)
                    .coerceIn(start.toFloat(),maxOf(start.toFloat(),end-next))
                span=next
            } else {
                var delta=Offset.Zero
                var base:PitchRegion?=null
                detectDragGestures(onDragStart={base=incoming;delta=Offset.Zero}) { e,d ->
                    e.consume()
                    delta+=d
                    val r=base ?: return@detectDragGestures
                    val diff=(delta.x*span/(size.width-40.dp.toPx()).coerceAtLeast(1f)).toLong()
                    when(mode) {
                        1 -> if(r.end>start) update((r.start+diff).coerceIn(start,r.end-1),r.end,r.midi)
                        2 -> if(r.start<end) update(r.start,(r.end+diff).coerceIn(r.start+1,end),r.midi)
                        3 -> update(r.start,r.end,r.midi-delta.y*rows/size.height)
                    }
                }
            }
        }) {
        val left=40.dp.toPx()
        val w=size.width-left
        val h=size.height-18.dp.toPx()
        fun x(frame:Long)=left+(frame-origin)/span*w
        fun y(m:Float)=h-(m-low)*h/rows
        tick.textSize=10.sp.toPx()
        for(note in low+1 until low+rows) {
            val ok=allowedNote(note,keyNote,scale)
            val py=y(note.toFloat())
            drawLine(Ceramic.silver.copy(alpha=if(ok) .15f else .05f),Offset(left,py),Offset(size.width,py))
            tick.color=(if(ok) Ceramic.porcelain else Ceramic.slate).toArgb()
            drawContext.canvas.nativeCanvas.drawText(noteLabel(note.toFloat()),6.dp.toPx(),py+3.dp.toPx(),tick)
        }
        for(i in 0..3) {
            val px=left+w*i/4
            tick.color=Ceramic.silver.toArgb()
            drawContext.canvas.nativeCanvas.drawText("%.2fs".format((origin-start+span*i/4)/sr),px,size.height-4.dp.toPx(),tick)
        }
        clipRect(left,0f,size.width,h) {
            for(r in regions) {
                drawRect(Ceramic.cyan.copy(alpha=.1f),Offset(x(r.start),0f),Size(x(r.end)-x(r.start),h))
                drawLine(Ceramic.green,Offset(x(r.start),y(r.midi)),Offset(x(r.end),y(r.midi)),2.dp.toPx())
            }
            selection?.let {
                val a=x(it.start)
                val b=x(it.end)
                drawRect(Ceramic.cyan.copy(alpha=.21f),Offset(a,0f),Size(b-a,h))
                for(px in listOf(a,b)) {
                    drawLine(Ceramic.cyan,Offset(px,0f),Offset(px,h),1.dp.toPx())
                    drawCircle(Ceramic.porcelain,4.dp.toPx(),Offset(px,h/2))
                }
                drawLine(Color.White,Offset(a,y(it.midi)),Offset(b,y(it.midi)),2.dp.toPx())
            }
            val first=maxOf(1,(origin/hop).toInt())
            val last=minOf(n-1,((origin+span)/hop).toInt()+1)
            val stride=maxOf(1,(last-first)/size.width.toInt().coerceAtLeast(1))
            var run=0
            var previous=0f
            for(i in first..last step stride) {
                val a=x((i-1L)*hop)
                val b=x(i.toLong()*hop)
                val hz=trace[1+i*2]
                val prev=trace[1+(i-1)*2]
                val goal=trace[2+i*2]
                if(hz>0 && prev>0) {
                    val deviation=pitch(hz)-goal
                    run=if(abs(deviation)>.35f && deviation*previous>0 && abs(pitch(hz)-pitch(prev))<.09f) run+1 else 0
                    previous=deviation
                    if(i%6<3) drawLine(Ceramic.silver.copy(alpha=.65f),Offset(a,y(goal)),Offset(b,y(goal)),1.dp.toPx())
                    if(original) drawLine(if(run>=25) Ceramic.amber else Ceramic.slate,
                        Offset(a,y(pitch(prev))),Offset(b,y(pitch(hz))),2.dp.toPx(),StrokeCap.Round)
                } else run=0
                val out=trace[1+n*2+i]
                val prior=trace[n*2+i]
                if(output && prior>0 && out>0) drawLine(Ceramic.cyan,Offset(a,y(pitch(prior))),
                    Offset(b,y(pitch(out))),1.6.dp.toPx(),StrokeCap.Round)
            }
            val cursor=x(playhead()-clip.start+start)
            drawLine(Color.White,Offset(cursor,0f),Offset(cursor,h),1.dp.toPx())
        }
    }
    Row(horizontalArrangement=Arrangement.spacedBy(8.dp),verticalAlignment=Alignment.CenterVertically) {
        AppButton("− 8",{centerNote=(centerNote-8).coerceAtLeast(24)})
        Text("Pitch range",style=DimStyle)
        AppButton("+ 8",{centerNote=(centerNote+8).coerceAtMost(96)})
    }
}
