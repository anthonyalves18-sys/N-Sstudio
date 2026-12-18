package org.paw.app

import android.content.ContentResolver
import android.content.ContentValues
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal fun exportName(input: String): String? {
    val clean = input.trim()
    val base = (if (clean.endsWith(".wav", true)) clean.dropLast(4) else clean).trim()
    if (base.isEmpty() || base.startsWith('.') || base.endsWith('.') ||
        base.toByteArray().size > 200 || base.any { it.isISOControl() || it in "\\/:*?\"<>|" }) return null
    return "$base.wav"
}

internal fun suggestedName(song: String): String {
    val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
    return exportName("$song-$stamp") ?: "Mix-$stamp.wav"
}

internal fun wavMetadata(name: String) = ContentValues().apply {
    put(MediaStore.Audio.Media.DISPLAY_NAME, name)
    put(MediaStore.Audio.Media.MIME_TYPE, "audio/wav")
    put(MediaStore.Audio.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MUSIC}/NôS Studio/")
    put(MediaStore.Audio.Media.IS_MUSIC, 1)
    put(MediaStore.Audio.Media.IS_PENDING, 1)
}

// Insert a fresh row even on name collisions. Never open a previous song for writing.
internal suspend fun publishWav(resolver: ContentResolver, source: File, name: String): Uri {
    val context = currentCoroutineContext()
    context.ensureActive()
    val uri = resolver.insert(MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
        wavMetadata(name)) ?: throw IOException("Cannot create song")
    var published = false
    try {
        val output = resolver.openOutputStream(uri) ?: throw IOException("Cannot open song")
        output.use { sink ->
            source.inputStream().use { input ->
                val buffer = ByteArray(128 * 1024)
                while (true) {
                    context.ensureActive()
                    val n = input.read(buffer)
                    if (n < 0) break
                    sink.write(buffer, 0, n)
                }
            }
        }
        context.ensureActive()
        val ready = ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }
        if (resolver.update(uri, ready, null, null) != 1) throw IOException("Cannot publish song")
        published = true
        return uri
    } finally {
        if (!published) runCatching { resolver.delete(uri, null, null) }
    }
}

internal data class BounceStats(val overFrames: Long, val firstOver: Long, val limitReached: Boolean)
internal data class ExportSummary(val name: String, val bytes: Long, val rate: Int, val reading: Reading,
                                  val stats: BounceStats, val uri: Uri? = null)
