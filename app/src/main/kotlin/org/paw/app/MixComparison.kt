package org.paw.app

import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.*
import org.json.JSONObject
import org.paw.app.model.*
import kotlin.math.pow

internal enum class CompareScope { Mix, Master, Track, Chain, Plugin }
internal data class CompareTarget(val kind: CompareScope = CompareScope.Mix,
    val track: Int = MASTER_TRACK_ID, val slot: Int = 0)
internal data class Print(val name: String, val song: Song, val sources: String)
internal data class SnapshotEntry(val id: String, val name: String)

// Bind a version to the actual bytes in its project, even if an external edit
// preserved the file name, size and timestamps. No recordings are copied.
internal suspend fun sourceDigest(project: File, song: Song): String {
    val hash = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(65536)
    val root = project.canonicalPath + File.separator
    val paths = song.tracks.flatMap { t ->
        t.clips.filterNot { it.isPattern }.map { it.take } + t.samples.map { it.take }
    }.distinct().sorted()
    for (path in paths) {
        val file = File(project,path).canonicalFile
        require(file.path.startsWith(root) && file.isFile) { "Missing or invalid source. Check the recordings." }
        hash.update((path.length.toString()+"|"+path+"|"+file.length()+"|").toByteArray())
        file.inputStream().use { stream ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = stream.read(buffer)
                if (n < 0) break
                hash.update(buffer,0,n)
            }
        }
    }
    return hash.digest().joinToString("") { "%02x".format(it) }
}

internal class SnapshotShelf(project: File) {
    private val dir = File(project,"mix-versions")
    private fun file(id: String) = File(dir,UUID.fromString(id).toString()+".json")
    fun save(version: Print): SnapshotEntry {
        check(dir.isDirectory || dir.mkdirs()) { "Cannot open snapshot folder." }
        val entry = SnapshotEntry(UUID.randomUUID().toString(),version.name.trim().take(80))
        require(entry.name.isNotEmpty()) { "Enter a snapshot name." }
        val temp = File.createTempFile(".snapshot", ".tmp",dir)
        try {
            temp.writeText(JSONObject().put("name",entry.name).put("sources",version.sources)
                .put("mix",version.song.toJson()).toString())
            check(temp.renameTo(file(entry.id))) { "Could not save snapshot." }
            return entry
        } finally { temp.delete() }
    }
    fun entries() = dir.listFiles().orEmpty().filter { it.extension == "json" }.sortedByDescending { it.lastModified() }
        .map { SnapshotEntry(it.nameWithoutExtension,runCatching { JSONObject(it.readText()).getString("name") }
            .getOrDefault("Unreadable snapshot")) }
    fun read(entry: SnapshotEntry): Print {
        val json = JSONObject(file(entry.id).readText())
        return Print(json.getString("name"),songFromJson(json.getJSONObject("mix")),json.getString("sources"))
    }
    fun delete(entry: SnapshotEntry) { check(file(entry.id).delete()) { "Could not delete this snapshot." } }
}

private fun Clip.layout() = copy(gainDb = 0f, gainRanges = emptyList())
internal fun compareMix(current: Song, version: Print, digest: String, target: CompareTarget, catalog: List<PluginInfo>): Song {
    val old = version.song
    require(digest == version.sources) { "Source audio changed. Capture a new version. Nothing was replaced." }
    require(old.sampleRate == current.sampleRate && old.tempoBpm == current.tempoBpm &&
        old.beatUnit == current.beatUnit && old.beatsPerBar == current.beatsPerBar && old.patterns == current.patterns &&
        old.tracks.map { it.id } == current.tracks.map { it.id } && current.tracks.zip(old.tracks).all { (a,b) ->
            a.kind == b.kind && a.samples == b.samples && a.clips.map(Clip::layout) == b.clips.map(Clip::layout)
        }) { "Arrangement or timing changed. Capture a new version. Nothing was replaced." }
    val which = target.kind
    val ids = when (which) {
        CompareScope.Mix -> (current.tracks + current.master).map { it.id }
        CompareScope.Master -> listOf(MASTER_TRACK_ID)
        else -> listOf(target.track)
    }
    var result = current
    for (id in ids) {
        val t = requireNotNull(current.track(id))
        val s = requireNotNull(old.track(id))
        val next = when (which) {
            CompareScope.Plugin -> {
                val slot = target.slot
                val fx = t.effects.getOrNull(slot)
                require(fx != null && s.effects.getOrNull(slot)?.pluginId == fx.pluginId) {
                    "This slot changed. Compare the entire chain instead."
                }
                t.copy(effects = t.effects.toMutableList().apply { set(slot,s.effects[slot]) },
                    automation = t.automation.filterNot { it.slot == slot } + s.automation.filter { it.slot == slot },
                    pitchRegions = if (fx.pluginId == TUNE) s.pitchRegions else t.pitchRegions,
                    followKey = if (fx.pluginId == TUNE) s.followKey else t.followKey)
            }
            CompareScope.Chain -> t.copy(effects = s.effects,
                automation = t.automation.filter { it.slot < 0 } + s.automation.filter { it.slot >= 0 },
                pitchRegions = if ((s.effects+t.effects).any { it.pluginId == TUNE }) s.pitchRegions else t.pitchRegions,
                followKey = s.followKey)
            else -> t.copy(gain=s.gain, pan=s.pan, mute=s.mute, solo=s.solo, effects=s.effects,
                automation=s.automation, clips=s.clips, pitchRegions=s.pitchRegions, followKey=s.followKey)
        }
        require(next.gain in 0f..4f && next.pan in -1f..1f &&
            (next.effects.isEmpty() || compatibleChain(next.effects,catalog))) { "Incompatible mixer settings or plug-ins." }
        result = result.withTrack(next)
    }
    return if (which == CompareScope.Mix) result.copy(projectKey=old.projectKey,projectScale=old.projectScale) else result
}

internal data class ListenGains(val a: Float, val b: Float, val matched: Boolean, val overload: Boolean = false)
internal fun matchPrints(a: Double, b: Double, enabled: Boolean): ListenGains {
    if (!enabled || !a.isFinite() || !b.isFinite() || minOf(a,b) <= -70) return ListenGains(1f,1f,false)
    fun gain(lufs: Double) = 10.0.pow((minOf(a,b)-lufs)/20).toFloat()
    return ListenGains(gain(a),gain(b),true)
}

internal suspend fun SongController.retain(version: Print, target: CompareTarget) {
    val plugins = catalog
    val (before,after) = offline { current, local ->
        current to compareMix(current,version,sourceDigest(local.project,current),target,plugins)
    }
    if (before != after) approve(before,after)
}

internal suspend fun SongController.listen(a: Print, b: Print, target: CompareTarget, range: Span,
                                          match: Boolean, first: Int): ListenGains {
    require(range.size >= 480) { "Use a loop of at least 10 ms." }
    val plugins = catalog
    val start = if (playheadFrame in range.from until range.until) playheadFrame-range.from else 0L
    try {
        return offline { current, local ->
            val digest = sourceDigest(local.project,current)
            val left = compareMix(current,a,digest,target,plugins)
            val right = compareMix(current,b,digest,target,plugins)
            val files = mutableListOf<File>()
            try {
                fun temp() = File.createTempFile("comparison-", ".wav", local.cache).also { files.add(it) }
                val x = temp()
                val y = temp()
                val statsA = local.render(left,x,range,false)
                val statsB = local.render(right,y,range,false)
                val gains = if (match && range.size >= RATE*4/10) matchPrints(measure(x).lufs,measure(y).lufs,true)
                    else ListenGains(1f,1f,false)
                currentCoroutineContext().ensureActive()
                check(openPair(x,y,gains,first,start)) { "Check the audio output and stop playback before comparing." }
                gains.copy(overload = statsA.overFrames>0 || statsB.overFrames>0)
            } finally {
                // Android keeps both already-open native descriptors alive until
                // the deferred callback retirement, even after unlinking.
                files.forEach { it.delete() }
            }
        }
    } catch (error: Throwable) {
        pairCommand(-2)
        throw error
    }
}
