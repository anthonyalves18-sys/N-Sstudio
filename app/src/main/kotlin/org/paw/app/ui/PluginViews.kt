package org.paw.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.tanh
import kotlinx.coroutines.delay
import org.paw.app.Engine
import org.paw.app.SongController
import org.paw.app.TRANSPORT_STOPPED
import org.paw.app.model.Effect
import org.paw.app.model.PluginInfo
import org.paw.app.model.Track

/**
 * Purpose-built Modern Industrial desktop interfaces for NôS Studio's native vocal and mix effects.
 * Each plugin uses a layout tailored to its acoustic role while sharing the cohesive NôS
 * material system (SERIES-C layered chassis, Concept A machined hardware, Concept B analytical bays).
 * Every visualization reflects actual live DSP telemetry or deterministic parameter geometry.
 */
@Composable
internal fun PurposeBuiltPluginView(
    c: SongController,
    track: Track,
    index: Int,
    plugin: PluginInfo,
    fx: Effect,
    shallow: Boolean,
): Boolean {
    val id = track.id
    val knob = if (shallow) 48.dp else 54.dp
    when (plugin.id) {
        "builtin:paw_comp" -> {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                if (shallow || maxWidth < 510.dp) {
                    // In a short dock keep every parameter and the live GR visible at once.
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        ReductionMeter(c, id, index)
                        KnobStrip(c, id, index, plugin, fx, listOf(0, 1, 2, 3, 4),
                            dial = if (shallow) 52.dp else 62.dp)
                    }
                } else {
                    CompressorView(c, id, index, plugin, fx)
                }
            }
            return true
        }
        "builtin:nos_soothe" -> {
            ResonanceSuppressorView(c, id, index, plugin, fx, knob)
            return true
        }
        "builtin:nos_dyneq" -> {
            DynamicEqView(c, id, index, plugin, fx, knob)
            return true
        }
        "builtin:nos_air" -> {
            HarmonicExciterView(c, id, index, plugin, fx, shallow)
            return true
        }
        "builtin:nos_doubler" -> {
            VocalDoublerView(c, id, index, plugin, fx, shallow)
            return true
        }
        "builtin:nos_mbcomp" -> {
            MultibandDynamicsView(c, id, index, plugin, fx, if (shallow) 42.dp else 46.dp)
            return true
        }
        "builtin:nos_formant" -> {
            FormantShifterView(c, id, index, plugin, fx, shallow)
            return true
        }
        "builtin:nos_sat" -> {
            SaturationView(c, id, index, plugin, fx, shallow)
            return true
        }
        "builtin:nos_ess" -> {
            DeEsserView(c, id, index, plugin, fx, shallow)
            return true
        }
        "builtin:paw_limiter" -> {
            LimiterView(c, id, index, plugin, fx, shallow)
            return true
        }
        "builtin:paw_delay" -> {
            DelayView(c, id, index, plugin, fx, shallow)
            return true
        }
        "builtin:paw_reverb" -> {
            ReverbView(c, id, index, plugin, fx, shallow)
            return true
        }
        "builtin:aw_drive" -> {
            AwDriveView(c, id, index, plugin, fx, shallow)
            return true
        }
        "builtin:aw_density3" -> {
            AwDensity3View(c, id, index, plugin, fx, shallow)
            return true
        }
        "builtin:aw_galactic" -> {
            AwGalacticView(c, id, index, plugin, fx, shallow)
            return true
        }
        "builtin:aw_galactic_vibe" -> {
            AwGalacticVibeView(c, id, index, plugin, fx, shallow)
            return true
        }
        "builtin:dsp_chorus" -> {
            DspChorusView(c, id, index, plugin, fx, shallow)
            return true
        }
        "builtin:dsp_decimator" -> {
            DspDecimatorView(c, id, index, plugin, fx, shallow)
            return true
        }
        "builtin:nos_color" -> {
            VocalColorView(c, id, index, plugin, fx, shallow)
            return true
        }
        else -> return false
    }
}

@Composable
private fun DeckSection(
    title: String,
    modifier: Modifier = Modifier,
    recessed: Boolean = false,
    showFasteners: Boolean = false,
    trailing: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    IndustrialDeck(
        modifier = modifier,
        recessed = recessed,
        showFasteners = showFasteners,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
    ) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(title.uppercase(), style = LabelStyle.copy(fontSize = 9.sp, letterSpacing = 1.3.sp, color = Colors.dim))
                if (trailing != null) {
                    Text(trailing, style = MonoDimStyle.copy(fontSize = 10.sp, color = Colors.dim))
                }
            }
            content()
        }
    }
}

@Composable
private fun KnobStrip(
    c: SongController,
    id: Int,
    index: Int,
    plugin: PluginInfo,
    fx: Effect,
    ports: List<Int>,
    dial: Dp,
    accent: Color = Colors.accent,
    style: KnobStyle = KnobStyle.SculptedIndustrial,
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
        for (p in ports) {
            val port = plugin.ports.getOrNull(p) ?: continue
            PortRow(c, id, index, p, port, fx.values.getOrElse(p) { port.def }, dial = dial, accent = accent, knobStyle = style)
        }
    }
}

// -------------------------------------------- Compressor (SERIES-C + Concept A Metering) --

@Composable
private fun CompressorView(c: SongController, id: Int, index: Int, plugin: PluginInfo, fx: Effect) {
    val thr = fx.values.getOrElse(0) { -15f }
    val ratio = fx.values.getOrElse(1) { 4f }.coerceAtLeast(1f)
    val makeup = fx.values.getOrElse(4) { 0f }
    val grid = Colors.line.copy(alpha = 0.45f)
    val accent = Colors.accent
    val warn = Colors.warn
    val primaryKnob = 80.dp
    val secondaryKnob = 58.dp

    // Asymmetric split chassis (Concept C): Left optical core + output; Right primary + envelope decks
    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        // LEFT COLUMN: Recessed optical bay (Transfer Curve + Concept A segmented GR) + Output deck
        Column(Modifier.width(236.dp).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            RecessedOpticalWell(Modifier.fillMaxWidth().weight(1f), contentPadding = PaddingValues(8.dp)) {
                Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("TRANSFER CURVE", style = LabelStyle.copy(fontSize = 10.sp, color = Colors.dim))
                            Text("%.1f : 1".format(ratio), style = MonoDimStyle.copy(fontSize = 9.5.sp, color = accent))
                        }
                        Canvas(Modifier.fillMaxWidth().weight(1f).heightIn(min = 104.dp)) {
                            val w = size.width
                            val h = size.height
                            fun xOf(db: Float) = ((db + 60f) / 60f).coerceIn(0f, 1f) * w
                            fun yOf(db: Float) = (1f - ((db + 60f) / 60f).coerceIn(0f, 1f)) * h
                            // Subtle 12 dB reference grid
                            for (db in listOf(-48f, -36f, -24f, -12f)) {
                                drawLine(grid, Offset(xOf(db), 0f), Offset(xOf(db), h), 0.8.dp.toPx())
                                drawLine(grid, Offset(0f, yOf(db)), Offset(w, yOf(db)), 0.8.dp.toPx())
                            }
                            // 1:1 unity reference
                            drawLine(
                                Color.White.copy(alpha = 0.16f),
                                Offset(0f, h),
                                Offset(w, 0f),
                                1.dp.toPx(),
                                pathEffect = PathEffect.dashPathEffect(floatArrayOf(5f, 4f)),
                            )
                            val tx = xOf(thr)
                            val ty = yOf(thr)
                            val outAtZero = thr + (0f - thr) / ratio
                            // Shaded compression reduction zone
                            val shade = Path().apply {
                                moveTo(tx, ty)
                                lineTo(w, 0f)
                                lineTo(w, yOf(outAtZero))
                                close()
                            }
                            drawPath(shade, accent.copy(alpha = 0.13f))
                            // Threshold crosshairs
                            drawLine(warn.copy(alpha = 0.55f), Offset(tx, 0f), Offset(tx, h), 1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(3f, 3f)))
                            drawLine(warn.copy(alpha = 0.30f), Offset(0f, ty), Offset(w, ty), 1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(3f, 3f)))
                            // Optional makeup-compensated trace
                            if (abs(makeup) > 0.1f) {
                                val mkPath = Path().apply {
                                    moveTo(0f, yOf((-60f + makeup).coerceAtMost(0f)))
                                    lineTo(tx, yOf((thr + makeup).coerceAtMost(0f)))
                                    lineTo(w, yOf((outAtZero + makeup).coerceAtMost(0f)))
                                }
                                drawPath(mkPath, Color.White.copy(alpha = 0.24f), style = Stroke(1.2.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 3f))))
                            }
                            // Primary transfer curve + soft glow halo
                            val path = Path().apply {
                                moveTo(0f, h)
                                lineTo(tx, ty)
                                lineTo(w, yOf(outAtZero))
                            }
                            drawPath(path, accent.copy(alpha = 0.28f), style = Stroke(4.5.dp.toPx()))
                            drawPath(path, accent, style = Stroke(2.dp.toPx()))
                            // Threshold knee node
                            drawCircle(Color(0xFF0A0C0F), 5.2.dp.toPx(), Offset(tx, ty))
                            drawCircle(warn, 3.8.dp.toPx(), Offset(tx, ty))
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("-60", style = MonoDimStyle.copy(fontSize = 9.5.sp, color = Colors.dim))
                            Text("-24", style = MonoDimStyle.copy(fontSize = 9.5.sp, color = Colors.dim))
                            Text("0 dB", style = MonoDimStyle.copy(fontSize = 9.5.sp, color = Colors.dim))
                        }
                    }
                    // Concept A/C Segmented LED GR Column
                    VerticalGainReductionMeter(c, id, index, Modifier.fillMaxHeight().heightIn(min = 128.dp))
                }
            }

            // Sculpted Output Stage (Makeup Gain)
            DeckSection("Output Stage", Modifier.fillMaxWidth(), recessed = false) {
                KnobStrip(c, id, index, plugin, fx, listOf(4), dial = 54.dp, accent = Colors.green, style = KnobStyle.MachinedHardware)
            }
        }

        // RIGHT COLUMN: Elevated Primary Dynamics + Recessed Envelope Timing
        Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            DeckSection("Primary Dynamics", Modifier.fillMaxWidth(), recessed = false, trailing = "DBL-CLICK RESET") {
                KnobStrip(c, id, index, plugin, fx, listOf(0, 1), dial = primaryKnob, accent = Colors.accent, style = KnobStyle.SculptedIndustrial)
            }
            DeckSection("Envelope Timing", Modifier.fillMaxWidth(), recessed = true) {
                KnobStrip(c, id, index, plugin, fx, listOf(2, 3), dial = secondaryKnob, accent = Colors.warn, style = KnobStyle.SculptedIndustrial)
            }
        }
    }
}

// ----------------------------------------- Resonance Suppressor (Concept B Analytical) --

@Composable
private fun ResonanceSuppressorView(c: SongController, id: Int, index: Int, plugin: PluginInfo, fx: Effect, knob: Dp) {
    val intensity = fx.values.getOrElse(0) { 25f }
    val minHz = fx.values.getOrElse(1) { 212f }.coerceIn(80f, 4000f)
    val maxHz = fx.values.getOrElse(2) { 8853f }.coerceIn(1500f, 16000f)
    val maxCut = fx.values.getOrElse(7) { 9f }.coerceIn(0f, 18f)

    val line = Colors.line.copy(alpha = 0.45f)
    val accent = Colors.accent
    val warn = Colors.warn
    val compactKnob = minOf(knob, 44.dp)

    RecessedOpticalWell(Modifier.fillMaxWidth(), contentPadding = PaddingValues(8.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("SUPPRESSION WINDOW · PARAMETER RANGE", style = LabelStyle.copy(fontSize = 9.sp, color = Colors.dim))
                Text("%.0f Hz – %.1f kHz · MAX -%.1f dB".format(minHz, maxHz / 1000f, maxCut), style = MonoDimStyle.copy(fontSize = 9.5.sp, color = accent))
            }
            Canvas(Modifier.fillMaxWidth().height(76.dp)) {
                val w = size.width
                val h = size.height
                fun xHz(hz: Float) = (log10(hz.coerceIn(60f, 20000f) / 60f) / log10(20000f / 60f)).coerceIn(0f, 1f) * w
                for (hz in listOf(100f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f)) {
                    drawLine(line, Offset(xHz(hz), 0f), Offset(xHz(hz), h), 0.8.dp.toPx())
                }
                val x0 = xHz(minHz)
                val x1 = xHz(maxOf(maxHz, minHz + 100f))
                val cutY = (0.15f + (maxCut / 18f) * 0.68f) * h
                drawRect(Color.Black.copy(alpha = 0.40f), Offset.Zero, Size(x0, h))
                drawRect(Color.Black.copy(alpha = 0.40f), Offset(x1, 0f), Size((w - x1).coerceAtLeast(0f), h))
                drawRect(accent.copy(alpha = 0.08f + (intensity / 100f) * 0.16f), Offset(x0, h * 0.15f), Size((x1 - x0).coerceAtLeast(2f), cutY - h * 0.15f))
                drawLine(accent, Offset(x0, 0f), Offset(x0, h), 1.8.dp.toPx())
                drawLine(accent, Offset(x1, 0f), Offset(x1, h), 1.8.dp.toPx())
                drawLine(warn, Offset(x0, cutY), Offset(x1, cutY), 1.4.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(5f, 4f)))
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                for (lbl in listOf("80 Hz", "250", "1k", "4k", "16k")) {
                    Text(lbl, style = MonoDimStyle.copy(fontSize = 10.sp, color = Colors.dim))
                }
            }
        }
    }

    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        DeckSection("Detection & Depth", Modifier.weight(1f), recessed = false) {
            KnobStrip(c, id, index, plugin, fx, listOf(0, 3, 4), compactKnob, accent = Colors.accent)
        }
        DeckSection("Envelope & Ceiling", Modifier.weight(1f), recessed = true) {
            KnobStrip(c, id, index, plugin, fx, listOf(5, 6, 7), compactKnob, accent = Colors.warn)
        }
    }
    DeckSection("Frequency Range", Modifier.fillMaxWidth(), recessed = true) {
        KnobStrip(c, id, index, plugin, fx, listOf(1, 2), dial = 42.dp, accent = Colors.accent)
    }
}

// --------------------------------------------------- Dynamic EQ (Concept B Analytical) --

@Composable
private fun DynamicEqView(c: SongController, id: Int, index: Int, plugin: PluginInfo, fx: Effect, knob: Dp) {
    val freq = fx.values.getOrElse(0) { 3556f }.coerceIn(20f, 20000f)
    val q = fx.values.getOrElse(1) { 2.19f }.coerceIn(0.4f, 12f)
    val maxGain = fx.values.getOrElse(2) { 0f }.coerceIn(-18f, 12f)
    val thr = fx.values.getOrElse(3) { -30f }.coerceIn(-60f, 0f)

    val line = Colors.line.copy(alpha = 0.45f)
    val warn = Colors.warn

    RecessedOpticalWell(Modifier.fillMaxWidth(), contentPadding = PaddingValues(10.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("DYNAMIC BAND ENVELOPE", style = LabelStyle.copy(fontSize = 9.sp, color = Colors.dim))
                Text("%.0f Hz · %+.1f dB MAX · THR %.0f dB".format(freq, maxGain, thr), style = MonoDimStyle.copy(fontSize = 9.5.sp, color = warn))
            }
            Canvas(Modifier.fillMaxWidth().height(104.dp)) {
                val w = size.width
                val h = size.height
                val zeroY = h * 0.45f
                drawLine(Colors.lineHi.copy(alpha = 0.7f), Offset(0f, zeroY), Offset(w, zeroY), 1.1.dp.toPx())
                val thrY = (0.12f + (-thr / 60f) * 0.76f) * h
                drawLine(warn.copy(alpha = 0.55f), Offset(0f, thrY), Offset(w, thrY), 1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(5f, 4f)))
                val logCenter = log10(freq / 20f) / 3f
                val sigma = (0.16f / q.pow(0.65f)).coerceIn(0.015f, 0.25f)
                val fillPath = Path().apply { moveTo(0f, zeroY) }
                val strokePath = Path()
                val steps = 96
                for (i in 0..steps) {
                    val u = i.toFloat() / steps
                    val d = (u - logCenter) / sigma
                    val db = maxGain * exp(-0.5f * d * d)
                    val y = (zeroY - (db / 18f) * (h * 0.42f)).coerceIn(4f, h - 4f)
                    val x = u * w
                    if (i == 0) strokePath.moveTo(x, y) else strokePath.lineTo(x, y)
                    fillPath.lineTo(x, y)
                }
                fillPath.lineTo(w, zeroY); fillPath.close()
                drawPath(fillPath, warn.copy(alpha = 0.20f))
                drawPath(strokePath, warn.copy(alpha = 0.28f), style = Stroke(4.5.dp.toPx()))
                drawPath(strokePath, warn, style = Stroke(2.dp.toPx()))
                val peakY = (zeroY - (maxGain / 18f) * (h * 0.42f)).coerceIn(4f, h - 4f)
                drawCircle(Color(0xFF0A0C0F), 5.5.dp.toPx(), Offset(logCenter * w, peakY))
                drawCircle(warn, 4.dp.toPx(), Offset(logCenter * w, peakY))
            }
        }
    }

    DeckSection("Filter & Threshold", Modifier.fillMaxWidth(), recessed = false) {
        KnobStrip(c, id, index, plugin, fx, listOf(0, 1, 2, 3), knob, accent = Colors.warn)
    }
    DeckSection("Dynamics & Output", Modifier.fillMaxWidth(), recessed = true) {
        KnobStrip(c, id, index, plugin, fx, listOf(4, 5, 6, 7), knob, accent = Colors.accent)
    }
}

// ----------------------------------------- Harmonic Exciter (Concept A/C Tactile Hardware) --

@Composable
private fun HarmonicExciterView(c: SongController, id: Int, index: Int, plugin: PluginInfo, fx: Effect, shallow: Boolean) {
    val bigKnob = if (shallow) 64.dp else 76.dp
    val smallKnob = if (shallow) 46.dp else 52.dp
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        IndustrialDeck(
            Modifier.weight(1f),
            recessed = false,
            showFasteners = true,
            contentPadding = PaddingValues(vertical = 10.dp, horizontal = 8.dp),
        ) {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("MID AIR · 2–6 kHz", style = LabelStyle.copy(fontSize = 9.5.sp, letterSpacing = 1.3.sp, color = Colors.dim))
                PortRow(c, id, index, 0, plugin.ports[0], fx.values.getOrElse(0) { 25f }, dial = bigKnob, accent = Colors.accent, knobStyle = KnobStyle.MachinedHardware)
            }
        }
        IndustrialDeck(
            Modifier.weight(1f),
            recessed = false,
            showFasteners = true,
            contentPadding = PaddingValues(vertical = 10.dp, horizontal = 8.dp),
        ) {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("HIGH AIR · 8k+ Hz", style = LabelStyle.copy(fontSize = 9.5.sp, letterSpacing = 1.3.sp, color = Colors.dim))
                PortRow(c, id, index, 1, plugin.ports[1], fx.values.getOrElse(1) { 25f }, dial = bigKnob, accent = Colors.warn, knobStyle = KnobStyle.MachinedHardware)
            }
        }
    }
    DeckSection("Harmonic Drive & Sibilance Protection", Modifier.fillMaxWidth(), recessed = true) {
        KnobStrip(c, id, index, plugin, fx, listOf(2, 3, 4), smallKnob, accent = Colors.warn, style = KnobStyle.MachinedHardware)
    }
}

// -------------------------------------------------- Vocal Doubler (Concept C Hybrid) --

@Composable
private fun VocalDoublerView(c: SongController, id: Int, index: Int, plugin: PluginInfo, fx: Effect, shallow: Boolean) {
    val delayMs = fx.values.getOrElse(0) { 20f }
    val detuneCt = fx.values.getOrElse(1) { 6f }
    val widthPct = fx.values.getOrElse(3) { 75f }.coerceIn(0f, 100f)
    val levelPct = fx.values.getOrElse(5) { 25f }.coerceIn(0f, 100f)
    val line = Colors.line
    val accent = Colors.accent
    val textCol = Colors.text
    val knob = if (shallow) 48.dp else 54.dp

    RecessedOpticalWell(Modifier.fillMaxWidth(), contentPadding = PaddingValues(10.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("STEREO VOICE FIELD", style = LabelStyle.copy(fontSize = 9.sp, color = Colors.dim))
                Text("±%.0f ms · ±%.1f ct · WIDTH %.0f%%".format(delayMs, detuneCt, widthPct), style = MonoDimStyle.copy(fontSize = 9.5.sp, color = accent))
            }
            Canvas(Modifier.fillMaxWidth().height(72.dp)) {
                val cx = size.width / 2f
                val cy = size.height / 2f
                drawLine(line, Offset(cx, 6f), Offset(cx, size.height - 6f), 1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(3f, 3f)))
                val spread = (widthPct / 100f) * (size.width * 0.36f)
                val voiceR = (8f + (levelPct / 100f) * 14f).dp.toPx()
                drawCircle(accent.copy(alpha = 0.22f), voiceR, Offset(cx - spread, cy))
                drawCircle(accent, voiceR, Offset(cx - spread, cy), style = Stroke(1.6.dp.toPx()))
                drawCircle(accent.copy(alpha = 0.22f), voiceR, Offset(cx + spread, cy))
                drawCircle(accent, voiceR, Offset(cx + spread, cy), style = Stroke(1.6.dp.toPx()))
                drawCircle(textCol.copy(alpha = 0.16f), 10.dp.toPx(), Offset(cx, cy))
                drawCircle(textCol, 10.dp.toPx(), Offset(cx, cy), style = Stroke(1.5.dp.toPx()))
            }
        }
    }

    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        DeckSection("Timing & Pitch", Modifier.weight(1f), recessed = false) {
            KnobStrip(c, id, index, plugin, fx, listOf(0, 1, 2), knob, accent = Colors.accent)
        }
        DeckSection("Stereo Field & Tone", Modifier.weight(1f), recessed = true) {
            KnobStrip(c, id, index, plugin, fx, listOf(3, 4, 5), knob, accent = Colors.green)
        }
    }
}

// ------------------------------------------- Multiband Dynamics (Concept B Analytical) --

@Composable
private fun MultibandDynamicsView(c: SongController, id: Int, index: Int, plugin: PluginInfo, fx: Effect, knob: Dp) {
    val loHz = fx.values.getOrElse(0) { 219f }.coerceIn(40f, 1200f)
    val hiHz = fx.values.getOrElse(1) { 3098f }.coerceIn(1000f, 12000f)
    val accent = Colors.accent
    val green = Colors.green
    val warn = Colors.warn

    // Band split visualization bay
    RecessedOpticalWell(Modifier.fillMaxWidth(), contentPadding = PaddingValues(8.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("3-BAND CROSSOVER MAP", style = LabelStyle.copy(fontSize = 9.sp, color = Colors.dim))
                Text("LO %.0f Hz · HI %.1f kHz".format(loHz, hiHz / 1000f), style = MonoDimStyle.copy(fontSize = 9.5.sp, color = accent))
            }
            Canvas(Modifier.fillMaxWidth().height(42.dp)) {
                val w = size.width
                val h = size.height
                fun xHz(hz: Float) = (log10(hz.coerceIn(20f, 20000f) / 20f) / 3f).coerceIn(0f, 1f) * w
                val xLo = xHz(loHz)
                val xHi = xHz(maxOf(hiHz, loHz + 200f))
                drawRect(green.copy(alpha = 0.14f), Offset.Zero, Size(xLo, h))
                drawRect(accent.copy(alpha = 0.14f), Offset(xLo, 0f), Size((xHi - xLo).coerceAtLeast(2f), h))
                drawRect(warn.copy(alpha = 0.14f), Offset(xHi, 0f), Size((w - xHi).coerceAtLeast(2f), h))
                drawLine(green, Offset(xLo, 0f), Offset(xLo, h), 1.6.dp.toPx())
                drawLine(warn, Offset(xHi, 0f), Offset(xHi, h), 1.6.dp.toPx())
            }
        }
    }

    DeckSection("Crossovers & Output", Modifier.fillMaxWidth(), recessed = false) {
        KnobStrip(c, id, index, plugin, fx, listOf(0, 1, 11), knob, accent = Colors.accent)
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        DeckSection("Low Band", Modifier.weight(1f), recessed = true) {
            KnobStrip(c, id, index, plugin, fx, listOf(2, 3, 4), knob, accent = Colors.green)
        }
        DeckSection("Mid Band", Modifier.weight(1f), recessed = true) {
            KnobStrip(c, id, index, plugin, fx, listOf(5, 6, 7), knob, accent = Colors.accent)
        }
        DeckSection("High Band", Modifier.weight(1f), recessed = true) {
            KnobStrip(c, id, index, plugin, fx, listOf(8, 9, 10), knob, accent = Colors.warn)
        }
    }
}

// ------------------------------------------------ Formant Shifter (Concept C Hybrid) --

@Composable
private fun FormantShifterView(c: SongController, id: Int, index: Int, plugin: PluginInfo, fx: Effect, shallow: Boolean) {
    val shift = fx.values.getOrElse(0) { 0f }.coerceIn(-6f, 6f)
    val line = Colors.line
    val accent = Colors.accent

    RecessedOpticalWell(Modifier.fillMaxWidth(), contentPadding = PaddingValues(10.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("DARKER / FULLER (-6 st)", style = MonoDimStyle.copy(fontSize = 10.sp))
                Text("FORMANT %+.2f st".format(shift), style = MonoStyle.copy(fontSize = 10.sp, color = accent))
                Text("BRIGHTER (+6 st)", style = MonoDimStyle.copy(fontSize = 10.sp))
            }
            Canvas(Modifier.fillMaxWidth().height(24.dp)) {
                val mid = size.width / 2f
                val x = ((shift + 6f) / 12f) * size.width
                drawRect(accent.copy(alpha = 0.30f), Offset(minOf(mid, x), 3f), Size(abs(x - mid), size.height - 6f))
                drawLine(line, Offset(mid, 0f), Offset(mid, size.height), 1.4.dp.toPx())
                drawLine(accent, Offset(x, 0f), Offset(x, size.height), 2.5.dp.toPx())
            }
        }
    }

    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        DeckSection("Primary Shift", Modifier.weight(0.9f), recessed = false) {
            KnobStrip(c, id, index, plugin, fx, listOf(0), dial = if (shallow) 60.dp else 68.dp, accent = Colors.accent)
        }
        DeckSection("Resonance & Tone", Modifier.weight(1.4f), recessed = true) {
            KnobStrip(c, id, index, plugin, fx, listOf(1, 2, 3), dial = if (shallow) 46.dp else 52.dp, accent = Colors.dim)
        }
    }
}

// -------------------------------------------------- Saturation (Concept A Hardware) --

@Composable
private fun SaturationView(c: SongController, id: Int, index: Int, plugin: PluginInfo, fx: Effect, shallow: Boolean) {
    val driveDb = fx.values.getOrElse(0) { 6f }
    val drive = 10f.pow(driveDb / 20f)
    val line = Colors.line
    val warn = Colors.warn

    RecessedOpticalWell(Modifier.fillMaxWidth(), contentPadding = PaddingValues(10.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("WAVESHAPER TRANSFER", style = LabelStyle.copy(fontSize = 9.sp, color = Colors.dim))
                Text("DRIVE %+.1f dB".format(driveDb), style = MonoDimStyle.copy(fontSize = 9.5.sp, color = warn))
            }
            Canvas(Modifier.fillMaxWidth().height(82.dp)) {
                val w = size.width
                val h = size.height
                drawLine(line, Offset(0f, h / 2f), Offset(w, h / 2f), 1f)
                drawLine(line, Offset(w / 2f, 0f), Offset(w / 2f, h), 1f)
                val path = Path()
                for (i in 0..80) {
                    val u = (i / 40f) - 1f
                    val yv = tanh(u * drive)
                    val px = i * w / 80f
                    val py = (0.5f - yv * 0.44f) * h
                    if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
                }
                drawPath(path, warn.copy(alpha = 0.28f), style = Stroke(4.5.dp.toPx()))
                drawPath(path, warn, style = Stroke(2.dp.toPx()))
            }
        }
    }
    DeckSection("Harmonic Drive & Output", Modifier.fillMaxWidth(), recessed = false, showFasteners = true) {
        KnobStrip(c, id, index, plugin, fx, listOf(0, 1), dial = if (shallow) 60.dp else 70.dp, accent = Colors.warn, style = KnobStyle.MachinedHardware)
    }
}

// ------------------------------------------------------- De-esser (Concept B/C) --

@Composable
private fun DeEsserView(c: SongController, id: Int, index: Int, plugin: PluginInfo, fx: Effect, shallow: Boolean) {
    val freq = fx.values.getOrElse(0) { 7000f }.coerceIn(2500f, 11500f)
    val range = fx.values.getOrElse(2) { 9f }.coerceIn(0f, 18f)
    val q = fx.values.getOrElse(3) { 2.05f }.coerceIn(0.7f, 6.0f)
    val listen = fx.values.getOrElse(6) { 0f } >= 0.5f
    val warn = Colors.warn
    val line = Colors.line

    RecessedOpticalWell(Modifier.fillMaxWidth(), contentPadding = PaddingValues(10.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("SPLIT-BAND SIBILANCE DETECTOR", style = LabelStyle.copy(fontSize = 9.sp, color = Colors.dim))
                Text("%.1f kHz · Q %.1f · MAX -%.0f dB".format(freq / 1000f, q, range), style = MonoDimStyle.copy(fontSize = 9.5.sp, color = warn))
            }
            Canvas(Modifier.fillMaxWidth().height(50.dp)) {
                val w = size.width
                val h = size.height
                val u = ((freq - 2500f) / 9000f).coerceIn(0.08f, 0.92f)
                val cx = u * w
                val bw = (w * (0.26f / q)).coerceIn(w * 0.05f, w * 0.36f)
                drawLine(line, Offset(0f, h * 0.22f), Offset(w, h * 0.22f), 1.dp.toPx())
                drawRect(warn.copy(alpha = 0.20f), Offset(cx - bw / 2f, h * 0.22f), Size(bw, (range / 18f) * h * 0.72f))
                drawLine(warn, Offset(cx, 0f), Offset(cx, h), 1.8.dp.toPx())
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.weight(1f)) {
                    ReductionMeter(c, id, index)
                }
                if (plugin.ports.size > 6) {
                    AppButton(
                        label = if (listen) "Listen ON" else "Listen S",
                        onClick = {
                            c.beginGesture()
                            c.setEffectValue(id, index, 6, if (listen) 0f else 1f)
                        },
                        filled = listen,
                        accent = Colors.warn,
                        height = 24.dp,
                        fontSize = 10.sp,
                        padding = 8.dp,
                    )
                }
            }
        }
    }
    DeckSection("Detection & Attenuation", Modifier.fillMaxWidth(), recessed = false) {
        KnobStrip(c, id, index, plugin, fx, listOf(0, 1, 2), dial = if (shallow) 48.dp else 56.dp, accent = Colors.warn)
    }
    if (plugin.ports.size >= 6) {
        DeckSection("Bandwidth & Ballistics", Modifier.fillMaxWidth(), recessed = true) {
            KnobStrip(c, id, index, plugin, fx, listOf(3, 4, 5), dial = if (shallow) 44.dp else 50.dp, accent = Colors.accent)
        }
    }
}

// ------------------------------------ Limiter (Concept B + Prominent Accurate Metering) --

@Composable
private fun LimiterView(c: SongController, id: Int, index: Int, plugin: PluginInfo, fx: Effect, shallow: Boolean) {
    val thr = fx.values.getOrElse(0) { 0f }.coerceIn(-24f, 0f)
    val ceil = fx.values.getOrElse(1) { 0f }.coerceIn(-24f, 0f)
    val line = Colors.line
    val red = Colors.red
    val accent = Colors.accent

    // Live track peak meter from SongController (zero simulated telemetry, zero extra polling)
    val peakLinear = if (id == org.paw.app.model.MASTER_TRACK_ID) c.masterPeak else c.meters[id] ?: 0f
    val peakDb = if (peakLinear > 1e-4f) (20f * log10(peakLinear)).coerceIn(-60f, 0f) else -60f

    RecessedOpticalWell(Modifier.fillMaxWidth(), contentPadding = PaddingValues(10.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("BRICKWALL CEILING TRANSFER", style = LabelStyle.copy(fontSize = 9.sp, color = Colors.dim))
                Text("THR %.1f dB · CEIL %.1f dB".format(thr, ceil), style = MonoDimStyle.copy(fontSize = 9.5.sp, color = red))
            }
            Canvas(Modifier.fillMaxWidth().height(78.dp)) {
                val w = size.width
                val h = size.height
                fun xOf(db: Float) = ((db + 36f) / 36f).coerceIn(0f, 1f) * w
                fun yOf(db: Float) = (1f - ((db + 36f) / 36f).coerceIn(0f, 1f)) * h
                drawLine(line, Offset(0f, h), Offset(w, 0f), 1f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 4f)))
                val cy = yOf(ceil)
                drawLine(red.copy(alpha = 0.65f), Offset(0f, cy), Offset(w, cy), 1.2.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 3f)))
                val path = Path().apply {
                    moveTo(0f, h)
                    lineTo(xOf(thr), cy)
                    lineTo(w, cy)
                }
                drawPath(path, accent.copy(alpha = 0.28f), style = Stroke(4.5.dp.toPx()))
                drawPath(path, accent, style = Stroke(2.dp.toPx()))
            }
            // Prominent live accurate output peak bargraph
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("OUT PEAK", style = LabelStyle.copy(fontSize = 10.sp, color = Colors.dim))
                SegmentedLedBar(
                    fraction = ((peakDb + 60f) / 60f).coerceIn(0f, 1f),
                    modifier = Modifier.weight(1f).height(14.dp),
                    segments = 24,
                    horizontal = true,
                    isGainReduction = false,
                )
                InsetReadoutBox(if (peakDb <= -59.5f) "-∞ dB" else "%.1f dB".format(peakDb), Modifier.widthIn(min = 56.dp))
            }
        }
    }
    DeckSection("Limiting Controls", Modifier.fillMaxWidth(), recessed = false) {
        KnobStrip(c, id, index, plugin, fx, listOf(0, 1, 2), dial = if (shallow) 50.dp else 58.dp, accent = Colors.red)
    }
}

// ------------------------------------------------------ Delay (Concept C Hybrid) --

@Composable
private fun DelayView(c: SongController, id: Int, index: Int, plugin: PluginInfo, fx: Effect, shallow: Boolean) {
    val timeMs = fx.values.getOrElse(0) { 200f }
    val fb = (fx.values.getOrElse(1) { 25f } / 100f).coerceIn(0f, 0.95f)
    val mixPct = fx.values.getOrElse(2) { 25f }.coerceIn(0f, 100f)
    val accent = Colors.accent
    val bpm = c.song.tempoBpm.coerceIn(30f, 300f)
    val quarterMs = 60000f / bpm

    RecessedOpticalWell(Modifier.fillMaxWidth(), contentPadding = PaddingValues(10.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("ECHO TAP DECAY", style = LabelStyle.copy(fontSize = 9.sp, color = Colors.dim))
                Text("%.0f ms · %.0f%% FB · %.0f%% WET".format(timeMs, fb * 100f, mixPct), style = MonoDimStyle.copy(fontSize = 9.5.sp, color = accent))
            }
            Canvas(Modifier.fillMaxWidth().height(64.dp)) {
                val w = size.width
                val h = size.height
                val pad = 16f
                var amp = 0.92f
                for (tap in 0..7) {
                    val x = pad + tap * ((w - 2 * pad) / 7f)
                    val barH = (amp * (h - 14f)).coerceAtLeast(2f)
                    drawLine(if (tap == 0) Colors.text else accent, Offset(x, h - 6f), Offset(x, h - 6f - barH), 3.dp.toPx())
                    amp *= fb
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("SYNC %.0f BPM".format(bpm), style = LabelStyle.copy(fontSize = 8.5.sp, color = Colors.dim))
                listOf("1/16" to 0.25f, "1/8" to 0.5f, "1/8." to 0.75f, "1/4" to 1.0f, "1/2" to 2.0f).forEach { (lbl, mul) ->
                    val targetMs = (quarterMs * mul).coerceIn(20f, 2000f)
                    val active = abs(timeMs - targetMs) < 3f
                    AppButton(
                        lbl,
                        filled = active,
                        accent = if (active) Colors.accent else Colors.dim,
                        height = 20.dp,
                        fontSize = 9.sp,
                        padding = 6.dp,
                        onClick = {
                            c.beginGesture()
                            c.setEffectValue(id, index, 0, targetMs)
                        },
                    )
                }
            }
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        DeckSection("Delay Time", Modifier.weight(0.9f), recessed = false) {
            KnobStrip(c, id, index, plugin, fx, listOf(0), dial = if (shallow) 54.dp else 62.dp, accent = Colors.accent)
        }
        DeckSection("Feedback & Wet/Dry", Modifier.weight(1.3f), recessed = true) {
            KnobStrip(c, id, index, plugin, fx, listOf(1, 2), dial = if (shallow) 48.dp else 52.dp, accent = Colors.warn)
        }
    }
}

// ----------------------------------------------------- Reverb (Concept C Hybrid) --

@Composable
private fun ReverbView(c: SongController, id: Int, index: Int, plugin: PluginInfo, fx: Effect, shallow: Boolean) {
    val sizePct = (fx.values.getOrElse(0) { 50f } / 100f).coerceIn(0.05f, 1f)
    val dampPct = (fx.values.getOrElse(1) { 50f } / 100f).coerceIn(0f, 1f)
    val preMs = fx.values.getOrElse(2) { 0f }.coerceIn(0f, 200f)
    val mixPct = fx.values.getOrElse(3) { 25f }.coerceIn(0f, 100f)
    val accent = Colors.accent

    RecessedOpticalWell(Modifier.fillMaxWidth(), contentPadding = PaddingValues(10.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("ACOUSTIC DECAY ENVELOPE", style = LabelStyle.copy(fontSize = 9.sp, color = Colors.dim))
                Text("PRE %.0f ms · SIZE %.0f%% · WET %.0f%%".format(preMs, sizePct * 100f, mixPct), style = MonoDimStyle.copy(fontSize = 9.5.sp, color = accent))
            }
            Canvas(Modifier.fillMaxWidth().height(64.dp)) {
                val w = size.width
                val h = size.height
                val preX = (preMs / 250f) * w * 0.25f
                val decayRate = (1.5f + (1f - sizePct) * 4.5f + dampPct * 1.5f)
                val fill = Path().apply {
                    moveTo(preX, h)
                    for (i in 0..64) {
                        val u = i / 64f
                        val x = preX + u * (w - preX)
                        val y = h - exp(-decayRate * u) * (h - 8f)
                        lineTo(x, y)
                    }
                    lineTo(w, h)
                    close()
                }
                drawPath(fill, accent.copy(alpha = 0.20f))
                val stroke = Path().apply {
                    for (i in 0..64) {
                        val u = i / 64f
                        val x = preX + u * (w - preX)
                        val y = h - exp(-decayRate * u) * (h - 8f)
                        if (i == 0) moveTo(x, y) else lineTo(x, y)
                    }
                }
                drawPath(stroke, accent.copy(alpha = 0.28f), style = Stroke(4.5.dp.toPx()))
                drawPath(stroke, accent, style = Stroke(2.dp.toPx()))
            }
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        DeckSection("Space & Wet/Dry", Modifier.weight(1.2f), recessed = false) {
            KnobStrip(c, id, index, plugin, fx, listOf(0, 3), dial = if (shallow) 50.dp else 58.dp, accent = Colors.accent)
        }
        DeckSection("Damping & Pre-Delay", Modifier.weight(1.2f), recessed = true) {
            KnobStrip(c, id, index, plugin, fx, listOf(1, 2), dial = if (shallow) 46.dp else 52.dp, accent = Colors.dim)
        }
    }
}

// ------------------------------------ Airwindows Drive (Concept A Hardware) --

@Composable
private fun AwDriveView(c: SongController, id: Int, index: Int, plugin: PluginInfo, fx: Effect, shallow: Boolean) {
    val drivePct = fx.values.getOrElse(0) { 25f }.coerceIn(0f, 100f)
    val hpPct = fx.values.getOrElse(1) { 25f }.coerceIn(0f, 100f)
    val outPct = fx.values.getOrElse(2) { 75f }.coerceIn(0f, 100f)
    val warn = Colors.warn
    val line = Colors.line

    RecessedOpticalWell(Modifier.fillMaxWidth(), contentPadding = PaddingValues(10.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("AIRWINDOWS DRIVE · CUBIC SATURATION", style = LabelStyle.copy(fontSize = 9.sp, color = Colors.dim))
                Text("DRIVE %.0f%% · HP %.0f%%".format(drivePct, hpPct), style = MonoDimStyle.copy(fontSize = 9.5.sp, color = warn))
            }
            Canvas(Modifier.fillMaxWidth().height(70.dp)) {
                val w = size.width
                val h = size.height
                drawLine(line, Offset(0f, h * 0.5f), Offset(w, h * 0.5f), 1f)
                drawLine(line, Offset(w * 0.5f, 0f), Offset(w * 0.5f, h), 1f)
                drawLine(line.copy(alpha = 0.55f), Offset(0f, h), Offset(w, 0f), 1f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 4f)))
                val driveOne = ((drivePct / 100f) * 2f).toDouble().pow(2.0)
                val outScale = (outPct / 100f).toDouble()
                val path = Path().apply {
                    for (i in 0..72) {
                        val x = (i / 72.0) * 2.0 - 1.0
                        var s = x
                        var rem = driveOne
                        val glitch = 0.60
                        while (rem > glitch) {
                            rem -= glitch
                            s -= s * (abs(s) * glitch) * (abs(s) * glitch)
                            s *= (1.0 + glitch)
                        }
                        s -= s * (abs(s) * rem) * (abs(s) * rem)
                        s *= (1.0 + rem)
                        val y = (s * outScale).coerceIn(-1.0, 1.0)
                        val px = (i / 72f) * w
                        val py = ((1.0 - (y + 1.0) * 0.5) * h).toFloat()
                        if (i == 0) moveTo(px, py) else lineTo(px, py)
                    }
                }
                drawPath(path, warn.copy(alpha = 0.28f), style = Stroke(4.dp.toPx()))
                drawPath(path, warn, style = Stroke(2.dp.toPx()))
            }
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        DeckSection("Drive Stage", Modifier.weight(1f), recessed = false, showFasteners = true) {
            KnobStrip(c, id, index, plugin, fx, listOf(0), dial = if (shallow) 56.dp else 66.dp, accent = Colors.warn)
        }
        DeckSection("Pre-HP & Output", Modifier.weight(1.3f), recessed = true) {
            KnobStrip(c, id, index, plugin, fx, listOf(1, 2), dial = if (shallow) 48.dp else 54.dp, accent = Colors.accent)
        }
    }
}

// --------------------------------- Airwindows Density3 (Concept A Hardware) --

@Composable
private fun AwDensity3View(c: SongController, id: Int, index: Int, plugin: PluginInfo, fx: Effect, shallow: Boolean) {
    val densityDisp = fx.values.getOrElse(0) { 1f }.coerceIn(-1f, 4f)
    val hpPct = fx.values.getOrElse(1) { 0f }.coerceIn(0f, 100f)
    val outPct = fx.values.getOrElse(2) { 75f }.coerceIn(0f, 100f)
    val accent = if (densityDisp >= 0f) Colors.warn else Colors.accent
    val line = Colors.line

    RecessedOpticalWell(Modifier.fillMaxWidth(), contentPadding = PaddingValues(10.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("AIRWINDOWS DENSITY3 · SINUSOIDAL SHAPER", style = LabelStyle.copy(fontSize = 9.sp, color = Colors.dim))
                Text("%+.2f · HP %.0f%%".format(densityDisp, hpPct), style = MonoDimStyle.copy(fontSize = 9.5.sp, color = accent))
            }
            Canvas(Modifier.fillMaxWidth().height(70.dp)) {
                val w = size.width
                val h = size.height
                drawLine(line, Offset(0f, h * 0.5f), Offset(w, h * 0.5f), 1f)
                drawLine(line, Offset(w * 0.5f, 0f), Offset(w * 0.5f, h), 1f)
                drawLine(line.copy(alpha = 0.55f), Offset(0f, h), Offset(w, 0f), 1f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 4f)))
                val density = (densityDisp + 1.0).coerceIn(0.0, 5.0)
                val outScale = (outPct / 100.0)
                val pi2 = kotlin.math.PI / 2.0
                val path = Path().apply {
                    for (i in 0..72) {
                        val s = (i / 72.0) * 2.0 - 1.0
                        val altered = when {
                            density > 1.0 -> kotlin.math.sin((s * density * pi2).coerceIn(-pi2, pi2))
                            density < 1.0 -> (1.0 - kotlin.math.cos(s.coerceIn(-1.0, 1.0))) * (if (s < 0.0) -1.0 else 1.0)
                            else -> s
                        }
                        val shaped = if (density > 2.0) altered else {
                            val blend = abs(density - 1.0)
                            s * (1.0 - blend) + altered * blend
                        }
                        val y = (shaped * outScale).coerceIn(-1.0, 1.0)
                        val px = (i / 72f) * w
                        val py = ((1.0 - (y + 1.0) * 0.5) * h).toFloat()
                        if (i == 0) moveTo(px, py) else lineTo(px, py)
                    }
                }
                drawPath(path, accent.copy(alpha = 0.28f), style = Stroke(4.dp.toPx()))
                drawPath(path, accent, style = Stroke(2.dp.toPx()))
            }
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        DeckSection("Density", Modifier.weight(1f), recessed = false, showFasteners = true) {
            KnobStrip(c, id, index, plugin, fx, listOf(0), dial = if (shallow) 56.dp else 66.dp, accent = accent)
        }
        DeckSection("Highpass & Out", Modifier.weight(1.3f), recessed = true) {
            KnobStrip(c, id, index, plugin, fx, listOf(1, 2), dial = if (shallow) 48.dp else 54.dp, accent = Colors.accent)
        }
    }
}

// ------------------------------------ Airwindows Galactic (Concept C Space) --

@Composable
private fun AwGalacticView(c: SongController, id: Int, index: Int, plugin: PluginInfo, fx: Effect, shallow: Boolean) {
    val replace = (fx.values.getOrElse(0) { 75f } / 100f).coerceIn(0f, 1f)
    val bright = (fx.values.getOrElse(1) { 50f } / 100f).coerceIn(0f, 1f)
    val detune = (fx.values.getOrElse(2) { 25f } / 100f).coerceIn(0f, 1f)
    val bigness = (fx.values.getOrElse(3) { 50f } / 100f).coerceIn(0f, 1f)
    val accent = Colors.accent

    RecessedOpticalWell(Modifier.fillMaxWidth(), contentPadding = PaddingValues(10.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("AIRWINDOWS GALACTIC · HOUSEHOLDER SPACE", style = LabelStyle.copy(fontSize = 9.sp, color = Colors.dim))
                Text("REP %.0f%% · SIZE %.0f%% · DRIFT %.0f%%".format(replace * 100f, bigness * 100f, detune * 100f),
                    style = MonoDimStyle.copy(fontSize = 9.5.sp, color = accent))
            }
            Canvas(Modifier.fillMaxWidth().height(64.dp)) {
                val w = size.width
                val h = size.height
                val decayRate = 0.7f + replace * 3.8f + (1f - bigness) * 1.4f
                val fill = Path().apply {
                    moveTo(0f, h)
                    for (i in 0..64) {
                        val u = i / 64f
                        val x = u * w
                        val mod = 1f + detune * 0.08f * kotlin.math.sin(u * 18f)
                        val y = h - (exp(-decayRate * u) * mod * (h - 8f)).coerceIn(0f, h - 4f)
                        lineTo(x, y)
                    }
                    lineTo(w, h)
                    close()
                }
                drawPath(fill, accent.copy(alpha = 0.14f + bright * 0.14f))
                val stroke = Path().apply {
                    for (i in 0..64) {
                        val u = i / 64f
                        val x = u * w
                        val mod = 1f + detune * 0.08f * kotlin.math.sin(u * 18f)
                        val y = h - (exp(-decayRate * u) * mod * (h - 8f)).coerceIn(0f, h - 4f)
                        if (i == 0) moveTo(x, y) else lineTo(x, y)
                    }
                }
                drawPath(stroke, accent, style = Stroke(2.dp.toPx()))
            }
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        DeckSection("Space & Regen", Modifier.weight(1.25f), recessed = false) {
            KnobStrip(c, id, index, plugin, fx, listOf(0, 3), dial = if (shallow) 50.dp else 58.dp, accent = Colors.accent)
        }
        DeckSection("Tone, Drift & Out", Modifier.weight(1.45f), recessed = true) {
            KnobStrip(c, id, index, plugin, fx, listOf(1, 2, 4), dial = if (shallow) 44.dp else 50.dp, accent = Colors.dim)
        }
    }
}

// -------------------------------- Airwindows GalacticVibe (Concept C Mod) --

@Composable
private fun AwGalacticVibeView(c: SongController, id: Int, index: Int, plugin: PluginInfo, fx: Effect, shallow: Boolean) {
    val driftPct = fx.values.getOrElse(0) { 25f }.coerceIn(0f, 100f)
    val accent = Colors.accent
    val green = Colors.green

    RecessedOpticalWell(Modifier.fillMaxWidth(), contentPadding = PaddingValues(10.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("AIRWINDOWS GALACTICVIBE · QUADRATURE STEREO", style = LabelStyle.copy(fontSize = 9.sp, color = Colors.dim))
                Text("DRIFT %.0f%% · 90° L/R".format(driftPct), style = MonoDimStyle.copy(fontSize = 9.5.sp, color = accent))
            }
            Canvas(Modifier.fillMaxWidth().height(56.dp)) {
                val w = size.width
                val h = size.height
                val cycles = 1.0f + (driftPct / 100f) * 3.5f
                val pathL = Path()
                val pathR = Path()
                for (i in 0..72) {
                    val u = i / 72f
                    val x = u * w
                    val ph = u * cycles * 2f * kotlin.math.PI.toFloat()
                    val yL = h * 0.5f - kotlin.math.sin(ph) * (h * 0.36f)
                    val yR = h * 0.5f - kotlin.math.cos(ph) * (h * 0.36f)
                    if (i == 0) { pathL.moveTo(x, yL); pathR.moveTo(x, yR) }
                    else { pathL.lineTo(x, yL); pathR.lineTo(x, yR) }
                }
                drawPath(pathL, accent, style = Stroke(2.dp.toPx()))
                drawPath(pathR, green.copy(alpha = 0.8f), style = Stroke(1.6.dp.toPx()))
            }
        }
    }
    DeckSection("Spatial Drift & Output", Modifier.fillMaxWidth(), recessed = false) {
        KnobStrip(c, id, index, plugin, fx, listOf(0, 1), dial = if (shallow) 52.dp else 62.dp, accent = Colors.accent)
    }
}

// ----------------------------------------- DaisySP Chorus (Concept C Mod) --

@Composable
private fun DspChorusView(c: SongController, id: Int, index: Int, plugin: PluginInfo, fx: Effect, shallow: Boolean) {
    val rateHz = fx.values.getOrElse(0) { 0.7f }
    val depth = fx.values.getOrElse(1) { 50f }
    val delayMs = fx.values.getOrElse(2) { 10f }
    val width = fx.values.getOrElse(4) { 75f }
    val accent = Colors.accent
    val meter = Colors.green

    RecessedOpticalWell(Modifier.fillMaxWidth(), contentPadding = PaddingValues(10.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("DAISYSP CHORUS · DUAL STEREO VOICE", style = LabelStyle.copy(fontSize = 9.sp, color = Colors.dim))
                Text("%.2f Hz · %.0f%% DEPTH · %.1f ms · %.0f%% W".format(rateHz, depth, delayMs, width),
                    style = MonoDimStyle.copy(fontSize = 9.5.sp, color = accent))
            }
            Canvas(Modifier.fillMaxWidth().height(54.dp)) {
                val w = size.width
                val h = size.height
                val amp = (depth / 100f) * (h * 0.36f)
                val spread = (width / 100f) * 1.4f
                val pathL = Path()
                val pathR = Path()
                for (i in 0..72) {
                    val u = i / 72f
                    val x = u * w
                    val ph = u * (1f + rateHz * 0.35f) * 2f * kotlin.math.PI.toFloat()
                    val yL = h * 0.5f - kotlin.math.sin(ph) * amp
                    val yR = h * 0.5f - kotlin.math.sin(ph * 1.07f + spread) * amp
                    if (i == 0) { pathL.moveTo(x, yL); pathR.moveTo(x, yR) }
                    else { pathL.lineTo(x, yL); pathR.lineTo(x, yR) }
                }
                drawPath(pathL, accent, style = Stroke(2.dp.toPx()))
                drawPath(pathR, meter.copy(alpha = 0.85f), style = Stroke(1.6.dp.toPx()))
            }
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        DeckSection("Modulation", Modifier.weight(1.2f), recessed = false) {
            KnobStrip(c, id, index, plugin, fx, listOf(0, 1, 2), dial = if (shallow) 46.dp else 52.dp, accent = Colors.accent)
        }
        DeckSection("Feedback, Width & Out", Modifier.weight(1.2f), recessed = true) {
            KnobStrip(c, id, index, plugin, fx, listOf(3, 4, 5), dial = if (shallow) 46.dp else 52.dp, accent = Colors.green)
        }
    }
}

// -------------------------------------- DaisySP Decimator (Concept A Lo-Fi) --

@Composable
private fun DspDecimatorView(c: SongController, id: Int, index: Int, plugin: PluginInfo, fx: Effect, shallow: Boolean) {
    val ds = fx.values.getOrElse(0) { 25f }.coerceIn(0f, 100f)
    val bc = fx.values.getOrElse(1) { 25f }.coerceIn(0f, 95f)
    val smooth = fx.values.getOrElse(2) { 0f } >= 0.5f
    val warn = Colors.warn
    val line = Colors.line

    RecessedOpticalWell(Modifier.fillMaxWidth(), contentPadding = PaddingValues(10.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("DAISYSP DECIMATOR · SAMPLE & BIT REDUCTION", style = LabelStyle.copy(fontSize = 9.sp, color = Colors.dim))
                Text("DS %.0f%% · CRUSH %.0f%% · %s".format(ds, bc, if (smooth) "SMOOTH" else "STEPPED"),
                    style = MonoDimStyle.copy(fontSize = 9.5.sp, color = warn))
            }
            Canvas(Modifier.fillMaxWidth().height(64.dp)) {
                val w = size.width
                val h = size.height
                drawLine(line, Offset(0f, h * 0.5f), Offset(w, h * 0.5f), 1f)
                val step = (1 + ((ds / 100f) * 10f).toInt()).coerceIn(1, 12)
                val levels = (2f.pow((1f - bc / 100f) * 5f + 1.5f)).coerceAtLeast(2f)
                val path = Path()
                var held = 0f
                for (i in 0..96) {
                    val u = i / 96f
                    val raw = kotlin.math.sin(u * 2f * kotlin.math.PI.toFloat())
                    if (i % step == 0) {
                        held = kotlin.math.round(raw * levels) / levels
                    }
                    val x = u * w
                    val y = h * 0.5f - held * (h * 0.40f)
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                drawPath(path, warn, style = Stroke(2.dp.toPx()))
            }
        }
    }
    DeckSection("Degradation Controls", Modifier.fillMaxWidth(), recessed = false, showFasteners = true) {
        KnobStrip(c, id, index, plugin, fx, listOf(0, 1, 2, 3), dial = if (shallow) 48.dp else 56.dp, accent = Colors.warn)
    }
}

// ----------------------------------------- Vocal Color (5-Mode Parallel Coloration) --

@Composable
private fun VocalColorView(c: SongController, id: Int, index: Int, plugin: PluginInfo, fx: Effect, shallow: Boolean) {
    val modeIdx = (fx.values.getOrElse(0) { 0f }).toInt().coerceIn(0, 4)
    val drivePct = fx.values.getOrElse(1) { 25f }.coerceIn(0f, 100f)
    val tonePct = fx.values.getOrElse(2) { 0f }.coerceIn(-100f, 100f)
    val loHz = fx.values.getOrElse(3) { 140f }.coerceIn(20f, 1000f)
    val hiHz = fx.values.getOrElse(4) { 9000f }.coerceIn(1500f, 18000f)
    val mixPct = fx.values.getOrElse(5) { 50f }.coerceIn(0f, 100f)
    val autoLevel = fx.values.getOrElse(7) { 1f } >= 0.5f
    val bandSplit = fx.values.getOrElse(8) { 1f } >= 0.5f
    val modes = listOf("Tape", "Tube", "Drive", "Amp", "Lo-Fi")
    val warn = Colors.warn
    val accent = Colors.accent
    val line = Colors.line

    // Mode strip (Tape, Tube, Drive, Amp, Lo-Fi)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        modes.forEachIndexed { m, label ->
            val selected = m == modeIdx
            AppButton(
                label = label,
                onClick = {
                    c.beginGesture()
                    c.setEffectValue(id, index, 0, m.toFloat())
                },
                filled = selected,
                accent = if (selected) warn else Colors.dim,
                height = 24.dp,
                fontSize = 10.sp,
                padding = 4.dp,
                modifier = Modifier.weight(1f),
            )
        }
    }

    RecessedOpticalWell(Modifier.fillMaxWidth(), contentPadding = PaddingValues(10.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("${modes[modeIdx].uppercase()} · 2× OVERSAMPLED", style = LabelStyle.copy(fontSize = 9.sp, color = Colors.dim))
                Text(
                    "DRV %.0f%% · %.0f–%.1fk · WET %.0f%%".format(drivePct, loHz, hiHz / 1000f, mixPct),
                    style = MonoDimStyle.copy(fontSize = 9.5.sp, color = warn),
                )
            }
            Canvas(Modifier.fillMaxWidth().height(64.dp)) {
                val w = size.width
                val h = size.height
                drawLine(line, Offset(0f, h * 0.5f), Offset(w, h * 0.5f), 1f)
                drawLine(line, Offset(w * 0.5f, 0f), Offset(w * 0.5f, h), 1f)
                drawLine(line.copy(alpha = 0.45f), Offset(0f, h), Offset(w, 0f), 1f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 4f)))
                val drv = drivePct / 100f
                val path = Path().apply {
                    for (i in 0..80) {
                        val x = (i / 40f) - 1f
                        val y = when (modeIdx) {
                            0 -> tanh((x * (1f + 5.5f * drv) + 0.12f * drv * x * x) * 0.85f)
                            1 -> {
                                val u = x * (1f + 7f * drv) + 0.18f * drv
                                val p = if (u >= 0f) tanh(u * 1.15f) else u / (1f + abs(u) * 0.75f)
                                (p - tanh(0.18f * drv * 1.15f)).coerceIn(-1f, 1f)
                            }
                            2 -> {
                                val g = 1f + 11f * drv * drv + 3f * drv
                                val s = (x * g) / kotlin.math.sqrt(1f + (x * g) * (x * g))
                                tanh(s * (1f + 2.2f * drv))
                            }
                            3 -> {
                                val g = 1f + 15f * drv * drv + 4f * drv
                                val s0 = x * g + 0.22f * drv
                                val s = if (s0 >= 0f) tanh(s0 * 1.3f) else tanh(s0 * 0.78f)
                                (kotlin.math.atan(s * (1.2f + 2.8f * drv)) * 0.6366f)
                            }
                            else -> {
                                val levels = 2f.pow(7f - 4.5f * drv)
                                kotlin.math.round(tanh(x * (1f + 6f * drv)) * levels) / levels
                            }
                        }.coerceIn(-1f, 1f)
                        val px = (i / 80f) * w
                        val py = (0.5f - y * 0.42f) * h
                        if (i == 0) moveTo(px, py) else lineTo(px, py)
                    }
                }
                drawPath(path, warn.copy(alpha = 0.28f), style = Stroke(4.dp.toPx()))
                drawPath(path, warn, style = Stroke(2.dp.toPx()))
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                AppButton(
                    label = if (autoLevel) "Auto Level ON" else "Auto Level OFF",
                    onClick = {
                        c.beginGesture()
                        c.setEffectValue(id, index, 7, if (autoLevel) 0f else 1f)
                    },
                    filled = autoLevel,
                    accent = accent,
                    height = 22.dp,
                    fontSize = 9.5.sp,
                    padding = 7.dp,
                )
                AppButton(
                    label = if (bandSplit) "Band Split ON" else "Full Band",
                    onClick = {
                        c.beginGesture()
                        c.setEffectValue(id, index, 8, if (bandSplit) 0f else 1f)
                    },
                    filled = bandSplit,
                    accent = warn,
                    height = 22.dp,
                    fontSize = 9.5.sp,
                    padding = 7.dp,
                )
                Text(
                    "TONE %+.0f%%".format(tonePct),
                    style = MonoDimStyle.copy(fontSize = 9.5.sp, color = Colors.dim),
                )
            }
        }
    }

    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        DeckSection("Color & Parallel Mix", Modifier.weight(1.25f), recessed = false, showFasteners = true) {
            KnobStrip(c, id, index, plugin, fx, listOf(1, 2, 5), dial = if (shallow) 46.dp else 54.dp, accent = Colors.warn, style = KnobStyle.MachinedHardware)
        }
        DeckSection("Focus Band & Output", Modifier.weight(1.25f), recessed = true) {
            KnobStrip(c, id, index, plugin, fx, listOf(3, 4, 6), dial = if (shallow) 44.dp else 50.dp, accent = Colors.accent)
        }
    }
}

