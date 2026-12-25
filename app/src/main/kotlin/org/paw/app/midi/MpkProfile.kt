package org.paw.app.midi

import kotlin.math.abs
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject
import org.paw.app.model.INST_CAB_TONE
import org.paw.app.model.INST_CHORUS_DEPTH
import org.paw.app.model.INST_DELAY_FEEDBACK
import org.paw.app.model.INST_PICK_BRIGHTNESS
import org.paw.app.model.INST_REVERB_DECAY
import org.paw.app.model.INST_STRUM_SPREAD_MS
import org.paw.app.model.INST_DRIVE
import org.paw.app.model.INST_WASH_BLEND
import org.paw.app.model.MIDI_EV_ALL_NOTES_OFF
import org.paw.app.model.MIDI_EV_CC
import org.paw.app.model.MIDI_EV_CHANNEL_PRESSURE
import org.paw.app.model.MIDI_EV_NOTE_OFF
import org.paw.app.model.MIDI_EV_NOTE_ON
import org.paw.app.model.MIDI_EV_PITCH_BEND
import org.paw.app.model.MIDI_EV_POLY_AFTERTOUCH

enum class AkaiPortRole(val label: String) {
    MIDI("MIDI (Keys/Pads/Wheels/Knobs)"),
    DAW("DAW (Optional)"),
    PLUGIN("Plugin (Inactive by default)"),
    SOFTWARE_CONTROL("Software Control (Transport/Map)"),
    DIN_OUT("DIN Out (Explicit Outbound)"),
    COMBINED("Combined Musical + Control"),
    IGNORED("Ignored / Off"),
}

enum class KnobMode(val label: String) {
    ABSOLUTE("Absolute (Soft Takeover)"),
    RELATIVE_TWOS_COMP("Relative (2's Comp)"),
    RELATIVE_BIN_OFFSET("Relative (Bin Offset)"),
    RELATIVE_SIGN_BIT("Relative (Sign-Bit)"),
}

enum class HardwarePage(val label: String) {
    SHOEGAZE("Shoegaze"),
    MIX("Mix"),
}

enum class TransportAction(val label: String) {
    UNDO("Undo"),
    REDO("Redo (Shift+Undo)"),
    LOOP("Loop"),
    CONTINUE("Continue (Shift+Play)"),
    PLAY_STOP("Stop / Play"),
    QUANTIZE("Record Q (Shift+Rec)"),
    RECORD("Record"),
    AUTOMATION("Automation (Shift+Overdub)"),
    OVERDUB("Overdub"),
    TAP_TEMPO("Tap tempo"),
    BROWSE_PREV("Previous sound"), BROWSE_NEXT("Next sound"), BROWSE_LOAD("Load sound"),
    METRONOME("Metronome (Shift+Tap)"),
    PAGE_NEXT("Next Knob Page"),
    PANIC("Panic / All Notes Off"),
}

enum class VelocityCurve(val label: String) {
    LINEAR("Linear"),
    SOFT("Soft"),
    HARD("Hard"),
    FULL("Full Level (127)"),
}

data class KnobSlotMapping(
    val slot: Int, // 0..7 (K1..K8)
    val cc: Int,   // 0..127 (default CC 20..27 on User Preset, or 70..77)
    val channel: Int = -1, // -1 = any channel, 0..15 = specific channel
    val mode: KnobMode = KnobMode.ABSOLUTE,
    val sensitivity: Float = 0.015f,
    val acceleration: Float = 0.35f,
    val invert: Boolean = false,
    val minNorm: Float = 0f,
    val maxNorm: Float = 1f,
    val smoothing: Float = 0.25f,
)

data class TransportBinding(
    val action: TransportAction,
    val isNote: Boolean, // true = Note On (handles both Trnspt nOff & wOff), false = CC >= 64
    val number: Int,     // MIDI note or CC number
    val channel: Int = -1, // -1 = any
    val requiresShift: Boolean = false,
    val learned: Boolean = false,
)

data class MidiMappingProfile(
    val id: String = "mpk-mini-iv-default",
    val name: String = "Akai MPK mini IV · Shoegaze",
    val deviceIdentity: String = "Akai MPK mini IV",
    val portRoles: Map<String, AkaiPortRole> = emptyMap(),
    val velocityCurve: VelocityCurve = VelocityCurve.LINEAR,
    val padFullLevel: Boolean = false,
    val padChannel: Int = 9, // MIDI channel 10 (0-based 9)
    val sendsNoteOff: Boolean = false,
    val shiftCcOrNote: Int = 119,
    val shiftIsNote: Boolean = false,
    val knobs: List<KnobSlotMapping> = defaultKnobs(),
    val transport: List<TransportBinding> = defaultTransport(),
    val softTakeoverThreshold: Float = 0.06f,
) {
    companion object {
        fun defaultKnobs(): List<KnobSlotMapping> = (0 until 8).map { i ->
            // Akai MPK mini IV User Preset CCs 20..27 (also learnable to 70..77 or relative)
            KnobSlotMapping(slot = i, cc = 20 + i)
        }

        fun defaultTransport(): List<TransportBinding> = listOf(
            // Candidate messages only. Use Learn to match the actual preset. Tap has no assumed number.
            TransportBinding(TransportAction.UNDO, isNote = false, number = 114),
            TransportBinding(TransportAction.LOOP, isNote = false, number = 115),
            TransportBinding(TransportAction.PLAY_STOP, isNote = false, number = 116),
            TransportBinding(TransportAction.RECORD, isNote = false, number = 117),
            TransportBinding(TransportAction.OVERDUB, isNote = false, number = 118),
            // Note-mode transport defaults (Akai Trnspt wOff/nOff on Software Control port)
            TransportBinding(TransportAction.UNDO, isNote = true, number = 91),
            TransportBinding(TransportAction.LOOP, isNote = true, number = 86),
            TransportBinding(TransportAction.PLAY_STOP, isNote = true, number = 94),
            TransportBinding(TransportAction.RECORD, isNote = true, number = 95),
            TransportBinding(TransportAction.OVERDUB, isNote = true, number = 93),
            // Shift layer
            TransportBinding(TransportAction.REDO, isNote = false, number = 114, requiresShift = true),
            TransportBinding(TransportAction.CONTINUE, isNote = false, number = 116, requiresShift = true),
            TransportBinding(TransportAction.QUANTIZE, isNote = false, number = 117, requiresShift = true),
            TransportBinding(TransportAction.AUTOMATION, isNote = false, number = 118, requiresShift = true),
            TransportBinding(TransportAction.REDO, isNote = true, number = 91, requiresShift = true),
            TransportBinding(TransportAction.CONTINUE, isNote = true, number = 94, requiresShift = true),
            TransportBinding(TransportAction.QUANTIZE, isNote = true, number = 95, requiresShift = true),
            TransportBinding(TransportAction.AUTOMATION, isNote = true, number = 93, requiresShift = true),
        )

        fun fromJson(o: JSONObject): MidiMappingProfile {
            val rolesObj = o.optJSONObject("portRoles")
            val roles = buildMap {
                if (rolesObj != null) {
                    val keys = rolesObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        runCatching { AkaiPortRole.valueOf(rolesObj.getString(k)) }.getOrNull()?.let { put(k, it) }
                    }
                }
            }
            val knobsArr = o.optJSONArray("knobs")
            val knobs = knobsArr?.let { a ->
                List(a.length()) { i ->
                    val k = a.getJSONObject(i)
                    KnobSlotMapping(
                        slot = k.optInt("slot", i).coerceIn(0, 7),
                        cc = k.optInt("cc", 20 + i).coerceIn(0, 127),
                        channel = k.optInt("ch", -1).coerceIn(-1, 15),
                        mode = runCatching { KnobMode.valueOf(k.optString("mode", "ABSOLUTE")) }.getOrDefault(KnobMode.ABSOLUTE),
                        sensitivity = k.optDouble("sens", 0.015).toFloat().coerceIn(0.002f, 0.1f),
                        acceleration = k.optDouble("accel", 0.35).toFloat().coerceIn(0f, 1f),
                        invert = k.optBoolean("inv", false),
                        minNorm = k.optDouble("min", 0.0).toFloat().coerceIn(0f, 1f),
                        maxNorm = k.optDouble("max", 1.0).toFloat().coerceIn(0f, 1f),
                        smoothing = k.optDouble("smooth", 0.25).toFloat().coerceIn(0f, 0.9f),
                    )
                }
            } ?: defaultKnobs()
            val trArr = o.optJSONArray("transport")
            val tr = trArr?.let { a ->
                (0 until a.length()).mapNotNull { i ->
                    val t = a.getJSONObject(i)
                    val act = runCatching { TransportAction.valueOf(t.getString("action")) }.getOrNull() ?: return@mapNotNull null
                    TransportBinding(act, t.optBoolean("isNote", false), t.optInt("num", 0).coerceIn(0, 127),
                        t.optInt("ch", -1).coerceIn(-1, 15), t.optBoolean("shift", false),
                        t.optBoolean("learned", false))
                }
            } ?: defaultTransport()
            return MidiMappingProfile(
                id = o.optString("id", "mpk-mini-iv-custom"),
                name = o.optString("name", "Akai MPK mini IV"),
                deviceIdentity = o.optString("deviceIdentity", "Akai MPK mini IV"),
                portRoles = roles,
                velocityCurve = runCatching { VelocityCurve.valueOf(o.optString("velocityCurve", "LINEAR")) }.getOrDefault(VelocityCurve.LINEAR),
                padFullLevel = o.optBoolean("padFullLevel", false),
                padChannel = o.optInt("padChannel", 9).coerceIn(0, 15),
                shiftCcOrNote = o.optInt("shiftCcOrNote", 119).coerceIn(0, 127),
                shiftIsNote = o.optBoolean("shiftIsNote", false),
                knobs = knobs,
                sendsNoteOff = o.optBoolean("wOff", false),
                transport = if (o.optInt("mappingVersion") >= 2) tr else {
                    val learned = tr.filter { it.learned }
                    learned + defaultTransport().filterNot { d -> learned.any {
                        it.action == d.action || (it.number == d.number && it.isNote == d.isNote && it.requiresShift == d.requiresShift)
                    } }
                },
                softTakeoverThreshold = o.optDouble("softTakeoverThreshold", 0.06).toFloat().coerceIn(0.01f, 0.25f),
            )
        }
    }

    fun detectConflicts(): List<String> {
        val issues = mutableListOf<String>()
        val knobCcs = knobs.groupBy { it.cc to it.channel }.filter { it.value.size > 1 }
        for ((k, slots) in knobCcs) {
            issues += "Knob CC ${k.first} mapped to multiple slots: ${slots.joinToString { "K${it.slot + 1}" }}"
        }
        val trKeys = transport.groupBy { Triple(it.isNote, it.number, it.requiresShift) }.filter { it.value.size > 1 }
        for ((k, list) in trKeys) {
            issues += "${if (k.first) "Note" else "CC"} ${k.second} mapped to multiple transport actions: ${list.joinToString { it.action.label }}"
        }
        for (b in transport.filter { !it.isNote }) if (knobs.any { it.cc == b.number &&
            (it.channel < 0 || b.channel < 0 || it.channel == b.channel) }) issues += "CC ${b.number} also assigned to a knob"
        return issues
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("mappingVersion", 2)
        put("wOff", sendsNoteOff)
        put("id", id)
        put("name", name)
        put("deviceIdentity", deviceIdentity)
        put("velocityCurve", velocityCurve.name)
        put("padFullLevel", padFullLevel)
        put("padChannel", padChannel)
        put("shiftCcOrNote", shiftCcOrNote)
        put("shiftIsNote", shiftIsNote)
        put("softTakeoverThreshold", softTakeoverThreshold.toDouble())
        put("portRoles", JSONObject().apply { for ((k, v) in portRoles) put(k, v.name) })
        put("knobs", JSONArray(knobs.map { k ->
            JSONObject().apply {
                put("slot", k.slot); put("cc", k.cc); put("ch", k.channel)
                put("mode", k.mode.name); put("sens", k.sensitivity.toDouble())
                put("accel", k.acceleration.toDouble()); put("inv", k.invert)
                put("min", k.minNorm.toDouble()); put("max", k.maxNorm.toDouble())
                put("smooth", k.smoothing.toDouble())
            }
        }))
        put("transport", JSONArray(transport.map { t ->
            JSONObject().apply {
                put("action", t.action.name); put("isNote", t.isNote)
                put("num", t.number); put("ch", t.channel); put("shift", t.requiresShift)
                if (t.learned) put("learned", true)
            }
        }))
    }
}

data class MidiMonitorEntry(
    val timestampNs: Long,
    val portId: String,
    val channel: Int,
    val decoded: String,
    val rawHex: String,
    val destination: String,
)

sealed interface MidiLearnTarget {
    data object Shift : MidiLearnTarget
    data class Knob(val slot: Int) : MidiLearnTarget
    data class Transport(val action: TransportAction, val requiresShift: Boolean = false) : MidiLearnTarget
}

data class KnobPickupState(
    val slot: Int,
    val caught: Boolean = true,
    val hardwareNorm: Float = 0f,
    val targetNorm: Float = 0f,
)

sealed interface RoutedMidiOutcome {
    data class MusicalEvent(
        val type: Int,
        val channel: Int,
        val data1: Int,
        val data2: Int,
        val value: Float,
        val timestampNs: Long,
        val portId: String,
    ) : RoutedMidiOutcome

    data class KnobMoved(
        val page: HardwarePage,
        val slot: Int,
        val normValue: Float,
        val caught: Boolean,
    ) : RoutedMidiOutcome

    data class TransportTriggered(val action: TransportAction) : RoutedMidiOutcome
    data class Learned(val target: MidiLearnTarget, val summary: String) : RoutedMidiOutcome
    data class ClockRealTime(val kind: MidiRealTimeKind, val timestampNs: Long) : RoutedMidiOutcome
    data class Ignored(val reason: String) : RoutedMidiOutcome
}

/**
 * Stateful Akai MPK mini IV router:
 * - Maps ports to the 5 logical Akai roles (or Combined/Manual).
 * - Deduplicates mirrored cross-port frames without eating real unisons/flams/repeats.
 * - Handles Absolute soft-takeover pickup & calibrated Relative encoders cleanly.
 * - Handles Transport buttons (both `Trnspt nOff` and `wOff`) firing strictly once
 *   per press while keeping control notes strictly out of musical recordings.
 * - Supports Learn mode (suppressing commands while learning) & live MIDI monitor trace.
 */
class MpkControlRouter(
    initialProfile: MidiMappingProfile = MidiMappingProfile(),
) {
    var profile: MidiMappingProfile = initialProfile
    var activePage: HardwarePage = HardwarePage.SHOEGAZE
        private set
    var learnTarget: MidiLearnTarget? = null
    var shiftHeld: Boolean = false
        private set
    var droppedCount: Long = 0L

    private val currentTargets = FloatArray(8) { 0.5f }
    private val knobCaught = BooleanArray(8) { true }
    private val lastHwNorm = FloatArray(8) { -1f }
    private val smoothedNorm = FloatArray(8) { 0.5f }
    private val transportPressed = HashSet<Triple<String, Int, Int>>()

    @Synchronized fun resetInput() {
        shiftHeld = false
        transportPressed.clear()
        recentByMsg.clear()
        learnTarget = null
    }

    // Cross-port dedup memory: (status, ch, d1, d2) -> (lastPortId, lastTimestampNs)
    private val recentByMsg = HashMap<Int, Pair<String, Long>>()

    // Bounded ring buffer for live MIDI Monitor & sanitized JSON trace export
    private val monitor = ArrayDeque<MidiMonitorEntry>(256)

    fun setPage(page: HardwarePage, targetNorms: FloatArray) {
        if (activePage != page) {
            activePage = page
            syncTargets(targetNorms, requirePickup = true)
        }
    }

    fun syncTargets(targetNorms: FloatArray, requirePickup: Boolean = true) {
        for (i in 0 until minOf(8, targetNorms.size)) {
            val next = targetNorms[i].coerceIn(0f, 1f)
            currentTargets[i] = next
            smoothedNorm[i] = next
            val mapping = profile.knobs.find { it.slot == i }
            if (requirePickup && mapping?.mode == KnobMode.ABSOLUTE && lastHwNorm[i] >= 0f) {
                knobCaught[i] = abs(lastHwNorm[i] - next) <= profile.softTakeoverThreshold
            } else {
                knobCaught[i] = true
            }
        }
    }

    fun pickupStates(): List<KnobPickupState> = (0 until 8).map { i ->
        KnobPickupState(i, knobCaught[i], lastHwNorm[i].coerceAtLeast(0f), currentTargets[i])
    }

    fun recentMonitorEntries(): List<MidiMonitorEntry> = synchronized(monitor) { monitor.toList() }

    fun exportSanitizedTraceJson(): String {
        val arr = JSONArray()
        for (e in recentMonitorEntries()) {
            arr.put(
                JSONObject()
                    .put("tsNs", e.timestampNs)
                    .put("port", e.portId)
                    .put("ch", e.channel + 1)
                    .put("decoded", e.decoded)
                    .put("raw", e.rawHex)
                    .put("dest", e.destination),
            )
        }
        return JSONObject()
            .put("profile", profile.name)
            .put("dropped", droppedCount)
            .put("events", arr)
            .toString(2)
    }

    fun roleForPort(portId: String, portName: String, portIndex: Int): AkaiPortRole {
        profile.portRoles[portId]?.let { return it }
        val lower = portName.lowercase()
        return when {
            "plugin" in lower -> AkaiPortRole.PLUGIN
            "software" in lower || "ctrl" in lower || "control" in lower -> AkaiPortRole.SOFTWARE_CONTROL
            "daw" in lower -> AkaiPortRole.DAW
            "din" in lower -> AkaiPortRole.DIN_OUT
            // Unknown or numbered ports default to performance until explicitly assigned.
            else -> AkaiPortRole.MIDI
        }
    }

    @Synchronized fun route(
        portId: String,
        portName: String,
        portIndex: Int,
        msg: ParsedMidiMessage,
    ): RoutedMidiOutcome {
        val role = roleForPort(portId, portName, portIndex)
        if (role == AkaiPortRole.PLUGIN || role == AkaiPortRole.IGNORED || role == AkaiPortRole.DIN_OUT) {
            recordMonitor(msg, portId, "Ignored (${role.name})")
            return RoutedMidiOutcome.Ignored("Port inactive: ${role.name}")
        }

        if (msg.realTime != null) {
            recordMonitor(msg, portId, "Clock/${msg.realTime.name}")
            return RoutedMidiOutcome.ClockRealTime(msg.realTime, msg.timestampNs)
        }
        // Mirrored-port deduplication: only drop when an identical message arrives on a
        // DIFFERENT port within 3 ms. Same-port chords, flams, and rapid repeats pass 100%!
        val sig = (msg.statusByte shl 16) or (msg.data1 shl 8) or msg.data2
        val prev = recentByMsg[sig]
        if (prev != null && prev.first != portId && prev.first.substringBeforeLast(":") == portId.substringBeforeLast(":") && abs(msg.timestampNs - prev.second) <= 3_000_000L) {
            recordMonitor(msg, portId, "Deduped (mirrored port)")
            return RoutedMidiOutcome.Ignored("Mirrored port duplicate")
        }
        if (recentByMsg.size >= 2048) recentByMsg.clear()
        recentByMsg[sig] = portId to msg.timestampNs

        // Shift key tracking (only on control ports or CC bindings, never stealing musical notes)
        val allowControl = role == AkaiPortRole.SOFTWARE_CONTROL || role == AkaiPortRole.DAW || role == AkaiPortRole.COMBINED
        if (allowControl && learnTarget != MidiLearnTarget.Shift &&
            ((profile.shiftIsNote && (msg.type == MIDI_EV_NOTE_ON || msg.type == MIDI_EV_NOTE_OFF) && msg.data1 == profile.shiftCcOrNote) ||
                (!profile.shiftIsNote && msg.type == MIDI_EV_CC && msg.data1 == profile.shiftCcOrNote))
        ) {
            shiftHeld = if (profile.shiftIsNote) msg.type == MIDI_EV_NOTE_ON else msg.data2 >= 64
            recordMonitor(msg, portId, "Shift=${if (shiftHeld) "ON" else "OFF"}")
            return RoutedMidiOutcome.Ignored("Shift modifier")
        }

        // Transport bindings:
        // - Confirmed control ports (SOFTWARE_CONTROL, DAW, or user-selected COMBINED) match all bindings.
        // - Performance MIDI port ONLY matches explicitly learned non-conflicting CC bindings (never swallows musical notes!).
        val isNote = msg.type == MIDI_EV_NOTE_ON || msg.type == MIDI_EV_NOTE_OFF
        val isCc = msg.type == MIDI_EV_CC
        val learning = learnTarget
        val release = (isNote && msg.type == MIDI_EV_NOTE_OFF) || (isCc && msg.data2 < 64)
        if (learning != null && (isCc || isNote) && (!release || (isCc && learning is MidiLearnTarget.Knob))) {
            if (learning is MidiLearnTarget.Knob && !isCc) return RoutedMidiOutcome.Ignored("Turn a knob")
            if ((isNote || learning == MidiLearnTarget.Shift) && !allowControl) {
                recordMonitor(msg, portId, "Choose DAW or Combined for transport notes")
                return RoutedMidiOutcome.Ignored("Choose a control port")
            }
            learnTarget = null
            val target = if (learning is MidiLearnTarget.Transport && shiftHeld) learning.copy(requiresShift = true) else learning
            val summary = applyLearnedBinding(target, msg)
            recordMonitor(msg, portId, "Learn: $summary")
            return RoutedMidiOutcome.Learned(target, summary)
        }
        if (isCc || isNote) {
            val key = Triple(portId, msg.channel, msg.data1 + if (isCc) 128 else 0)
            val candidates = profile.transport.filter {
                (allowControl || (isCc && it.learned)) && it.isNote == isNote &&
                    it.number == msg.data1 && (it.channel < 0 || it.channel == msg.channel)
            }
            if (release && (transportPressed.remove(key) || candidates.isNotEmpty())) {
                return RoutedMidiOutcome.Ignored("Transport release")
            }
            val match = candidates.firstOrNull { it.requiresShift == shiftHeld }
            if (match != null) {
                if ((isCc || profile.sendsNoteOff) && !transportPressed.add(key))
                    return RoutedMidiOutcome.Ignored("Held")
                recordMonitor(msg, portId, "Transport: ${match.action.label}")
                return RoutedMidiOutcome.TransportTriggered(match.action)
            }
            if (candidates.isNotEmpty()) return RoutedMidiOutcome.Ignored("Hardware-local or unmapped shift layer")
        }

        // Knob bindings (CC 20..27 or learned CCs)
        if (msg.type == MIDI_EV_CC) {
            val knob = profile.knobs.firstOrNull { k ->
                k.cc == msg.data1 && (k.channel < 0 || k.channel == msg.channel)
            }
            if (knob != null) {
                val outcome = processKnob(knob, msg.data2)
                recordMonitor(msg, portId, "Knob K${knob.slot + 1} (${activePage.label}) = ${(outcome.normValue * 100).roundToInt()}%${if (!outcome.caught) " [PICKUP]" else ""}")
                return outcome
            }
        }

        // Musical events (only from MIDI / COMBINED / DAW if not consumed by control)
        if (role == AkaiPortRole.SOFTWARE_CONTROL || role == AkaiPortRole.DAW) {
            recordMonitor(msg, portId, "Control port unmapped")
            return RoutedMidiOutcome.Ignored("Unmapped on control port")
        }

        if (msg.type in listOf(
                MIDI_EV_NOTE_ON, MIDI_EV_NOTE_OFF, MIDI_EV_CC, MIDI_EV_PITCH_BEND,
                MIDI_EV_CHANNEL_PRESSURE, MIDI_EV_POLY_AFTERTOUCH, MIDI_EV_ALL_NOTES_OFF,
            )
        ) {
            val outVel = if (msg.type == MIDI_EV_NOTE_ON) shapeVelocity(msg.data2, msg.channel == profile.padChannel) else msg.data2
            val outVal = when (msg.type) {
                MIDI_EV_NOTE_ON -> outVel / 127f
                MIDI_EV_PITCH_BEND -> msg.value
                else -> msg.value
            }
            recordMonitor(msg, portId, "Musical ch${msg.channel + 1}")
            return RoutedMidiOutcome.MusicalEvent(
                type = msg.type,
                channel = msg.channel,
                data1 = msg.data1,
                data2 = outVel,
                value = outVal,
                timestampNs = msg.timestampNs,
                portId = portId,
            )
        }

        recordMonitor(msg, portId, "Unhandled")
        return RoutedMidiOutcome.Ignored("Unhandled message")
    }

    private fun shapeVelocity(rawVel: Int, isPad: Boolean): Int {
        val v = rawVel.coerceIn(1, 127)
        if (isPad && profile.padFullLevel) return 127
        val norm = v / 127f
        val shaped = when (profile.velocityCurve) {
            VelocityCurve.LINEAR -> norm
            VelocityCurve.SOFT -> kotlin.math.sqrt(norm)
            VelocityCurve.HARD -> norm * norm
            VelocityCurve.FULL -> 1f
        }
        return (shaped * 127f).roundToInt().coerceIn(1, 127)
    }

    private fun processKnob(knob: KnobSlotMapping, raw7: Int): RoutedMidiOutcome.KnobMoved {
        val slot = knob.slot.coerceIn(0, 7)
        val cur = currentTargets[slot]
        val next = when (knob.mode) {
            KnobMode.ABSOLUTE -> {
                var hw = raw7 / 127f
                if (knob.invert) hw = 1f - hw
                val mapped = (knob.minNorm + hw * (knob.maxNorm - knob.minNorm)).coerceIn(0f, 1f)
                val prevHw = lastHwNorm[slot]
                lastHwNorm[slot] = mapped
                if (!knobCaught[slot]) {
                    val crossed = prevHw >= 0f && ((prevHw <= cur && mapped >= cur) || (prevHw >= cur && mapped <= cur))
                    if (abs(mapped - cur) <= profile.softTakeoverThreshold || crossed) {
                        knobCaught[slot] = true
                    } else {
                        return RoutedMidiOutcome.KnobMoved(activePage, slot, cur, caught = false)
                    }
                }
                val alpha = 1f - knob.smoothing.coerceIn(0f, 0.85f)
                smoothedNorm[slot] = smoothedNorm[slot] + alpha * (mapped - smoothedNorm[slot])
                smoothedNorm[slot]
            }
            KnobMode.RELATIVE_TWOS_COMP -> {
                val delta = if (raw7 < 64) raw7 else raw7 - 128
                applyRelativeDelta(knob, slot, delta)
            }
            KnobMode.RELATIVE_BIN_OFFSET -> {
                val delta = raw7 - 64
                applyRelativeDelta(knob, slot, delta)
            }
            KnobMode.RELATIVE_SIGN_BIT -> {
                val mag = raw7 and 0x3F
                val delta = if ((raw7 and 0x40) != 0) -mag else mag
                applyRelativeDelta(knob, slot, delta)
            }
        }
        currentTargets[slot] = next.coerceIn(0f, 1f)
        return RoutedMidiOutcome.KnobMoved(activePage, slot, currentTargets[slot], caught = true)
    }

    private fun applyRelativeDelta(knob: KnobSlotMapping, slot: Int, rawDelta: Int): Float {
        if (rawDelta == 0) return currentTargets[slot]
        val dir = if (knob.invert) -rawDelta else rawDelta
        val accel = 1f + knob.acceleration * (abs(dir) - 1).coerceAtLeast(0)
        val step = dir * knob.sensitivity * accel
        knobCaught[slot] = true
        return (currentTargets[slot] + step).coerceIn(knob.minNorm, knob.maxNorm)
    }

    private fun applyLearnedBinding(target: MidiLearnTarget, msg: ParsedMidiMessage): String = when (target) {
        MidiLearnTarget.Shift -> {
            profile = profile.copy(shiftCcOrNote = msg.data1, shiftIsNote = msg.type == MIDI_EV_NOTE_ON)
            "Shift ← " + msg.summary()
        }
        is MidiLearnTarget.Knob -> {
            val updated = profile.knobs.map { k ->
                if (k.slot == target.slot) k.copy(cc = msg.data1, channel = msg.channel) else k
            }
            profile = profile.copy(knobs = updated)
            "K${target.slot + 1} <- CC ${msg.data1} (ch ${msg.channel + 1})"
        }
        is MidiLearnTarget.Transport -> {
            val isNote = msg.type == MIDI_EV_NOTE_ON
            val kept = profile.transport.filterNot { it.action == target.action ||
                (it.isNote == isNote && it.number == msg.data1 && it.requiresShift == target.requiresShift &&
                    (it.channel < 0 || it.channel == msg.channel)) }
            val bindings = mutableListOf(TransportBinding(target.action, isNote, msg.data1, msg.channel, target.requiresShift, learned = true))
            if (target.action == TransportAction.TAP_TEMPO && !target.requiresShift &&
                kept.none { it.action == TransportAction.METRONOME && it.learned }) {
                bindings += TransportBinding(TransportAction.METRONOME,isNote,msg.data1,msg.channel,requiresShift=true)
            }
            profile = profile.copy(
                transport = bindings + kept.filterNot { b -> bindings.any { it.isNote==b.isNote && it.number==b.number && it.requiresShift==b.requiresShift && (it.channel==b.channel || b.channel<0) } },
            )
            "${target.action.label} <- ${if (isNote) "Note" else "CC"} ${msg.data1} (ch ${msg.channel + 1})"
        }
    }

    private fun recordMonitor(msg: ParsedMidiMessage, portId: String, dest: String) {
        synchronized(monitor) {
            if (monitor.size >= 256) monitor.removeFirst()
            monitor.addLast(
                MidiMonitorEntry(
                    timestampNs = msg.timestampNs,
                    portId = portId,
                    channel = msg.channel,
                    decoded = msg.summary(),
                    rawHex = msg.rawHex(),
                    destination = dest,
                ),
            )
        }
    }

    companion object {
        /** Optional, reproducible MPK mini IV User Preset recipe (never auto-flashed to hardware). */
        val MPK_USER_PRESET_RECIPE: String = """
            Optional Akai MPK mini IV User Preset Recipe (never auto-overwritten):
            • Shift + Plugin/DAW → choose your User Preset slot
            • Shift + Oct− / Oct+ → set Keys & Knobs to Ch 1, Pads to Ch 10
            • Pad Bank A: Notes 36–43 · Pad Bank B: Notes 44–51 · Mode: Notes · Toggle: Off · Aftertouch: Poly
            • Knobs K1–K8: CC 20–27 · Absolute (or Relative 2's Comp; calibrate inside NôS MIDI Setup)
            • Match Trnspt to nOff (press only) or wOff (press + release). Learn the messages your preset sends.
            • Shift + Pad 5 toggles hardware chords. Shift + Pad 6 edits them. Leave NôS chords off.
            • Shift + Play continues, Shift + Record toggles Record Q, Shift + Overdub changes automation.
            • Shift + Loop (Global): set External if enabling NôS Outbound MIDI Clock, else Internal
            • DIN MIDI Out (Port 5): set DINsrc = USB on hardware only when routing external gear
        """.trimIndent()
    }
}
