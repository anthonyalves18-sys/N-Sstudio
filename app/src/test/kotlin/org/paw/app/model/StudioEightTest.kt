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
}
