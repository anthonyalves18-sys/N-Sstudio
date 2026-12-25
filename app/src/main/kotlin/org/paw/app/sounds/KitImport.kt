package org.paw.app.sounds

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import java.io.*
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.*
import me.zhanghai.android.libarchive.Archive
import me.zhanghai.android.libarchive.ArchiveEntry
import org.json.JSONArray
import org.json.JSONObject
import org.paw.app.model.*

internal data class Sound(
    val path: String, val take: String, val kit: String, val category: String,
    val frames: Int, val root: Int?, val confidence: Int, val peaks: List<Int>,
    val bpm: Int? = tempoOf(path.substringAfterLast('/')), val key: String = keyOf(path.substringAfterLast('/'))
) {
    val name get() = path.substringAfterLast('/')
    val folder get() = path.substringBeforeLast('/', "")
    val trigger get() = category !in listOf("Bass","Keys","Guitars") || root == null || confidence < 58 ||
        Regex("chord|strum|riff", RegexOption.IGNORE_CASE).containsMatchIn(name)
    fun bind() = InstrumentSampleBinding(take, length = frames.toLong(), rootNote = root ?: 60,
        gated = !trigger, label = name.substringBeforeLast('.'), chokeGroup = if ("hat" in path.lowercase()) 1 else 0)
}

internal fun suggestedPads(sounds: List<Sound>, locked: Set<Int>): Map<Int, InstrumentSampleBinding> {
    val pool = sounds.filter { it.category == "Drums" && it.frames <= SAMPLE_RATE * 12 }.toMutableList()
    val roles = listOf("kick","snare","hihat|closed|hi.hat","open.?hat","low.?tom|tom","high.?tom|tom","crash","ride","rim","clap","perc","stick","tom","kick","snare","crash")
    val result = mutableMapOf<Int, InstrumentSampleBinding>()
    for ((slot, role) in roles.withIndex()) {
        if (slot in locked) continue
        val hit = pool.firstOrNull { Regex(role).containsMatchIn(it.path.lowercase()) } ?: continue
        result[slot] = hit.bind()
        pool.remove(hit)
    }
    for (slot in 0..15) if (slot !in locked && slot !in result && pool.isNotEmpty())
        result[slot] = pool.removeAt(0).bind()
    return result
}

internal data class KitResult(val count: Int, val skipped: List<String>, val duplicate: Boolean)

internal fun loadSounds(project: File): List<Sound> = File(project,"kits").listFiles().orEmpty().flatMap { kit ->
    runCatching {
        val manifest = File(kit, "index.json")
        require(manifest.length() in 1..16_000_000)
        val json = JSONObject(manifest.readText())
        val entries = json.getJSONArray("entries")
        List(entries.length()) { i ->
            val e = entries.getJSONObject(i)
            val path = safeKitPath(e.getString("path"))
            val take = safeKitPath(e.getString("take"))
            val peaks = e.getJSONArray("peaks")
            Sound(path, "kits/${kit.name}/$take", json.getString("name"), e.getString("category"),
                e.getInt("frames"), e.optInt("root",-1).takeIf { it in 0..127 }, e.optInt("confidence"),
                List(peaks.length()) { peaks.getInt(it) })
        }
    }.getOrDefault(emptyList())
}.sortedBy { it.path.lowercase() }

internal fun unpackKit(archive: File, directory: File, check: (String, Long) -> Unit) {
    val a = Archive.readNew()
    try {
        Archive.readSupportFormatRar5(a)
        Archive.readSupportFormatRar(a)
        Archive.readSupportFormatZip(a)
        Archive.readOpenFileName(a, archive.absolutePath.toByteArray(), 65536L)
        val b = ByteBuffer.allocate(65536)
        var count = 0
        while (true) {
            val e = Archive.readNextHeader(a)
            if (e == 0L) break
            require(++count <= 5000) { "Too many archive entries" }
            require(!ArchiveEntry.isEncrypted(e)) { "Encrypted archive" }
            val path = safeKitPath(ArchiveEntry.pathnameUtf8(e) ?: error("Unreadable entry name"))
            require(ArchiveEntry.hardlink(e) == null && ArchiveEntry.symlink(e) == null) { "Links are unsupported" }
            val type = ArchiveEntry.filetype(e)
            if (type == ArchiveEntry.AE_IFDIR) continue
            require(type == ArchiveEntry.AE_IFREG) { "Only regular files are supported" }
            val size = ArchiveEntry.size(e)
            require(size in 0..268435456L) { "Entry too large" }
            val dest = File(directory, path)
            check(path, 0)
            dest.parentFile!!.mkdirs()
            require(dest.createNewFile()) { "Duplicate path in archive" }
            dest.outputStream().use { output ->
                var written = 0L
                while (true) {
                    b.clear()
                    Archive.readData(a, b)
                    val n = b.position()
                    if (n == 0) break
                    written += n
                    require(written <= size) { "Archive size mismatch" }
                    check(path, n.toLong())
                    output.write(b.array(), 0, n)
                }
                require(written == size) { "Truncated or split archive" }
            }
        }
    } finally { Archive.free(a) }
}

internal suspend fun importKit(context: Context, project: File, uri: Uri, folder: Boolean,
                               progress: (String) -> Unit): KitResult = withContext(Dispatchers.IO) {
    val resolver = context.contentResolver
    val work = File(project, ".import-" + UUID.randomUUID())
    val raw = File(work, "source")
    val output = File(work, "ready")
    val job = currentCoroutineContext()
    var expanded = 0L
    var count = 0
    fun budget(name: String, bytes: Long) {
        job.ensureActive()
        expanded += bytes
        if (bytes == 0L) {
            require(++count <= 5000) { "Over 5000 files" }
            progress("Reading $count · ${name.substringAfterLast('/')}")
        }
        require(expanded <= 1536L * 1024 * 1024) { "Import exceeds 1.5 GB" }
        require(work.usableSpace > 64L * 1024 * 1024) { "Low storage" }
    }
    fun copy(source: Uri, file: File) {
        budget(file.name, 0)
        file.parentFile!!.mkdirs()
        require(file.createNewFile()) { "Duplicate file" }
        val b = ByteArray(65536)
        resolver.openInputStream(source)!!.use { input ->
            file.outputStream().use { out ->
                while (true) {
                    val n = input.read(b)
                    if (n < 0) break
                    budget(file.name, n.toLong())
                    out.write(b, 0, n)
                }
            }
        }
    }
    val visited = mutableSetOf<String>()
    fun visit(id: String, prefix: String) {
        require(visited.size < 5000 && visited.add(id)) { "Cyclic or oversized folder" }
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(uri, id)
        val columns = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, OpenableColumns.DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE)
        resolver.query(children, columns, null, null, null)!!.use { rows ->
            while (rows.moveToNext()) {
                job.ensureActive()
                val child = rows.getString(0)
                val path = safeKitPath(prefix + rows.getString(1))
                if (rows.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) visit(child,"$path/")
                else copy(DocumentsContract.buildDocumentUriUsingTree(uri, child), File(raw,path))
            }
        }
    }

    try {
        check(raw.mkdirs() && output.mkdir())
        val name = if (folder) DocumentsContract.getTreeDocumentId(uri).substringAfterLast('/').substringAfterLast(':')
        else resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "Sound"
        if (folder) visit(DocumentsContract.getTreeDocumentId(uri), "")
        else {
            val src = File(work, "selection")
            copy(uri, src)
            val head = ByteArray(4)
            src.inputStream().use { DataInputStream(it).readFully(head) }
            if (head.take(2) == listOf<Byte>(80,75) || head.decodeToString() == "Rar!") {
                try { unpackKit(src, raw, ::budget) }
                catch (e: me.zhanghai.android.libarchive.ArchiveException) {
                    error("Corrupt, encrypted, split or unsupported archive · ${e.message}")
                }
                src.delete()
            } else check(src.renameTo(File(raw, safeKitPath(name))))
        }
        val entries = JSONArray()
        val skipped = mutableListOf<String>()
        val hash = MessageDigest.getInstance("SHA-256")
        val paths = raw.walkTopDown().filter { it.isFile }.sortedBy { it.path }.toList()
        val sonic = mutableMapOf<String, String>()
        val buffer = ByteArray(65536)
        for ((i, src) in paths.withIndex()) {
            job.ensureActive()
            val path = src.relativeTo(raw).invariantSeparatorsPath
            progress("Organizing ${i+1}/${paths.size} · ${src.name}")
            val digest = MessageDigest.getInstance("SHA-256")
            src.inputStream().use { stream ->
                while (true) {
                    val n = stream.read(buffer)
                    if (n < 0) break
                    job.ensureActive()
                    digest.update(buffer, 0, n)
                }
            }
            val bytes = digest.digest()
            hash.update(path.toByteArray()); hash.update(0.toByte()); hash.update(bytes)
            val id = bytes.joinToString("") { "%02x".format(it) }
            val ext = src.extension.lowercase()
            if (ext !in listOf("wav","wave","mp3","flac","m4a")) {
                val kept = File(output,"files/$path")
                kept.parentFile!!.mkdirs()
                check(src.renameTo(kept))
                if (ext !in listOf("txt","md","pdf","rtf","jpg","png"))
                    skipped.add("$path · " + if (ext in listOf("mid","midi")) "Use MIDI import" else "Stored only ($ext)")
                continue
            }
            try {
                val original = if (ext == "wav" || ext == "wave") KitWave(src) else null
                val wav = File(output, "audio/$id.wav")
                if (id !in sonic) {
                    require(work.usableSpace > 64L * 1024 * 1024 + 10L * src.length()) { "Low storage for decoded audio" }
                    val decoded = src.inputStream().use { importTake(it, id, null, wav.parentFile!!, work) }
                    budget(path, decoded.length())
                    check(decoded.renameTo(wav))
                    sonic[id] = path
                }
                val info = KitWave(wav)
                val cat = categoryOf(path)
                val meta = original?.embeddedRoot ?: namedRoot(src.name)
                val pitch = if (meta != null) SoundPitch(meta,1f)
                    else if (cat !in listOf("Drums","FX","Loops","Stems")) info.pitch() else null
                entries.put(JSONObject().put("path",path).put("take","audio/$id.wav")
                    .put("frames",info.frames).put("category",cat).put("root",pitch?.root ?: -1)
                    .put("confidence",((pitch?.confidence ?: 0f)*100).toInt()).put("peaks",JSONArray(info.peaks())))
            } catch (e: ImportException) {
                skipped.add("$path · ${e.message}")
            } catch (e: IllegalArgumentException) {
                if (e.message?.startsWith("Low storage") == true || expanded > 1536L*1024*1024) throw e
                skipped.add("$path · ${e.message}")
            }
        }
        require(entries.length() > 0) { skipped.firstOrNull() ?: "No supported sounds" }
        File(output,"index.json").writeText(JSONObject().put("name",name).put("entries",entries)
            .put("skipped",JSONArray(skipped)).toString())
        val dest = File(project,"kits/" + hash.digest().joinToString("") { "%02x".format(it) })
        dest.parentFile!!.mkdirs()
        job.ensureActive()
        val duplicate = dest.exists()
        if (!duplicate) check(output.renameTo(dest)) { "Cannot save kit" }
        else for (wav in File(output,"audio").listFiles().orEmpty()) {
            val old = File(dest,"audio/" + wav.name)
            if (!old.exists()) { old.parentFile!!.mkdirs(); check(wav.renameTo(old)) }
        }
        KitResult(entries.length(), skipped, duplicate)
    } finally { work.deleteRecursively() }
}
