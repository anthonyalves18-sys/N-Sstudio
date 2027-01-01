package org.paw.app.snap

import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import org.json.JSONArray
import org.json.JSONObject
import org.paw.app.ENGINE_STATE_SLOTS
import org.paw.app.Engine
import org.paw.app.ST_IN_CHANNELS
import org.paw.app.ST_IN_DEVICE_ID
import org.paw.app.ST_INPUT_OPEN
import org.paw.app.ST_OUT_DEVICE_ID
import org.paw.app.ST_OUTPUT_OPEN
import org.paw.app.ST_PLAYHEAD
import org.paw.app.ST_PREVIEW_POS
import org.paw.app.ST_REC_FRAMES
import org.paw.app.ST_REC_RESULT_READY
import org.paw.app.ST_REC_START_FRAME
import org.paw.app.ST_RECORDING
import org.paw.app.ST_SAMPLE_RATE
import org.paw.app.ST_TRANSPORT
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

// The one seam between the UI and the C++ engine. Everything the controller
// or a screen can call is stubbed here with deterministic fakes, so the whole
// real UI (screens, SongController, model) composes on the JVM with no
// native library. Configure the static state below before building a
// controller; reset() between tests.
@Implements(Engine::class)
class ShadowEngine {
    @Implementation
    fun tuneTake(input:String, output:String, settings:FloatArray, mix:Float, stop:java.util.function.BooleanSupplier):FloatArray? {
        val trace=java.io.File("/tmp/nos-curve.txt")
        if(!trace.exists() || stop.getAsBoolean()) return null
        return trace.readLines().map { it.toFloat() }.toFloatArray()
    }

    @Implementation
    fun analyzeBeat(path: String, startFrame: Long, frameCount: Long, stop: java.util.function.BooleanSupplier): FloatArray? {
        if (stop.getAsBoolean()) return null
        analyzeBeatCalls++
        return beatAnalysisResult?.copyOf() ?: floatArrayOf(
            1f, // ok
            0f, // tonic C
            2f, // Natural minor
            0.86f, // key confidence
            3f, // alt Eb
            1f, // Major
            0f, // tuning cents
            140f, // BPM
            0.91f, // BPM confidence
            70f, // half BPM
            0f, // double BPM
            0f, // flags
        )
    }

    companion object {
        var beatAnalysisResult: FloatArray? = null
        var analyzeBeatCalls: Int = 0
        var transport: Int = 0
        var playheadFrame: Long = 0L
        var recording: Boolean = false
        var recFrames: Long = 0L
        var recStartFrame: Long = -1L
        var inputOpen: Boolean = true
        var outputOpen: Boolean = true
        var inChannels: Int = 2

        /** trackId → meter peak (0..1); MASTER_TRACK_ID for the master bus. */
        var meters: Map<Int, Float> = emptyMap()

        /** take file name (not path) → frames; what wavInfo/computePeaks serve. */
        var takeFrames: MutableMap<String, Long> = mutableMapOf()

        /** A finished recording parked for the next poll: the longs and paths
         *  recordResultLongs/recordResultPaths hand out once. */
        var recordResult: Pair<LongArray, Array<String>>? = null

        /** The last setMetronome call's (bpm, beatsPerBar). */
        var metronome: Pair<Float, Int>? = null
        /** Samples in the last bank pushed, or -1 when none was. Written
         *  from the sampler's thread. */
        @Volatile var bankSize: Int = -1
        val pushedMidiEvents: MutableList<List<Any>> = mutableListOf()
        @Volatile var panicCount: Int = 0

        fun reset() {
            beatAnalysisResult = null
            analyzeBeatCalls = 0
            bankSize = -1
            pushedMidiEvents.clear()
            panicCount = 0
            transport = 0
            playheadFrame = 0L
            recording = false
            recFrames = 0L
            recStartFrame = -1L
            inputOpen = true
            outputOpen = true
            inChannels = 2
            meters = emptyMap()
            takeFrames = mutableMapOf()
            recordResult = null
            metronome = null
            lastInputId = 42
            lastOutputId = 8
            lastPreferMedia = false
            overrideActualInId = null
            overrideActualOutId = null
            outSampleRate = 48000
            outHwSampleRate = 48000
            inSampleRate = 48000
            inHwSampleRate = 48000
            outBurstFrames = 192
            inBurstFrames = 192
            outLatencyMs = -1f
            inLatencyMs = -1f
            driftPpm = 0f
            openStreamsError = ""
            finishSyncCalled = false
        }

        @Volatile var lastInputId: Int = 42
        @Volatile var lastOutputId: Int = 8
        @Volatile var lastPreferMedia: Boolean = false
        @Volatile var overrideActualInId: Int? = null
        @Volatile var overrideActualOutId: Int? = null
        @Volatile var outSampleRate: Int = 48000
        @Volatile var outHwSampleRate: Int = 48000
        @Volatile var inSampleRate: Int = 48000
        @Volatile var inHwSampleRate: Int = 48000
        @Volatile var outBurstFrames: Int = 192
        @Volatile var inBurstFrames: Int = 192
        @Volatile var outLatencyMs: Float = -1f
        @Volatile var inLatencyMs: Float = -1f
        @Volatile var driftPpm: Float = 0f
        @Volatile var openStreamsError: String = ""
        @Volatile var finishSyncCalled: Boolean = false
    }

    /** Swallows the real init block's System.loadLibrary. */
    @Implementation
    fun __constructor__() {
    }

    // ---- streams ----

    @Implementation
    fun openStreams(
        inputDeviceId: Int,
        outputDeviceId: Int,
        sampleRate: Int,
        builtinMic: Boolean,
        preferMediaOutput: Boolean,
    ): String {
        if (openStreamsError.isNotEmpty()) return openStreamsError
        lastInputId = inputDeviceId
        lastOutputId = outputDeviceId
        lastPreferMedia = preferMediaOutput
        inputOpen = inputDeviceId != 0
        outputOpen = true
        return ""
    }

    @Implementation
    fun closeStreams() {
    }

    @Implementation
    fun routeLatencyFrames(): Int {
        if (outLatencyMs <= 0f) return -1
        val total = outLatencyMs + if (inLatencyMs > 0f) inLatencyMs else 0f
        return (total * outSampleRate / 1000f + 0.5f).toInt()
    }

    @Implementation
    fun routeDiagnostics(): FloatArray {
        val actualOut = (overrideActualOutId ?: lastOutputId).toFloat()
        val actualIn = if (inputOpen) (overrideActualInId ?: lastInputId).toFloat() else 0f
        val total = if (outLatencyMs > 0f) outLatencyMs + if (inLatencyMs > 0f) inLatencyMs else 0f else -1f
        return floatArrayOf(
            actualOut, actualIn,
            outSampleRate.toFloat(), outHwSampleRate.toFloat(),
            if (inputOpen) inSampleRate.toFloat() else -1f,
            if (inputOpen) inHwSampleRate.toFloat() else -1f,
            outBurstFrames.toFloat(),
            if (inputOpen) inBurstFrames.toFloat() else -1f,
            outLatencyMs,
            if (inputOpen) inLatencyMs else -1f,
            total,
            driftPpm,
        )
    }

    @Implementation
    fun setInputGain(gain: Float) {
    }

    @Implementation
    fun setRecordMonitorBalance(backingDimGain: Float, monitorBoostGain: Float) {
    }

    // ---- song scope ----

    @Implementation
    fun openSong(gen: Long) {
    }

    @Implementation
    fun setTrackAutomation(gen: Long, trackId: Int, kinds: IntArray, slots: IntArray, ports: IntArray,
                           counts: IntArray, frames: LongArray, values: FloatArray, curves: IntArray, phases: DoubleArray) {}

    @Implementation
    fun syncClips(
        gen: Long,
        trackId: Int,
        paths: Array<String>,
        srcStarts: LongArray,
        lengths: LongArray,
        timelineStarts: LongArray,
        fadeIns: LongArray,
        fadeOuts: LongArray,
        gains: LongArray,
    ) {
    }

    @Implementation
    fun removeTrack(gen: Long, trackId: Int) {
    }

    @Implementation
    fun setTrackParams(
        gen: Long,
        trackId: Int,
        gain: Float,
        pan: Float,
        pocketSource: Int,
        pocketDepth: Int,
        mute: Boolean,
        solo: Boolean,
        armed: Boolean,
        inputMode: Int,
        monitor: Boolean,
    ) {
    }

    // ---- transport ----

    @Implementation
    fun transportPlayPause(): Int {
        transport = if (transport == 0) 1 else 0
        return transport
    }

    @Implementation
    fun transportStopAll() {
        transport = 0
        recording = false
    }

    @Implementation
    fun transportSeek(frame: Long) {
        playheadFrame = frame
    }

    @Implementation
    fun setMetronome(gen: Long, enabled: Boolean, bpm: Float, beatsPerBar: Int) {
        metronome = bpm to beatsPerBar
    }

    @Implementation
    fun setSamples(gen: Long, trackIds: IntArray, paths: Array<String>, srcStarts: LongArray, lengths: LongArray): Int {
        bankSize = paths.size
        return paths.size
    }

    @Implementation
    fun triggerSample(index: Int, velocity: Float) {
    }

    @Implementation
    fun setHits(gen: Long, frames: LongArray, samples: IntArray, velocities: FloatArray) {
    }

    @Implementation
    fun setPreview(gen: Long, frames: LongArray, samples: IntArray, velocities: FloatArray, loopFrames: Long) {
    }

    @Implementation
    fun mixdownSetSampler(
        trackIds: IntArray,
        paths: Array<String>,
        srcStarts: LongArray,
        lengths: LongArray,
        hitFrames: LongArray,
        hitSamples: IntArray,
        hitVelocities: FloatArray,
    ) {
    }

    @Implementation
    fun setLoop(gen: Long, enabled: Boolean, startFrame: Long, endFrame: Long) {
    }

    // ---- record ----

    @Implementation
    fun toggleRecordSession(gen: Long, dir: String, baseName: String, countInFramesIfStopped: Long): Int = 2

    @Implementation
    fun lastRecordError(): String = ""

    @Implementation
    fun finishRecordAsync(keepRolling: Boolean): Boolean = false

    @Implementation
    fun finishRecordSync(keepRolling: Boolean): Boolean {
        finishSyncCalled = true
        val had = recording || recordResult != null
        recording = false
        return had && recordResult != null
    }

    @Implementation
    fun recordResultLongs(): LongArray = recordResult?.first ?: longArrayOf(0, 0, 1, 0)

    @Implementation
    fun recordResultPaths(): Array<String> {
        val paths = recordResult?.second ?: emptyArray()
        recordResult = null
        return paths
    }

    // ---- state / meters ----

    @Implementation
    fun engineState(dst: LongArray) {
        java.util.Arrays.fill(dst, 0, ENGINE_STATE_SLOTS, 0L)
        dst[ST_TRANSPORT] = transport.toLong()
        dst[ST_PLAYHEAD] = playheadFrame
        dst[ST_REC_START_FRAME] = recStartFrame
        dst[ST_REC_FRAMES] = recFrames
        dst[ST_RECORDING] = if (recording) 1L else 0L
        dst[ST_OUTPUT_OPEN] = if (outputOpen) 1L else 0L
        dst[ST_INPUT_OPEN] = if (inputOpen) 1L else 0L
        dst[ST_IN_CHANNELS] = inChannels.toLong()
        dst[ST_IN_DEVICE_ID] = if (inputOpen) (overrideActualInId ?: lastInputId).toLong() else 0L
        dst[ST_OUT_DEVICE_ID] = if (outputOpen) (overrideActualOutId ?: lastOutputId).toLong() else 0L
        dst[ST_SAMPLE_RATE] = outSampleRate.toLong()
        dst[ST_PREVIEW_POS] = -1L
        dst[ST_REC_RESULT_READY] = if (recordResult != null) 1L else 0L
    }

    @Implementation
    fun engineMeters(ids: IntArray, peaks: FloatArray): Int {
        var n = 0
        for ((id, peak) in meters) {
            if (n >= ids.size) break
            ids[n] = id
            peaks[n] = peak
            n++
        }
        return n
    }

    @Implementation
    fun engineShutdown() {
    }

    // ---- peaks / file info ----

    @Implementation
    fun wavInfo(path: String): LongArray {
        val frames = takeFrames[java.io.File(path).name] ?: return longArrayOf(0, 0, 0)
        return longArrayOf(frames, 2, 48000)
    }

    /** A plausible musical waveform: phrase-shaped envelope with transients,
     *  companded to the sqrt domain like Peaks.cpp. Deterministic per bucket
     *  and per file name, so snapshots are stable. */
    @Implementation
    fun computePeaks(path: String, bucketFrames: Int): ByteArray {
        val frames = takeFrames[java.io.File(path).name] ?: return ByteArray(0)
        val buckets = ((frames + bucketFrames - 1) / bucketFrames).toInt()
        // Measure a generated PCM test tone with a pulsed envelope. A large
        // hash added to Float phase used to erase the detail of the fixture.
        val seed=java.io.File(path).name.hashCode().mod(1000)
        val period=170+seed%94
        val tone=FloatArray(period) { sin(2.0*Math.PI*it/period).toFloat() }
        val out=ByteArray(buckets*2)
        for(i in 0 until buckets) {
            val t=i*bucketFrames/48000.0
            val pulse=((t*(3+seed%5)+seed*.017)%1)
            val level=(.52+.42*sin(t*(3+seed%4)+seed))*(1-pulse)*(.8+.2*sin(t*76))
            var lo=0f
            var hi=0f
            for(j in i*bucketFrames until minOf((i+1)*bucketFrames,frames.toInt())) {
                val sample=tone[j%period]*level.toFloat()
                lo=minOf(lo,sample)
                hi=maxOf(hi,sample)
            }
            out[2*i]=(-sqrt(-lo)*127).toInt().toByte()
            out[2*i+1]=(sqrt(hi)*127).toInt().toByte()
        }
        return out
    }

    // ---- effects ----

    @Implementation
    fun scanEffects(dir: String): String = builtinCatalogJson()

    @Implementation
    fun setChain(
        gen: Long,
        trackId: Int,
        sampleRate: Int,
        effectIds: Array<String>,
        controlValues: Array<FloatArray>,
        bypasses: BooleanArray,
        mixes: FloatArray,
    ) {
    }

    @Implementation
    fun compression(gen: Long, trackId: Int, index: Int): Float = .46f

    @Implementation
    fun eqResponse(settings: FloatArray, rate: Int): FloatArray {
        check((0..6).all { settings[it*5+3]==0f }) // flat screenshot fixture only
        return FloatArray(181)
    }

    @Implementation
    fun setEffectParam(gen: Long, trackId: Int, unitIdx: Int, controlIdx: Int, value: Float) {
    }

    @Implementation
    fun setEffectUnitState(gen: Long, trackId: Int, unitIdx: Int, bypass: Boolean, mix: Float) {
    }

    @Implementation
    fun setEffectLevelMatch(gen: Long, trackId: Int, unitIdx: Int, enabled: Boolean) {
    }

    @Implementation
    fun effectLevelMatchDb(gen: Long, trackId: Int, index: Int): Float = 0f

    // ---- mixdown ----

    @Implementation
    fun mixdownBegin() {
    }

    @Implementation
    fun mixdownAddTrack(
        trackId: Int,
        isMaster: Boolean,
        gain: Float,
        pan: Float,
        pocketSource: Int,
        pocketDepth: Int,
        mute: Boolean,
        solo: Boolean,
        paths: Array<String>,
        srcStarts: LongArray,
        lengths: LongArray,
        timelineStarts: LongArray,
        fadeIns: LongArray,
        fadeOuts: LongArray,
        gains: LongArray,
        effectIds: Array<String>,
        controlValues: Array<FloatArray>,
        effectBypasses: BooleanArray,
        effectMixes: FloatArray,
    ) {
    }

    @Implementation
    fun mixdownRun(sampleRate: Int, outPath: String, tailMs: Int, from: Long, until: Long, stats: LongArray): String = "snapshot harness: no mixdown"

    @Implementation
    fun setTrackInstrument(gen: Long, trackId: Int, enabled: Boolean, frozen: Boolean, params: FloatArray, seed: Int) {}

    @Implementation
    fun setTrackInstrumentParam(gen: Long, trackId: Int, paramIdx: Int, value: Float) {}

    @Implementation
    fun setTrackMidiSequence(
        gen: Long, trackId: Int, frames: LongArray, types: IntArray, channels: IntArray,
        data1: IntArray, data2: IntArray, values: FloatArray, endFrame: Long,
    ) {}

    @Implementation
    fun setTrackInstrumentSamples(
        gen: Long, trackId: Int, slotIndices: IntArray, paths: Array<String>, srcStarts: LongArray,
        lengths: LongArray, rootNotes: IntArray, fineTunes: FloatArray, gains: FloatArray,
        reverses: BooleanArray, loops: BooleanArray, gateds: BooleanArray, chokes: IntArray, layout: IntArray,
    ): Int = paths.count { it.isNotEmpty() }

    @Implementation
    fun pushMidiEvent(trackId: Int, type: Int, channel: Int, data1: Int, data2: Int, value: Float) {
        pushedMidiEvents.add(listOf(trackId, type, channel, data1, data2, value))
    }

    @Implementation
    fun panicInstruments() {
        panicCount++
    }

    @Implementation
    fun loadGuitarBankBytes(data: ByteArray): String = ""

    @Implementation
    fun loadGuitarBankFile(path: String): String = ""

    @Implementation
    fun guitarBankStatus(): String = "loaded NoS Sampled Guitars v1 (193 regions, 4 IRs)"

    @Implementation
    fun mixdownSetTrackInstrument(
        params: FloatArray, seed: Int, bpm: Float, frozen: Boolean,
        frames: LongArray, types: IntArray, channels: IntArray, data1: IntArray, data2: IntArray,
        values: FloatArray, endFrame: Long, slotIndices: IntArray, paths: Array<String>,
        srcStarts: LongArray, lengths: LongArray, rootNotes: IntArray, fineTunes: FloatArray,
        gains: FloatArray, reverses: BooleanArray, loops: BooleanArray, gateds: BooleanArray,
        chokes: IntArray, layout: IntArray,
    ) {}
}

/** Mirrors EffectHost::catalogJson() for the eight built-ins, ids and names
 *  matching BuiltinEffects.cpp so saved chains resolve. */
private fun builtinCatalogJson(): String {
    fun port(name: String, def: Float, min: Float, max: Float, log: Boolean = false, int: Boolean = false, toggle: Boolean = false) =
        JSONObject()
            .put("name", name)
            .put("def", def.toDouble())
            .put("min", min.toDouble())
            .put("max", max.toDouble())
            .put("log", log)
            .put("int", int)
            .put("toggle", toggle)

    fun plugin(id: String, name: String, ports: List<JSONObject>) =
        JSONObject()
            .put("id", "builtin:$id")
            .put("name", name)
            .put("stereo", true)
            .put("ports", JSONArray(ports))

    return JSONArray(
        listOf(
            plugin(
                "nos_eq7","Parametric EQ",listOf(60f,150f,400f,1000f,2500f,6000f,12000f).flatMap { f -> listOf(
                    port("On",1f,0f,1f),port("Type",0f,0f,4f),port("Frequency (Hz)",f,20f,20000f,true),
                    port("Gain (dB)",0f,-18f,18f),port("Q",1f,.3f,10f,true)) }),
            plugin(
                "paw_eq3", "PAW 3-Band EQ",
                listOf(
                    port("Low (dB)", 0f, -24f, 24f),
                    port("Mid (dB)", 0f, -24f, 24f),
                    port("Mid Freq (Hz)", 1000f, 125f, 8000f, log = true),
                    port("High (dB)", 0f, -24f, 24f),
                ),
            ),
            plugin(
                "paw_comp", "PAW Compressor",
                listOf(
                    port("Threshold (dB)", -15f, -60f, 0f),
                    port("Ratio (:1)", 4f, 1f, 16f, log = true),
                    port("Attack (ms)", 10f, 1f, 100f, log = true),
                    port("Release (ms)", 100f, 10f, 1000f, log = true),
                    port("Makeup (dB)", 0f, 0f, 24f),
                ),
            ),
            plugin(
                "nos_soothe", "Resonance Suppressor",
                listOf(
                    port("Intensity (%)", 38f, 0f, 100f),
                    port("Min Freq (Hz)", 320f, 80f, 4000f, log = true),
                    port("Max Freq (Hz)", 8400f, 1500f, 16000f, log = true),
                    port("Sensitivity (%)", 55f, 0f, 100f),
                    port("Selectivity (%)", 62f, 0f, 100f),
                    port("Attack (ms)", 12f, 1f, 80f, log = true),
                    port("Release (ms)", 85f, 15f, 400f, log = true),
                    port("Max Cut (dB)", 8.5f, 0f, 18f),
                ),
            ),
            plugin(
                "nos_air", "Harmonic Exciter",
                listOf(
                    port("Mid Air (%)", 36f, 0f, 100f),
                    port("High Air (%)", 48f, 0f, 100f),
                    port("Harmonic Drive (%)", 42f, 0f, 100f),
                    port("De-Harsh (%)", 55f, 0f, 100f),
                    port("Output (dB)", 0f, -12f, 12f),
                ),
            ),
            plugin(
                "paw_delay", "PAW Delay",
                listOf(
                    port("Time (ms)", 200f, 20f, 2000f, log = true),
                    port("Feedback (%)", 23.75f, 0f, 95f),
                    port("Mix (%)", 25f, 0f, 100f),
                ),
            ),
            plugin(
                "paw_reverb", "PAW Reverb",
                listOf(
                    port("Size (%)", 50f, 0f, 100f),
                    port("Damping (%)", 50f, 0f, 100f),
                    port("Pre-delay (ms)", 0f, 0f, 200f),
                    port("Mix (%)", 25f, 0f, 100f),
                ),
            ),
            plugin(
                "paw_chorus", "PAW Chorus",
                listOf(
                    port("Rate (Hz)", 0.7f, 0.05f, 10f, log = true),
                    port("Depth (%)", 50f, 0f, 100f),
                    port("Mix (%)", 25f, 0f, 100f),
                ),
            ),
            plugin(
                "paw_gate", "PAW Noise Gate",
                listOf(
                    port("Threshold (dB)", -60f, -80f, 0f),
                    port("Attack (ms)", 0.6f, 0.1f, 100f, log = true),
                    port("Hold (ms)", 125f, 0f, 500f),
                    port("Release (ms)", 100f, 10f, 1000f, log = true),
                ),
            ),
            plugin(
                "paw_limiter", "PAW Limiter",
                listOf(
                    port("Threshold (dB)", 0f, -24f, 0f),
                    port("Ceiling (dB)", 0f, -24f, 0f),
                    port("Release (ms)", 31.6f, 1f, 1000f, log = true),
                ),
            ),
            plugin(
                "paw_filter", "PAW Filter",
                listOf(
                    port("Mode (0=LP 1=HP)", 0f, 0f, 1f, int = true),
                    port("Cutoff (Hz)", 20000f, 20f, 20000f, log = true),
                    port("Resonance (Q)", 0.707f, 0.707f, 16f, log = true),
                ),
            ),
            plugin(
                "aw_drive", "Airwindows Drive",
                listOf(
                    port("Drive (%)", 25f, 0f, 100f),
                    port("Highpass (%)", 25f, 0f, 100f),
                    port("Output (%)", 75f, 0f, 100f),
                ),
            ),
            plugin(
                "aw_density3", "Airwindows Density3",
                listOf(
                    port("Density", 1f, -1f, 4f),
                    port("Highpass (%)", 0f, 0f, 100f),
                    port("Output (%)", 75f, 0f, 100f),
                ),
            ),
            plugin(
                "aw_galactic", "Airwindows Galactic",
                listOf(
                    port("Replace (%)", 75f, 0f, 100f),
                    port("Brightness (%)", 50f, 0f, 100f),
                    port("Detune (%)", 25f, 0f, 100f),
                    port("Bigness (%)", 50f, 0f, 100f),
                    port("Output (dB)", 0f, -24f, 6f),
                ),
            ),
            plugin(
                "aw_galactic_vibe", "Airwindows GalacticVibe",
                listOf(
                    port("Drift (%)", 25f, 0f, 100f),
                    port("Output (dB)", 0f, -12f, 6f),
                ),
            ),
            plugin(
                "dsp_chorus", "DaisySP Chorus",
                listOf(
                    port("LFO Rate (Hz)", 0.7f, 0.1f, 10f, log = true),
                    port("LFO Depth (%)", 50f, 0f, 100f),
                    port("Delay (ms)", 10f, 0.5f, 32f),
                    port("Feedback (%)", 21.25f, 0f, 85f),
                    port("Stereo Width (%)", 75f, 0f, 100f),
                    port("Output (dB)", 0f, -12f, 6f),
                ),
            ),
            plugin(
                "dsp_decimator", "DaisySP Decimator",
                listOf(
                    port("Downsample (%)", 25f, 0f, 100f),
                    port("Bitcrush (%)", 23.75f, 0f, 95f),
                    port("Smooth", 0f, 0f, 1f, int = true),
                    port("Output (dB)", 0f, -24f, 6f),
                ),
            ),
            plugin(
                "nos_ess", "De-esser",
                listOf(
                    port("Frequency (Hz)", 7000f, 2500f, 11500f),
                    port("Threshold (dB)", -30f, -54f, -6f),
                    port("Range (dB)", 9f, 0f, 18f),
                    port("Bandwidth (Q)", 2.05f, 0.7f, 6.0f, log = true),
                    port("Attack (ms)", 1.73f, 0.2f, 15.0f, log = true),
                    port("Release (ms)", 50.0f, 10.0f, 250.0f, log = true),
                    port("Listen", 0f, 0f, 1f, toggle = true),
                ),
            ),
            plugin(
                "nos_sat", "Saturation",
                listOf(
                    port("Drive (dB)", 6f, 0f, 24f),
                    port("Output (dB)", -6f, -24f, 0f),
                ),
            ),
            plugin(
                "nos_dyneq", "Dynamic EQ",
                listOf(
                    port("Frequency (Hz)", 3556.56f, 20f, 20000f, log = true),
                    port("Q", 2.19f, 0.4f, 12f, log = true),
                    port("Max Gain (dB)", 0f, -18f, 12f),
                    port("Threshold (dB)", -30f, -60f, 0f),
                    port("Attack (ms)", 7.07f, 0.5f, 100f, log = true),
                    port("Release (ms)", 70.71f, 10f, 500f, log = true),
                    port("Response (%)", 50f, 0f, 100f),
                    port("Output (dB)", 0f, -12f, 12f),
                ),
            ),
            plugin(
                "nos_formant", "Formant Shifter",
                listOf(
                    port("Formant Shift (st)", 0f, -6f, 6f),
                    port("Character (%)", 50f, 0f, 100f),
                    port("Warmth (dB)", 0f, -6f, 6f),
                    port("Output (dB)", 0f, -12f, 12f),
                ),
            ),
            plugin(
                "nos_mbcomp", "Multiband Dynamics",
                listOf(
                    port("Low Xover (Hz)", 219.09f, 80f, 600f, log = true),
                    port("High Xover (Hz)", 3098.39f, 1200f, 8000f, log = true),
                    port("Low Thresh (dB)", -12f, -48f, 0f),
                    port("Low Ratio (:1)", 1.78f, 1f, 10f, log = true),
                    port("Low Gain (dB)", 0f, -12f, 12f),
                    port("Mid Thresh (dB)", -12f, -48f, 0f),
                    port("Mid Ratio (:1)", 1.78f, 1f, 10f, log = true),
                    port("Mid Gain (dB)", 0f, -12f, 12f),
                    port("High Thresh (dB)", -12f, -48f, 0f),
                    port("High Ratio (:1)", 1.78f, 1f, 10f, log = true),
                    port("High Gain (dB)", 0f, -12f, 12f),
                    port("Output (dB)", 0f, -12f, 12f),
                ),
            ),
            plugin(
                "nos_color", "Vocal Color",
                listOf(
                    port("Mode", 0f, 0f, 4f, int = true),
                    port("Drive (%)", 25f, 0f, 100f),
                    port("Tone (%)", 0f, -100f, 100f),
                    port("Low Cut (Hz)", 141.4f, 20f, 1000f, log = true),
                    port("High Cut (Hz)", 9700f, 1500f, 18000f, log = true),
                    port("Mix (%)", 50f, 0f, 100f),
                    port("Output (dB)", 0f, -18f, 12f),
                    port("Auto Level", 1f, 0f, 1f, toggle = true),
                    port("Band Split", 1f, 0f, 1f, toggle = true),
                ),
            ),
            plugin(
                "nos_doubler", "Vocal Doubler",
                listOf(
                    port("Delay (ms)", 20f, 5f, 35f),
                    port("Detune (ct)", 6f, 0f, 24f),
                    port("Modulation (%)", 25f, 0f, 100f),
                    port("Width (%)", 75f, 0f, 100f),
                    port("Tone (Hz)", 5656f, 2000f, 16000f, log = true),
                    port("Double Level (%)", 25f, 0f, 100f),
                ),
            ),
        ),
    ).toString()
}
