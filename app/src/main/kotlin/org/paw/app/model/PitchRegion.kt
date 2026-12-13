package org.paw.app.model

import org.json.JSONObject
import kotlin.math.*

// Half-open intervals in original take frames. Duplicates of the same
// source on one track intentionally share edits, even after splitting.
data class PitchRegion(val take:String,val start:Long,val end:Long,val midi:Float,
                       val strength:Int=100,val smoothMs:Int=70) {
    init {
        require(start>=0 && end>start && midi in 24f..96f && strength in 0..100 && smoothMs in 10..350)
    }
    internal fun json()=JSONObject().put("take",take).put("start",start).put("end",end)
        .put("midi",midi.toDouble()).put("strength",strength).put("smoothMs",smoothMs)
}

internal fun List<PitchRegion>.overlay(r:PitchRegion):List<PitchRegion> = buildList {
    for(old in this@overlay) {
        if(old.take!=r.take || old.end<=r.start || old.start>=r.end) add(old)
        else {
            if(old.start<r.start) add(old.copy(end=r.start))
            if(old.end>r.end) add(old.copy(start=r.end))
        }
    }
    add(r)
}.sortedWith(compareBy({it.take},{it.start}))

internal fun allowedNote(note:Int,key:Int,scale:Int):Boolean {
    val mask=intArrayOf(0xfff,0xab5,0x5ad)[scale.coerceIn(0,2)]
    return mask and (1 shl (note-key).mod(12)) != 0
}

internal fun snapped(value:Float,key:Int,scale:Int,direction:Int=0):Float {
    val n=value.coerceIn(24f,96f)
    return (24..96).filter { allowedNote(it,key,scale) && (direction==0 || (it-n)*direction>.001f) }
        .minByOrNull { abs(it-n) }?.toFloat() ?: n
}
