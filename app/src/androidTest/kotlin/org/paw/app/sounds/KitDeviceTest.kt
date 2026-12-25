package org.paw.app.sounds

import android.util.Base64
import androidx.core.content.FileProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class KitDeviceTest {
    // RAR5, store method, single four-frame mono PCM impulse. No external assets.
    private val rar = Base64.decode("UmFyIRoHAQDFGjMyAwEAAEgSFxYeAgI0BDSkgwK7DfcdAAEPR3VpdGFyL3Rlc3Qud2F2UklGRiwAAABXQVZFZm10IBAAAAABAAEAgLsAAAB3AQACABAAZGF0YQgAAAAAAAAgAOAAABmyOjUDBQAA",Base64.DEFAULT)
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun importRarAndZipViaContentProvider() = runBlocking {
        val root = File(ctx.getExternalFilesDir(null),"kit-test-" + System.nanoTime()).apply { mkdirs() }
        val project = File(root,"song").apply { mkdirs() }
        fun uri(f: File) = FileProvider.getUriForFile(ctx,ctx.packageName+".fileprovider",f)
        try {
            val source=File(root,"tones.rar").apply { writeBytes(rar) }
            val first=importKit(ctx,project,uri(source),false) {}
            assertEquals(1,first.count)
            assertTrue(importKit(ctx,project,uri(source),false) {}.duplicate)
            assertTrue(source.delete())
            val sound=loadSounds(project).single()
            val wav=KitWave(File(project,sound.take))
            assertEquals(4,wav.frames)
            assertArrayEquals(floatArrayOf(0f,.25f,-.25f,0f),wav.pcm(0,4),.00001f)
            fun zip(name: String) = File(root,"tones.zip").apply {
                ZipOutputStream(outputStream()).use {
                    it.putNextEntry(ZipEntry(name))
                    it.write(wav.file.readBytes())
                    it.closeEntry()
                }
            }
            assertEquals(1,importKit(ctx,project,uri(zip("Drums/Kick.wav")),false) {}.count)
            assertEquals(2,loadSounds(project).size)
            val bad=zip("../escape.wav")
            assertTrue(runCatching { importKit(ctx,project,uri(bad),false) {} }.isFailure)
            source.writeBytes(rar.copyOf(65))
            assertTrue(runCatching { importKit(ctx,project,uri(source),false) {} }.isFailure)
            val cancel=launch { importKit(ctx,project,uri(zip("cancel.wav")),false) { cancel() } }
            cancel.join()
            assertTrue(cancel.isCancelled)
            assertTrue(project.listFiles()!!.none { it.name.startsWith(".import-") })
            assertEquals(2,loadSounds(project).size)
        } finally { root.deleteRecursively() }
        Unit
    }
}
