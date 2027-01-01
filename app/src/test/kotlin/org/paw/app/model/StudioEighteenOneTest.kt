package org.paw.app.model

import java.io.File
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.paw.app.*
import org.paw.app.snap.ShadowEngine
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * Comprehensive verification suite for NôS Studio 0.18.1:
 *  - Independent Recording Input & Playback Output routing (USB mic + BT stereo media, no SCO)
 *  - Requested vs active route verification, mismatch warnings, disconnect take protection
 *  - Per-(input->output) recording alignment, non-double-counted BT latency, reversible take shift
 *  - NOSFX v1 copy/paste exchange across all 24 built-in effects, strict validation, preview, undo
 *  - Published schema/reference drift check against NosFxCatalog
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], shadows = [ShadowEngine::class])
class StudioEighteenOneTest {

    private lateinit var app: android.app.Application

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        ShadowEngine.reset()
        app.getSharedPreferences("paw", 0).edit().clear().commit()
        val f = AppPrefs::class.java.getDeclaredField("instance")
        f.isAccessible = true
        f.set(null, null)
    }

    private fun newController(song: Song = defaultSong()): SongController {
        val dir = File(app.cacheDir, "v181-test-${System.nanoTime()}").apply { mkdirs() }
        val store = ProjectStore(app)
        store.save(dir, song)
        val c = SongController(app, store, dir, song)
        c.start()
        val deadline = System.currentTimeMillis() + 3000L
        while (c.catalog.isEmpty() && System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        return c
    }

    private fun defaultSong(): Song = Song(
        name = "Test Session",
        tempoBpm = 124f,
        projectKey = 9,
        projectScale = 2,
        tracks = listOf(
            Track(
                id = 1,
                name = "Lead Vocal",
                armed = true,
                inputMode = INPUT_CH1,
                monitor = true,
                effects = listOf(
                    Effect("builtin:nos_ess", listOf(6800f, -30f, 9f, 2.1f, 1.5f, 50f, 0f)),
                    Effect("builtin:paw_comp", listOf(-22f, 4f, 10f, 95f, 3.5f)),
                    Effect("builtin:nos_color", listOf(0f, 48f, -15f, 180f, 7000f, 50f, 0f, 1f, 1f)),
                    Effect("builtin:aw_galactic", listOf(78f, 38f, 30f, 60f, -1.5f), mix = 0.30f),
                ),
            ),
            Track(
                id = 2,
                name = "Instrumental",
                clips = listOf(Clip(2, "audio/beat.wav", 0, 288000, 0)),
            ),
        ),
    )

    // =========================================================================
    // FEATURE 1: INDEPENDENT AUDIO ROUTING, BLUETOOTH MEDIA & ALIGNMENT
    // =========================================================================

    @Test
    fun allSixRouteCombinationsOpenExpectedStreamsAndMonitoringPolicy() {
        val c = newController()
        try {
            // 1. USB mic -> Bluetooth stereo output: must request Media output (no SCO) & auto-disable software monitoring
            c.setInputRoute("usb:JLab GO Talk")
            c.setOutputRoute("bt:AfterShokz Aeropex")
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
                resolveDeviceLabel = { id, _ -> if (id == 101) "JLab GO Talk (Mic)" else "AfterShokz Aeropex (Stereo)" },
            )
            assertEquals(101, ShadowEngine.lastInputId)
            assertEquals(202, ShadowEngine.lastOutputId)
            assertTrue("Bluetooth stereo must use Media/Music path (no SCO)", ShadowEngine.lastPreferMedia)
            assertFalse("Software monitoring must auto-disable for USB mic + BT stereo", c.song.track(1)!!.monitor)

            // User can still independently toggle software monitoring back on/off
            c.setMonitor(1, true)
            assertTrue("User must remain free to enable software monitoring manually", c.song.track(1)!!.monitor)
            c.setMonitor(1, false)
            assertFalse(c.song.track(1)!!.monitor)

            // 2. USB mic -> USB output (low-latency wired path)
            c.openStreams(101, 102, InputDevice.Usb("Focusrite"), "usb:Focusrite", "usb:Focusrite")
            assertFalse(ShadowEngine.lastPreferMedia)
            assertEquals(101, ShadowEngine.lastInputId)
            assertEquals(102, ShadowEngine.lastOutputId)

            // 3. Phone mic -> Bluetooth stereo output
            c.openStreams(10, 202, InputDevice.Mic, "bt:AfterShokz Aeropex", "mic")
            assertTrue(ShadowEngine.lastPreferMedia)
            assertEquals(10, ShadowEngine.lastInputId)
            assertEquals(202, ShadowEngine.lastOutputId)

            // 4. Phone mic -> Wired headphones
            c.openStreams(10, 30, InputDevice.Mic, "wired:Headphones", "mic")
            assertFalse(ShadowEngine.lastPreferMedia)

            // 5. Phone mic -> Phone speaker (monitoring forced off to avoid feedback)
            c.setMonitor(1, true)
            c.openStreams(10, 0, InputDevice.Mic, "speaker", "mic")
            assertFalse("Phone speaker must disable software monitoring", c.song.track(1)!!.monitor)

            // 6. System Default -> System Default
            c.openStreams(0, 0, InputDevice.Mic, "", "")
            assertEquals(0, ShadowEngine.lastInputId)
            assertEquals(0, ShadowEngine.lastOutputId)
        } finally {
            c.stop()
        }
    }

    @Test
    fun requestedVsActualRouteVerificationDistinguishesPendingVerifiedAndMismatch() {
        val c = newController()
        try {
            ShadowEngine.transport = TRANSPORT_STOPPED
            ShadowEngine.outSampleRate = 48000
            ShadowEngine.inSampleRate = 44100
            ShadowEngine.outLatencyMs = 162.5f
            ShadowEngine.inLatencyMs = 14.0f
            ShadowEngine.driftPpm = 11.4f

            val labels = mapOf(101 to "JLab GO Talk (Mic)", 202 to "AfterShokz (Stereo)", 99 to "Phone Speaker")
            c.setInputRoute("usb:JLab GO Talk")
            c.setOutputRoute("bt:AfterShokz")
            c.openStreams(
                inputDeviceId = 101,
                outputDeviceId = 202,
                input = InputDevice.Usb("JLab GO Talk"),
                outputRoute = "bt:AfterShokz",
                inputRouteKey = "usb:JLab GO Talk",
                requestedInputKey = "usb:JLab GO Talk",
                requestedInputLabel = "JLab GO Talk (Mic)",
                requestedOutputKey = "bt:AfterShokz",
                requestedOutputLabel = "AfterShokz (Stereo)",
                resolveDeviceLabel = { id, _ -> labels[id] ?: "Device #$id" },
            )
            // Stopped -> pending verification (never claims verified before audio runs)
            assertEquals(RouteMatchStatus.Pending, c.routeState.inputStatus)
            assertEquals(RouteMatchStatus.Pending, c.routeState.outputStatus)
            assertEquals(44100, c.routeState.inSampleRate)
            assertEquals(48000, c.routeState.outSampleRate)
            assertEquals(11.4f, c.routeState.driftPpm, 0.05f)

            // Playing with matching device IDs -> Verified
            ShadowEngine.transport = TRANSPORT_PLAYING
            c.pollEngine()
            c.refreshRouteDiagnostics()
            assertEquals(RouteMatchStatus.Verified, c.routeState.inputStatus)
            assertEquals(RouteMatchStatus.Verified, c.routeState.outputStatus)
            assertEquals("JLab GO Talk (Mic)", c.routeState.activeInputLabel)
            assertEquals("AfterShokz (Stereo)", c.routeState.activeOutputLabel)

            // Android silently reroutes output to Phone Speaker (ID 99) -> Mismatch detected!
            ShadowEngine.overrideActualOutId = 99
            c.refreshRouteDiagnostics()
            assertEquals(RouteMatchStatus.Mismatch, c.routeState.outputStatus)
            assertEquals("Phone Speaker", c.routeState.activeOutputLabel)
        } finally {
            c.stop()
        }
    }

    @Test
    fun missingExplicitUsbInputNeverSilentlyRecordsThroughPhoneMic() {
        val c = newController()
        try {
            c.setInputRoute("usb:JLab GO Talk")
            c.setOutputRoute("bt:AfterShokz")
            c.openStreams(
                inputDeviceId = 0,
                outputDeviceId = 202,
                input = InputDevice.Mic,
                outputRoute = "bt:AfterShokz",
                inputRouteKey = "usb:JLab GO Talk",
                requestedInputKey = "usb:JLab GO Talk",
                requestedInputLabel = "JLab GO Talk (Mic)",
                requestedOutputKey = "bt:AfterShokz",
                requestedOutputLabel = "AfterShokz (Stereo)",
                missingInput = true,
            )
            assertEquals(RouteMatchStatus.Missing, c.routeState.inputStatus)
            c.toggleRecord()
            assertFalse("Must refuse recording rather than silently using phone/BT mic", c.status.recording)
            val msg = c.message.orEmpty()
            assertTrue(
                "Error message should tell user why recording was blocked: $msg",
                msg.contains("disconnect", ignoreCase = true) ||
                    msg.contains("not connected", ignoreCase = true) ||
                    msg.contains("JLab", ignoreCase = true) ||
                    msg.contains("input", ignoreCase = true),
            )
        } finally {
            c.stop()
        }
    }

    @Test
    fun disconnectDuringRecordingProtectsTakeStopsPlaybackAndAllowsReconnection() {
        val c = newController()
        try {
            c.setInputRoute("usb:JLab GO Talk")
            c.setOutputRoute("bt:AfterShokz")
            c.openStreams(
                inputDeviceId = 101,
                outputDeviceId = 202,
                input = InputDevice.Usb("JLab GO Talk"),
                outputRoute = "bt:AfterShokz",
                inputRouteKey = "usb:JLab GO Talk",
                requestedInputKey = "usb:JLab GO Talk",
                requestedInputLabel = "JLab GO Talk (Mic)",
                requestedOutputKey = "bt:AfterShokz",
                requestedOutputLabel = "AfterShokz (Stereo)",
            )
            // Simulate active recording with 96,000 captured frames ready to flush on disconnect
            ShadowEngine.recording = true
            ShadowEngine.transport = TRANSPORT_PLAYING
            ShadowEngine.recStartFrame = 48000L
            ShadowEngine.recFrames = 96000L
            c.pollEngine()
            assertTrue(c.status.recording)

            // Hardware disconnects mid-take (falling back to phone speaker): engine finalizes take synchronously
            ShadowEngine.recordResult = Pair(
                longArrayOf(48000L, 0L, 1L, 1L, 1L, 96000L),
                arrayOf("audio/take-jlab-01.wav"),
            )
            c.handleDeviceDisconnect(fallbackToSpeaker = true)
            assertTrue("Must flush active recording synchronously before tearing down stream", ShadowEngine.finishSyncCalled)
            assertEquals(TRANSPORT_STOPPED, ShadowEngine.transport)
            assertFalse(c.song.track(1)!!.monitor)
            assertEquals("Recorded take must be preserved on track", 1, c.song.track(1)!!.clips.size)
            assertEquals("audio/take-jlab-01.wav", c.song.track(1)!!.clips.single().take)

            // Reconnection without app restart restores the selected USB + BT route
            val prevTick = c.routeReopenTick
            c.retryAudioRoute()
            assertEquals(prevTick + 1, c.routeReopenTick)
            c.openStreams(
                inputDeviceId = 105,
                outputDeviceId = 209,
                input = InputDevice.Usb("JLab GO Talk"),
                outputRoute = "bt:AfterShokz",
                inputRouteKey = "usb:JLab GO Talk",
                requestedInputKey = "usb:JLab GO Talk",
                requestedInputLabel = "JLab GO Talk (Mic)",
                requestedOutputKey = "bt:AfterShokz",
                requestedOutputLabel = "AfterShokz (Stereo)",
            )
            ShadowEngine.transport = TRANSPORT_PLAYING
            c.pollEngine()
            c.refreshRouteDiagnostics()
            assertEquals(RouteMatchStatus.Verified, c.routeState.inputStatus)
            assertEquals(RouteMatchStatus.Verified, c.routeState.outputStatus)
        } finally {
            c.stop()
        }
    }

    @Test
    fun recordingAlignmentNeverDoubleCountsBluetoothLatencyAndShiftIsReversible() {
        val prefs = AppPrefs.of(app)
        val inKey = "usb:JLab GO Talk"
        val outKey = "bt:AfterShokz"
        val pair = routePairKey(inKey, outKey)

        // 1. Measured latency (175 ms = 8400 frames @ 48 kHz) preferred without double-counting BT estimate
        val measuredPlan = Latency.plan(app, inKey, outKey, reportedFrames = 8400, sampleRate = 48000)
        assertEquals(LatencySource.Measured, measuredPlan.baseSource)
        assertEquals(175.0f, measuredPlan.baseMs, 0.01f)
        assertEquals(8400L, measuredPlan.baseFrames)

        // 2. When no measurement exists on BT, uses honest 180 ms estimated fallback
        val estPlan = Latency.plan(app, inKey, outKey, reportedFrames = 0, sampleRate = 48000)
        assertEquals(LatencySource.Estimated, estPlan.baseSource)
        assertEquals(180f, estPlan.baseMs, 0.1f)

        // 3. Manual offset persists per route pair and moves late takes earlier (-ms) / early takes later (+ms)
        prefs.setManualOffsetMs(pair, -20f)
        assertEquals(-20f, prefs.manualOffsetMs(pair), 0.01f)
        assertEquals(0f, prefs.manualOffsetMs(routePairKey(inKey, "wired:Headphones")), 0.01f)
        val shiftedEarly = Latency.plan(app, inKey, outKey, reportedFrames = 8400, sampleRate = 48000)
        assertEquals(9360L, shiftedEarly.totalLeftShiftFrames)

        prefs.setManualOffsetMs(pair, +20f)
        val shiftedLate = Latency.plan(app, inKey, outKey, reportedFrames = 8400, sampleRate = 48000)
        assertEquals(7440L, shiftedLate.totalLeftShiftFrames)

        // 4. 1-tap reversible shift on last recorded take preserves original WAV and supports undo
        val c = newController()
        try {
            prefs.setManualOffsetMs(pair, 0f)
            c.setInputRoute(inKey)
            c.setOutputRoute(outKey)
            c.openStreams(101, 202, InputDevice.Usb("JLab GO Talk"), outKey, inKey)
            ShadowEngine.recording = true
            c.pollEngine()
            ShadowEngine.recordResult = Pair(longArrayOf(48000L, 0L, 1L, 1L, 1L, 96000L), arrayOf("audio/take-align.wav"))
            c.handleDeviceDisconnect(fallbackToSpeaker = false)
            val originalStart = c.song.track(1)!!.clips.single().start
            val originalTake = c.song.track(1)!!.clips.single().take

            c.setManualOffsetMsForCurrentRoute(-25f)
            assertTrue(c.applyOffsetDeltaToLastTake(-25f))
            val afterShift = c.song.track(1)!!.clips.single()
            assertEquals("Original WAV file must be preserved untouched", originalTake, afterShift.take)
            assertEquals("Negative offset shifts late take earlier by 1200 frames at 48kHz", originalStart - 1200L, afterShift.start)

            c.undo()
            assertEquals("Undo must restore original clip position", originalStart, c.song.track(1)!!.clips.single().start)
        } finally {
            c.stop()
        }
    }

    // =========================================================================
    // FEATURE 2: NOSFX v1 CLIPBOARD EXCHANGE, VALIDATION & DRIFT DETECTION
    // =========================================================================

    @Test
    fun allTwentyFourBuiltinEffectsMatchEngineCatalogAndRoundTripLosslessly() {
        val engineCatalog = parseEffectCatalog(Engine.scanEffects(""))
        assertEquals("Catalog must cover all 24 built-in processors", 24, NosFxCatalog.effects.size)

        val byEngineId = engineCatalog.associateBy { it.id }
        for (spec in NosFxCatalog.effects) {
            val enginePlugin = byEngineId[spec.id]
            assertNotNull("Engine catalog missing ${spec.id}", enginePlugin)
            assertEquals("Port count mismatch for ${spec.id}", enginePlugin!!.ports.size, spec.params.size)
            for (p in spec.params) {
                val ep = enginePlugin.ports[p.portIndex]
                assertEquals("Min mismatch for ${spec.id}.${p.id}", ep.min, p.min, 1e-3f)
                assertEquals("Max mismatch for ${spec.id}.${p.id}", ep.max, p.max, 1e-3f)
            }

            val values = spec.params.mapIndexed { idx, p ->
                when (p.type) {
                    NosParamType.Boolean -> if (idx % 2 == 0) 1f else 0f
                    NosParamType.Enum -> (idx % p.enumValues.size).toFloat()
                    NosParamType.Integer -> ((p.min.toInt() + p.max.toInt()) / 2).toFloat()
                    NosParamType.Number -> when (idx % 3) {
                        0 -> p.min
                        1 -> p.max
                        else -> ((p.min + p.max) * 0.5f)
                    }
                }
            }
            val orig = Effect(spec.id, values, bypass = (spec.id.hashCode() % 2 == 0), mix = 0.65f)
            val track = Track(1, "Vocal", effects = listOf(orig))
            val song = Song(name = "RoundTrip", tracks = listOf(track))

            val json = NosFxCodec.exportTrack(track, song, presetName = "Test ${spec.name}")
            assertFalse("Export must never contain private paths", json.contains("/storage/") || json.contains(".wav"))

            val parsed = NosFxCodec.parse(json)
            assertTrue("Parse failed for ${spec.id}: $parsed", parsed is NosFxParseResult.Valid)
            val doc = (parsed as NosFxParseResult.Valid).document
            assertEquals(1, doc.effects.size)
            val rt = doc.effects.single().effect
            assertEquals(orig.pluginId, rt.pluginId)
            assertEquals(orig.bypass, rt.bypass)
            assertEquals(orig.mix, rt.mix, 1e-3f)
            assertEquals(orig.values.size, rt.values.size)
            for (i in orig.values.indices) {
                assertEquals("Round-trip mismatch for ${spec.id} port $i", orig.values[i], rt.values[i], 1e-3f)
            }
            assertTrue("Round-tripped ${spec.id} must be compatible with engine", compatibleChain(listOf(rt), engineCatalog))
        }
    }

    @Test
    fun duplicateInstancesOptionalSectionsAndMarkdownFencesWorkCorrectly() {
        val c = newController()
        try {
            c.enableTune(1)
            val tuneBefore = c.song.track(1)!!.effects.first()
            c.applyNosFxImport(1, (NosFxCodec.parse(NosFxCatalog.SINGLE_EFFECT_EXAMPLE) as NosFxParseResult.Valid).document, NosFxApplyMode.Replace)
            // Omitting vocal_tune in NOSFX keeps existing Vocal Tune unchanged!
            assertEquals(tuneBefore, c.song.track(1)!!.effects.first())

            val fenced = """
                Here is your requested dual-stage vocal coloration chain:
                ```json
                {
                  "format": "NOSFX",
                  "version": 1,
                  "name": "Dual Color + Pocket",
                  "vocal_tune": {
                    "enabled": true,
                    "wet_pct": 100,
                    "follow_project_key": false,
                    "params": {
                      "key": "A",
                      "scale": "NaturalMinor",
                      "strength_pct": 78,
                      "retune_ms": 30,
                      "humanize_pct": 55,
                      "tolerance_ct": 10,
                      "preserve_formants": true,
                      "formant_shift_st": 0,
                      "engine": "StudioPSOLA"
                    }
                  },
                  "vocal_pocket": {
                    "enabled": true,
                    "mode": "Presence",
                    "depth_db": 4,
                    "source_track_name": "Instrumental"
                  },
                  "effects": [
                    { "id": "builtin:nos_color", "enabled": true, "params": { "mode": "Tape", "drive_pct": 35 } },
                    { "id": "builtin:nos_color", "enabled": true, "wet_pct": 80, "params": { "mode": "Tube", "drive_pct": 62 } }
                  ]
                }
                ```
                Let me know how it sounds!
            """.trimIndent()

            val parsed = NosFxCodec.parse(fenced)
            assertTrue("Markdown fence must parse cleanly: $parsed", parsed is NosFxParseResult.Valid)
            val doc = (parsed as NosFxParseResult.Valid).document
            assertEquals(2, doc.effects.size)
            assertTrue("Omitted params should be recorded in defaultedParams", doc.effects[0].defaultedParams.contains("mix_pct"))

            assertTrue(c.applyNosFxImport(1, doc, NosFxApplyMode.Replace))
            val updated = c.song.track(1)!!
            assertEquals(3, updated.effects.size)
            assertEquals("builtin:nos_tune", updated.effects[0].pluginId)
            assertEquals(9f, updated.effects[0].values[0], 1e-4f)
            assertEquals(2f, updated.effects[0].values[1], 1e-4f)
            assertEquals(35f, updated.effects[1].values[1], 1e-4f)
            assertEquals(62f, updated.effects[2].values[1], 1e-4f)
            assertEquals(0.80f, updated.effects[2].mix, 1e-3f)
            assertEquals(2, updated.pocketSource)
            assertEquals(4, updated.pocketDepth)

            val missingSrcJson = """
                {
                  "format": "NOSFX",
                  "version": 1,
                  "name": "Missing Pocket Source",
                  "vocal_pocket": { "enabled": true, "mode": "Broadband", "depth_db": 5, "source_track_name": "Nonexistent Beat" },
                  "effects": [ { "id": "builtin:paw_comp", "params": { "threshold_db": -20 } } ]
                }
            """.trimIndent()
            val missingDoc = (NosFxCodec.parse(missingSrcJson) as NosFxParseResult.Valid).document
            val prev = c.previewNosFxImport(1, missingDoc, NosFxApplyMode.Replace)
            assertFalse(prev.pocketWillUpdate)
            assertTrue(prev.warnings.any { it.contains("Nonexistent Beat") })
            assertTrue(c.applyNosFxImport(1, missingDoc, NosFxApplyMode.Replace))
            assertEquals("Existing pocketSource must remain untouched when source_track_name is missing", 2, c.song.track(1)!!.pocketSource)
            assertEquals(4, c.song.track(1)!!.pocketDepth)
        } finally {
            c.stop()
        }
    }

    @Test
    fun invalidPayloadsAreStrictlyRejectedWithoutClampingOrModifyingProject() {
        val cases = listOf(
            "empty" to "   ",
            "malformed json" to "{ \"format\": \"NOSFX\"",
            "wrong format" to """{"format":"OTHER","version":1,"effects":[{"id":"builtin:paw_comp"}]}""",
            "unsupported version" to """{"format":"NOSFX","version":2,"effects":[{"id":"builtin:paw_comp"}]}""",
            "float version" to """{"format":"NOSFX","version":1.5,"effects":[{"id":"builtin:paw_comp"}]}""",
            "unknown top key" to """{"format":"NOSFX","version":1,"rogue":true,"effects":[{"id":"builtin:paw_comp"}]}""",
            "empty effects" to """{"format":"NOSFX","version":1,"effects":[]}""",
            "unknown effect id" to """{"format":"NOSFX","version":1,"effects":[{"id":"builtin:fake_fx"}]}""",
            "tune inside effects" to """{"format":"NOSFX","version":1,"effects":[{"id":"builtin:nos_tune"}]}""",
            "unknown param" to """{"format":"NOSFX","version":1,"effects":[{"id":"builtin:paw_comp","params":{"magic":10}}]}""",
            "out of range never clamped" to """{"format":"NOSFX","version":1,"effects":[{"id":"builtin:nos_color","params":{"drive_pct":150}}]}""",
            "wrong type string for number" to """{"format":"NOSFX","version":1,"effects":[{"id":"builtin:paw_comp","params":{"ratio":"4"}}]}""",
            "wrong type int for boolean" to """{"format":"NOSFX","version":1,"effects":[{"id":"builtin:nos_color","params":{"auto_level":1}}]}""",
            "invalid enum" to """{"format":"NOSFX","version":1,"effects":[{"id":"builtin:nos_color","params":{"mode":"Fuzz"}}]}""",
            "out of range wet_pct" to """{"format":"NOSFX","version":1,"effects":[{"id":"builtin:paw_comp","wet_pct":120}]}""",
            "multiple code fences" to "```json\n{\"format\":\"NOSFX\",\"version\":1,\"effects\":[{\"id\":\"builtin:paw_comp\"}]}\n```\n```json\n{}\n```",
            "exceeds 32 effects" to buildString {
                append("""{"format":"NOSFX","version":1,"effects":[""")
                append((1..33).joinToString(",") { """{"id":"builtin:paw_comp"}""" })
                append("]}")
            },
            "exceeds 64KB size" to ("""{"format":"NOSFX","version":1,"name":"x","effects":[{"id":"builtin:paw_comp"}]}""" + " ".repeat(70_000)),
        )

        for ((label, payload) in cases) {
            val res = NosFxCodec.parse(payload)
            assertTrue("Case '$label' MUST be rejected, got: $res", res is NosFxParseResult.Invalid)
            val errs = (res as NosFxParseResult.Invalid).errors
            assertTrue("Case '$label' must report at least one clear error", errs.isNotEmpty() && errs.first().isNotBlank())
        }
    }

    @Test
    fun endToEndCopyEditSingleParameterPasteApplyAndSingleStepUndoRedo() {
        val c = newController()
        try {
            val originalEffects = c.song.track(1)!!.effects
            val copied = c.exportTrackNosFx(1)!!
            assertTrue(copied.contains("\"drive_pct\": 48"))
            val edited = copied.replace("\"drive_pct\": 48", "\"drive_pct\": 72")
            val parsed = NosFxCodec.parse(edited) as NosFxParseResult.Valid
            val preview = c.previewNosFxImport(1, parsed.document, NosFxApplyMode.Replace)
            assertTrue(preview.canApply)
            assertEquals("Lead Vocal", preview.trackName)
            assertEquals(4, preview.resultingChain.size)

            assertTrue(c.applyNosFxImport(1, parsed.document, NosFxApplyMode.Replace))
            val appliedEffects = c.song.track(1)!!.effects
            assertEquals(originalEffects.size, appliedEffects.size)
            for (i in originalEffects.indices) {
                if (i == 2) {
                    assertEquals(72f, appliedEffects[i].values[1], 1e-4f)
                    for (p in originalEffects[i].values.indices) {
                        if (p != 1) assertEquals("Port $p should be untouched", originalEffects[i].values[p], appliedEffects[i].values[p], 1e-3f)
                    }
                } else {
                    assertEquals("Effect slot $i should be completely unchanged", originalEffects[i], appliedEffects[i])
                }
            }
            c.undo()
            assertEquals(originalEffects, c.song.track(1)!!.effects)
            c.redo()
            assertEquals(72f, c.song.track(1)!!.effects[2].values[1], 1e-4f)

            val singleDoc = (NosFxCodec.parse(NosFxCatalog.SINGLE_EFFECT_EXAMPLE) as NosFxParseResult.Valid).document
            assertTrue(c.applyNosFxImport(1, singleDoc, NosFxApplyMode.Append))
            assertEquals(5, c.song.track(1)!!.effects.size)
            assertEquals("builtin:nos_color", c.song.track(1)!!.effects.last().pluginId)

            val reopenDir = File(app.cacheDir, "v181-reopen-${System.nanoTime()}").apply { mkdirs() }
            val store = ProjectStore(app)
            store.save(reopenDir, c.song)
            val reopened = store.load(reopenDir)!!
            assertEquals(c.song.track(1)!!.effects, reopened.track(1)!!.effects)
        } finally {
            c.stop()
        }
    }

    @Test
    fun orphanedFxAutomationWarningBlocksUntilConfirmedAndUndoRestoresLane() {
        val song = defaultSong().let { s ->
            val t = s.track(1)!!.copy(
                automation = listOf(
                    AutoLane(
                        kind = AUTO_FX_PARAM,
                        slot = 3,
                        port = 0,
                        points = listOf(AutoPoint(0L, 40f), AutoPoint(48000L, 85f)),
                    ),
                ),
            )
            s.withTrack(t)
        }
        val c = newController(song)
        try {
            val singleDoc = (NosFxCodec.parse(NosFxCatalog.SINGLE_EFFECT_EXAMPLE) as NosFxParseResult.Valid).document
            val preview = c.previewNosFxImport(1, singleDoc, NosFxApplyMode.Replace)
            assertEquals(1, preview.orphanedAutomation.size)
            assertTrue(preview.orphanedAutomation.single().contains("Galactic"))

            assertFalse(c.applyNosFxImport(1, singleDoc, NosFxApplyMode.Replace, allowDropOrphanedAutomation = false))
            assertEquals(4, c.song.track(1)!!.effects.size)
            assertEquals(1, c.song.track(1)!!.automation.size)

            assertTrue(c.applyNosFxImport(1, singleDoc, NosFxApplyMode.Replace, allowDropOrphanedAutomation = true))
            assertEquals(1, c.song.track(1)!!.effects.size)
            assertEquals(0, c.song.track(1)!!.automation.size)

            c.undo()
            assertEquals(4, c.song.track(1)!!.effects.size)
            assertEquals(1, c.song.track(1)!!.automation.size)
        } finally {
            c.stop()
        }
    }

    @Test
    fun publishedNosFxExamplesSchemaAndReferenceStayInSyncWithCatalog() {
        val engineCatalog = parseEffectCatalog(Engine.scanEffects(""))

        for ((name, example) in listOf(
            "SINGLE_EFFECT_EXAMPLE" to NosFxCatalog.SINGLE_EFFECT_EXAMPLE,
            "FULL_VOCAL_CHAIN_EXAMPLE" to NosFxCatalog.FULL_VOCAL_CHAIN_EXAMPLE,
        )) {
            val parsed = NosFxCodec.parse(example)
            assertTrue("$name failed validation: $parsed", parsed is NosFxParseResult.Valid)
            val effects = (parsed as NosFxParseResult.Valid).document.effects.map { it.effect }
            assertTrue("$name incompatible with engine catalog", compatibleChain(effects, engineCatalog))
        }

        val compact = NosFxCatalog.compactAssistantReference()
        for (spec in NosFxCatalog.effects) {
            assertTrue("Compact reference missing ${spec.id}", compact.contains(spec.id))
        }

        val repoRoot = findRepoRoot()
        val schemaFile = File(repoRoot, "docs/NOSFX-schema-v1.json")
        val refFile = File(repoRoot, "docs/NOSFX-reference.md")
        val generatedSchema = NosFxCatalog.generateJsonSchema()
        val generatedRef = NosFxCatalog.generateReferenceMarkdown()

        if (System.getenv("NOSFX_UPDATE_DOCS") == "1" || System.getProperty("nosfx.updateDocs") == "true") {
            schemaFile.parentFile?.mkdirs()
            schemaFile.writeText(generatedSchema)
            refFile.writeText(generatedRef)
        }

        assertTrue("Missing committed ${schemaFile.path}", schemaFile.exists())
        assertTrue("Missing committed ${refFile.path}", refFile.exists())
        assertEquals(
            "docs/NOSFX-schema-v1.json drifted from NosFxCatalog! Re-run with -Dnosfx.updateDocs=true.",
            generatedSchema,
            schemaFile.readText(),
        )
        assertEquals(
            "docs/NOSFX-reference.md drifted from NosFxCatalog! Re-run with -Dnosfx.updateDocs=true.",
            generatedRef,
            refFile.readText(),
        )
    }

    private fun findRepoRoot(): File {
        var cur = File(System.getProperty("user.dir") ?: ".").canonicalFile
        repeat(5) {
            if (File(cur, "settings.gradle.kts").exists()) return cur
            cur = cur.parentFile ?: return cur
        }
        return File(System.getProperty("user.dir") ?: ".")
    }
}
