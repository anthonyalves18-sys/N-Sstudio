package org.paw.app.ui
import androidx.compose.ui.platform.testTag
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

// Interleaved source Hz / intended note, followed by measured output Hz.
@Composable
internal fun PitchPlot(trace:FloatArray,output:Boolean,original:Boolean,clip:Clip,sr:Int,
                       keyNote:Int,scale:Int,regions:List<PitchRegion>,selection:PitchRegion?,mode:Int,
                       playhead:()->Long,choose:(Long)->Unit,change:(Long,Long,Float)->Unit,
                       modifier:Modifier=Modifier.fillMaxWidth().height(248.dp)) {
    val hop=trace[0].toInt()
    val n=(trace.size-1)/3
    val start=clip.srcStart
    val end=start+clip.length
    val fit=remember(start,end,hop,n) {
        val samples=maxOf(0,(start/hop).toInt()) until minOf(n,(end/hop).toInt()+1)
        val first=samples.firstOrNull {trace[2*it+1]>0f}
        val last=samples.lastOrNull {trace[2*it+1]>0f}
        val a=first?.let {maxOf(start,it.toLong()*hop-sr/5)} ?: start
        val b=last?.let {minOf(end,it.toLong()*hop+sr/5)} ?: end
        a.toFloat() to (b-a).coerceAtLeast(1).toFloat()
    }
    var span by remember(fit) { mutableFloatStateOf(fit.second) }
    var origin by remember(fit) { mutableFloatStateOf(fit.first) }
    val incoming by rememberUpdatedState(selection)
    val update by rememberUpdatedState(change)
    val tap by rememberUpdatedState(choose)
    val tick=remember { android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        typeface=android.graphics.Typeface.MONOSPACE
    } }
    val mid=remember(trace,start,end) {
        // A bounded sample of the original contour keeps long takes cheap.
        val a=maxOf(0,(start/hop).toInt())
        val b=minOf(n,(end/hop).toInt())
        val voiced=(a until b step maxOf(1,(b-a)/512)).map {trace[2*it+1]}.filter { it>0 }.sorted()
        if(voiced.isEmpty()) 60 else pitch(voiced[voiced.size/2]).roundToInt()
    }
    var centerNote by remember(mid) { mutableIntStateOf(mid) }
    var rows by remember { mutableIntStateOf(16) }
    LaunchedEffect(selection?.start,selection?.end) {
        val r=selection ?: return@LaunchedEffect
        val midFrame=(r.start+r.end)/2f
        if(midFrame !in origin..(origin+span)) origin=(midFrame-span/2).coerceIn(start.toFloat(),maxOf(start.toFloat(),end-span))
        if(abs(r.midi-centerNote)>rows/2-1) centerNote=r.midi.roundToInt()
    }
    val low=centerNote-rows/2
    Box(modifier) {
    Canvas(Modifier.testTag("pitch-plot").fillMaxSize().clip(RoundedCornerShape(14.dp))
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
        if(size.height<=18.dp.toPx() || size.width<=40.dp.toPx()) return@Canvas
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
            drawLine(Ceramic.silver.copy(alpha=.12f),Offset(px,0f),Offset(px,h))
            tick.color=Ceramic.silver.toArgb()
            drawContext.canvas.nativeCanvas.drawText("%.2fs".format((clip.start+origin-start+span*i/4)/sr),px,size.height-4.dp.toPx(),tick)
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
            var lockIndex=0
            var run=0
            var previous=0f
            for(i in first..last step stride) {
                val a=x((i-stride).coerceAtLeast(0).toLong()*hop)
                val b=x(i.toLong()*hop)
                val hz=trace[1+i*2]
                val prev=trace[1+(i-stride).coerceAtLeast(0)*2]
                val frame=i.toLong()*hop
                while(lockIndex<regions.size && frame>=regions[lockIndex].end) lockIndex++
                val goal=regions.getOrNull(lockIndex)?.takeIf {frame>=it.start}?.midi ?: trace[2+i*2]
                if(hz>0 && prev>0) {
                    val deviation=pitch(hz)-goal
                    run=if(abs(deviation)>.35f && deviation*previous>0 && abs(pitch(hz)-pitch(prev))<.09f) run+1 else 0
                    previous=deviation
                    if(i%6<3) drawLine(Ceramic.silver.copy(alpha=.65f),Offset(a,y(goal)),Offset(b,y(goal)),1.dp.toPx())
                    if(original) drawLine(if(run>=25) Ceramic.amber else Ceramic.slate,
                        Offset(a,y(pitch(prev))),Offset(b,y(pitch(hz))),2.dp.toPx(),StrokeCap.Round)
                } else run=0
                val out=trace[1+n*2+i]
                val prior=trace[1+n*2+(i-stride).coerceAtLeast(0)]
                if(output && prior>0 && out>0) drawLine(Ceramic.cyan,Offset(a,y(pitch(prior))),
                    Offset(b,y(pitch(out))),1.6.dp.toPx(),StrokeCap.Round)
            }

        }
    }
    // Keep the moving playhead independent of the static curve drawing.
    Canvas(Modifier.matchParentSize()) {
        val left=40.dp.toPx()
        val cursor=left+(playhead()-clip.start+start-origin)/span*(size.width-left)
        if(cursor in left..size.width) drawLine(Color.White,Offset(cursor,0f),
            Offset(cursor,size.height-18.dp.toPx()),1.dp.toPx())
    }
    }
    Row(Modifier.horizontalScroll(rememberScrollState()).height(30.dp),verticalAlignment=Alignment.CenterVertically) {
        Text("Time",style=DimStyle)
        for(d in listOf(-1,1)) Tool(if(d<0) org.paw.app.R.drawable.lc_zoom_out else org.paw.app.R.drawable.lc_zoom_in,
            if(d<0) "Zoom out" else "Zoom in",ink=Ceramic.ink) {
            val next=(span*if(d<0) 2f else .5f).coerceIn(minOf(sr*.25f,clip.length.toFloat()),clip.length.toFloat())
            val focus=selection?.let { (it.start+it.end)/2f } ?: (origin+span/2)
            origin=(focus-next/2).coerceIn(start.toFloat(),maxOf(start.toFloat(),end-next))
            span=next
        }
        Tool(org.paw.app.R.drawable.lc_maximize_2,"Fit phrase",ink=Ceramic.ink) {
            origin=fit.first;span=fit.second;centerNote=mid;rows=16
        }
        Text("   Pitch",style=DimStyle)
        Tool(org.paw.app.R.drawable.lc_chevron_down,"Lower range",ink=Ceramic.ink) {centerNote=maxOf(24,centerNote-4)}
        Tool(org.paw.app.R.drawable.lc_chevron_up,"Higher range",ink=Ceramic.ink) {centerNote=minOf(96,centerNote+4)}
        Tool(org.paw.app.R.drawable.lc_minus,"More notes",ink=Ceramic.ink) {rows=minOf(48,rows+4)}
        Tool(org.paw.app.R.drawable.lc_plus,"Fewer notes",ink=Ceramic.ink) {rows=maxOf(8,rows-4)}
    }
}
