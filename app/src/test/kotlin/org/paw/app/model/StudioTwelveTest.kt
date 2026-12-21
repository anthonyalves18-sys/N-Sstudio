package org.paw.app.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.paw.app.ui.FxCategory
import org.paw.app.ui.OpenFx
import org.paw.app.ui.PluginWindowManager
import org.paw.app.ui.applyKeypadInput
import org.paw.app.ui.fxMetaFor
import org.paw.app.ui.parameterSteps
import org.paw.app.ui.parseDisplayFloat
import org.paw.app.ui.parseTimestampToFrame

/**
 * Regression suite for NôS Studio v0.12.0 — Recording & Expression Update.
 * Verifies timestamp parsing, custom numerical keypad & negative dB entry,
 * Lyrics & Notes persistence and backward compatibility, automation simplification /
 * fades / clip-following, take lanes / comping / crossfades, FX browser metadata
 * and window management.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StudioTwelveTest {

    @Test
    fun timestampParserHandlesMinutesSecondsFractionsAndBarsBeats() {
        val song = Song(name = "Timing", tempoBpm = 120f, beatsPerBar = 4, sampleRate = 48000)
        assertEquals(0L, parseTimestampToFrame("00:00", true, song))
        assertEquals(60L * 48000L, parseTimestampToFrame("01:00", true, song))
        assertEquals(83L * 48000L + 24000L, parseTimestampToFrame("01:23.50", true, song))
        assertEquals(42L * 48000L + 24000L, parseTimestampToFrame("42.5", true, song))
        assertEquals(3661L * 48000L, parseTimestampToFrame("01:01:01", true, song))
        // Bar 2 Beat 1 at 120 BPM 4/4 = 2.0 seconds = 96,000 frames
        assertEquals(96000L, parseTimestampToFrame("2.1", false, song))
        assertNull(parseTimestampToFrame("", true, song))
        assertNull(parseTimestampToFrame("abc", true, song))
        assertNull(parseTimestampToFrame("-5.0", true, song))
    }

    @Test
    fun customNumericKeypadHandlesNegativeDbDecimalsAndSteps() {
        var cur = "0"
        var fresh = true
        for (k in listOf("1", "8", ".", "5", "SIGN")) {
            val res = applyKeypadInput(cur, fresh, k, allowNegative = true, allowDecimal = true)
            cur = res.first
            fresh = res.second
        }
        assertEquals("-18.5", cur)
        assertEquals(-18.5f, parseDisplayFloat(cur, -60f, 12f, false)!!, 1e-4f)
        // Toggle sign back to positive
        val toggled = applyKeypadInput(cur, false, "SIGN", allowNegative = true, allowDecimal = true)
        assertEquals("18.5", toggled.first)
        // Out-of-bounds value rejected cleanly
        assertNull(parseDisplayFloat("-80", -60f, 12f, false))
        // Fine & coarse steps scale sensibly for dB and logarithmic Hz
        val (fineDb, coarseDb) = parameterSteps(-6f, -60f, 12f, "dB", integer = false, logarithmic = false)
        assertTrue(fineDb > 0f && coarseDb > fineDb)
        val (fineHz, coarseHz) = parameterSteps(2000f, 20f, 20000f, "Hz", integer = false, logarithmic = true)
        assertTrue(fineHz >= 1f && coarseHz > fineHz)
    }

    @Test
    fun lyricsAndNotesPersistAndLegacyProjectsLoadCleanly() {
        val song = Song(
            name = "Expression Demo",
            tracks = listOf(
                Track(
                    id = 1,
                    name = "Lead Vocal",
                    takeLanes = listOf(
                        TakeLaneItem(1, "audio/take1.wav", 0L, 96000L, 48000L, "Take 1"),
                        TakeLaneItem(2, "audio/take2.wav", 0L, 96000L, 48000L, "Take 2"),
                    ),
                    compRegions = listOf(
                        CompRegion(48000L, 96000L, 1),
                        CompRegion(96000L, 144000L, 2),
                    ),
                    compCrossfadeMs = 15,
                ),
            ),
            songNotes = SongNotes(
                lyrics = listOf(
                    LyricLine(1, "[Verse 1]", timestampMs = 0L, isSection = true),
                    LyricLine(2, "Hold the chorus note clean", timestampMs = 1000L, isSection = false),
                ),
                notes = "Mic 6 inches off pop filter, +4 dB preamp.",
                fontSizeSp = 17,
            ),
        )
        val raw = song.toJson().toString()
        val roundTrip = songFromJson(org.json.JSONObject(raw))
        assertEquals(2, roundTrip.songNotes.lyrics.size)
        assertEquals("[Verse 1]", roundTrip.songNotes.lyrics[0].text)
        assertTrue(roundTrip.songNotes.lyrics[0].isSection)
        assertEquals(1000L, roundTrip.songNotes.lyrics[1].timestampMs)
        assertEquals("Mic 6 inches off pop filter, +4 dB preamp.", roundTrip.songNotes.notes)
        assertEquals(17, roundTrip.songNotes.fontSizeSp)

        val t = roundTrip.tracks.single()
        assertEquals(2, t.takeLanes.size)
        assertEquals(2, t.compRegions.size)
        assertEquals(15, t.compCrossfadeMs)

        // Legacy v0.11.0 project JSON without songNotes / takeLanes / compRegions opens cleanly
        val legacyJson = org.json.JSONObject(raw).apply {
            remove("songNotes")
            val trk = getJSONArray("tracks").getJSONObject(0)
            trk.remove("takeLanes")
            trk.remove("compRegions")
            trk.remove("compCrossfadeMs")
        }
        val migrated = songFromJson(legacyJson)
        assertTrue(migrated.songNotes.lyrics.isEmpty())
        assertEquals("", migrated.songNotes.notes)
        assertTrue(migrated.tracks.single().takeLanes.isEmpty())
        assertTrue(migrated.tracks.single().compRegions.isEmpty())
        assertEquals(8, migrated.tracks.single().compCrossfadeMs)
    }

    @Test
    fun automationSimplificationFadesAndFollowClipsPreserveShape() {
        val denseRamp = (0..50).map { i ->
            AutoPoint(frame = i * 480L, value = i / 50f, curve = Curve.Linear)
        }
        val simplified = simplifyAutoPoints(denseRamp, valueTolerance = 0.01f)
        assertEquals(2, simplified.size)
        assertEquals(0L, simplified.first().frame)
        assertEquals(50 * 480L, simplified.last().frame)

        val peak = (0..40).map { i ->
            val v = if (i <= 20) i / 20f else (40 - i) / 20f
            AutoPoint(frame = i * 480L, value = v, curve = Curve.Linear)
        }
        val peakKept = simplifyAutoPoints(peak, valueTolerance = 0.02f)
        assertEquals(3, peakKept.size)
        assertEquals(20 * 480L, peakKept[1].frame)

        val lane = AutoLane(AUTO_GAIN, points = listOf(AutoPoint(0L, 1f)))
        val faded = lane.applyFade(48000L, 96000L, 1f, 0f, base = 1f, curve = Curve.Smooth)
        assertEquals(1f, faded.evaluate(10000L)!!, 1e-4f)
        assertEquals(0.5f, faded.evaluate(72000L)!!, 0.05f)
        assertEquals(0f, faded.evaluate(96000L)!!, 1e-4f)

        val lanes = listOf(
            AutoLane(
                AUTO_GAIN,
                points = listOf(
                    AutoPoint(1000L, 1f),
                    AutoPoint(50000L, 0.5f),
                    AutoPoint(70000L, 0.8f),
                    AutoPoint(120000L, 1f),
                ),
            ),
        )
        val shifted = lanes.shiftAutomationRange(oldStart = 48000L, oldEnd = 96000L, deltaFrames = 10000L)
        assertEquals(listOf(1000L, 60000L, 80000L, 120000L), shifted.single().points.map { it.frame })
    }

    @Test
    fun takeLanesAndCompingPreserveOriginalsAlignExactAndCrossfadeBoundaries() {
        val sr = 48000
        val take1Clip = Clip(id = 1, take = "audio/t1.wav", srcStart = 0L, length = 96000L, start = 48000L)
        val take2Clip = Clip(id = 2, take = "audio/t2.wav", srcStart = 0L, length = 96000L, start = 48000L)

        val baseTrack = Track(id = 1, name = "Vocal", clips = listOf(take1Clip), compCrossfadeMs = 10)
        val (withTakes, nextCid) = appendRecordedTakeToLanes(baseTrack, take2Clip, sr, nextClipId = 3)
        assertEquals(2, withTakes.takeLanes.size)
        assertEquals("audio/t1.wav", withTakes.takeLanes[0].take)
        assertEquals("audio/t2.wav", withTakes.takeLanes[1].take)
        assertEquals(1, withTakes.compRegions.size)
        assertEquals(withTakes.takeLanes[1].id, withTakes.compRegions.single().takeItemId)

        val compedRegions = applyCompSelection(withTakes.compRegions, withTakes.takeLanes[0], 48000L, 96000L)
        assertEquals(2, compedRegions.size)
        assertEquals(48000L, compedRegions[0].start)
        assertEquals(96000L, compedRegions[0].end)
        assertEquals(withTakes.takeLanes[0].id, compedRegions[0].takeItemId)
        assertEquals(96000L, compedRegions[1].start)
        assertEquals(144000L, compedRegions[1].end)
        assertEquals(withTakes.takeLanes[1].id, compedRegions[1].takeItemId)

        val (compiled, _) = compileCompClips(withTakes.copy(compRegions = compedRegions), sr, nextCid)
        assertEquals(2, compiled.size)
        assertEquals(480L, compiled[0].fadeOut)
        assertEquals(480L, compiled[1].fadeIn)
        assertEquals(48000L, compiled[0].start)
        assertEquals(96000L - 240L, compiled[1].start)
        assertEquals(48000L, compiled[1].srcStart + (96000L - compiled[1].start))
    }

    @Test
    fun fxBrowserCategorizationAndWindowCloseAllWorkSafely() {
        fun p(id: String, name: String) = PluginInfo(id, name, true, emptyList())
        assertEquals(FxCategory.Distortion, fxMetaFor(p("builtin:aw_drive", "Airwindows Drive")).category)
        assertEquals("Airwindows", fxMetaFor(p("builtin:aw_drive", "Airwindows Drive")).vendor)
        assertEquals(FxCategory.Distortion, fxMetaFor(p("builtin:aw_density3", "Airwindows Density3")).category)
        assertEquals(FxCategory.Space, fxMetaFor(p("builtin:aw_galactic", "Airwindows Galactic")).category)
        assertEquals(FxCategory.Modulation, fxMetaFor(p("builtin:aw_galactic_vibe", "Airwindows GalacticVibe")).category)
        assertEquals(FxCategory.Modulation, fxMetaFor(p("builtin:dsp_chorus", "DaisySP Chorus")).category)
        assertEquals("DaisySP", fxMetaFor(p("builtin:dsp_chorus", "DaisySP Chorus")).vendor)
        assertEquals(FxCategory.Distortion, fxMetaFor(p("builtin:dsp_decimator", "DaisySP Decimator")).category)

        val wm = PluginWindowManager()
        val w1 = OpenFx(1, 0, "builtin:aw_drive")
        val w2 = OpenFx(1, 1, "builtin:aw_galactic")
        wm.open(w1)
        wm.open(w2)
        wm.minimize(w1)
        assertEquals(2, wm.windows.size)
        assertNotNull(wm.activeTop)
        wm.closeAll()
        assertTrue(wm.windows.isEmpty())
    }
}
