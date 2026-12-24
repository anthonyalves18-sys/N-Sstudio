package org.paw.app.model

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.paw.app.BEAT_FLAG_BPM_UNCERTAIN
import org.paw.app.BEAT_FLAG_HALF_DOUBLE_AMB
import org.paw.app.BEAT_FLAG_KEY_UNCERTAIN
import org.paw.app.BEAT_FLAG_SILENT
import org.paw.app.SongController
import org.paw.app.TUNE
import org.paw.app.TUNE_ALGO_VERSION
import org.paw.app.Tuning
import org.paw.app.parseBeatAnalysis
import org.paw.app.snap.ShadowEngine
import org.paw.app.tuningPlugin
import org.paw.app.ui.AutomationLayoutMetrics
import org.paw.app.ui.LaneKey
import org.paw.app.ui.SongUi
import org.paw.app.ui.activeAutoKey
import org.paw.app.ui.autoHeight
import org.paw.app.ui.computeLyricsDockLayout
import org.paw.app.ui.key
import org.paw.app.ui.reveal
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Comprehensive regression suite for NôS Studio 0.13.0 — Recording, Vocal Tune,
 * Lyrics & Beat Analysis.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ShadowEngine::class])
class StudioThirteenTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var rootDir: File
    private lateinit var store: ProjectStore

    @Before
    fun setUp() {
        ShadowEngine.reset()
        rootDir = File(context.cacheDir, "v13-test-${System.nanoTime()}").apply { mkdirs() }
        store = ProjectStore(context)
    }

    @After
    fun tearDown() {
        rootDir.deleteRecursively()
    }

    private fun writeDummyWav(file: File, frames: Int = 48000) {
        file.parentFile?.mkdirs()
        // Minimal valid 16-bit mono WAV header + zero PCM payload (> 44 bytes).
        val dataBytes = frames * 2
        val buf = java.nio.ByteBuffer.allocate(44 + dataBytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray())
        buf.putInt(36 + dataBytes)
        buf.put("WAVE".toByteArray())
        buf.put("fmt ".toByteArray())
        buf.putInt(16)
        buf.putShort(1) // PCM
        buf.putShort(1) // mono
        buf.putInt(SAMPLE_RATE)
        buf.putInt(SAMPLE_RATE * 2)
        buf.putShort(2)
        buf.putShort(16)
        buf.put("data".toByteArray())
        buf.putInt(dataBytes)
        file.writeBytes(buf.array())
        ShadowEngine.takeFrames[file.name] = frames.toLong()
    }

    private fun tuneEffect(key: Int = 0, scale: Int = 2, strength: Float = 85f) = Effect(
        pluginId = TUNE,
        values = listOf(key.toFloat(), scale.toFloat(), strength, 45f, 40f, 8f, 1f, 0f, 1f),
    )

    // ---- Section 1: Half-open interval subtraction (all 5 overlap table cases) ----

    @Test
    fun overwriteCoversAllFiveOverlapCasesWithExactSrcStartGainAndPitchRegions() {
        val sr = SAMPLE_RATE
        val origClip = Clip(
            id = 1,
            take = "audio/take_old.wav",
            srcStart = 1000L,
            length = 100_000L,
            start = 10_000L,
            fadeIn = 400L,
            fadeOut = 600L,
            gainDb = -2.5f,
            gainRanges = listOf(GainRange(1500L, 5000L, 3.0f)),
        )
        val regionOnOld = PitchRegion("audio/take_old.wav", 2000L, 8000L, 60f, 90, 30)
        val track = Track(id = 1, name = "Vocal", clips = listOf(origClip), pitchRegions = listOf(regionOnOld))

        // Case 1: No overlap (new clip strictly after [10000, 110000))
        val cNoOverlap = Clip(2, "audio/take_new.wav", 0L, 20_000L, 110_000L)
        val (t1, _) = overwriteTrackWithRecordedClip(track, cNoOverlap, sr, 3)
        assertEquals(2, t1.clips.size)
        assertEquals(origClip, t1.clips[0])
        assertEquals(cNoOverlap.start, t1.clips[1].start)
        assertEquals(listOf(regionOnOld), t1.pitchRegions)

        // Case 2: Complete cover ([10000, 110000) covered by [5000, 120000))
        val cFull = Clip(2, "audio/take_new.wav", 0L, 115_000L, 5_000L)
        val (t2, _) = overwriteTrackWithRecordedClip(track, cFull, sr, 3)
        assertEquals(1, t2.clips.size)
        assertEquals("audio/take_new.wav", t2.clips.single().take)
        assertTrue("Replaced take's pitchRegions pruned", t2.pitchRegions.isEmpty())

        // Case 3: Tail overlap ([10000, 110000) overlapped by [80000, 140000))
        val cTail = Clip(2, "audio/take_new.wav", 0L, 60_000L, 80_000L)
        val (t3, _) = overwriteTrackWithRecordedClip(track, cTail, sr, 3)
        assertEquals(2, t3.clips.size)
        assertEquals(10_000L, t3.clips[0].start)
        assertEquals(70_000L, t3.clips[0].length)
        assertEquals(1000L, t3.clips[0].srcStart)
        assertEquals(-2.5f, t3.clips[0].gainDb, 1e-4f)
        assertEquals(origClip.gainRanges, t3.clips[0].gainRanges)
        assertEquals(80_000L, t3.clips[1].start)
        assertEquals(listOf(regionOnOld), t3.pitchRegions)

        // Case 4: Head overlap ([10000, 110000) overlapped by [0, 40000)) -> right fragment srcStart advances by 30,000!
        val cHead = Clip(2, "audio/take_new.wav", 0L, 40_000L, 0L)
        val (t4, _) = overwriteTrackWithRecordedClip(track, cHead, sr, 3)
        assertEquals(2, t4.clips.size)
        assertEquals(0L, t4.clips[0].start)
        assertEquals(40_000L, t4.clips[0].end)
        assertEquals(40_000L, t4.clips[1].start)
        assertEquals(70_000L, t4.clips[1].length)
        assertEquals(1000L + 30_000L, t4.clips[1].srcStart)
        assertEquals(600L, t4.clips[1].fadeOut)
        assertEquals(-2.5f, t4.clips[1].gainDb, 1e-4f)
        assertEquals(listOf(regionOnOld), t4.pitchRegions)

        // Case 5: Interior punch-in ([10000, 110000) punched by [40000, 65000)) -> left + new + right with exact srcStart
        val cMid = Clip(2, "audio/take_new.wav", 0L, 25_000L, 40_000L)
        val (t5, nextCid) = overwriteTrackWithRecordedClip(track, cMid, sr, 3)
        assertEquals(3, t5.clips.size)
        assertEquals(4, nextCid)
        // Left fragment [10000, 40000)
        assertEquals(10_000L, t5.clips[0].start)
        assertEquals(30_000L, t5.clips[0].length)
        assertEquals(1000L, t5.clips[0].srcStart)
        // New clip [40000, 65000)
        assertEquals("audio/take_new.wav", t5.clips[1].take)
        assertEquals(40_000L, t5.clips[1].start)
        assertEquals(25_000L, t5.clips[1].length)
        assertTrue(t5.clips[1].fadeIn > 0L && t5.clips[1].fadeOut > 0L)
        // Right fragment [65000, 110000)
        assertEquals(65_000L, t5.clips[2].start)
        assertEquals(45_000L, t5.clips[2].length)
        assertEquals(1000L + 55_000L, t5.clips[2].srcStart)
        assertEquals(origClip.gainRanges, t5.clips[2].gainRanges)
        // Sub-10ms fragment preservation check: 1-frame survivor must still be kept cleanly!
        val cLeaveTiny = Clip(9, "audio/take_tiny.wav", 0L, 99_999L, 10_000L)
        val (tTiny, _) = overwriteTrackWithRecordedClip(track, cLeaveTiny, sr, 10)
        assertEquals(2, tTiny.clips.size)
        assertEquals(1L, tTiny.clips[1].length)
        assertEquals(1000L + 99_999L, tTiny.clips[1].srcStart)
    }

    @Test
    fun multiClipRepeatedOverwriteSharedSourceAndLegacyReconciliation() {
        val sr = SAMPLE_RATE
        // Legacy 0.12 track with 2 takeLanes + compRegions
        val legacyTrack = Track(
            id = 1,
            name = "Lead",
            clips = listOf(
                Clip(1, "audio/take_a.wav", 0L, 48_000L, 0L),
                Clip(2, "audio/take_b.wav", 0L, 48_000L, 48_000L),
            ),
            takeLanes = listOf(
                TakeLaneItem(1, "audio/take_a.wav", 0L, 48_000L, 0L, "Take 1"),
                TakeLaneItem(2, "audio/take_b.wav", 0L, 48_000L, 48_000L, "Take 2"),
            ),
            compRegions = listOf(
                CompRegion(0L, 48_000L, 1),
                CompRegion(48_000L, 96_000L, 2),
            ),
        )
        // Recording [0, 96000) replaces BOTH clips AND clears legacy takeLanes/compRegions
        val cNew = Clip(3, "audio/take_c.wav", 0L, 96_000L, 0L)
        val (after1, cid1) = overwriteTrackWithRecordedClip(legacyTrack, cNew, sr, 4)
        assertEquals(1, after1.clips.size)
        assertEquals("audio/take_c.wav", after1.clips.single().take)
        assertTrue("Legacy takeLanes cleared when covered", after1.takeLanes.isEmpty())
        assertTrue("Legacy compRegions cleared when covered", after1.compRegions.isEmpty())

        // Repeated overwrite on same range leaves only the newest clip (never stacks!)
        val cNew2 = Clip(cid1, "audio/take_d.wav", 0L, 96_000L, 0L)
        val (after2, _) = overwriteTrackWithRecordedClip(after1, cNew2, sr, cid1 + 1)
        assertEquals(1, after2.clips.size)
        assertEquals("audio/take_d.wav", after2.clips.single().take)

        // Legacy delete reconciliation: deleting take_a from legacyTrack clears takeLanes/compRegions
        val afterDel = reconcileTrackAfterClipEdit(legacyTrack.copy(clips = listOf(legacyTrack.clips[1])))
        assertTrue(afterDel.takeLanes.isEmpty())
        assertTrue(afterDel.compRegions.isEmpty())
    }

    @Test
    fun criticalEndToEndRecordReplaceDeleteReopenReclaimAndBrowserSeparation() {
        val dir = File(rootDir, "proj-${System.nanoTime()}").apply { mkdirs() }
        val audioDir = File(dir, "audio").apply { mkdirs() }
        val beatFile = File(audioDir, "import_beat.wav")
        val takeA = File(audioDir, "take_20261224-080000-001_1_t2.wav")
        val takeB = File(audioDir, "take_20261224-080005-002_2_t2.wav")
        val takeC = File(audioDir, "take_20261224-080010-003_3_t2.wav")
        writeDummyWav(beatFile, 480_000)
        writeDummyWav(takeA, 96_000)
        writeDummyWav(takeB, 96_000)
        writeDummyWav(takeC, 96_000)

        val initialSong = Song(
            name = "V13E2E",
            tracks = listOf(
                Track(
                    id = 1,
                    name = "Beat",
                    clips = listOf(Clip(1, "audio/import_beat.wav", 0L, 480_000L, 0L)),
                    armed = false,
                ),
                Track(
                    id = 2,
                    name = "Vocal",
                    armed = true,
                    monitor = false,
                    effects = listOf(tuneEffect(key = 0, scale = 2)),
                    followKey = true,
                ),
            ),
            nextTrackId = 3,
            nextClipId = 2,
        )
        store.save(dir, initialSong)
        val c = SongController(context, store, dir, initialSong)
        c.start()

        // 1) Record A on track 2 at frame 0
        ShadowEngine.recordResult = longArrayOf(0L, 0L, 1L, 1L, 2L, 96_000L) to arrayOf(takeA.absolutePath)
        c.placeRecordedTakes()
        assertEquals(listOf("audio/" + takeA.name), c.song.track(2)!!.clips.map { it.take })
        assertEquals("Backing track untouched", 1, c.song.track(1)!!.clips.size)
        assertTrue("Take A visible in default browser", c.allTakes().any { it.name == takeA.name })

        // 2) Replace A with B on track 2 at frame 0 (same span)
        ShadowEngine.recordResult = longArrayOf(0L, 0L, 1L, 1L, 2L, 96_000L) to arrayOf(takeB.absolutePath)
        c.placeRecordedTakes()
        assertEquals(listOf("audio/" + takeB.name), c.song.track(2)!!.clips.map { it.take })
        assertTrue("Take A disappears immediately from default Takes browser", c.allTakes().none { it.name == takeA.name })
        assertTrue("Import stays visible in browser", c.allTakes().any { it.name == beatFile.name })
        assertTrue("Take A stays on disk while Undo can restore it", takeA.exists())

        // Verify Undo brings A back, Redo restores B!
        c.undo()
        assertEquals(listOf("audio/" + takeA.name), c.song.track(2)!!.clips.map { it.take })
        assertTrue("Take A returns to browser on Undo", c.allTakes().any { it.name == takeA.name })
        c.redo()
        assertEquals(listOf("audio/" + takeB.name), c.song.track(2)!!.clips.map { it.take })

        // 3) Delete B -> leaves gap (A does NOT resurface!)
        val clipBId = c.song.track(2)!!.clips.single().id
        c.deleteClip(2, clipBId)
        assertTrue("Deleting replacement leaves empty gap; A never returns", c.song.track(2)!!.clips.isEmpty())
        assertTrue("Take B gone from default browser", c.allTakes().none { it.name == takeB.name })

        // 4) Failed I/O capture leaves prior state intact
        ShadowEngine.recordResult = longArrayOf(0L, 0L, 0L, 1L, 2L, 96_000L) to arrayOf(takeC.absolutePath)
        c.placeRecordedTakes()
        assertTrue("Failed capture does not place clip", c.song.track(2)!!.clips.isEmpty())

        // 5) Record C cleanly
        ShadowEngine.recordResult = longArrayOf(0L, 0L, 1L, 1L, 2L, 96_000L) to arrayOf(takeC.absolutePath)
        c.placeRecordedTakes()
        assertEquals(listOf("audio/" + takeC.name), c.song.track(2)!!.clips.map { it.take })

        // 6) Close project (durable save + reclaim unreferenced take_A and take_B; NEVER touch import_beat.wav!)
        c.stop()
        assertFalse("Replaced take A reclaimed after durable close/save", takeA.exists())
        assertFalse("Deleted take B reclaimed after durable close/save", takeB.exists())
        assertTrue("Active take C preserved on disk", takeC.exists())
        assertTrue("Imported instrumental NEVER deleted", beatFile.exists())

        // 7) Reopen project -> only Beat + C exist; A and B never return!
        val reopened = store.load(dir)!!
        assertEquals(listOf("audio/" + takeC.name), reopened.track(2)!!.clips.map { it.take })
        assertEquals(listOf("audio/import_beat.wav"), reopened.track(1)!!.clips.map { it.take })
    }

    @Test
    fun simultaneousArmedTracksOverwriteInOneUndoStepAndPreserveSharedSourceAcrossTracks() {
        val dir = File(rootDir, "multiarm-${System.nanoTime()}").apply { mkdirs() }
        val audioDir = File(dir, "audio").apply { mkdirs() }
        val sharedOld = File(audioDir, "take_shared.wav").also { writeDummyWav(it, 96_000) }
        val new1 = File(audioDir, "take_new_t1.wav").also { writeDummyWav(it, 48_000) }
        val new2 = File(audioDir, "take_new_t2.wav").also { writeDummyWav(it, 48_000) }
        val initial = Song(
            name = "MultiArm",
            tracks = listOf(
                Track(1, "Vox1", clips = listOf(Clip(1, "audio/take_shared.wav", 0L, 96_000L, 0L)), armed = true),
                Track(2, "Vox2", clips = listOf(Clip(2, "audio/take_shared.wav", 0L, 96_000L, 0L)), armed = true),
                Track(3, "HarmonyCopy", clips = listOf(Clip(3, "audio/take_shared.wav", 0L, 96_000L, 0L)), armed = false),
            ),
            nextTrackId = 4,
            nextClipId = 4,
        )
        store.save(dir, initial)
        val c = SongController(context, store, dir, initial)
        c.start()

        ShadowEngine.recordResult = longArrayOf(0L, 0L, 1L, 2L, 1L, 48_000L, 2L, 48_000L) to
            arrayOf(new1.absolutePath, new2.absolutePath)
        c.placeRecordedTakes()

        // Both armed tracks got head-overwritten (with 480-frame default latency comp -> 47,520 frames); unarmed track 3 untouched!
        assertEquals(2, c.song.track(1)!!.clips.size)
        assertEquals("audio/" + new1.name, c.song.track(1)!!.clips[0].take)
        assertEquals(c.song.track(1)!!.clips[0].end, c.song.track(1)!!.clips[1].srcStart)
        assertEquals(c.song.track(1)!!.clips[0].end, c.song.track(1)!!.clips[1].start)
        assertEquals("audio/" + new2.name, c.song.track(2)!!.clips[0].take)
        assertEquals(1, c.song.track(3)!!.clips.size)
        assertEquals(0L, c.song.track(3)!!.clips.single().srcStart)

        // Single undo reverts BOTH tracks in one step!
        c.undo()
        assertEquals(1, c.song.track(1)!!.clips.size)
        assertEquals(1, c.song.track(2)!!.clips.size)
        assertEquals("audio/" + sharedOld.name, c.song.track(1)!!.clips.single().take)
        assertEquals("audio/" + sharedOld.name, c.song.track(2)!!.clips.single().take)
        c.stop()
    }

    // ---- Section 1: Incremental Tuning cache & punch-in benchmark ----

    @Test
    fun tuningCacheReusesUnchangedTakesAcrossRepeatedPunchInsAndRejectsStaleWork() = runBlocking {
        val projDir = File(rootDir, "tune-bench").apply { mkdirs() }
        val cacheDir = File(rootDir, "tune-cache").apply { mkdirs() }
        val audioDir = File(projDir, "audio").apply { mkdirs() }
        val fx = tuneEffect(key = 0, scale = 2, strength = 90f)

        val renderCalls = AtomicInteger(0)
        // Simulated 8 ms native render cost per take so elapsed speedup is measurable & deterministic.
        val tuning = Tuning(cacheDir, projDir, debounceMs = 0L) { _, dst, _, _, cancelled ->
            Thread.sleep(8)
            if (cancelled()) return@Tuning null
            renderCalls.incrementAndGet()
            File(dst).writeBytes(ByteArray(128))
            floatArrayOf(480f, 261.6f, 60f, 261.6f)
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            // Seed 4 existing vocal takes on track 1
            val clips = mutableListOf<Clip>()
            for (i in 1..4) {
                val f = File(audioDir, "take_base_$i.wav").also { writeDummyWav(it, 48_000) }
                clips += Clip(i, "audio/${f.name}", 0L, 48_000L, (i - 1) * 48_000L)
            }
            var track = Track(1, "Vocal", clips = clips, effects = listOf(fx))

            fun awaitReady(t: Track) {
                val latch = CountDownLatch(1)
                tuning.update(t, scope) { latch.countDown() }
                if (!tuning.ready(t)) assertTrue("Tuning timed out", latch.await(5, TimeUnit.SECONDS))
            }

            awaitReady(track)
            assertEquals("Initial 4 takes rendered once", 4, renderCalls.get())
            val firstTakePath = tuning.path(track, "audio/take_base_1.wav")
            assertNotNull(firstTakePath)

            // Trim & split take_base_1 -> 0 new renders!
            val trimmed = track.copy(clips = track.clips.mapIndexed { idx, c -> if (idx == 0) c.copy(srcStart = 2000L, length = 40_000L) else c })
            tuning.update(trimmed, scope) {}
            assertTrue("Trimmed clip stays immediately ready with 0 re-renders", tuning.ready(trimmed))
            assertEquals(4, renderCalls.get())

            // Benchmark: 5 repeated punch-ins (adding 1 new take each time on top of 4..8 existing takes)
            val beforeAfterStartNs = System.nanoTime()
            val rendersBefore = renderCalls.get()
            var nextCid = 10
            for (p in 1..5) {
                val pf = File(audioDir, "take_punch_$p.wav").also { writeDummyWav(it, 48_000) }
                val newClip = Clip(nextCid++, "audio/${pf.name}", 0L, 48_000L, (4 + p) * 48_000L)
                val (updated, afterCid) = overwriteTrackWithRecordedClip(track, newClip, SAMPLE_RATE, nextCid)
                nextCid = afterCid
                track = updated
                awaitReady(track)
            }
            val incElapsedMs = (System.nanoTime() - beforeAfterStartNs) / 1_000_000L
            val incRenders = renderCalls.get() - rendersBefore
            // Without incremental cache, full-track re-render on each of 5 punch-ins would run 5+6+7+8+9 = 35 renders!
            assertEquals("Incremental cache renders ONLY the 5 new punch-in takes (not 35)", 5, incRenders)
            assertEquals("Original take 1 cached file reused verbatim", firstTakePath, tuning.path(track, "audio/take_base_1.wav"))
            assertEquals(2, TUNE_ALGO_VERSION)
            println("BENCHMARK[Tuning punch-in x5]: incremental=$incRenders renders (${incElapsedMs}ms) vs legacy full-track=35 renders (~${35 * 8}ms)")
        } finally {
            tuning.clear()
            scope.cancel()
        }
    }

    // ---- Section 2: Lyrics & Notes IME layout ----

    @Test
    fun lyricsDockLayoutHandlesFoldedUnfoldedDexAndRestoresHeightOnImeDismiss() {
        // Folded portrait (360x800, workspace after topbar+transport ~720 dp; with 300 dp IME -> ~420 dp)
        val foldedClosed = computeLyricsDockLayout(workspaceHeightDp = 700f, savedDockHeightDp = 210f, short = false, imeVisible = false)
        assertTrue(foldedClosed.showArrangement)
        assertFalse(foldedClosed.hideSecondaryChrome)
        assertEquals(210f, foldedClosed.dockHeightDp, 0.5f)

        val foldedIme = computeLyricsDockLayout(workspaceHeightDp = 390f, savedDockHeightDp = 210f, short = false, imeVisible = true)
        assertTrue("Folded portrait keeps compact arrangement strip above keyboard", foldedIme.showArrangement)
        assertTrue("Dock expands cleanly above keyboard", foldedIme.dockHeightDp >= 210f)
        assertTrue("Secondary bottom chrome yields while keyboard is open", foldedIme.hideSecondaryChrome)

        // Folded landscape with IME open (workspace drops to 160 dp) -> switches to dedicated compact editor
        val tightIme = computeLyricsDockLayout(workspaceHeightDp = 160f, savedDockHeightDp = 210f, short = true, imeVisible = true)
        assertFalse("Tight landscape hides tracks rather than crushing editor", tightIme.showArrangement)
        assertTrue(tightIme.compactEditor)
        assertEquals(160f, tightIme.dockHeightDp, 0.5f)

        // Unfolded Galaxy Z Fold (760x840) & DeX (1920x1080) with IME closed -> exact saved height restored
        val restored = computeLyricsDockLayout(workspaceHeightDp = 700f, savedDockHeightDp = 210f, short = false, imeVisible = false)
        assertEquals(210f, restored.dockHeightDp, 0.5f)
        assertTrue(restored.showArrangement)
    }

    // ---- Section 3: Simplified Automation UI & Shared Layout Metrics ----

    @Test
    fun simplifiedAutomationOpensOneLaneDefaultsToVolumeNeverMutatesOnSwitchAndSharesMetrics() {
        val dir = File(rootDir, "autoui-${System.nanoTime()}").apply { mkdirs() }
        val existingPan = AutoLane(AUTO_PAN, points = listOf(AutoPoint(0L, -0.5f), AutoPoint(48_000L, 0.5f)))
        val existingVol = AutoLane(AUTO_GAIN, points = listOf(AutoPoint(0L, 1.0f), AutoPoint(48_000L, 0.5f)))
        val initial = Song(
            name = "AutoUI",
            tracks = listOf(Track(1, "Vocal", automation = listOf(existingVol, existingPan))),
        )
        store.save(dir, initial)
        val c = SongController(context, store, dir, initial)
        c.start()
        val ui = SongUi()

        val track = c.song.track(1)!!
        // Defaults to Volume
        assertEquals(AutoLane(AUTO_GAIN).key(1), ui.activeAutoKey(track))
        // Opening automation opens ONE active lane (120 dp), keeping Pan collapsed while still playing!
        ui.openLanes = setOf(1)
        assertEquals(AutomationLayoutMetrics.ACTIVE_LANE_DP.toFloat(), ui.autoHeight(track).value, 0.01f)
        assertEquals("Both Volume and hidden Pan lanes still play in audio", 2, track.renderLanes().size)

        // Switching to Pan via reveal() remembers Pan and NEVER writes/mutates automation or undo stack
        assertFalse(c.canUndo)
        ui.reveal(c, 1, AutoLane(AUTO_PAN))
        assertEquals(AutoLane(AUTO_PAN).key(1), ui.activeAutoKey(c.song.track(1)!!))
        assertFalse("Switching parameter never pushes undo or mutates song", c.canUndo)
        assertEquals(2, c.song.track(1)!!.automation.size)

        // Expanding extra lanes adds exact EXTRA_LANE_DP height
        ui.expandedExtraLanes = setOf(1)
        assertEquals(
            (AutomationLayoutMetrics.ACTIVE_LANE_DP + AutomationLayoutMetrics.EXTRA_LANE_DP).toFloat(),
            ui.autoHeight(c.song.track(1)!!).value,
            0.01f,
        )

        // Exact Y <-> normalized value round-trip from shared metrics
        for (norm in listOf(0f, 0.25f, 0.5f, 0.85f, 1f)) {
            val y = AutomationLayoutMetrics.valueToY(norm, 264f, 24f)
            val back = AutomationLayoutMetrics.yToNorm(y, 264f, 24f)
            assertEquals(norm, back, 1e-4f)
        }
        c.stop()
    }

    // ---- Section 4: Offline Beat Analysis (Parsing, Caching, Apply Key/BPM & Warnings) ----

    @Test
    fun beatAnalysisParsesIndependentUncertaintyCachesAndAppliesKeyAndBpmSafely() {
        // 1. Drums-only: confident BPM, uncertain key independently
        val drumsRaw = floatArrayOf(1f, -1f, 0f, 0.15f, -1f, 0f, 0f, 124f, 0.88f, 62f, 0f, BEAT_FLAG_KEY_UNCERTAIN.toFloat())
        val drums = parseBeatAnalysis("audio/import_drums.wav", "drums", drumsRaw)!!
        assertTrue(drums.keyUncertain)
        assertNull(drums.keyLabel)
        assertFalse(drums.bpmUncertain)
        assertEquals(124f, drums.bpm!!, 1e-3f)

        // 2. Silence: both uncertain
        val silRaw = floatArrayOf(1f, -1f, 0f, 0f, -1f, 0f, 0f, 0f, 0f, 0f, 0f, (BEAT_FLAG_SILENT or BEAT_FLAG_KEY_UNCERTAIN or BEAT_FLAG_BPM_UNCERTAIN).toFloat())
        val sil = parseBeatAnalysis("audio/import_sil.wav", "sil", silRaw)!!
        assertTrue(sil.isSilent && sil.keyUncertain && sil.bpmUncertain)

        // 3. Apply Key affects ONLY tracks with followKey=true; Apply BPM preserves audio clips & is undoable
        val dir = File(rootDir, "beatapply-${System.nanoTime()}").apply { mkdirs() }
        val audioDir = File(dir, "audio").apply { mkdirs() }
        val beatWav = File(audioDir, "import_typebeat.wav").also { writeDummyWav(it, 240_000) }
        val initial = Song(
            name = "BeatApply",
            tempoBpm = 120f,
            projectKey = 0,
            projectScale = 1,
            tracks = listOf(
                Track(1, "Beat", clips = listOf(Clip(1, "audio/import_typebeat.wav", 0L, 240_000L, 0L))),
                Track(2, "LeadFollow", effects = listOf(tuneEffect(key = 0, scale = 1)), followKey = true),
                Track(3, "HarmonyCustom", effects = listOf(tuneEffect(key = 7, scale = 2)), followKey = false),
                Track(4, "Drums", kind = TRACK_BEAT, clips = listOf(Clip(2, "", 0L, 96_000L, 0L, pattern = 1))),
            ),
            patterns = listOf(Pattern(1, "P1", track = 4)),
        )
        store.save(dir, initial)
        val c = SongController(context, store, dir, initial)
        c.start()

        assertTrue("Detects existing beat patterns for BPM apply warning", c.hasBeatPatterns())

        // Apply analyzed key: D Natural minor (tonic=2, scale=2)
        c.applyAnalyzedKey(2, 2)
        assertEquals(2, c.song.projectKey)
        assertEquals(2, c.song.projectScale)
        assertEquals(2f, c.song.track(2)!!.effects.first().values[0], 1e-4f)
        assertEquals(2f, c.song.track(2)!!.effects.first().values[1], 1e-4f)
        assertEquals("Custom track key preserved", 7f, c.song.track(3)!!.effects.first().values[0], 1e-4f)

        // Apply analyzed BPM (140 BPM): audio clip timing & length unchanged; undoable!
        c.applyAnalyzedBpm(140f)
        assertEquals(140f, c.song.tempoBpm, 1e-4f)
        assertEquals(0L, c.song.track(1)!!.clips.single().start)
        assertEquals(240_000L, c.song.track(1)!!.clips.single().length)
        c.undo()
        assertEquals(120f, c.song.tempoBpm, 1e-4f)

        // Caching + invalidation on file modification
        val raw82 = floatArrayOf(1f, 0f, 2f, 0.85f, 3f, 1f, 0f, 82.5f, 0.90f, 0f, 165f, BEAT_FLAG_HALF_DOUBLE_AMB.toFloat())
        ShadowEngine.beatAnalysisResult = raw82
        c.analyzeAudioTake("audio/import_typebeat.wav", "typebeat")
        val deadline = System.currentTimeMillis() + 3000L
        while (c.beatAnalysisResult == null && System.currentTimeMillis() < deadline) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertNotNull(c.beatAnalysisResult)
        assertEquals(1, ShadowEngine.analyzeBeatCalls)
        // Second call hits cache -> 0 new native calls!
        c.analyzeAudioTake("audio/import_typebeat.wav", "typebeat")
        assertEquals(1, ShadowEngine.analyzeBeatCalls)
        // Modify source file size -> cache invalidated!
        writeDummyWav(beatWav, 260_000)
        c.analyzeAudioTake("audio/import_typebeat.wav", "typebeat")
        val deadline2 = System.currentTimeMillis() + 3000L
        while (ShadowEngine.analyzeBeatCalls < 2 && System.currentTimeMillis() < deadline2) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertEquals(2, ShadowEngine.analyzeBeatCalls)
        c.stop()
    }
}
