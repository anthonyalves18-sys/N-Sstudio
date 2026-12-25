package org.paw.app.model

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.paw.app.midi.*
import org.paw.app.sounds.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.paw.app.snap.ShadowEngine
import org.paw.app.SongController
import androidx.test.core.app.ApplicationProvider
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [ShadowEngine::class])
class StudioSixteenTest {
    private val router = MpkControlRouter()
    private var tick = 0L
    private fun event(n: Int, cc: Boolean = false, release: Boolean = false, port: String = "DAW"): RoutedMidiOutcome {
        tick += 10000000L
        val type = if (cc) MIDI_EV_CC else if (release) MIDI_EV_NOTE_OFF else MIDI_EV_NOTE_ON
        return router.route(port,port,4,ParsedMidiMessage(type,if (cc) 176 else if (release) 128 else 144,
            0,n,if (release) 0 else 127,if (release) 0f else 1f,tick,byteArrayOf()))
    }

    @Test fun shiftedButtonsAndPerformanceKeys() {
        event(119,true)
        for ((n,act) in mapOf(91 to TransportAction.REDO,94 to TransportAction.CONTINUE,
            95 to TransportAction.QUANTIZE,93 to TransportAction.AUTOMATION)) {
            assertEquals(RoutedMidiOutcome.TransportTriggered(act),event(n))
            assertTrue(event(n,release=true) is RoutedMidiOutcome.Ignored)
        }
        assertTrue(event(86) is RoutedMidiOutcome.Ignored)
        listOf(86,91,93,94,95).forEach { assertTrue(event(it,port="Unnamed") is RoutedMidiOutcome.MusicalEvent) }
        event(119,true,true)
        assertEquals(RoutedMidiOutcome.TransportTriggered(TransportAction.RECORD),event(95))
    }

    @Test fun releasesMirrorsAndMigration() {
        repeat(2) { assertTrue(event(94) is RoutedMidiOutcome.TransportTriggered) }
        router.profile = router.profile.copy(sendsNoteOff=true)
        assertTrue(event(94) is RoutedMidiOutcome.TransportTriggered)
        assertTrue(event(94) is RoutedMidiOutcome.Ignored)
        event(94,release=true)
        assertTrue(event(94) is RoutedMidiOutcome.TransportTriggered)
        router.learnTarget = MidiLearnTarget.Transport(TransportAction.METRONOME)
        assertTrue(event(99) is RoutedMidiOutcome.Learned)
        val old = router.profile.toJson().apply { remove("mappingVersion") }
        router.profile = MidiMappingProfile.fromJson(old)
        assertEquals(RoutedMidiOutcome.TransportTriggered(TransportAction.METRONOME),event(99))
        router.resetInput()
        assertFalse(router.shiftHeld)
    }

    @Test fun timingCannotFlattenStrumOrFlam() {
        val raw = MidiClip(1, notes=listOf(48,52,55,59,59).mapIndexed { i,n -> MidiNote(i,n,40L+i*8,220) },
            quantize=MidiQuantize(240,.75f))
        assertEquals(listOf(10L,18L,26L,34L,18L),raw.effectiveNotes().map { it.startTick })
        assertEquals(raw.effectiveNotes(),midiClipFromJson(raw.toJson()).effectiveNotes())
        assertEquals(raw.notes,raw.copy(quantize=MidiQuantize(240,0f)).effectiveNotes())
        assertEquals(0L,raw.copy(quantize=MidiQuantize(240,1f)).effectiveNotes().first().startTick)
        val drums=raw.copy(notes=raw.notes.map { it.copy(channel=9) })
        assertEquals(12L,drums.effectiveNotes()[1].startTick)
        val back=SmfCodec.importSmf(SmfCodec.exportSongToSmf(listOf("Chords" to listOf(raw)),120f))
        assertEquals(raw.effectiveNotes().map { it.startTick }.sorted(),back.tracks.first().clip.notes.map { it.startTick }.sorted())
    }

    @Test fun sampleChordModesSurviveSaveAndKeepLegacyInput() {
        val cfg = InstrumentConfig().withPatch(PATCH_VOCAL_HAZE)
        for (mode in SampleChordMode.entries) {
            val saved = cfg.copy(sampleChordMode = mode).toJson()
            assertEquals(mode, instrumentConfigFromJson(saved)!!.sampleChordMode)
        }
        val old = cfg.toJson().apply { remove("sampleChordMode") }
        assertEquals(SampleChordMode.SINGLE, instrumentConfigFromJson(old)!!.sampleChordMode)
        old.put("inputChord", true)
        assertEquals(SampleChordMode.NOS, instrumentConfigFromJson(old)!!.sampleChordMode)
        assertEquals(expandOneKeyChord(48, 0, 0), SampleChordMode.NOS.pitches(48))
        for (root in 0..127) {
            val expected = if (root <= 120) listOf(root, root + 7) else listOf(root)
            assertEquals(expected, SampleChordMode.POWER.pitches(root))
        }
        assertEquals(listOf(48), SampleChordMode.POWER.pitches(48, 54))
        assertEquals(listOf(48, 55), SampleChordMode.POWER.pitches(48, 55))
    }

    @Test fun oneKeyPowerRecordsTwoNotesAndReleaseFollowsOriginalPress() {
        ShadowEngine.reset()
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val folder = File(ctx.cacheDir, "power-" + System.nanoTime()).apply { mkdirs() }
        val store = ProjectStore(ctx)
        val cfg = InstrumentConfig().withPatch(PATCH_VOCAL_HAZE).copy(sampleChordMode = SampleChordMode.POWER)
        val song = Song(name = "Power", tracks = listOf(Track(id = 1, name = "Keys",
            kind = TRACK_INSTRUMENT, armed = true, instrument = cfg)), nextTrackId = 2, nextClipId = 1)
        store.save(folder, song)
        val c = SongController(ctx, store, folder, song)
        c.start()
        try {
            c.handleMidiOutcome(RoutedMidiOutcome.TransportTriggered(TransportAction.RECORD))
            c.sendLiveMidi(1, MIDI_EV_NOTE_ON, 0, 48, 96, .75f)
            assertEquals(setOf(48, 55), c.liveKeys.keys)
            c.updateTrack(1) { it.copy(instrument = cfg.copy(sampleChordMode = SampleChordMode.SINGLE)) }
            c.sendLiveMidi(1, MIDI_EV_NOTE_OFF, 0, 48, 0, 0f)
            assertTrue(c.liveKeys.isEmpty())
            c.sendLiveMidi(1, MIDI_EV_NOTE_ON, 0, 52, 96, .75f)
            assertEquals(setOf(52), c.liveKeys.keys)
            c.sendLiveMidi(1, MIDI_EV_NOTE_OFF, 0, 52, 0, 0f)
            c.updateTrack(1) { it.copy(instrument = cfg) }
            c.sendLiveMidi(1, MIDI_EV_NOTE_ON, 9, 36, 96, .75f)
            c.sendLiveMidi(1, MIDI_EV_NOTE_OFF, 9, 36, 0, 0f)
            c.finishMidiRecordingPass()
            val notes = c.song.track(1)!!.midiClips.flatMap { it.notes }
            assertEquals(listOf(36, 48, 52, 55), notes.map { it.pitch }.sorted())
            assertTrue(notes.all { it.velocity == 96 && it.lengthTicks > 0 })
        } finally { c.stop() }
    }

    @Test fun hardwareChordHasFourNotesAndRecordQNeverTouchesLastClip() {
        ShadowEngine.reset()
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val folder=File(ctx.cacheDir,"q-test-"+System.nanoTime()).apply { mkdirs() }
        val store=ProjectStore(ctx)
        val cfg=InstrumentConfig().withPatch(PATCH_VOCAL_HAZE)
        val original=MidiClip(21,startTick=20000,notes=listOf(MidiNote(1,71,42,120)))
        val song=Song(name="timing",tracks=listOf(Track(id=1,name="guitar",kind=TRACK_INSTRUMENT,armed=true,
            instrument=cfg,midiClips=listOf(original)),Track(id=2,name="voice",kind=TRACK_AUDIO,armed=true)),nextTrackId=3,nextClipId=22)
        store.save(folder,song)
        val c=SongController(ctx,store,folder,song)
        c.start()
        try {
            c.handleMidiOutcome(RoutedMidiOutcome.TransportTriggered(TransportAction.QUANTIZE))
            assertTrue(c.song.track(1)!!.instrument!!.recordQEnabled)
            assertEquals(original,c.song.track(1)!!.midiClips.single())
            c.handleMidiOutcome(RoutedMidiOutcome.TransportTriggered(TransportAction.RECORD))
            assertTrue(c.midiRecording)
            assertFalse(c.status.recording)
            val chord=listOf(48,52,55,59)
            for (p in chord) c.sendLiveMidi(1,MIDI_EV_NOTE_ON,0,p,100,.78f)
            assertEquals(chord.toSet(),c.liveKeys.keys)
            c.sendLiveMidi(1,MIDI_EV_CC,0,64,127,1f)
            for (p in chord) c.sendLiveMidi(1,MIDI_EV_NOTE_OFF,0,p,0,0f)
            assertTrue(c.liveKeys.values.all { it.pedalHeld })
            c.sendLiveMidi(1,MIDI_EV_CC,0,64,0,0f)
            assertTrue(c.liveKeys.isEmpty())
            c.finishMidiRecordingPass()
            val notes=c.song.track(1)!!.midiClips.flatMap { it.notes }.filter { it.pitch != 71 }
            assertEquals(chord,notes.map { it.pitch }.sorted())
            assertTrue(notes.all { it.timing == cfg.recordQ && it.lengthTicks > 0L })
            c.undo()
            assertEquals(listOf(original),c.song.track(1)!!.midiClips)
        } finally { c.stop() }
    }

    @Test fun padPassKeepsKeysAndReopensWithBothMaps() {
        val rec = MidiCaptureRecorder()
        val key = InstrumentSampleBinding("kits/a/audio/key.wav",length=48000,rootNote=48,gated=true)
        val pad = InstrumentSampleBinding("kits/a/audio/pad.wav",length=12000)
        val cfg = InstrumentConfig().withPatch(PATCH_VOCAL_HAZE).copy(zones=listOf(key),
            padSamples=mapOf(12 to pad),lockedPads=setOf(12),recordQEnabled=true)
        val saved = instrumentConfigFromJson(cfg.toJson())!!
        assertEquals(cfg.zones,saved.zones)
        assertEquals(cfg.lockedPads,saved.lockedPads)
        assertEquals(cfg.padSamples,saved.padSamples)
        assertEquals(setOf(key.take,pad.take),saved.referencedTakes())
        val old = MidiNote(1,48,40L,480,channel=0)
        val song = Song(name="Channels",tracks=listOf(Track(id=1,name="Samples",kind=TRACK_INSTRUMENT,
            instrument=saved,midiClips=listOf(MidiClip(2,notes=listOf(old))))))
        rec.start(setOf(1),false,0L,100)
        rec.recordEvent(1,MIDI_EV_NOTE_ON,9,48,100,.8f,20L)
        rec.recordEvent(1,MIDI_EV_NOTE_OFF,9,48,0,0f,140L)
        val result = rec.finishAndApply(song,160L).first.track(1)!!.midiClips.single()
        assertEquals(old,result.notes.single { it.channel==0 })
        assertEquals(48,result.notes.single { it.channel==9 }.pitch)
    }

    @Test fun sfzUsesManifestRelativePathsAndReportsUnsupportedRegions() {
        val sound = Sound("Kit/Strings/soft pick.wav","kits/a/audio/b.wav","Kit","Guitars",48000,48,90,emptyList())
        val map=kitSfz("Kit/play.sfz","""<group> lovel=12 hivel=100
            <region> lokey=36 hikey=72 pitch_keycenter=48 sample=Strings/soft pick.wav
            <region> key=61 sample=../outside.wav
            <region> key=62 foo=3 sample=Strings/soft pick.wav""",mapOf(sound.path to sound))
        assertEquals(2,map.zones.size)
        assertEquals(48,map.zones.first().rootNote)
        assertEquals(12,map.zones.last().minVelocity)
        assertEquals(62,map.zones.last().high)
        assertEquals(2,map.warnings.size)
    }

    @Test fun kitPathsAndLabels() {
        listOf("../outside","/abs","C:/abs","dir/../a","a\\..\\b").forEach {
            assertTrue(runCatching { safeKitPath(it) }.isFailure)
        }
        assertEquals("Bass",categoryOf("Guitar/Bass (3).wav"))
        assertNull(namedRoot("C#m 121.wav"))
        assertNull(namedRoot("strike (6).wav"))
        assertEquals(48,namedRoot("recorded C3.wav"))
        assertEquals(121,tempoOf("C#m 121.wav"))
        assertEquals(75,tempoOf("C#m 75bpm.wav"))
    }
}
