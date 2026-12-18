package org.paw.app

import org.json.JSONObject
import org.json.JSONArray
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlin.math.*

internal fun obj(vararg pairs:Pair<String,Any?>) = JSONObject().apply {
    for((k,v) in pairs) put(k,v)
}
internal fun JSONArray.rows()=List(length()) { getJSONObject(it) }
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

// Lightweight 2nd-order bandpass filter for offline spectral/resonance measurement.
private class BandProbe(hz:Double,q:Double,rate:Double=RATE.toDouble()) {
    private val b0:Double; private val b2:Double; private val a1:Double; private val a2:Double
    private var z1=0.0; private var z2=0.0
    var energy=0.0
    init {
        val w0=2.0*PI*hz/rate
        val alpha=sin(w0)/(2.0*q)
        val cw=cos(w0)
        val a0=1.0+alpha
        b0=alpha/a0; b2=-alpha/a0; a1=-2.0*cw/a0; a2=(1.0-alpha)/a0
    }
    fun feed(x:Double) {
        val y=b0*x+z1
        z1=-a1*y+z2
        z2=b2*x-a2*y
        energy+=y*y
    }
}

internal const val RAIL_THRESHOLD = 32766.0 / 32768.0
internal const val CONFIRMED_CLIP_RUN_MIN = 3

internal enum class SourceClipClassification(val code: String, val label: String) {
    Clean("clean", "Clean"),
    IntersampleOversOnly("intersample_overs_only", "Intersample overs only"),
    NearRailNoConfirmedClipping("near_rail_only", "Near-rail samples (no confirmed waveform clipping)"),
    RecoverableFloat32Overs("recoverable_float32_overs", "Recoverable Float32 overs (> 0 dBFS)"),
    ConfirmedWaveformClipping("confirmed_waveform_clipping", "Confirmed waveform clipping"),
}

internal data class SourceClipAnalysis(
    val sourceOrigin: String,
    val format: String,
    val framesAnalyzed: Long,
    val samplePeakLinear: Double,
    val samplePeakDBFS: Double,
    val estimated4xPeakDBTP: Double,
    val intersampleOverFrames: Long,
    val nearRailFrames: Long,
    val floatOverFrames: Long,
    val confirmedClipRuns: Int,
    val confirmedClippedFrames: Long,
    val maxConsecutiveRailSamples: Int,
    val classification: SourceClipClassification,
    val reversibleByGain: Boolean,
) {
    fun toJson(): org.json.JSONObject = obj(
        "sourceOrigin" to sourceOrigin,
        "format" to format,
        "framesAnalyzed" to framesAnalyzed,
        "samplePeakDBFS" to rounded(samplePeakDBFS),
        "estimated4xPeakDBTP" to rounded(estimated4xPeakDBTP),
        "intersampleOverFrames" to intersampleOverFrames,
        "nearRailFrames" to nearRailFrames,
        "floatOverFrames" to floatOverFrames,
        "confirmedClipRuns" to confirmedClipRuns,
        "confirmedClippedFrames" to confirmedClippedFrames,
        "maxConsecutiveRailSamples" to maxConsecutiveRailSamples,
        "classification" to classification.code,
        "reversibleByGain" to reversibleByGain,
    )
}

// 16-tap Hann-windowed sinc 4x oversampling kernel matching native OfflineProfile.h.
private class Sinc4xPeak {
    private val taps = 16
    private val kernel = Array(3) { j ->
        val row = DoubleArray(taps)
        var sum = 0.0
        for (k in 0 until taps) {
            val x = k - 7.0 - (j + 1) * 0.25
            val coeff = sin(PI * x) / (PI * x) * (0.5 + 0.5 * cos(PI * x / 8.0))
            row[k] = coeff
            sum += coeff
        }
        for (k in 0 until taps) row[k] /= sum
        row
    }
    private val histL = DoubleArray(taps)
    private val histR = DoubleArray(taps)
    private var filled = 0
    var maxPeak = 0.0
        private set
    var intersampleOverFrames = 0L
        private set

    fun feed(l: Double, r: Double) {
        val raw = max(abs(l), abs(r))
        if (raw.isFinite() && raw > maxPeak) maxPeak = raw
        for (i in 0 until taps - 1) {
            histL[i] = histL[i + 1]
            histR[i] = histR[i + 1]
        }
        histL[taps - 1] = l
        histR[taps - 1] = r
        if (filled < taps) filled++
        if (filled >= taps) evaluateCenter()
    }

    fun flush() {
        repeat(8) { feed(0.0, 0.0) }
    }

    private fun evaluateCenter() {
        val rawCenter = max(abs(histL[7]), abs(histR[7]))
        var framePeak = rawCenter
        for (j in 0 until 3) {
            val row = kernel[j]
            var accL = 0.0
            var accR = 0.0
            for (k in 0 until taps) {
                accL += histL[k] * row[k]
                accR += histR[k] * row[k]
            }
            val sub = max(abs(accL), abs(accR))
            if (sub > framePeak) framePeak = sub
        }
        if (framePeak > maxPeak) maxPeak = framePeak
        if (framePeak > 1.0 && rawCenter <= 1.0) intersampleOverFrames++
    }
}

private class ClipRunTracker(private val isFloat: Boolean) {
    private var runLen = 0
    private var prevVal = 0.0
    private var prevSign = 0
    var confirmedRuns = 0
        private set
    var confirmedSamples = 0L
        private set
    var maxRun = 0
        private set

    fun feed(v: Double) {
        val mag = abs(v)
        val sign = if (v > 0.0) 1 else if (v < 0.0) -1 else 0
        val atRail = if (isFloat) {
            // Upstream ADC or integer clipping translated to Float32 plateaus at ±1.0 (not smooth >1.0 crests).
            mag in RAIL_THRESHOLD..1.0005 && sign != 0
        } else {
            mag >= RAIL_THRESHOLD && sign != 0
        }
        val continuesFlat = if (isFloat) {
            atRail && runLen > 0 && sign == prevSign && abs(v - prevVal) <= 1e-6
        } else {
            atRail && runLen > 0 && sign == prevSign
        }
        when {
            continuesFlat -> {
                runLen++
                if (runLen == CONFIRMED_CLIP_RUN_MIN) {
                    confirmedRuns++
                    confirmedSamples += CONFIRMED_CLIP_RUN_MIN
                } else if (runLen > CONFIRMED_CLIP_RUN_MIN) {
                    confirmedSamples++
                }
                if (runLen > maxRun) maxRun = runLen
            }
            atRail -> {
                runLen = 1
                if (runLen > maxRun) maxRun = runLen
            }
            else -> runLen = 0
        }
        prevVal = v
        prevSign = sign
    }
}

private fun classifyClipping(
    isFloat: Boolean,
    confirmedRuns: Int,
    floatOverFrames: Long,
    nearRailFrames: Long,
    estimated4xPeakDBTP: Double,
): Pair<SourceClipClassification, Boolean> = when {
    confirmedRuns > 0 -> SourceClipClassification.ConfirmedWaveformClipping to false
    isFloat && floatOverFrames > 0L -> SourceClipClassification.RecoverableFloat32Overs to true
    nearRailFrames > 0L -> SourceClipClassification.NearRailNoConfirmedClipping to true
    estimated4xPeakDBTP > 0.0 -> SourceClipClassification.IntersampleOversOnly to true
    else -> SourceClipClassification.Clean to true
}

internal suspend fun inspectSourceWav(
    file: File,
    srcStart: Long = 0L,
    length: Long = -1L,
    sourceOrigin: String = "unprocessed_source_file",
): SourceClipAnalysis? {
    if (!file.isFile || file.length() < 44L) return null
    return RandomAccessFile(file, "r").use { f ->
        val riff = ByteArray(12)
        f.readFully(riff)
        if (String(riff, 0, 4, Charsets.US_ASCII) != "RIFF" ||
            String(riff, 8, 4, Charsets.US_ASCII) != "WAVE") return@use null
        var audioFormat = 0
        var channels = 0
        var bitsPerSample = 0
        var dataOffset = -1L
        var dataSize = 0L
        val hdr = ByteArray(8)
        while (f.filePointer + 8 <= f.length()) {
            f.readFully(hdr)
            val id = String(hdr, 0, 4, Charsets.US_ASCII)
            val size = ByteBuffer.wrap(hdr, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
            when (id) {
                "fmt " -> {
                    if (size < 16) return@use null
                    val fmt = ByteArray(16)
                    f.readFully(fmt)
                    val bb = ByteBuffer.wrap(fmt).order(ByteOrder.LITTLE_ENDIAN)
                    audioFormat = bb.getShort(0).toInt() and 0xFFFF
                    channels = bb.getShort(2).toInt() and 0xFFFF
                    bitsPerSample = bb.getShort(14).toInt() and 0xFFFF
                    if (size > 16) f.seek(f.filePointer + (size - 16))
                    if ((size and 1L) != 0L) f.seek(f.filePointer + 1)
                }
                "data" -> {
                    dataOffset = f.filePointer
                    dataSize = size
                    val avail = (f.length() - dataOffset).coerceAtLeast(0L)
                    if (dataSize == 0L || dataSize > avail) dataSize = avail
                    f.seek(minOf(f.length(), dataOffset + dataSize + (size and 1L)))
                }
                else -> {
                    f.seek(minOf(f.length(), f.filePointer + size + (size and 1L)))
                }
            }
        }
        val isFloat = audioFormat == 3 && bitsPerSample == 32
        val isInt = audioFormat == 1 && (bitsPerSample == 16 || bitsPerSample == 24 || bitsPerSample == 32)
        if ((!isFloat && !isInt) || channels !in 1..2 || dataOffset < 0L) return@use null
        val bytesPerSample = bitsPerSample / 8
        val bytesPerFrame = bytesPerSample * channels
        val totalFrames = dataSize / bytesPerFrame
        if (totalFrames <= 0L) return@use null
        val start = srcStart.coerceIn(0L, totalFrames)
        val countTotal = if (length < 0L) (totalFrames - start) else minOf(length, totalFrames - start)
        if (countTotal <= 0L) return@use null

        val formatName = if (isFloat) "float32" else "pcm$bitsPerSample"
        val sinc = Sinc4xPeak()
        val trackerL = ClipRunTracker(isFloat)
        val trackerR = ClipRunTracker(isFloat)
        var samplePeak = 0.0
        var nearRailFrames = 0L
        var floatOverFrames = 0L
        val chunkFrames = 4096
        val buf = ByteArray(chunkFrames * bytesPerFrame)
        val job = currentCoroutineContext()
        f.seek(dataOffset + start * bytesPerFrame)
        var remaining = countTotal
        while (remaining > 0L) {
            job.ensureActive()
            val n = minOf(chunkFrames.toLong(), remaining).toInt()
            val byteCount = n * bytesPerFrame
            f.readFully(buf, 0, byteCount)
            val bb = ByteBuffer.wrap(buf, 0, byteCount).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until n) {
                val base = i * bytesPerFrame
                fun readSample(off: Int): Double = when {
                    isFloat -> bb.getFloat(off).toDouble()
                    bitsPerSample == 16 -> bb.getShort(off) / 32768.0
                    bitsPerSample == 24 -> {
                        val v = (buf[off].toInt() and 0xFF) or
                            ((buf[off + 1].toInt() and 0xFF) shl 8) or
                            (buf[off + 2].toInt() shl 16)
                        v / 8388608.0
                    }
                    else -> bb.getInt(off) / 2147483648.0
                }
                val l = readSample(base)
                val r = if (channels >= 2) readSample(base + bytesPerSample) else l
                val top = max(abs(l), abs(r))
                if (top.isFinite() && top > samplePeak) samplePeak = top
                if (isFloat && top > 1.0 + 1e-6) {
                    floatOverFrames++
                } else if (top >= RAIL_THRESHOLD) {
                    nearRailFrames++
                }
                trackerL.feed(l)
                if (channels >= 2) trackerR.feed(r)
                sinc.feed(l, r)
            }
            remaining -= n
        }
        sinc.flush()
        val confirmedRuns = trackerL.confirmedRuns + if (channels >= 2) trackerR.confirmedRuns else 0
        val confirmedFrames = maxOf(trackerL.confirmedSamples, if (channels >= 2) trackerR.confirmedSamples else 0L)
        val maxRun = maxOf(trackerL.maxRun, if (channels >= 2) trackerR.maxRun else 0)
        val peakDb = db(samplePeak * samplePeak)
        val tpDb = db(sinc.maxPeak * sinc.maxPeak)
        val (cls, rev) = classifyClipping(isFloat, confirmedRuns, floatOverFrames, nearRailFrames, tpDb)
        SourceClipAnalysis(
            sourceOrigin = sourceOrigin,
            format = formatName,
            framesAnalyzed = countTotal,
            samplePeakLinear = samplePeak,
            samplePeakDBFS = peakDb,
            estimated4xPeakDBTP = tpDb,
            intersampleOverFrames = sinc.intersampleOverFrames,
            nearRailFrames = nearRailFrames,
            floatOverFrames = floatOverFrames,
            confirmedClipRuns = confirmedRuns,
            confirmedClippedFrames = confirmedFrames,
            maxConsecutiveRailSamples = maxRun,
            classification = cls,
            reversibleByGain = rev,
        )
    }
}

internal fun mergeSourceClipAnalyses(parts: List<SourceClipAnalysis>): SourceClipAnalysis? {
    if (parts.isEmpty()) return null
    if (parts.size == 1) return parts.single()
    val frames = parts.sumOf { it.framesAnalyzed }
    val samplePeak = parts.maxOf { it.samplePeakLinear }
    val tpDb = parts.maxOf { it.estimated4xPeakDBTP }
    val isOver = parts.sumOf { it.intersampleOverFrames }
    val nearRail = parts.sumOf { it.nearRailFrames }
    val floatOver = parts.sumOf { it.floatOverFrames }
    val runs = parts.sumOf { it.confirmedClipRuns }
    val clipFrames = parts.sumOf { it.confirmedClippedFrames }
    val maxRun = parts.maxOf { it.maxConsecutiveRailSamples }
    val anyFloat = parts.any { it.format == "float32" }
    val fmt = parts.map { it.format }.distinct().joinToString("+")
    val origin = parts.map { it.sourceOrigin }.distinct().joinToString("+")
    val (cls, rev) = classifyClipping(anyFloat, runs, floatOver, nearRail, tpDb)
    return SourceClipAnalysis(
        sourceOrigin = origin,
        format = fmt,
        framesAnalyzed = frames,
        samplePeakLinear = samplePeak,
        samplePeakDBFS = db(samplePeak * samplePeak),
        estimated4xPeakDBTP = tpDb,
        intersampleOverFrames = isOver,
        nearRailFrames = nearRail,
        floatOverFrames = floatOver,
        confirmedClipRuns = runs,
        confirmedClippedFrames = clipFrames,
        maxConsecutiveRailSamples = maxRun,
        classification = cls,
        reversibleByGain = rev,
    )
}

internal fun filesIdentical(a: File, b: File): Boolean {
    if (!a.isFile || !b.isFile || a.length() != b.length()) return false
    a.inputStream().buffered().use { ia ->
        b.inputStream().buffered().use { ib ->
            val ba = ByteArray(16384)
            val bb = ByteArray(16384)
            while (true) {
                val na = ia.read(ba)
                val nb = ib.read(bb)
                if (na != nb) return false
                if (na < 0) return true
                for (i in 0 until na) if (ba[i] != bb[i]) return false
            }
        }
    }
}

internal suspend fun measure(file:File):Reading = RandomAccessFile(file,"r").use { f ->
    val bytes=f.length()-44
    val header=ByteArray(44)
    f.readFully(header)
    require(bytes in 4..Int.MAX_VALUE.toLong() && bytes%4==0L &&
        header.contentEquals(wavHeader(bytes.toInt(),RATE,2))) { "Unexpected or incomplete offline WAV." }
    val left=Weight()
    val right=Weight()
    val trackerL=ClipRunTracker(isFloat=false)
    val trackerR=ClipRunTracker(isFloat=false)
    val blocks=mutableListOf<Double>()
    val levels=mutableListOf<Double>()
    val clipSecs=mutableSetOf<Int>()
    var l2=0.0;var r2=0.0;var cross=0.0;var mid2=0.0;var side2=0.0;var peak=0.0;var clips=0L
    var bass=0.0;var treble=0.0;var lf=0.0;var hf=0.0
    // 6-band vocal/mix spectral probes (sub, low-mid, boxy/nasal, presence, harsh/sib, air)
    val bandHz=doubleArrayOf(80.0,240.0,750.0,2300.0,5800.0,11500.0)
    val bandProbes=Array(bandHz.size) { BandProbe(bandHz[it],1.1) }
    // 12 narrowband vocal resonance probes (260 Hz .. 8200 Hz, Q=4.5)
    val resHz=DoubleArray(12) { i -> 260.0*(8200.0/260.0).pow(i/11.0) }
    val resProbes=Array(resHz.size) { BandProbe(resHz[it],4.5) }
    val chunk=ByteArray(4800*4)
    val samples=ByteBuffer.wrap(chunk).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
    val job=currentCoroutineContext()
    var frameIndex=0L
    while(f.filePointer<f.length()) {
        job.ensureActive()
        val count=minOf(4800L,(f.length()-f.filePointer)/4).toInt()
        f.readFully(chunk,0,count*4)
        var power=0.0;var energy=0.0
        for(i in 0 until count) {
            val l=samples[2*i]/32768.0
            val r=samples[2*i+1]/32768.0
            l2+=l*l;r2+=r*r;cross+=l*r
            val mono=(l+r)*.5
            val side=(l-r)*.5
            mid2+=mono*mono;side2+=side*side
            val top=max(abs(l),abs(r))
            peak=max(peak,top)
            trackerL.feed(l)
            trackerR.feed(r)
            if(top>=RAIL_THRESHOLD) {
                clips++
                if(clipSecs.size<40) clipSecs.add(((frameIndex+i)/RATE).toInt())
            }
            power+=l*l+r*r
            energy+=left.energy(l)+right.energy(r)
            lf+=.02329*(mono-lf)
            hf+=.54406*(mono-hf)
            bass+=lf*lf;treble+=(mono-hf)*(mono-hf)
            for(p in bandProbes) p.feed(mono)
            for(p in resProbes) p.feed(mono)
        }
        frameIndex+=count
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
    val stereoPower=(l2+r2)/(2*frames)
    val rms=db(stereoPower)
    val sorted=levels.sorted()
    val bandDb=DoubleArray(bandProbes.size) { rounded(db(bandProbes[it].energy/frames)) }
    val resDb=DoubleArray(resProbes.size) { db(resProbes[it].energy/frames) }
    val resPeaks=org.json.JSONArray()
    val prominent=resDb.indices.mapNotNull { i ->
        val neighbors=(maxOf(0,i-2)..minOf(resDb.lastIndex,i+2)).filter { it!=i }.map { resDb[it] }
        val localAvg=if(neighbors.isEmpty()) resDb[i] else neighbors.average()
        val prom=resDb[i]-localAvg
        if(resDb[i]>-65.0 && prom>=4.0) Triple(resHz[i].roundToInt(),rounded(prom),rounded(resDb[i])) else null
    }.sortedByDescending { it.second }.take(3)
    for((hz,prom,lvl) in prominent) resPeaks.put(obj("hz" to hz,"promDB" to prom,"levelDB" to lvl))
    val sideToMidDb=rounded(db(side2/frames)-db(mid2/frames))
    val monoLossDb=rounded(db(mid2/frames)-rms)
    val confirmedRuns=trackerL.confirmedRuns+trackerR.confirmedRuns
    val confirmedFrames=maxOf(trackerL.confirmedSamples,trackerR.confirmedSamples)
    val maxRun=maxOf(trackerL.maxRun,trackerR.maxRun)
    val clipClass=when {
        confirmedRuns>0 -> SourceClipClassification.ConfirmedWaveformClipping.code
        clips>0L -> SourceClipClassification.NearRailNoConfirmedClipping.code
        else -> SourceClipClassification.Clean.code
    }
    val info=obj("integratedLUFS" to rounded(integrated),"shortLUFS_3s_step1s" to org.json.JSONArray(short),
        "samplePeakDBFS" to rounded(db(peak*peak)),"nearRailFrames" to clips,
        "confirmedClippedFrames" to confirmedFrames,"confirmedClipRuns" to confirmedRuns,
        "maxConsecutiveRailSamples" to maxRun,"clipClassification" to clipClass,
        "nearRailSeconds" to org.json.JSONArray(clipSecs.sorted().take(20)),
        "rmsDBFS" to rounded(rms),"crestDB" to rounded(db(peak*peak)-rms),
        "p10_100msRmsDB" to rounded(sorted[sorted.size/10]),
        "p90_100msRmsDB" to rounded(sorted[sorted.size*9/10]),
        "leftMinusRightDB" to rounded(db(l2/frames)-db(r2/frames)),
        "correlationDefined" to (l2>1e-12 && r2>1e-12),
        "correlation" to rounded(cross/max(1e-12,sqrt(l2*r2))),
        "sideToMidDB" to sideToMidDb,"monoCompatibilityLossDB" to monoLossDb,
        "monoLowPass180RmsDB" to rounded(db(bass/frames)),
        "monoHighPass6000RmsDB" to rounded(db(treble/frames)),
        "bandsDB_sub_lowMid_boxy_pres_harsh_air" to org.json.JSONArray(bandDb.toList()),
        "airToMidDB" to rounded(bandDb[5]-bandDb[3]),
        "resonantPeaks" to resPeaks)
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

internal fun formatMidiName(midi:Double):String {
    val n=midi.roundToInt()
    val cents=((midi-n)*100.0).roundToInt()
    val base=notes[n.mod(12)].substringBefore('/')+(n/12-1)
    return if(cents==0) base else "$base (%+d ct)".format(cents)
}

internal data class DetectedNote(
    val startSec:Double,
    val endSec:Double,
    val medianMidi:Double,
    val nearestMidi:Int,
    val errorCents:Int,
    val driftCents:Int,
    val vibratoCents:Int,
    val isGlide:Boolean,
    val startMidi:Double=medianMidi,
    val endMidi:Double=medianMidi,
    val confidence:Double=1.0,
    val noteId:String="",
    val trackId:Int=-1,
    val clipId:Int=-1,
    val alreadyEdited:Boolean=false,
) {
    fun toJson()=obj(
        "noteId" to noteId,
        "track" to trackId,
        "clip" to clipId,
        "startSec" to rounded(startSec),
        "endSec" to rounded(endSec),
        "medianMidi" to rounded(medianMidi),
        "note" to formatMidiName(medianMidi),
        "nearestMidi" to nearestMidi,
        "target" to formatMidiName(nearestMidi.toDouble()),
        "errorCents" to errorCents,
        "driftCents" to driftCents,
        "vibratoCents" to vibratoCents,
        "isGlide" to isGlide,
        "confidence" to rounded(confidence),
        "alreadyEdited" to alreadyEdited,
    )
}

internal data class PitchSummary(
    val voicedSec:Double,
    val meanAbsErrorCents:Double,
    val pctWithin25Cents:Double,
    val meanVibratoCents:Double,
    val notes:List<DetectedNote>,
)

// Segment 50 ms monophonic pitch observations into individual sung notes with center error,
// slow drift, vibrato extent, confidence, and glide flags for AI individual note editing.
internal fun segmentPitchNotes(hz50ms:List<Float>,key:Int=0,scale:Int=0):PitchSummary {
    val midis=hz50ms.map { if(it>0f) 69.0+12.0*log2(it.toDouble()/440.0) else Double.NaN }
    val notes=mutableListOf<DetectedNote>()
    val seg=mutableListOf<Pair<Int,Double>>()
    fun flush() {
        if(seg.size>=3) {
            val vals=seg.map { it.second }
            val sorted=vals.sorted()
            val median=sorted[sorted.size/2]
            val target=org.paw.app.model.snapped(median.toFloat(),key,scale).roundToInt()
            val errCents=((median-target)*100.0).roundToInt()
            val half=maxOf(1,vals.size/2)
            val firstMed=vals.take(half).sorted().let { it[it.size/2] }
            val lastMed=vals.takeLast(half).sorted().let { it[it.size/2] }
            val driftCents=((lastMed-firstMed)*100.0).roundToInt()
            // Detrended interquartile/spread estimate of vibrato extent.
            val detrended=vals.mapIndexed { idx, v ->
                val frac=if(vals.size>1) idx.toDouble()/(vals.size-1) else 0.5
                val trend=firstMed+(lastMed-firstMed)*frac
                abs(v-trend)*100.0
            }.sorted()
            val vibCents=(detrended[(detrended.size*3)/4]*2.0).roundToInt()
            val isGlide=abs(driftCents)>=150 && vals.size<=8
            val spanSlots=(seg.last().first-seg.first().first+1).coerceAtLeast(1)
            val density=vals.size.toDouble()/spanSlots.toDouble()
            val durBoost=(vals.size/6.0).coerceIn(0.45,1.0)
            val jitterPenalty=(detrended[detrended.size/2]/180.0).coerceIn(0.0,0.35)
            val conf=(density*durBoost*(1.0-jitterPenalty)).coerceIn(0.1,0.99)
            notes.add(DetectedNote(
                startSec=seg.first().first*0.05,
                endSec=(seg.last().first+1)*0.05,
                medianMidi=median,
                nearestMidi=target,
                errorCents=errCents,
                driftCents=driftCents,
                vibratoCents=vibCents,
                isGlide=isGlide,
                startMidi=firstMed,
                endMidi=lastMed,
                confidence=conf,
            ))
        }
        seg.clear()
    }
    var gap=0
    for(i in midis.indices) {
        val m=midis[i]
        if(m.isNaN()) {
            if(++gap>=2) flush()
            continue
        }
        gap=0
        if(seg.isNotEmpty() && abs(m-seg.last().second)>0.85) flush()
        seg.add(i to m)
    }
    flush()
    val voicedFrames=midis.count { !it.isNaN() }
    val errors=midis.filter { !it.isNaN() }.map { abs(it-org.paw.app.model.snapped(it.toFloat(),key,scale))*100.0 }
    val meanErr=if(errors.isEmpty()) 0.0 else rounded(errors.average())
    val pctOk=if(errors.isEmpty()) 100.0 else rounded(100.0*errors.count { it<=25.0 }/errors.size)
    val meanVib=if(notes.isEmpty()) 0.0 else rounded(notes.map { it.vibratoCents.toDouble() }.average())
    return PitchSummary(rounded(voicedFrames*0.05),meanErr,pctOk,meanVib,notes)
}

// Parse the `detectedNotes` array the native profiler places in a reading's metrics JSON.
internal fun notesFromMetrics(metrics:String):List<DetectedNote> {
    val arr=runCatching { org.json.JSONObject(metrics).optJSONArray("detectedNotes") }.getOrNull() ?: return emptyList()
    return (0 until arr.length()).mapNotNull { i ->
        val o=arr.optJSONObject(i) ?: return@mapNotNull null
        if(!o.has("startSec") || !o.has("endSec") || !o.has("medianMidi")) return@mapNotNull null
        val median=o.optDouble("medianMidi")
        DetectedNote(
            startSec=o.optDouble("startSec"),endSec=o.optDouble("endSec"),medianMidi=median,
            nearestMidi=o.optInt("nearestMidi",median.roundToInt()),errorCents=o.optInt("errorCents",0),
            driftCents=o.optInt("driftCents",0),vibratoCents=o.optInt("vibratoCents",0),
            isGlide=o.optBoolean("isGlide",false),confidence=o.optDouble("confidence",0.8),
        )
    }.sortedBy { it.startSec }
}

// Bind segmented notes to concrete track & audio clip IDs, track key/scale, and existing manual edits.
internal fun annotateTrackNotes(
    raw:List<DetectedNote>,
    track:org.paw.app.model.Track,
    key:Int,
    scale:Int,
):List<DetectedNote> {
    val clips=track.clips.filterNot { it.isPattern }.sortedBy { it.start }
    if(clips.isEmpty()) return emptyList()
    val out=mutableListOf<DetectedNote>()
    val perClipCount=mutableMapOf<Int,Int>()
    for(n in raw) {
        val a=(n.startSec*RATE).roundToLong()
        val b=(n.endSec*RATE).roundToLong()
        val clip=clips.firstOrNull { a>=it.start && b<=it.end }
            ?: clips.firstOrNull { minOf(b,it.end)-maxOf(a,it.start)>=(b-a)/2 }
            ?: continue
        val ca=maxOf(a,clip.start)
        val cb=minOf(b,clip.end)
        if(cb-ca<RATE/50L) continue
        val srcA=clip.srcStart+(ca-clip.start)
        val srcB=clip.srcStart+(cb-clip.start)
        val edited=track.pitchRegions.any { it.take==clip.take && it.start<srcB && it.end>srcA }
        val target=org.paw.app.model.snapped(n.medianMidi.toFloat(),key,scale).roundToInt()
        val errCents=((n.medianMidi-target)*100.0).roundToInt()
        val idx=(perClipCount[clip.id] ?: 0)+1
        perClipCount[clip.id]=idx
        out.add(n.copy(
            startSec=ca.toDouble()/RATE,
            endSec=cb.toDouble()/RATE,
            nearestMidi=target,
            errorCents=errCents,
            noteId="t${track.id}_c${clip.id}_n$idx",
            trackId=track.id,
            clipId=clip.id,
            alreadyEdited=edited,
        ))
    }
    return out
}

internal data class PitchWindowReading(
    val medianMidi:Double,
    val startMidi:Double,
    val endMidi:Double,
    val driftCents:Int,
    val voicedHops:Int,
    val totalHops:Int,
)

// Pure-Kotlin YIN pitch detector on decimated mono samples (matches Tune.h detectDetailed).
private fun yinDetectHz(samples:DoubleArray,rate:Double):Double {
    val size=samples.size/2
    if(size<12) return 0.0
    var energy=0.0
    for(v in samples) energy+=v*v
    if(energy<samples.size*1e-6) return 0.0
    val rms=sqrt(energy/samples.size)
    val yin=DoubleArray(size)
    yin[0]=1.0
    val minLag=maxOf(4,floor(rate/1100.0).toInt())
    val maxLag=minOf(size-2,ceil(rate/55.0).toInt())
    var total=0.0
    var primary=0
    var bestLag=0
    var bestVal=1.0
    for(lag in 1 until size) {
        var diff=0.0
        for(j in 0 until size) {
            val d=samples[j]-samples[j+lag]
            diff+=d*d
        }
        total+=diff
        yin[lag]=if(total>0.0) diff*lag/total else 1.0
        if(lag<minLag+1 || lag>maxLag+1) continue
        val a=yin[lag-2]; val b=yin[lag-1]; val c=yin[lag]
        if(b<=a && b<c) {
            if(primary==0 && b<0.15) primary=lag-1
            if(b<bestVal) { bestVal=b; bestLag=lag-1 }
        }
    }
    var pick=primary
    if(pick==0 && bestLag>0 && bestVal<0.23 && rms>0.01) pick=bestLag
    if(pick==0) return 0.0
    if(yin[pick]>0.06 && pick*2<=maxLag) {
        var subBest=0; var subVal=yin[pick]
        for(k in maxOf(minLag,pick*2-2)..minOf(maxLag,pick*2+2)) {
            if(yin[k]<=yin[k-1] && yin[k]<yin[k+1] && yin[k]<subVal*0.72 && yin[k]<0.16) {
                subVal=yin[k]; subBest=k
            }
        }
        if(subBest>0) pick=subBest
    }
    val a=yin[pick-1]; val b=yin[pick]; val c=yin[pick+1]
    val denom=a+c-2.0*b
    val delta=if(abs(denom)>1e-7) (0.5*(a-c)/denom).coerceIn(-0.5,0.5) else 0.0
    val hz=rate/(pick+delta)
    return if(hz in 55.0..1100.0) hz else 0.0
}

// Independently measure actual pitch & drift inside [span] from a rendered 48 kHz PCM16 stereo WAV.
internal suspend fun measurePitchWindow(file:File,span:Span):PitchWindowReading? {
    if(!file.isFile || span.size<RATE/50L) return null
    return RandomAccessFile(file,"r").use { f ->
        val totalFrames=(f.length()-44)/4
        val from=span.from.coerceIn(0L,totalFrames)
        val until=span.until.coerceIn(from,totalFrames)
        val count=(until-from).toInt()
        if(count<RATE/50) return@use null
        // Pad window slightly on each side when available so 40 ms analysis fits short notes.
        val pad=(RATE/50) // 20 ms
        val readFrom=(from-pad).coerceAtLeast(0L)
        val readUntil=(until+pad).coerceAtMost(totalFrames)
        val readCount=(readUntil-readFrom).toInt()
        f.seek(44+readFrom*4)
        val raw=ByteArray(readCount*4)
        f.readFully(raw)
        val pcm=ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val stride=5 // 48000 / 5 = 9600 Hz
        val decLen=readCount/stride
        val mono=DoubleArray(decLen)
        for(i in 0 until decLen) {
            var sum=0.0
            val base=i*stride
            for(k in 0 until stride) {
                val idx=(base+k)*2
                sum+=(pcm[idx]+pcm[idx+1])/(2.0*32768.0)
            }
            mono[i]=sum/stride
        }
        val decRate=RATE.toDouble()/stride
        val winSize=384 // 40 ms at 9600 Hz
        val hop=192 // 20 ms
        if(mono.size<winSize) return@use null
        val coreStart=((from-readFrom)/stride).toInt()
        val coreEnd=((until-readFrom)/stride).toInt()
        val midis=mutableListOf<Double>()
        var totalHops=0
        val job=currentCoroutineContext()
        var pos=coreStart
        while(pos<coreEnd) {
            job.ensureActive()
            val wStart=(pos-winSize/2).coerceIn(0,mono.size-winSize)
            val slice=mono.copyOfRange(wStart,wStart+winSize)
            val hz=yinDetectHz(slice,decRate)
            totalHops++
            if(hz>0.0) midis.add(69.0+12.0*log2(hz/440.0))
            pos+=hop
        }
        if(midis.isEmpty()) return@use null
        val sorted=midis.sorted()
        val med=sorted[sorted.size/2]
        val half=maxOf(1,midis.size/2)
        val firstMed=midis.take(half).sorted().let { it[it.size/2] }
        val lastMed=midis.takeLast(half).sorted().let { it[it.size/2] }
        val drift=((lastMed-firstMed)*100.0).roundToInt()
        PitchWindowReading(med,firstMed,lastMed,drift,midis.size,totalHops)
    }
}

// Pure-Kotlin 50 ms pitch contour extraction fallback when native offlineProfile is unavailable (e.g. JVM tests).
internal suspend fun scanPitchContour50ms(file:File):List<Float> {
    if(!file.isFile || file.length()<=44) return emptyList()
    return RandomAccessFile(file,"r").use { f ->
        val totalFrames=((f.length()-44)/4).toInt()
        val hopFrames=RATE/20 // 50 ms = 2400 frames
        val winFrames=RATE/25 // 40 ms = 1920 frames
        if(totalFrames<winFrames) return@use emptyList()
        val raw=ByteArray(totalFrames*4)
        f.seek(44)
        f.readFully(raw)
        val pcm=ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val stride=5
        val decRate=RATE.toDouble()/stride
        val winDec=winFrames/stride
        val out=mutableListOf<Float>()
        val job=currentCoroutineContext()
        var frame=0
        while(frame+winFrames<=totalFrames) {
            job.ensureActive()
            val slice=DoubleArray(winDec)
            for(i in 0 until winDec) {
                var sum=0.0
                val base=frame+i*stride
                for(k in 0 until stride) {
                    val idx=(base+k)*2
                    sum+=(pcm[idx]+pcm[idx+1])/(2.0*32768.0)
                }
                slice[i]=sum/stride
            }
            out.add(yinDetectHz(slice,decRate).toFloat())
            frame+=hopFrames
        }
        out
    }
}

internal suspend fun profile(file:File,voice:Boolean,base:Reading):Reading {
    val job=currentCoroutineContext()
    val data=Engine.offlineProfile(file.absolutePath,voice) {!job.isActive}
    job.ensureActive()
    check(data!=null && data.isNotEmpty()) { "Offline analysis failed." }
    val peak=data[0].toDouble()
    val tpDb=rounded(db(peak*peak))
    val metrics=org.json.JSONObject(base.metrics).put("estimated4xPeakDBTP",tpDb)
    if(tpDb>0.0) {
        metrics.put("intersampleOverDB",tpDb)
        if(metrics.optInt("confirmedClipRuns",0)==0 && metrics.optLong("nearRailFrames",0L)==0L) {
            metrics.put("clipClassification",SourceClipClassification.IntersampleOversOnly.code)
        }
    }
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
        val summary=segmentPitchNotes(data.slice(1 until data.size))
        metrics.put("pitchAccuracy",obj(
            "voicedSec" to summary.voicedSec,
            "meanAbsErrorCents" to summary.meanAbsErrorCents,
            "pctWithin25Cents" to summary.pctWithin25Cents,
            "meanVibratoCents" to summary.meanVibratoCents,
        ))
        // Prioritize inaccurate or drifting notes first, capped at 30 entries to stay compact.
        val topNotes=summary.notes
            .sortedWith(compareByDescending<DetectedNote> { abs(it.errorCents)>=20 || abs(it.driftCents)>=30 }
                .thenByDescending { abs(it.errorCents)+abs(it.driftCents)/2 })
            .take(30)
            .sortedBy { it.startSec }
        metrics.put("detectedNotes",org.json.JSONArray(topNotes.map { it.toJson() }))
    }
    return base.copy(metrics=metrics.toString())
}
internal fun Reading.estimatedPeakDB():Double=org.json.JSONObject(metrics).optDouble("estimated4xPeakDBTP",db(peak*peak))

/**
 * Produces a token-efficient projection of 48 kHz DSP metrics for Gemini prompts without
 * losing any spectral bands, narrowband resonantPeaks, stereo/mono coherence, clipping analysis,
 * headroom, loudness percentiles, or pitchAccuracy measurements.
 * Removes duplicated detectedNotes (sent separately with stable noteIds) and summarizes long
 * 1-second time-series arrays into macro loudness points and pitch-instability hotspots.
 */
internal fun compactMetricsForPrompt(metricsJson:String,stripDetectedNotes:Boolean=true):String {
    val root=runCatching { org.json.JSONObject(metricsJson) }.getOrNull() ?: return metricsJson
    if(stripDetectedNotes) root.remove("detectedNotes")

    val shortArr=root.optJSONArray("shortLUFS_3s_step1s")
    if(shortArr!=null && shortArr.length()>24) {
        val n=shortArr.length()
        val step=maxOf(1,n/16)
        val picked=linkedSetOf<Int>()
        var loudestSec=-1; var loudestVal=-120.0
        var quietestSec=-1; var quietestVal=0.0
        for(i in 0 until n) {
            val v=shortArr.optDouble(i,-120.0)
            if(i%step==0 || i==n-1) picked.add(i)
            if(v>-70.0) {
                if(v>loudestVal) { loudestVal=v; loudestSec=i }
                if(v<quietestVal) { quietestVal=v; quietestSec=i }
            }
        }
        if(loudestSec>=0) picked.add(loudestSec)
        if(quietestSec>=0) picked.add(quietestSec)
        val macro=org.json.JSONArray()
        for(sec in picked.sorted()) {
            macro.put(org.json.JSONArray(listOf(sec,shortArr.optDouble(sec,-120.0))))
        }
        root.remove("shortLUFS_3s_step1s")
        root.put("shortLUFS_macro_sec_lufs",macro)
    }

    val pitchArr=root.optJSONArray("pitchPerSecond_medianHz_voiced50msCount_medianAbsStepCents")
    if(pitchArr!=null && pitchArr.length()>16) {
        var voicedSecs=0
        val hotspots=mutableListOf<Triple<Int,Int,Int>>()
        for(sec in 0 until pitchArr.length()) {
            val row=pitchArr.optJSONArray(sec) ?: continue
            voicedSecs++
            val hz=row.optInt(0,0)
            val step=row.optInt(2,-1)
            if(step>=25) hotspots.add(Triple(sec,hz,step))
        }
        val topHotspots=hotspots.sortedByDescending { it.third }.take(12).sortedBy { it.first }
        root.remove("pitchPerSecond_medianHz_voiced50msCount_medianAbsStepCents")
        root.put("voicedSecondsCount",voicedSecs)
        if(topHotspots.isNotEmpty()) {
            val arr=org.json.JSONArray()
            for((sec,hz,st) in topHotspots) arr.put(org.json.JSONArray(listOf(sec,hz,st)))
            root.put("pitchHotspots_sec_hz_stepCt",arr)
        }
    }

    // Omit clean/zero diagnostic noise arrays when there are zero near-rail frames.
    if(root.optLong("nearRailFrames",0L)==0L && root.optInt("confirmedClipRuns",0)==0) {
        val nr=root.optJSONArray("nearRailSeconds")
        if(nr!=null && nr.length()==0) root.remove("nearRailSeconds")
    }
    return root.toString()
}

// Select high-value listening windows guided by local loudness transitions, clipping hotspots,
// vocal clip boundaries/punch-ins, and pitch instability while staying strictly within budget.
internal fun selectImportantSpans(
    focus:Span,
    budget:Long,
    reading:Reading,
    vocalBoundaries:List<Long> = emptyList(),
    pitchStepCentsBySec:Map<Int,Int> = emptyMap(),
):List<Span> {
    if(focus.size<3 || budget<3) return emptyList()
    if(focus.size<=budget) return listOf(focus)
    val n=if(budget>=9L*RATE) 3 else 1
    val width=budget/n
    if(n==1) {
        val mid=focus.from+(focus.size-width)/2
        return listOf(Span(mid,mid+width))
    }
    val json=runCatching { org.json.JSONObject(reading.metrics) }.getOrNull()
    val shortArr=json?.optJSONArray("shortLUFS_3s_step1s")
    val clipArr=json?.optJSONArray("nearRailSeconds")
    val scores=mutableMapOf<Long,Double>()
    fun addScore(frame:Long,weight:Double) {
        if(frame !in focus.from until focus.until) return
        val bucket=((frame-focus.from)/RATE)
        scores[bucket]=(scores[bucket] ?: 0.0)+weight
    }
    // 1. Vocal entrances, exits, and punch-in boundaries
    vocalBoundaries.forEachIndexed { idx, frame ->
        addScore(frame,if(idx==0) 5.0 else 3.5)
    }
    // 2. Clipping / peak hotspots
    if(clipArr!=null) for(i in 0 until clipArr.length()) {
        addScore(clipArr.optInt(i).toLong()*RATE,6.0)
    }
    // 3. Verse-to-chorus loudness jumps and climaxes
    if(shortArr!=null && shortArr.length()>1) {
        var maxLufs=-120.0
        var maxSec=-1
        for(i in 0 until shortArr.length()) {
            val cur=shortArr.optDouble(i,-120.0)
            val frame=i.toLong()*RATE
            if(frame in focus.from until focus.until && cur>maxLufs) {
                maxLufs=cur; maxSec=i
            }
            if(i>0) {
                val prev=shortArr.optDouble(i-1,-120.0)
                val jump=abs(cur-prev)
                if(cur>-50 && prev>-50 && jump>=3.0) addScore(frame,minOf(6.0,jump))
            }
        }
        if(maxSec>=0) addScore(maxSec.toLong()*RATE,5.5)
    }
    // 4. Pitch instability / potential tuning artifact hotspots
    for((sec,cents) in pitchStepCentsBySec) {
        if(cents>=25) addScore(sec.toLong()*RATE,minOf(5.0,cents/15.0))
    }
    if(scores.isEmpty()) {
        return List(n) { i ->
            val a=focus.from+(focus.size-width)*(2*i+1)/(2*n)
            Span(a,a+width)
        }
    }
    // Greedily pick non-overlapping windows centered on top-scored hotspots, falling back to even spread.
    val chosen=mutableListOf<Span>()
    fun overlaps(cand:Span)=chosen.any { it.from<cand.until && cand.from<it.until }
    for((sec,_) in scores.entries.sortedByDescending {it.value}) {
        if(chosen.size>=n) break
        val center=focus.from+sec*RATE
        val start=(center-width/2).coerceIn(focus.from,focus.until-width)
        val cand=Span(start,start+width)
        if(!overlaps(cand)) chosen.add(cand)
    }
    for(i in 0 until n) {
        if(chosen.size>=n) break
        val a=focus.from+(focus.size-width)*(2*i+1)/(2*n)
        val cand=Span(a,a+width)
        if(!overlaps(cand)) chosen.add(cand)
    }
    return chosen.sortedBy {it.from}
}
