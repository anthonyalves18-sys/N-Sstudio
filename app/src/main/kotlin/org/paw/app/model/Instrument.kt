package org.paw.app.model

import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import org.json.JSONArray
import org.json.JSONObject

const val TRACK_INSTRUMENT = 2

// Mirrors MidiEventType in MidiTypes.h
const val MIDI_EV_NONE = 0
const val MIDI_EV_NOTE_ON = 1
const val MIDI_EV_NOTE_OFF = 2
const val MIDI_EV_POLY_AFTERTOUCH = 3
const val MIDI_EV_CC = 4
const val MIDI_EV_CHANNEL_PRESSURE = 5
const val MIDI_EV_PITCH_BEND = 6
const val MIDI_EV_ALL_NOTES_OFF = 7
const val MIDI_EV_PANIC = 8
const val MIDI_EV_PARAM_SET = 9

// Mirrors InstPatchId in MidiTypes.h
const val PATCH_GLASS_STRUM = 0
const val PATCH_GLIDE_GUITAR = 1
const val PATCH_REVERSE_BLOOM = 2
const val PATCH_WALL_OF_GUITARS = 3
const val PATCH_VOCAL_HAZE = 4
const val PATCH_QUIET_BRIDGE = 5
const val PATCH_ANCHOR_BASS = 6
const val PATCH_ROOM_KIT = 7

// Mirrors InstParam in MidiTypes.h
const val INST_PATCH = 0
const val INST_PICK_BRIGHTNESS = 1
const val INST_STRUM_SPREAD_MS = 2
const val INST_DRIVE = 3
const val INST_CAB_TONE = 4
const val INST_CHORUS_DEPTH = 5
const val INST_DELAY_FEEDBACK = 6
const val INST_REVERB_DECAY = 7
const val INST_WASH_BLEND = 8
const val INST_VOCAL_SPACE = 9
const val INST_REVERB_PRE_DRIVE = 10
const val INST_GUITAR_VOICING = 11
const val INST_STRUM_DIR = 12
const val INST_MUTE_ATTACK = 13
const val INST_BEND_RANGE_CENTS = 14
const val INST_DELAY_WET = 15
const val INST_REVERB_WET = 16
const val INST_CHORUS_WET = 17
const val INST_ATTACK_MS = 18
const val INST_DECAY_MS = 19
const val INST_SUSTAIN = 20
const val INST_RELEASE_MS = 21
const val INST_REVERSE_MODE = 22
const val INST_WALL_WIDTH = 23
const val INST_SAMPLE_ROOT = 24
const val INST_SAMPLE_REVERSE = 25
const val INST_SAMPLE_LOOP = 26
const val INST_QUALITY_MODE = 27
const val INST_GUITAR_ENGINE = 28    // 0 = Sampled Electric Guitar (default), 1 = Legacy Waveguide (v0.14.0 compat)
const val INST_AMP_BYPASS = 29       // 0 = Amp + Cab IR active, 1 = Dry recorded guitar pickup
const val INST_AMBIENCE_BYPASS = 30  // 0 = Chorus/Delay/Bloom/Galactic active, 1 = Ambience bypassed
const val INST_CAB_IR = 31           // 0 = Orange PPC212V Dark, 1 = 4x12 Grit, 2 = 2x12 Tower, 3 = 4x12 Shine
const val INST_ARTICULATION = 32     // 0 = Picked Sustain, 1 = Palm Muted / Staccato, 2 = Sustained Chord
const val INST_CHORD_SHAPE = 33      // 0 = Auto, 1 = Sus2, 2 = Maj9, 3 = Min9, 4 = Power 5th, 5 = Sus4
const val INST_CHORD_INVERSION = 34  // 0 = Root, 1 = 1st Inv, 2 = 2nd Inv
const val INST_LEVEL_MATCH = 35      // 0 = Off, 1 = Loudness-matched audition
const val INST_PARAM_COUNT = 36

val CAB_IR_NAMES: List<String> = listOf(
    "Orange PPC212V Dark",
    "4×12 Grit (Rock)",
    "2×12 Tower (Rock)",
    "4×12 Shine (Rock)",
)

val ARTICULATION_NAMES: List<String> = listOf("Picked", "Muted", "Sustained")
val CHORD_SHAPE_NAMES: List<String> = listOf("Auto", "Sus2", "Maj9", "Min9", "5th", "Sus4")
val CHORD_INVERSION_NAMES: List<String> = listOf("Root", "1st Inv", "2nd Inv")

private val CHORD_INTERVALS = arrayOf(
    intArrayOf(0, 7, 12, 14), // Sus2 / add9
    intArrayOf(0, 7, 11, 14), // Maj9
    intArrayOf(0, 3, 7, 14),  // Min9
    intArrayOf(0, 7, 12, 19), // Power 5th + oct
    intArrayOf(0, 5, 7, 12),  // Sus4
)

/** Matches ShoegazeSynth.cpp one-key chord expansion so live UI & editable clips agree identically. */
fun expandOneKeyChord(rootNote: Int, shapeParam: Int, inversion: Int): List<Int> {
    val shapeIdx = if (shapeParam in 1..5) shapeParam - 1 else (rootNote.coerceIn(0, 127) % 4)
    val inv = inversion.coerceIn(0, 2)
    val base = rootNote.coerceIn(38, 64)
    val out = IntArray(4) { s ->
        var p = base + CHORD_INTERVALS[shapeIdx][s]
        if (s < inv) p += 12
        p.coerceIn(36, 86)
    }
    out.sort()
    return out.toList()
}

data class InstParamDef(
    val index: Int,
    val name: String,
    val shortName: String,
    val min: Float,
    val max: Float,
    val unit: String = "%",
    val isToggle: Boolean = false,
    val isInt: Boolean = false,
) {
    fun formatValue(v: Float): String = when {
        index == INST_CAB_IR -> CAB_IR_NAMES.getOrElse(v.roundToInt()) { "Cab" }
        index == INST_ARTICULATION -> ARTICULATION_NAMES.getOrElse(v.roundToInt()) { "Picked" }
        index == INST_CHORD_SHAPE -> CHORD_SHAPE_NAMES.getOrElse(v.roundToInt()) { "Auto" }
        index == INST_CHORD_INVERSION -> CHORD_INVERSION_NAMES.getOrElse(v.roundToInt()) { "Root" }
        isToggle -> if (v >= 0.5f) "On" else "Off"
        isInt -> v.roundToInt().toString()
        unit == "ms" -> "${v.roundToInt()} ms"
        unit == "ct" -> "±${v.roundToInt()} ct"
        unit == "%" -> "${(v * 100f).roundToInt()}%"
        else -> "%.2f".format(v)
    }
}

val INST_PARAM_DEFS: List<InstParamDef> = listOf(
    InstParamDef(INST_PATCH, "Patch", "Patch", 0f, 7f, "", isInt = true),
    InstParamDef(INST_PICK_BRIGHTNESS, "Pickup Tone", "Tone", 0f, 1f, "%"),
    InstParamDef(INST_STRUM_SPREAD_MS, "Strum Spread", "Strum", 0f, 90f, "ms"),
    InstParamDef(INST_DRIVE, "Amp Drive", "Drive", 0f, 1f, "%"),
    InstParamDef(INST_CAB_TONE, "Cab Presence", "Cab", 0f, 1f, "%"),
    InstParamDef(INST_CHORUS_DEPTH, "Chorus Depth", "Chorus", 0f, 1f, "%"),
    InstParamDef(INST_DELAY_FEEDBACK, "Delay Feedback", "Dly FB", 0f, 0.85f, "%"),
    InstParamDef(INST_REVERB_DECAY, "Galactic Decay", "Rev Dec", 0f, 1f, "%"),
    InstParamDef(INST_WASH_BLEND, "Ambience Blend", "Wash", 0f, 1f, "%"),
    InstParamDef(INST_VOCAL_SPACE, "Vocal-Space Carve", "VocSpc", 0f, 1f, "%"),
    InstParamDef(INST_REVERB_PRE_DRIVE, "Pre-Amp Wash", "Rev>Amp", 0f, 1f, "%"),
    InstParamDef(INST_GUITAR_VOICING, "Guitar Voicing", "Voice", 0f, 2f, "", isInt = true),
    InstParamDef(INST_STRUM_DIR, "Strum Direction", "Dir", 0f, 2f, "", isInt = true),
    InstParamDef(INST_MUTE_ATTACK, "Palm Mute", "Mute", 0f, 1f, "%"),
    InstParamDef(INST_BEND_RANGE_CENTS, "Tremolo Bend Range", "Bend", 25f, 1200f, "ct"),
    InstParamDef(INST_DELAY_WET, "Delay Wet", "Dly Wet", 0f, 1f, "%"),
    InstParamDef(INST_REVERB_WET, "Reverb Return", "Rev Wet", 0f, 1f, "%"),
    InstParamDef(INST_CHORUS_WET, "Chorus Wet", "Chr Wet", 0f, 1f, "%"),
    InstParamDef(INST_ATTACK_MS, "Attack", "Atk", 1f, 2000f, "ms"),
    InstParamDef(INST_DECAY_MS, "Decay", "Dec", 20f, 4000f, "ms"),
    InstParamDef(INST_SUSTAIN, "Sustain", "Sus", 0.05f, 1f, "%"),
    InstParamDef(INST_RELEASE_MS, "Release", "Rel", 15f, 4000f, "ms"),
    InstParamDef(INST_REVERSE_MODE, "Buffered Reverse (180ms)", "RevBuf", 0f, 1f, "", isToggle = true),
    InstParamDef(INST_WALL_WIDTH, "Wall Stereo Width", "Width", 0f, 1f, "%"),
    InstParamDef(INST_SAMPLE_ROOT, "Sample Root Note", "Root", 0f, 127f, "", isInt = true),
    InstParamDef(INST_SAMPLE_REVERSE, "Sample Reverse", "Rev", 0f, 1f, "", isToggle = true),
    InstParamDef(INST_SAMPLE_LOOP, "Sustain Loop", "Loop", 0f, 1f, "", isToggle = true),
    InstParamDef(INST_QUALITY_MODE, "High-Quality Mode", "HQ", 0f, 1f, "", isToggle = true),
    InstParamDef(INST_GUITAR_ENGINE, "Guitar Engine", "Eng", 0f, 1f, "", isToggle = true),
    InstParamDef(INST_AMP_BYPASS, "Bypass Amp + Cab", "DrySrc", 0f, 1f, "", isToggle = true),
    InstParamDef(INST_AMBIENCE_BYPASS, "Bypass Ambience", "DryAmb", 0f, 1f, "", isToggle = true),
    InstParamDef(INST_CAB_IR, "Cabinet IR", "Cab IR", 0f, 3f, "", isInt = true),
    InstParamDef(INST_ARTICULATION, "Articulation", "Artic", 0f, 2f, "", isInt = true),
    InstParamDef(INST_CHORD_SHAPE, "One-Key Chord Shape", "Chord", 0f, 5f, "", isInt = true),
    InstParamDef(INST_CHORD_INVERSION, "Chord Inversion", "Inv", 0f, 2f, "", isInt = true),
    InstParamDef(INST_LEVEL_MATCH, "Level-Matched Audition", "Match", 0f, 1f, "", isToggle = true),
)

/** Hardware Knob Page 1 (Shoegaze): K1..K8 map to these instrument parameter indices. */
val SHOEGAZE_PAGE_PARAMS = intArrayOf(
    INST_PICK_BRIGHTNESS,
    INST_STRUM_SPREAD_MS,
    INST_DRIVE,
    INST_CAB_TONE,
    INST_CHORUS_DEPTH,
    INST_DELAY_FEEDBACK,
    INST_REVERB_DECAY,
    INST_WASH_BLEND,
)

/** Default Pad Bank A (notes 36..43) & Bank B (notes 44..51) labels. */
val DEFAULT_PAD_LABELS = listOf(
    "Kick", "Snare", "Closed Hat", "Open Hat", "Low Tom", "High Tom", "Crash", "Ride",
    "Rev Swell", "Gtr Wash", "Muted Pluck", "Cym Swell", "Drone", "Shimmer", "User Slice 1", "User Slice 2",
)

data class ShoegazePatchDef(
    val id: Int,
    val name: String,
    val category: String,
    val summary: String,
)

val SHOEGAZE_PATCHES: List<ShoegazePatchDef> = listOf(
    ShoegazePatchDef(PATCH_GLASS_STRUM, "Glass Strum", "Guitar", "Sampled archtop pickup · Orange PPC212V IR · light chorus & room"),
    ShoegazePatchDef(PATCH_GLIDE_GUITAR, "Glide Guitar", "Guitar", "Sampled electric sustain · pitch-wheel glide · mod-controlled Galactic wash"),
    ShoegazePatchDef(PATCH_REVERSE_BLOOM, "Reverse Bloom", "Guitar", "Sampled electric guitar · 4×12 Grit IR · smooth zero-stutter bloom"),
    ShoegazePatchDef(PATCH_WALL_OF_GUITARS, "Wall of Guitars", "Guitar", "Dual recorded guitars (Gretsch L + Hofner R) · dual rock cabs · mono-safe"),
    ShoegazePatchDef(PATCH_VOCAL_HAZE, "Vocal Haze", "Sampler", "Chromatic user vocal/vowel slice with crossfaded sustain loop"),
    ShoegazePatchDef(PATCH_QUIET_BRIDGE, "Quiet Bridge", "Keys/Pad", "Soft electric piano + low slow pad leaving vocal space open"),
    ShoegazePatchDef(PATCH_ANCHOR_BASS, "Anchor Bass", "Bass", "Warm plucked & sub-reinforced bass for grounding the mix"),
    ShoegazePatchDef(PATCH_ROOM_KIT, "Room Kit", "Drums", "Playable rock drum kit with hi-hat choke & adjustable room"),
)

fun defaultInstrumentParams(patchId: Int): List<Float> {
    val p = FloatArray(INST_PARAM_COUNT)
    p[INST_PATCH] = patchId.coerceIn(0, PATCH_ROOM_KIT).toFloat()
    p[INST_PICK_BRIGHTNESS] = 0.65f
    p[INST_STRUM_SPREAD_MS] = 18f
    p[INST_DRIVE] = 0.15f
    p[INST_CAB_TONE] = 0.68f
    p[INST_CHORUS_DEPTH] = 0.35f
    p[INST_DELAY_FEEDBACK] = 0.32f
    p[INST_REVERB_DECAY] = 0.55f
    p[INST_WASH_BLEND] = 0.25f
    p[INST_VOCAL_SPACE] = 0.35f
    p[INST_REVERB_PRE_DRIVE] = 0f
    p[INST_GUITAR_VOICING] = 1f
    p[INST_STRUM_DIR] = 2f
    p[INST_MUTE_ATTACK] = 0f
    p[INST_BEND_RANGE_CENTS] = 50f
    p[INST_DELAY_WET] = 0.24f
    p[INST_REVERB_WET] = 0.28f
    p[INST_CHORUS_WET] = 0.30f
    p[INST_ATTACK_MS] = 3f
    p[INST_DECAY_MS] = 650f
    p[INST_SUSTAIN] = 0.55f
    p[INST_RELEASE_MS] = 260f
    p[INST_REVERSE_MODE] = 0f
    p[INST_WALL_WIDTH] = 0.45f
    p[INST_SAMPLE_ROOT] = 60f
    p[INST_SAMPLE_REVERSE] = 0f
    p[INST_SAMPLE_LOOP] = 1f
    p[INST_QUALITY_MODE] = 1f
    p[INST_GUITAR_ENGINE] = 0f
    p[INST_AMP_BYPASS] = 0f
    p[INST_AMBIENCE_BYPASS] = 0f
    p[INST_CAB_IR] = 0f
    p[INST_ARTICULATION] = 0f
    p[INST_CHORD_SHAPE] = 0f
    p[INST_CHORD_INVERSION] = 0f
    p[INST_LEVEL_MATCH] = 0f

    when (patchId) {
        PATCH_GLASS_STRUM -> {
            p[INST_PICK_BRIGHTNESS] = 0.62f; p[INST_STRUM_SPREAD_MS] = 18f; p[INST_DRIVE] = 0.10f
            p[INST_CAB_TONE] = 0.64f; p[INST_CAB_IR] = 0f
            p[INST_CHORUS_DEPTH] = 0.24f; p[INST_CHORUS_WET] = 0.20f
            p[INST_DELAY_FEEDBACK] = 0.16f; p[INST_DELAY_WET] = 0.06f
            p[INST_REVERB_DECAY] = 0.34f; p[INST_REVERB_WET] = 0.22f
            p[INST_WASH_BLEND] = 0.16f; p[INST_REVERB_PRE_DRIVE] = 0f
            p[INST_VOCAL_SPACE] = 0.25f; p[INST_RELEASE_MS] = 320f
        }
        PATCH_GLIDE_GUITAR -> {
            p[INST_PICK_BRIGHTNESS] = 0.56f; p[INST_STRUM_SPREAD_MS] = 24f; p[INST_DRIVE] = 0.32f
            p[INST_CAB_TONE] = 0.58f; p[INST_CAB_IR] = 0f
            p[INST_CHORUS_DEPTH] = 0.28f; p[INST_CHORUS_WET] = 0.24f
            p[INST_DELAY_FEEDBACK] = 0.22f; p[INST_DELAY_WET] = 0.08f
            p[INST_REVERB_DECAY] = 0.58f; p[INST_REVERB_WET] = 0.34f
            p[INST_WASH_BLEND] = 0.32f; p[INST_REVERB_PRE_DRIVE] = 0.35f
            p[INST_VOCAL_SPACE] = 0.32f; p[INST_BEND_RANGE_CENTS] = 100f; p[INST_RELEASE_MS] = 520f
        }
        PATCH_REVERSE_BLOOM -> {
            p[INST_PICK_BRIGHTNESS] = 0.54f; p[INST_STRUM_SPREAD_MS] = 26f; p[INST_DRIVE] = 0.36f
            p[INST_CAB_TONE] = 0.52f; p[INST_CAB_IR] = 1f
            p[INST_CHORUS_DEPTH] = 0.22f; p[INST_CHORUS_WET] = 0.20f
            p[INST_DELAY_FEEDBACK] = 0.24f; p[INST_DELAY_WET] = 0.10f
            p[INST_REVERB_DECAY] = 0.72f; p[INST_REVERB_WET] = 0.44f
            p[INST_WASH_BLEND] = 0.48f; p[INST_REVERB_PRE_DRIVE] = 0.50f
            p[INST_REVERSE_MODE] = 0f; p[INST_VOCAL_SPACE] = 0.34f; p[INST_RELEASE_MS] = 640f
        }
        PATCH_WALL_OF_GUITARS -> {
            p[INST_PICK_BRIGHTNESS] = 0.66f; p[INST_STRUM_SPREAD_MS] = 12f; p[INST_DRIVE] = 0.66f
            p[INST_CAB_TONE] = 0.56f; p[INST_CAB_IR] = 1f
            p[INST_CHORUS_DEPTH] = 0.12f; p[INST_CHORUS_WET] = 0.10f
            p[INST_DELAY_FEEDBACK] = 0.14f; p[INST_DELAY_WET] = 0.04f
            p[INST_REVERB_DECAY] = 0.38f; p[INST_REVERB_WET] = 0.18f
            p[INST_WASH_BLEND] = 0.24f; p[INST_REVERB_PRE_DRIVE] = 0.20f
            p[INST_WALL_WIDTH] = 0.85f; p[INST_VOCAL_SPACE] = 0.42f; p[INST_RELEASE_MS] = 240f
        }
        PATCH_VOCAL_HAZE -> {
            p[INST_PICK_BRIGHTNESS] = 0.52f; p[INST_STRUM_SPREAD_MS] = 0f; p[INST_GUITAR_VOICING] = 0f
            p[INST_DRIVE] = 0.22f; p[INST_CAB_TONE] = 0.50f; p[INST_CHORUS_DEPTH] = 0.58f
            p[INST_CHORUS_WET] = 0.48f; p[INST_DELAY_FEEDBACK] = 0.52f; p[INST_DELAY_WET] = 0.36f
            p[INST_REVERB_DECAY] = 0.84f; p[INST_REVERB_WET] = 0.60f; p[INST_WASH_BLEND] = 0.55f
            p[INST_ATTACK_MS] = 160f; p[INST_RELEASE_MS] = 950f; p[INST_BEND_RANGE_CENTS] = 100f
        }
        PATCH_QUIET_BRIDGE -> {
            p[INST_PICK_BRIGHTNESS] = 0.46f; p[INST_STRUM_SPREAD_MS] = 0f; p[INST_GUITAR_VOICING] = 0f
            p[INST_DRIVE] = 0.04f; p[INST_CAB_TONE] = 0.64f; p[INST_CHORUS_DEPTH] = 0.36f
            p[INST_CHORUS_WET] = 0.32f; p[INST_DELAY_FEEDBACK] = 0.24f; p[INST_DELAY_WET] = 0.16f
            p[INST_REVERB_DECAY] = 0.62f; p[INST_REVERB_WET] = 0.34f; p[INST_WASH_BLEND] = 0.26f
            p[INST_VOCAL_SPACE] = 0.65f; p[INST_ATTACK_MS] = 14f; p[INST_RELEASE_MS] = 520f
            p[INST_BEND_RANGE_CENTS] = 200f
        }
        PATCH_ANCHOR_BASS -> {
            p[INST_PICK_BRIGHTNESS] = 0.44f; p[INST_STRUM_SPREAD_MS] = 0f; p[INST_GUITAR_VOICING] = 0f
            p[INST_DRIVE] = 0.24f; p[INST_CAB_TONE] = 0.38f; p[INST_CHORUS_DEPTH] = 0.14f
            p[INST_CHORUS_WET] = 0.10f; p[INST_DELAY_FEEDBACK] = 0f; p[INST_DELAY_WET] = 0f
            p[INST_REVERB_DECAY] = 0.20f; p[INST_REVERB_WET] = 0.08f; p[INST_WASH_BLEND] = 0.10f
            p[INST_VOCAL_SPACE] = 0.20f; p[INST_RELEASE_MS] = 160f; p[INST_BEND_RANGE_CENTS] = 200f
        }
        PATCH_ROOM_KIT -> {
            p[INST_PICK_BRIGHTNESS] = 0.65f; p[INST_STRUM_SPREAD_MS] = 0f; p[INST_GUITAR_VOICING] = 0f
            p[INST_DRIVE] = 0.18f; p[INST_CAB_TONE] = 0.80f; p[INST_CHORUS_DEPTH] = 0f
            p[INST_CHORUS_WET] = 0f; p[INST_DELAY_FEEDBACK] = 0f; p[INST_DELAY_WET] = 0f
            p[INST_REVERB_DECAY] = 0.36f; p[INST_REVERB_WET] = 0.24f; p[INST_WASH_BLEND] = 0.18f
            p[INST_VOCAL_SPACE] = 0.25f; p[INST_BEND_RANGE_CENTS] = 200f
        }
    }
    return p.toList()
}

data class InstrumentSampleBinding(
    val take: String,
    val srcStart: Long = 0L,
    val length: Long = 0L,
    val rootNote: Int = 60,
    val fineTuneCents: Float = 0f,
    val gain: Float = 1f,
    val reverse: Boolean = false,
    val loop: Boolean = false,
    val gated: Boolean = false,
    val chokeGroup: Int = 0,
    val label: String = "",
    val pan: Float = 0f,
    val low: Int = 0, val high: Int = 127,
    val minVelocity: Int = 1, val maxVelocity: Int = 127,
    val fadeFrames: Int = 64, val crossfade: Int = 1536,
)

data class MacroTarget(
    val paramIndex: Int,
    val min: Float,
    val max: Float,
    val curve: Float = 1f, // 1 = linear, >1 = exp, <1 = log
)

data class MacroBinding(
    val id: Int,
    val name: String,
    val value: Float = 0f,
    val targets: List<MacroTarget> = emptyList(),
)

enum class SampleChordMode(val label: String) {
    SINGLE("Single"), POWER("Power"), NOS("NôS chords");

    /** Live input only. Clips already store the resulting pitches. */
    fun pitches(root: Int, high: Int = 127, shape: Int = 0, inversion: Int = 0): List<Int> =
        when (this) {
            SINGLE -> listOf(root)
            POWER -> if (root + 7 <= minOf(high, 127)) listOf(root, root + 7) else listOf(root)
            NOS -> expandOneKeyChord(root, shape, inversion)
        }
}

data class InstrumentConfig(
    val patchId: Int = PATCH_GLASS_STRUM,
    val params: List<Float> = defaultInstrumentParams(PATCH_GLASS_STRUM),
    val seed: Int = 0x5EED140,
    val chromaticSample: InstrumentSampleBinding? = null,
    val padSamples: Map<Int, InstrumentSampleBinding> = emptyMap(),
    val midiPortFilter: String = "",
    val midiChannelFilter: Int = 0, // 0 = Omni, 1..16
    val keyRangeLow: Int = 0,
    val keyRangeHigh: Int = 127,
    val frozen: Boolean = false,
    val freezeTake: String? = null,
    val macros: List<MacroBinding> = emptyList(),
    val recordQ: MidiQuantize = MidiQuantize(240, 0.75f),
    val recordQEnabled: Boolean = false,
    val sampleChordMode: SampleChordMode = SampleChordMode.SINGLE,
    val zones: List<InstrumentSampleBinding> = emptyList(),
    val lockedPads: Set<Int> = emptySet(),
) {
    fun paramValue(index: Int): Float =
        params.getOrElse(index) { defaultInstrumentParams(patchId).getOrElse(index) { 0f } }

    fun withParam(index: Int, value: Float): InstrumentConfig {
        val next = FloatArray(INST_PARAM_COUNT) { i -> paramValue(i) }
        if (index in next.indices) {
            val def = INST_PARAM_DEFS.getOrNull(index)
            next[index] = if (def != null) value.coerceIn(def.min, def.max) else value
        }
        return copy(
            patchId = if (index == INST_PATCH) next[INST_PATCH].roundToInt().coerceIn(0, PATCH_ROOM_KIT) else patchId,
            params = next.toList(),
        )
    }

    fun withPatch(newPatchId: Int): InstrumentConfig {
        val clamped = newPatchId.coerceIn(0, PATCH_ROOM_KIT)
        return copy(patchId = clamped, params = defaultInstrumentParams(clamped))
    }

    /** Referenced user WAV paths (protected from recording cleanup!). */
    fun referencedTakes(): Set<String> = buildSet {
        chromaticSample?.take?.takeIf { it.isNotEmpty() }?.let { add(it) }
        for (z in zones) add(z.take)
        for (b in padSamples.values) if (b.take.isNotEmpty()) add(b.take)
        freezeTake?.takeIf { it.isNotEmpty() }?.let { add(it) }
    }
}

// ---- Musical tick-based MIDI clip model ----

data class MidiNote(
    val id: Int,
    val pitch: Int,          // 0..127
    val startTick: Long,     // relative to clip start (>= 0)
    val lengthTicks: Long,   // >= 1
    val velocity: Int = 100, // 1..127
    val channel: Int = 0,    // 0..15
    val timing: MidiQuantize? = null, // null inherits clip timing, explicit Off survives overdubs
    val pass: Int = 0,
) {
    val endTick: Long get() = startTick + lengthTicks
}

data class MidiCc(
    val tick: Long,
    val cc: Int,
    val value: Int,
    val channel: Int = 0,
)

data class MidiBend(
    val tick: Long,
    val value: Float, // -1f..1f
    val channel: Int = 0,
)

data class MidiPressure(
    val tick: Long,
    val value: Float, // 0f..1f
    val note: Int = -1, // -1 = channel pressure, 0..127 = poly aftertouch
    val channel: Int = 0,
)

data class MidiQuantize(
    val gridTicks: Int = 0,          // 0 = Off, 240 = 1/16, 320 = 1/8T, 480 = 1/8, 960 = 1/4
    val strength: Float = 0f,        // 0..1
    val swing: Float = 0f,           // 0..0.5
    val humanizeTicks: Int = 0,      // 0..60
    val preserveStrums: Boolean = true,
    val seed: Int = 140,
    val groupTicks: Int = 48,
    val lengths: Boolean = false,
)

data class MidiClip(
    val id: Int,
    val name: String = "MIDI",
    val startTick: Long = 0L,
    val lengthTicks: Long = TICKS_PER_QUARTER * 4L,
    val notes: List<MidiNote> = emptyList(),
    val cc: List<MidiCc> = emptyList(),
    val bends: List<MidiBend> = emptyList(),
    val pressures: List<MidiPressure> = emptyList(),
    val quantize: MidiQuantize = MidiQuantize(),
) {
    val endTick: Long get() = startTick + lengthTicks

    /** Nondestructively computes playback notes with quantize, swing, strum-preservation, and seeded humanize. */
    fun effectiveNotes(): List<MidiNote> {
        if (notes.none { (it.timing ?: quantize).let { q -> q.strength > 0 || q.humanizeTicks > 0 } }) return notes
        // Group only within a single pass/channel. A repeated pitch begins a new attack.
        val result = notes.toMutableList()
        data class Cluster(val anchor: Long, val delta: Long, val pitches: MutableSet<Int>)
        val clusters = mutableMapOf<Triple<Int, Int, MidiQuantize>, Cluster>()
        for (i in notes.indices.sortedBy { notes[it].startTick }) {
            val n = notes[i]
            val q = n.timing ?: quantize
            val grid = q.gridTicks.coerceAtLeast(1).toLong()
            val key = Triple(n.channel, n.pass, q)
            val group = clusters[key]
            val pos = startTick + n.startTick
            val strength = if (q.gridTicks > 0) q.strength.coerceIn(0f, 1f) else 0f
            val delta = if (group != null && q.preserveStrums && n.channel != 9 &&
                pos - group.anchor <= q.groupTicks && group.pitches.add(n.pitch)) group.delta
            else {
                val nearest = (pos / grid - 1..pos / grid + 1).map { step ->
                    grid * step + if (step and 1L != 0L) (grid * q.swing * 0.5).roundToLong() else 0L
                }.minBy { abs(it - pos) }
                var d = ((nearest - pos) * strength).roundToLong()
                if (q.humanizeTicks > 0) {
                    var h = (q.seed * 1664525) xor (n.id * 1013904223) xor (n.pitch * 374761393)
                    h = h xor (h ushr 16)
                    d += (((h and 65535) / 32768f - 1f) * q.humanizeTicks).roundToLong()
                }
                clusters[key] = Cluster(pos, d, mutableSetOf(n.pitch))
                d
            }
            val targetLength = (n.lengthTicks.toDouble() / grid).roundToLong().coerceAtLeast(1) * grid
            val length = if (q.lengths) n.lengthTicks + ((targetLength - n.lengthTicks) * strength).roundToLong() else n.lengthTicks
            val start = (n.startTick + delta).coerceIn(0, (lengthTicks - 1).coerceAtLeast(0))
            result[i] = n.copy(startTick = start, lengthTicks = length.coerceAtLeast(1))
        }
        return result
    }
}

data class FlatMidiSequence(
    val frames: LongArray,
    val types: IntArray,
    val channels: IntArray,
    val data1: IntArray,
    val data2: IntArray,
    val values: FloatArray,
    val endFrame: Long,
)

/** Flattens all MIDI clips on a track to sample-accurate timeline-frame arrays for live & offline playback. */
fun Track.flattenMidiSequence(song: Song): FlatMidiSequence {
    if (midiClips.isEmpty()) {
        return FlatMidiSequence(LongArray(0), IntArray(0), IntArray(0), IntArray(0), IntArray(0), FloatArray(0), 0L)
    }
    data class RawEv(val frame: Long, val order: Int, val type: Int, val ch: Int, val d1: Int, val d2: Int, val v: Float)
    val evs = ArrayList<RawEv>()
    val fpt = song.framesPerTick
    var maxFrame = 0L

    for (clip in midiClips) {
        val clipStartTick = clip.startTick
        val clipEndTick = clip.endTick
        maxFrame = maxOf(maxFrame, Math.round(clipEndTick * fpt))
        for (n in clip.effectiveNotes()) {
            if (n.startTick >= clip.lengthTicks) continue
            val onTick = clipStartTick + n.startTick
            val offTick = (clipStartTick + n.endTick).coerceAtMost(clipEndTick)
            val onFrame = Math.round(onTick * fpt).coerceAtLeast(0L)
            val offFrame = Math.round(offTick * fpt).coerceAtLeast(onFrame + 1L)
            evs.add(RawEv(onFrame, 2, MIDI_EV_NOTE_ON, n.channel, n.pitch, n.velocity, n.velocity / 127f))
            evs.add(RawEv(offFrame, 0, MIDI_EV_NOTE_OFF, n.channel, n.pitch, 0, 0f))
            maxFrame = maxOf(maxFrame, offFrame)
        }
        for (c in clip.cc) {
            if (c.tick > clip.lengthTicks) continue
            val f = Math.round((clipStartTick + c.tick) * fpt).coerceAtLeast(0L)
            evs.add(RawEv(f, 1, MIDI_EV_CC, c.channel, c.cc, c.value, c.value / 127f))
        }
        for (b in clip.bends) {
            if (b.tick > clip.lengthTicks) continue
            val f = Math.round((clipStartTick + b.tick) * fpt).coerceAtLeast(0L)
            evs.add(RawEv(f, 1, MIDI_EV_PITCH_BEND, b.channel, 0, 0, b.value.coerceIn(-1f, 1f)))
        }
        for (p in clip.pressures) {
            if (p.tick > clip.lengthTicks) continue
            val f = Math.round((clipStartTick + p.tick) * fpt).coerceAtLeast(0L)
            if (p.note < 0) {
                evs.add(RawEv(f, 1, MIDI_EV_CHANNEL_PRESSURE, p.channel, (p.value * 127f).roundToInt().coerceIn(0, 127), 0, p.value.coerceIn(0f, 1f)))
            } else {
                evs.add(RawEv(f, 1, MIDI_EV_POLY_AFTERTOUCH, p.channel, p.note.coerceIn(0, 127), (p.value * 127f).roundToInt().coerceIn(0, 127), p.value.coerceIn(0f, 1f)))
            }
        }
    }
    evs.sortWith(compareBy<RawEv> { it.frame }.thenBy { it.order })
    val n = evs.size
    val frames = LongArray(n)
    val types = IntArray(n)
    val chs = IntArray(n)
    val d1 = IntArray(n)
    val d2 = IntArray(n)
    val vals = FloatArray(n)
    for (i in 0 until n) {
        val e = evs[i]
        frames[i] = e.frame; types[i] = e.type; chs[i] = e.ch
        d1[i] = e.d1; d2[i] = e.d2; vals[i] = e.v
    }
    return FlatMidiSequence(frames, types, chs, d1, d2, vals, maxFrame)
}

// ---- JSON serialization ----

private fun InstrumentSampleBinding.toJson() = JSONObject().apply {
    put("take", take)
    if (srcStart > 0) put("srcStart", srcStart)
    if (length > 0) put("length", length)
    if (rootNote != 60) put("rootNote", rootNote)
    if (fineTuneCents != 0f) put("fineTuneCents", fineTuneCents.toDouble())
    if (gain != 1f) put("gain", gain.toDouble())
    if (reverse) put("reverse", true)
    if (loop) put("loop", true)
    if (gated) put("gated", true)
    if (chokeGroup != 0) put("chokeGroup", chokeGroup)
    if (label.isNotEmpty()) put("label", label)
    put("pan", pan.toDouble())
    put("low", low); put("high", high)
    put("minV", minVelocity); put("maxV", maxVelocity)
    put("fadeFrames", fadeFrames); put("xfade", crossfade)
}

private fun sampleBindingFromJson(o: JSONObject) = InstrumentSampleBinding(
    take = o.optString("take", ""),
    srcStart = o.optLong("srcStart", 0L).coerceAtLeast(0L),
    length = o.optLong("length", 0L).coerceAtLeast(0L),
    rootNote = o.optInt("rootNote", 60).coerceIn(0, 127),
    fineTuneCents = o.optDouble("fineTuneCents", 0.0).toFloat(),
    gain = o.optDouble("gain", 1.0).toFloat().coerceIn(0f, 4f),
    reverse = o.optBoolean("reverse", false),
    loop = o.optBoolean("loop", false),
    gated = o.optBoolean("gated", false),
    chokeGroup = o.optInt("chokeGroup", 0),
    label = o.optString("label", ""),
    pan = o.optDouble("pan", 0.0).toFloat().coerceIn(-1f,1f),
    low = o.optInt("low",0), high = o.optInt("high",127),
    minVelocity = o.optInt("minV",1), maxVelocity = o.optInt("maxV",127),
    fadeFrames = o.optInt("fadeFrames",64).coerceIn(0,48000),
    crossfade = o.optInt("xfade",1536).coerceIn(0,48000),
)

private fun MidiQuantize.json() = JSONObject()
    .put("grid", gridTicks).put("strength", strength.toDouble()).put("swing", swing.toDouble())
    .put("humanize", humanizeTicks).put("preserveStrums", preserveStrums).put("seed", seed)
    .put("group", groupTicks).put("lengths", lengths)

private fun JSONObject.timing() = MidiQuantize(
    optInt("grid").coerceIn(0, 3840), optDouble("strength", 0.0).toFloat().coerceIn(0f, 1f),
    optDouble("swing", 0.0).toFloat().coerceIn(0f, 0.5f), optInt("humanize").coerceIn(0, 120),
    optBoolean("preserveStrums", true), optInt("seed", 140), optInt("group", 48).coerceIn(0, 150),
    optBoolean("lengths")
)

internal fun InstrumentConfig.toJson() = JSONObject().apply {
    if (zones.isNotEmpty()) put("zones", JSONArray(zones.map { it.toJson() }))
    put("recordQ", recordQ.json())
    put("recordQEnabled", recordQEnabled)
    // Older builds understand the legacy mode only. Never substitute it for Power.
    put("inputChord", sampleChordMode == SampleChordMode.NOS)
    put("sampleChordMode", sampleChordMode.name)
    put("lockedPads", JSONArray(lockedPads.toList()))
    put("patchId", patchId)
    put("params", JSONArray(params.map { it.toDouble() }))
    put("seed", seed)
    chromaticSample?.let { put("chromaticSample", it.toJson()) }
    if (padSamples.isNotEmpty()) {
        put("padSamples", JSONObject().apply {
            for ((slot, binding) in padSamples) put(slot.toString(), binding.toJson())
        })
    }
    if (midiPortFilter.isNotEmpty()) put("midiPortFilter", midiPortFilter)
    if (midiChannelFilter != 0) put("midiChannelFilter", midiChannelFilter)
    if (keyRangeLow != 0) put("keyRangeLow", keyRangeLow)
    if (keyRangeHigh != 127) put("keyRangeHigh", keyRangeHigh)
    if (frozen) put("frozen", true)
    freezeTake?.let { put("freezeTake", it) }
    if (macros.isNotEmpty()) {
        put("macros", JSONArray(macros.map { m ->
            JSONObject().apply {
                put("id", m.id)
                put("name", m.name)
                put("value", m.value.toDouble())
                put("targets", JSONArray(m.targets.map { t ->
                    JSONObject().put("p", t.paramIndex).put("min", t.min.toDouble())
                        .put("max", t.max.toDouble()).put("c", t.curve.toDouble())
                }))
            }
        }))
    }
}

internal fun instrumentConfigFromJson(o: JSONObject?): InstrumentConfig? {
    if (o == null) return null
    val patchId = o.optInt("patchId", PATCH_GLASS_STRUM).coerceIn(0, PATCH_ROOM_KIT)
    val defaults = defaultInstrumentParams(patchId)
    val rawParams = o.optJSONArray("params")
    val isLegacy014Guitar = rawParams != null && rawParams.length() <= 28 &&
        patchId in PATCH_GLASS_STRUM..PATCH_WALL_OF_GUITARS
    val params = List(INST_PARAM_COUNT) { i ->
        when {
            rawParams != null && i < rawParams.length() -> rawParams.optDouble(i, defaults[i].toDouble()).toFloat()
            i == INST_GUITAR_ENGINE && isLegacy014Guitar -> 1f
            else -> defaults[i]
        }
    }
    val padsObj = o.optJSONObject("padSamples")
    val pads = buildMap {
        if (padsObj != null) {
            val keys = padsObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val slot = k.toIntOrNull() ?: continue
                if (slot in 0..15) put(slot, sampleBindingFromJson(padsObj.getJSONObject(k)))
            }
        }
    }
    val macrosArr = o.optJSONArray("macros")
    val macros = macrosArr?.let { a ->
        List(a.length()) { i ->
            val m = a.getJSONObject(i)
            val tArr = m.optJSONArray("targets")
            val targets = tArr?.let { ta ->
                List(ta.length()) { j ->
                    val tj = ta.getJSONObject(j)
                    MacroTarget(
                        paramIndex = tj.optInt("p", INST_WASH_BLEND),
                        min = tj.optDouble("min", 0.0).toFloat(),
                        max = tj.optDouble("max", 1.0).toFloat(),
                        curve = tj.optDouble("c", 1.0).toFloat(),
                    )
                }
            }.orEmpty()
            MacroBinding(
                id = m.optInt("id", i + 1),
                name = m.optString("name", "Macro ${i + 1}"),
                value = m.optDouble("value", 0.0).toFloat().coerceIn(0f, 1f),
                targets = targets,
            )
        }
    }.orEmpty()
    return InstrumentConfig(
        patchId = patchId,
        params = params,
        seed = o.optInt("seed", 0x5EED140),
        zones = o.optJSONArray("zones")?.let { a -> List(minOf(a.length(),32)) { sampleBindingFromJson(a.getJSONObject(it)) } }.orEmpty(),
        recordQ = o.optJSONObject("recordQ")?.timing() ?: MidiQuantize(240, 0.75f),
        recordQEnabled = o.optBoolean("recordQEnabled"),
        sampleChordMode = SampleChordMode.entries.firstOrNull { it.name == o.optString("sampleChordMode") }
            ?: if (o.optBoolean("inputChord")) SampleChordMode.NOS else SampleChordMode.SINGLE,
        lockedPads = o.optJSONArray("lockedPads")?.let { a -> (0 until a.length()).map { a.optInt(it) }.toSet() }.orEmpty(),
        chromaticSample = o.optJSONObject("chromaticSample")?.let { sampleBindingFromJson(it) },
        padSamples = pads,
        midiPortFilter = o.optString("midiPortFilter", ""),
        midiChannelFilter = o.optInt("midiChannelFilter", 0).coerceIn(0, 16),
        keyRangeLow = o.optInt("keyRangeLow", 0).coerceIn(0, 127),
        keyRangeHigh = o.optInt("keyRangeHigh", 127).coerceIn(0, 127),
        frozen = o.optBoolean("frozen", false),
        freezeTake = o.optString("freezeTake", "").takeIf { it.isNotEmpty() },
        macros = macros,
    )
}

internal fun MidiClip.toJson() = JSONObject().apply {
    put("id", id)
    put("name", name)
    put("startTick", startTick)
    put("lengthTicks", lengthTicks)
    put("notes", JSONArray(notes.map { n ->
        JSONArray().put(n.id).put(n.pitch).put(n.startTick).put(n.lengthTicks).put(n.velocity).put(n.channel)
            .apply { if (n.timing != null || n.pass != 0) put(n.timing?.json() ?: JSONObject.NULL).put(n.pass) }
    }))
    if (cc.isNotEmpty()) put("cc", JSONArray(cc.map { c ->
        JSONArray().put(c.tick).put(c.cc).put(c.value).put(c.channel)
    }))
    if (bends.isNotEmpty()) put("bends", JSONArray(bends.map { b ->
        JSONArray().put(b.tick).put(b.value.toDouble()).put(b.channel)
    }))
    if (pressures.isNotEmpty()) put("pressures", JSONArray(pressures.map { p ->
        JSONArray().put(p.tick).put(p.value.toDouble()).put(p.note).put(p.channel)
    }))
    if (quantize != MidiQuantize()) {
        put("quantize", quantize.json())
    }
}

internal fun midiClipFromJson(o: JSONObject): MidiClip {
    val notes = o.optJSONArray("notes")?.let { a ->
        (0 until a.length()).mapNotNull { i ->
            val r = a.optJSONArray(i) ?: return@mapNotNull null
            MidiNote(
                id = r.optInt(0, i + 1),
                pitch = r.optInt(1, 60).coerceIn(0, 127),
                startTick = r.optLong(2, 0L).coerceAtLeast(0L),
                lengthTicks = r.optLong(3, 240L).coerceAtLeast(1L),
                velocity = r.optInt(4, 100).coerceIn(1, 127),
                channel = r.optInt(5, 0).coerceIn(0, 15),
                timing = r.optJSONObject(6)?.timing(),
                pass = r.optInt(7, 0),
            )
        }
    }.orEmpty()
    val cc = o.optJSONArray("cc")?.let { a ->
        (0 until a.length()).mapNotNull { i ->
            val r = a.optJSONArray(i) ?: return@mapNotNull null
            MidiCc(r.optLong(0, 0L).coerceAtLeast(0L), r.optInt(1, 1).coerceIn(0, 127),
                r.optInt(2, 0).coerceIn(0, 127), r.optInt(3, 0).coerceIn(0, 15))
        }
    }.orEmpty()
    val bends = o.optJSONArray("bends")?.let { a ->
        (0 until a.length()).mapNotNull { i ->
            val r = a.optJSONArray(i) ?: return@mapNotNull null
            MidiBend(r.optLong(0, 0L).coerceAtLeast(0L), r.optDouble(1, 0.0).toFloat().coerceIn(-1f, 1f),
                r.optInt(2, 0).coerceIn(0, 15))
        }
    }.orEmpty()
    val pressures = o.optJSONArray("pressures")?.let { a ->
        (0 until a.length()).mapNotNull { i ->
            val r = a.optJSONArray(i) ?: return@mapNotNull null
            MidiPressure(r.optLong(0, 0L).coerceAtLeast(0L), r.optDouble(1, 0.0).toFloat().coerceIn(0f, 1f),
                r.optInt(2, -1).coerceIn(-1, 127), r.optInt(3, 0).coerceIn(0, 15))
        }
    }.orEmpty()
    val qObj = o.optJSONObject("quantize")
    val q = qObj?.timing() ?: MidiQuantize()
    return MidiClip(
        id = o.getInt("id"),
        name = o.optString("name", "MIDI"),
        startTick = o.optLong("startTick", 0L).coerceAtLeast(0L),
        lengthTicks = o.optLong("lengthTicks", TICKS_PER_QUARTER * 4L).coerceAtLeast(60L),
        notes = notes,
        cc = cc,
        bends = bends,
        pressures = pressures,
        quantize = q,
    )
}
