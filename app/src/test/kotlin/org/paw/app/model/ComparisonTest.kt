package org.paw.app.model

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.paw.app.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.io.path.createTempDirectory

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
class ComparisonTest {
    private val path = createTempDirectory().toFile()
    private val catalog = listOf("eq","verb").map { PluginInfo(it,it,true,emptyList()) }
    private val track = Track(1,"Vox",effects=listOf(Effect("eq",emptyList()),Effect("verb",emptyList())),
        clips=listOf(Clip(1,"take.wav",0,48000,0)),armed=true)
    private val current = Song("Keep",tracks=listOf(track),nextTrackId=2,nextClipId=2,loopEnd=48000)
    private val old = current.copy(name="Old",loopEnd=24000,master=current.master.copy(gain=.2f),
        tracks=listOf(track.copy(gain=.75f,name="Prior",armed=false,clips=listOf(track.clips.first().copy(gainDb=-4f)),
            automation=listOf(AutoLane(AUTO_GAIN,points=listOf(AutoPoint(0,.7f))),
                AutoLane(AUTO_FX_WET,1,points=listOf(AutoPoint(0,.4f,Curve.Smooth)))),
            effects=track.effects.map { it.copy(mix=.25f) })))

    @After fun cleanup() { path.deleteRecursively() }

    @Test fun scopedRecallPreservesUnrelatedChanges() {
        fun restore(scope: CompareScope) = compareMix(current,Print("V",old,"x"),"x",CompareTarget(scope,1,1),catalog)
        val plugin = restore(CompareScope.Plugin).tracks.first()
        assertEquals(listOf(1f,.25f),plugin.effects.map { it.mix })
        assertEquals(AUTO_FX_WET,plugin.automation.single().kind)
        assertEquals(1f,plugin.gain)
        val chain = restore(CompareScope.Chain).tracks.first()
        assertEquals(listOf(.25f,.25f),chain.effects.map { it.mix })
        assertEquals(1,chain.automation.size)
        assertEquals(current.copy(master=old.master),restore(CompareScope.Master))
        assertEquals(current.master,restore(CompareScope.Track).master)
        val mix = restore(CompareScope.Mix)
        assertEquals(current.loopEnd,mix.loopEnd)
        assertEquals(current.name,mix.name)
        assertTrue(mix.tracks.first().armed)
        assertEquals(-4f,mix.tracks.first().clips.first().gainDb)
        assertEquals(2,mix.tracks.first().automation.size)
        assertEquals(.2f,mix.master.gain)
    }

    @Test fun fileRoundtripRejectsChangedAudioAndArrangement() = runBlocking {
        val wav = File(path,"take.wav")
        fixtureWave(wav,220.0)
        val digest = sourceDigest(path,current)
        val store = SnapshotShelf(path)
        val version = Print("Quiet end",old,digest)
        val entry = store.save(version)
        assertEquals(entry,store.entries().single())
        assertEquals(version,store.read(entry))
        val changed = track.copy(clips=track.clips.map { it.copy(start=4) })
        assertThrows(IllegalArgumentException::class.java) {
            compareMix(current.withTrack(changed),version,digest,CompareTarget(),catalog)
        }
        val length = wav.length()
        fixtureWave(wav,440.0)
        assertEquals(length,wav.length())
        val replacement = sourceDigest(path,current)
        assertThrows(IllegalArgumentException::class.java) {
            compareMix(current,version,replacement,CompareTarget(),catalog)
        }
        store.delete(entry)
        assertTrue(store.entries().isEmpty())
        assertTrue(wav.exists())
    }

    @Test fun loudnessTrimOnlyAttenuatesLouderSide() {
        val g = matchPrints(-12.0,-18.0206,true)
        assertEquals(.5f,g.a,.0001f)
        assertEquals(1f,g.b)
        assertTrue(g.matched)
        assertEquals(ListenGains(1f,1f,false),matchPrints(-9.0,-80.0,true))
        assertEquals(ListenGains(1f,1f,false),matchPrints(-24.0,-10.0,false))
    }
}
