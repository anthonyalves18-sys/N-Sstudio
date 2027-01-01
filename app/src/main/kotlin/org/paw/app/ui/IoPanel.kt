package org.paw.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.roundToInt
import org.paw.app.LatencySource
import org.paw.app.RouteMatchStatus
import org.paw.app.SongController
import org.paw.app.isBluetoothInputKey
import org.paw.app.isBluetoothOutputKey
import org.paw.app.isUsbInputKey
import org.paw.app.model.INPUT_NONE
import org.paw.app.model.InputDevice

// Independent Recording Input & Playback Output routing, verified route status,
// per-pair reversible recording alignment, monitor balance, and expandable diagnostics.

@Composable
internal fun IoPanel(controller: SongController, ui: SongUi, modifier: Modifier) {
    val st = controller.status
    val rs = controller.routeState
    val micInUse = controller.currentInput == InputDevice.Mic ||
        controller.activeInputRoute == "mic"
    val activeOutKey = controller.activeOutputRoute.ifEmpty { controller.outputDevice }
    val activeInKey = controller.activeInputRoute.ifEmpty { controller.inputRoute }
    val bluetoothOut = isBluetoothOutputKey(activeOutKey)
    val usbIn = isUsbInputKey(activeInKey) || controller.currentInput is InputDevice.Usb
    val bluetoothIn = isBluetoothInputKey(controller.inputRoute)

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

    LaunchedEffect(controller.activeInputRoute, controller.activeOutputRoute, st.outputOpen, st.inputOpen) {
        controller.refreshRouteDiagnostics()
    }

    var diagExpanded by remember { mutableStateOf(false) }
    var calibExpanded by remember { mutableStateOf(false) }

    Column(modifier) {
        PanelHeader("Audio I/O", onClose = ui::close)
        Box(Modifier.fillMaxWidth().height(1.dp).background(Colors.line))
        PanelBody(Modifier.weight(1f)) {
            // ---- Compact active-route status summary ----
            RouteStatusBanner(
                rs = rs,
                clipLatched = clipLatched,
                onRetry = { controller.retryAudioRoute() },
                onConfirmPhoneMic = { controller.setInputRoute("mic") },
                onResetDefaultInput = { controller.setInputRoute("") },
                onResetDefaultOutput = { controller.setOutputRoute("") },
            )

            if (clipLatched) {
                Text(
                    "Input peaking near 0 dBFS — lower microphone hardware gain to prevent consonant crackle.",
                    style = BodyStyle.copy(color = Colors.red, fontSize = 11.sp),
                    modifier = Modifier.padding(top = 4.dp, bottom = 4.dp),
                )
            }

            // ---- 1. Recording Input selector ----
            SectionLabel("Recording Input", Modifier.padding(top = 6.dp, bottom = 4.dp))
            val autoIn = controller.inputRouteOptions.find { it.key == controller.activeInputRoute }?.label
            RadioRow(
                "System Default",
                controller.inputRoute == "",
                detail = if (controller.inputRoute == "" && autoIn != null) autoIn else null,
            ) { controller.setInputRoute("") }
            controller.inputRouteOptions.filter { it.key.isNotEmpty() }.forEach { opt ->
                val detail = listOfNotNull(
                    opt.detail.takeIf { it.isNotBlank() },
                    if (opt.ambiguous) "duplicate" else null,
                ).joinToString(" · ").ifEmpty { null }
                RadioRow(opt.label, controller.inputRoute == opt.key, detail = detail) {
                    controller.setInputRoute(opt.key)
                }
            }
            if (bluetoothIn) {
                Text(
                    "Bluetooth microphone input may switch headphones into mono call mode. For stereo playback, capture with USB or Phone mic instead.",
                    style = BodyStyle.copy(color = Colors.warn, fontSize = 11.sp),
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
            if (micInUse) {
                SettingRow("Mic boost", labelWidth = 96.dp) {
                    MicBoostSlider(controller, Modifier.weight(1f))
                }
            }

            PanelDivider()

            // ---- 2. Playback Output selector ----
            SectionLabel("Playback Output", Modifier.padding(top = 4.dp, bottom = 4.dp))
            val autoOut = controller.outputOptions.find { it.key == controller.activeOutputRoute }?.label
            RadioRow(
                "System Default",
                controller.outputDevice == "",
                detail = if (controller.outputDevice == "" && autoOut != null) autoOut else null,
            ) { controller.setOutputRoute("") }
            controller.outputOptions.filter { it.key.isNotEmpty() }.forEach { opt ->
                val detail = listOfNotNull(
                    opt.detail.takeIf { it.isNotBlank() },
                    if (opt.ambiguous) "duplicate" else null,
                ).joinToString(" · ").ifEmpty { null }
                RadioRow(opt.label, controller.outputDevice == opt.key, detail = detail) {
                    controller.setOutputRoute(opt.key)
                }
            }
            if (bluetoothOut) {
                Text(
                    if (usbIn) {
                        "USB mic + Bluetooth stereo playback: keep software monitoring OFF and hear your voice naturally. Playback uses stereo media mode (no call/SCO mode)."
                    } else {
                        "Bluetooth stereo output adds playback delay. Keep software monitoring OFF; recording alignment compensates automatically and can be fine-tuned below."
                    },
                    style = BodyStyle.copy(color = Colors.warn, fontSize = 11.sp),
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }

            PanelDivider()

            // ---- 3. Recording Alignment & Reversible Manual Offset ----
            SectionLabel("Recording Alignment", Modifier.padding(top = 4.dp, bottom = 4.dp))
            val plan = rs.alignment
            val manualMs = controller.manualOffsetMsForCurrentRoute()
            val baseLabel = if (plan != null) {
                "%.1f ms (%s)".format(plan.baseMs, plan.baseSource.label)
            } else {
                "Pending"
            }
            val totalLabel = if (plan != null) "%.1f ms".format(plan.totalAppliedMs) else "—"
            Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Stream latency", style = BodyStyle, modifier = Modifier.weight(1f))
                Text(baseLabel, style = MonoDimStyle.copy(fontSize = 11.sp))
            }
            Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Manual offset", style = BodyStyle, modifier = Modifier.weight(1f))
                Text(
                    if (abs(manualMs) < 0.05f) "0.0 ms" else "%+.1f ms".format(manualMs),
                    style = MonoStyle.copy(color = if (abs(manualMs) >= 0.5f) Colors.accent else Colors.text),
                )
            }
            Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Total shift applied", style = DimStyle.copy(fontSize = 11.sp), modifier = Modifier.weight(1f))
                Text(totalLabel, style = MonoStyle.copy(fontSize = 11.sp))
            }
            Row(
                Modifier.fillMaxWidth().padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                listOf(-10f to "-10ms", -1f to "-1ms", 0f to "Reset", 1f to "+1ms", 10f to "+10ms").forEach { (step, label) ->
                    AppButton(
                        label,
                        onClick = {
                            if (step == 0f) controller.resetManualOffsetForCurrentRoute()
                            else controller.setManualOffsetMsForCurrentRoute((manualMs + step).coerceIn(-300f, 300f))
                        },
                        modifier = Modifier.weight(1f),
                        filled = step == 0f && abs(manualMs) < 0.05f,
                        accent = if (step == 0f) Colors.dim else Colors.text,
                        height = 26.dp,
                        fontSize = 10.sp,
                        padding = 0.dp,
                    )
                }
            }
            Slider(
                value = manualMs,
                onValueChange = { controller.setManualOffsetMsForCurrentRoute(it.roundToInt().toFloat()) },
                valueRange = -300f..300f,
                colors = SliderDefaults.colors(
                    thumbColor = Colors.accent,
                    activeTrackColor = Colors.accent,
                    inactiveTrackColor = Colors.line,
                ),
            )
            Text(
                "Take sounds LATE → move negative (earlier). Take sounds EARLY → move positive (later). Saved per input/output pair; applies to new takes while preserving original WAV audio.",
                style = DimStyle.copy(fontSize = 10.5.sp),
                modifier = Modifier.padding(bottom = 4.dp),
            )
            val deltaFromLast = manualMs - controller.lastRecordedAppliedOffsetMs
            if (controller.lastRecordedClips.isNotEmpty() && abs(deltaFromLast) >= 0.5f) {
                AppButton(
                    "Shift last take by %+.1f ms (undoable)".format(deltaFromLast),
                    onClick = { controller.applyOffsetDeltaToLastTake(deltaFromLast) },
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    filled = true,
                    accent = Colors.accent,
                    height = 30.dp,
                    fontSize = 11.sp,
                )
            }
            // Compact expandable guided calibration helper
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(3.dp))
                    .clickable { calibExpanded = !calibExpanded }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (calibExpanded) "▾ Guided Alignment Check" else "▸ Guided Alignment Check",
                    style = MonoStyle.copy(fontSize = 11.sp, color = Colors.accent),
                )
            }
            if (calibExpanded) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(4.dp))
                        .background(Colors.well)
                        .border(1.dp, Colors.line, RoundedCornerShape(4.dp))
                        .padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text("1. Turn Metronome ON and keep software monitoring OFF.", style = DimStyle.copy(fontSize = 11.sp))
                    Text("2. Record 4 claps on the beat over your chosen output.", style = DimStyle.copy(fontSize = 11.sp))
                    Text("3. Play back: if claps land late, tap −10ms / −1ms and tap Shift last take until locked to the grid.", style = DimStyle.copy(fontSize = 11.sp))
                }
            }

            PanelDivider()

            // ---- 4. Recording Monitor Balance ----
            SectionLabel("Recording Monitor Balance", Modifier.padding(top = 4.dp, bottom = 4.dp))
            Text(
                "Only affects what you hear while recording or monitoring. Never alters recorded audio or mix export.",
                style = DimStyle.copy(fontSize = 10.5.sp),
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
                    val active = abs(dimDb - preset) < 0.6f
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
            if (usbIn) {
                Text(
                    "USB headphone loop stays untouched. Use Backing dim (-6 to -18 dB) so dense instrumentals sit cleanly under your voice.",
                    style = DimStyle.copy(fontSize = 10.5.sp),
                    modifier = Modifier.padding(top = 2.dp, bottom = 4.dp),
                )
            }

            PanelDivider()

            // ---- 5. Expandable Diagnostics ----
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 38.dp)
                    .clickable {
                        diagExpanded = !diagExpanded
                        if (diagExpanded) controller.refreshRouteDiagnostics()
                    },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (diagExpanded) "▾ Route Diagnostics" else "▸ Route Diagnostics",
                    style = MonoStyle.copy(fontSize = 11.5.sp, color = Colors.text),
                    modifier = Modifier.weight(1f),
                )
                Text(
                    if (rs.outSampleRate > 0) "${rs.outSampleRate / 1000}k" else "—",
                    style = MonoDimStyle.copy(fontSize = 11.sp),
                )
            }
            if (diagExpanded) {
                RouteDiagnosticsCard(
                    rs = rs,
                    inChannels = st.inChannels,
                    xruns = st.xruns,
                    onRefresh = { controller.refreshRouteDiagnostics() },
                )
            }
        }
    }
}

@Composable
private fun RouteStatusBanner(
    rs: org.paw.app.RouteDiagnosticsSnapshot,
    clipLatched: Boolean,
    onRetry: () -> Unit,
    onConfirmPhoneMic: () -> Unit,
    onResetDefaultInput: () -> Unit,
    onResetDefaultOutput: () -> Unit,
) {
    val hasProblem = rs.inputStatus == RouteMatchStatus.Missing ||
        rs.inputStatus == RouteMatchStatus.Mismatch ||
        rs.outputStatus == RouteMatchStatus.Missing ||
        rs.outputStatus == RouteMatchStatus.Mismatch ||
        rs.lastError.isNotEmpty()
    val borderColor = when {
        hasProblem -> Colors.warn
        rs.inputStatus == RouteMatchStatus.Verified && rs.outputStatus == RouteMatchStatus.Verified -> Color(0xFF4FB99F)
        else -> Colors.line
    }

    Column(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .clip(RoundedCornerShape(4.dp))
            .background(Colors.well)
            .border(1.dp, borderColor.copy(alpha = 0.7f), RoundedCornerShape(4.dp))
            .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("ACTIVE ROUTE", style = MonoDimStyle.copy(fontSize = 9.5.sp), modifier = Modifier.weight(1f))
            if (clipLatched) {
                Text(
                    "CLIP",
                    style = MonoStyle.copy(color = Colors.red, fontSize = 10.sp),
                    modifier = Modifier
                        .clip(RoundedCornerShape(2.dp))
                        .background(Colors.red.copy(alpha = 0.16f))
                        .border(1.dp, Colors.red.copy(alpha = 0.55f), RoundedCornerShape(2.dp))
                        .padding(horizontal = 5.dp, vertical = 1.dp),
                )
            }
        }
        RouteEndpointLine("IN", rs.requestedInputLabel, rs.activeInputLabel, rs.inputStatus)
        RouteEndpointLine("OUT", rs.requestedOutputLabel, rs.activeOutputLabel, rs.outputStatus)

        if (rs.inputStatus == RouteMatchStatus.Missing) {
            Text(
                "Selected input “${rs.requestedInputLabel}” is disconnected. Recording is paused until it reconnects or you confirm a fallback.",
                style = BodyStyle.copy(color = Colors.warn, fontSize = 11.sp),
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                AppButton("Use Phone mic", onConfirmPhoneMic, Modifier.weight(1f), height = 26.dp, fontSize = 10.sp, padding = 0.dp)
                AppButton("System Default", onResetDefaultInput, Modifier.weight(1f), height = 26.dp, fontSize = 10.sp, padding = 0.dp)
            }
        } else if (rs.inputStatus == RouteMatchStatus.Mismatch || rs.outputStatus == RouteMatchStatus.Mismatch) {
            Text(
                "Android routed audio to a different device than requested. Retry or switch to the active route.",
                style = BodyStyle.copy(color = Colors.warn, fontSize = 11.sp),
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                AppButton("Retry route", onRetry, Modifier.weight(1f), filled = true, accent = Colors.accent, height = 26.dp, fontSize = 10.sp, padding = 0.dp)
                if (rs.outputStatus == RouteMatchStatus.Mismatch) {
                    AppButton("Default out", onResetDefaultOutput, Modifier.weight(1f), height = 26.dp, fontSize = 10.sp, padding = 0.dp)
                }
                if (rs.inputStatus == RouteMatchStatus.Mismatch) {
                    AppButton("Default in", onResetDefaultInput, Modifier.weight(1f), height = 26.dp, fontSize = 10.sp, padding = 0.dp)
                }
            }
        }
        if (rs.lastError.isNotEmpty()) {
            Text(rs.lastError, style = BodyStyle.copy(color = Colors.red, fontSize = 10.5.sp))
        }
    }
}

@Composable
private fun RouteEndpointLine(
    tag: String,
    requested: String,
    active: String,
    status: RouteMatchStatus,
) {
    val badgeColor = when (status) {
        RouteMatchStatus.Verified -> Color(0xFF4FB99F)
        RouteMatchStatus.Pending -> Colors.dim
        RouteMatchStatus.Missing, RouteMatchStatus.Mismatch -> Colors.warn
        RouteMatchStatus.Inactive -> Colors.muted
    }
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(tag, style = MonoDimStyle.copy(fontSize = 10.sp), modifier = Modifier.padding(end = 6.dp))
            Text(
                active,
                style = NameStyle.copy(fontSize = 11.5.sp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                status.label,
                style = MonoStyle.copy(fontSize = 9.5.sp, color = badgeColor),
            )
        }
        if (requested != active) {
            Text(
                "Requested: $requested",
                style = DimStyle.copy(fontSize = 10.sp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun RouteDiagnosticsCard(
    rs: org.paw.app.RouteDiagnosticsSnapshot,
    inChannels: Int,
    xruns: Long,
    onRefresh: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(top = 4.dp, bottom = 8.dp)
            .clip(RoundedCornerShape(4.dp))
            .background(Colors.well)
            .border(1.dp, Colors.line, RoundedCornerShape(4.dp))
            .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        DiagRow("Requested In", "${rs.requestedInputLabel} (${rs.requestedInputKey.ifEmpty { "default" }})")
        DiagRow("Active In", "${rs.activeInputLabel} (id=${rs.activeInputDeviceId}, ${inChannels}ch)")
        DiagRow("Requested Out", "${rs.requestedOutputLabel} (${rs.requestedOutputKey.ifEmpty { "default" }})")
        DiagRow("Active Out", "${rs.activeOutputLabel} (id=${rs.activeOutputDeviceId})")
        DiagRow(
            "In Rate / Burst",
            if (rs.inSampleRate > 0) "${rs.inSampleRate} Hz (hw ${rs.inHwSampleRate} Hz) · ${rs.inBurstFrames} f" else "Not open",
        )
        DiagRow(
            "Out Rate / Burst",
            if (rs.outSampleRate > 0) "${rs.outSampleRate} Hz (hw ${rs.outHwSampleRate} Hz) · ${rs.outBurstFrames} f" else "Not open",
        )
        DiagRow(
            "Measured Out / In",
            "${if (rs.measuredOutMs > 0f) "%.1f ms".format(rs.measuredOutMs) else "pending"} / ${if (rs.measuredInMs > 0f) "%.1f ms".format(rs.measuredInMs) else "pending"}",
        )
        val plan = rs.alignment
        if (plan != null) {
            DiagRow("Alignment Base", "%.1f ms (%s)".format(plan.baseMs, plan.baseSource.label))
            DiagRow("Manual Offset", "%+.1f ms (%s)".format(plan.manualOffsetMs, plan.pairKey))
            DiagRow("Applied Shift", "%.1f ms (%d f)".format(plan.totalAppliedMs, plan.totalLeftShiftFrames))
        }
        DiagRow(
            "Clock Drift / XRuns",
            "${if (abs(rs.driftPpm) >= 0.5f) "%+.0f ppm".format(rs.driftPpm) else "0 ppm"} · $xruns xruns",
        )
        if (rs.inputAmbiguous || rs.outputAmbiguous) {
            Text(
                "Warning: multiple attached devices share the same name without unique hardware addresses.",
                style = BodyStyle.copy(color = Colors.warn, fontSize = 10.5.sp),
            )
        }
        AppButton(
            "Re-verify Route",
            onClick = onRefresh,
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            height = 26.dp,
            fontSize = 10.5.sp,
        )
    }
}

@Composable
private fun DiagRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = DimStyle.copy(fontSize = 10.5.sp), modifier = Modifier.weight(0.42f))
        Text(
            value,
            style = MonoStyle.copy(fontSize = 10.sp),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(0.58f),
        )
    }
}
