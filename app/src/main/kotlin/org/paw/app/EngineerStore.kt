package org.paw.app

import android.content.Context
import java.io.File
import java.security.MessageDigest
import org.json.*
import org.paw.app.model.*

internal data class CachedDryStem(
    val file:File,
    val reading:Reading,
    val sourceClip:SourceClipAnalysis?,
)

/**
 * Reuses dry track bounces and full 48 kHz DSP + pitch/clipping analyses across turns
 * and repeated AI Producer sessions whenever the underlying clip geometry and take files
 * have not changed.
 */
internal class DryStemCache(
    private val dir:File,
    private val maxEntries:Int=24,
    private val maxBytes:Long=150L*1024*1024,
    private val ttlMs:Long=24L*3600_000L,
    private val clock:()->Long={ System.currentTimeMillis() },
) {
    fun keyFor(
        song:Song,
        track:Track,
        range:Span,
        voice:Boolean,
        sourceResolver:((String)->File?)?,
    ):String {
        val sb=StringBuilder()
        sb.append("v1|sr=").append(song.sampleRate)
            .append("|end=").append(song.endFrame)
            .append("|key=").append(song.projectKey)
            .append("|scale=").append(song.projectScale)
            .append("|range=").append(range.from).append(':').append(range.until)
            .append("|voice=").append(voice)
        for(c in track.clips.filterNot { it.isPattern }.sortedBy { it.start }) {
            val f=sourceResolver?.invoke(c.take)
            val len=if(f!=null && f.isFile) f.length() else -1L
            val mtime=if(f!=null && f.isFile) f.lastModified() else -1L
            sb.append("|c=").append(c.id).append(',').append(c.take)
                .append(',').append(c.start).append(',').append(c.length)
                .append(',').append(c.srcStart).append(',').append(c.fadeIn).append(',').append(c.fadeOut)
                .append(',').append(len).append(',').append(mtime)
        }
        return sha256Hex(sb.toString()).take(32)
    }

    @Synchronized fun get(key:String):CachedDryStem? {
        val meta=File(dir,"$key.json")
        val wav=File(dir,"$key.wav")
        if(!meta.isFile || !wav.isFile || wav.length()<=44L) return null
        val now=clock()
        return runCatching {
            val o=JSONObject(meta.readText())
            val savedAt=o.optLong("savedAtMs",0L)
            if(now-savedAt>ttlMs) {
                meta.delete(); wav.delete()
                return null
            }
            meta.setLastModified(now)
            val reading=Reading(
                lufs=o.getDouble("lufs"),
                peak=o.getDouble("peak"),
                clipped=o.getLong("clipped"),
                metrics=o.getString("metrics"),
            )
            val clipJson=o.optJSONObject("sourceClip")
            val clip=clipJson?.let { sourceClipFromJson(it) }
            CachedDryStem(wav,reading,clip)
        }.getOrNull()
    }

    @Synchronized fun put(key:String,sourceWav:File,reading:Reading,sourceClip:SourceClipAnalysis?):File? {
        if(!sourceWav.isFile || sourceWav.length()<=44L) return null
        return runCatching {
            dir.mkdirs()
            val wav=File(dir,"$key.wav")
            val tmpWav=File(dir,"$key.wav.tmp")
            sourceWav.copyTo(tmpWav,overwrite=true)
            if(!tmpWav.renameTo(wav)) {
                sourceWav.copyTo(wav,overwrite=true)
                tmpWav.delete()
            }
            val metaObj=obj(
                "savedAtMs" to clock(),
                "lufs" to reading.lufs,
                "peak" to reading.peak,
                "clipped" to reading.clipped,
                "metrics" to reading.metrics,
            ).apply {
                if(sourceClip!=null) put("sourceClip",sourceClip.toJson())
            }
            val meta=File(dir,"$key.json")
            val tmpMeta=File(dir,"$key.json.tmp")
            tmpMeta.writeText(metaObj.toString())
            if(!tmpMeta.renameTo(meta)) {
                meta.writeText(metaObj.toString())
                tmpMeta.delete()
            }
            pruneLocked()
            wav
        }.getOrNull()
    }

    private fun pruneLocked() {
        val metas=dir.listFiles { f -> f.extension=="json" }?.sortedByDescending { it.lastModified() } ?: return
        var totalBytes=0L
        metas.forEachIndexed { idx, meta ->
            val wav=File(dir,meta.nameWithoutExtension+".wav")
            val sz=(if(wav.isFile) wav.length() else 0L)+meta.length()
            if(idx>=maxEntries || totalBytes+sz>maxBytes) {
                meta.delete()
                wav.delete()
            } else {
                totalBytes+=sz
            }
        }
    }

    private fun sourceClipFromJson(o:JSONObject):SourceClipAnalysis {
        val code=o.optString("classification","clean")
        val cls=SourceClipClassification.entries.find { it.code==code } ?: SourceClipClassification.Clean
        return SourceClipAnalysis(
            sourceOrigin=o.optString("sourceOrigin","dry_unity_bounce"),
            format=o.optString("format","pcm16"),
            framesAnalyzed=o.optLong("framesAnalyzed",0L),
            samplePeakLinear=o.optDouble("samplePeakLinear",0.0),
            samplePeakDBFS=o.optDouble("samplePeakDBFS",-120.0),
            estimated4xPeakDBTP=o.optDouble("estimated4xPeakDBTP",-120.0),
            intersampleOverFrames=o.optLong("intersampleOverFrames",0L),
            nearRailFrames=o.optLong("nearRailFrames",0L),
            floatOverFrames=o.optLong("floatOverFrames",0L),
            confirmedClipRuns=o.optInt("confirmedClipRuns",0),
            confirmedClippedFrames=o.optLong("confirmedClippedFrames",0L),
            maxConsecutiveRailSamples=o.optInt("maxConsecutiveRailSamples",0),
            classification=cls,
            reversibleByGain=o.optBoolean("reversibleByGain",true),
        )
    }
}

internal class EngineerStore(private val context:Context,project:File) {
    private val id=MessageDigest.getInstance("SHA-256").digest(project.absolutePath.toByteArray())
        .joinToString("") {"%02x".format(it)}
    private val root=File(context.noBackupFilesDir,"engineer/"+id)
    private val cache=File(context.cacheDir,"engineer/"+id)
    private val shared=File(cache,"shared")
    private val globalShared=File(context.cacheDir,"engineer/shared")

    fun work():File=File(cache,java.util.UUID.randomUUID().toString()).apply { check(mkdirs()) }
    fun uploadCache():AudioUploadCache=AudioUploadCache(File(globalShared,"gemini-uploads.json"))
    fun dryStemCache():DryStemCache=DryStemCache(File(shared,"dry-stems"))
    fun clearUploadCache() { uploadCache().clear() }
    fun sessions():List<File> = root.listFiles()?.filter {it.extension=="json"}?.sortedByDescending {it.name} ?: emptyList()

    private fun versionToJson(v:Version):JSONObject = obj("name" to v.name,"file" to v.file.name,"song" to v.song.toJson(),
        "metrics" to v.reading.metrics,"lufs" to v.reading.lufs,"peak" to v.reading.peak,"clipped" to v.reading.clipped)

    private fun versionFromJson(it:JSONObject,dir:File):Version = Version(
        it.getString("name"),
        songFromJson(it.getJSONObject("song")),
        File(dir,it.getString("file")),
        Reading(it.getDouble("lufs"),it.getDouble("peak"),it.getLong("clipped"),it.getString("metrics")),
    )

    fun save(session:Session,dir:File) {
        val data=obj("folder" to dir.name,"notes" to JSONArray(session.notes),"changes" to JSONArray(session.changes),
            "versions" to JSONArray(session.versions.map { versionToJson(it) }),
            "candidates" to JSONArray(session.candidates.map { versionToJson(it) }),
            "execution" to session.execution.toJson(),
            "apiLogs" to JSONArray(session.apiLogs.map { it.toJson() }),
            "regions" to JSONArray(session.regions.map {r->obj("track" to r.track,"clip" to r.clip,
                "from" to r.span.from,"until" to r.span.until,"topic" to r.topic,"action" to r.action,"amount" to r.amount,
                "slot" to r.slot,"port" to r.port,"priority" to r.priority,"text" to r.text)}),
            "vocalEdits" to JSONArray(session.vocalEdits.map { it.toJson() }))
        root.mkdirs()
        val tmp=File(root,dir.name+".tmp")
        tmp.writeText(data.toString())
        check(tmp.renameTo(File(root,System.currentTimeMillis().toString()+".json")))
        sessions().drop(10).forEach {it.delete()}
        // Only retain the latest set of listening prints + shared dry-stem cache. Mix settings survive cache eviction.
        cache.listFiles()?.filter { it!=dir && it.name!="shared" }?.forEach { it.deleteRecursively() }
    }

    fun read(file:File):Session {
        val data=JSONObject(file.readText())
        val dir=File(cache,data.getString("folder"))
        fun strings(key:String)=data.getJSONArray(key).let {a->List(a.length()) {a.getString(it)}}
        return Session(
            versions=data.getJSONArray("versions").rows().map { versionFromJson(it,dir) },
            notes=strings("notes"),
            changes=strings("changes"),
            regions=data.getJSONArray("regions").rows().map {
                Advice(it.int("track"),it.int("clip"),Span(it.getLong("from"),it.getLong("until")),it.int("priority"),it.getString("text"),
                    it.optString("topic","Review"),it.optString("action","manual"),it.optDouble("amount",0.0),it.optInt("slot"),it.optInt("port"))
            },
            vocalEdits=data.optJSONArray("vocalEdits")?.rows()?.map { vocalEditRecordFromJson(it) }.orEmpty(),
            candidates=data.optJSONArray("candidates")?.rows()?.map { versionFromJson(it,dir) }.orEmpty(),
            execution=executionReportFromJson(data.optJSONObject("execution")),
            apiLogs=data.optJSONArray("apiLogs")?.rows()?.map { apiAttemptLogFromJson(it) }.orEmpty(),
        )
    }
}
