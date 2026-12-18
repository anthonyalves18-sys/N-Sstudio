package org.paw.app

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** One complex radix-2 transform packs L in the real part, R in the imaginary
 * part. Pairing opposite bins cancels the cross term. Hard-panned and
 * anti-phase signals therefore remain visible. Levels are Hann-coherent
 * sine amplitudes averaged in power over the two channels. */
internal class StereoFft(val n: Int) {
    init { require(n == 4096 || n == 8192) }
    private val r = DoubleArray(n)
    private val i = DoubleArray(n)
    private val window = DoubleArray(n) { .5 - .5*cos(2*PI*it/n) }
    private val cosine = DoubleArray(n/2) { cos(2*PI*it/n) }
    private val sine = DoubleArray(n/2) { -sin(2*PI*it/n) }
    private val rev = IntArray(n) { Integer.reverse(it) ushr (32-Integer.numberOfTrailingZeros(n)) }
    val power = DoubleArray(n/2)

    fun analyze(input: ShortArray) {
        for (p in 0 until n) {
            val w = window[p] / 32768
            val j = rev[p]
            r[j] = input[2*p]*w
            i[j] = input[2*p+1]*w
        }
        var half = 1
        while (half < n) {
            val stride = n / (half*2)
            var base = 0
            while (base < n) {
                for (a in base until base+half) {
                    val b = a+half
                    val t = (a-base)*stride
                    val x = r[b]*cosine[t] - i[b]*sine[t]
                    val y = r[b]*sine[t] + i[b]*cosine[t]
                    r[b] = r[a]-x
                    i[b] = i[a]-y
                    r[a] += x
                    i[a] += y
                }
                base += half*2
            }
            half *= 2
        }
        val scale = 4.0/(n*n)
        for (b in 1 until n/2) {
            val a = n-b
            power[b] = (r[b]*r[b] + i[b]*i[b] + r[a]*r[a] + i[a]*i[a])*scale
        }
    }
}

internal const val COLUMNS = 360
internal fun spectrumHz(column: Float): Float = 20f * 1000f.pow(column/(COLUMNS-1))
internal fun spectrumDb(power: Double) = (10*log10(power.coerceAtLeast(1e-12))).toFloat()

internal data class Spectrum(
    val n: Int,
    val mean: FloatArray,
    val hold: FloatArray,
    val slices: List<FloatArray>,
    val sliceFrames: Int,
    val dominantHz: Double?,
    val dominantDb: Float?,
    val sibilantShare: Double?,
    val highFrame: Long?,
    val bands: List<Double>,
)

internal fun smoothSpectrum(line: FloatArray, radius: Int): FloatArray {
    if (radius == 0) return line
    return FloatArray(line.size) { x ->
        val lo = max(0,x-radius)
        val hi = min(line.lastIndex,x+radius)
        var energy = 0.0
        for (i in lo..hi) energy += 10.0.pow(line[i]*.1)
        spectrumDb(energy/(hi-lo+1))
    }
}

/** Analyze interleaved PCM in bounded space. The 50% hop and the hold scan
 * every window. The history uses at most 900 time buckets per overlay. */
internal suspend fun spectrum(file: File, n: Int): Spectrum = RandomAccessFile(file,"r").use { input ->
    val job = currentCoroutineContext()
    val fft = StereoFft(n)
    val total = (input.length()-44L)/4
    require(total > 0)
    val hop = n/2
    val stride = max(1,ceil(total.toDouble()/hop/900).toInt())
    val slices = mutableListOf<FloatArray>()
    val bins = IntArray(COLUMNS+1) { (spectrumHz(it-.5f)*n/RATE).roundToInt().coerceIn(1,hop-1) }
    fun project(values: DoubleArray, divisor: Int) = FloatArray(COLUMNS) { x ->
        var peak = 0.0
        for (j in bins[x] until max(bins[x]+1, bins[x+1])) peak = max(peak, values[j])
        spectrumDb(peak/divisor)
    }
    val sum = DoubleArray(hop)
    val hold = DoubleArray(hop)
    val group = DoubleArray(hop)
    val raw = ByteArray(n*4)
    val buffer = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
    val data = ShortArray(n*2)
    var count = 0
    var size = 0
    var highFrame: Long? = null
    var highPower = 1e-10
    var at = 0L
    val hiLo = 5000*n/RATE
    val hiHi = 10000*n/RATE
    input.seek(44)
    while (at < total) {
        job.ensureActive()
        val first = if (count == 0) 0 else hop
        if (first > 0) data.copyInto(data,0,2*hop,2*n)
        val read = min((n-first).toLong(), total-at-first).coerceAtLeast(0).toInt()
        input.readFully(raw,0,read*4)
        buffer.position(0)
        buffer.get(data,first*2,read*2)
        data.fill(0,(first+read)*2)
        fft.analyze(data)
        var high = 0.0
        for (j in 1 until hop) {
            val p = fft.power[j]
            group[j] += p
            sum[j] += p
            hold[j] = max(hold[j],p)
            if (j in hiLo until hiHi) high += p
        }
        if (high > highPower) {
            highFrame = min(total-1,at+hop)
            highPower = high
        }
        size++
        count++
        if (size == stride || at+n >= total) {
            slices.add(project(group, size))
            group.fill(0.0)
            size = 0
        }
        if (at+n >= total) break
        at += hop
    }
    val best = (bins.first()..bins.last()).maxBy { sum[it] }
    val defined = sum[best]/count > 1e-12
    val edges = listOf(20,100,300,1000,3000,5000,10000,20000).map { (it*n.toDouble()/RATE).roundToInt() }
    val bands = edges.zipWithNext { a,b -> (a until b).sumOf { sum[it] } }
    val all = bands.sum()
    Spectrum(n,project(sum,count),project(hold,1),slices,hop*stride,
        if (defined) best.toDouble()*RATE/n else null,
        if (defined) spectrumDb(sum[best]/count) else null,
        if (all > 1e-12) 100*bands[5]/all else null, highFrame,
        if (all > 1e-12) bands.map { it*100/all } else emptyList())
}
