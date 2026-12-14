package org.paw.app

import kotlin.math.*
import org.paw.app.model.*

// Native trace stores interleaved original and predicted frames followed by
// a separate pitch analysis of the rendered take. Never anchor to the latter.
internal fun medianPitch(trace:FloatArray,a:Long,b:Long,rendered:Boolean=false):Float? {
    val hop=trace[0].toInt()
    val n=(trace.size-1)/3
    val first=((a+hop-1)/hop).toInt().coerceIn(0,n)
    val last=((b+hop-1)/hop).toInt().coerceIn(first,n)
    val hz=(first until last step maxOf(1,(last-first)/2048)).map {
        trace[if(rendered) 1+n*2+it else 1+2*it]
    }.filter {it>0 && it.isFinite()}.sorted()
    return hz.getOrNull(hz.size/2)?.let {69f+12f*log2(it/440f)}
}

internal fun relativeTarget(source:Float,cents:Int):Float? =
    (source+cents/100f).takeIf {it in 24f..96f}

internal fun detectedRanges(trace:FloatArray,clip:Clip,sr:Int):List<LongRange> {
    val step=sr/20
    val hop=trace[0].toInt()
    val count=(trace.size-1)/3
    val samples=List(((clip.length+step-1)/step).toInt()) {
        val i=((clip.srcStart+it.toLong()*step)/hop).toInt()
        if(i in 0 until count) trace[1+2*i] else 0f
    }
    return segmentPitchNotes(samples).notes.map {
        (clip.srcStart+(it.startSec*sr).roundToLong()) until
            minOf(clip.srcStart+clip.length,clip.srcStart+(it.endSec*sr).roundToLong())
    }.filterNot {it.isEmpty()}
}
