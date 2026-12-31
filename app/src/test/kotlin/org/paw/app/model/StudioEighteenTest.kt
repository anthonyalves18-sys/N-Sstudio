package org.paw.app.model

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.paw.app.*
import org.paw.app.snap.ShadowEngine
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ShadowEngine::class])
class StudioEighteenTest {

    private fun writeWav(file: File, frames: Int = 48000) {
        file.parentFile?.mkdirs()
        val dataBytes = frames * 2
        val buf = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray()).putInt(36 + dataBytes).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(1).putInt(48000).putInt(96000).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(dataBytes)
        repeat(frames) { i ->
            buf.putShort((6000 * kotlin.math.sin(2.0 * Math.PI * 220.0 * i / 48000.0)).toInt().toShort())
        }
        file.writeBytes(buf.array())
    }

    private fun newController(song: Song = Song(name = "Test18", tracks = listOf(Track(id = 1, name = "Lead Vocal")))): Pair<File, SongController> {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dir = File(ctx.cacheDir, "studio18-test-${System.nanoTime()}").apply { mkdirs() }
        val store = ProjectStore(ctx)
        store.save(dir, song)
        return dir to SongController(ctx, store, dir, song)
    }

    @Test
    fun songAnalysisRoundTripAndManualOverrides() {
        val analysis = SongAnalysis(
            sourceTake = "audio/beat2.wav",
            sourceLabel = "beat2",
            sourceFileSize = 123456L,
            sourceLastModifiedMs = 1700000000L,
            startFrame = 0L,
            frameCount = 480000L,
            detectedBpm = 132.5f,
            bpmConfidence = 0.78f,
            detectedKeyTonic = 9,
            detectedKeyScale = 2,
            keyConfidence = 0.86f,
            bpmManual = true,
            keyManual = false,
        )
        val song = Song(name = "Shoegaze", tempoBpm = 134f, projectKey = 9, projectScale = 2, analysis = analysis)
        val restored = songFromJson(JSONObject(song.toJson().toString()))
        assertEquals(analysis, restored.analysis)

        // Legacy manifest without analysis field opens cleanly with null analysis
        val legacyJson = song.toJson().apply { remove("analysis") }
        assertNull(songFromJson(legacyJson).analysis)
    }

    @Test
    fun relativeKeyMappingIsSymmetric() {
        assertEquals(9 to 2, relativeKeyOf(0, 1))   // C Major -> A Minor
        assertEquals(0 to 1, relativeKeyOf(9, 2))   // A Minor -> C Major
        assertEquals(0 to 2, relativeKeyOf(3, 1))   // D#/Eb Major -> C Minor
        assertEquals(3 to 1, relativeKeyOf(0, 2))   // C Minor -> D#/Eb Major
        assertNull(relativeKeyOf(0, 0))             // Chromatic -> null
    }

    @Test
    fun multiInstrumentalSourceSelectionListsBothAndInvalidatesOnDelete() {
        val c1 = Clip(id = 10, take = "audio/beat1.wav", srcStart = 0, length = 48000, start = 0)
        val c2 = Clip(id = 20, take = "audio/beat2.wav", srcStart = 0, length = 48000, start = 0)
        val initial = Song(
            name = "BeatReplace",
            tracks = listOf(
                Track(id = 1, name = "Lead Vocal"),
                Track(id = 2, name = "Beat", clips = listOf(c1, c2)),
            ),
            analysis = SongAnalysis(
                sourceTake = "audio/beat1.wav",
                sourceLabel = "beat1",
                detectedBpm = 120f,
                detectedKeyTonic = 0,
                detectedKeyScale = 1,
            ),
        )
        val (dir, c) = newController(initial)
        try {
            writeWav(File(dir, "audio/beat1.wav"))
            writeWav(File(dir, "audio/beat2.wav"))

            val sources = c.availableBeatSources()
            assertEquals(2, sources.size)
            assertTrue(sources.any { it.takeRel == "audio/beat1.wav" })
            assertTrue(sources.any { it.takeRel == "audio/beat2.wav" })

            // Deleting beat1 invalidates stale beat1 analysis automatically
            c.deleteClip(2, c1.id)
            assertNull(c.song.analysis)
        } finally {
            c.stop()
        }
    }

    @Test
    fun manualTempoAndKeyMarkOverrideFlags() {
        val initial = Song(
            name = "ManualOverride",
            tracks = listOf(Track(id = 1, name = "Lead Vocal")),
            analysis = SongAnalysis(
                sourceTake = "audio/beat.wav",
                sourceLabel = "beat",
                detectedBpm = 128f,
                detectedKeyTonic = 7,
                detectedKeyScale = 1,
            ),
        )
        val (_, c) = newController(initial)
        try {
            c.setTempo(130f) // manual edit
            assertTrue(c.song.analysis!!.bpmManual)
            assertFalse(c.song.analysis!!.keyManual)
            c.setHarmony(id = 1, follow = true, key = 4, scale = 2) // manual key edit
            assertTrue(c.song.analysis!!.keyManual)
            // Applying from analysis clears manual flag
            c.setTempo(128f, fromAnalysis = true)
            assertFalse(c.song.analysis!!.bpmManual)
        } finally {
            c.stop()
        }
    }

    @Test
    fun automationMoveNeverSilentlyDeletesNeighborPoint() {
        val lane = AutoLane(
            kind = AUTO_GAIN,
            points = listOf(
                AutoPoint(1000L, 0.5f),
                AutoPoint(2000L, 0.8f),
                AutoPoint(3000L, 0.6f),
            ),
        )
        // Moving point at 1000L directly onto neighbor's exact frame (2000L) must nudge instead of deleting it
        val moved = lane.move(setOf(1000L), 1000L) { 0.9f }
        assertEquals(3, moved.points.size)
        assertTrue(moved.points.any { it.frame == 2000L && it.value == 0.8f })
        assertTrue(moved.points.any { it.value == 0.9f && it.frame != 2000L })
    }

    @Test
    fun factoryVocalPresetsAndLegacyDeEsserAreCompatibleAndNeverOverwriteUserLibrary() {
        val catalog = parseEffectCatalog(Engine.scanEffects(""))
        assertEquals(8, FACTORY_VOCAL_PRESETS.size)
        for (entry in FACTORY_VOCAL_PRESETS) {
            assertTrue(
                "Factory preset ${entry.preset.name} must pass compatibleChain",
                compatibleChain(entry.preset.effects, catalog),
            )
        }
        // Legacy 3-port De-esser stays compatible with 7-port 0.18.0 catalog
        val legacyDeEss = Effect("builtin:nos_ess", listOf(7000f, -30f, 8f))
        assertTrue(compatibleChain(listOf(legacyDeEss), catalog))
        val encoded = encodePresets(listOf(FxPreset("Old Vocal", listOf(legacyDeEss), "old-1")))
        val decoded = decodePresets(encoded).single()
        assertEquals(listOf(7000f, -30f, 8f), decoded.effects.single().values)

        // Loading a factory preset preserves existing Vocal Tune slot and never touches fx-presets.json
        val tuneFx = Effect(TUNE, tuningPlugin.ports.map { it.def })
        val initial = Song(
            name = "FactoryPresetTest",
            tracks = listOf(Track(id = 1, name = "Lead Vocal", effects = listOf(tuneFx))),
        )
        val (_, c) = newController(initial)
        try {
            c.start()
            val deadline = System.currentTimeMillis() + 3000L
            while (c.catalog.isEmpty() && System.currentTimeMillis() < deadline) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            assertTrue("Catalog loaded", c.catalog.isNotEmpty())
            val ctx = ApplicationProvider.getApplicationContext<Context>()
            val userFile = File(ctx.filesDir, "fx-presets.json")
            userFile.writeText(encoded)
            assertTrue(c.replaceChain(1, FACTORY_VOCAL_PRESETS.first().preset.effects))
            val updated = c.song.track(1)!!.effects
            assertEquals(TUNE, updated.first().pluginId)
            assertEquals(FACTORY_VOCAL_PRESETS.first().preset.effects.size + 1, updated.size)
            // User preset library file on disk is completely untouched
            assertEquals(encoded, userFile.readText())
        } finally {
            c.stop()
        }
    }

    @Test
    fun tunePresetsAndVersionBumpAreValid() {
        assertEquals(3, TUNE_ALGO_VERSION)
        assertEquals(listOf("Natural", "Balanced", "Tight", "Hard Tune"), TUNE_PRESETS.map { it.name })
        val nat = TUNE_PRESETS.first { it.name == "Natural" }
        val hard = TUNE_PRESETS.first { it.name == "Hard Tune" }
        assertTrue(nat.retuneMs > hard.retuneMs)
        assertTrue(nat.humanize > hard.humanize)
        assertTrue(nat.toleranceCt > hard.toleranceCt)
    }

    @Test
    fun recordingMonitorBalanceDoesNotMutateMixOrSong() {
        val (_, c) = newController()
        try {
            val beforeSong = c.song
            c.setRecBackingDimDb(-12f)
            c.setRecMonitorBoostDb(6f)
            assertEquals(-12f, c.recBackingDimDb, 0.01f)
            assertEquals(6f, c.recMonitorBoostDb, 0.01f)
            // Song manifest (track gains, mix settings) is strictly untouched!
            assertEquals(beforeSong, c.song)
            c.setRecBackingDimDb(0f)
            c.setRecMonitorBoostDb(0f)
        } finally {
            c.stop()
        }
    }
}
