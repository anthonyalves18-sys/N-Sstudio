package org.paw.app.snap

import org.junit.Test
import org.paw.app.AppPrefs
import org.paw.app.SongController
import org.paw.app.model.*
import org.paw.app.ui.*
import org.robolectric.annotation.Config
import java.io.File

class StudioEighteenSnapshots : SnapshotBase() {

    private fun vocalSessionSong(): Song = Song(
        name = "Velvet Static",
        tempoBpm = 128f,
        projectKey = 9,
        projectScale = 2,
        analysis = SongAnalysis(
            sourceTake = "audio/shoegaze-beat.wav",
            sourceLabel = "shoegaze-beat",
            detectedBpm = 128.0f,
            bpmConfidence = 0.84f,
            detectedKeyTonic = 9,
            detectedKeyScale = 2,
            keyConfidence = 0.89f,
        ),
        tracks = listOf(
            Track(
                id = 1,
                name = "Lead Vocal",
                armed = true,
                inputMode = INPUT_CH1,
                monitor = true,
                clips = listOf(Clip(1, "audio/vocal.wav", 0, 192000, 24000)),
                effects = listOf(
                    Effect("builtin:nos_ess", listOf(6800f, -30f, 9f, 2.1f, 1.5f, 50f, 0f)),
                    Effect("builtin:nos_color", listOf(1f, 48f, -10f, 160f, 7200f, 45f, 0f, 1f, 1f)),
                    Effect("builtin:paw_reverb", listOf(58f, 52f, 24f, 26f)),
                ),
                automation = listOf(
                    AutoLane(
                        kind = AUTO_GAIN,
                        points = listOf(
                            AutoPoint(0L, 0.85f),
                            AutoPoint(96000L, 1.0f),
                            AutoPoint(192000L, 0.72f),
                        ),
                    ),
                ),
            ),
            Track(
                id = 2,
                name = "Shoegaze Inst",
                clips = listOf(Clip(2, "audio/shoegaze-beat.wav", 0, 288000, 0)),
                pocketSource = 1,
                pocketDepth = 3,
            ),
        ),
    )

    private fun vocalController(): SongController {
        ShadowEngine.reset()
        val song = vocalSessionSong()
        val dir = File(app.cacheDir, "v18-snap-${System.nanoTime()}").apply { mkdirs() }
        val store = ProjectStore(app)
        store.save(dir, song)
        val c = SongController(app, store, dir, song)
        c.inputOptions = listOf(
            InputOption(InputDevice.Usb("JLab GO Talk"), "JLab GO Talk"),
            InputOption(InputDevice.Mic, "Phone mic"),
        )
        c.outputOptions = listOf(
            org.paw.app.DeviceOption("wired:Headphones", "Wired headphones"),
            org.paw.app.DeviceOption("phone", "Phone speaker"),
        )
        c.start()
        c.openStreams(7, 8, InputDevice.Usb("JLab GO Talk"), "wired:Headphones")
        val deadline = System.currentTimeMillis() + 3000L
        while (c.catalog.isEmpty() && System.currentTimeMillis() < deadline) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        return c
    }

    @Test
    @Config(qualifiers = "w360dp-h800dp-240dpi")
    fun foldCoverSimplifiedWorkspace() {
        val c = vocalController()
        try {
            StudioTheme.dark = true
            c.setRecBackingDimDb(-12f)
            val ui = SongUi()
            songWith(c, ui)
            snap("v18-cover-workspace")
            c.setRecBackingDimDb(0f)
        } finally {
            c.stop()
        }
    }

    @Test
    @Config(qualifiers = "w760dp-h880dp-240dpi")
    fun foldUnfoldedVocalColorAndMonitor() {
        val c = vocalController()
        try {
            StudioTheme.dark = true
            c.setRecBackingDimDb(-12f)
            c.setRecMonitorBoostDb(3f)
            val ui = SongUi()
            ui.windows.open(OpenFx(trackId = 1, slot = 1, id = "builtin:nos_color"))
            songWith(c, ui)
            snap("v18-fold-vocal-color")
            ui.windows.closeAll()
            ui.open(SongPanel.Io)
            settle()
            snap("v18-fold-io-monitor")
            ui.close()
            ui.openLanes = setOf(1)
            settle()
            snap("v18-fold-automation")
            c.setRecBackingDimDb(0f)
            c.setRecMonitorBoostDb(0f)
        } finally {
            c.stop()
        }
    }

    @Test
    @Config(qualifiers = "w1280dp-h720dp-160dpi")
    fun dexDeEsserAndReverb() {
        val c = vocalController()
        try {
            StudioTheme.dark = true
            val ui = SongUi()
            val essRef = OpenFx(trackId = 1, slot = 0, id = "builtin:nos_ess")
            val revRef = OpenFx(trackId = 1, slot = 2, id = "builtin:paw_reverb")
            ui.windows.open(essRef)
            ui.windows.open(revRef)
            ui.windows.windows.find { it.ref == revRef }?.let {
                it.xDp = 610f
                it.yDp = 36f
            }
            songWith(c, ui)
            snap("v18-dex-deesser-reverb")
        } finally {
            c.stop()
        }
    }
}
