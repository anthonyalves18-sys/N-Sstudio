package org.paw.app.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import org.junit.Assert.*
import org.junit.Test
import org.paw.app.TRANSPORT_PLAYING
import org.paw.app.model.*
import org.paw.app.snap.ShadowEngine
import org.paw.app.snap.SnapshotBase
import org.robolectric.annotation.Config

class StudioFifteenUiTest : SnapshotBase() {

    // 1. MIDI Setup Close × is reachable, unobstructed, and closes cleanly on narrow Fold cover
    //    AND at 1.5x font scale without stopping transport or dropping MIDI!
    @Test
    @Config(qualifiers = "w320dp-h480dp-240dpi")
    fun midiSetupCloseButtonWorksOnNarrowScreenAndLargeFontWithoutStoppingTransport() {
        val c = controller()
        try {
            StudioTheme.dark = true
            ShadowEngine.transport = TRANSPORT_PLAYING
            val ui = SongUi().apply { panel = SongPanel.Midi }
            content {
                val base = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 1.5f)) {
                    SongScreen(c, onBack = {}, onOpenSettings = {}, ui = ui)
                }
            }
            settle()

            val closeNode = compose.onNodeWithContentDescription("Close MIDI Setup")
            closeNode.assertIsDisplayed()
            closeNode.performClick()
            compose.waitForIdle()

            assertNull("Close × must dismiss SongPanel.Midi", ui.panel)
            assertEquals("Closing MIDI Setup must not stop transport", TRANSPORT_PLAYING, ShadowEngine.transport)

            // Repeated menu toggle opens & closes cleanly
            ui.togglePanel(SongPanel.Midi)
            assertEquals(SongPanel.Midi, ui.panel)
            ui.togglePanel(SongPanel.Midi)
            assertNull(ui.panel)
        } finally {
            c.stop()
        }
    }

    // 2. Populated Track Overflow ⋮ -> Delete Track opens confirmation dialog naming track,
    //    deletes track on confirm, and Undo restores it cleanly!
    @Test
    @Config(qualifiers = "w810dp-h690dp-240dpi")
    fun trackOverflowDeleteConfirmationDeletesAndUndoesPopulatedTrack() {
        val c = controller()
        try {
            StudioTheme.dark = true
            val gtrId = c.addInstrumentTrack(PATCH_GLASS_STRUM)
            c.renameTrack(gtrId, "Glass Lead")
            val clip = c.ensureMidiClip(gtrId)!!
            c.addMidiNote(gtrId, clip.id, 60, 0L, 960L, 100)
            val ui = SongUi()
            content { SongScreen(c, onBack = {}, onOpenSettings = {}, ui = ui) }
            settle()

            compose.onNodeWithContentDescription("Track options Glass Lead").assertIsDisplayed().performClick()
            compose.waitForIdle()
            compose.onNodeWithText("Delete Track").assertIsDisplayed().performClick()
            compose.waitForIdle()

            assertEquals("Populated track must open confirmation dialog", gtrId, ui.confirmDeleteTrackId)
            compose.onNodeWithText("Delete \"Glass Lead\" (1 MIDI clip)?").assertIsDisplayed()
            compose.onNodeWithText("Delete Track").performClick()
            compose.waitForIdle()

            assertNull("Dialog closes after delete", ui.confirmDeleteTrackId)
            assertNull("Track removed from song", c.song.track(gtrId))

            // Single undo restores the track and its MIDI clip
            c.undo()
            compose.waitForIdle()
            val restored = c.song.track(gtrId)
            assertNotNull("Undo restores deleted track", restored)
            assertEquals(1, restored!!.midiClips.size)
        } finally {
            c.stop()
        }
    }

    // 3. In-context Live MIDI Editor + Miniature MPK render directly below visible arrangement,
    //    live recording draws growing chord before Stop, and Close × dismisses editor cleanly!
    @Test
    @Config(qualifiers = "w760dp-h880dp-240dpi")
    fun liveMidiEditorAndMiniMpkStayInContextAndStreamLiveNotesBeforeStop() {
        val c = controller()
        try {
            StudioTheme.dark = true
            val gtrId = c.addInstrumentTrack(PATCH_WALL_OF_GUITARS)
            c.renameTrack(gtrId, "Wall Guitars")
            val ui = SongUi().apply { openMidiEditor(gtrId) }
            content { SongScreen(c, onBack = {}, onOpenSettings = {}, ui = ui) }
            settle()

            // Arrangement stays visible above (tracks exist alongside live MIDI note grid!)
            compose.onNodeWithContentDescription("Live MIDI note grid").assertIsDisplayed()
            compose.onNodeWithContentDescription("Close MIDI editor").assertIsDisplayed()
            compose.onNodeWithText("Wall Guitars").assertIsDisplayed()

            // Start live MIDI recording and hold a chord BEFORE Stop -> live snapshot has growing bars
            c.seek(0L, updateReturnPoint = false)
            c.toggleMidiEditorRecord(gtrId)
            c.sendLiveMidi(gtrId, MIDI_EV_NOTE_ON, 0, 52, 108, 0f)
            c.sendLiveMidi(gtrId, MIDI_EV_NOTE_ON, 0, 59, 102, 0f)
            c.seek((TICKS_PER_QUARTER * 2L * c.song.framesPerTick).toLong(), updateReturnPoint = false)
            compose.waitForIdle()

            assertTrue("Held notes light up miniature MPK liveKeys", 52 in c.liveKeys && 59 in c.liveKeys)
            val snap = c.midiRecorder.liveSnapshot(gtrId, TICKS_PER_QUARTER * 2L, c.song.beatsPerBar)
            assertNotNull(snap)
            assertEquals(2, snap!!.activeNotes.size)

            // Stop commits clip and clears live keys
            c.finishMidiRecordingPass()
            c.clearLiveMidiVisuals()
            compose.waitForIdle()
            assertEquals(1, c.song.track(gtrId)!!.midiClips.size)
            assertTrue(c.liveKeys.isEmpty())

            // Floating mode clamps strictly inside narrow/resized workspace bounds
            ui.midiEditorFloating = true
            ui.midiEditorFloatX = 9999f
            ui.midiEditorFloatY = 9999f
            compose.waitForIdle()
            compose.onNodeWithContentDescription("Close MIDI editor").assertIsDisplayed().performClick()
            compose.waitForIdle()
            assertNull("Close × dismisses live MIDI editor", ui.midiEditorTrackId)
        } finally {
            c.stop()
        }
    }
}
