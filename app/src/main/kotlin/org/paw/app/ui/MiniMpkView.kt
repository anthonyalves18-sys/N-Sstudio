package org.paw.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import org.paw.app.SongController
import org.paw.app.midi.LiveNoteVisual
import org.paw.app.midi.LivePadVisual
import org.paw.app.model.*

/**
 * Original compact visual miniature Akai MPK mini IV.
 *
 * Matches the physical MPK mini IV grouping and orientation (User Guide pp. 6-11, 20-22):
 *  - Left strip: Pitch Bend wheel (springs to center), Modulation wheel (holds), Oct-/Oct+ (local touch).
 *  - Top row: 8 velocity-sensitive pads in 2x4 grid with Bank A/B + compact OLED-style encoder readout
 *    + 8 rotary knobs in 2x4 grid with ring arcs & soft-takeover pickup markers.
 *  - Bottom row: 25-key vector keyboard (C..C, 2 octaves) with precise white & black key hit regions.
 *
 * Mirrors live received MIDI (keys, chords, sustain pedal, pads, knobs, wheels) on the next display
 * frame without inventing unknowable local hardware state or emitting feedback MIDI.
 */
@Composable
internal fun MiniMpkView(
    controller: SongController,
    trackId: Int,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    var touchOctave by remember { mutableIntStateOf(3) } // C3 = MIDI 48 (25-key bed 48..72)
    var padBankB by remember { mutableStateOf(false) }
    var zoomedKeysOnCover by remember { mutableStateOf(false) }

    val liveKeys = controller.liveKeys
    val livePads = controller.livePads
    val assigned = controller.song.track(trackId)?.instrument?.padSamples.orEmpty()
    val pickups = controller.knobPickups
    val knobLabels = controller.hardwareKnobLabelsAndValues()
    val knobHud = controller.liveKnobHud
    val bend = controller.livePitchBend
    val mod = controller.liveModWheel
    val sustain = controller.liveSustainDown

    // Infer Bank A/B highlight strictly from unambiguous pad hits (36..43 = A, 44..51 = B)
    val latestPad = livePads.values.maxByOrNull { it.lastHitMs }
    val showBankB = remember(padBankB, latestPad?.lastHitMs) {
        if (latestPad != null && System.currentTimeMillis() - latestPad.lastHitMs < 2500L) latestPad.bankB
        else padBankB
    }

    val baseMidi = (touchOctave + 1) * 12 // touchOctave 3 -> C3 (48)
    val keyCount = if (compact && zoomedKeysOnCover) 13 else 25
    val loMidi = baseMidi
    val hiMidi = baseMidi + keyCount - 1
    val hasBelow = liveKeys.keys.any { it < loMidi }
    val hasAbove = liveKeys.keys.any { it > hiMidi }

    val chassisShape = RoundedCornerShape(4.dp)

    Column(
        modifier
            .fillMaxWidth()
            .clip(chassisShape)
            .background(Color(0xFF17191C))
            .border(1.dp, Colors.lineHi, chassisShape)
            .padding(horizontal = 6.dp, vertical = 5.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        // ---- Upper Deck: Wheels + 2x4 Pads + Compact Readout + 2x4 Knobs ----
        if (!compact || !zoomedKeysOnCover) {
            Row(
                Modifier.fillMaxWidth().height(if (compact) 78.dp else 88.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // 1. Pitch & Mod Wheels + Octave indicators (leftmost, matching MPK mini IV)
                Column(
                    Modifier.width(if (compact) 54.dp else 66.dp).fillMaxHeight(),
                    verticalArrangement = Arrangement.SpaceBetween,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        MpkWheel(
                            label = "PB",
                            value = (bend + 1f) * 0.5f,
                            springCenter = true,
                            onChange = { v ->
                                val b = (v * 2f - 1f).coerceIn(-1f, 1f)
                                controller.sendLiveMidi(trackId, MIDI_EV_PITCH_BEND, 0, 0, 0, b)
                            },
                            modifier = Modifier.weight(1f).fillMaxHeight(),
                        )
                        MpkWheel(
                            label = "MD",
                            value = mod,
                            springCenter = false,
                            onChange = { v ->
                                val d2 = (v * 127f).roundToInt().coerceIn(0, 127)
                                controller.sendLiveMidi(trackId, MIDI_EV_CC, 0, 1, d2, v)
                            },
                            modifier = Modifier.weight(1f).fillMaxHeight(),
                        )
                    }
                    Spacer(Modifier.height(3.dp))
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        MpkMiniCap("−", hasBelow) { touchOctave = (touchOctave - 1).coerceIn(1, 5) }
                        Text(
                            "C$touchOctave",
                            style = MonoStyle.copy(fontSize = 8.sp, color = Colors.dim),
                            maxLines = 1,
                        )
                        MpkMiniCap("+", hasAbove) { touchOctave = (touchOctave + 1).coerceIn(1, 5) }
                    }
                }

                // 2. 8 Velocity Pads in 2x4 grid (Top row: Pads 5-8, Bottom row: Pads 1-4, matching MPK mini IV!)
                Column(
                    Modifier.weight(1.05f).fillMaxHeight(),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                            MpkMiniCap("BANK A", !showBankB) { padBankB = false }
                            MpkMiniCap("BANK B", showBankB) { padBankB = true }
                        }
                        if (compact) {
                            MpkMiniCap("KEYS+", false) { zoomedKeysOnCover = true }
                        } else {
                            Text(
                                if (sustain) "SUS" else "PADS",
                                style = MonoStyle.copy(fontSize = 8.sp, color = if (sustain) Colors.accent else Colors.muted),
                            )
                        }
                    }
                    // Top physical row: Pads 5..8 (indices 4..7 or 12..15)
                    Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                        for (col in 0 until 4) {
                            val idx = (if (showBankB) 8 else 0) + 4 + col
                            MpkPadCell(
                                padIndex = idx,
                                label = assigned[idx]?.label?.takeIf { it.isNotBlank() }?.takeLast(12) ?: DEFAULT_PAD_LABELS.getOrElse(idx) { "P${idx + 1}" },
                                visual = livePads[idx],
                                onDown = { vel ->
                                    controller.sendLiveMidi(trackId, MIDI_EV_NOTE_ON, 9, 36 + idx, vel, vel / 127f)
                                },
                                onUp = {
                                    controller.sendLiveMidi(trackId, MIDI_EV_NOTE_OFF, 9, 36 + idx, 0, 0f)
                                },
                                modifier = Modifier.weight(1f).fillMaxHeight(),
                            )
                        }
                    }
                    // Bottom physical row: Pads 1..4 (indices 0..3 or 8..11)
                    Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                        for (col in 0 until 4) {
                            val idx = (if (showBankB) 8 else 0) + col
                            MpkPadCell(
                                padIndex = idx,
                                label = assigned[idx]?.label?.takeIf { it.isNotBlank() }?.takeLast(12) ?: DEFAULT_PAD_LABELS.getOrElse(idx) { "P${idx + 1}" },
                                visual = livePads[idx],
                                onDown = { vel ->
                                    controller.sendLiveMidi(trackId, MIDI_EV_NOTE_ON, 9, 36 + idx, vel, vel / 127f)
                                },
                                onUp = {
                                    controller.sendLiveMidi(trackId, MIDI_EV_NOTE_OFF, 9, 36 + idx, 0, 0f)
                                },
                                modifier = Modifier.weight(1f).fillMaxHeight(),
                            )
                        }
                    }
                }

                // 3. Compact OLED Readout + Main Encoder + 8 Rotary Knobs (2x4)
                if (!compact) {
                    Column(
                        Modifier
                            .width(86.dp)
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(3.dp))
                            .background(Color(0xFF0E1012))
                            .border(1.dp, Colors.line, RoundedCornerShape(3.dp))
                            .padding(5.dp),
                        verticalArrangement = Arrangement.SpaceBetween,
                    ) {
                        val hudFresh = knobHud != null && (System.currentTimeMillis() - knobHud.timestampMs) < 3500L
                        Text(
                            if (hudFresh && knobHud != null) "K${knobHud.slot + 1} · ${knobHud.name}" else controller.activeHardwarePage.label.uppercase(),
                            style = MonoStyle.copy(fontSize = 8.sp, color = Colors.accent),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            when {
                                hudFresh && knobHud != null -> knobHud.valueText
                                controller.midiRecording -> "REC LIVE"
                                controller.midiStartOnFirstNote -> "ARM 1ST"
                                liveKeys.isNotEmpty() -> liveKeys.keys.sorted().joinToString(" ") { midiNoteName(it) }
                                else -> "READY"
                            },
                            style = MonoStyle.copy(
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                color = when {
                                    controller.midiRecording -> Colors.red
                                    hudFresh && knobHud?.caught == false -> Colors.warn
                                    else -> Colors.text
                                },
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            MpkMiniCap("PG", false) { controller.cycleHardwarePage() }
                            MpkMiniCap("SUS", sustain) {
                                val next = !sustain
                                controller.sendLiveMidi(trackId, MIDI_EV_CC, 0, 64, if (next) 127 else 0, if (next) 1f else 0f)
                            }
                        }
                    }
                }

                // 4. 8 Rotary Knobs in 2x4 grid (K1..K4 top, K5..K8 bottom)
                Column(
                    Modifier.weight(1.15f).fillMaxHeight(),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    for (row in 0 until 2) {
                        Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            for (col in 0 until 4) {
                                val slot = row * 4 + col
                                val pickup = pickups.getOrNull(slot)
                                val labelPair = knobLabels.getOrNull(slot) ?: ("K${slot + 1}" to "")
                                val targetNorm = pickup?.targetNorm ?: 0.5f
                                val hwNorm = pickup?.hardwareNorm ?: targetNorm
                                val caught = pickup?.caught ?: true
                                MpkRotaryKnob(
                                    label = labelPair.first,
                                    norm = targetNorm,
                                    hwNorm = hwNorm,
                                    caught = caught,
                                    highlighted = knobHud?.slot == slot && (System.currentTimeMillis() - (knobHud.timestampMs)) < 1800L,
                                    onDragNorm = { next -> controller.touchMiniMpkKnob(slot, next) },
                                    modifier = Modifier.weight(1f).fillMaxHeight(),
                                )
                            }
                        }
                    }
                }
            }
        } else {
            // Cover-screen zoomed-keys top bar (compact overview toggle + octave + wheels summary)
            Row(
                Modifier.fillMaxWidth().height(22.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    MpkMiniCap("MPK FULL", false) { zoomedKeysOnCover = false }
                    MpkMiniCap("−", hasBelow) { touchOctave = (touchOctave - 1).coerceIn(1, 5) }
                    Text("C$touchOctave–C${touchOctave + 1}", style = MonoStyle.copy(fontSize = 9.sp, color = Colors.text))
                    MpkMiniCap("+", hasAbove) { touchOctave = (touchOctave + 1).coerceIn(1, 5) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    MpkMiniCap("SUS", sustain) {
                        val next = !sustain
                        controller.sendLiveMidi(trackId, MIDI_EV_CC, 0, 64, if (next) 127 else 0, if (next) 1f else 0f)
                    }
                    MpkMiniCap(if (showBankB) "B" else "A", showBankB) { padBankB = !padBankB }
                }
            }
        }

        // ---- Lower Deck: 25-key Vector Piano Bed (or 13-key zoomed on cover screen) ----
        Box(Modifier.fillMaxWidth().height(if (compact) 68.dp else 76.dp)) {
            MpkVectorKeybed(
                baseMidi = loMidi,
                keyCount = keyCount,
                liveKeys = liveKeys,
                onKeyDown = { pitch, vel ->
                    controller.sendLiveMidi(trackId, MIDI_EV_NOTE_ON, 0, pitch, vel, vel / 127f)
                },
                onKeyUp = { pitch ->
                    controller.sendLiveMidi(trackId, MIDI_EV_NOTE_OFF, 0, pitch, 0, 0f)
                },
                modifier = Modifier.fillMaxSize(),
            )
            // Off-screen active note edge markers (e.g., Akai Chords mode or octave-shifted notes)
            if (hasBelow) {
                Box(
                    Modifier
                        .align(Alignment.CenterStart)
                        .padding(start = 2.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(Colors.accent)
                        .padding(horizontal = 3.dp, vertical = 1.dp),
                ) {
                    Text("◄", style = MonoStyle.copy(fontSize = 8.sp, color = Color(0xFF0E1012), fontWeight = FontWeight.Bold))
                }
            }
            if (hasAbove) {
                Box(
                    Modifier
                        .align(Alignment.CenterEnd)
                        .padding(end = 2.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(Colors.accent)
                        .padding(horizontal = 3.dp, vertical = 1.dp),
                ) {
                    Text("►", style = MonoStyle.copy(fontSize = 8.sp, color = Color(0xFF0E1012), fontWeight = FontWeight.Bold))
                }
            }
        }
    }
}

@Composable
private fun MpkMiniCap(text: String, active: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(2.dp)
    Box(
        Modifier
            .clip(shape)
            .background(if (active) Colors.accentFill else Color(0xFF23262B))
            .border(1.dp, if (active) Colors.accent else Colors.line, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 1.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            style = MonoStyle.copy(fontSize = 8.sp, color = if (active) Colors.accent else Colors.dim),
            maxLines = 1,
        )
    }
}

@Composable
private fun MpkWheel(
    label: String,
    value: Float,
    springCenter: Boolean,
    onChange: (Float) -> Unit,
    modifier: Modifier,
) {
    var local by remember(value) { mutableFloatStateOf(value.coerceIn(0f, 1f)) }
    val shape = RoundedCornerShape(3.dp)
    Column(
        modifier
            .clip(shape)
            .background(Color(0xFF101215))
            .border(1.dp, Colors.line, shape)
            .pointerInput(springCenter) {
                detectVerticalDragGestures(
                    onVerticalDrag = { change, dragAmount ->
                        change.consume()
                        val next = (local - dragAmount / size.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                        local = next
                        onChange(next)
                    },
                    onDragEnd = {
                        if (springCenter) {
                            local = 0.5f
                            onChange(0.5f)
                        }
                    },
                    onDragCancel = {
                        if (springCenter) {
                            local = 0.5f
                            onChange(0.5f)
                        }
                    },
                )
            }
            .padding(2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Canvas(Modifier.weight(1f).fillMaxWidth()) {
            val midY = size.height * 0.5f
            drawLine(Colors.line, Offset(2f, midY), Offset(size.width - 2f, midY), 1f)
            val thumbY = (1f - local) * (size.height - 8f) + 4f
            drawRoundRect(
                color = if (springCenter && kotlin.math.abs(local - 0.5f) > 0.04f) Colors.accent else Color(0xFF3E434B),
                topLeft = Offset(2f, thumbY - 3.5f),
                size = Size(size.width - 4f, 7f),
                cornerRadius = CornerRadius(2f, 2f),
            )
        }
        Text(label, style = MonoStyle.copy(fontSize = 7.sp, color = Colors.muted), maxLines = 1)
    }
}

@Composable
private fun MpkPadCell(
    padIndex: Int,
    label: String,
    visual: LivePadVisual?,
    onDown: (Int) -> Unit,
    onUp: () -> Unit,
    modifier: Modifier,
) {
    val active = visual?.active == true
    val recentGlow = visual != null && (System.currentTimeMillis() - visual.lastHitMs) < 220L
    val lit = active || recentGlow
    val velNorm = ((visual?.velocity ?: 96) / 127f).coerceIn(0.25f, 1f)
    val shape = RoundedCornerShape(3.dp)
    val bg = when {
        lit && padIndex >= 8 -> Colors.accent.copy(alpha = 0.25f + 0.45f * velNorm)
        lit -> Color(0xFFD06A52).copy(alpha = 0.28f + 0.45f * velNorm)
        else -> Color(0xFF23262C)
    }
    val borderColor = when {
        lit && padIndex >= 8 -> Colors.accent
        lit -> Color(0xFFE07A5F)
        else -> Color(0xFF383C44)
    }
    Box(
        modifier
            .semantics { contentDescription = "MPK Pad ${padIndex + 1} $label" }
            .clip(shape)
            .background(bg)
            .border(if (lit) 1.5.dp else 1.dp, borderColor, shape)
            .pointerInput(padIndex) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val yFrac = (1f - (down.position.y / size.height.coerceAtLeast(1))).coerceIn(0.35f, 1f)
                    val vel = (yFrac * 127f).roundToInt().coerceIn(48, 127)
                    onDown(vel)
                    do {
                        val ev = awaitPointerEvent()
                    } while (ev.changes.any { it.pressed })
                    onUp()
                }
            }
            .padding(horizontal = 3.dp, vertical = 1.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = MonoStyle.copy(fontSize = 7.5.sp, color = if (lit) Color(0xFFF4F6F8) else Colors.dim),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun MpkRotaryKnob(
    label: String,
    norm: Float,
    hwNorm: Float,
    caught: Boolean,
    highlighted: Boolean,
    onDragNorm: (Float) -> Unit,
    modifier: Modifier,
) {
    var cur by remember(norm) { mutableFloatStateOf(norm.coerceIn(0f, 1f)) }
    Column(
        modifier
            .pointerInput(label) {
                detectVerticalDragGestures { change, dragAmount ->
                    change.consume()
                    val next = (cur - dragAmount / 130f).coerceIn(0f, 1f)
                    cur = next
                    onDragNorm(next)
                }
            },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Canvas(Modifier.size(22.dp)) {
            val r = size.minDimension * 0.44f
            val center = Offset(size.width * 0.5f, size.height * 0.5f)
            val startDeg = 135f
            val sweepMax = 270f
            // Outer recessed track
            drawArc(
                color = Color(0xFF2E323A),
                startAngle = startDeg,
                sweepAngle = sweepMax,
                useCenter = false,
                topLeft = Offset(center.x - r, center.y - r),
                size = Size(r * 2f, r * 2f),
                style = Stroke(width = 2.4f, cap = StrokeCap.Round),
            )
            // Value arc
            drawArc(
                color = if (highlighted) Colors.accent else Color(0xFF8DABBC),
                startAngle = startDeg,
                sweepAngle = sweepMax * norm.coerceIn(0f, 1f),
                useCenter = false,
                topLeft = Offset(center.x - r, center.y - r),
                size = Size(r * 2f, r * 2f),
                style = Stroke(width = 2.4f, cap = StrokeCap.Round),
            )
            // Soft-takeover pickup marker when hardware position hasn't caught target yet
            if (!caught) {
                val hwRad = ((startDeg + sweepMax * hwNorm.coerceIn(0f, 1f)) * PI / 180.0).toFloat()
                drawCircle(
                    color = Colors.warn,
                    radius = 2.2f,
                    center = Offset(center.x + cos(hwRad) * r, center.y + sin(hwRad) * r),
                )
            }
            // Machined cap & pointer
            drawCircle(color = Color(0xFF282B31), radius = r * 0.68f, center = center)
            drawCircle(color = Color(0xFF454A54), radius = r * 0.68f, center = center, style = Stroke(1f))
            val angRad = ((startDeg + sweepMax * norm.coerceIn(0f, 1f)) * PI / 180.0).toFloat()
            drawLine(
                color = if (highlighted) Colors.accent else Color(0xFFD5DAE0),
                start = center,
                end = Offset(center.x + cos(angRad) * r * 0.58f, center.y + sin(angRad) * r * 0.58f),
                strokeWidth = 1.6f,
                cap = StrokeCap.Round,
            )
        }
        Text(
            label,
            style = MonoStyle.copy(fontSize = 7.sp, color = if (highlighted) Colors.accent else Colors.muted),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Precise vector 25-key (or 13-key cover-screen) piano bed with separate hit geometry for
 * black keys above white keys, velocity-by-vertical-tap, and multi-touch chord support.
 */
@Composable
private fun MpkVectorKeybed(
    baseMidi: Int,
    keyCount: Int,
    liveKeys: Map<Int, LiveNoteVisual>,
    onKeyDown: (pitch: Int, velocity: Int) -> Unit,
    onKeyUp: (pitch: Int) -> Unit,
    modifier: Modifier,
) {
    val notes = remember(baseMidi, keyCount) { (baseMidi until (baseMidi + keyCount)).toList() }
    val whiteNotes = remember(notes) { notes.filter { !isBlackKey(it) } }
    val pointerNotes = remember { mutableStateMapOf<Long, Int>() }

    fun hitPitch(pos: Offset, w: Float, h: Float): Int? {
        if (w <= 0f || h <= 0f || whiteNotes.isEmpty()) return null
        val whiteW = w / whiteNotes.size.toFloat()
        val blackH = h * 0.62f
        val blackW = whiteW * 0.64f
        if (pos.y <= blackH) {
            whiteNotes.forEachIndexed { idx, wn ->
                val black = wn + 1
                if (black in notes && isBlackKey(black)) {
                    val bx = (idx + 1) * whiteW - blackW * 0.5f
                    if (pos.x in bx..(bx + blackW)) return black
                }
            }
        }
        val wi = (pos.x / whiteW).toInt().coerceIn(0, whiteNotes.lastIndex)
        return whiteNotes[wi]
    }

    Canvas(
        modifier
            .semantics { contentDescription = "MPK mini IV keyboard" }
            .clip(RoundedCornerShape(3.dp))
            .background(Color(0xFF0E1012))
            .border(1.dp, Colors.line, RoundedCornerShape(3.dp))
            .pointerInput(baseMidi, keyCount) {
                awaitPointerEventScope {
                    while (true) {
                        val ev = awaitPointerEvent()
                        val w = size.width.toFloat()
                        val h = size.height.toFloat()
                        for (chg in ev.changes) {
                            val pid = chg.id.value
                            if (chg.pressed) {
                                val hit = hitPitch(chg.position, w, h)
                                val prev = pointerNotes[pid]
                                if (hit != null && hit != prev) {
                                    if (prev != null) onKeyUp(prev)
                                    val vel = ((0.45f + 0.55f * (chg.position.y / h.coerceAtLeast(1f))) * 127f)
                                        .roundToInt().coerceIn(40, 127)
                                    pointerNotes[pid] = hit
                                    onKeyDown(hit, vel)
                                }
                            } else {
                                pointerNotes.remove(pid)?.let { onKeyUp(it) }
                            }
                            chg.consume()
                        }
                    }
                }
            },
    ) {
        val whiteW = size.width / whiteNotes.size.coerceAtLeast(1).toFloat()
        val blackH = size.height * 0.62f
        val blackW = whiteW * 0.64f

        // 1. White keys
        whiteNotes.forEachIndexed { idx, pitch ->
            val x = idx * whiteW
            val vis = liveKeys[pitch]
            val fill = when {
                vis == null -> Color(0xFFDADDE2)
                vis.isGeneratedChord -> Colors.accent.copy(alpha = 0.65f)
                vis.pedalHeld -> Colors.accent.copy(alpha = 0.45f)
                else -> Colors.accent
            }
            drawRect(fill, Offset(x + 0.5f, 0f), Size(whiteW - 1f, size.height))
            drawLine(Color(0xFF2A2E34), Offset(x, 0f), Offset(x, size.height), 1f)
            // C-key marker dot
            if (pitch % 12 == 0) {
                drawCircle(
                    color = if (vis != null) Color(0xFF101214) else Color(0xFF6B7280),
                    radius = 2.2f,
                    center = Offset(x + whiteW * 0.5f, size.height - 6f),
                )
            }
        }

        // 2. Black keys
        whiteNotes.forEachIndexed { idx, wn ->
            val pitch = wn + 1
            if (pitch in notes && isBlackKey(pitch)) {
                val bx = (idx + 1) * whiteW - blackW * 0.5f
                val vis = liveKeys[pitch]
                val fill = when {
                    vis == null -> Color(0xFF191B1F)
                    vis.isGeneratedChord -> Colors.accent.copy(alpha = 0.72f)
                    vis.pedalHeld -> Colors.accent.copy(alpha = 0.50f)
                    else -> Colors.accent
                }
                drawRoundRect(
                    color = fill,
                    topLeft = Offset(bx, 0f),
                    size = Size(blackW, blackH),
                    cornerRadius = CornerRadius(2f, 2f),
                )
                drawRoundRect(
                    color = Color(0xFF0A0B0D),
                    topLeft = Offset(bx, 0f),
                    size = Size(blackW, blackH),
                    cornerRadius = CornerRadius(2f, 2f),
                    style = Stroke(1f),
                )
            }
        }
    }
}

private fun isBlackKey(midi: Int): Boolean = (midi % 12) in setOf(1, 3, 6, 8, 10)

internal fun midiNoteName(midi: Int): String {
    val names = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")
    return "${names[midi.coerceIn(0, 127) % 12]}${midi.coerceIn(0, 127) / 12 - 1}"
}
