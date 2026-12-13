package org.paw.app.ui
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import kotlin.math.*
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
    Text("Gain reduction  %.1f dB".format(reduction), style = MonoStyle)
    Box(Modifier.fillMaxWidth().height(14.dp).background(Colors.line)) {
        Box(Modifier.fillMaxWidth((reduction / 24f).coerceIn(0f, 1f)).height(14.dp).background(Ceramic.cyan))
    }
}

private val types = listOf("Bell", "Low shelf", "High shelf", "High-pass", "Low-pass")

@Composable
internal fun Equalizer(c: SongController, id: Int, index: Int, plugin: PluginInfo, fx: Effect) {
    if (fx.values.size != 35) return
    var band by remember(id, index) { mutableIntStateOf(3) }
    val base = band * 5
    val v = fx.values
    val type = v[base+1].toInt()
    val rate = c.song.sampleRate
    val curve = remember(v, rate) { Engine.eqResponse(v.toFloatArray(), rate) }
    fun x(hz: Float) = log10(hz/20f)/3f
    fun y(db: Float) = (.5f-db/36f).coerceIn(0f,1f)
    Text("Filter response  ±18 dB · drag selected band", style = DimStyle)
    Canvas(Modifier.fillMaxWidth().height(192.dp).background(Ceramic.graphite)
        .pointerInput(id, index, band, type, v[base]) {
            var started = false
            detectDragGestures(onDragStart = { started = false }) { change, _ ->
                if (v[base] == 0f) return@detectDragGestures
                change.consume()
                if (!started) {
                    c.beginGesture()
                    started = true
                }
                val hz = 20f * 1000f.pow((change.position.x / size.width).coerceIn(0f,1f))
                c.setEffectValue(id, index, base+2, hz)
                if (type < 3) {
                    val gain = (18f - 36f*change.position.y/size.height).coerceIn(-18f,18f)
                    c.setEffectValue(id, index, base+3, gain)
                }
            }
        }) {
        val w = size.width
        val h = size.height
        for (db in -18..18 step 6) drawLine(if (db==0) Ceramic.slate else Ceramic.midnight,
            Offset(0f,y(db.toFloat())*h), Offset(w,y(db.toFloat())*h))
        for (hz in listOf(100f,1000f,10000f)) drawLine(Ceramic.midnight,Offset(x(hz)*w,0f),Offset(x(hz)*w,h))
        for (i in 1..curve.lastIndex) {
            drawLine(Ceramic.cyan, Offset((i-1)*w/curve.lastIndex, y(curve[i-1])*h),
                Offset(i*w/curve.lastIndex, y(curve[i])*h), 2.dp.toPx())
        }
        for (i in 0..6) {
            val b=i*5
            val color=if (i==band) Ceramic.cyan else if (v[b]==0f) Ceramic.slate else Ceramic.porcelain
            drawCircle(color, (if (i==band) 6 else 3).dp.toPx(),
                Offset(x(v[b+2])*w, y(if (v[b+1]<3f) v[b+3] else 0f)*h))
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        for (label in listOf("20 Hz","200","2k","20k")) Text(label, style = DimStyle)
    }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        repeat(7) { i ->
            AppButton("${i+1}", { band=i }, Modifier.width(36.dp), filled = i==band,
                accent = if (v[i*5]>0f) Colors.accent else Colors.dim, padding = 0.dp)
        }
    }
    fun set(port: Int, value: Int) {
        c.beginGesture()
        c.setEffectValue(id,index,port,value.toFloat())
    }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(20.dp)) {
        Box(Modifier.width(142.dp)) { Choice("Band ${band+1}",listOf("Bypassed","Enabled"),v[base].toInt()) { set(base,it) } }
        Box(Modifier.width(158.dp)) { Choice("Filter",types,type) { set(base+1,it) } }
    }
    key(band) {
        for (port in base+2..base+4) {
            if (port==base+3 && type>=3) continue
            PortRow(c,id,index,port,plugin.ports[port],v[port])
        }
    }
}
