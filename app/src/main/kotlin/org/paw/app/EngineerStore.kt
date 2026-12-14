package org.paw.app

import android.content.Context
import java.io.File
import java.security.MessageDigest
import org.json.*
import org.paw.app.model.*

internal class EngineerStore(private val context:Context,project:File) {
    private val id=MessageDigest.getInstance("SHA-256").digest(project.absolutePath.toByteArray())
        .joinToString("") {"%02x".format(it)}
    private val root=File(context.noBackupFilesDir,"engineer/"+id)
    private val cache=File(context.cacheDir,"engineer/"+id)
    fun work():File=File(cache,java.util.UUID.randomUUID().toString()).apply { check(mkdirs()) }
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
            "regions" to JSONArray(session.regions.map {r->obj("track" to r.track,"clip" to r.clip,
                "from" to r.span.from,"until" to r.span.until,"topic" to r.topic,"action" to r.action,"amount" to r.amount,
                "slot" to r.slot,"port" to r.port,"priority" to r.priority,"text" to r.text)}),
            "vocalEdits" to JSONArray(session.vocalEdits.map { it.toJson() }))
        root.mkdirs()
        val tmp=File(root,dir.name+".tmp")
        tmp.writeText(data.toString())
        check(tmp.renameTo(File(root,System.currentTimeMillis().toString()+".json")))
        sessions().drop(10).forEach {it.delete()}
        // Only retain the latest set of listening prints. Mix settings survive cache eviction.
        cache.listFiles()?.filter {it!=dir}?.forEach {it.deleteRecursively()}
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
        )
    }
}
