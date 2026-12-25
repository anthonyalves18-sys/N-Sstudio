package org.paw.app.model

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.paw.app.SongController
import org.paw.app.TRANSPORT_STOPPED
import org.paw.app.midi.*
import org.paw.app.snap.ShadowEngine
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [ShadowEngine::class])
class StudioFifteenTest {

    private lateinit var context: Context
    private lateinit var store: ProjectStore

    @Before
    fun setUp() {
        ShadowEngine.reset()
        context = ApplicationProvider.getApplicationContext()
        store = ProjectStore(context)
    }

    private fun newController(name: String = "v15test_${System.nanoTime()}"): SongController {
        val dir = File(context.cacheDir, name).apply {
            deleteRecursively()
            mkdirs()
            File(this, "audio").mkdirs()
        }
        val song = Song(
            name = name,
            tracks = listOf(
                Track(
                    id = 1,
                    name = "Lead Vocal",
                    kind = TRACK_AUDIO,
                    armed = false,
                    clips = listOf(
                        Clip(id = 1, take = "audio/take_vox_1.wav", srcStart = 0L, length = 96000L, start = 0L),
                    ),
                ),
            ),
            nextTrackId = 2,
            nextClipId = 2,
        )
        File(dir, "audio/take_vox_1.wav").writeBytes(ByteArray(4096) { 1 })
        ShadowEngine.takeFrames["take_vox_1.wav"] = 96000L
        store.save(dir, song)
        return SongController(context, store, dir, song).also { it.start() }
    }

    private fun tickFrame(song: Song, tick: Long): Long = (tick * song.framesPerTick).toLong()

    // 1. MPK mini IV port 0 defaults strictly to performance MIDI (never COMBINED),
    // so octave-shifted keys 86, 91, 93, 94, 95 play as musical notes and NEVER hijack transport.
    @Test
    fun performancePortNeverHijacksOctaveShiftedTransportNotes() {
        val c = newController("mpk_port0")
        try {
            val gtrId = c.addInstrumentTrack(PATCH_GLASS_STRUM)
            c.renameTrack(gtrId, "Glass Strum")
            val router = c.midiHost.router

            // Port 0 on generic / MPK mini IV name defaults strictly to MIDI
            assertEquals(AkaiPortRole.MIDI, router.roleForPort("p0", "MPK mini IV Port 1", 0))
            assertEquals(AkaiPortRole.MIDI, router.roleForPort("p0g", "USB Audio Device", 0))
            assertEquals(AkaiPortRole.DAW, router.roleForPort("p1", "MPK mini IV DAW", 1))
            assertEquals(AkaiPortRole.SOFTWARE_CONTROL, router.roleForPort("p3", "MPK mini IV Software Control", 3))

            // Send every default transport note (86=Loop, 91=Stop, 93=Play, 94=Rec, 95=Undo) on performance port 0
            val transportNotes = listOf(86, 91, 93, 94, 95)
            val beforeTrackCount = c.song.tracks.size
            for (note in transportNotes) {
                val msg = ParsedMidiMessage(
                    type = MIDI_EV_NOTE_ON,
                    statusByte = 0x90,
                    channel = 0,
                    data1 = note,
                    data2 = 100,
                    value = 0f,
                    timestampNs = System.nanoTime(),
                    rawBytes = byteArrayOf(0x90.toByte(), note.toByte(), 100),
                )
                val routed = router.route("p0", "MPK mini IV Port 1", 0, msg)
                assertTrue(
                    "Performance port 0 must route note $note as MusicalEvent, not transport (was $routed)",
                    routed is RoutedMidiOutcome.MusicalEvent,
                )
                c.handleMidiOutcome(routed)
            }
            assertEquals("Transport must remain stopped", TRANSPORT_STOPPED, c.status.transport)
            assertFalse("Loop must not toggle from keys", c.song.loopEnabled)
            assertFalse("MIDI recording must not start from keys", c.midiRecording)
            assertEquals("Undo must not trigger from keys", beforeTrackCount, c.song.tracks.size)
            assertTrue("Note 93 should light up liveKeys", 93 in c.liveKeys)

            // Confirmed DAW port DOES trigger transport (Play/Stop = 94 in default binding, Loop = 91, Rec = 95, Undo = 86, Overdub = 93)
            val dawPlayMsg = ParsedMidiMessage(
                type = MIDI_EV_NOTE_ON,
                statusByte = 0x90,
                channel = 0,
                data1 = 94,
                data2 = 127,
                value = 0f,
                timestampNs = System.nanoTime() + 10_000_000L,
                rawBytes = byteArrayOf(0x90.toByte(), 94, 127),
            )
            val dawRouted = router.route("p1", "MPK mini IV DAW", 1, dawPlayMsg)
            assertTrue("Confirmed DAW port triggers TransportTriggered (was $dawRouted)", dawRouted is RoutedMidiOutcome.TransportTriggered)
            assertEquals(TransportAction.PLAY_STOP, (dawRouted as RoutedMidiOutcome.TransportTriggered).action)

            // NoteOff clears live key
            c.sendLiveMidi(gtrId, MIDI_EV_NOTE_OFF, 0, 93, 0, 0f)
            assertFalse("Note 93 clears on NoteOff", 93 in c.liveKeys)
        } finally {
            c.stop()
        }
    }

    // 2. Per-track MIDI channel filter strictly respects channel 10 (no unconditional ch==9 bypass).
    @Test
    fun channelFilterDoesNotLeakChannel10ToChannel1GuitarTrack() {
        val c = newController("ch_filter")
        try {
            val gtrId = c.addInstrumentTrack(PATCH_WALL_OF_GUITARS)
            val gtrCfg = c.song.track(gtrId)!!.instrument!!.copy(midiChannelFilter = 1)
            c.setInstrumentConfig(gtrId, gtrCfg, recordUndo = false)
            val drumId = c.addInstrumentTrack(PATCH_ROOM_KIT)
            val drumCfg = c.song.track(drumId)!!.instrument!!.copy(midiChannelFilter = 10)
            c.setInstrumentConfig(drumId, drumCfg, recordUndo = false)

            // Route ch 10 (zero-indexed 9) hit -> ONLY Room Kit matches, NOT Channel-1 Wall Guitar!
            val ev = RoutedMidiOutcome.MusicalEvent(MIDI_EV_NOTE_ON, 9, 36, 118, 0f, System.nanoTime(), "p0")
            c.handleMidiOutcome(ev)
            assertTrue("Note 36 (pad 0) lights livePads on the ch-10 kit track", 0 in c.livePads)
            assertTrue("Channel 1 guitar track must not show ch 10 pad in liveKeys", c.liveKeys.isEmpty())

            // Clear visuals resets keys & pads cleanly
            c.clearLiveMidiVisuals()
            assertTrue(c.livePads.isEmpty())
            assertTrue(c.liveKeys.isEmpty())
        } finally {
            c.stop()
        }
    }

    // 3. Live recording stream: held chord grows BEFORE Stop, released notes stay visible immediately,
    // Start-on-First-Note starts take with zero lost attack and zero mic arming, and vocal audio clips remain untouched.
    @Test
    fun liveRecordingStreamsGrowingNotesAndStartOnFirstNotePreservesVocals() {
        val c = newController("live_rec")
        try {
            val gtrId = c.addInstrumentTrack(PATCH_GLIDE_GUITAR)
            val voxBefore = c.song.track(1)!!.clips

            // Enable Start-on-First-Note -> armed & waiting, transport NOT started yet, mic NOT armed!
            c.toggleStartOnFirstNote(gtrId)
            assertTrue(c.midiStartOnFirstNote)
            assertFalse(c.midiRecording)
            assertFalse("Vocal track must never be armed by MIDI rec", c.song.track(1)!!.armed)

            // First chord lands -> starts MIDI take immediately with zero lost attack!
            c.seek(0L, updateReturnPoint = false)
            c.sendLiveMidi(gtrId, MIDI_EV_NOTE_ON, 0, 52, 100, 0f)
            c.sendLiveMidi(gtrId, MIDI_EV_NOTE_ON, 0, 59, 96, 0f)
            c.sendLiveMidi(gtrId, MIDI_EV_NOTE_ON, 0, 64, 92, 0f)

            assertFalse("Start-on-First-Note disarms once triggered", c.midiStartOnFirstNote)
            assertTrue("MIDI recording must now be active", c.midiRecording)
            assertFalse("Mic hardware recording must stay false for MIDI-only take", ShadowEngine.recording)

            // Advance playhead while chord is STILL HELD -> liveSnapshot shows growing region BEFORE Stop!
            val halfBarTick = TICKS_PER_QUARTER * 2L
            val snapHeld = c.midiRecorder.liveSnapshot(gtrId, halfBarTick, c.song.beatsPerBar)
            assertNotNull("Live pass snapshot must be non-null during recording", snapHeld)
            assertEquals("All 3 held notes must be active", 3, snapHeld!!.activeNotes.size)
            assertTrue("Live pass regionEndTick grows to cover playhead", snapHeld.regionEndTick >= halfBarTick)
            assertTrue("Active notes started at beat 1 (tick 0)", snapHeld.activeNotes.all { it.startTick == 0L })

            // Release one note while others stay held -> released note moves to completed immediately
            c.seek(tickFrame(c.song, halfBarTick), updateReturnPoint = false)
            c.sendLiveMidi(gtrId, MIDI_EV_NOTE_OFF, 0, 64, 0, 0f)
            val laterTick = TICKS_PER_QUARTER * 3L
            val snapPartial = c.midiRecorder.liveSnapshot(gtrId, laterTick, c.song.beatsPerBar)!!
            assertEquals("Released note stays visible immediately", 1, snapPartial.completedNotes.size)
            assertEquals(64, snapPartial.completedNotes[0].pitch)
            assertEquals("2 notes remain growing", 2, snapPartial.activeNotes.size)

            // Stop -> commits clip and preserves vocal track audio intact
            c.seek(tickFrame(c.song, TICKS_PER_QUARTER * 4L), updateReturnPoint = false)
            c.finishMidiRecordingPass()
            c.clearLiveMidiVisuals()
            assertFalse(c.midiRecording)
            assertTrue("Live keys clear on stop", c.liveKeys.isEmpty())

            val clips = c.song.track(gtrId)!!.midiClips
            assertEquals("Committed 1 MIDI clip", 1, clips.size)
            assertEquals("All 3 notes captured with zero lost attack", 3, clips[0].notes.size)
            assertEquals(setOf(52, 59, 64), clips[0].notes.map { it.pitch }.toSet())
            assertEquals("Vocal track clips must remain completely untouched", voxBefore, c.song.track(1)!!.clips)
        } finally {
            c.stop()
        }
    }

    // 4. Loop overdub commits finished lap separately as its own clip while carrying held notes into lap 2.
    @Test
    fun loopPassWrapCommitsLapSeparatelyAndCarriesHeldNote() {
        val c = newController("loop_wrap")
        try {
            val gtrId = c.addInstrumentTrack(PATCH_GLASS_STRUM)
            val loopEndTick = TICKS_PER_QUARTER * 4L
            c.setLoop(0L, tickFrame(c.song, loopEndTick), enabled = true)

            c.toggleMidiEditorRecord(gtrId)
            c.midiRecorder.recordEvent(gtrId, MIDI_EV_NOTE_ON, 0, 48, 100, 0f, 0L)
            c.midiRecorder.recordEvent(gtrId, MIDI_EV_NOTE_OFF, 0, 48, 0, 0f, 960L)
            // Hold a note right across the loop boundary (starts at beat 3.5, still held at wrap!)
            c.midiRecorder.recordEvent(gtrId, MIDI_EV_NOTE_ON, 0, 60, 105, 0f, 3360L)
            c.midiRecorder.onTickAdvance(3800L, true, 0L, loopEndTick)

            // Wrap from 3800 -> 40 ticks
            val (updatedSong, changed) = c.midiRecorder.commitLoopPassIfWrapped(
                song = c.song,
                currentTick = 40L,
                loopEnabled = true,
                loopStartTick = 0L,
                loopEndTick = loopEndTick,
            )
            assertTrue("Lap 1 must commit on loop wrap", changed)
            val lap1Clips = updatedSong.track(gtrId)!!.midiClips
            assertEquals("Lap 1 produced a committed clip", 1, lap1Clips.size)
            assertEquals("Lap 1 contains both finished and boundary-clipped held note", 2, lap1Clips[0].notes.size)

            // Lap 2 carries held note 60 automatically!
            val snapLap2 = c.midiRecorder.liveSnapshot(gtrId, 960L, 4)!!
            assertEquals("Held note 60 carries cleanly into lap 2", 1, snapLap2.activeNotes.size)
            assertEquals(60, snapLap2.activeNotes[0].pitch)
            assertEquals("Carried note starts at loopStartTick", 0L, snapLap2.activeNotes[0].startTick)
        } finally {
            c.stop()
        }
    }

    // 5. Track deletion: audio, beat, instrument tracks; Master protected; blocked while recording; single Undo restores all.
    @Test
    fun removeTrackDeletesAllKindsProtectsMasterBlocksDuringRecAndUndoesCleanly() {
        val c = newController("delete_track")
        try {
            val gtrId = c.addInstrumentTrack(PATCH_WALL_OF_GUITARS)
            val clip = c.ensureMidiClip(gtrId)!!
            c.addMidiNote(gtrId, clip.id, 52, 0L, 960L, 104)
            val beatId = c.addBeatTrack()

            // Master track is strictly protected
            assertFalse("Master track cannot be deleted", c.removeTrack(MASTER_TRACK_ID))

            // Blocked while MIDI capture is active
            c.toggleMidiEditorRecord(gtrId)
            assertFalse("Delete must be blocked during active MIDI capture", c.removeTrack(gtrId))
            c.finishMidiRecordingPass()

            // Delete populated instrument track -> single undo restores it intact with its MIDI clip & note!
            assertTrue(c.removeTrack(gtrId))
            assertNull("Deleted guitar track should be gone", c.song.track(gtrId))
            assertTrue(c.canUndo)
            c.undo()
            val restored = c.song.track(gtrId)
            assertNotNull("Undo must restore deleted guitar track", restored)
            assertEquals(1, restored!!.midiClips.size)
            assertEquals(52, restored.midiClips[0].notes[0].pitch)

            // Delete beat track and audio track too
            assertTrue(c.removeTrack(beatId))
            assertNull(c.song.track(beatId))
            assertTrue(c.removeTrack(1))
            assertNull(c.song.track(1))
            c.undo()
            assertEquals("Lead Vocal audio clip restored on undo", 1, c.song.track(1)!!.clips.size)
        } finally {
            c.stop()
        }
    }

    // 6. Legacy v0.14.0 28-param guitar project stays on legacy engine automatically until explicitly upgraded (undoable).
    @Test
    fun legacy014GuitarProjectPreservesLegacyEngineAndUpgradesUndoably() {
        val legacyJson = JSONObject().apply {
            put("patchId", PATCH_GLASS_STRUM)
            val arr = org.json.JSONArray()
            repeat(28) { arr.put(0.5) }
            put("params", arr)
        }
        val parsed = requireNotNull(instrumentConfigFromJson(legacyJson))
        assertEquals("Legacy 28-param guitar JSON must auto-select legacy engine (1f)", 1f, parsed.paramValue(INST_GUITAR_ENGINE), 0.001f)
        assertEquals("Legacy params expanded to 36", INST_PARAM_COUNT, parsed.params.size)

        // Fresh v0.15.0 guitar defaults to sampled engine (0f)
        val fresh = InstrumentConfig(patchId = PATCH_GLASS_STRUM)
        assertEquals(0f, fresh.paramValue(INST_GUITAR_ENGINE), 0.001f)

        // Explicit upgrade switches 1f -> 0f and Undo reverts cleanly to 1f
        val c = newController("legacy_upgrade")
        try {
            val gtrId = c.addInstrumentTrack(PATCH_GLASS_STRUM)
            c.setInstrumentParam(gtrId, INST_GUITAR_ENGINE, 1f)
            assertEquals(1f, c.song.track(gtrId)!!.instrument!!.paramValue(INST_GUITAR_ENGINE), 0.001f)

            c.upgradeLegacyGuitarTrack(gtrId)
            assertEquals(0f, c.song.track(gtrId)!!.instrument!!.paramValue(INST_GUITAR_ENGINE), 0.001f)

            c.undo()
            assertEquals(1f, c.song.track(gtrId)!!.instrument!!.paramValue(INST_GUITAR_ENGINE), 0.001f)
        } finally {
            c.stop()
        }
    }

    // 7. Direct note editing (add/edit/delete) stays in exact parity with flattenMidiSequence & SMF export.
    @Test
    fun directNoteEditingMatchesFlattenedSequenceAndSmfExport() {
        val c = newController("note_parity")
        try {
            val gtrId = c.addInstrumentTrack(PATCH_GLASS_STRUM)
            val clip = c.ensureMidiClip(gtrId)!!
            val n1 = c.addMidiNote(gtrId, clip.id, 60, 0L, 480L, 96)
            val n2 = c.addMidiNote(gtrId, clip.id, 64, 480L, 480L, 110)

            // Move & resize n2 via editMidiNote
            c.editMidiNote(gtrId, clip.id, n2, pitch = 67, startTick = 960L, lengthTicks = 960L, velocity = 120)
            val track = c.song.track(gtrId)!!
            val edited = track.midiClips[0].notes.find { it.id == n2 }!!
            assertEquals(67, edited.pitch)
            assertEquals(960L, edited.startTick)
            assertEquals(960L, edited.lengthTicks)
            assertEquals(120, edited.velocity)

            // Delete n1 and verify flattened playback sequence + SMF export contain only n2 (pitch 67)
            c.deleteMidiNote(gtrId, clip.id, n1)
            val updated = c.song.track(gtrId)!!
            val flat = updated.flattenMidiSequence(c.song)
            val noteOnIndices = flat.types.indices.filter { flat.types[it] == MIDI_EV_NOTE_ON }
            assertEquals(1, noteOnIndices.size)
            assertEquals(67, flat.data1[noteOnIndices[0]])
            assertEquals(120, flat.data2[noteOnIndices[0]])

            val smfBytes = SmfCodec.exportSongToSmf(
                tracks = listOf(updated.name to updated.midiClips),
                tempoBpm = c.song.tempoBpm,
                beatsPerBar = c.song.beatsPerBar,
                beatUnit = c.song.beatUnit,
            )
            val reimported = SmfCodec.importSmf(smfBytes, c.song.tempoBpm)
            val pitches = reimported.tracks.flatMap { it.clip.notes }.map { it.pitch }
            assertEquals(listOf(67), pitches)
        } finally {
            c.stop()
        }
    }

    // 8. One-key chord expansion (power, maj, min, sus2, maj7 + inversions)
    @Test
    fun oneKeyChordExpansionBuildsValidVoicings() {
        // Four-voice voicings from CHORD_INTERVALS, sorted, clamped to 36..86.
        assertEquals(listOf(52, 59, 64, 66), expandOneKeyChord(52, 1, 0)) // sus2/add9
        assertEquals(listOf(52, 59, 63, 66), expandOneKeyChord(52, 2, 0)) // maj9
        assertEquals(listOf(52, 55, 59, 66), expandOneKeyChord(52, 3, 0)) // min9
        assertEquals(listOf(52, 59, 64, 71), expandOneKeyChord(52, 4, 0)) // power
        assertEquals(listOf(52, 57, 59, 64), expandOneKeyChord(52, 5, 0)) // sus4
        assertEquals(listOf(59, 63, 64, 66), expandOneKeyChord(52, 2, 1)) // maj9, 1st inversion lifts the root
        // Shape 0 = auto: derived from the root note (52 % 4 == 0 -> shape 1 voicing).
        assertEquals(expandOneKeyChord(52, 1, 0), expandOneKeyChord(52, 0, 0))
        // Always 4 voices, within the playable window.
        for (root in 0..127) for (shape in 0..5) for (inv in 0..2) {
            val v = expandOneKeyChord(root, shape, inv)
            assertEquals(4, v.size)
            assertTrue(v.all { it in 36..86 })
            assertEquals(v.sorted(), v)
        }
    }
}
