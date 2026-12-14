package org.paw.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.log10
import kotlin.math.pow
import kotlinx.coroutines.delay
import org.paw.app.Engine
import org.paw.app.SongController
import org.paw.app.model.Effect
import org.paw.app.model.PluginInfo

@Composable
internal fun ReductionMeter(controller: SongController, trackId: Int, index: Int) {
    var reduction by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(controller, trackId, index) {
        while (true) {
            val gain = if (controller.status.transport == org.paw.app.TRANSPORT_STOPPED) 1f
            else controller.compressorGain(trackId, index)
            reduction = (-20f * log10(gain.coerceIn(.00001f, 1f)))
            delay(66)
        }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("GAIN REDUCTION", style = LabelStyle)
            Text("-%.1f dB".format(reduction), style = MonoStyle.copy(color = Colors.warn))
        }
        Box(
            Modifier
                .fillMaxWidth()
                .height(10.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(Colors.well)
                .border(1.dp, Colors.line, RoundedCornerShape(2.dp)),
        ) {
            Box(
                Modifier
                    .fillMaxWidth((reduction / 24f).coerceIn(0f, 1f))
                    .fillMaxHeight()
                    .background(Colors.warn),
            )
        }
    }
}

/** Calibrated vertical gain-reduction meter (0 to -24 dB) driven by live Engine.compression(). */
@Composable
internal fun VerticalGainReductionMeter(
    controller: SongController,
    trackId: Int,
    index: Int,
    modifier: Modifier = Modifier,
) {
    var reduction by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(controller, trackId, index) {
        while (true) {
            val gain = if (controller.status.transport == org.paw.app.TRANSPORT_STOPPED) 1f
            else controller.compressorGain(trackId, index)
            reduction = (-20f * log10(gain.coerceIn(.00001f, 1f))).coerceIn(0f, 24f)
            delay(66)
        }
    }
    Column(
        modifier
            .width(44.dp)
            .clip(RoundedCornerShape(3.dp))
            .background(Colors.well)
            .border(1.dp, Colors.line, RoundedCornerShape(3.dp))
            .padding(4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Text("GR", style = MonoStyle.copy(fontSize = 9.sp, color = Colors.warn))
        Row(
            Modifier.weight(1f).fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Column(
                Modifier.fillMaxHeight(),
                verticalArrangement = Arrangement.SpaceBetween,
                horizontalAlignment = Alignment.End,
            ) {
                for (mark in listOf("0", "-6", "-12", "-24")) {
                    Text(mark, style = MonoDimStyle.copy(fontSize = 8.sp, color = Colors.muted))
                }
            }
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(2.dp))
                    .background(Colors.surface),
            ) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .fillMaxHeight((reduction / 24f).coerceIn(0f, 1f))
                        .background(Brush.verticalGradient(listOf(Colors.warn, Colors.red))),
                )
            }
        }
        Text("-%.1f".format(reduction), style = MonoStyle.copy(fontSize = 9.sp, color = Colors.warn), maxLines = 1)
    }
}

private val types = listOf("Bell", "Low shelf", "High shelf", "High-pass", "Low-pass")
private val shortTypes = listOf("Bell", "LS", "HS", "HP", "LP")

@Composable
internal fun Equalizer(c: SongController, id: Int, index: Int, plugin: PluginInfo, fx: Effect) {
    if (fx.values.size != 35) return
    var band by remember(id, index) { mutableIntStateOf(1) }
    val base = band * 5
    val v = fx.values
    val type = v[base + 1].toInt().coerceIn(0, 4)
    val rate = c.song.sampleRate
    val curve = remember(v, rate) { Engine.eqResponse(v.toFloatArray(), rate) }
    fun x(hz: Float) = log10(hz.coerceIn(20f, 20000f) / 20f) / 3f
    fun y(db: Float) = (0.5f - db / 36f).coerceIn(0f, 1f)

    val gridLine = Colors.line.copy(alpha = 0.55f)
    val zeroLine = Colors.lineHi
    val curveColor = Colors.accent
    val fillColor = Colors.accent.copy(alpha = 0.16f)
    val wellBg = Colors.well
    val inactiveNode = Colors.muted
    val activeOtherNode = Colors.text

    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Text("Filter response (±18 dB) · drag active node", style = DimStyle)
        Text("${rate / 1000} kHz", style = MonoDimStyle.copy(color = Colors.accent))
    }

    Canvas(
        Modifier
            .fillMaxWidth()
            .height(172.dp)
            .clip(RoundedCornerShape(3.dp))
            .background(wellBg)
            .border(1.dp, Colors.line, RoundedCornerShape(3.dp))
            .pointerInput(id, index, band, type, v[base]) {
                var started = false
                detectDragGestures(onDragStart = { started = false }) { change, _ ->
                    if (v[base] == 0f) return@detectDragGestures
                    change.consume()
                    if (!started) {
                        c.beginGesture()
                        started = true
                    }
                    val hz = 20f * 1000f.pow((change.position.x / size.width).coerceIn(0f, 1f))
                    c.setEffectValue(id, index, base + 2, hz)
                    if (type < 3) {
                        val gain = (18f - 36f * change.position.y / size.height).coerceIn(-18f, 18f)
                        c.setEffectValue(id, index, base + 3, gain)
                    }
                }
            },
    ) {
        val w = size.width
        val h = size.height
        for (db in -12..12 step 6) {
            val yy = y(db.toFloat()) * h
            drawLine(if (db == 0) zeroLine else gridLine, Offset(0f, yy), Offset(w, yy), if (db == 0) 1.2.dp.toPx() else 1f)
        }
        for (hz in listOf(50f, 100f, 200f, 500f, 1000f, 2000f, 4000f, 10000f)) {
            val xx = x(hz) * w
            drawLine(gridLine, Offset(xx, 0f), Offset(xx, h), 1f)
        }
        if (curve.size > 1) {
            val fillPath = Path().apply {
                moveTo(0f, y(0f) * h)
                for (i in curve.indices) {
                    lineTo(i * w / curve.lastIndex, y(curve[i]) * h)
                }
                lineTo(w, y(0f) * h)
                close()
            }
            drawPath(fillPath, fillColor)
            val strokePath = Path().apply {
                moveTo(0f, y(curve[0]) * h)
                for (i in 1..curve.lastIndex) {
                    lineTo(i * w / curve.lastIndex, y(curve[i]) * h)
                }
            }
            drawPath(strokePath, curveColor, style = Stroke(2.dp.toPx()))
        }
        for (i in 0..6) {
            val b = i * 5
            val enabled = v[b] > 0f
            val pt = Offset(x(v[b + 2]) * w, y(if (v[b + 1] < 3f) v[b + 3] else 0f) * h)
            val col = when {
                i == band -> curveColor
                enabled -> activeOtherNode
                else -> inactiveNode
            }
            val rad = (if (i == band) 6.5f else 3.8f).dp.toPx()
            drawCircle(wellBg, rad + 1.5.dp.toPx(), pt)
            drawCircle(col, rad, pt)
        }
    }

    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        for (label in listOf("20 Hz", "100", "500", "1k", "4k", "10k", "20k")) {
            Text(label, style = MonoDimStyle.copy(fontSize = 9.sp, color = Colors.muted))
        }
    }

    // Band selector bar
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        repeat(7) { i ->
            val on = v[i * 5] > 0f
            val tShort = if (on) shortTypes[v[i * 5 + 1].toInt().coerceIn(0, 4)] else "Off"
            AppButton(
                "${i + 1} $tShort",
                onClick = { band = i },
                filled = i == band,
                accent = if (i == band) Colors.accent else if (on) Colors.text else Colors.muted,
                height = 24.dp,
                fontSize = 10.sp,
                padding = 6.dp,
            )
        }
    }

    fun set(port: Int, value: Int) {
        c.beginGesture()
        c.setEffectValue(id, index, port, value.toFloat())
    }

    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Toggle(
            if (v[base] > 0f) "Band ${band + 1} On" else "Band ${band + 1} Off",
            v[base] > 0f,
            Colors.green,
            { set(base, if (v[base] > 0f) 0 else 1) },
            size = 24.dp,
            fontSize = 10.sp,
        )
        Box(Modifier.weight(1f)) {
            Choice("Filter", types, type) { set(base + 1, it) }
        }
    }

    // Compact desktop rotary encoders for the selected band
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(3.dp))
            .background(Colors.surface)
            .border(1.dp, Colors.line, RoundedCornerShape(3.dp))
            .padding(vertical = 8.dp, horizontal = 6.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        key(band) {
            PortRow(c, id, index, base + 2, plugin.ports[base + 2], v[base + 2], dial = 52.dp)
            if (type < 3) {
                PortRow(c, id, index, base + 3, plugin.ports[base + 3], v[base + 3], dial = 52.dp)
            }
            PortRow(c, id, index, base + 4, plugin.ports[base + 4], v[base + 4], dial = 52.dp)
        }
    }
}
