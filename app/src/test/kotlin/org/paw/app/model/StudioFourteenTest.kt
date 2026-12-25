package org.paw.app.model

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.paw.app.SongController
import org.paw.app.midi.*
import org.paw.app.snap.ShadowEngine
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [ShadowEngine::class])
class StudioFourteenTest {

    private lateinit var context: Context
    private lateinit var store: ProjectStore

    @Before
    fun setUp() {
        ShadowEngine.reset()
        context = ApplicationProvider.getApplicationContext()
        store = ProjectStore(context)
    }

    private fun newController(name: String = "v14test_${System.nanoTime()}"): SongController {
        val dir = File(context.cacheDir, name).apply { deleteRecursively(); mkdirs(); File(this, "audio").mkdirs() }
        val song = Song(
            name = name,
            tracks = listOf(
                Track(
                    id = 1,
                    name = "Lead Vocal",
                    kind = TRACK_AUDIO,
                    armed = false,
                    clips = listOf(Clip(id = 1, take = "audio/take_vox_1.wav", srcStart = 0L, length = 96000L, start = 0L)),
                ),
            ),
            nextTrackId = 2,
            nextClipId = 2,
        )
        // Create real dummy WAV file so cleanup/reclamation tests verify disk persistence!
        File(dir, "audio/take_vox_1.wav").writeBytes(ByteArray(4096) { 1 })
        ShadowEngine.takeFrames["take_vox_1.wav"] = 96000L
        store.save(dir, song)
        return SongController(context, store, dir, song).also { it.start() }
    }

    // 1. Fragmented MIDI byte stream: splits, offsets, running status, interleaved RT clock, vel-0 NoteOff, SysEx skip, malformed bytes
    @Test
    fun midiStreamParserHandlesFragmentationRunningStatusRealtimeAndSysEx() {
        var fakeNs = 1_000_000L
        val parser = MidiStreamParser(clockNs = { fakeNs += 1000L; fakeNs })
        val out = mutableListOf<ParsedMidiMessage>()

        // Packet 1: Stray malformed data byte + SysEx containing interleaved 0xF8 clock + split NoteOn status+pitch
        val pkt1 = byteArrayOf(
            0x44, // stray data byte -> malformed
            0xF0.toByte(), 0x7E, 0x01, 0xF8.toByte(), 0x02, 0xF7.toByte(), // SysEx with interleaved clock
            0x90.toByte(), 60, // NoteOn ch1 C4 (velocity arrives in next packet!)
        )
        parser.feed(pkt1, 0, pkt1.size, 0L) { out += it }

        // Packet 2 with non-zero offset: velocity of NoteOn + running status NoteOn + interleaved Stop + vel-0 NoteOff
        val pkt2 = byteArrayOf(
            0x00, 0x00, // padding before offset=2
            100,        // velocity for C4
            64, 96,     // running status NoteOn E4 vel 96
            0xFC.toByte(), // interleaved RT Stop
            60, 0,      // running status NoteOn C4 vel 0 -> normalized to NoteOff!
            64, 0,      // running status NoteOff E4
        )
        parser.feed(pkt2, 2, pkt2.size - 2, 0L) { out += it }

        assertEquals(1L, parser.malformedCount)
        assertEquals(1L, parser.sysExCount)
        assertEquals(6, out.size)
        assertEquals(MidiRealTimeKind.CLOCK, out[0].realTime)
        assertEquals(MIDI_EV_NOTE_ON, out[1].type)
        assertEquals(60, out[1].data1)
        assertEquals(100, out[1].data2)
        assertEquals(MIDI_EV_NOTE_ON, out[2].type)
        assertEquals(64, out[2].data1)
        assertEquals(MidiRealTimeKind.STOP, out[3].realTime)
        assertEquals(MIDI_EV_NOTE_OFF, out[4].type)
        assertEquals(60, out[4].data1)
        assertEquals(MIDI_EV_NOTE_OFF, out[5].type)
        assertEquals(64, out[5].data1)
    }

    // 2. Multi-port dedup drops cross-port mirrors <= 3ms WITHOUT dropping same-port chords/flams/repeats
    @Test
    fun mirroredPortDedupPreservesSamePortUnisonsAndRepeats() {
        val router = MpkControlRouter()
        val noteOn = ParsedMidiMessage(MIDI_EV_NOTE_ON, 0x90, 0, 60, 100, 100f / 127f, 10_000_000L, byteArrayOf(0x90.toByte(), 60, 100))
        val mirrorOtherPort = noteOn.copy(timestampNs = 11_000_000L) // +1 ms on another port -> DEDUP
        val rapidRepeatSamePort = noteOn.copy(timestampNs = 11_500_000L) // +1.5 ms on SAME port -> KEEP!

        val r1 = router.route("in:1:0", "MPK MIDI", 0, noteOn)
        val r2 = router.route("in:1:1", "MPK DAW", 1, mirrorOtherPort)
        val r3 = router.route("in:1:0", "MPK MIDI", 0, rapidRepeatSamePort)

        assertTrue(r1 is RoutedMidiOutcome.MusicalEvent)
        assertTrue(r2 is RoutedMidiOutcome.Ignored)
        assertTrue(r3 is RoutedMidiOutcome.MusicalEvent)
    }

    // 3. Transport nOff (single NoteOn) & wOff (NoteOn + NoteOff) fire strictly once per press and never enter musical stream
    @Test
    fun transportButtonsHandleNoffAndWoffWithoutLeakingIntoMusic() {
        val router = MpkControlRouter()
        // Play/Stop on Note 94 (Software Control port 3)
        val press1 = ParsedMidiMessage(MIDI_EV_NOTE_ON, 0x90, 0, 94, 127, 1f, 1_000_000L, byteArrayOf(0x90.toByte(), 94, 127))
        val release1 = ParsedMidiMessage(MIDI_EV_NOTE_OFF, 0x80, 0, 94, 0, 0f, 2_000_000L, byteArrayOf(0x80.toByte(), 94, 0))
        val press2 = press1.copy(timestampNs = 5_000_000L)

        // wOff mode: press -> trigger, release -> ignored
        val out1 = router.route("in:1:3", "Software Control", 3, press1)
        val outRel = router.route("in:1:3", "Software Control", 3, release1)
        // nOff mode: consecutive NoteOn without NoteOff -> triggers cleanly
        val out2 = router.route("in:1:3", "Software Control", 3, press2)

        assertEquals(RoutedMidiOutcome.TransportTriggered(TransportAction.PLAY_STOP), out1)
        assertTrue(outRel is RoutedMidiOutcome.Ignored)
        assertEquals(RoutedMidiOutcome.TransportTriggered(TransportAction.PLAY_STOP), out2)
    }

    // 4. Absolute soft-takeover prevents parameter jumps across pages; Relative 2's Comp/BinOffset/SignBit calibrate accurately
    @Test
    fun knobSoftTakeoverAndRelativeEncodersWorkWithoutJumps() {
        val router = MpkControlRouter()
        router.setPage(HardwarePage.SHOEGAZE, FloatArray(8) { 0.80f })
        // Initial knob move far away at 0.20 (CC20 = 25) -> NOT caught on first jump after page sync
        val ccLow = ParsedMidiMessage(MIDI_EV_CC, 0xB0, 0, 20, 25, 25f / 127f, 1_000_000L, byteArrayOf(0xB0.toByte(), 20, 25))
        router.route("in:1:0", "MIDI", 0, ccLow) // seeds hardware pos
        // Switch page so target is 0.80 while hardware is at ~0.20 -> pickup required!
        router.setPage(HardwarePage.MIX, FloatArray(8) { 0.80f })
        val notYet = router.route("in:1:0", "MIDI", 0, ccLow.copy(data2 = 40, timestampNs = 5_000_000L)) as RoutedMidiOutcome.KnobMoved
        assertFalse(notYet.caught)
        assertEquals(0.80f, notYet.normValue, 0.01f)
        // Crossing target (CC20 = 104 -> ~0.82) catches cleanly!
        val caught = router.route("in:1:0", "MIDI", 0, ccLow.copy(data2 = 104, timestampNs = 10_000_000L)) as RoutedMidiOutcome.KnobMoved
        assertTrue(caught.caught)

        // Relative 2's Complement (+2 step = 2, -2 step = 126)
        router.profile = router.profile.copy(knobs = router.profile.knobs.map { it.copy(mode = KnobMode.RELATIVE_TWOS_COMP, sensitivity = 0.05f, acceleration = 0f) })
        router.syncTargets(FloatArray(8) { 0.50f }, requirePickup = false)
        val inc = router.route("in:1:0", "MIDI", 0, ccLow.copy(data2 = 2, timestampNs = 20_000_000L)) as RoutedMidiOutcome.KnobMoved
        assertTrue(inc.normValue > 0.55f)
        val dec = router.route("in:1:0", "MIDI", 0, ccLow.copy(data2 = 126, timestampNs = 30_000_000L)) as RoutedMidiOutcome.KnobMoved
        assertEquals(0.50f, dec.normValue, 0.02f)
    }

    // 5. Learn suppresses commands, persists mapping JSON, detects conflicts, and exports sanitized trace
    @Test
    fun learnSuppressesCommandsPersistsProfileAndDetectsConflicts() {
        val router = MpkControlRouter()
        router.learnTarget = MidiLearnTarget.Knob(0)
        val cc74 = ParsedMidiMessage(MIDI_EV_CC, 0xB0, 0, 74, 64, 0.5f, 1_000_000L, byteArrayOf(0xB0.toByte(), 74, 64))
        val learned = router.route("in:1:0", "MIDI", 0, cc74)
        assertTrue(learned is RoutedMidiOutcome.Learned)
        assertEquals(74, router.profile.knobs[0].cc)

        // JSON round-trip persistence
        val reloaded = MidiMappingProfile.fromJson(router.profile.toJson())
        assertEquals(74, reloaded.knobs[0].cc)

        // Conflict detection when two knobs map to same CC
        val conflicting = reloaded.copy(knobs = reloaded.knobs.map { if (it.slot == 1) it.copy(cc = 74, channel = 0) else it })
        assertTrue(conflicting.detectConflicts().isNotEmpty())

        // Sanitized trace JSON contains recorded monitor events
        val traceJson = JSONObject(router.exportSanitizedTraceJson())
        assertTrue(traceJson.getJSONArray("events").length() >= 1)
    }

    // 6. Opening demo workflow: Loop Overdub 2 passes, 1-pass Undo, MIDI never arms mic or deletes vocals, hot unplug Panic
    @Test
    fun loopOverdubSinglePassUndoNeverTouchesVocalsAndHotUnplugReleasesNotes() {
        val c = newController()
        try {
            val instId = c.addInstrumentTrack(PATCH_GLIDE_GUITAR)
            // Verify MIDI track never armed the vocal audio track!
            assertFalse(c.song.track(1)!!.armed)
            assertEquals(1, c.song.track(1)!!.clips.size)

            // Enable 4-bar loop and start MIDI-only Overdub recording
            c.setLoopRegion(0L, Math.round(c.song.framesPerBar * 4))
            c.toggleOverdubRecord()
            assertTrue(c.midiRecording)
            assertFalse(c.status.recording) // Mic audio recording NOT started!

            // Pass 1 via simulated USB MIDI bytes (chord C4 + G4)
            ShadowEngine.playheadFrame = 0L
            c.midiHost.injectSimulatedBytes("in:1:0", "MPK MIDI", 0, byteArrayOf(0x90.toByte(), 60, 100, 0x90.toByte(), 67, 98))
            ShadowEngine.playheadFrame = 24000L
            c.midiHost.injectSimulatedBytes("in:1:0", "MPK MIDI", 0, byteArrayOf(0x80.toByte(), 60, 0, 0x80.toByte(), 67, 0))
            c.finishMidiRecordingPass()

            val pass1Notes = c.song.track(instId)!!.midiClips.flatMap { it.notes }
            assertEquals(2, pass1Notes.size)

            // Pass 2 Overdub adds B4 without erasing Pass 1 or touching Lead Vocal
            c.toggleOverdubRecord()
            ShadowEngine.playheadFrame = 24000L
            c.midiHost.injectSimulatedBytes("in:1:0", "MPK MIDI", 0, byteArrayOf(0x90.toByte(), 71, 104))
            ShadowEngine.playheadFrame = 48000L
            c.midiHost.injectSimulatedBytes("in:1:0", "MPK MIDI", 0, byteArrayOf(0x80.toByte(), 71, 0))
            c.finishMidiRecordingPass()

            assertEquals(3, c.song.track(instId)!!.midiClips.flatMap { it.notes }.size)

            // Single Undo removes ONLY Pass 2!
            c.undo()
            assertEquals(2, c.song.track(instId)!!.midiClips.flatMap { it.notes }.size)
            assertEquals(1, c.song.track(1)!!.clips.size)

            // Hot unplug releases notes safely via Panic
            val beforePanics = ShadowEngine.panicCount
            c.midiHost.simulateHotDisconnect("Akai MPK mini IV")
            assertEquals(beforePanics + 1, ShadowEngine.panicCount)
        } finally {
            c.stop()
        }
    }

    // 7. Sample retention protection: vocal clip assigned to Vocal Haze & Reversed Pad B7 survives timeline deletion & reclaim!
    @Test
    fun assignedVocalSliceSurvivesTimelineDeleteAndReclaimCleanup() {
        val c = newController()
        try {
            val instId = c.addInstrumentTrack(PATCH_GLASS_STRUM)
            assertTrue(c.assignClipToPad(srcTrackId = 1, clipId = 1, destTrackId = instId, padSlot = 14, reverse = true))
            assertTrue(c.assignClipToVocalHaze(srcTrackId = 1, clipId = 1, destTrackId = instId))

            // Delete the vocal clip from Track 1 and flush project + trigger recording cleanup!
            c.deleteClip(1, 1)
            assertTrue(c.flushProject())
            val deleted = c.reclaimUnreferencedRecordings(c.song, keepUndoHistory = false)
            assertEquals(0, deleted)
            assertTrue(File(c.projectDir, "audio/take_vox_1.wav").exists())

            // Reload from disk with MPK unplugged: instrument config, reverse pad, and MIDI survive!
            val reloaded = store.load(c.projectDir)
            assertNotNull(reloaded)
            val inst = reloaded!!.track(instId)!!.instrument!!
            assertEquals("audio/take_vox_1.wav", inst.chromaticSample?.take)
            assertEquals(true, inst.padSamples[14]?.reverse)
        } finally {
            c.stop()
        }
    }

    // 8. Piano Roll nondestructive quantize preserves strum offsets + Retrospective MIDI Keep Last Phrase
    @Test
    fun pianoRollQuantizePreservesStrumOffsetsAndRetrospectiveKeepWorks() {
        val c = newController()
        try {
            val instId = c.addInstrumentTrack(PATCH_GLASS_STRUM)
            val clip = c.ensureMidiClip(instId)!!
            // Strummed chord slightly late: 255, 275, 295 ticks (20-tick strum spread)
            c.addMidiNote(instId, clip.id, 52, 255L, 480L, 100)
            c.addMidiNote(instId, clip.id, 59, 275L, 480L, 98)
            c.addMidiNote(instId, clip.id, 64, 295L, 480L, 95)

            c.setMidiClipQuantize(instId, clip.id, MidiQuantize(gridTicks = 240, strength = 1.0f, preserveStrums = true))
            val eff = c.song.track(instId)!!.midiClips.first().effectiveNotes().sortedBy { it.startTick }
            // Anchor snaps 255 -> 240 (-15), and companion strum notes keep exact 20-tick spacing (260, 280)!
            assertEquals(240L, eff[0].startTick)
            assertEquals(260L, eff[1].startTick)
            assertEquals(280L, eff[2].startTick)

            // Retrospective capture while playing (not recording)
            ShadowEngine.transport = 1
            c.playPause() // sync status
            ShadowEngine.transport = 1
            c.retrospective.clear()
            c.retrospective.push(instId, 0L, MIDI_EV_NOTE_ON, 0, 60, 100, 100f / 127f, 15360L)
            c.retrospective.push(instId, 480L, MIDI_EV_NOTE_OFF, 0, 60, 0, 0f, 15360L)
            assertTrue(c.keepLastPhrase(instId))
            assertEquals(2, c.song.track(instId)!!.midiClips.size)
        } finally {
            c.stop()
        }
    }

    // 9. SMF Type 0 & Type 1 round-trip preserving tempo, channels, CC, bend, and tempo conflict warning
    @Test
    fun smfType0AndType1RoundTripWithWarnings() {
        val clip1 = MidiClip(
            id = 1,
            name = "Glide Gtr",
            startTick = 0L,
            lengthTicks = 3840L,
            notes = listOf(MidiNote(1, 52, 0L, 960L, 105, 0), MidiNote(2, 59, 480L, 960L, 95, 0)),
            cc = listOf(MidiCc(240L, 1, 90, 0), MidiCc(480L, 64, 127, 0)),
            bends = listOf(MidiBend(300L, -0.5f, 0)),
        )
        val clip2 = MidiClip(
            id = 2,
            name = "Room Kit",
            startTick = 0L,
            lengthTicks = 3840L,
            notes = listOf(MidiNote(1, 36, 0L, 240L, 120, 9)),
        )
        val smf1 = SmfCodec.exportSongToSmf(listOf("Glide Gtr" to listOf(clip1), "Room Kit" to listOf(clip2)), tempoBpm = 132f, type0 = false)
        val res1 = SmfCodec.importSmf(smf1, projectTempoBpm = 120f)
        assertEquals(1, res1.format)
        assertEquals(2, res1.tracks.size)
        assertEquals(132f, res1.tempoBpm!!, 0.2f)
        assertEquals(2, res1.tracks[0].clip.notes.size)
        assertEquals(2, res1.tracks[0].clip.cc.size)
        assertEquals(1, res1.tracks[0].clip.bends.size)
        assertEquals(9, res1.tracks[1].channelHint)
        // Tempo conflict warning surfaced cleanly
        assertTrue(res1.warnings.any { "differs from project tempo" in it })

        val smf0 = SmfCodec.exportSongToSmf(listOf("Single" to listOf(clip1)), tempoBpm = 120f, type0 = true)
        val res0 = SmfCodec.importSmf(smf0, projectTempoBpm = 120f)
        assertEquals(0, res0.format)
        assertEquals(1, res0.tracks.size)
        assertTrue(res0.warnings.isEmpty())
    }

    // 10. MIDI Clock external sync & automatic internal fallback on clock loss
    @Test
    fun midiClockTracksExternalTempoAndRecoversOnClockLoss() {
        var now = 1_000_000_000L
        var lastBpm = 0f
        var lost = false
        val clock = MidiClockEngine(
            sendRaw = {},
            onExternalTempo = { lastBpm = it },
            onClockLost = { lost = true },
            nowNs = { now },
        )
        try {
            clock.mode = MidiClockMode.RECEIVE_EXT
            // 120 BPM = 24 pulses per 0.5 s = 20_833_333 ns per pulse
            repeat(30) {
                clock.onIncomingRealTime(MidiRealTimeKind.CLOCK, now)
                now += 20_833_333L
            }
            assertTrue(clock.externalLocked)
            assertEquals(120f, lastBpm, 1.0f)

            // Stall clock > 1.2s -> automatic recovery to internal clock!
            now += 1_500_000_000L
            clock.checkClockHealth()
            assertTrue(lost)
            assertFalse(clock.externalLocked)
        } finally {
            clock.shutdown()
        }
    }

    // 11. Backward compatibility: v0.12/v0.13 audio-only JSON loads cleanly with null instrument & empty midiClips
    @Test
    fun legacyAudioOnlyProjectMigratesCleanly() {
        val legacyJson = JSONObject(
            """
            {
              "version": 1,
              "name": "Legacy 0.13 Song",
              "sampleRate": 48000,
              "tracks": [
                {
                  "id": 1, "name": "Vox", "gain": 1.0, "pan": 0.0,
                  "mute": false, "solo": false, "armed": false,
                  "inputMode": 1, "clips": [], "effects": []
                }
              ],
              "master": {
                "id": -1, "name": "Master", "gain": 1.0, "pan": 0.0,
                "mute": false, "solo": false, "armed": false,
                "inputMode": 0, "clips": [], "effects": []
              },
              "nextTrackId": 2, "nextClipId": 1
            }
            """.trimIndent(),
        )
        val song = songFromJson(legacyJson)
        assertEquals("Legacy 0.13 Song", song.name)
        assertEquals(TRACK_AUDIO, song.tracks[0].kind)
        assertNull(song.tracks[0].instrument)
        assertTrue(song.tracks[0].midiClips.isEmpty())
    }
}
