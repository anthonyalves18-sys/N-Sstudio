package org.paw.app.snap

import org.junit.Test
import org.paw.app.SongController
import org.paw.app.TRANSPORT_PLAYING
import org.paw.app.model.*
import org.paw.app.ui.*
import org.robolectric.annotation.Config

/**
 * NôS Studio 0.15.0 visual verification snapshots across real 8+ track projects:
 *  - Fold cover (360×800 dp)
 *  - Fold unfolded (760×880 dp) — featured default live MIDI editor screenshot
 *  - Samsung DeX (1280×720 dp) — docked & floating
 *  - Ordered live-recording interaction sequence (key-down -> held growing -> release -> committed)
 *  - Pinned MIDI Setup panel (narrow cover width)
 */
class StudioFifteenSnapshots : SnapshotBase() {

    private fun tickFrame(c: SongController, tick: Long): Long = (tick * c.song.framesPerTick).toLong()

    private fun buildEightTrackSession(): Pair<SongController, Int> {
        val c = controller()
        // demoController starts with several audio/beat tracks; add shoegaze guitar, bass, pad, drums & vocal tracks (>8 total)
        val gtrGlass = c.addInstrumentTrack(PATCH_GLASS_STRUM)
        c.renameTrack(gtrGlass, "Glass Strum")
        val clipGlass = c.ensureMidiClip(gtrGlass)!!
        listOf(
            Triple(52, 0L, 960L),
            Triple(59, 0L, 960L),
            Triple(64, 0L, 960L),
            Triple(57, 960L, 960L),
            Triple(64, 960L, 960L),
            Triple(69, 960L, 960L),
            Triple(54, 1920L, 960L),
            Triple(61, 1920L, 960L),
            Triple(66, 1920L, 960L),
            Triple(52, 2880L, 960L),
            Triple(59, 2880L, 960L),
            Triple(63, 2880L, 960L),
        ).forEach { (p, s, l) -> c.addMidiNote(gtrGlass, clipGlass.id, p, s, l, 102) }

        val gtrWall = c.addInstrumentTrack(PATCH_WALL_OF_GUITARS)
        c.renameTrack(gtrWall, "Wall Guitars")
        val clipWall = c.ensureMidiClip(gtrWall)!!
        c.addMidiNote(gtrWall, clipWall.id, 40, 0L, 1920L, 114)
        c.addMidiNote(gtrWall, clipWall.id, 47, 0L, 1920L, 110)
        c.addMidiNote(gtrWall, clipWall.id, 45, 1920L, 1920L, 112)
        c.addMidiNote(gtrWall, clipWall.id, 52, 1920L, 1920L, 108)

        val bassId = c.addInstrumentTrack(PATCH_ANCHOR_BASS)
        c.renameTrack(bassId, "Shoegaze Bass")
        val padId = c.addInstrumentTrack(PATCH_QUIET_BRIDGE)
        c.renameTrack(padId, "Quiet Bridge")
        val kitId = c.addInstrumentTrack(PATCH_ROOM_KIT)
        c.renameTrack(kitId, "Room Kit")
        val kitClip = c.ensureMidiClip(kitId)!!
        c.addMidiNote(kitId, kitClip.id, 36, 0L, 240L, 118, channel = 9)
        c.addMidiNote(kitId, kitClip.id, 38, 960L, 240L, 110, channel = 9)
        c.addMidiNote(kitId, kitClip.id, 36, 1920L, 240L, 116, channel = 9)
        c.addMidiNote(kitId, kitClip.id, 38, 2880L, 240L, 112, channel = 9)

        c.addTrack()
        c.song.tracks.lastOrNull()?.let { c.renameTrack(it.id, "Double Vocal") }
        c.addTrack()
        c.song.tracks.lastOrNull()?.let { c.renameTrack(it.id, "Harmony Vox") }

        return c to gtrGlass
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-240dpi")
    fun v15_01_foldCoverLiveEditor() {
        val (c, gtrId) = buildEightTrackSession()
        try {
            StudioTheme.dark = true
            val ui = SongUi().apply { openMidiEditor(gtrId) }
            c.sendLiveMidi(gtrId, MIDI_EV_NOTE_ON, 0, 52, 108, 0f)
            c.sendLiveMidi(gtrId, MIDI_EV_NOTE_ON, 0, 59, 102, 0f)
            c.sendLiveMidi(gtrId, MIDI_EV_NOTE_ON, 0, 64, 98, 0f)
            songWith(c, ui)
            snap("v15-01-fold-cover-live-editor")
        } finally {
            c.stop()
        }
    }

    @Test
    @Config(qualifiers = "w760dp-h880dp-240dpi")
    fun v15_02_foldUnfoldedDefaultEditor() {
        val (c, gtrId) = buildEightTrackSession()
        try {
            StudioTheme.dark = true
            val ui = SongUi().apply {
                openMidiEditor(gtrId)
                midiEditorHeightDp = 355f
            }
            ShadowEngine.transport = TRANSPORT_PLAYING
            c.seek(tickFrame(c, TICKS_PER_QUARTER * 2L), updateReturnPoint = false)
            c.sendLiveMidi(gtrId, MIDI_EV_NOTE_ON, 0, 57, 104, 0f)
            c.sendLiveMidi(gtrId, MIDI_EV_NOTE_ON, 0, 64, 100, 0f)
            c.sendLiveMidi(gtrId, MIDI_EV_NOTE_ON, 0, 69, 96, 0f)
            songWith(c, ui)
            snap("v15-02-fold-unfolded-default-editor")
        } finally {
            c.stop()
        }
    }

    @Test
    @Config(qualifiers = "w1280dp-h720dp-160dpi")
    fun v15_03_dexDockedAndFloating() {
        val (c, gtrId) = buildEightTrackSession()
        try {
            StudioTheme.dark = true
            val ui = SongUi().apply {
                openMidiEditor(gtrId)
                midiEditorHeightDp = 430f
                midiRollMode = MidiRollMode.Both
            }
            c.sendLiveMidi(gtrId, MIDI_EV_NOTE_ON, 0, 52, 110, 0f)
            c.sendLiveMidi(gtrId, MIDI_EV_NOTE_ON, 0, 59, 105, 0f)
            c.sendLiveMidi(gtrId, MIDI_EV_NOTE_ON, 9, 36, 120, 0f)
            songWith(c, ui)
            snap("v15-03-dex-docked-editor")

            ui.midiEditorFloating = true
            ui.midiEditorFloatX = 180f
            ui.midiEditorFloatY = 42f
            ui.midiEditorFloatW = 780f
            ui.midiEditorFloatH = 420f
            snap("v15-04-dex-floating-editor")
        } finally {
            c.stop()
        }
    }

    @Test
    @Config(qualifiers = "w760dp-h880dp-240dpi")
    fun v15_05_liveRecordingSequence() {
        val (c, _) = buildEightTrackSession()
        try {
            StudioTheme.dark = true
            val recTrackId = c.addInstrumentTrack(PATCH_GLIDE_GUITAR)
            c.renameTrack(recTrackId, "Glide Rec Take")
            val ui = SongUi().apply {
                openMidiEditor(recTrackId)
                midiEditorHeightDp = 355f
            }
            songWith(c, ui)

            // Step 1: Key-down at beat 1 (rec starts)
            ShadowEngine.transport = TRANSPORT_PLAYING
            c.seek(0L, updateReturnPoint = false)
            c.toggleMidiEditorRecord(recTrackId)
            c.sendLiveMidi(recTrackId, MIDI_EV_NOTE_ON, 0, 52, 112, 0f)
            c.sendLiveMidi(recTrackId, MIDI_EV_NOTE_ON, 0, 59, 104, 0f)
            c.sendLiveMidi(recTrackId, MIDI_EV_NOTE_ON, 0, 64, 98, 0f)
            c.seek(tickFrame(c, 240L), updateReturnPoint = false)
            snap("v15-seq-01-keydown")

            // Step 2: Held chord growing live across beats 1..3 BEFORE Stop!
            c.seek(tickFrame(c, TICKS_PER_QUARTER * 2L + 480L), updateReturnPoint = false)
            snap("v15-seq-02-held-growing")

            // Step 3: Release chord -> bars remain visible immediately while transport rolls
            c.sendLiveMidi(recTrackId, MIDI_EV_NOTE_OFF, 0, 52, 0, 0f)
            c.sendLiveMidi(recTrackId, MIDI_EV_NOTE_OFF, 0, 59, 0, 0f)
            c.sendLiveMidi(recTrackId, MIDI_EV_NOTE_OFF, 0, 64, 0, 0f)
            c.seek(tickFrame(c, TICKS_PER_QUARTER * 3L + 240L), updateReturnPoint = false)
            snap("v15-seq-03-released")

            // Step 4: Stop -> committed MIDI clip in arrangement & roll, keys cleared!
            ShadowEngine.transport = 0
            c.finishMidiRecordingPass()
            c.clearLiveMidiVisuals()
            snap("v15-seq-04-committed")
        } finally {
            c.stop()
        }
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-240dpi")
    fun v15_06_midiSetupPinnedCloseCover() {
        val (c, _) = buildEightTrackSession()
        try {
            StudioTheme.dark = true
            val ui = SongUi().apply { panel = SongPanel.Midi }
            songWith(c, ui)
            snap("v15-06-midi-setup-pinned-close-cover")
        } finally {
            c.stop()
        }
    }
}
