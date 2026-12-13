package org.paw.app.model

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FxPresetsTest {
    private val port = PluginPort("Gain (dB)", 0f, -12f, 12f, false, false, false)
    private val catalog = listOf(PluginInfo("eq", "EQ", true, listOf(port)))
    private val effect = Effect("eq", listOf(-2.75f), true, 0.3456f)
    private val chain = listOf(effect, effect.copy(values = listOf(3f), bypass = false))

    @Test fun roundTrip() {
        val preset = FxPreset("Vocal A", chain)
        val duplicate = FxPreset("Vocal B", chain)
        assertNotEquals(preset.id, duplicate.id)
        val library = listOf(preset, duplicate)
        assertEquals(library, decodePresets(encodePresets(library)))
        assertTrue(compatibleChain(chain, catalog))
    }

    @Test fun rejectsEntireChain() {
        for (bad in listOf(effect.copy(pluginId = "missing"), effect.copy(values = emptyList()),
            effect.copy(values = listOf(13f)), effect.copy(mix = Float.NaN))) {
            assertFalse(compatibleChain(chain + bad, catalog))
        }
        assertThrows(IllegalArgumentException::class.java) { decodePresets("""{"version":2,"items":[]}""") }
    }
}
