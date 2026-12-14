package org.paw.app.snap

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.paw.app.SongController
import org.paw.app.ui.*
import org.robolectric.annotation.Config

/**
 * Regression tests & actual multi-viewport Roborazzi screenshots for the
 * Graphite Console desktop DAW UI refinement on branch desktop-ui-refinement.
 */
class DesktopUiSnapshots : SnapshotBase() {

    @Before
    fun defaultDark() {
        StudioTheme.dark = true
    }

    private fun richController(): SongController {
        val c = controller()
        c.addTrack()
        c.renameTrack(c.song.tracks.last().id, "Vox Double")
        c.addTrack()
        c.renameTrack(c.song.tracks.last().id, "Synth Pad")
        return c
    }

    private fun ensureEffect(c: SongController, trackId: Int, pid: String): Int {
        val existing = c.song.track(trackId)?.effects?.indexOfFirst { it.pluginId == pid } ?: -1
        if (existing >= 0) return existing
        val p = c.plugin(pid) ?: return -1
        c.addEffect(trackId, p)
        return c.song.track(trackId)?.effects?.indexOfFirst { it.pluginId == pid } ?: -1
    }

    @Test
    fun windowManagerLifecycleAndCompatibility() {
        val ui = SongUi()
        val a = OpenFx(1, 0, "builtin:nos_eq7")
        val b = OpenFx(1, 1, "builtin:paw_comp")
        ui.windows.open(a)
        ui.windows.open(b)
        assertEquals(2, ui.windows.windows.size)
        assertEquals(b, ui.plugin)

        ui.windows.focus(a)
        assertEquals(a, ui.plugin)

        ui.windows.minimize(a)
        assertTrue(ui.windows.windows.first { it.ref == a }.minimized)
        assertEquals(b, ui.plugin)

        ui.windows.restore(a)
        assertFalse(ui.windows.windows.first { it.ref == a }.minimized)
        assertEquals(a, ui.plugin)

        assertTrue(ui.windows.closeFocused())
        assertEquals(b, ui.plugin)
        ui.windows.closeAll()
        assertNull(ui.plugin)
    }

    @Test
    fun faderGainScaleCalibrationMatchesMath() {
        assertEquals(60f / 72f, gainToPos(1f), 0.002f)
        assertEquals(1f, posToGain(gainToPos(1f)), 0.002f)
        val minus12 = 0.25118864f
        assertEquals(48f / 72f, gainToPos(minus12), 0.002f)
    }

    @Test
    @Config(qualifiers = "w1280dp-h760dp-160dpi")
    fun real01_arrangement() {
        val c = richController()
        val ui = SongUi(SongMode.Tracks)
        c.selectedTrack = 1
        c.selectedClip = 1 to 1
        ui.open(SongPanel.Inspector(1, InspectorTab.Fx))
        songWith(c, ui)
        settle()
        compose.runOnIdle {
            ensureEffect(c, 1, "builtin:nos_eq7")
            ensureEffect(c, 1, "builtin:nos_soothe")
            ensureEffect(c, 1, "builtin:nos_air")
        }
        snap("real-01-arrangement")
        c.stop()
    }

    @Test
    @Config(qualifiers = "w1280dp-h760dp-160dpi")
    fun real02_consoleMixer() {
        val c = richController()
        val ui = SongUi(SongMode.Mix)
        c.selectedTrack = 1
        songWith(c, ui)
        settle()
        compose.runOnIdle {
            ensureEffect(c, 1, "builtin:nos_eq7")
            ensureEffect(c, 1, "builtin:nos_soothe")
            ensureEffect(c, 1, "builtin:nos_air")
        }
        snap("real-02-console-mixer")
        c.stop()
    }

    @Test
    @Config(qualifiers = "w1280dp-h760dp-160dpi")
    fun real03_multiWindowArrangement() {
        val c = richController()
        val ui = SongUi(SongMode.Tracks)
        c.selectedTrack = 1
        ui.open(SongPanel.Inspector(1, InspectorTab.Fx))
        songWith(c, ui)
        settle()
        compose.runOnIdle {
            val eqSlot = ensureEffect(c, 1, "builtin:nos_eq7")
            val compSlot = ensureEffect(c, 1, "builtin:paw_comp")
            if (eqSlot >= 0) {
                ui.windows.open(OpenFx(1, eqSlot, "builtin:nos_eq7"))
                ui.windows.windows.last().apply { xDp = 200f; yDp = 24f; widthDp = 520f; heightDp = 415f }
            }
            if (compSlot >= 0) {
                ui.windows.open(OpenFx(1, compSlot, "builtin:paw_comp"))
                ui.windows.windows.last().apply { xDp = 490f; yDp = 220f; widthDp = 520f; heightDp = 340f }
            }
        }
        snap("real-03-multi-window")
        c.stop()
    }

    private fun snapPlugin(name: String, pid: String, w: Float, h: Float) {
        val c = richController()
        val ui = SongUi(SongMode.Tracks)
        songWith(c, ui)
        settle()
        compose.runOnIdle {
            val slot = ensureEffect(c, 1, pid)
            check(slot >= 0) { "Missing fixture plugin $pid" }
            if (slot >= 0) {
                ui.windows.open(OpenFx(1, slot, pid))
                ui.windows.windows.last().apply { xDp = 16f; yDp = 10f; widthDp = w; heightDp = h }
            }
        }
        snap(name)
        if (pid == "builtin:paw_comp") {
            for (label in listOf("Threshold", "Ratio", "Attack", "Release", "Makeup")) {
                compose.onNodeWithContentDescription(label).assertIsDisplayed()
            }
        }
        c.stop()
    }

    @Test @Config(qualifiers = "w640dp-h560dp-160dpi")
    fun real04_pluginEq() = snapPlugin("real-04-plugin-eq", "builtin:nos_eq7", 580f, 450f)

    @Test @Config(qualifiers = "w640dp-h580dp-160dpi")
    fun real05_pluginSoothe() = snapPlugin("real-05-plugin-soothe", "builtin:nos_soothe", 580f, 468f)

    @Test @Config(qualifiers = "w640dp-h540dp-160dpi")
    fun real06_pluginComp() = snapPlugin("real-06-plugin-comp", "builtin:paw_comp", 590f, 424f)

    @Test @Config(qualifiers = "w600dp-h500dp-160dpi")
    fun real07_pluginAir() = snapPlugin("real-07-plugin-air", "builtin:nos_air", 540f, 392f)

    @Test
    @Config(qualifiers = "w906dp-h1088dp-160dpi")
    fun real08_galaxyZFoldUnfolded() {
        val c = richController()
        val ui = SongUi(SongMode.Tracks).apply { showBottomMixer = true }
        c.selectedTrack = 1
        songWith(c, ui)
        settle()
        compose.runOnIdle {
            ensureEffect(c, 1, "builtin:nos_eq7")
            ensureEffect(c, 1, "builtin:nos_soothe")
        }
        snap("real-08-fold-unfolded")
        compose.onNodeWithText("Show inserts").performClick()
        snap("real-08-fold-inserts")
        compose.onNodeWithText("Hide inserts").performClick()
        c.stop()
    }

    @Test
    @Config(qualifiers = "w1920dp-h1080dp-160dpi")
    fun real09_samsungDex1920x1080() {
        val c = richController()
        val ui = SongUi(SongMode.Tracks).apply { showBottomMixer = true }
        c.selectedTrack = 1
        c.selectedClip = 1 to 1
        ui.open(SongPanel.Inspector(1, InspectorTab.Fx))
        songWith(c, ui)
        settle()
        compose.runOnIdle {
            val eqSlot = ensureEffect(c, 1, "builtin:nos_eq7")
            val compSlot = ensureEffect(c, 1, "builtin:paw_comp")
            if (eqSlot >= 0) {
                ui.windows.open(OpenFx(1, eqSlot, "builtin:nos_eq7"))
                ui.windows.windows.last().apply { xDp = 230f; yDp = 26f; widthDp = 580f; heightDp = 450f }
            }
            if (compSlot >= 0) {
                ui.windows.open(OpenFx(1, compSlot, "builtin:paw_comp"))
                ui.windows.windows.last().apply { xDp = 835f; yDp = 64f; widthDp = 590f; heightDp = 424f }
            }
        }
        snap("real-09-dex-1920x1080")
        c.stop()
    }

    @Test
    @Config(qualifiers = "w1280dp-h760dp-160dpi")
    fun real10_ceramicRefinedLightTheme() {
        org.paw.app.AppPrefs.of(app).updateDarkTheme(false)
        val c = richController()
        val ui = SongUi(SongMode.Mix)
        c.selectedTrack = 1
        songWith(c, ui)
        snap("real-10-ceramic-light")
        assertFalse(StudioTheme.dark)
        org.paw.app.AppPrefs.of(app).updateDarkTheme(true)
        c.stop()
        StudioTheme.dark = true
    }

    @Test @Config(qualifiers = "w800dp-h380dp-160dpi")
    fun smallLandscape() {
        val c=controller()
        c.selectedTrack=2
        c.selectedClip=2 to 3
        songWith(c)
        snap("real-11-landscape")
        c.stop()
    }

    @Test @Config(qualifiers = "w800dp-h380dp-160dpi")
    fun smallConsole() = snapPlugin("real-12-small-compressor", "builtin:paw_comp", 400f, 260f)
}
