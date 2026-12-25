package org.paw.app.sounds

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

internal data class SoundPitch(val root: Int, val confidence: Float, val hz: Double = 0.0)

internal fun suggestPitch(wave: KitWave, name: String, category: String): SoundPitch? {
    if (category in listOf("Drums", "FX", "Loops", "Stems")) return null
    val tagged = wave.embeddedRoot
    val named = namedRoot(name)
    val measured = wave.pitch()
    // Samplers frequently write the same unity key into every smpl chunk.
    // An octave conflict is meaningful even if the two pitch classes match.
    if (measured != null && measured.confidence >= .58f) {
        val agreeing = listOfNotNull(tagged,named).firstOrNull { abs(it-measured.root) <= 1 }
        return if (agreeing == null) measured else measured.copy(root=agreeing)
    }
    if (named != null) return SoundPitch(named,.85f)
    if (tagged != null && measured == null) return SoundPitch(tagged,.45f)
    return measured
}

internal fun categoryOf(path: String): String {
    val p = path.lowercase()
    return when {
        "stem" in p -> "Stems"
        "loop" in p -> "Loops"
        "bass" in p || "808" in p -> "Bass"
        Regex("(^|[/ _-])(fx|textures?|noise|risers?)([/ _.-]|$)").containsMatchIn(p) -> "FX"
        "guitar" in p || "gtr" in p -> "Guitars"
        Regex("piano|keys|organ|synth").containsMatchIn(p) -> "Keys"
        Regex("drum|kick|snare|hat|tom|clap|crash|ride|perc|rim|cymbal").containsMatchIn(p) -> "Drums"
        else -> "Unsorted"
    }
}

internal fun noteName(n: Int): String = listOf("C","C♯","D","D♯","E","F","F♯","G","G♯","A","A♯","B")[n % 12] + (n / 12 - 1)
internal fun namedRoot(name: String): Int? {
    val m = Regex("""(?i)(?:^|[ _-])([A-G])([#b]?)([0-8])(?:[ _.-]|$)""").find(name) ?: return null
    val (pc, alt, octave) = m.destructured
    return ((octave.toInt() + 1) * 12 + "C D EF G A B".indexOf(pc.uppercase()) +
        when (alt) { "#" -> 1; "b" -> -1; else -> 0 }).coerceIn(0, 127)
}

internal fun tempoOf(name: String): Int? =
    Regex("""(?i)(?:^|[ _-])(\d{2,3})\s*bpm|(?:^|[ _-])([6-9]\d|[12]\d\d)(?=\.[a-z]+$)""")
        .find(name)?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() }?.toIntOrNull()?.takeIf { it in 30..300 }

internal fun keyOf(name: String) =
    Regex("""(?i)(?:^|[ _-])([a-g][#b]?\s*(?:min(?:or)?|maj(?:or)?|m))(?=[ _.-]|$)""").find(name)?.groupValues?.get(1).orEmpty()

internal fun safeKitPath(name: String): String {
    val p = name.replace('\\', '/').removeSuffix("/")
    require(p.length in 1..900 && ':' !in p && p.none { it.isISOControl() } &&
        p.split('/').let { parts -> parts.size <= 24 && parts.none { it in listOf("", ".", "..") || it.toByteArray().size > 240 } })
        { "Unsafe kit path" }
    return p
}

internal class KitWave(val file: File) {
    val rate: Int
    val channels: Int
    val frames: Int
    private val bytes: Int
    private val floating: Boolean
    private val data: Long
    var embeddedRoot: Int? = null
        private set

    init {
        var tag = 0
        var ch = 0
        var sr = 0
        var bits = 0
        var offset = 0L
        var size = 0L
        RandomAccessFile(file, "r").use { f ->
            fun int() = Integer.reverseBytes(f.readInt())
            fun short() = java.lang.Short.reverseBytes(f.readShort()).toInt() and 65535
            require(f.readInt() == 0x52494646 && f.skipBytes(4) == 4 && f.readInt() == 0x57415645) { "Expected WAV" }
            var chunks = 0
            while (f.filePointer + 8 <= f.length()) {
                require(++chunks <= 4096)
                val id = f.readInt()
                val n = int().toLong() and 0xffffffffL
                val end = f.filePointer + n
                if (end > f.length() && size > 0L && id != 0x64617461) break // incomplete trailing metadata only
                require(end <= f.length()) { "Truncated WAV" }
                when (id) {
                    0x666d7420 -> {
                        require(n >= 16)
                        tag = short(); ch = short(); sr = int()
                        f.skipBytes(6); bits = short()
                        if (tag == 65534 && n >= 40) { f.skipBytes(8); tag = short() }
                    }
                    0x736d706c -> if (n >= 36) { f.skipBytes(12); embeddedRoot = int().takeIf { it in 0..127 } }
                    0x64617461 -> { offset = f.filePointer; size = n }
                }
                f.seek(end + (n and 1L))
            }
        }
        require(sr in 8000..192000 && ch in 1..2 && ((tag == 1 && bits in listOf(16,24,32)) || (tag == 3 && bits == 32))) { "Unsupported PCM" }
        rate = sr; channels = ch; bytes = bits / 8; floating = tag == 3; data = offset
        frames = (size / (bytes * channels)).toInt()
        require(frames > 1 && size == frames.toLong() * channels * bytes) { "Incomplete sample" }
    }

    fun pcm(start: Int, count: Int): FloatArray {
        require(start >= 0 && count in 1..(rate * 60) && start <= frames - count)
        val result = FloatArray(count * channels)
        val b = ByteBuffer.allocate(49152).order(ByteOrder.LITTLE_ENDIAN)
        RandomAccessFile(file, "r").use { f ->
            f.seek(data + start.toLong() * channels * bytes)
            var at = 0
            while (at < result.size) {
                val n = min(result.size - at, b.capacity() / bytes)
                f.readFully(b.array(), 0, n * bytes)
                b.rewind()
                repeat(n) {
                    result[at++] = when {
                        floating -> b.float.let { if (it.isFinite()) it.coerceIn(-4f, 4f) else 0f }
                        bytes == 2 -> b.short / 32768f
                        bytes == 3 -> ((b.short.toInt() and 65535) or (b.get().toInt() shl 16)) / 8388608f
                        else -> b.int / 2147483648f
                    }
                }
            }
        }
        return result
    }

    fun peaks(): List<Int> {
        val x = pcm(0, min(frames, rate * 8))
        return List(80) { i ->
            var peak = 0f
            for (j in i*x.size/80 until (i+1)*x.size/80) peak = max(peak, abs(x[j]))
            (peak * 100).roundToInt().coerceAtMost(100)
        }
    }

    // Normalized autocorrelation over overlapping stable windows. Prefer the first
    // convincing local maximum and require agreement before suggesting a root.
    fun pitch(): SoundPitch? {
        if (frames < rate / 10) return null
        val x = pcm(0, min(frames, rate))
        val stride = (rate / 9000).coerceAtLeast(1)
        val fs = rate.toDouble() / stride
        val y = DoubleArray(x.size / channels / stride) { i ->
            var sum = 0.0
            for (j in 0 until stride * channels) sum += x[i*stride*channels+j]
            sum / (stride * channels)
        }
        val windows = listOf(0.025, 0.085, 0.16, 0.26, 0.40).mapNotNull { time ->
            val lo = (fs * time).toInt()
            val hi = min(lo + (fs * .115).toInt(), y.size)
            if (hi - lo < fs * 0.06) return@mapNotNull null
            val scores = DoubleArray((fs / 42).toInt() + 2)
            for (lag in 1 until scores.size) {
                var a = 0.0; var b = 0.0; var xy = 0.0
                for (j in lo until hi - lag) {
                    val u = y[j]; val v = y[j + lag]
                    xy += u*v; a += u*u; b += v*v
                }
                scores[lag] = xy / sqrt(a*b + 1e-12)
            }
            val threshold = max(0.45, scores.drop((fs / 1300).toInt()).max() * 0.88)
            val lag = ((fs / 1300).toInt() until scores.lastIndex).firstOrNull {
                scores[it] >= threshold && scores[it] >= scores[it-1] && scores[it] > scores[it+1]
            } ?: return@mapNotNull null
            val mid = scores[lag]
            val d = (scores[lag-1] - scores[lag+1]) * 0.5 / (scores[lag-1] - 2*mid + scores[lag+1])
            val hz = fs / (lag + d)
            SoundPitch((69 + 12 * log2(hz / 440)).roundToInt(), mid.toFloat(), hz)
        }
        val group = windows.groupBy { it.root }.values.maxByOrNull { it.size } ?: return null
        return SoundPitch(group.first().root, group.map { it.confidence }.average().toFloat() *
            (group.size / max(3, windows.size).toFloat()), group.map { it.hz }.average())
    }
}
