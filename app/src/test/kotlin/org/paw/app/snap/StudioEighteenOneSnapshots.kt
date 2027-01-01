package org.paw.app.snap

import android.util.AtomicFile
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import java.io.File
import org.junit.Test
import org.paw.app.DeviceOption
import org.paw.app.SongController
import org.paw.app.TRANSPORT_PLAYING
import org.paw.app.model.*
import org.paw.app.ui.*
import org.robolectric.annotation.Config

/**
 * Visual UI snapshots for NôS Studio 0.18.1:
 *  - Independent Recording Input & Playback Output selectors + Recording Alignment
 *  - Expanded Route Diagnostics (requested vs actual devices, rates, measured latency, drift)
 *  - NOSFX v1 Paste FX import preview dialog
 *  - Samsung DeX layout
 */
class StudioEighteenOneSnapshots : SnapshotBase() {

    private fun routingController(): SongController {
        ShadowEngine.reset()
        ShadowEngine.transport = TRANSPORT_PLAYING
        ShadowEngine.outSampleRate = 48000
        ShadowEngine.inSampleRate = 44100
        ShadowEngine.outBurstFrames = 192
        ShadowEngine.inBurstFrames = 128
        ShadowEngine.outLatencyMs = 168.4f
        ShadowEngine.inLatencyMs = 12.6f
        ShadowEngine.driftPpm = 8.5f

        val song = Song(
            name = "Shoegaze Session",
            tempoBpm = 128f,
            projectKey = 9,
            projectScale = 2,
            tracks = listOf(
                Track(
                    id = 1,
                    name = "Lead Vocal",
                    armed = true,
                    inputMode = INPUT_CH1,
                    monitor = false,
                    clips = listOf(Clip(1, "audio/vocal-take-01.wav", 0, 192000, 24000)),
                    effects = listOf(
                        Effect("builtin:nos_ess", listOf(6800f, -30f, 9f, 2.1f, 1.5f, 50f, 0f)),
                        Effect("builtin:nos_color", listOf(0f, 48f, -15f, 180f, 7000f, 50f, 0f, 1f, 1f)),
                        Effect("builtin:aw_galactic", listOf(78f, 38f, 30f, 60f, -1.5f), mix = 0.30f),
                    ),
                ),
                Track(
                    id = 2,
                    name = "Instrumental",
                    clips = listOf(Clip(2, "audio/shoegaze-beat.wav", 0, 288000, 0)),
                    pocketSource = 1,
                    pocketDepth = 3,
                ),
            ),
        )
        val dir = File(app.cacheDir, "v181-snap-${System.nanoTime()}").apply { mkdirs() }
        val store = ProjectStore(app)
        store.save(dir, song)
        val c = SongController(app, store, dir, song)
        c.inputRouteOptions = listOf(
            DeviceOption("", "System Default"),
            DeviceOption("usb:JLab GO Talk", "JLab GO Talk (Mic)", deviceId = 101),
            DeviceOption("mic", "Phone Mic", deviceId = 10),
        )
        c.outputOptions = listOf(
            DeviceOption("", "System Default"),
            DeviceOption("bt:AfterShokz Aeropex", "AfterShokz Aeropex (Stereo)", deviceId = 202),
            DeviceOption("usb:JLab GO Talk", "JLab GO Talk (Output)", deviceId = 102),
            DeviceOption("speaker", "Phone Speaker", deviceId = 20),
        )
        c.setInputRoute("usb:JLab GO Talk")
        c.setOutputRoute("bt:AfterShokz Aeropex")
        c.start()
        val labels = mapOf(101 to "JLab GO Talk (Mic)", 202 to "AfterShokz Aeropex (Stereo)")
        c.openStreams(
            inputDeviceId = 101,
            outputDeviceId = 202,
            input = InputDevice.Usb("JLab GO Talk"),
            outputRoute = "bt:AfterShokz Aeropex",
            inputRouteKey = "usb:JLab GO Talk",
            requestedInputKey = "usb:JLab GO Talk",
            requestedInputLabel = "JLab GO Talk (Mic)",
            requestedOutputKey = "bt:AfterShokz Aeropex",
            requestedOutputLabel = "AfterShokz Aeropex (Stereo)",
            resolveDeviceLabel = { id, _ -> labels[id] ?: "Device #$id" },
        )
        c.setManualOffsetMsForCurrentRoute(-15f)
        val deadline = System.currentTimeMillis() + 3000L
        while (c.catalog.isEmpty() && System.currentTimeMillis() < deadline) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        c.pollEngine()
        c.refreshRouteDiagnostics()
        return c
    }

    @Test
    @Config(qualifiers = "w760dp-h880dp-240dpi")
    fun foldIoSelectorsAndDiagnostics() {
        val c = routingController()
        try {
            StudioTheme.dark = true
            val ui = SongUi()
            ui.open(SongPanel.Io)
            songWith(c, ui)
            snap("v181-fold-io-selectors")

            // Expand Route Diagnostics card
            compose.onNodeWithText("▸ Route Diagnostics").performScrollTo().performClick()
            settle()
            compose.onNodeWithText("Re-verify Route").performScrollTo()
            settle()
            snap("v181-fold-io-diagnostics")
        } finally {
            c.stop()
        }
    }

    @Test
    @Config(qualifiers = "w760dp-h880dp-240dpi")
    fun foldFxImportPreviewDialog() {
        val c = routingController()
        try {
            StudioTheme.dark = true
            val presetFile = AtomicFile(File(app.cacheDir, "snap-presets-${System.nanoTime()}.json"))
            content {
                NosFxImportDialog(
                    controller = c,
                    trackId = 1,
                    presetFile = presetFile,
                    onDismiss = {},
                    onReadClipboard = { NosFxCatalog.FULL_VOCAL_CHAIN_EXAMPLE },
                    initialText = NosFxCatalog.FULL_VOCAL_CHAIN_EXAMPLE,
                )
            }
            settle()
            snap("v181-fold-fx-import-preview")
        } finally {
            c.stop()
        }
    }

    @Test
    @Config(qualifiers = "w1280dp-h720dp-160dpi")
    fun dexIoAndFxWorkspace() {
        val c = routingController()
        try {
            StudioTheme.dark = true
            val ui = SongUi()
            ui.open(SongPanel.Io)
            songWith(c, ui)
            snap("v181-dex-io-workspace")
        } finally {
            c.stop()
        }
    }
}
