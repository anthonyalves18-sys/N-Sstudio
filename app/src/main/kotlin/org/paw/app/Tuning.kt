package org.paw.app

import androidx.compose.runtime.mutableStateMapOf
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.paw.app.model.*

internal const val TUNE = "builtin:nos_tune"
internal val notes = listOf("C","C♯/D♭","D","D♯/E♭","E","F","F♯/G♭","G","G♯/A♭","A","A♯/B♭","B")
internal val scales = listOf("Chromatic","Major","Natural minor")
internal val tuneEngines = listOf("Legacy", "Studio PSOLA", "Studio Stretch")
private fun option(name: String, def: Int, max: Int, discrete: Boolean = false) =
    PluginPort(name, def.toFloat(), 0f, max.toFloat(), false, discrete, false)

internal val tuningPlugin = PluginInfo(TUNE, "Vocal Tune · experimental", true, listOf(
    option("Key", 0, 11, true), option("Scale", 0, 2, true), option("Strength (%)", 85, 100),
    option("Retune (ms)", 45, 400), option("Humanize (%)", 40, 100),
    option("Tolerance (ct)", 8, 50), option("Formants", 1, 1, true),
    PluginPort("Formant Shift (st)", 0f, -6f, 6f, false, false, false),
    option("Engine", 1, 2, true),
))

private data class Request(val takes: Set<String>, val fx: Effect,val regions:List<PitchRegion>)
private data class Result(val file: File, val readings: FloatArray)
private fun Track.request(): Request? {
    val fx = effects.firstOrNull()?.takeIf {
        it.pluginId == TUNE && !it.bypass && it.mix > 0 &&
            (it.values.getOrNull(2) != 0f || kotlin.math.abs(it.values.getOrElse(7) { 0f }) > 0.01f || pitchRegions.isNotEmpty())
    } ?: return null
    return Request(clips.filterNot { it.isPattern }.map { it.take }.toSet(), fx,pitchRegions)
}

// Session cache. Files are immutable and never referenced in project.json.
internal class Tuning(private val dir: File, private val project: File) {
    private val requests = mutableMapOf<Int, Request>()
    private val rendered = mutableStateMapOf<Int, Map<String, Result>>()
    private val jobs = mutableMapOf<Int, Job>()
    private val failed = mutableStateMapOf<Int, Boolean>()
    private val worker = Mutex()

    private var frozen = false
    private val retired = mutableListOf<File>()
    private fun retire(file: File) {
        if (frozen) retired.add(file) else file.delete()
    }
    fun freeze(): Map<Pair<Int,String>,String> {
        frozen = true
        return buildMap {
            for ((id,map) in rendered) for ((take, result) in map) put(id to take, result.file.absolutePath)
        }
    }
    fun unfreeze() {
        frozen = false
        retired.forEach { it.delete() }
        retired.clear()
    }
    fun changed(track: Track) = requests[track.id] != track.request()

    fun forget(id: Int) {
        jobs.remove(id)?.cancel()
        requests.remove(id)
        rendered.remove(id)?.values?.forEach { retire(it.file) }
        failed.remove(id)
    }

    fun update(track: Track, scope: CoroutineScope?, refresh: () -> Unit) {
        if (scope == null) return
        val id = track.id
        val request = track.request()
        if (requests[id] == request) return
        forget(id)
        if (request == null) return
        requests[id] = request
        jobs[id] = scope.launch {
            delay(180)
            val results = mutableMapOf<String, Result>()
            var used = false
            try {
                withContext(Dispatchers.IO) {
                    worker.withLock {
                        require(compatibleChain(listOf(request.fx), listOf(tuningPlugin)))
                        for (take in request.takes) {
                            ensureActive()
                            val file = File.createTempFile("tune-", ".wav", dir)
                            try {
                                val params=tuneSettings(request.fx,request.regions,take)
                                val readings = Engine.tuneTake(File(project, take).absolutePath,
                                    file.absolutePath, params, request.fx.mix) { !isActive }
                                    ?: run { ensureActive(); error("Render failed") }
                                results[take] = Result(file, readings)
                            } finally {
                                if (take !in results) file.delete()
                            }
                        }
                    }
                }
                if (requests[id] === request) {
                    rendered[id] = results.toMap()
                    used = true
                    refresh()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed[id] = true
            } finally {
                if (!used) results.values.forEach { retire(it.file) }
            }
        }
    }

    fun clear() {
        jobs.values.forEach { it.cancel() }
        jobs.clear()
        requests.clear()
        rendered.values.forEach { map -> map.values.forEach { retire(it.file) } }
        rendered.clear()
        failed.clear()
    }

    fun readings(id:Int,take:String)=rendered[id]?.get(take)?.readings

    fun path(track: Track, take: String): String? = rendered[track.id]?.get(take)?.file?.absolutePath

    fun ready(track: Track): Boolean {
        val r = track.request() ?: return true
        return requests[track.id] == r && rendered[track.id]?.values?.all { it.file.exists() } == true
    }

    fun indicator(track: Track, frame: Long): String {
        val id = track.id
        val engIdx = (track.effects.firstOrNull { it.pluginId == TUNE }?.values?.getOrNull(8) ?: 0f)
            .toInt().coerceIn(0, tuneEngines.lastIndex)
        val eng = tuneEngines[engIdx]
        if (id !in requests) return "$eng · Dry"
        if (failed[id] == true) return "$eng · Render failed · bypass or change settings to retry"
        val map = rendered[id] ?: return "$eng · Rendering · dry playback until ready"
        val clip = track.clips.lastOrNull { frame >= it.start && frame < it.end }
        val data = clip?.let { map[it.take]?.readings }
        if (clip == null || data == null) return "$eng · Ready · move playhead over a vocal"
        val i = 1 + 2 * ((frame - clip.start + clip.srcStart) / data[0].toLong()).toInt()
        val hz = if(i<1+2*((data.size-1)/3)) data[i] else 0f
        if (hz == 0f) return "$eng · Unvoiced · dry"
        val note = data[i+1].toInt()
        return "$eng · %.1f Hz → %s%d".format(hz, notes[note % 12], note/12 - 1)
    }
}

internal fun tuneSettings(fx:Effect,regions:List<PitchRegion>,take:String):FloatArray {
    val edits=regions.filter {it.take==take}.sortedBy {it.start}
    val params=FloatArray(9+5*edits.size)
    for(i in 0 until minOf(9,fx.values.size)) params[i]=fx.values[i]
    if (fx.values.size < 9) params[8] = 0f
    edits.forEachIndexed { i,r ->
        val k=9+i*5
        params[k]=r.start.toFloat()
        params[k+1]=r.end.toFloat()
        params[k+2]=r.midi
        params[k+3]=r.strength.toFloat()
        params[k+4]=r.smoothMs.toFloat()
    }
    return params
}
