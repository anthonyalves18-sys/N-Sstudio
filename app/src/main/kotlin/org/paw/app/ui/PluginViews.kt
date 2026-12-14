package org.paw.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.tanh
import org.paw.app.SongController
import org.paw.app.model.Effect
import org.paw.app.model.PluginInfo
import org.paw.app.model.Track

/**
 * Purpose-built desktop interfaces for NôS Studio's native vocal and mix effects.
 * Returns true if a custom view was rendered, or false to fall back to the
 * compact generic encoder grid. All visualizations represent either actual live
 * gain-reduction telemetry (`paw_comp`) or deterministic parameter geometry.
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
    val knob = if (shallow) 46.dp else 52.dp
    when (plugin.id) {
        "builtin:paw_comp" -> {
            CompressorView(c, id, index, plugin, fx, knob)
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
            VocalDoublerView(c, id, index, plugin, fx, knob)
            return true
        }
        "builtin:nos_mbcomp" -> {
            MultibandDynamicsView(c, id, index, plugin, fx, if (shallow) 42.dp else 46.dp)
            return true
        }
        "builtin:nos_formant" -> {
            FormantShifterView(c, id, index, plugin, fx, knob)
            return true
        }
        "builtin:nos_sat" -> {
            SaturationView(c, id, index, plugin, fx, knob)
            return true
        }
        "builtin:nos_ess" -> {
            DeEsserView(c, id, index, plugin, fx, knob)
            return true
        }
        "builtin:paw_limiter" -> {
            LimiterView(c, id, index, plugin, fx, knob)
            return true
        }
        "builtin:paw_delay" -> {
            DelayView(c, id, index, plugin, fx, knob)
            return true
        }
        "builtin:paw_reverb" -> {
            ReverbView(c, id, index, plugin, fx, knob)
            return true
        }
        else -> return false
    }
}

@Composable
private fun SectionBox(
    title: String,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier
            .clip(RoundedCornerShape(3.dp))
            .background(Colors.surface)
            .border(1.dp, Colors.line, RoundedCornerShape(3.dp))
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(title.uppercase(), style = LabelStyle.copy(fontSize = 9.sp, letterSpacing = 0.7.sp, color = Colors.muted))
        content()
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
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
        for (p in ports) {
            val port = plugin.ports.getOrNull(p) ?: continue
            PortRow(c, id, index, p, port, fx.values.getOrElse(p) { port.def }, dial = dial, accent = accent)
        }
    }
}

// ------------------------------------------------------------ Compressor --

@Composable
private fun CompressorView(c: SongController, id: Int, index: Int, plugin: PluginInfo, fx: Effect, knob: Dp) {
    val thr = fx.values.getOrElse(0) { -15f }
    val ratio = fx.values.getOrElse(1) { 4f }.coerceAtLeast(1f)
    val well = Colors.well
    val grid = Colors.line
    val accent = Colors.accent
    val warn = Colors.warn

    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        // Left: Piecewise-linear Transfer Curve (-60..0 dB)
        Column(
            Modifier
                .width(156.dp)
                .fillMaxHeight()
                .clip(RoundedCornerShape(3.dp))
                .background(well)
                .border(1.dp, grid, RoundedCornerShape(3.dp))
                .padding(6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("TRANSFER CURVE", style = LabelStyle.copy(fontSize = 8.sp, color = Colors.dim))
                Text("%.1f:1".format(ratio), style = MonoDimStyle.copy(fontSize = 9.sp, color = accent))
            }
            Canvas(Modifier.fillMaxWidth().weight(1f).heightIn(min = 112.dp)) {
                val w = size.width
                val h = size.height
                fun xOf(db: Float) = ((db + 60f) / 60f).coerceIn(0f, 1f) * w
                fun yOf(db: Float) = (1f - ((db + 60f) / 60f).coerceIn(0f, 1f)) * h
                // 1:1 unity reference
                drawLine(grid, Offset(0f, h), Offset(w, 0f), 1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(5f, 4f)))
                val tx = xOf(thr)
                val ty = yOf(thr)
                drawLine(warn.copy(alpha = 0.55f), Offset(tx, 0f), Offset(tx, h), 1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(3f, 3f)))
                val outAtZero = thr + (0f - thr) / ratio
                val path = Path().apply {
                    moveTo(0f, h)
                    lineTo(tx, ty)
                    lineTo(w, yOf(outAtZero))
                }
                drawPath(path, accent, style = Stroke(2.dp.toPx()))
                drawCircle(well, 5.dp.toPx(), Offset(tx, ty))
                drawCircle(warn, 3.8.dp.toPx(), Offset(tx, ty))
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("-60 dB", style = MonoDimStyle.copy(fontSize = 8.sp, color = Colors.muted))
                Text("0 dB", style = MonoDimStyle.copy(fontSize = 8.sp, color = Colors.muted))
            }
        }

        // Center: Calibrated vertical Gain Reduction meter (live Engine.compression)
        VerticalGainReductionMeter(c, id, index, Modifier.fillMaxHeight().heightIn(min = 148.dp))

        // Right: Grouped dynamics controls
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SectionBox("Threshold & Gain") {
                KnobStrip(c, id, index, plugin, fx, listOf(0, 1, 4), knob, accent = Colors.accent)
            }
            SectionBox("Timing") {
                KnobStrip(c, id, index, plugin, fx, listOf(2, 3), knob, accent = Colors.warn)
            }
        }
    }
}

// --------------------------------------------------- Resonance Suppressor --

@Composable
private fun ResonanceSuppressorView(c: SongController, id: Int, index: Int, plugin: PluginInfo, fx: Effect, knob: Dp) {
    val intensity = fx.values.getOrElse(0) { 25f }
    val minHz = fx.values.getOrElse(1) { 212f }.coerceIn(80f, 4000f)
    val maxHz = fx.values.getOrElse(2) { 8853f }.coerceIn(1500f, 16000f)
    val maxCut = fx.values.getOrElse(7) { 9f }.coerceIn(0f, 18f)

    val well = Colors.well
    val line = Colors.line
    val accent = Colors.accent
    val warn = Colors.warn

    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Text("Active suppression window (parameter range)", style = DimStyle)
        Text("%.0f Hz – %.1f kHz · max -%.1f dB".format(minHz, maxHz / 1000f, maxCut), style = MonoDimStyle.copy(color = accent))
    }

    Canvas(
        Modifier
            .fillMaxWidth()
            .height(92.dp)
            .clip(RoundedCornerShape(3.dp))
            .background(well)
            .border(1.dp, line, RoundedCornerShape(3.dp)),
    ) {
        val w = size.width
        val h = size.height
        fun xHz(hz: Float) = (log10(hz.coerceIn(60f, 20000f) / 60f) / log10(20000f / 60f)).coerceIn(0f, 1f) * w
        val x0 = xHz(minHz)
        val x1 = xHz(maxOf(maxHz, minHz + 100f))
        val cutY = (0.15f + (maxCut / 18f) * 0.68f) * h
        // Dim inactive outer regions
        drawRect(Color.Black.copy(alpha = 0.36f), Offset.Zero, Size(x0, h))
        drawRect(Color.Black.copy(alpha = 0.36f), Offset(x1, 0f), Size((w - x1).coerceAtLeast(0f), h))
        // Active suppression window shaded by intensity
        drawRect(accent.copy(alpha = 0.08f + (intensity / 100f) * 0.14f), Offset(x0, h * 0.15f), Size((x1 - x0).coerceAtLeast(2f), cutY - h * 0.15f))
        drawLine(accent, Offset(x0, 0f), Offset(x0, h), 1.8.dp.toPx())
        drawLine(accent, Offset(x1, 0f), Offset(x1, h), 1.8.dp.toPx())
        drawLine(warn, Offset(x0, cutY), Offset(x1, cutY), 1.2.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(5f, 4f)))
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        for (lbl in listOf("80 Hz", "250", "1k", "4k", "16k")) {
            Text(lbl, style = MonoDimStyle.copy(fontSize = 9.sp, color = Colors.muted))
        }
    }

    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionBox("Detection & Depth", Modifier.weight(1f)) {
            KnobStrip(c, id, index, plugin, fx, listOf(0, 3, 4), knob, accent = Colors.accent)
        }
        SectionBox("Envelope & Ceiling", Modifier.weight(1f)) {
            KnobStrip(c, id, index, plugin, fx, listOf(5, 6, 7), knob, accent = Colors.warn)
        }
    }
    SectionBox("Frequency Range", Modifier.fillMaxWidth()) {
        KnobStrip(c, id, index, plugin, fx, listOf(1, 2), knob, accent = Colors.accent)
    }
}

// ------------------------------------------------------------ Dynamic EQ --

@Composable
private fun DynamicEqView(c: SongController, id: Int, index: Int, plugin: PluginInfo, fx: Effect, knob: Dp) {
    val freq = fx.values.getOrElse(0) { 3556f }.coerceIn(20f, 20000f)
    val q = fx.values.getOrElse(1) { 2.19f }.coerceIn(0.4f, 12f)
    val maxGain = fx.values.getOrElse(2) { 0f }.coerceIn(-18f, 12f)
    val thr = fx.values.getOrElse(3) { -30f }.coerceIn(-60f, 0f)

    val well = Colors.well
    val line = Colors.line
    val warn = Colors.warn

    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("Dynamic band envelope (parameter range)", style = DimStyle)
        Text("%.0f Hz · %+.1f dB max · Thr %.0f dB".format(freq, maxGain, thr), style = MonoDimStyle.copy(color = warn))
    }

    Canvas(
        Modifier
            .fillMaxWidth()
            .height(96.dp)
            .clip(RoundedCornerShape(3.dp))
            .background(well)
            .border(1.dp, line, RoundedCornerShape(3.dp)),
    ) {
        val w = size.width
        val h = size.height
        val zeroY = h * 0.45f
        drawLine(line, Offset(0f, zeroY), Offset(w, zeroY), 1.dp.toPx())
        // Threshold reference line
        val thrY = (0.12f + (-thr / 60f) * 0.76f) * h
        drawLine(warn.copy(alpha = 0.55f), Offset(0f, thrY), Offset(w, thrY), 1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(5f, 4f)))
        // Bell envelope computed directly from Frequency, Q, and Max Gain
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
        drawPath(fillPath, warn.copy(alpha = 0.22f))
        drawPath(strokePath, warn, style = Stroke(2.dp.toPx()))
        val peakY = (zeroY - (maxGain / 18f) * (h * 0.42f)).coerceIn(4f, h - 4f)
        drawCircle(warn, 4.dp.toPx(), Offset(logCenter * w, peakY))
    }

    SectionBox("Filter & Threshold", Modifier.fillMaxWidth()) {
        KnobStrip(c, id, index, plugin, fx, listOf(0, 1, 2, 3), knob, accent = Colors.warn)
    }
    SectionBox("Dynamics & Output", Modifier.fillMaxWidth()) {
        KnobStrip(c, id, index, plugin, fx, listOf(4, 5, 6, 7), knob, accent = Colors.accent)
    }
}

// ------------------------------------------------------ Harmonic Exciter --

@Composable
private fun HarmonicExciterView(c: SongController, id: Int, index: Int, plugin: PluginInfo, fx: Effect, shallow: Boolean) {
    val bigKnob = if (shallow) 60.dp else 72.dp
    val smallKnob = if (shallow) 46.dp else 50.dp
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(
            Modifier
                .weight(1f)
                .clip(RoundedCornerShape(3.dp))
                .background(Colors.well)
                .border(1.dp, Colors.line, RoundedCornerShape(3.dp))
                .padding(vertical = 8.dp, horizontal = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text("MID AIR · 2–6 kHz", style = LabelStyle.copy(fontSize = 9.sp, color = Colors.dim))
            PortRow(c, id, index, 0, plugin.ports[0], fx.values.getOrElse(0) { 25f }, dial = bigKnob, accent = Colors.accent)
        }
        Column(
            Modifier
                .weight(1f)
                .clip(RoundedCornerShape(3.dp))
                .background(Colors.well)
                .border(1.dp, Colors.line, RoundedCornerShape(3.dp))
                .padding(vertical = 8.dp, horizontal = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text("HIGH AIR · 8k+ Hz", style = LabelStyle.copy(fontSize = 9.sp, color = Colors.dim))
            PortRow(c, id, index, 1, plugin.ports[1], fx.values.getOrElse(1) { 25f }, dial = bigKnob, accent = Colors.accent)
        }
    }
    SectionBox("Harmonic Drive & Sibilance Protection", Modifier.fillMaxWidth()) {
        KnobStrip(c, id, index, plugin, fx, listOf(2, 3, 4), smallKnob, accent = Colors.warn)
    }
}

// --------------------------------------------------------- Vocal Doubler --

@Composable
private fun VocalDoublerView(c: SongController, id: Int, index: Int, plugin: PluginInfo, fx: Effect, knob: Dp) {
    val delayMs = fx.values.getOrElse(0) { 20f }
    val detuneCt = fx.values.getOrElse(1) { 6f }
    val widthPct = fx.values.getOrElse(3) { 75f }.coerceIn(0f, 100f)
    val levelPct = fx.values.getOrElse(5) { 25f }.coerceIn(0f, 100f)
    val well = Colors.well
    val line = Colors.line
    val accent = Colors.accent
    val textCol = Colors.text

    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("Stereo voice placement (parameter geometry)", style = DimStyle)
        Text("±%.0f ms · ±%.1f ct · Width %.0f%%".format(delayMs, detuneCt, widthPct), style = MonoDimStyle.copy(color = accent))
    }

    Canvas(
        Modifier
            .fillMaxWidth()
            .height(68.dp)
            .clip(RoundedCornerShape(3.dp))
            .background(well)
            .border(1.dp, line, RoundedCornerShape(3.dp)),
    ) {
        val cx = size.width / 2f
        val cy = size.height / 2f
        drawLine(line, Offset(cx, 6f), Offset(cx, size.height - 6f), 1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(3f, 3f)))
        val spread = (widthPct / 100f) * (size.width * 0.36f)
        val voiceR = (8f + (levelPct / 100f) * 14f).dp.toPx()
        // Left & Right doubled voices
        drawCircle(accent.copy(alpha = 0.22f), voiceR, Offset(cx - spread, cy))
        drawCircle(accent, voiceR, Offset(cx - spread, cy), style = Stroke(1.5.dp.toPx()))
        drawCircle(accent.copy(alpha = 0.22f), voiceR, Offset(cx + spread, cy))
        drawCircle(accent, voiceR, Offset(cx + spread, cy), style = Stroke(1.5.dp.toPx()))
        // Center dry voice
        drawCircle(textCol.copy(alpha = 0.16f), 10.dp.toPx(), Offset(cx, cy))
        drawCircle(textCol, 10.dp.toPx(), Offset(cx, cy), style = Stroke(1.5.dp.toPx()))
    }

    SectionBox("Timing & Pitch", Modifier.fillMaxWidth()) {
        KnobStrip(c, id, index, plugin, fx, listOf(0, 1, 2), knob, accent = Colors.accent)
    }
    SectionBox("Stereo Field & Tone", Modifier.fillMaxWidth()) {
        KnobStrip(c, id, index, plugin, fx, listOf(3, 4, 5), knob, accent = Colors.green)
    }
}

// ---------------------------------------------------- Multiband Dynamics --

@Composable
private fun MultibandDynamicsView(c: SongController, id: Int, index: Int, plugin: PluginInfo, fx: Effect, knob: Dp) {
    val loHz = fx.values.getOrElse(0) { 219f }
    val hiHz = fx.values.getOrElse(1) { 3098f }
    SectionBox("Crossovers (%.0f Hz / %.1f kHz) & Output".format(loHz, hiHz / 1000f), Modifier.fillMaxWidth()) {
        KnobStrip(c, id, index, plugin, fx, listOf(0, 1, 11), knob, accent = Colors.accent)
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        SectionBox("Low Band", Modifier.weight(1f)) {
            KnobStrip(c, id, index, plugin, fx, listOf(2, 3, 4), knob, accent = Colors.green)
        }
        SectionBox("Mid Band", Modifier.weight(1f)) {
            KnobStrip(c, id, index, plugin, fx, listOf(5, 6, 7), knob, accent = Colors.accent)
        }
        SectionBox("High Band", Modifier.weight(1f)) {
            KnobStrip(c, id, index, plugin, fx, listOf(8, 9, 10), knob, accent = Colors.warn)
        }
    }
}

// ------------------------------------------------------- Formant Shifter --

@Composable
private fun FormantShifterView(c: SongController, id: Int, index: Int, plugin: PluginInfo, fx: Effect, knob: Dp) {
    val shift = fx.values.getOrElse(0) { 0f }.coerceIn(-6f, 6f)
    val well = Colors.well
    val line = Colors.line
    val accent = Colors.accent
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("Darker / Fuller (-6 st)", style = MonoDimStyle.copy(fontSize = 9.sp))
        Text("Formant %+.2f st".format(shift), style = MonoStyle.copy(color = accent))
        Text("Brighter / Lighter (+6 st)", style = MonoDimStyle.copy(fontSize = 9.sp))
    }
    Canvas(
        Modifier
            .fillMaxWidth()
            .height(22.dp)
            .clip(RoundedCornerShape(3.dp))
            .background(well)
            .border(1.dp, line, RoundedCornerShape(3.dp)),
    ) {
        val mid = size.width / 2f
        val x = ((shift + 6f) / 12f) * size.width
        drawRect(accent.copy(alpha = 0.28f), Offset(minOf(mid, x), 2f), Size(kotlin.math.abs(x - mid), size.height - 4f))
        drawLine(line, Offset(mid, 0f), Offset(mid, size.height), 1.5.dp.toPx())
        drawLine(accent, Offset(x, 0f), Offset(x, size.height), 2.5.dp.toPx())
    }
    SectionBox("Vocal Resonance & Tone", Modifier.fillMaxWidth()) {
        KnobStrip(c, id, index, plugin, fx, listOf(0, 1, 2, 3), knob, accent = Colors.accent)
    }
}

// ------------------------------------------------------------ Saturation --

@Composable
private fun SaturationView(c: SongController, id: Int, index: Int, plugin: PluginInfo, fx: Effect, knob: Dp) {
    val driveDb = fx.values.getOrElse(0) { 6f }
    val drive = 10f.pow(driveDb / 20f)
    val well = Colors.well
    val line = Colors.line
    val warn = Colors.warn
    Canvas(
        Modifier
            .fillMaxWidth()
            .height(78.dp)
            .clip(RoundedCornerShape(3.dp))
            .background(well)
            .border(1.dp, line, RoundedCornerShape(3.dp)),
    ) {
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
        drawPath(path, warn, style = Stroke(2.dp.toPx()))
    }
    SectionBox("Harmonic Drive & Output", Modifier.fillMaxWidth()) {
        KnobStrip(c, id, index, plugin, fx, listOf(0, 1), knob, accent = Colors.warn)
    }
}

// -------------------------------------------------------------- De-esser --

@Composable
private fun DeEsserView(c: SongController, id: Int, index: Int, plugin: PluginInfo, fx: Effect, knob: Dp) {
    val freq = fx.values.getOrElse(0) { 7000f }
    val range = fx.values.getOrElse(2) { 8f }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("Sibilance focus band", style = DimStyle)
        Text("%.1f kHz · up to -%.1f dB".format(freq / 1000f, range), style = MonoDimStyle.copy(color = Colors.warn))
    }
    SectionBox("Sibilance Control", Modifier.fillMaxWidth()) {
        KnobStrip(c, id, index, plugin, fx, listOf(0, 1, 2), knob, accent = Colors.warn)
    }
}

// --------------------------------------------------------------- Limiter --

@Composable
private fun LimiterView(c: SongController, id: Int, index: Int, plugin: PluginInfo, fx: Effect, knob: Dp) {
    val thr = fx.values.getOrElse(0) { 0f }.coerceIn(-24f, 0f)
    val ceil = fx.values.getOrElse(1) { 0f }.coerceIn(-24f, 0f)
    val well = Colors.well
    val line = Colors.line
    val red = Colors.red
    val accent = Colors.accent
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("Brickwall ceiling transfer", style = DimStyle)
        Text("Thr %.1f dB · Ceil %.1f dB".format(thr, ceil), style = MonoDimStyle.copy(color = red))
    }
    Canvas(
        Modifier
            .fillMaxWidth()
            .height(74.dp)
            .clip(RoundedCornerShape(3.dp))
            .background(well)
            .border(1.dp, line, RoundedCornerShape(3.dp)),
    ) {
        val w = size.width
        val h = size.height
        fun xOf(db: Float) = ((db + 36f) / 36f).coerceIn(0f, 1f) * w
        fun yOf(db: Float) = (1f - ((db + 36f) / 36f).coerceIn(0f, 1f)) * h
        drawLine(line, Offset(0f, h), Offset(w, 0f), 1f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 4f)))
        val cy = yOf(ceil)
        drawLine(red.copy(alpha = 0.6f), Offset(0f, cy), Offset(w, cy), 1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 3f)))
        val path = Path().apply {
            moveTo(0f, h)
            lineTo(xOf(thr), cy)
            lineTo(w, cy)
        }
        drawPath(path, accent, style = Stroke(2.dp.toPx()))
    }
    SectionBox("Limiting Controls", Modifier.fillMaxWidth()) {
        KnobStrip(c, id, index, plugin, fx, listOf(0, 1, 2), knob, accent = Colors.red)
    }
}

// ----------------------------------------------------------------- Delay --

@Composable
private fun DelayView(c: SongController, id: Int, index: Int, plugin: PluginInfo, fx: Effect, knob: Dp) {
    val timeMs = fx.values.getOrElse(0) { 200f }
    val fb = (fx.values.getOrElse(1) { 25f } / 100f).coerceIn(0f, 0.95f)
    val well = Colors.well
    val line = Colors.line
    val accent = Colors.accent
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("Echo tap decay (parameter preview)", style = DimStyle)
        Text("%.0f ms · %.0f%% feedback".format(timeMs, fb * 100f), style = MonoDimStyle.copy(color = accent))
    }
    Canvas(
        Modifier
            .fillMaxWidth()
            .height(64.dp)
            .clip(RoundedCornerShape(3.dp))
            .background(well)
            .border(1.dp, line, RoundedCornerShape(3.dp)),
    ) {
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
    SectionBox("Delay Parameters", Modifier.fillMaxWidth()) {
        KnobStrip(c, id, index, plugin, fx, listOf(0, 1, 2), knob, accent = Colors.accent)
    }
}

// ---------------------------------------------------------------- Reverb --

@Composable
private fun ReverbView(c: SongController, id: Int, index: Int, plugin: PluginInfo, fx: Effect, knob: Dp) {
    val sizePct = (fx.values.getOrElse(0) { 50f } / 100f).coerceIn(0.05f, 1f)
    val dampPct = (fx.values.getOrElse(1) { 50f } / 100f).coerceIn(0f, 1f)
    val preMs = fx.values.getOrElse(2) { 0f }.coerceIn(0f, 200f)
    val well = Colors.well
    val line = Colors.line
    val accent = Colors.accent
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("Decay envelope (parameter preview)", style = DimStyle)
        Text("Pre %.0f ms · Size %.0f%% · Damp %.0f%%".format(preMs, sizePct * 100f, dampPct * 100f), style = MonoDimStyle.copy(color = accent))
    }
    Canvas(
        Modifier
            .fillMaxWidth()
            .height(64.dp)
            .clip(RoundedCornerShape(3.dp))
            .background(well)
            .border(1.dp, line, RoundedCornerShape(3.dp)),
    ) {
        val w = size.width
        val h = size.height
        val preX = (preMs / 200f) * (w * 0.25f) + 8f
        val decayLen = (w - preX - 8f) * (0.25f + sizePct * 0.75f)
        val path = Path().apply {
            moveTo(preX, h - 6f)
            lineTo(preX, 10f)
            for (i in 1..40) {
                val u = i / 40f
                val env = exp(-u * (2.2f + dampPct * 2.5f))
                lineTo(preX + u * decayLen, (h - 6f) - env * (h - 16f))
            }
            lineTo(preX + decayLen, h - 6f)
            close()
        }
        drawPath(path, accent.copy(alpha = 0.22f))
        drawPath(path, accent, style = Stroke(1.6.dp.toPx()))
    }
    SectionBox("Space & Tail", Modifier.fillMaxWidth()) {
        KnobStrip(c, id, index, plugin, fx, listOf(0, 1, 2, 3), knob, accent = Colors.accent)
    }
}
