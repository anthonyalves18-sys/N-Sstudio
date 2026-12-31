package org.paw.app

import androidx.compose.runtime.mutableStateMapOf
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.paw.app.model.*

internal const val TUNE = "builtin:nos_tune"
/** Incremented whenever Vocal Tune DSP note selection / synthesis changes to invalidate stale renders. */
internal const val TUNE_ALGO_VERSION = 3

internal data class TunePreset(
    val name: String,
    val strength: Float,
    val retuneMs: Float,
    val humanize: Float,
    val toleranceCt: Float,
)

internal val TUNE_PRESETS = listOf(
    TunePreset("Natural", strength = 62f, retuneMs = 110f, humanize = 78f, toleranceCt = 16f),
    TunePreset("Balanced", strength = 85f, retuneMs = 45f, humanize = 45f, toleranceCt = 8f),
    TunePreset("Tight", strength = 98f, retuneMs = 16f, humanize = 22f, toleranceCt = 3f),
    TunePreset("Hard Tune", strength = 100f, retuneMs = 0f, humanize = 0f, toleranceCt = 0f),
)

internal val notes = listOf("C","C♯/D♭","D","D♯/E♭","E","F","F♯/G♭","G","G♯/A♭","A","A♯/B♭","B")
internal val scales = listOf("Chromatic","Major","Natural minor")
internal val tuneEngines = listOf("Legacy", "Studio PSOLA", "Studio Stretch")
private fun option(name: String, def: Int, max: Int, discrete: Boolean = false) =
    PluginPort(name, def.toFloat(), 0f, max.toFloat(), false, discrete, false)

internal val tuningPlugin = PluginInfo(TUNE, "Vocal Tune · experimental", true, listOf(
    option("Key", 0, 11, true), option("Scale", 0, 2, true), option("Strength (%)", 85, 100),
    option("Retune (ms)", 45, 400), option("Humanize (%)", 45, 100),
    option("Tolerance (ct)", 8, 50), option("Formants", 1, 1, true),
    PluginPort("Formant Shift (st)", 0f, -6f, 6f, false, false, false),
    option("Engine", 1, 2, true),
))

internal data class TakeTuneKey(
    val take: String,
    val fx: Effect,
    val regions: List<PitchRegion>,
    val algoVersion: Int = TUNE_ALGO_VERSION,
)

private data class Request(
    val takes: Set<String>,
    val keysByTake: Map<String, TakeTuneKey>,
    val fx: Effect,
)

private data class Result(val key: TakeTuneKey, val file: File, val readings: FloatArray)

private fun Track.request(): Request? {
    val fx = effects.firstOrNull()?.takeIf {
        it.pluginId == TUNE && !it.bypass && it.mix > 0 &&
            (it.values.getOrNull(2) != 0f || kotlin.math.abs(it.values.getOrElse(7) { 0f }) > 0.01f || pitchRegions.isNotEmpty())
    } ?: return null
    val takes = clips.asSequence().filterNot { it.isPattern }.map { it.take }.toSet()
    val keysByTake = buildMap(takes.size) {
        for (take in takes) {
            val regionsForTake = pitchRegions.filter { it.take == take }.sortedBy { it.start }
            put(take, TakeTuneKey(take, fx, regionsForTake, TUNE_ALGO_VERSION))
        }
    }
    return Request(takes, keysByTake, fx)
}

internal typealias TuneTakeRenderer = (
    srcPath: String,
    dstPath: String,
    params: FloatArray,
    mix: Float,
    cancelled: () -> Boolean,
) -> FloatArray?

// Per-take session cache. Files are immutable and never referenced in project.json.
// Unchanged takes are reused across track edits and repeated punch-ins instead of
// dropping and re-rendering the entire track.
internal class Tuning(
    private val dir: File,
    private val project: File,
    private val debounceMs: Long = 180L,
    private val renderFn: TuneTakeRenderer = { src, dst, params, mix, cancelled ->
        Engine.tuneTake(src, dst, params, mix, cancelled)
    },
) {
    private val requests = mutableMapOf<Int, Request>()
    private val rendered = mutableStateMapOf<Int, Map<String, Result>>()
    private val jobs = mutableMapOf<Int, Job>()
    private val revisions = mutableMapOf<Int, Long>()
    private val revGen = AtomicLong(0L)
    private val failed = mutableStateMapOf<Int, Boolean>()
    private val worker = Mutex()

    /** Total per-take native tune renders executed by this cache instance (diagnostics & tests). */
    val renderCount = AtomicInteger(0)

    private var frozen = false
    private val retired = mutableListOf<File>()
    private fun retire(file: File) {
        if (frozen) retired.add(file) else file.delete()
    }

    fun freeze(): Map<Pair<Int, String>, String> {
        frozen = true
        return buildMap {
            for ((id, map) in rendered) {
                val req = requests[id] ?: continue
                for ((take, result) in map) {
                    if (req.keysByTake[take] == result.key && result.file.exists()) {
                        put(id to take, result.file.absolutePath)
                    }
                }
            }
        }
    }

    fun unfreeze() {
        frozen = false
        retired.forEach { it.delete() }
        retired.clear()
    }

    fun isReferenced(takeRel: String): Boolean {
        if (requests.values.any { takeRel in it.takes }) return true
        if (rendered.values.any { takeRel in it }) return true
        return false
    }

    fun changed(track: Track): Boolean = requests[track.id] != track.request()

    fun forget(id: Int) {
        jobs.remove(id)?.cancel()
        revisions[id] = revGen.incrementAndGet()
        requests.remove(id)
        rendered.remove(id)?.values?.forEach { retire(it.file) }
        failed.remove(id)
    }

    fun update(track: Track, scope: CoroutineScope?, refresh: () -> Unit) {
        if (scope == null) return
        val id = track.id
        val request = track.request()
        if (requests[id] == request && (request == null || ready(track))) return
        if (request == null) {
            forget(id)
            return
        }

        // Reuse valid cached renders for every take whose (take, fx, regions, algoVersion)
        // key is unchanged; immediately retire any unreferenced or invalidated take renders.
        val existing = rendered[id].orEmpty()
        val kept = mutableMapOf<String, Result>()
        val obsolete = mutableListOf<File>()
        for ((take, res) in existing) {
            val wantedKey = request.keysByTake[take]
            if (wantedKey != null && res.key == wantedKey && res.file.exists()) {
                kept[take] = res
            } else {
                obsolete.add(res.file)
            }
        }
        obsolete.forEach(::retire)

        val missing = request.takes.filter { it !in kept }
        jobs.remove(id)?.cancel()
        val rev = revGen.incrementAndGet()
        revisions[id] = rev
        requests[id] = request
        failed.remove(id)
        rendered[id] = kept.toMap()

        if (missing.isEmpty()) {
            // Every take on the track is already validly cached (e.g., trim/split/move or deleted take).
            return
        }

        jobs[id] = scope.launch {
            if (debounceMs > 0L) delay(debounceMs)
            val newlyRendered = mutableMapOf<String, Result>()
            var committed = false
            try {
                withContext(Dispatchers.IO) {
                    worker.withLock {
                        require(compatibleChain(listOf(request.fx), listOf(tuningPlugin)))
                        for (take in missing) {
                            ensureActive()
                            val key = request.keysByTake.getValue(take)
                            val file = File.createTempFile("tune-", ".wav", dir)
                            try {
                                val params = tuneSettings(request.fx, key.regions, take)
                                renderCount.incrementAndGet()
                                val readings = renderFn(
                                    File(project, take).absolutePath,
                                    file.absolutePath,
                                    params,
                                    request.fx.mix,
                                ) { !isActive || revisions[id] != rev }
                                    ?: run { ensureActive(); error("Render failed") }
                                newlyRendered[take] = Result(key, file, readings)
                            } finally {
                                if (take !in newlyRendered) file.delete()
                            }
                        }
                    }
                }
                // Reject stale late completions: only commit if revision and request still match.
                if (revisions[id] == rev && requests[id] == request) {
                    val current = rendered[id].orEmpty().toMutableMap()
                    for ((take, res) in newlyRendered) {
                        if (request.keysByTake[take] == res.key) {
                            current.put(take, res)?.let { old ->
                                if (old.file != res.file) retire(old.file)
                            }
                        } else {
                            retire(res.file)
                        }
                    }
                    // Prune anything no longer in request
                    val valid = current.filter { (t, r) -> request.keysByTake[t] == r.key && r.file.exists() }
                    rendered[id] = valid
                    committed = true
                    refresh()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (revisions[id] == rev && requests[id] == request) {
                    failed[id] = true
                }
            } finally {
                if (!committed) newlyRendered.values.forEach { retire(it.file) }
            }
        }
    }

    fun clear() {
        jobs.values.forEach { it.cancel() }
        jobs.clear()
        revisions.clear()
        requests.clear()
        rendered.values.forEach { map -> map.values.forEach { retire(it.file) } }
        rendered.clear()
        failed.clear()
    }

    fun readings(id: Int, take: String): FloatArray? = rendered[id]?.get(take)?.readings

    fun path(track: Track, take: String): String? {
        val req = track.request() ?: return null
        val expectedKey = req.keysByTake[take] ?: return null
        val res = rendered[track.id]?.get(take) ?: return null
        if (res.key != expectedKey || !res.file.exists()) return null
        return res.file.absolutePath
    }

    fun ready(track: Track): Boolean {
        val r = track.request() ?: return true
        if (requests[track.id] != r) return false
        val map = rendered[track.id] ?: return false
        return r.keysByTake.all { (take, key) ->
            val res = map[take]
            res != null && res.key == key && res.file.exists()
        }
    }

    fun indicator(track: Track, frame: Long): String {
        val id = track.id
        val engIdx = (track.effects.firstOrNull { it.pluginId == TUNE }?.values?.getOrNull(8) ?: 0f)
            .toInt().coerceIn(0, tuneEngines.lastIndex)
        val eng = tuneEngines[engIdx]
        val req = track.request() ?: return "$eng · Dry"
        if (failed[id] == true) return "$eng · Render failed · bypass or change settings to retry"
        val map = rendered[id]
        val clip = track.clips.lastOrNull { !it.isPattern && frame >= it.start && frame < it.end }
        if (clip != null) {
            val expectedKey = req.keysByTake[clip.take]
            val res = map?.get(clip.take)
            if (res == null || res.key != expectedKey || !res.file.exists()) {
                return "$eng · Rendering · dry playback until ready"
            }
            val data = res.readings
            val i = 1 + 2 * ((frame - clip.start + clip.srcStart) / data[0].toLong()).toInt()
            val hz = if (i < 1 + 2 * ((data.size - 1) / 3)) data[i] else 0f
            if (hz == 0f) return "$eng · Unvoiced · dry"
            val note = data[i + 1].toInt()
            return "$eng · %.1f Hz → %s%d".format(hz, notes[note % 12], note / 12 - 1)
        }
        if (!ready(track)) return "$eng · Rendering · dry playback until ready"
        return "$eng · Ready · move playhead over a vocal"
    }
}

internal fun tuneSettings(fx: Effect, regions: List<PitchRegion>, take: String): FloatArray {
    val edits = regions.filter { it.take == take }.sortedBy { it.start }
    val params = FloatArray(9 + 5 * edits.size)
    for (i in 0 until minOf(9, fx.values.size)) params[i] = fx.values[i]
    if (fx.values.size < 9) params[8] = 0f
    edits.forEachIndexed { i, r ->
        val k = 9 + i * 5
        params[k] = r.start.toFloat()
        params[k + 1] = r.end.toFloat()
        params[k + 2] = r.midi
        params[k + 3] = r.strength.toFloat()
        params[k + 4] = r.smoothMs.toFloat()
    }
    return params
}
