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
import org.paw.app.SongController
import org.paw.app.Span
import org.paw.app.model.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

class KitDeviceTest {
    // RAR5, store method, single four-frame mono PCM impulse. No external assets.
    private val rar = Base64.decode("UmFyIRoHAQDFGjMyAwEAAEgSFxYeAgI0BDSkgwK7DfcdAAEPR3VpdGFyL3Rlc3Qud2F2UklGRiwAAABXQVZFZm10IBAAAAABAAEAgLsAAAB3AQACABAAZGF0YQgAAAAAAAAgAOAAABmyOjUDBQAA",Base64.DEFAULT)
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun reopenAndRenderSampleChord() = runBlocking {
        val root=File(ctx.getExternalFilesDir(null),"performance-"+System.nanoTime()).apply { mkdirs() }
        val project=File(root,"song").apply { mkdirs() }
        val store=ProjectStore(ctx)
        try {
            val wav=File(root,"Guitar C3.wav")
            val rate=44100
            val buf=ByteBuffer.allocate(44+rate*2).order(ByteOrder.LITTLE_ENDIAN)
            buf.put("RIFF".toByteArray()).putInt(36+rate*2).put("WAVEfmt ".toByteArray()).putInt(16)
                .putShort(1).putShort(1).putInt(rate).putInt(rate*2).putShort(2).putShort(16)
                .put("data".toByteArray()).putInt(rate*2)
            repeat(rate) { buf.putShort((3200*sin(2*PI*130.81278*it/rate)).toInt().toShort()) }
            wav.writeBytes(buf.array())
            val uri=FileProvider.getUriForFile(ctx,ctx.packageName+".fileprovider",wav)
            assertEquals(1,importKit(ctx,project,uri,false) {}.count)
            val sound=loadSounds(project).single()
            assertEquals(48,sound.root)
            assertTrue(wav.delete())
            val cfg=InstrumentConfig().withPatch(PATCH_VOCAL_HAZE)
                .withParam(INST_SAMPLE_ROOT,48f).withParam(INST_SAMPLE_LOOP,0f)
                .withParam(INST_ATTACK_MS,3f).withParam(INST_WASH_BLEND,0f)
                .copy(chromaticSample=sound.bind(),recordQEnabled=true)
            val clip=MidiClip(1,notes=listOf(48,52,55,59).mapIndexed { i,key ->
                MidiNote(1+i,key,40L+i*8,800,timing=cfg.recordQ,pass=1)
            })
            val original=Song(name="Reopen",nextTrackId=2,nextClipId=2,tracks=listOf(
                Track(id=1,name="Strings",kind=TRACK_INSTRUMENT,instrument=cfg,midiClips=listOf(clip))))
            store.audioDir(project)
            store.save(project,original)
            val restored=store.load(project)!!
            val c=SongController(ctx,store,project,restored)
            val midi=SmfCodec.importSmf(c.exportSmf()).tracks.first().clip
            assertEquals(listOf(10L,18L,26L,34L),midi.notes.sortedBy { it.pitch }.map { it.startTick })
            val out=File(project,"reference.wav")
            c.offline { song,engine -> engine.render(song,out,Span(0L,48000L),false) }
            val expected=KitWave(out).pcm(0,24000)
            assertTrue(expected.any { abs(it)>.001f })
            fun compare(track: Track) {
                val actual=KitWave(File(project,track.clips.single().take)).pcm(0,24000)
                assertArrayEquals(expected,actual,.0005f)
            }
            assertTrue(c.toggleFreezeInstrumentTrack(1))
            compare(c.song.track(1)!!)
            assertTrue(c.toggleFreezeInstrumentTrack(1))
            val bounce=c.bounceInstrumentToAudioTrack(1)!!
            compare(c.song.track(bounce)!!)
        } finally { root.deleteRecursively() }
        Unit
    }

    @Test fun importRarAndZipViaContentProvider() = runBlocking {
        val root = File(ctx.getExternalFilesDir(null),"kit-test-" + System.nanoTime()).apply { mkdirs() }
        val project = File(root,"song").apply { mkdirs() }
        fun uri(f: File) = FileProvider.getUriForFile(ctx,ctx.packageName+".fileprovider",f)
        try {
            val source=File(root,"tones.rar").apply { writeBytes(rar) }
            val first=importKit(ctx,project,uri(source),false) {}
            assertEquals(1,first.count)
            assertTrue(importKit(ctx,project,uri(source),false) {}.duplicate)
            val sound=loadSounds(project).single()
            assertTrue(File(project,sound.take).delete())
            assertTrue(importKit(ctx,project,uri(source),false) {}.duplicate)
            assertTrue(source.delete())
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
