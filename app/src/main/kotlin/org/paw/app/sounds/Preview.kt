package org.paw.app.sounds

import android.media.*
import java.io.File
import kotlinx.coroutines.*
import org.paw.app.model.InstrumentSampleBinding
import kotlin.math.*

/** An output-only audition bus. No engine track, transport, project or retrospective writes. */
internal class Preview(private val project: File, private val scope: CoroutineScope, private val error: (String) -> Unit) {
    @Volatile var volume = 0.42f
    private val voices = linkedMapOf<Int, List<Job>>()
    private var cached: Pair<String,FloatArray>? = null
    private var generation = 0
    fun stop() {
        ++generation
        voices.values.forEach { group -> group.forEach { it.cancel() } }
        voices.clear()
    }
    fun release(key: Int) { voices.remove(key)?.forEach { it.cancel() } }
    fun play(b: InstrumentSampleBinding, key: Int = -1, velocity: Float = 1f, transpose: Boolean = false) {
        playKeys(b, key, listOf(if (transpose) key else b.rootNote), velocity)
    }
    // Group by the physical key, so releasing one chord cannot silence another's fifth.
    fun playKeys(b: InstrumentSampleBinding, owner: Int, pitches: List<Int>, velocity: Float) {
        if (owner < 0) stop() else release(owner)
        val notes = pitches.take(8)
        while (voices.values.sumOf { it.size } + notes.size > 8) release(voices.keys.first())
        voices[owner] = notes.map { startVoice(b, it, velocity / sqrt(notes.size.toFloat())) }
    }
    private fun startVoice(b: InstrumentSampleBinding, key: Int, velocity: Float): Job {
        val token = generation
        val path = File(project,b.take)
        val cacheKey = "${b.take}:${b.srcStart}:${b.length}"
        val previous = cached?.takeIf { it.first == cacheKey }?.second
        val step = 2.0.pow(((key - b.rootNote) + b.fineTuneCents / 100.0) / 12)
        return scope.launch {
            try {
                val wav = withContext(Dispatchers.IO) { KitWave(path) }
                val length = b.length.toInt()
                val samples = if (length <= wav.rate * 12) previous ?: withContext(Dispatchers.IO) {
                    wav.pcm(b.srcStart.toInt(), length)
                } else null
                if (generation != token) return@launch
                if (samples != null) cached = cacheKey to samples
                withContext(Dispatchers.IO) {
                    val fmt = AudioFormat.Builder().setSampleRate(wav.rate)
                        .setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build()
                    val audio = AudioTrack.Builder().setAudioFormat(fmt).setBufferSizeInBytes(8192)
                        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()).build()
                    try {
                        ensureActive()
                        audio.play()
                        val block = FloatArray(512)
                        var pos = 0.0
                        var data = samples ?: FloatArray(0)
                        var base = 0
                        var sent = 0
                        while (pos < length - 1) {
                            ensureActive()
                            var n = 0
                            while (n < block.size && pos < length - 1) {
                                val p = if (b.reverse) length - 1.0 - pos else pos
                                val i = p.toInt().coerceIn(0,length-2)
                                if (i < base || i+1 >= base + data.size / wav.channels) {
                                    base = if (b.reverse) max(0,i-16382) else i
                                    data = wav.pcm(b.srcStart.toInt()+base,min(16384,length-base))
                                }
                                val edge = min(1.0,min(pos,length-1-pos) / max(1,b.fadeFrames)).toFloat()
                                val gain = volume * b.gain * velocity * edge
                                for (channel in 0..1) {
                                    val at = (i-base)*wav.channels + min(channel,wav.channels-1)
                                    val v = data[at] + (data[at+wav.channels]-data[at])*(p-i).toFloat()
                                    block[n++] = (v*gain*min(1f,1f + if (channel==0) -b.pan else b.pan)).coerceIn(-1f,1f)
                                }
                                pos += step
                            }
                            val wrote=audio.write(block,0,n,AudioTrack.WRITE_BLOCKING)
                            check(wrote == n)
                            sent += n/2
                        }
                        withTimeoutOrNull(250) { while (audio.playbackHeadPosition < sent) delay(5) }
                    } finally {
                        runCatching { audio.pause(); audio.flush() }
                        audio.release()
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (token == generation) error("Preview unavailable · reimport or relink this sound") }
        }
    }
}
