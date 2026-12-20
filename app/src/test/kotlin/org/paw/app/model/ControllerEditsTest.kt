package org.paw.app.model

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.paw.app.SongController
import org.paw.app.ui.SongUi
import org.paw.app.ui.tapTrack
import org.paw.app.ui.tapLane
import org.paw.app.snap.ShadowEngine
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

// Drives the controller against the shadow engine, for the edit rules that
// live there rather than in the model: what undo covers, arming across
// devices, and the pattern and take operations.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ShadowEngine::class])
class ControllerEditsTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var c: SongController
    private val duo = InputDevice.Usb("M-Track Duo")

    private fun song() = Song(
        name = "Edits",
        tracks = listOf(
            Track(id = 1, name = "Guitar", inputDevice = duo, inputMode = INPUT_CH1),
            Track(id = 2, name = "Vox", inputDevice = duo, inputMode = INPUT_CH2),
            Track(id = 3, name = "Room", inputDevice = InputDevice.Mic, inputMode = INPUT_CH1),
            Track(
                id = 4, name = "Beats 1", kind = TRACK_BEAT, inputDevice = InputDevice.None, inputMode = INPUT_NONE,
                samples = listOf(Sample(1, "Kick", "audio/k.wav", 0, 4800)),
                clips = listOf(Clip(id = 1, take = "", srcStart = 0, length = 96000, start = 0, pattern = 1)),
            ),
            Track(id = 5, name = "Beats 2", kind = TRACK_BEAT, inputDevice = InputDevice.None, inputMode = INPUT_NONE),
        ),
        patterns = listOf(Pattern(id = 1, name = "Groove", track = 4, hits = listOf(Hit(1, 0)))),
        nextTrackId = 6, nextClipId = 2, nextPatternId = 2, nextSampleId = 2,
        tempoBpm = 120f,
    )

    @Before
    fun setUp() {
        ShadowEngine.reset()
        val store = ProjectStore(context)
        val dir = store.dirFor("Edits")
        dir.deleteRecursively()
        store.save(dir, song())
        c = SongController(context, store, dir, song())
        c.inputOptions = listOf(InputOption(duo, "M-Track Duo"), InputOption(InputDevice.Mic, "Phone mic"))
        c.start()
        c.openStreams(7, 8, duo, "usb:M-Track Duo")
    }

    @After
    fun tearDown() = c.stop()

    @Test fun restoreVersionIsOneUndoTransaction() {
        val before = c.song
        val after = before.withTrack(before.track(2)!!.copy(gain=.74f,pan=.44f))
        c.approve(before,after)
        assertEquals(after,c.song)
        c.undo()
        assertEquals(before,c.song)
        c.redo()
        assertEquals(after,c.song)
    }

    @Test fun automationUndoAndGainCopies() {
        val key = AutoLane(AUTO_GAIN)
        val active = key.copy(points = listOf(AutoPoint(100, .2f, Curve.Smooth)))
        c.writeLane(2, key, active)
        c.writeLane(2, key, active.copy(bypass = true))
        assertTrue(c.song.track(2)!!.renderLanes().isEmpty())
        c.writeLane(2, key, null)
        assertTrue(c.song.track(2)!!.automation.isEmpty())
        c.undo()
        c.undo()
        assertEquals(active, c.song.track(2)!!.renderLanes().single())
        c.redo()
        assertTrue(c.song.track(2)!!.automation.single().bypass)
        val clip = Clip(90,"v.wav",400,48000,0).gainRegion(19000,25000,-5f)
        c.updateTrack(2) { it.copy(clips=listOf(clip)) }
        c.gainEdit(2,clip.copy(gainDb=-2f))
        c.splitClip(2,90,22000)
        c.duplicateClip(2,90)
        val parts = c.song.track(2)!!.clips
        assertEquals(3,parts.size)
        assertTrue(parts.all { it.gainDb == -2f && it.gainRanges == clip.gainRanges })
        c.gainEdit(2, parts.last().copy(gainDb=4f))
        assertEquals(-2f,c.song.track(2)!!.clips.first().gainDb)
        c.undo()
        assertEquals(parts,c.song.track(2)!!.clips)
        c.redo()
        assertEquals(4f,c.song.track(2)!!.clips.last().gainDb)
    }

    @Test fun curvesAndCompatibility() {
        val linear = AutoLane(AUTO_FX_PARAM,0,0,listOf(AutoPoint(0,0f),AutoPoint(100,1f)))
        fun curve(mode: Curve) = linear.insert(listOf(AutoPoint(0,0f,mode)))
        assertEquals(.25f,linear.evaluate(25)!!)
        assertEquals(.15625f,curve(Curve.Smooth).evaluate(25)!!)
        assertEquals(.1192f,curve(Curve.Exponential).evaluate(50)!!,.001f)
        assertEquals(0f,curve(Curve.Hold).evaluate(99)!!)
        for (mode in Curve.entries) {
            val lane = curve(mode)
            val punched = lane.punch(25,60,0f,listOf(AutoPoint(25,.92f,Curve.Hold)))
            val pasted = lane.copy(points=lane.region(8,93,0f))
            for (i in 0L..100L) {
                assertEquals(if (i in 25L..59L) .92f else lane.evaluate(i)!!,punched.evaluate(i)!!,1e-6f)
                if (i in 8L..93L) assertEquals(lane.evaluate(i)!!,pasted.evaluate(i-8)!!,1e-6f)
            }
            assertEquals(punched,autoLaneFromJson(org.json.JSONObject(punched.toJson().toString())))
        }
        val edit = linear.punch(40,60,0f,listOf(AutoPoint(40,.8f,Curve.Hold)))
        assertEquals(.8f,edit.evaluate(59)!!)
        assertEquals(.6f,edit.evaluate(60)!!,.001f)
        assertEquals(.1f,edit.evaluate(10)!!,.001f)
        val moved = edit.move(setOf(39,40), 5) { it }
        assertTrue(moved.points.map { it.frame }.containsAll(listOf(44L,45L)))
        val fx = listOf(Effect("delay",listOf(1f)), Effect("eq",listOf(1f)))
        val clip = Clip(8,"vox.wav",900,4800,300,gainDb=3f).gainRegion(700,1900,-6f)
        assertEquals(-3f,clip.trimmedLeft(600).gainAt(1900))
        val tr = Track(5,"Lead",effects=fx,clips=listOf(clip),automation=listOf(edit.copy(bypass=true)))
        assertEquals(1,tr.remapChain(fx.reversed()).single().slot)
        assertTrue(tr.remapChain(fx.drop(1)).isEmpty())
        assertEquals(1,tr.automation.shiftSlotsOnInsert(0).single().slot)
        assertEquals(1,tr.automation.shiftSlotsOnMove(0,1).single().slot)
        assertTrue(tr.automation.shiftSlotsOnRemove(0).isEmpty())
        val s = Song("Manual",tracks=listOf(tr))
        assertEquals(s,songFromJson(s.toJson()))
        val reset = s.withTrack(tr.copy(automation=listOf(AutoLane(AUTO_PAN))))
        assertEquals(reset,songFromJson(reset.toJson()))
        val legacy = s.toJson()
        val track = legacy.getJSONArray("tracks").getJSONObject(0)
        val old = track.getJSONArray("clips").getJSONObject(0)
        old.remove("gainDb")
        old.remove("gainRanges")
        val lane = track.getJSONArray("automation").getJSONObject(0)
        lane.remove("bypass")
        lane.getJSONArray("points").getJSONObject(2).remove("curve")
        val prev = songFromJson(legacy).tracks.single()
        assertEquals(0f,prev.clips.single().gainDb)
        assertTrue(prev.clips.single().gainRanges.isEmpty())
        assertEquals(Curve.Linear,prev.renderLanes().single().points[2].curve)
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))

    @Test
    fun tapsToggleAndClearWithoutEditingBeatPatterns() {
        val ui = SongUi()
        val before = c.song
        c.tapTrack(ui, 2)
        assertEquals(2, c.selectedTrack)
        c.tapTrack(ui, 2)
        assertNull(c.selectedTrack)
        c.tapLane(ui, 4, 1)
        assertEquals(4 to 1, c.selectedClip)
        assertEquals(4, ui.beatsTrack)
        c.tapLane(ui, 4, 1)
        assertNull(c.selectedClip)
        assertEquals(4, c.selectedTrack)
        c.tapLane(ui, 4, 1)
        c.tapTrack(ui, 2)
        assertNull(c.selectedClip)
        assertEquals(2, c.selectedTrack)
        c.tapLane(ui, 1, null)
        assertNull(c.selectedTrack)
        assertEquals(before, c.song)
        assertFalse(c.canUndo)
    }

    @Test
    fun pasteIsOneUndoStepAndDoesNotFollowSourceChanges() {
        val until = System.currentTimeMillis() + 5000
        while (c.catalog.isEmpty() && System.currentTimeMillis() < until) {
            idle()
            Thread.sleep(10)
        }
        val eq = c.catalog.first { it.id == "builtin:paw_eq3" }
        c.addEffect(1, eq)
        c.beginGesture()
        c.setEffectValue(1, 0, 0, -2.75f)
        c.undo()
        assertEquals(0f, c.song.track(1)!!.effects.single().values.first())
        c.redo()
        c.setEffectState(1, 0, true, 0.3725f)
        c.copyChain(1)
        c.removeEffect(1, 0)
        assertTrue(c.replaceChain(2, c.copiedChain))
        val pasted = c.song.track(2)!!.effects.single()
        assertEquals(-2.75f, pasted.values.first())
        assertEquals(0.3725f, pasted.mix)
        assertTrue(pasted.bypass)
        assertFalse(c.replaceChain(2, listOf(pasted.copy(pluginId = "absent"))))
        assertEquals(pasted, c.song.track(2)!!.effects.single())
        c.undo()
        assertTrue(c.song.track(2)!!.effects.isEmpty())
        c.redo()
        assertEquals(pasted, c.song.track(2)!!.effects.single())
        c.enableTune(1)
        val previous=c.song.track(1)!!.effects.single()
        assertTrue(c.replaceChain(1,c.copiedChain))
        assertEquals(listOf(previous,pasted),c.song.track(1)!!.effects)
        assertTrue(c.song.track(1)!!.followKey)
    }

    @Test
    fun undoLeavesArmMonitorAndLoopSwitchAlone() {
        c.setLoopRegion(0, 96000)
        c.renameTrack(1, "Lead")
        c.setArmed(1, true)
        c.setMonitor(1, true)
        c.setLoopEnabled(false)
        c.undo()
        assertEquals("Guitar", c.song.track(1)!!.name)
        assertTrue(c.song.track(1)!!.armed)
        assertTrue(c.song.track(1)!!.monitor)
        assertFalse(c.song.loopEnabled)
        c.undo()
        assertEquals(0L, c.song.loopEnd)
        assertFalse(c.canUndo)
    }

    @Test
    fun loopRegionRulesHold() {
        c.setLoopRegion(0, 1000)
        assertNotNull(c.message)
        assertFalse(c.canUndo)
        c.setLoopEnabled(true)
        assertFalse(c.song.loopEnabled)
        c.setLoopRegion(48000, 144000)
        assertTrue(c.song.loopEnabled)
        c.clearLoop()
        assertEquals(0L, c.song.loopEnd)
        assertFalse(c.song.loopEnabled)
        c.undo()
        assertEquals(144000L, c.song.loopEnd)
    }

    @Test
    fun aRecordingIsItsOwnUndoStep() {
        c.renameTrack(1, "Lead")
        ShadowEngine.takeFrames["take_x_t1.wav"] = 96000
        ShadowEngine.recordResult = longArrayOf(48000, 0, 1, 1, 1, 96000) to arrayOf("/any/audio/take_x_t1.wav")
        idle()
        val placed = c.song.track(1)!!.clips.single()
        assertEquals("audio/take_x_t1.wav", placed.take)
        assertEquals(placed.start, c.originalStartOf("audio/take_x_t1.wav"))
        c.undo()
        assertTrue(c.song.track(1)!!.clips.isEmpty())
        assertEquals("Lead", c.song.track(1)!!.name)
        // The take still knows where it went.
        assertEquals(placed.start, c.originalStartOf("audio/take_x_t1.wav"))
        c.undo()
        assertEquals("Guitar", c.song.track(1)!!.name)
    }

    @Test
    fun armingAnotherDeviceDisarmsTheOthers() {
        c.setArmed(1, true)
        c.setArmed(2, true)
        assertTrue(c.song.track(1)!!.armed && c.song.track(2)!!.armed)
        assertNull(c.message)
        c.setArmed(3, true)
        assertTrue(c.song.track(3)!!.armed)
        assertFalse(c.song.track(1)!!.armed || c.song.track(2)!!.armed)
        assertEquals("Guitar, Vox disarmed: Room records from the phone mic", c.message)
        assertFalse(c.canUndo)
    }

    @Test
    fun meterDrivesTheClickAndTheBeatGrid() {
        c.setMeter(7, 8)
        assertEquals(7, c.song.beatsPerBar)
        assertEquals(8, c.song.beatUnit)
        assertEquals(240f to 7, ShadowEngine.metronome)
        assertEquals(12000L, c.framesPerBeat)
        c.setTempo(90f)
        assertEquals(180f to 7, ShadowEngine.metronome)
        c.undo()
        assertEquals(120f, c.song.tempoBpm)
        c.undo()
        assertEquals(4, c.song.beatUnit)
        c.setCountIn(4)
        assertEquals(2, c.song.countInBars)
    }

    @Test
    fun patternsBelongToTheirTrack() {
        val id = c.newPattern(5)
        assertTrue(c.song.track(5)!!.clips.isEmpty())
        assertEquals(listOf(id), c.patternsFor(5).map { it.id })
        c.placePatternAt(4, id, 1)
        assertTrue(c.song.track(4)!!.clips.none { it.pattern == id })
        c.placePatternAt(5, id, 2)
        val clip = c.song.track(5)!!.clips.single()
        assertEquals(192000L, clip.start)
        assertEquals(5 to clip.id, c.selectedClip)
        assertEquals(5, c.selectedTrack)
        c.renamePattern(id, "  Fill  ")
        assertEquals("Fill", c.song.pattern(id)!!.name)
    }

    @Test
    fun variationsRepeatsAndDeletes() {
        val variation = c.makeVariation(4, 1)
        assertNotEquals(1, variation)
        assertEquals("Groove 2", c.song.pattern(variation)!!.name)
        assertEquals(4, c.song.pattern(variation)!!.track)
        assertEquals(variation, c.song.track(4)!!.clips.single().pattern)
        val again = c.makeVariation(4, 1)
        assertEquals("Groove 3", c.song.pattern(again)!!.name)

        // The original is free now and can go; a pattern in use cannot.
        assertTrue(c.deletePattern(1))
        val inUse = c.song.track(4)!!.clips.single().pattern!!
        assertFalse(c.deletePattern(inUse))
        assertNotNull(c.message)

        c.setPatternRepeats(4, 1, 3)
        val clip = c.song.track(4)!!.clips.single()
        assertEquals(3 * 96000L, clip.length)
        assertEquals(3, c.patternRepeats(clip))
        assertEquals(1, c.patternRepeats(clip.copy(length = 1000)))
        assertEquals(2, c.patternRepeats(clip.copy(length = 97000)))
        assertEquals(1, c.patternRepeats(clip.copy(length = 96001)))
    }

    @Test
    fun patternLayoutKeepsTheStepLength() {
        c.setPatternLayout(1, 7, 8, 2, 4, listOf(3, 2, 2))
        val p = c.song.pattern(1)!!
        assertEquals(listOf(7, 8, 2, 2), listOf(p.beats, p.unit, p.bars, p.stepsPerBeat))
        assertEquals(listOf(3, 2, 2), p.grouping)
        c.setPatternLayout(1, 5, 8, 1, 2, listOf(4, 4))
        assertEquals(defaultGrouping(5), c.song.pattern(1)!!.grouping)
    }

    @Test
    fun clipsStackInListOrder() {
        ShadowEngine.takeFrames["a.wav"] = 96000
        c.addTakeToTrack(1, "audio/a.wav", 0)
        c.addTakeToTrack(1, "audio/a.wav", 48000)
        c.addTakeToTrack(1, "audio/a.wav", 200000)
        val (first, second, far) = c.song.track(1)!!.clips
        assertEquals(listOf(first), c.clipsUnder(1, second.id))
        assertTrue(c.clipsUnder(1, far.id).isEmpty())
        assertEquals(0L, c.originalStartOf("audio/a.wav"))
        c.bringClipToTop(1, first.id)
        assertEquals(listOf(second, far, first), c.song.track(1)!!.clips)
        assertEquals(listOf(second), c.clipsUnder(1, first.id))
    }

    @Test
    fun samplesGoWhereTheyAreSent() {
        ShadowEngine.takeFrames["a.wav"] = 96000
        c.addTakeToTrack(1, "audio/a.wav", 0)
        val clipId = c.song.track(1)!!.clips.single().id
        val tracksBefore = c.song.tracks.size
        val onNew = c.sampleFromClip(1, clipId, null, "Snare")!!
        assertEquals(tracksBefore + 1, c.song.tracks.size)
        val newTrack = c.song.tracks.last()
        assertEquals(onNew, newTrack.samples.single().id)
        c.undo()
        assertEquals(tracksBefore, c.song.tracks.size)
        val onFive = c.sampleFromClip(1, clipId, 5, "Hat")!!
        c.renameSample(5, onFive, "Closed hat")
        assertEquals("Closed hat", c.song.track(5)!!.samples.single().name)
        assertNull(c.sampleFromClip(1, clipId, 2, "x"))
        assertEquals(4, c.firstBeatTrack())
    }

    @Test
    fun ideasGetUniqueNamesAndOneTrack() {
        val store = ProjectStore(context)
        val a = store.createIdea(duo, armed = true)
        val b = store.createIdea(null, armed = false)
        assertTrue(a.name.startsWith("Idea "))
        assertNotEquals(a.name, b.name)
        assertEquals(a.name, store.load(store.dirFor(a.name))!!.name)
        assertEquals(listOf("Track 1"), a.tracks.map { it.name })
        assertTrue(a.tracks[0].armed)
        assertEquals(duo, a.tracks[0].inputDevice)
        assertFalse(b.tracks[0].armed)
        assertEquals(InputDevice.Mic, b.tracks[0].inputDevice)
        store.dirFor(a.name).deleteRecursively()
        store.dirFor(b.name).deleteRecursively()
    }

    /** Waits for the sampler's own thread to push a bank. */
    private fun awaitBank(): Int {
        val until = System.currentTimeMillis() + 2000
        while (ShadowEngine.bankSize < 0 && System.currentTimeMillis() < until) {
            idle()
            Thread.sleep(10)
        }
        return ShadowEngine.bankSize
    }

    @Test
    fun openingASongLoadsItsKit() {
        assertEquals(1, awaitBank())
    }

    @Test
    fun reopeningAfterStopLoadsTheKitAgain() {
        awaitBank()
        c.stop()
        ShadowEngine.bankSize = -1
        c.start()
        assertEquals(1, awaitBank())
    }

    @Test
    fun placingSkipsPastClipsAlreadyThere() {
        // At 120 bpm in 4/4 a bar is 96000 frames; Groove's clip fills bar 1.
        assertEquals(1, c.freeBarFor(4, 1))
        c.placePattern(4, 1)
        assertEquals(2, c.song.track(4)!!.clips.size)
        assertEquals(96000L, c.song.track(4)!!.clips.last().start)
        assertEquals(2, c.freeBarFor(4, 1))
    }

    @Test
    fun stackedPatternClipsCollapseToOne() {
        val beat = song().track(4)!!
        val stacked = beat.copy(clips = beat.clips + (2..10).map { beat.clips[0].copy(id = it) })
        val cleaned = song().withTrack(stacked).withoutStackedPatterns()
        assertEquals(1, cleaned.track(4)!!.clips.size)
        // A clip of the same pattern somewhere else stays.
        val moved = beat.copy(clips = beat.clips + beat.clips[0].copy(id = 2, start = 96000))
        assertEquals(2, song().withTrack(moved).withoutStackedPatterns().track(4)!!.clips.size)
    }
    @Test fun dedicatedTuneIsExplicitLinkedAndUndoable() {
        val original=c.song
        c.enableTune(4)
        assertEquals(original,c.song)
        c.enableTune(1)
        c.enableTune(1)
        c.enableTune(2)
        c.setHarmony(1,true,7,2)
        assertEquals(listOf(7f,2f),c.song.track(2)!!.effects.single().values.take(2))
        c.setHarmony(2,false)
        c.setHarmony(1,true,5,1)
        assertEquals(listOf(7f,2f),c.song.track(2)!!.effects.single().values.take(2))
        val region=PitchRegion("audio/vocal.wav",0,48000,57f)
        c.editPitch(2,listOf(region))
        c.undo()
        assertTrue(c.song.track(2)!!.pitchRegions.isEmpty())
        c.redo()
        assertEquals(region,c.song.track(2)!!.pitchRegions.single())
    }

    @Test fun audioClipDeselectionClearsFocus() {
        val ui=SongUi()
        c.tapLane(ui,2,9)
        c.tapLane(ui,2,9)
        assertNull(c.selectedTrack)
        assertNull(c.selectedClip)
    }

    @Test fun saveAsCopiesRecordingsAndRefusesOverwrite() {
        val store=ProjectStore(context,java.io.File(context.cacheDir,"copy-test"))
        store.root.deleteRecursively()
        val src=store.dirFor("Original")
        val audio=store.audioDir(src).resolve("k.wav")
        audio.writeBytes(byteArrayOf(1,2,3))
        store.save(src,song().copy(name="Original"))
        val copy=store.saveAs(src,store.load(src)!!,"Copy")
        audio.writeBytes(byteArrayOf(4))
        assertEquals("Copy",store.load(copy)?.name)
        assertEquals("Original",store.load(src)?.name)
        assertTrue(store.audioDir(copy).resolve("k.wav").readBytes().contentEquals(byteArrayOf(1,2,3)))
        assertTrue(runCatching {store.saveAs(src,song(),"Copy")}.isFailure)
        assertTrue(runCatching {store.saveAs(src,song(),"Original")}.isFailure)
        store.root.deleteRecursively()
    }
    @Test fun engineerRecallUsesSingleUndoAndLeavesRecordingSettings() {
        val until=System.currentTimeMillis()+5000
        while(c.catalog.isEmpty() && System.currentTimeMillis()<until) {idle();Thread.sleep(10)}
        val original=c.song
        val eq=c.catalog.first {it.id=="builtin:paw_eq3"}
        val track=original.track(1)!!.copy(gain=.78f,pan=.35f,armed=true,
            effects=listOf(Effect(eq.id,eq.ports.map {it.def})))
        val next=original.withTrack(track).copy(master=original.master.copy(gain=.86f))
        val version=org.paw.app.Version("Trial",next,c.projectDir,org.paw.app.Reading(-16.0,.8,0L,"{}"))
        c.recall(version)
        assertFalse(c.song.track(1)!!.armed)
        assertEquals(eq.id,c.song.track(1)!!.effects.single().pluginId)
        assertEquals(.86f,c.song.master.gain)
        c.undo()
        assertEquals(original,c.song)
        c.redo()
        assertEquals(.78f,c.song.track(1)!!.gain)
        assertEquals(.86f,c.song.master.gain)
        val current=c.song
        val invalid=next.withTrack(track.copy(clips=listOf(Clip(888,"unknown.wav",0,4800,0))))
        assertTrue(runCatching { c.recall(version.copy(song=invalid)) }.isFailure)
        assertEquals(current,c.song)
    }

    @Test fun isolateAndUndoPhrase() {
        val clip=Clip(2,"audio/v.wav",24000,96000,48000,200,300)
        val edits=listOf(PitchRegion(clip.take,44000,84000,57.25f))
        val lanes=listOf(AutoLane(AUTO_GAIN,points=listOf(AutoPoint(60000,.7f))))
        c.updateTrack(2) {it.copy(clips=listOf(clip),automation=lanes,pitchRegions=edits)}
        val before=c.song.copy(nextClipId=3)
        val r=org.paw.app.Advice(2,2,org.paw.app.Span(72000,96000),2,"Separate","Slice")
        val after=org.paw.app.isolate(before,r)
        val lane=after.tracks.last()
        assertEquals(48000L,lane.clips.single().srcStart)
        assertEquals(72000L,lane.clips.single().start)
        assertEquals(clip.take,lane.clips.single().take)
        assertEquals(edits,lane.pitchRegions)
        assertEquals(lanes,lane.automation)
        assertEquals(200L,after.track(2)!!.clips.first().fadeIn)
        assertEquals(300L,after.track(2)!!.clips.last().fadeOut)
        assertTrue(runCatching {org.paw.app.isolate(before,r.copy(span=org.paw.app.Span(48010,96000)))}.isFailure)
        val original=c.song
        c.approve(original,after)
        c.undo()
        assertEquals(original,c.song)
        c.redo()
        assertEquals(lane,c.song.tracks.last())
    }

}
