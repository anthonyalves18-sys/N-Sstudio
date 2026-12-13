package org.paw.app

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlin.math.*

// Offline only. Accept exactly the stereo PCM16 RIFF layout produced by Mixdown.cpp.
internal const val RATE=48000
internal data class Span(val from:Long,val until:Long) {
    val size get()=until-from
    fun covers(a:Long,b:Long)=from<=a && a<b && b<=until
    override fun toString()="["+(from.toDouble()/RATE)+","+(until.toDouble()/RATE)+") s"
}
internal data class Reading(val lufs:Double,val peak:Double,val clipped:Long,val metrics:String)
private fun db(p:Double)=10*log10(p.coerceAtLeast(1e-12))
private fun rounded(v:Double)=round(v*100)/100
private class Section(val a:Double,val b:Double,val c:Double,val d:Double,val e:Double) {
    var z=0.0
    var w=0.0
    fun run(x:Double):Double {
        val y=a*x+z
        z=b*x-d*y+w
        w=c*x-e*y
        return y
    }
}
private class Weight {
    // BS.1770 K weighting at 48 kHz.
    val shelf=Section(1.53512485958697,-2.69169618940638,1.19839281085285,-1.69065929318241,.73248077421585)
    val high=Section(1.0,-2.0,1.0,-1.99004745483398,.99007225036621)
    fun energy(v:Double):Double {val k=high.run(shelf.run(v));return k*k}
}
internal fun wavHeader(bytes:Int,rate:Int,channels:Int):ByteArray =
    ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray());putInt(36+bytes);put("WAVEfmt ".toByteArray());putInt(16)
        putShort(1);putShort(channels.toShort());putInt(rate);putInt(rate*channels*2)
        putShort((channels*2).toShort());putShort(16);put("data".toByteArray());putInt(bytes)
    }.array()

internal suspend fun measure(file:File):Reading = RandomAccessFile(file,"r").use { f ->
    val bytes=f.length()-44
    val header=ByteArray(44)
    f.readFully(header)
    guard(bytes in 4..Int.MAX_VALUE.toLong() && bytes%4==0L &&
        header.contentEquals(wavHeader(bytes.toInt(),RATE,2)),"Unexpected or incomplete offline WAV.")
    val left=Weight()
    val right=Weight()
    val blocks=mutableListOf<Double>()
    val levels=mutableListOf<Double>()
    var l2=0.0;var r2=0.0;var cross=0.0;var peak=0.0;var clips=0L
    var bass=0.0;var treble=0.0;var lf=0.0;var hf=0.0
    val chunk=ByteArray(4800*4)
    val samples=ByteBuffer.wrap(chunk).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
    val job=currentCoroutineContext()
    while(f.filePointer<f.length()) {
        job.ensureActive()
        val count=minOf(4800L,(f.length()-f.filePointer)/4).toInt()
        f.readFully(chunk,0,count*4)
        var power=0.0;var energy=0.0
        for(i in 0 until count) {
            val l=samples[2*i]/32768.0
            val r=samples[2*i+1]/32768.0
            l2+=l*l;r2+=r*r;cross+=l*r
            val top=max(abs(l),abs(r))
            peak=max(peak,top)
            if(top>=32766.0/32768) clips++
            power+=l*l+r*r
            energy+=left.energy(l)+right.energy(r)
            val mono=(l+r)*.5
            lf+=.02329*(mono-lf)
            hf+=.54406*(mono-hf)
            bass+=lf*lf;treble+=(mono-hf)*(mono-hf)
        }
        if(count==4800) blocks.add(energy/count)
        levels.add(db(power/(2*count)))
    }
    fun loud(v:Double)=db(v)-.691
    val windows=blocks.windowed(4) {it.average()}.filter {loud(it)>=-70}
    val integrated=if(windows.isEmpty()) -120.0 else {
        val gate=windows.average()/10
        loud(windows.filter {it>=gate}.average())
    }
    val short=blocks.windowed(30,10) {rounded(loud(it.average()))}
    val frames=bytes/4.0
    val rms=db((l2+r2)/(2*frames))
    val sorted=levels.sorted()
    val info=obj("integratedLUFS" to rounded(integrated),"shortLUFS_3s_step1s" to org.json.JSONArray(short),
        "samplePeakDBFS" to rounded(db(peak*peak)),"nearRailFrames" to clips,
        "rmsDBFS" to rounded(rms),"crestDB" to rounded(db(peak*peak)-rms),
        "p10_100msRmsDB" to rounded(sorted[sorted.size/10]),
        "p90_100msRmsDB" to rounded(sorted[sorted.size*9/10]),
        "leftMinusRightDB" to rounded(db(l2/frames)-db(r2/frames)),
        "correlation" to rounded(cross/max(1e-12,sqrt(l2*r2))),
        "monoLowPass180RmsDB" to rounded(db(bass/frames)),
        "monoHighPass6000RmsDB" to rounded(db(treble/frames)))
    Reading(integrated,peak,clips,info.toString())
}

// Windowed sinc low-pass, then decimate by three for a mono 16 kHz upload.
private val fir=DoubleArray(33) { i ->
    val d=i-16
    (if(d==0) .29 else sin(PI*.29*d)/(PI*d))*(.5-.5*cos(2*PI*i/32))
}.also { val sum=it.sum();for(i in it.indices) it[i]/=sum }

internal suspend fun excerpt(file:File,span:Span):ByteArray {
    require(span.from>=0 && span.size in 3..(RATE*120L))
    val frames=(span.size/3).toInt()
    val output=ByteBuffer.allocate(44+frames*2).order(ByteOrder.LITTLE_ENDIAN)
    output.put(wavHeader(frames*2,16000,1))
    RandomAccessFile(file,"r").use { f ->
        require(44+span.until*4<=f.length())
        f.seek(44+span.from*4)
        val data=ByteArray(4*span.size.toInt())
        f.readFully(data)
        val pcm=ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val mono=IntArray(span.size.toInt()+32)
        for(i in 0 until span.size.toInt()) mono[i+16]=(pcm[i*2]+pcm[2*i+1])/2
        val job=currentCoroutineContext()
        for(i in 0 until frames) {
            if(i%4096==0) job.ensureActive()
            var x=0.0
            for(k in fir.indices) x+=fir[k]*mono[i*3+k]
            output.putShort(x.roundToInt().coerceIn(-32768,32767).toShort())
        }
    }
    return output.array()
}

internal suspend fun profile(file:File,voice:Boolean,base:Reading):Reading {
    val job=currentCoroutineContext()
    val data=Engine.offlineProfile(file.absolutePath,voice) {!job.isActive}
    job.ensureActive()
    guard(data!=null && data.isNotEmpty(),"Offline analysis failed.")
    val peak=data!![0].toDouble()
    val metrics=org.json.JSONObject(base.metrics).put("estimated4xPeakDBTP",rounded(db(peak*peak)))
    if(voice) {
        val rows=org.json.JSONArray()
        for(i in 1 until data.size step 20) {
            val frames=data.slice(i until minOf(i+20,data.size))
            val hz=frames.filter {it>0}.sorted()
            if(hz.isEmpty()) {rows.put(org.json.JSONObject.NULL);continue}
            val steps=frames.zipWithNext().filter {(a,b)->a>0 && b>0}
                .map {(a,b)->abs(1200*log2(b/a))}.sorted()
            rows.put(org.json.JSONArray(listOf(hz[hz.size/2].roundToInt(),hz.size,
                steps.getOrNull(steps.size/2)?.roundToInt() ?: -1)))
        }
        metrics.put("pitchPerSecond_medianHz_voiced50msCount_medianAbsStepCents",rows)
    }
    return base.copy(metrics=metrics.toString())
}
internal fun Reading.estimatedPeakDB():Double=org.json.JSONObject(metrics).optDouble("estimated4xPeakDBTP",db(peak*peak))
