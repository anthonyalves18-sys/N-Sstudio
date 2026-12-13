package org.paw.app.model

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.paw.app.tuningPlugin
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StudioEightTest {
    @Test fun oldPresetAndNewChainRoundTrip() {
        val legacy = """{"version":1,"items":[{"id":"old","name":"Lead","effects":[{"plugin":"builtin:paw_eq3","values":[0,-2.75,1600,4],"bypass":true,"mix":0.375}]}]}"""
        val old = decodePresets(legacy).single()
        val tune = Effect(tuningPlugin.id, tuningPlugin.ports.map { it.def }, mix = .82f)
        val eq = Effect("builtin:nos_eq7", List(7) { listOf(1f,0f,500f,2f,1f) }.flatten())
        val chain = listOf(tune, eq, Effect("builtin:nos_ess", listOf(7000f,-30f,8f)),
            Effect("builtin:nos_sat", listOf(6f,-6f))) + old.effects
        val library = listOf(old, FxPreset("Vocal", chain))
        assertEquals(library, decodePresets(encodePresets(library)))
        val song = Song(name="Vocal", tracks=listOf(Track(id=1,name="Lead",effects=chain)))
        assertEquals(chain, songFromJson(JSONObject(song.toJson().toString())).tracks.first().effects)
        assertTrue(compatibleChain(listOf(tune),listOf(tuningPlugin)))
        assertTrue(chain.last().bypass)
        assertEquals(.375f,chain.last().mix,0f)
    }
    @Test fun pitchRegionsSurviveSaveWithoutMovingClips() {
        val a=PitchRegion("audio/take.wav",0,48000,57f)
        val b=a.copy(start=12000,end=36000,midi=59.25f,smoothMs=120)
        val locks=listOf(a).overlay(b)
        assertEquals(listOf(a.copy(end=b.start),b,a.copy(start=b.end)),locks)
        val original=Song("Before",tracks=listOf(Track(1,"Lead",clips=listOf(Clip(2,a.take,0,48000,0)))))
        val legacy=original.toJson().apply { remove("projectKey");remove("projectScale") }
        val old=songFromJson(legacy)
        assertFalse(old.tracks.single().followKey)
        val edited=old.copy(projectKey=7,projectScale=2,tracks=listOf(old.tracks.single().copy(pitchRegions=locks,followKey=true)))
        val restored=songFromJson(JSONObject(edited.toJson().toString()))
        assertEquals(locks,restored.tracks.single().pitchRegions)
        assertEquals(original.tracks.single().clips,restored.tracks.single().clips)
        assertEquals(7,restored.projectKey)
        assertTrue(restored.tracks.single().followKey)
    }
    @Test fun gMinorSkipsGSharp() {
        assertEquals(57f,snapped(55f,7,2,1))
        assertEquals(55f,snapped(57f,7,2,-1))
        assertEquals(56f,snapped(55f,7,0,1))
    }
}
