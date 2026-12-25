package org.paw.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import org.paw.app.SongController
import org.paw.app.midi.*

/**
 * Akai MPK mini IV USB MIDI setup, port-role assignment, guided connection check,
 * MIDI Learn, knob mode calibration, MIDI clock/thru settings, live MIDI monitor,
 * local JSON profile/trace export, and optional User Preset recipe.
 */
@Composable
internal fun MidiSetupPanel(
    controller: SongController,
    ui: SongUi,
    modifier: Modifier = Modifier,
) {
    val host = controller.midiHost
    val router = host.router
    var profile by remember { mutableStateOf(router.profile) }
    var clockMode by remember { mutableStateOf(host.clock.mode) }
    var midiThru by remember { mutableStateOf(host.midiThruEnabled) }
    var learn by remember { mutableStateOf(router.learnTarget) }
    var outId by remember { mutableStateOf(host.externalOutPortId) }
    DisposableEffect(host) { onDispose { router.learnTarget = null } }
    LaunchedEffect(controller.midiLearnStatus) { learn = router.learnTarget }
    var showRecipe by remember { mutableStateOf(false) }
    var showMonitor by remember { mutableStateOf(false) }
    LaunchedEffect(controller.midiLearnStatus, controller.midiPorts) { profile = router.profile }
    var guidedStep by remember { mutableIntStateOf(0) } // 0=off, 1=key, 2=pad, 3=knob, 4=transport
    var exportNotice by remember { mutableStateOf<String?>(null) }
    val shape = RoundedCornerShape(3.dp)

    Column(
        modifier
            .background(Colors.surface),
    ) {
        // Pinned header OUTSIDE scrolling content: reserves Panic + Close × hit space before measuring title!
        Row(
            Modifier
                .fillMaxWidth()
                .background(Colors.panel)
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    "MIDI & MPK mini IV Setup",
                    style = NameStyle.copy(fontWeight = FontWeight.Bold),
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
                Text(
                    "Optional USB MIDI · never alters audio routing",
                    style = DimStyle.copy(fontSize = 10.sp),
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                KeyCap("Panic") { controller.panicInstruments() }
                Box(
                    Modifier
                        .size(width = 36.dp, height = 30.dp)
                        .semantics { contentDescription = "Close MIDI Setup" }
                        .clip(shape)
                        .background(Colors.raised)
                        .border(1.dp, Colors.lineHi, shape)
                        .clickable { ui.panel = null },
                    contentAlignment = Alignment.Center,
                ) {
                    Text("×", style = NameStyle.copy(fontSize = 16.sp, color = Colors.text))
                }
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(Colors.line))

        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {

        // Connected USB MIDI ports & 5 Akai Port Roles
        Column(
            Modifier.fillMaxWidth().clip(shape).background(Colors.well).border(1.dp, Colors.line, shape).padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text("DISCOVERED MIDI PORTS (${controller.midiPorts.size})", style = MonoStyle.copy(fontSize = 10.sp, color = Colors.accent))
            if (controller.midiPorts.isEmpty()) {
                Text(
                    "No USB MIDI controller detected. Connect Akai MPK mini IV over USB-C / OTG hub, or use on-screen Keys/Pads.",
                    style = DimStyle.copy(fontSize = 10.sp),
                )
            } else {
                for (port in controller.midiPorts) {
                    Column(
                        Modifier.fillMaxWidth().clip(shape).background(Colors.surface).border(1.dp, Colors.line, shape).padding(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            "${port.deviceName} · ${port.portName} (${if (port.isInputToHost) "IN" else "OUT"})",
                            style = LabelStyle.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
                        )
                        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            for (role in AkaiPortRole.entries) {
                                KeyCap(role.name, port.role == role) {
                                    controller.panicInstruments()
                                    host.setPortRole(port.portId, role)
                                    profile = router.profile
                                }
                            }
                        }
                    }
                }
            }
        }

        // Skippable Guided First-Connect Check
        Column(
            Modifier.fillMaxWidth().clip(shape).background(Colors.well).border(1.dp, Colors.line, shape).padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("GUIDED CHECK & MIDI LEARN", style = MonoStyle.copy(fontSize = 10.sp, color = Colors.accent))
                KeyCap(if (guidedStep == 0) "Start Check" else "Skip", guidedStep > 0) {
                    guidedStep = if (guidedStep == 0) 1 else 0
                }
            }
            if (guidedStep > 0) {
                val prompt = when (guidedStep) {
                    1 -> "Step 1/4: Press any key on your MPK mini IV (watch Live Monitor below)."
                    2 -> "Step 2/4: Tap a pad on Bank A or Bank B."
                    3 -> "Step 3/4: Turn Knob K1 left and right to verify Absolute or Relative encoding."
                    else -> "Step 4/4: Press Stop/Play on hardware transport (works with nOff or wOff)."
                }
                Text(prompt, style = BodyStyle.copy(fontSize = 11.sp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    KeyCap(if (guidedStep < 4) "Next Step" else "Finish", true) {
                        guidedStep = if (guidedStep < 4) guidedStep + 1 else 0
                    }
                }
            }
            controller.midiLearnStatus?.let {
                Text(it, style = MonoStyle.copy(fontSize = 10.sp, color = Colors.accent))
            }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for (slot in 0 until 8) {
                    val waiting = learn == MidiLearnTarget.Knob(slot)
                    val k = profile.knobs.find { it.slot == slot }
                    KeyCap(if (waiting) "Move K${slot + 1}…" else "Learn K${slot + 1} (CC${k?.cc ?: (20 + slot)})", waiting) {
                        learn = if (waiting) null else MidiLearnTarget.Knob(slot)
                        router.learnTarget = learn
                    }
                }
            }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                KeyCap(if (profile.sendsNoteOff) "wOff" else "nOff", profile.sendsNoteOff) {
                    router.resetInput()
                    profile = profile.copy(sendsNoteOff = !profile.sendsNoteOff)
                    router.profile = profile
                    host.saveProfile()
                }
                for (act in TransportAction.entries) {
                    val waiting = learn == MidiLearnTarget.Transport(act, false)
                    KeyCap(if (waiting) "Press ${act.label}…" else "Learn ${act.label}", waiting) {
                        learn = if (waiting) null else MidiLearnTarget.Transport(act, false)
                        router.learnTarget = learn
                    }
                }
            }
            ToolStrip {
                KeyCap("Learn Shift", learn == MidiLearnTarget.Shift) {
                    learn = if (learn == MidiLearnTarget.Shift) null else MidiLearnTarget.Shift
                    router.learnTarget = learn
                }
                KeyCap("Cancel learn", enabled = learn != null) { learn = null; router.learnTarget = null }
            }
            Text("Use DAW or Combined for control notes. Learn shifted actions by pressing the actual combination. Shift + Pad 5 toggles chords on the MPK, Pad 6 with Shift opens settings.", style = DimStyle)
            val conflicts = profile.detectConflicts()
            if (conflicts.isNotEmpty()) {
                for (c in conflicts) Text("Conflict: $c", style = BodyStyle.copy(color = Colors.warn, fontSize = 10.sp))
            }
        }

        // Knob Mode, Velocity Curve & Pad Full Level
        Column(
            Modifier.fillMaxWidth().clip(shape).background(Colors.well).border(1.dp, Colors.line, shape).padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Text("KNOBS, VELOCITY & PADS", style = MonoStyle.copy(fontSize = 10.sp, color = Colors.accent))
            val curMode = profile.knobs.firstOrNull()?.mode ?: KnobMode.ABSOLUTE
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for (m in KnobMode.entries) {
                    KeyCap(m.label, curMode == m) {
                        val updated = profile.copy(knobs = profile.knobs.map { it.copy(mode = m) })
                        router.profile = updated
                        profile = updated
                        host.saveProfile()
                    }
                }
            }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for (vc in VelocityCurve.entries) {
                    KeyCap("Vel: ${vc.label}", profile.velocityCurve == vc) {
                        val updated = profile.copy(velocityCurve = vc)
                        router.profile = updated
                        profile = updated
                        host.saveProfile()
                    }
                }
                KeyCap("Pad Full Lvl", profile.padFullLevel) {
                    val updated = profile.copy(padFullLevel = !profile.padFullLevel)
                    router.profile = updated
                    profile = updated
                    host.saveProfile()
                }
            }
        }

        // MIDI Clock & Optional Outbound Thru (OFF by default)
        Column(
            Modifier.fillMaxWidth().clip(shape).background(Colors.well).border(1.dp, Colors.line, shape).padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Text("MIDI CLOCK & EXTERNAL OUT (OPT-IN)", style = MonoStyle.copy(fontSize = 10.sp, color = Colors.accent))
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for (cm in MidiClockMode.entries) {
                    KeyCap(cm.name, clockMode == cm) {
                        clockMode = cm
                        host.clock.mode = cm
                    }
                }
                KeyCap(if (midiThru) "MIDI Thru: ON" else "MIDI Thru: OFF", midiThru) {
                    midiThru = !midiThru
                    host.midiThruEnabled = midiThru
                }
            }
            ToolStrip {
                KeyCap("No output", outId.isBlank()) { outId=""; host.externalOutPortId="" }
                controller.midiPorts.filter { !it.isInputToHost }.forEach { port ->
                    KeyCap(port.portName, outId==port.portId) { outId=port.portId; host.externalOutPortId=outId }
                }
            }
            Text(
                "Clock pulses sent: ${host.clock.pulsesSent} · rx: ${host.clock.pulsesReceived} · ext lock: ${host.clock.externalLocked}",
                style = MonoDimStyle.copy(fontSize = 9.5.sp),
            )
        }

        // Profile Reset + Local JSON Profile & Trace Export
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            KeyCap("Reset Defaults") {
                val def = MidiMappingProfile()
                router.resetInput()
                learn = null
                router.profile = def
                profile = def
                host.saveProfile()
                exportNotice = "Reset to Akai MPK mini IV Shoegaze defaults."
            }
            KeyCap("Export Profile JSON") {
                val f = File(controller.projectDir, "mpk_profile.json")
                f.writeText(profile.toJson().toString(2))
                exportNotice = "Saved profile: ${f.name}"
            }
            KeyCap("Export Sanitized Trace") {
                val f = File(controller.projectDir, "midi_trace.json")
                f.writeText(router.exportSanitizedTraceJson())
                exportNotice = "Saved sanitized trace: ${f.name}"
            }
            KeyCap(if (showRecipe) "Hide Recipe" else "User Preset Recipe", showRecipe) {
                showRecipe = !showRecipe
            }
        }
        exportNotice?.let { Text(it, style = MonoStyle.copy(fontSize = 9.5.sp, color = Colors.accent)) }

        if (showRecipe) {
            Text(
                MpkControlRouter.MPK_USER_PRESET_RECIPE,
                style = MonoStyle.copy(fontSize = 9.5.sp),
                modifier = Modifier.fillMaxWidth().clip(shape).background(Colors.well).border(1.dp, Colors.line, shape).padding(8.dp),
            )
        }

        // Live MIDI Monitor
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("LIVE MIDI MONITOR (dropped: ${controller.status.midiDropped})", style = MonoStyle.copy(fontSize = 10.sp, color = Colors.accent))
            KeyCap(if (showMonitor) "Hide" else "Show") { showMonitor = !showMonitor }
        }
        if (showMonitor) {
            val entries by produceState(initialValue = router.recentMonitorEntries().takeLast(14).reversed(), router) {
                while (true) {
                    kotlinx.coroutines.delay(180)
                    value = router.recentMonitorEntries().takeLast(14).reversed()
                    learn = router.learnTarget
                }
            }
            Column(
                Modifier.fillMaxWidth().clip(shape).background(Colors.well).border(1.dp, Colors.line, shape).padding(6.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (entries.isEmpty()) {
                    Text("Waiting for MIDI input…", style = MonoDimStyle.copy(fontSize = 9.5.sp))
                } else {
                    for (e in entries) {
                        Text(
                            "${e.portId} · ${e.decoded} · [${e.rawHex}] → ${e.destination}",
                            style = MonoStyle.copy(fontSize = 9.sp),
                            maxLines = 1,
                        )
                    }
                }
            }
        }
        }
    }
}
