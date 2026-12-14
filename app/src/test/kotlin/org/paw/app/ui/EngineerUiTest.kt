package org.paw.app.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.paw.app.ExecutionReport
import org.paw.app.OperationEvent
import org.paw.app.OperationStage
import org.paw.app.RATE
import org.paw.app.Reading
import org.paw.app.Session
import org.paw.app.Version
import org.paw.app.model.Effect
import org.paw.app.snap.ShadowEngine
import org.paw.app.snap.SnapshotBase
import org.paw.app.snap.demoController
import org.paw.app.wavHeader
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

class EngineerUiTest : SnapshotBase() {

    private fun writeTestWav(file: File, seconds: Double = 0.5) {
        val frames = (RATE * seconds).toInt()
        val dataBytes = frames * 4
        val buf = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(wavHeader(dataBytes, RATE, 2))
        for (i in 0 until frames) {
            val s = (sin(2.0 * PI * 330.0 * i / RATE) * 10000.0).roundToInt().toShort()
            buf.putShort(s)
            buf.putShort(s)
        }
        file.writeBytes(buf.array())
    }

    @Test
    @Config(qualifiers = "w906dp-h1088dp-160dpi")
    fun reportDisplaysExecutionTraceAndAllowsAuditionAndReversibleCandidateApply() {
        val c = demoController(app) { ShadowEngine.transport = 0 }
        settle()
        val scope = MainScope()
        val desk = EngineerDesk(app, c, scope)
        val original = c.song
        val voxTrack = original.track(2)!!
        val eq7Info = c.catalog.single { it.id == "builtin:nos_eq7" }
        val compInfo = c.catalog.single { it.id == "builtin:paw_comp" }
        val eqVals = eq7Info.ports.map { it.def }.toMutableList().apply {
            this[0] = 1f; this[1] = 3f; this[2] = 90f
        }
        val compVals = compInfo.ports.map { it.def }.toMutableList().apply {
            this[0] = -18f; this[1] = 4f
        }
        val candidateSong = original.withTrack(
            voxTrack.copy(
                gain = 0.88f,
                effects = voxTrack.effects + listOf(
                    Effect("builtin:nos_eq7", eqVals),
                    Effect("builtin:paw_comp", compVals, mix = 0.85f),
                ),
            ),
        )
        val origWav = File(c.projectDir, "orig_preview.wav").also {
            writeTestWav(it)
            ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(it.absolutePath), ShadowMediaPlayer.MediaInfo(5000, 10))
        }
        val candWav = File(c.projectDir, "cand_preview.wav").also {
            writeTestWav(it)
            ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(it.absolutePath), ShadowMediaPlayer.MediaInfo(5000, 10))
        }

        val origVer = Version("Original", original, origWav, Reading(-18.2, 0.42, 0L, """{"estimatedPeakDB":-7.5}"""))
        val mixVer = Version("Mix", original, origWav, Reading(-18.2, 0.42, 0L, """{"estimatedPeakDB":-7.5}"""))
        val safeCand = Version(
            "Mix pass 1 (rejected by AI · safe to audition)",
            candidateSong,
            candWav,
            Reading(-16.8, 0.48, 0L, """{"estimatedPeakDB":-6.3}"""),
        )
        val exec = ExecutionReport(
            proposed = 4,
            parsed = 4,
            invalid = 1,
            attempted = 3,
            rendered = 3,
            rejected = 3,
            accepted = 0,
            recoveryTurns = 1,
            events = listOf(
                OperationEvent("Mix pass 1", 1, "add", 2, "builtin:nos_eq7", 2, 0, 0.0, "Vox #2 · Parametric EQ [2] added", OperationStage.Rejected, "Listening review rejected Mix pass 1"),
                OperationEvent("Mix pass 1", 2, "set", 2, "builtin:nos_eq7", 2, 2, 90.0, "Vox #2 · Parametric EQ [2] Freq 60.0 → 90.0", OperationStage.Rejected, "Listening review rejected Mix pass 1"),
                OperationEvent("Mix pass 1", 3, "add", 2, "builtin:paw_comp", 3, 0, 0.0, "Vox #2 · Compressor [3] added", OperationStage.Rejected, "Listening review rejected Mix pass 1"),
                OperationEvent("Mix pass 1", 4, "set", 2, "builtin:nos_eq7", 2, 3, 99.0, "set builtin:nos_eq7", OperationStage.Invalid, "Port 3 value 99.0 out of range [-18.0, 18.0]."),
            ),
            failureReasons = listOf(
                "Edit #4 (set track=2 plugin='builtin:nos_eq7'): Port 3 value 99.0 out of range [-18.0, 18.0].",
                "Listening review rejected Mix pass 1 (verdict=reject).",
            ),
        )
        desk.page = 1
        desk.report = Session(
            versions = listOf(origVer, mixVer),
            notes = listOf(
                "Mix · Assessment: Lead vocal benefits from 90 Hz HPF and subtle warmth.",
                "Recoverable Float32 source overs (not waveform-clipped) on track #2 ('Vox', role=vocal) [unprocessed source file (float32)]: 120 frames above 0 dBFS.",
                "Mix outcome · Attempted improvements rejected after evaluation",
                "gemini-3.5-flash-lite · 3 requests · 42000 in · 950 out",
            ),
            changes = emptyList(),
            regions = emptyList(),
            candidates = listOf(safeCand),
            execution = exec,
        )

        content { EngineerSurface(desk, {}) { _, _ -> } }
        settle()

        // Verify source headroom diagnostics, safe candidate controls, and operation execution trace are visible.
        compose.onNodeWithText("Source audio headroom & clipping diagnostics").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Safe rendered candidates  /  not auto-applied").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Apply candidate").performScrollTo().assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithText("Operation execution trace").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(exec.summaryLine()).performScrollTo().assertIsDisplayed()
        compose.onNode(hasText("Listening review rejected Mix pass 1", substring = true)).performScrollTo().assertIsDisplayed()

        // Audition the safe candidate via its Listen button (third Listen button: Original, Mix, Candidate).
        val listenButtons = compose.onAllNodesWithText("Listen")
        listenButtons[2].performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(safeCand.name, desk.listening)
        }
        compose.onNodeWithText("Stop").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals("", desk.listening)
        }

        // Apply the safe candidate directly from the Android UI and verify reversible Undo.
        compose.onNodeWithText("Apply candidate").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(candidateSong.track(2)!!.effects, c.song.track(2)!!.effects)
            assertEquals(0.88f, c.song.track(2)!!.gain, 0.001f)
            assertTrue(desk.progress.contains("Restored ${safeCand.name}"))
            assertTrue(c.canUndo)
            c.undo()
            assertEquals(original, c.song)
        }

        // Expand Measurements & decision history and verify per-operation execution log is displayed.
        compose.onNodeWithText("Measurements & decision history").performScrollTo().performClick()
        compose.onNodeWithText("Per-operation execution log (4)").performScrollTo().assertIsDisplayed()
        compose.onNode(hasText("[Mix pass 1 #1] Rejected:", substring = true)).performScrollTo().assertIsDisplayed()
        compose.onNode(hasText("[Mix pass 1 #4] Invalid:", substring = true)).performScrollTo().assertIsDisplayed()

        scope.cancel()
        c.stop()
    }
}
