package org.paw.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlin.math.roundToInt
import org.paw.app.Engine
import org.paw.app.Latency
import org.paw.app.SongController
import org.paw.app.model.INPUT_NONE
import org.paw.app.model.InputDevice
import org.paw.app.model.SAMPLE_RATE

// What the engine hears and where it plays: the input in use, the phone mic
// boost when the mic is in play, independent recording monitor balance, the
// output route and the latency that recordings are shifted by.

@Composable
internal fun IoPanel(controller: SongController, ui: SongUi, modifier: Modifier) {
    val st = controller.status
    val micInUse = controller.currentInput == InputDevice.Mic ||
        controller.song.tracks.any { it.inputDevice == InputDevice.Mic && it.inputMode != INPUT_NONE }
    val usbInUse = controller.currentInput is InputDevice.Usb ||
        controller.song.tracks.any { it.inputDevice is InputDevice.Usb || it.inputDevice == InputDevice.AnyUsb }
    // The route playing now: the chosen one, or what Automatic landed on.
    val route = controller.outputDevice.ifEmpty { controller.activeOutputRoute }
    val bluetooth = route.startsWith("bt:")
    val armedPeak = controller.song.tracks
        .filter { it.armed && it.inputMode != INPUT_NONE }
        .maxOfOrNull { controller.meters[it.id] ?: 0f } ?: 0f
    var clipLatched by remember { mutableStateOf(false) }
    LaunchedEffect(armedPeak >= 0.94f) {
        if (armedPeak >= 0.94f) {
            clipLatched = true
            delay(2200)
            clipLatched = false
        }
    }

    Column(modifier) {
        PanelHeader("Audio I/O", onClose = ui::close)
        Box(Modifier.fillMaxWidth().height(1.dp).background(Colors.line))
        PanelBody(Modifier.weight(1f)) {
            SectionLabel("Input", Modifier.padding(top = 4.dp, bottom = 4.dp))
            val (inputName, inputDetail, inputColor) = when {
                st.deviceLost -> Triple("Device lost", "", Colors.red)
                !st.inputOpen -> Triple("No input open", "", Colors.dim)
                controller.currentInput == InputDevice.Mic -> Triple("Phone microphone", "${st.inChannels} ch", Colors.text)
                else -> Triple(
                    controller.inputOptions.find { it.device == controller.currentInput }?.label
                        ?: (controller.currentInput as? InputDevice.Usb)?.name ?: "USB interface",
                    "${st.inChannels} ch",
                    Colors.text,
                )
            }
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    inputName,
                    style = NameStyle.copy(color = inputColor),
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (clipLatched) {
                    Text(
                        "CLIP",
                        style = MonoStyle.copy(color = Colors.red, fontSize = 11.sp),
                        modifier = Modifier
                            .padding(end = 8.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(Colors.red.copy(alpha = 0.14f))
                            .border(1.dp, Colors.red.copy(alpha = 0.5f), RoundedCornerShape(3.dp))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
                Text(inputDetail, style = MonoDimStyle.copy(fontSize = 13.sp))
            }
            if (clipLatched) {
                Text(
                    "Input peaking near 0 dBFS — lower mic hardware gain to prevent consonant crackle.",
                    style = BodyStyle.copy(color = Colors.red, fontSize = 12.sp),
                    modifier = Modifier.padding(bottom = 6.dp),
                )
            }
            if (micInUse) {
                SettingRow("Mic boost", labelWidth = 96.dp) {
                    MicBoostSlider(controller, Modifier.weight(1f))
                }
            }
            PanelDivider()
            SectionLabel("Recording Monitor Balance", Modifier.padding(top = 4.dp, bottom = 4.dp))
            Text(
                "Only affects what you hear while recording or monitoring. Never alters recorded audio or mix export.",
                style = DimStyle.copy(fontSize = 11.sp),
                modifier = Modifier.padding(bottom = 6.dp),
            )
            val dimDb = controller.recBackingDimDb
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Backing dim", style = BodyStyle, modifier = Modifier.weight(1f))
                Text(
                    if (dimDb >= -0.05f) "Off (0 dB)" else "%.0f dB".format(dimDb),
                    style = MonoStyle.copy(color = if (dimDb < -0.5f) Colors.accent else Colors.text),
                )
            }
            Row(
                Modifier.fillMaxWidth().padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                listOf(0f to "0 dB", -6f to "-6 dB", -12f to "-12 dB", -18f to "-18 dB").forEach { (preset, label) ->
                    val active = kotlin.math.abs(dimDb - preset) < 0.6f
                    AppButton(
                        label,
                        onClick = { controller.setRecBackingDimDb(preset) },
                        modifier = Modifier.weight(1f),
                        filled = active,
                        accent = if (active) Colors.accent else Colors.text,
                        height = 28.dp,
                        fontSize = 11.sp,
                        padding = 0.dp,
                    )
                }
            }
            Slider(
                value = dimDb,
                onValueChange = { controller.setRecBackingDimDb(it.roundToInt().toFloat()) },
                valueRange = -24f..0f,
                colors = SliderDefaults.colors(
                    thumbColor = Colors.accent,
                    activeTrackColor = Colors.accent,
                    inactiveTrackColor = Colors.line,
                ),
            )
            val monBoost = controller.recMonitorBoostDb
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Monitor boost", style = BodyStyle, modifier = Modifier.weight(1f))
                Text(
                    if (monBoost <= 0.05f) "0 dB" else "+%.0f dB".format(monBoost),
                    style = MonoStyle.copy(color = if (monBoost > 0.5f) Colors.accent else Colors.text),
                )
            }
            Slider(
                value = monBoost,
                onValueChange = { controller.setRecMonitorBoostDb(it.roundToInt().toFloat()) },
                valueRange = 0f..12f,
                colors = SliderDefaults.colors(
                    thumbColor = Colors.accent,
                    activeTrackColor = Colors.accent,
                    inactiveTrackColor = Colors.line,
                ),
            )
            if (usbInUse) {
                Text(
                    "USB direct monitoring: Android cannot mix your microphone's hardware headphone loop. Use Backing dim (-6 to -18 dB) so dense instrumentals sit cleanly under your voice.",
                    style = DimStyle.copy(fontSize = 11.sp),
                    modifier = Modifier.padding(top = 2.dp, bottom = 6.dp),
                )
            }
            PanelDivider()
            SectionLabel("Output", Modifier.padding(top = 4.dp, bottom = 4.dp))
            val auto = controller.outputOptions.find { it.key == controller.activeOutputRoute }?.label
            RadioRow(
                "Automatic",
                controller.outputDevice == "",
                detail = if (controller.outputDevice == "" && auto != null) auto else null,
            ) { controller.setOutputRoute("") }
            controller.outputOptions.forEach { opt ->
                RadioRow(opt.label, controller.outputDevice == opt.key) { controller.setOutputRoute(opt.key) }
            }
            if (bluetooth) {
                Text(
                    "Bluetooth output lags. Record with wired headphones.",
                    style = BodyStyle.copy(color = Colors.warn),
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
            PanelDivider()
            val context = LocalContext.current
            // A JNI call that takes the engine's control lock: once per route,
            // and again when the stream reopens on it.
            val latencyFrames = remember(controller.activeOutputRoute, st.outputOpen) {
                Latency.frames(context, controller.activeOutputRoute, Engine.routeLatencyFrames())
            }
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Latency", style = BodyStyle, modifier = Modifier.weight(1f))
                Text("%.1f ms".format(latencyFrames * 1000f / SAMPLE_RATE), style = MonoStyle)
            }
        }
    }
}
