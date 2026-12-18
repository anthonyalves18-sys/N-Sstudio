package org.paw.app

import java.io.File
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.paw.app.model.*

internal class LocalRender(val cache: File, val project: File,
    val render: suspend (Song, File, Span, Boolean) -> BounceStats)

internal enum class Tap(val label: String) { Post("Post FX"), Pre("Pre FX"), Both("Pre + post") }

internal data class AnalysisRequest(
    val primary: Int,
    val clipId: Int? = null,
    val overlays: List<Int> = emptyList(),
    val span: Span,
    val tap: Tap = Tap.Post,
    val resolution: Int = 4096,
    val voice: Boolean = false
)

internal data class Trace(
    val id: Int, val title: String, val pre: Boolean, val reading: Reading,
    val spectrum: Spectrum, val stats: BounceStats, val source: SourceClipAnalysis?
)
internal data class Scan(val request: AnalysisRequest, val traces: List<Trace>)

private val neutralMaster = Track(MASTER_TRACK_ID,"Master",inputMode=INPUT_NONE)

// For the master, pre is the sum feeding the master inserts. For a stem
// it is the clip stack (including gain) before tuning, inserts and fader.
// Isolating a track never mutates the session's solo/mute state.
internal fun analysisSong(song: Song, id: Int, clipId: Int?, pre: Boolean): Song {
    if (id == MASTER_TRACK_ID) return if (pre) song.copy(master = neutralMaster) else song
    var track = requireNotNull(song.track(id)).copy(mute = false, solo = false)
    if (clipId != null) track = track.copy(clips = listOf(track.clips.single { it.id == clipId }))
    if (pre) track = track.copy(gain = 1f, pan = 0f, automation = emptyList(), effects = emptyList())
    return song.copy(tracks = listOf(track), master = neutralMaster)
}

private suspend fun sources(project: File, song: Song, span: Span): SourceClipAnalysis? {
    val solo = song.tracks.any { it.solo }
    val parts = mutableListOf<SourceClipAnalysis>()
    for (t in song.tracks) {
        if (t.mute || (solo && !t.solo)) continue
        for (clip in t.clips) {
            val start = maxOf(span.from,clip.start)
            val end = minOf(span.until,clip.end)
            if (start >= end || clip.isPattern) continue
            val file = File(project,clip.take)
            check(file.isFile) { "Missing recording on " + t.name }
            inspectSourceWav(file,clip.srcStart+start-clip.start,end-start)?.let { parts.add(it) }
        }
    }
    return mergeSourceClipAnalyses(parts)
}

internal suspend fun SongController.analyze(request: AnalysisRequest): Scan = offline { song, engine ->
    require(song.sampleRate == RATE && request.span.from >= 0 && request.span.size > 0)
    val traces = mutableListOf<Trace>()
    val targets = (listOf(request.primary)+request.overlays).distinct()
    val passes = when (request.tap) {
        Tap.Post -> listOf(false)
        Tap.Pre -> listOf(true)
        Tap.Both -> listOf(false,true)
    }
    for (id in targets) {
        val clip = if (id == request.primary) request.clipId else null
        val track = requireNotNull(song.track(id))
        val source = sources(engine.project,analysisSong(song,id,clip,false),request.span)
        for (pre in passes) {
            currentCoroutineContext().ensureActive()
            val temp = File.createTempFile("analysis-", ".wav", engine.cache)
            try {
                val isolated = analysisSong(song,id,clip,pre)
                val stats = engine.render(isolated,temp,request.span,pre && id != MASTER_TRACK_ID)
                val reading = profile(temp,request.voice && id == request.primary && id != MASTER_TRACK_ID,measure(temp))
                val title = track.name + (if (clip == null) "" else " · clip " + clip) +
                    if (id == MASTER_TRACK_ID) (if (pre) " / full mix in" else " / output") else (if (pre) " / pre" else " / post")
                traces.add(Trace(id,title,pre,reading,spectrum(temp,request.resolution),stats,source))
            } finally { temp.delete() }
        }
    }
    Scan(request,traces)
}
