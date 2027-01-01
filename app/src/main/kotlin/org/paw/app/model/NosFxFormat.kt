package org.paw.app.model

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.round

// NOSFX v1 — Versioned, offline plain-text FX chain exchange format for NôS Studio.
// Single source of truth for:
//   - Stable parameter IDs, types, units, ranges, enums, defaults, and conversions
//   - Lossless full-chain & single-effect export and strict validation on import
//   - Machine-validatable JSON Schema (docs/NOSFX-schema-v1.json)
//   - Human/assistant reference (docs/NOSFX-reference.md and Copy FX Reference)

internal const val NOSFX_FORMAT = "NOSFX"
internal const val NOSFX_VERSION = 1
internal const val NOSFX_APP_VERSION = "0.18.1"
internal const val NOSFX_MAX_TEXT_BYTES = 65_536
internal const val NOSFX_MAX_EFFECTS = 32
internal const val NOSFX_MAX_NAME_LEN = 80

internal enum class NosParamType(val jsonType: String) {
    Number("number"),
    Integer("integer"),
    Boolean("boolean"),
    Enum("string"),
}

internal data class NosParamSpec(
    val id: String,
    val portIndex: Int,
    val label: String,
    val type: NosParamType,
    val min: Float,
    val max: Float,
    val defaultValue: Float,
    val unit: String = "",
    val enumValues: List<String> = emptyList(),
    val note: String = "",
)

internal data class NosEffectSpec(
    val id: String,
    val name: String,
    val category: String,
    val hasInternalMix: Boolean = false,
    val internalMixParam: String? = null,
    val readOnlyControls: List<String> = emptyList(),
    val params: List<NosParamSpec>,
)

internal data class NosVocalTuneSection(
    val enabled: Boolean,
    val wetPct: Float = 100f,
    val followProjectKey: Boolean? = null,
    val values: List<Float>,
    val defaultedParams: List<String> = emptyList(),
)

internal data class NosVocalPocketSection(
    val enabled: Boolean,
    val mode: String = "Presence", // "Presence" | "Broadband"
    val depthDb: Int = 3,          // 1..6
    val sourceTrackName: String? = null,
)

internal data class NosFxEffectEntry(
    val effect: Effect,
    val defaultedParams: List<String> = emptyList(),
)

internal data class NosFxDocument(
    val name: String,
    val effects: List<NosFxEffectEntry>,
    val vocalTune: NosVocalTuneSection? = null,
    val vocalPocket: NosVocalPocketSection? = null,
)

internal sealed class NosFxParseResult {
    data class Valid(val document: NosFxDocument) : NosFxParseResult()
    data class Invalid(val errors: List<String>) : NosFxParseResult()
}

internal enum class NosFxApplyMode { Replace, Append, SavePreset }

internal object NosFxCatalog {

    private val eqBandTypes = listOf("Bell", "LowShelf", "HighShelf", "HighPass", "LowPass")
    private val eqDefaultFreqs = listOf(60f, 150f, 400f, 1000f, 2500f, 6000f, 12000f)

    internal val tuneKeys = listOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")
    internal val tuneScales = listOf("Chromatic", "Major", "NaturalMinor")
    internal val tuneEngines = listOf("Legacy", "StudioPSOLA", "StudioStretch")

    internal val vocalTuneParams: List<NosParamSpec> = listOf(
        NosParamSpec("key", 0, "Key", NosParamType.Enum, 0f, 11f, 0f, enumValues = tuneKeys),
        NosParamSpec("scale", 1, "Scale", NosParamType.Enum, 0f, 2f, 0f, enumValues = tuneScales),
        NosParamSpec("strength_pct", 2, "Strength", NosParamType.Number, 0f, 100f, 85f, "%"),
        NosParamSpec("retune_ms", 3, "Retune Speed", NosParamType.Number, 0f, 400f, 45f, "ms"),
        NosParamSpec("humanize_pct", 4, "Humanize", NosParamType.Number, 0f, 100f, 45f, "%"),
        NosParamSpec("tolerance_ct", 5, "Tolerance", NosParamType.Number, 0f, 50f, 8f, "cents"),
        NosParamSpec("preserve_formants", 6, "Preserve Formants", NosParamType.Boolean, 0f, 1f, 1f),
        NosParamSpec("formant_shift_st", 7, "Formant Shift", NosParamType.Number, -6f, 6f, 0f, "semitones"),
        NosParamSpec("engine", 8, "Engine", NosParamType.Enum, 0f, 2f, 1f, enumValues = tuneEngines),
    )

    val effects: List<NosEffectSpec> = listOf(
        NosEffectSpec(
            id = "builtin:paw_eq3",
            name = "PAW 3-Band EQ",
            category = "Equalization",
            params = listOf(
                NosParamSpec("low_db", 0, "Low", NosParamType.Number, -24f, 24f, 0f, "dB"),
                NosParamSpec("mid_db", 1, "Mid", NosParamType.Number, -24f, 24f, 0f, "dB"),
                NosParamSpec("mid_freq_hz", 2, "Mid Freq", NosParamType.Number, 125f, 8000f, 1000f, "Hz"),
                NosParamSpec("high_db", 3, "High", NosParamType.Number, -24f, 24f, 0f, "dB"),
            ),
        ),
        NosEffectSpec(
            id = "builtin:paw_comp",
            name = "PAW Compressor",
            category = "Dynamics",
            readOnlyControls = listOf("gain_reduction_db (live meter)"),
            params = listOf(
                NosParamSpec("threshold_db", 0, "Threshold", NosParamType.Number, -60f, 0f, -15f, "dB"),
                NosParamSpec("ratio", 1, "Ratio", NosParamType.Number, 1f, 16f, 4f, ":1"),
                NosParamSpec("attack_ms", 2, "Attack", NosParamType.Number, 1f, 100f, 10f, "ms"),
                NosParamSpec("release_ms", 3, "Release", NosParamType.Number, 10f, 1000f, 100f, "ms"),
                NosParamSpec("makeup_db", 4, "Makeup", NosParamType.Number, 0f, 24f, 0f, "dB"),
            ),
        ),
        NosEffectSpec(
            id = "builtin:paw_delay",
            name = "PAW Delay",
            category = "Space",
            hasInternalMix = true,
            internalMixParam = "mix_pct",
            params = listOf(
                NosParamSpec("time_ms", 0, "Time", NosParamType.Number, 20f, 2000f, 200f, "ms"),
                NosParamSpec("feedback_pct", 1, "Feedback", NosParamType.Number, 0f, 95f, 23.75f, "%"),
                NosParamSpec("mix_pct", 2, "Mix", NosParamType.Number, 0f, 100f, 25f, "%"),
            ),
        ),
        NosEffectSpec(
            id = "builtin:paw_reverb",
            name = "PAW Reverb",
            category = "Space",
            hasInternalMix = true,
            internalMixParam = "mix_pct",
            params = listOf(
                NosParamSpec("size_pct", 0, "Size", NosParamType.Number, 0f, 100f, 50f, "%"),
                NosParamSpec("damping_pct", 1, "Damping", NosParamType.Number, 0f, 100f, 50f, "%"),
                NosParamSpec("predelay_ms", 2, "Pre-delay", NosParamType.Number, 0f, 200f, 0f, "ms"),
                NosParamSpec("mix_pct", 3, "Mix", NosParamType.Number, 0f, 100f, 25f, "%"),
            ),
        ),
        NosEffectSpec(
            id = "builtin:paw_chorus",
            name = "PAW Chorus",
            category = "Modulation",
            hasInternalMix = true,
            internalMixParam = "mix_pct",
            params = listOf(
                NosParamSpec("rate_hz", 0, "Rate", NosParamType.Number, 0.05f, 10f, 0.7071f, "Hz"),
                NosParamSpec("depth_pct", 1, "Depth", NosParamType.Number, 0f, 100f, 50f, "%"),
                NosParamSpec("mix_pct", 2, "Mix", NosParamType.Number, 0f, 100f, 25f, "%"),
            ),
        ),
        NosEffectSpec(
            id = "builtin:paw_gate",
            name = "PAW Noise Gate",
            category = "Dynamics",
            params = listOf(
                NosParamSpec("threshold_db", 0, "Threshold", NosParamType.Number, -80f, 0f, -60f, "dB"),
                NosParamSpec("attack_ms", 1, "Attack", NosParamType.Number, 0.1f, 100f, 0.5623f, "ms"),
                NosParamSpec("hold_ms", 2, "Hold", NosParamType.Number, 0f, 500f, 125f, "ms"),
                NosParamSpec("release_ms", 3, "Release", NosParamType.Number, 10f, 1000f, 100f, "ms"),
            ),
        ),
        NosEffectSpec(
            id = "builtin:paw_limiter",
            name = "PAW Limiter",
            category = "Dynamics",
            params = listOf(
                NosParamSpec("threshold_db", 0, "Threshold", NosParamType.Number, -24f, 0f, 0f, "dB"),
                NosParamSpec("ceiling_db", 1, "Ceiling", NosParamType.Number, -24f, 0f, 0f, "dB"),
                NosParamSpec("release_ms", 2, "Release", NosParamType.Number, 1f, 1000f, 31.62f, "ms"),
            ),
        ),
        NosEffectSpec(
            id = "builtin:paw_filter",
            name = "PAW Filter",
            category = "Equalization",
            params = listOf(
                NosParamSpec("mode", 0, "Mode", NosParamType.Enum, 0f, 1f, 0f, enumValues = listOf("LowPass", "HighPass")),
                NosParamSpec("cutoff_hz", 1, "Cutoff", NosParamType.Number, 20f, 20000f, 20000f, "Hz"),
                NosParamSpec("resonance_q", 2, "Resonance (Q)", NosParamType.Number, 0.707f, 16f, 0.707f, "Q"),
            ),
        ),
        NosEffectSpec(
            id = "builtin:nos_eq7",
            name = "Parametric EQ (7-Band)",
            category = "Equalization",
            params = (0 until 7).flatMap { b ->
                val n = b + 1
                val base = b * 5
                listOf(
                    NosParamSpec("b${n}_enabled", base + 0, "Band $n Enabled", NosParamType.Boolean, 0f, 1f, 1f),
                    NosParamSpec("b${n}_type", base + 1, "Band $n Type", NosParamType.Enum, 0f, 4f, 0f, enumValues = eqBandTypes),
                    NosParamSpec("b${n}_freq_hz", base + 2, "Band $n Frequency", NosParamType.Number, 20f, 20000f, eqDefaultFreqs[b], "Hz"),
                    NosParamSpec("b${n}_gain_db", base + 3, "Band $n Gain", NosParamType.Number, -18f, 18f, 0f, "dB"),
                    NosParamSpec("b${n}_q", base + 4, "Band $n Q", NosParamType.Number, 0.3f, 10f, 1f, "Q"),
                )
            },
        ),
        NosEffectSpec(
            id = "builtin:nos_ess",
            name = "De-esser",
            category = "Dynamics",
            readOnlyControls = listOf("gain_reduction_db (live meter)"),
            params = listOf(
                NosParamSpec("freq_hz", 0, "Frequency", NosParamType.Number, 2500f, 11500f, 7000f, "Hz"),
                NosParamSpec("threshold_db", 1, "Threshold", NosParamType.Number, -54f, -6f, -30f, "dB"),
                NosParamSpec("range_db", 2, "Range", NosParamType.Number, 0f, 18f, 9f, "dB"),
                NosParamSpec("bandwidth_q", 3, "Bandwidth (Q)", NosParamType.Number, 0.7f, 6f, 2.049f, "Q"),
                NosParamSpec("attack_ms", 4, "Attack", NosParamType.Number, 0.2f, 15f, 1.732f, "ms"),
                NosParamSpec("release_ms", 5, "Release", NosParamType.Number, 10f, 250f, 50f, "ms"),
                NosParamSpec("listen", 6, "Listen Sibilance", NosParamType.Boolean, 0f, 1f, 0f),
            ),
        ),
        NosEffectSpec(
            id = "builtin:nos_sat",
            name = "Saturation",
            category = "Distortion",
            params = listOf(
                NosParamSpec("drive_db", 0, "Drive", NosParamType.Number, 0f, 24f, 6f, "dB"),
                NosParamSpec("output_db", 1, "Output", NosParamType.Number, -24f, 0f, -6f, "dB"),
            ),
        ),
        NosEffectSpec(
            id = "builtin:nos_dyneq",
            name = "Dynamic EQ",
            category = "Equalization",
            params = listOf(
                NosParamSpec("freq_hz", 0, "Frequency", NosParamType.Number, 20f, 20000f, 3557f, "Hz"),
                NosParamSpec("q", 1, "Q", NosParamType.Number, 0.4f, 12f, 2.191f, "Q"),
                NosParamSpec("max_gain_db", 2, "Max Gain", NosParamType.Number, -18f, 12f, 0f, "dB"),
                NosParamSpec("threshold_db", 3, "Threshold", NosParamType.Number, -60f, 0f, -30f, "dB"),
                NosParamSpec("attack_ms", 4, "Attack", NosParamType.Number, 0.5f, 100f, 7.071f, "ms"),
                NosParamSpec("release_ms", 5, "Release", NosParamType.Number, 10f, 500f, 70.71f, "ms"),
                NosParamSpec("response_pct", 6, "Response", NosParamType.Number, 0f, 100f, 50f, "%"),
                NosParamSpec("output_db", 7, "Output", NosParamType.Number, -12f, 12f, 0f, "dB"),
            ),
        ),
        NosEffectSpec(
            id = "builtin:nos_soothe",
            name = "Resonance Suppressor",
            category = "Equalization",
            params = listOf(
                NosParamSpec("intensity_pct", 0, "Intensity", NosParamType.Number, 0f, 100f, 25f, "%"),
                NosParamSpec("min_freq_hz", 1, "Min Freq", NosParamType.Number, 80f, 4000f, 212.7f, "Hz"),
                NosParamSpec("max_freq_hz", 2, "Max Freq", NosParamType.Number, 1500f, 16000f, 8853f, "Hz"),
                NosParamSpec("sensitivity_pct", 3, "Sensitivity", NosParamType.Number, 0f, 100f, 50f, "%"),
                NosParamSpec("selectivity_pct", 4, "Selectivity", NosParamType.Number, 0f, 100f, 50f, "%"),
                NosParamSpec("attack_ms", 5, "Attack", NosParamType.Number, 1f, 80f, 8.944f, "ms"),
                NosParamSpec("release_ms", 6, "Release", NosParamType.Number, 15f, 400f, 77.46f, "ms"),
                NosParamSpec("max_cut_db", 7, "Max Cut", NosParamType.Number, 0f, 18f, 9f, "dB"),
            ),
        ),
        NosEffectSpec(
            id = "builtin:nos_air",
            name = "Harmonic Exciter",
            category = "Distortion",
            params = listOf(
                NosParamSpec("mid_air_pct", 0, "Mid Air", NosParamType.Number, 0f, 100f, 25f, "%"),
                NosParamSpec("high_air_pct", 1, "High Air", NosParamType.Number, 0f, 100f, 25f, "%"),
                NosParamSpec("harmonic_drive_pct", 2, "Harmonic Drive", NosParamType.Number, 0f, 100f, 50f, "%"),
                NosParamSpec("de_harsh_pct", 3, "De-Harsh", NosParamType.Number, 0f, 100f, 50f, "%"),
                NosParamSpec("output_db", 4, "Output", NosParamType.Number, -12f, 12f, 0f, "dB"),
            ),
        ),
        NosEffectSpec(
            id = "builtin:nos_doubler",
            name = "Vocal Doubler",
            category = "Modulation",
            hasInternalMix = true,
            internalMixParam = "double_level_pct",
            params = listOf(
                NosParamSpec("delay_ms", 0, "Delay", NosParamType.Number, 5f, 35f, 20f, "ms"),
                NosParamSpec("detune_ct", 1, "Detune", NosParamType.Number, 0f, 24f, 6f, "cents"),
                NosParamSpec("modulation_pct", 2, "Modulation", NosParamType.Number, 0f, 100f, 25f, "%"),
                NosParamSpec("width_pct", 3, "Width", NosParamType.Number, 0f, 100f, 75f, "%"),
                NosParamSpec("tone_hz", 4, "Tone", NosParamType.Number, 2000f, 16000f, 5657f, "Hz"),
                NosParamSpec("double_level_pct", 5, "Double Level", NosParamType.Number, 0f, 100f, 25f, "%"),
            ),
        ),
        NosEffectSpec(
            id = "builtin:nos_formant",
            name = "Formant Shifter",
            category = "Pitch",
            params = listOf(
                NosParamSpec("shift_st", 0, "Formant Shift", NosParamType.Number, -6f, 6f, 0f, "semitones"),
                NosParamSpec("character_pct", 1, "Character", NosParamType.Number, 0f, 100f, 50f, "%"),
                NosParamSpec("warmth_db", 2, "Warmth", NosParamType.Number, -6f, 6f, 0f, "dB"),
                NosParamSpec("output_db", 3, "Output", NosParamType.Number, -12f, 12f, 0f, "dB"),
            ),
        ),
        NosEffectSpec(
            id = "builtin:nos_mbcomp",
            name = "Multiband Dynamics",
            category = "Dynamics",
            params = listOf(
                NosParamSpec("low_xover_hz", 0, "Low Crossover", NosParamType.Number, 80f, 600f, 219.1f, "Hz"),
                NosParamSpec("high_xover_hz", 1, "High Crossover", NosParamType.Number, 1200f, 8000f, 3098f, "Hz"),
                NosParamSpec("low_thresh_db", 2, "Low Threshold", NosParamType.Number, -48f, 0f, -12f, "dB"),
                NosParamSpec("low_ratio", 3, "Low Ratio", NosParamType.Number, 1f, 10f, 1.778f, ":1"),
                NosParamSpec("low_gain_db", 4, "Low Gain", NosParamType.Number, -12f, 12f, 0f, "dB"),
                NosParamSpec("mid_thresh_db", 5, "Mid Threshold", NosParamType.Number, -48f, 0f, -12f, "dB"),
                NosParamSpec("mid_ratio", 6, "Mid Ratio", NosParamType.Number, 1f, 10f, 1.778f, ":1"),
                NosParamSpec("mid_gain_db", 7, "Mid Gain", NosParamType.Number, -12f, 12f, 0f, "dB"),
                NosParamSpec("high_thresh_db", 8, "High Threshold", NosParamType.Number, -48f, 0f, -12f, "dB"),
                NosParamSpec("high_ratio", 9, "High Ratio", NosParamType.Number, 1f, 10f, 1.778f, ":1"),
                NosParamSpec("high_gain_db", 10, "High Gain", NosParamType.Number, -12f, 12f, 0f, "dB"),
                NosParamSpec("output_db", 11, "Output", NosParamType.Number, -12f, 12f, 0f, "dB"),
            ),
        ),
        NosEffectSpec(
            id = "builtin:aw_drive",
            name = "Airwindows Drive",
            category = "Distortion",
            params = listOf(
                NosParamSpec("drive_pct", 0, "Drive", NosParamType.Number, 0f, 100f, 25f, "%"),
                NosParamSpec("highpass_pct", 1, "Highpass", NosParamType.Number, 0f, 100f, 25f, "%"),
                NosParamSpec("output_pct", 2, "Output", NosParamType.Number, 0f, 100f, 75f, "%"),
            ),
        ),
        NosEffectSpec(
            id = "builtin:aw_density3",
            name = "Airwindows Density3",
            category = "Distortion",
            params = listOf(
                NosParamSpec("density", 0, "Density", NosParamType.Number, -1f, 4f, 1f),
                NosParamSpec("highpass_pct", 1, "Highpass", NosParamType.Number, 0f, 100f, 0f, "%"),
                NosParamSpec("output_pct", 2, "Output", NosParamType.Number, 0f, 100f, 75f, "%"),
            ),
        ),
        NosEffectSpec(
            id = "builtin:aw_galactic",
            name = "Airwindows Galactic",
            category = "Space",
            params = listOf(
                NosParamSpec("replace_pct", 0, "Replace", NosParamType.Number, 0f, 100f, 75f, "%"),
                NosParamSpec("brightness_pct", 1, "Brightness", NosParamType.Number, 0f, 100f, 50f, "%"),
                NosParamSpec("detune_pct", 2, "Detune", NosParamType.Number, 0f, 100f, 25f, "%"),
                NosParamSpec("bigness_pct", 3, "Bigness", NosParamType.Number, 0f, 100f, 50f, "%"),
                NosParamSpec("output_db", 4, "Output", NosParamType.Number, -24f, 6f, 0f, "dB"),
            ),
        ),
        NosEffectSpec(
            id = "builtin:aw_galactic_vibe",
            name = "Airwindows GalacticVibe",
            category = "Modulation",
            params = listOf(
                NosParamSpec("drift_pct", 0, "Drift", NosParamType.Number, 0f, 100f, 25f, "%"),
                NosParamSpec("output_db", 1, "Output", NosParamType.Number, -12f, 6f, 0f, "dB"),
            ),
        ),
        NosEffectSpec(
            id = "builtin:dsp_chorus",
            name = "DaisySP Chorus",
            category = "Modulation",
            params = listOf(
                NosParamSpec("lfo_rate_hz", 0, "LFO Rate", NosParamType.Number, 0.1f, 10f, 0.3162f, "Hz"),
                NosParamSpec("lfo_depth_pct", 1, "LFO Depth", NosParamType.Number, 0f, 100f, 50f, "%"),
                NosParamSpec("delay_ms", 2, "Delay", NosParamType.Number, 0.5f, 32f, 4f, "ms"),
                NosParamSpec("feedback_pct", 3, "Feedback", NosParamType.Number, 0f, 85f, 21.25f, "%"),
                NosParamSpec("stereo_width_pct", 4, "Stereo Width", NosParamType.Number, 0f, 100f, 75f, "%"),
                NosParamSpec("output_db", 5, "Output", NosParamType.Number, -12f, 6f, 0f, "dB"),
            ),
        ),
        NosEffectSpec(
            id = "builtin:dsp_decimator",
            name = "DaisySP Decimator",
            category = "Distortion",
            params = listOf(
                NosParamSpec("downsample_pct", 0, "Downsample", NosParamType.Number, 0f, 100f, 25f, "%"),
                NosParamSpec("bitcrush_pct", 1, "Bitcrush", NosParamType.Number, 0f, 95f, 23.75f, "%"),
                NosParamSpec("smooth_crush", 2, "Smooth Crush", NosParamType.Boolean, 0f, 1f, 1f),
                NosParamSpec("output_db", 3, "Output", NosParamType.Number, -24f, 6f, 0f, "dB"),
            ),
        ),
        NosEffectSpec(
            id = "builtin:nos_color",
            name = "Vocal Color",
            category = "Distortion",
            hasInternalMix = true,
            internalMixParam = "mix_pct",
            params = listOf(
                NosParamSpec("mode", 0, "Mode", NosParamType.Enum, 0f, 4f, 0f, enumValues = listOf("Tape", "Tube", "Drive", "Amp", "Lo-Fi")),
                NosParamSpec("drive_pct", 1, "Drive", NosParamType.Number, 0f, 100f, 25f, "%"),
                NosParamSpec("tone_pct", 2, "Tone", NosParamType.Number, -100f, 100f, 0f, "%"),
                NosParamSpec("low_cut_hz", 3, "Low Cut", NosParamType.Number, 20f, 1000f, 141.4f, "Hz"),
                NosParamSpec("high_cut_hz", 4, "High Cut", NosParamType.Number, 1500f, 18000f, 9671f, "Hz"),
                NosParamSpec("mix_pct", 5, "Mix", NosParamType.Number, 0f, 100f, 50f, "%"),
                NosParamSpec("output_db", 6, "Output", NosParamType.Number, -18f, 12f, 0f, "dB"),
                NosParamSpec("auto_level", 7, "Auto Level", NosParamType.Boolean, 0f, 1f, 1f),
                NosParamSpec("band_split", 8, "Band Split", NosParamType.Boolean, 0f, 1f, 1f),
            ),
        ),
    )

    val byId: Map<String, NosEffectSpec> = effects.associateBy { it.id }

    const val SINGLE_EFFECT_EXAMPLE: String = """{
  "format": "NOSFX",
  "version": 1,
  "name": "Warm Tube Color",
  "effects": [
    {
      "id": "builtin:nos_color",
      "enabled": true,
      "wet_pct": 100,
      "params": {
        "mode": "Tube",
        "drive_pct": 42,
        "tone_pct": -12,
        "low_cut_hz": 160,
        "high_cut_hz": 7200,
        "mix_pct": 45,
        "output_db": 0,
        "auto_level": true,
        "band_split": true
      }
    }
  ]
}"""

    const val FULL_VOCAL_CHAIN_EXAMPLE: String = """{
  "format": "NOSFX",
  "version": 1,
  "name": "Dark Shoegaze Vocal",
  "vocal_tune": {
    "enabled": true,
    "wet_pct": 100,
    "follow_project_key": true,
    "params": {
      "key": "A",
      "scale": "NaturalMinor",
      "strength_pct": 80,
      "retune_ms": 55,
      "humanize_pct": 55,
      "tolerance_ct": 10,
      "preserve_formants": true,
      "formant_shift_st": 0,
      "engine": "StudioPSOLA"
    }
  },
  "effects": [
    {
      "id": "builtin:nos_eq7",
      "enabled": true,
      "params": {
        "b1_enabled": true,
        "b1_type": "HighPass",
        "b1_freq_hz": 100,
        "b2_enabled": true,
        "b2_type": "Bell",
        "b2_freq_hz": 280,
        "b2_gain_db": -2.5,
        "b2_q": 1.4,
        "b5_enabled": true,
        "b5_type": "Bell",
        "b5_freq_hz": 2600,
        "b5_gain_db": 2.0,
        "b5_q": 1.1
      }
    },
    {
      "id": "builtin:nos_ess",
      "enabled": true,
      "params": {
        "freq_hz": 6800,
        "threshold_db": -30,
        "range_db": 9,
        "bandwidth_q": 2.1,
        "attack_ms": 1.5,
        "release_ms": 50,
        "listen": false
      }
    },
    {
      "id": "builtin:paw_comp",
      "enabled": true,
      "params": {
        "threshold_db": -22,
        "ratio": 4,
        "attack_ms": 10,
        "release_ms": 95,
        "makeup_db": 3.5
      }
    },
    {
      "id": "builtin:nos_color",
      "enabled": true,
      "params": {
        "mode": "Tape",
        "drive_pct": 48,
        "tone_pct": -15,
        "low_cut_hz": 180,
        "high_cut_hz": 7000,
        "mix_pct": 50,
        "output_db": 0,
        "auto_level": true,
        "band_split": true
      }
    },
    {
      "id": "builtin:aw_galactic",
      "enabled": true,
      "wet_pct": 30,
      "params": {
        "replace_pct": 78,
        "brightness_pct": 38,
        "detune_pct": 30,
        "bigness_pct": 60,
        "output_db": -1.5
      }
    }
  ]
}"""

    /** Compact plain-text reference copied to clipboard for sharing with ChatGPT or any offline assistant. */
    fun compactAssistantReference(): String = buildString {
        appendLine("# NôS Studio FX Reference (NOSFX v$NOSFX_VERSION · App v$NOSFX_APP_VERSION)")
        appendLine("Return ONLY valid JSON (raw or inside one ```json fence). Do NOT invent effect IDs or parameter keys. Values outside [min..max] are rejected (never clamped). Omitted parameters use catalog defaults.")
        appendLine("Top-level fields: format=\"NOSFX\", version=$NOSFX_VERSION, name (string), effects (ordered array of 1..$NOSFX_MAX_EFFECTS items), optional vocal_tune, optional vocal_pocket.")
        appendLine("Each effect item: {\"id\":\"builtin:...\", \"enabled\":true, \"wet_pct\":100, \"params\":{...}}.")
        appendLine("Note on wet/dry: \"wet_pct\" (0..100, default 100) is the separate host blend. Effects marked [internal mix] have their own internal mix param; leave wet_pct=100 unless you want extra host blending.")
        appendLine()
        appendLine("## Built-in Effects (${effects.size})")
        for (e in effects) {
            val mixTag = if (e.hasInternalMix) " [internal mix: ${e.internalMixParam}]" else ""
            val roTag = if (e.readOnlyControls.isNotEmpty()) " [read-only: ${e.readOnlyControls.joinToString()}]" else ""
            appendLine("- ${e.id} (${e.name} · ${e.category})$mixTag$roTag")
            if (e.id == "builtin:nos_eq7") {
                appendLine("    7 bands (b1..b7): bN_enabled (bool, def true), bN_type (Bell|LowShelf|HighShelf|HighPass|LowPass, def Bell), bN_freq_hz (20..20000 Hz, defs 60/150/400/1000/2500/6000/12000), bN_gain_db (-18..18 dB, def 0), bN_q (0.3..10 Q, def 1)")
            } else {
                val pStr = e.params.joinToString("; ") { p ->
                    val range = when (p.type) {
                        NosParamType.Boolean -> "bool, def ${p.defaultValue >= 0.5f}"
                        NosParamType.Enum -> "${p.enumValues.joinToString("|")}, def ${p.enumValues[p.defaultValue.toInt()]}"
                        else -> "${fmtNum(p.min)}..${fmtNum(p.max)}${if (p.unit.isNotEmpty()) " ${p.unit}" else ""}, def ${fmtNum(p.defaultValue)}"
                    }
                    "${p.id} ($range)"
                }
                appendLine("    $pStr")
            }
        }
        appendLine()
        appendLine("## Optional Sections (omit to leave existing settings unchanged)")
        appendLine("- vocal_tune: enabled (bool), wet_pct (0..100, def 100), follow_project_key (bool, opt), params: " +
            vocalTuneParams.joinToString("; ") { p ->
                val range = when (p.type) {
                    NosParamType.Boolean -> "bool, def ${p.defaultValue >= 0.5f}"
                    NosParamType.Enum -> "${p.enumValues.joinToString("|")}, def ${p.enumValues[p.defaultValue.toInt()]}"
                    else -> "${fmtNum(p.min)}..${fmtNum(p.max)}${if (p.unit.isNotEmpty()) " ${p.unit}" else ""}, def ${fmtNum(p.defaultValue)}"
                }
                "${p.id} ($range)"
            })
        appendLine("- vocal_pocket: enabled (bool), mode (Presence|Broadband), depth_db (1..6 int), source_track_name (exact track name string, opt)")
        appendLine()
        appendLine("## Example (Single Effect)")
        appendLine(SINGLE_EFFECT_EXAMPLE)
        appendLine()
        appendLine("## Example (Vocal Chain)")
        appendLine(FULL_VOCAL_CHAIN_EXAMPLE)
    }

    /** Generates machine-validatable JSON Schema (Draft 2020-12) for docs/NOSFX-schema-v1.json. */
    fun generateJsonSchema(): String {
        fun paramSchema(p: NosParamSpec): JSONObject = JSONObject().apply {
            when (p.type) {
                NosParamType.Boolean -> {
                    put("type", "boolean")
                    put("default", p.defaultValue >= 0.5f)
                }
                NosParamType.Enum -> {
                    put("type", "string")
                    put("enum", JSONArray(p.enumValues))
                    put("default", p.enumValues[p.defaultValue.toInt()])
                }
                NosParamType.Integer -> {
                    put("type", "integer")
                    put("minimum", p.min.toInt())
                    put("maximum", p.max.toInt())
                    put("default", p.defaultValue.toInt())
                }
                NosParamType.Number -> {
                    put("type", "number")
                    put("minimum", cleanDouble(p.min))
                    put("maximum", cleanDouble(p.max))
                    put("default", cleanDouble(p.defaultValue))
                }
            }
            if (p.unit.isNotEmpty()) put("x-unit", p.unit)
            put("title", p.label)
        }

        val effectVariants = JSONArray()
        for (e in effects) {
            val props = JSONObject()
            for (p in e.params) props.put(p.id, paramSchema(p))
            effectVariants.put(JSONObject().apply {
                put("type", "object")
                put("additionalProperties", false)
                put("required", JSONArray(listOf("id")))
                put("properties", JSONObject().apply {
                    put("id", JSONObject().put("const", e.id))
                    put("enabled", JSONObject().put("type", "boolean").put("default", true))
                    put("wet_pct", JSONObject().put("type", "number").put("minimum", 0).put("maximum", 100).put("default", 100))
                    put("params", JSONObject().apply {
                        put("type", "object")
                        put("additionalProperties", false)
                        put("properties", props)
                    })
                })
            })
        }

        val tuneProps = JSONObject()
        for (p in vocalTuneParams) tuneProps.put(p.id, paramSchema(p))

        val root = JSONObject().apply {
            put("\$schema", "https://json-schema.org/draft/2020-12/schema")
            put("\$id", "https://github.com/anthonyalves18-sys/N-Sstudio/blob/studio-0.18.1/docs/NOSFX-schema-v1.json")
            put("title", "NôS Studio FX Chain Format (NOSFX v$NOSFX_VERSION)")
            put("description", "Versioned offline FX chain exchange schema generated from NôS Studio v$NOSFX_APP_VERSION built-in catalog.")
            put("type", "object")
            put("additionalProperties", false)
            put("required", JSONArray(listOf("format", "version", "effects")))
            put("properties", JSONObject().apply {
                put("format", JSONObject().put("const", NOSFX_FORMAT))
                put("version", JSONObject().put("const", NOSFX_VERSION))
                put("name", JSONObject().put("type", "string").put("maxLength", NOSFX_MAX_NAME_LEN))
                put("effects", JSONObject().apply {
                    put("type", "array")
                    put("minItems", 1)
                    put("maxItems", NOSFX_MAX_EFFECTS)
                    put("items", JSONObject().put("oneOf", effectVariants))
                })
                put("vocal_tune", JSONObject().apply {
                    put("type", "object")
                    put("additionalProperties", false)
                    put("properties", JSONObject().apply {
                        put("enabled", JSONObject().put("type", "boolean").put("default", true))
                        put("wet_pct", JSONObject().put("type", "number").put("minimum", 0).put("maximum", 100).put("default", 100))
                        put("follow_project_key", JSONObject().put("type", "boolean"))
                        put("params", JSONObject().apply {
                            put("type", "object")
                            put("additionalProperties", false)
                            put("properties", tuneProps)
                        })
                    })
                })
                put("vocal_pocket", JSONObject().apply {
                    put("type", "object")
                    put("additionalProperties", false)
                    put("properties", JSONObject().apply {
                        put("enabled", JSONObject().put("type", "boolean"))
                        put("mode", JSONObject().put("type", "string").put("enum", JSONArray(listOf("Presence", "Broadband"))))
                        put("depth_db", JSONObject().put("type", "integer").put("minimum", 1).put("maximum", 6))
                        put("source_track_name", JSONObject().put("type", "string").put("maxLength", 80))
                    })
                })
            })
        }
        return root.toString(2) + "\n"
    }

    /** Generates full Markdown reference for docs/NOSFX-reference.md from the same catalog. */
    fun generateReferenceMarkdown(): String = buildString {
        appendLine("# NôS Studio FX Exchange Format (`NOSFX` v$NOSFX_VERSION)")
        appendLine()
        appendLine("- **Format marker:** `\"NOSFX\"`")
        appendLine("- **Schema version:** `$NOSFX_VERSION`")
        appendLine("- **App version:** `$NOSFX_APP_VERSION`")
        appendLine("- **Machine-validatable schema:** [`docs/NOSFX-schema-v1.json`](NOSFX-schema-v1.json)")
        appendLine()
        appendLine("## Rules & Validation")
        appendLine("- Paste raw JSON or a single Markdown ```` ```json ```` fenced block.")
        appendLine("- Limits: max `64 KB` payload, `1..$NOSFX_MAX_EFFECTS` effects, preset name max `$NOSFX_MAX_NAME_LEN` chars.")
        appendLine("- Strict validation: unknown effects/parameters, wrong JSON types, invalid enum values, non-finite numbers, and out-of-range numbers are **rejected** with explicit field-level errors (never silently clamped or substituted).")
        appendLine("- Omitted parameters inside `params` initialize to the documented catalog defaults and are explicitly listed in the import preview.")
        appendLine("- **Bypass & Wet/Dry:** `enabled` (`true`/`false`) maps to `!Effect.bypass`. `wet_pct` (`0..100`, default `100`) maps to host `Effect.mix = wet_pct / 100.0`. Effects with an internal mix parameter (`paw_delay`, `paw_reverb`, `paw_chorus`, `nos_doubler`, `nos_color`) expose that internal mix inside `params`; keep `wet_pct: 100` unless you also want separate host parallel blending.")
        appendLine("- **Optional sections:** `vocal_tune` and `vocal_pocket` are optional. Omitting them leaves the target track's existing Vocal Tune and Vocal Pocket settings untouched. No recordings or file paths are ever exported or imported.")
        appendLine()
        appendLine("## Built-in Effects Catalog (${effects.size} Processors)")
        appendLine()
        for (e in effects) {
            appendLine("### `${e.id}` — ${e.name} (${e.category})")
            if (e.hasInternalMix) {
                appendLine("- **Internal wet/dry parameter:** `${e.internalMixParam}` (host `wet_pct` is separate; leave `wet_pct: 100` normally).")
            } else {
                appendLine("- **Wet/dry:** Uses host `wet_pct` (`0..100`, default `100`).")
            }
            if (e.readOnlyControls.isNotEmpty()) {
                appendLine("- **Read-only telemetry (not writable in NOSFX):** ${e.readOnlyControls.joinToString(", ")}.")
            }
            appendLine()
            appendLine("| Parameter ID | Label | Type | Range / Values | Default | Unit |")
            appendLine("|---|---|---|---|---|---|")
            for (p in e.params) {
                val range = when (p.type) {
                    NosParamType.Boolean -> "`true` / `false`"
                    NosParamType.Enum -> p.enumValues.joinToString(" / ") { "`$it`" }
                    else -> "`${fmtNum(p.min)}` .. `${fmtNum(p.max)}`"
                }
                val defStr = when (p.type) {
                    NosParamType.Boolean -> "`${p.defaultValue >= 0.5f}`"
                    NosParamType.Enum -> "`${p.enumValues[p.defaultValue.toInt()]}`"
                    else -> "`${fmtNum(p.defaultValue)}`"
                }
                appendLine("| `${p.id}` | ${p.label} | ${p.type.jsonType} | $range | $defStr | ${p.unit.ifEmpty { "—" }} |")
            }
            appendLine()
        }
        appendLine("## Optional `vocal_tune` Section")
        appendLine("Engine conversions: `key` maps `C=0..B=11`, `scale` maps `Chromatic=0, Major=1, NaturalMinor=2`, `engine` maps `Legacy=0, StudioPSOLA=1, StudioStretch=2`, `preserve_formants` maps `false=0, true=1`.")
        appendLine()
        appendLine("| Parameter ID | Label | Type | Range / Values | Default | Unit |")
        appendLine("|---|---|---|---|---|---|")
        for (p in vocalTuneParams) {
            val range = when (p.type) {
                NosParamType.Boolean -> "`true` / `false`"
                NosParamType.Enum -> p.enumValues.joinToString(" / ") { "`$it`" }
                else -> "`${fmtNum(p.min)}` .. `${fmtNum(p.max)}`"
            }
            val defStr = when (p.type) {
                NosParamType.Boolean -> "`${p.defaultValue >= 0.5f}`"
                NosParamType.Enum -> "`${p.enumValues[p.defaultValue.toInt()]}`"
                else -> "`${fmtNum(p.defaultValue)}`"
            }
            appendLine("| `${p.id}` | ${p.label} | ${p.type.jsonType} | $range | $defStr | ${p.unit.ifEmpty { "—" }} |")
        }
        appendLine()
        appendLine("## Optional `vocal_pocket` Section")
        appendLine("- `enabled` (`boolean`): enables/disables Vocal Pocket on the target track.")
        appendLine("- `mode` (`\"Presence\"` | `\"Broadband\"`): maps to positive (`+depth_db`) vs negative (`-depth_db`) engine pocket depth.")
        appendLine("- `depth_db` (`integer`, `1..6`): ducking depth in dB.")
        appendLine("- `source_track_name` (`string`, optional): exact name of the key/sidechain track in the open project. Never guessed if missing or ambiguous.")
        appendLine()
        appendLine("## Tested Example 1 — Single Effect")
        appendLine("```json")
        appendLine(SINGLE_EFFECT_EXAMPLE)
        appendLine("```")
        appendLine()
        appendLine("## Tested Example 2 — Complete Vocal Chain")
        appendLine("```json")
        appendLine(FULL_VOCAL_CHAIN_EXAMPLE)
        appendLine("```")
    }
}

internal object NosFxCodec {

    private val topLevelKeys = setOf("format", "version", "name", "effects", "vocal_tune", "vocal_pocket")
    private val effectKeys = setOf("id", "enabled", "wet_pct", "params")
    private val tuneKeys = setOf("enabled", "wet_pct", "follow_project_key", "params")
    private val pocketKeys = setOf("enabled", "mode", "depth_db", "source_track_name")

    /**
     * Serializes a track's FX chain (or single effect) into lossless NOSFX v1 JSON.
     * Never includes private file paths, recordings, or unrelated project metadata.
     */
    fun exportTrack(
        track: Track,
        song: Song,
        presetName: String = track.name,
        includeVocalTune: Boolean = false,
        includeVocalPocket: Boolean = false,
        singleSlotIndex: Int? = null,
    ): String {
        val tuneSlot = track.effects.firstOrNull { it.pluginId == "builtin:nos_tune" }
        val nonTune = track.effects.filterNot { it.pluginId == "builtin:nos_tune" }
        val chosen = if (singleSlotIndex != null) {
            listOfNotNull(track.effects.getOrNull(singleSlotIndex)?.takeUnless { it.pluginId == "builtin:nos_tune" })
        } else {
            nonTune
        }

        val root = JSONObject()
        root.put("format", NOSFX_FORMAT)
        root.put("version", NOSFX_VERSION)
        root.put("name", presetName.trim().take(NOSFX_MAX_NAME_LEN).ifEmpty { "Vocal Chain" })

        if (includeVocalTune && tuneSlot != null && singleSlotIndex == null) {
            val tuneParams = JSONObject()
            for (p in NosFxCatalog.vocalTuneParams) {
                val raw = tuneSlot.values.getOrElse(p.portIndex) { p.defaultValue }
                putParamValue(tuneParams, p, raw)
            }
            root.put("vocal_tune", JSONObject().apply {
                put("enabled", !tuneSlot.bypass)
                put("wet_pct", cleanDouble(tuneSlot.mix * 100f))
                put("follow_project_key", track.followKey)
                put("params", tuneParams)
            })
        }

        if (includeVocalPocket && singleSlotIndex == null) {
            val enabled = track.pocketSource > 0 && track.pocketDepth != 0
            val srcName = if (enabled) song.track(track.pocketSource)?.name else null
            root.put("vocal_pocket", JSONObject().apply {
                put("enabled", enabled)
                if (enabled) {
                    put("mode", if (track.pocketDepth < 0) "Broadband" else "Presence")
                    put("depth_db", abs(track.pocketDepth).coerceIn(1, 6))
                    if (!srcName.isNullOrBlank()) put("source_track_name", srcName)
                }
            })
        }

        val arr = JSONArray()
        for (fx in chosen) {
            val spec = NosFxCatalog.byId[fx.pluginId] ?: continue
            val paramsObj = JSONObject()
            for (p in spec.params) {
                val raw = fx.values.getOrElse(p.portIndex) { p.defaultValue }
                putParamValue(paramsObj, p, raw)
            }
            arr.put(JSONObject().apply {
                put("id", spec.id)
                put("enabled", !fx.bypass)
                put("wet_pct", cleanDouble(fx.mix * 100f))
                put("params", paramsObj)
            })
        }
        root.put("effects", arr)
        return root.toString(2)
    }

    /** Extracts either raw JSON or a single Markdown ```json ... ``` fenced block. */
    fun extractJsonText(raw: String): Pair<String?, String?> {
        if (raw.toByteArray(Charsets.UTF_8).size > NOSFX_MAX_TEXT_BYTES) {
            return null to "Input exceeds maximum allowed size (${NOSFX_MAX_TEXT_BYTES / 1024} KB)."
        }
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null to "Input is empty. Paste a NOSFX JSON block."
        if (trimmed.startsWith("{")) return trimmed to null

        val fenceRegex = Regex("```(?:json|JSON)?\\s*\\n([\\s\\S]*?)\\n?```")
        val matches = fenceRegex.findAll(trimmed).toList()
        if (matches.isEmpty()) {
            return null to "Expected a JSON object starting with '{' or a single ```json fenced block."
        }
        if (matches.size > 1) {
            return null to "Found ${matches.size} code blocks. Paste only one NOSFX JSON block."
        }
        return matches.single().groupValues[1].trim() to null
    }

    /** Strictly validates a NOSFX payload. Never silently clamps or substitutes values. */
    fun parse(rawInput: String): NosFxParseResult {
        val (jsonText, extractErr) = extractJsonText(rawInput)
        if (extractErr != null || jsonText == null) {
            return NosFxParseResult.Invalid(listOf(extractErr ?: "Invalid input."))
        }
        val root = try {
            JSONObject(jsonText)
        } catch (e: JSONException) {
            return NosFxParseResult.Invalid(listOf("Malformed JSON: ${e.message ?: "syntax error"}"))
        }

        val errors = mutableListOf<String>()

        // Reject unknown top-level keys
        val rootKeys = root.keys().asSequence().toList()
        for (k in rootKeys) {
            if (k !in topLevelKeys) errors += "Unknown top-level field '$k'."
        }

        // Format marker
        val fmtObj = root.opt("format")
        if (fmtObj !is String || fmtObj != NOSFX_FORMAT) {
            errors += "Field 'format' must be \"$NOSFX_FORMAT\"."
        }

        // Schema version (strict integer)
        val verObj = root.opt("version")
        val verInt = exactInt(verObj)
        if (verInt == null) {
            errors += "Field 'version' must be integer $NOSFX_VERSION."
        } else if (verInt != NOSFX_VERSION) {
            errors += "Unsupported NOSFX version $verInt (this app supports version $NOSFX_VERSION)."
        }

        // Name (optional string)
        val nameObj = root.opt("name")
        val name = when (nameObj) {
            null, JSONObject.NULL -> "Imported FX"
            is String -> {
                if (nameObj.length > NOSFX_MAX_NAME_LEN) {
                    errors += "Field 'name' exceeds $NOSFX_MAX_NAME_LEN characters."
                }
                nameObj.trim().ifEmpty { "Imported FX" }
            }
            else -> {
                errors += "Field 'name' must be a string."
                "Imported FX"
            }
        }

        // Effects array
        val fxArrObj = root.opt("effects")
        val parsedEffects = mutableListOf<NosFxEffectEntry>()
        if (fxArrObj !is JSONArray) {
            errors += "Field 'effects' is required and must be a JSON array."
        } else {
            if (fxArrObj.length() == 0) {
                errors += "Field 'effects' must contain at least 1 effect."
            } else if (fxArrObj.length() > NOSFX_MAX_EFFECTS) {
                errors += "Field 'effects' has ${fxArrObj.length()} items (maximum is $NOSFX_MAX_EFFECTS)."
            }
            for (i in 0 until minOf(fxArrObj.length(), NOSFX_MAX_EFFECTS)) {
                val item = fxArrObj.opt(i)
                if (item !is JSONObject) {
                    errors += "effects[$i]: must be an object."
                    continue
                }
                parseEffectItem(i, item, errors)?.let { parsedEffects += it }
            }
        }

        // Optional vocal_tune section
        var parsedTune: NosVocalTuneSection? = null
        if (root.has("vocal_tune") && root.opt("vocal_tune") != JSONObject.NULL) {
            val obj = root.opt("vocal_tune")
            if (obj !is JSONObject) {
                errors += "vocal_tune: must be an object."
            } else {
                parsedTune = parseVocalTune(obj, errors)
            }
        }

        // Optional vocal_pocket section
        var parsedPocket: NosVocalPocketSection? = null
        if (root.has("vocal_pocket") && root.opt("vocal_pocket") != JSONObject.NULL) {
            val obj = root.opt("vocal_pocket")
            if (obj !is JSONObject) {
                errors += "vocal_pocket: must be an object."
            } else {
                parsedPocket = parseVocalPocket(obj, errors)
            }
        }

        return if (errors.isEmpty()) {
            NosFxParseResult.Valid(NosFxDocument(name, parsedEffects, parsedTune, parsedPocket))
        } else {
            NosFxParseResult.Invalid(errors)
        }
    }

    private fun parseEffectItem(index: Int, obj: JSONObject, errors: MutableList<String>): NosFxEffectEntry? {
        val prefix = "effects[$index]"
        for (k in obj.keys().asSequence()) {
            if (k !in effectKeys) errors += "$prefix: unknown field '$k'."
        }
        val idObj = obj.opt("id")
        if (idObj !is String || idObj.isBlank()) {
            errors += "$prefix.id: required string effect ID."
            return null
        }
        if (idObj == "builtin:nos_tune") {
            errors += "$prefix.id: Vocal Tune belongs in the optional top-level 'vocal_tune' section, not inside 'effects'."
            return null
        }
        val spec = NosFxCatalog.byId[idObj]
        if (spec == null) {
            errors += "$prefix.id: unknown effect '$idObj'."
            return null
        }

        val enabled = when (val e = obj.opt("enabled")) {
            null, JSONObject.NULL -> true
            is Boolean -> e
            else -> {
                errors += "$prefix ($idObj).enabled: must be boolean true/false."
                true
            }
        }
        val wetPct = when (val w = obj.opt("wet_pct")) {
            null, JSONObject.NULL -> 100f
            else -> {
                val n = exactFloat(w)
                if (n == null || !n.isFinite() || n !in 0f..100f) {
                    errors += "$prefix ($idObj).wet_pct: must be a number in 0..100."
                    100f
                } else n
            }
        }

        val paramsObj = when (val p = obj.opt("params")) {
            null, JSONObject.NULL -> JSONObject()
            is JSONObject -> p
            else -> {
                errors += "$prefix ($idObj).params: must be an object."
                return null
            }
        }

        val byParamId = spec.params.associateBy { it.id }
        for (k in paramsObj.keys().asSequence()) {
            if (k !in byParamId) {
                errors += "$prefix ($idObj).params.$k: unknown parameter. Allowed: ${spec.params.take(10).joinToString { it.id }}${if (spec.params.size > 10) ", ..." else ""}"
            }
        }

        val values = MutableList(spec.params.size) { 0f }
        val defaulted = mutableListOf<String>()
        for (p in spec.params) {
            if (!paramsObj.has(p.id) || paramsObj.opt(p.id) == JSONObject.NULL) {
                values[p.portIndex] = p.defaultValue
                defaulted += p.id
            } else {
                val parsed = parseParamValue("$prefix ($idObj).params.${p.id}", p, paramsObj.opt(p.id), errors)
                values[p.portIndex] = parsed ?: p.defaultValue
            }
        }

        return NosFxEffectEntry(
            effect = Effect(
                pluginId = spec.id,
                values = values,
                bypass = !enabled,
                mix = (wetPct / 100f).coerceIn(0f, 1f),
            ),
            defaultedParams = defaulted,
        )
    }

    private fun parseVocalTune(obj: JSONObject, errors: MutableList<String>): NosVocalTuneSection {
        for (k in obj.keys().asSequence()) {
            if (k !in tuneKeys) errors += "vocal_tune: unknown field '$k'."
        }
        val enabled = when (val e = obj.opt("enabled")) {
            null, JSONObject.NULL -> true
            is Boolean -> e
            else -> {
                errors += "vocal_tune.enabled: must be boolean true/false."
                true
            }
        }
        val wetPct = when (val w = obj.opt("wet_pct")) {
            null, JSONObject.NULL -> 100f
            else -> {
                val n = exactFloat(w)
                if (n == null || !n.isFinite() || n !in 0f..100f) {
                    errors += "vocal_tune.wet_pct: must be a number in 0..100."
                    100f
                } else n
            }
        }
        val followKey = when (val f = obj.opt("follow_project_key")) {
            null, JSONObject.NULL -> null
            is Boolean -> f
            else -> {
                errors += "vocal_tune.follow_project_key: must be boolean true/false."
                null
            }
        }
        val paramsObj = when (val p = obj.opt("params")) {
            null, JSONObject.NULL -> JSONObject()
            is JSONObject -> p
            else -> {
                errors += "vocal_tune.params: must be an object."
                JSONObject()
            }
        }
        val byId = NosFxCatalog.vocalTuneParams.associateBy { it.id }
        for (k in paramsObj.keys().asSequence()) {
            if (k !in byId) {
                errors += "vocal_tune.params.$k: unknown parameter. Allowed: ${NosFxCatalog.vocalTuneParams.joinToString { it.id }}"
            }
        }
        val values = MutableList(NosFxCatalog.vocalTuneParams.size) { 0f }
        val defaulted = mutableListOf<String>()
        for (p in NosFxCatalog.vocalTuneParams) {
            if (!paramsObj.has(p.id) || paramsObj.opt(p.id) == JSONObject.NULL) {
                values[p.portIndex] = p.defaultValue
                defaulted += p.id
            } else {
                values[p.portIndex] = parseParamValue("vocal_tune.params.${p.id}", p, paramsObj.opt(p.id), errors) ?: p.defaultValue
            }
        }
        return NosVocalTuneSection(enabled, wetPct, followKey, values, defaulted)
    }

    private fun parseVocalPocket(obj: JSONObject, errors: MutableList<String>): NosVocalPocketSection {
        for (k in obj.keys().asSequence()) {
            if (k !in pocketKeys) errors += "vocal_pocket: unknown field '$k'."
        }
        val enabled = when (val e = obj.opt("enabled")) {
            null, JSONObject.NULL -> true
            is Boolean -> e
            else -> {
                errors += "vocal_pocket.enabled: must be boolean true/false."
                true
            }
        }
        val mode = when (val m = obj.opt("mode")) {
            null, JSONObject.NULL -> "Presence"
            is String -> {
                if (m != "Presence" && m != "Broadband") {
                    errors += "vocal_pocket.mode: invalid value '$m'. Allowed: Presence, Broadband."
                }
                m
            }
            else -> {
                errors += "vocal_pocket.mode: must be string (Presence or Broadband)."
                "Presence"
            }
        }
        val depth = when (val d = obj.opt("depth_db")) {
            null, JSONObject.NULL -> 3
            else -> {
                val i = exactInt(d)
                if (i == null || i !in 1..6) {
                    errors += "vocal_pocket.depth_db: must be integer in 1..6."
                    3
                } else i
            }
        }
        val src = when (val s = obj.opt("source_track_name")) {
            null, JSONObject.NULL -> null
            is String -> s.trim().takeIf { it.isNotEmpty() }
            else -> {
                errors += "vocal_pocket.source_track_name: must be a string."
                null
            }
        }
        return NosVocalPocketSection(enabled, mode, depth, src)
    }

    private fun parseParamValue(
        path: String,
        spec: NosParamSpec,
        raw: Any?,
        errors: MutableList<String>,
    ): Float? = when (spec.type) {
        NosParamType.Boolean -> {
            if (raw is Boolean) if (raw) 1f else 0f
            else {
                errors += "$path: expected boolean (true/false), got ${typeLabel(raw)}."
                null
            }
        }
        NosParamType.Enum -> {
            if (raw is String) {
                val idx = spec.enumValues.indexOf(raw)
                if (idx >= 0) idx.toFloat()
                else {
                    errors += "$path: invalid value '$raw'. Allowed: ${spec.enumValues.joinToString(", ")}."
                    null
                }
            } else {
                errors += "$path: expected string enum (${spec.enumValues.joinToString(", ")}), got ${typeLabel(raw)}."
                null
            }
        }
        NosParamType.Integer -> {
            val i = exactInt(raw)
            if (i == null) {
                errors += "$path: expected integer in ${spec.min.toInt()}..${spec.max.toInt()}, got ${typeLabel(raw)}."
                null
            } else if (i.toFloat() !in spec.min..spec.max) {
                errors += "$path: value $i out of range [${spec.min.toInt()}..${spec.max.toInt()}]."
                null
            } else i.toFloat()
        }
        NosParamType.Number -> {
            val n = exactFloat(raw)
            if (n == null || !n.isFinite()) {
                errors += "$path: expected finite number in ${fmtNum(spec.min)}..${fmtNum(spec.max)}, got ${typeLabel(raw)}."
                null
            } else if (n < spec.min - 1e-4f || n > spec.max + 1e-4f) {
                errors += "$path: value ${fmtNum(n)} out of range [${fmtNum(spec.min)}..${fmtNum(spec.max)}${if (spec.unit.isNotEmpty()) " ${spec.unit}" else ""}]."
                null
            } else n.coerceIn(spec.min, spec.max)
        }
    }

    private fun putParamValue(dst: JSONObject, spec: NosParamSpec, raw: Float) {
        when (spec.type) {
            NosParamType.Boolean -> dst.put(spec.id, raw >= 0.5f)
            NosParamType.Enum -> {
                val idx = round(raw).toInt().coerceIn(0, spec.enumValues.lastIndex)
                dst.put(spec.id, spec.enumValues[idx])
            }
            NosParamType.Integer -> dst.put(spec.id, round(raw).toInt())
            NosParamType.Number -> dst.put(spec.id, cleanDouble(raw))
        }
    }

    private fun exactInt(raw: Any?): Int? = when (raw) {
        is Int -> raw
        is Long -> raw.toInt().takeIf { it.toLong() == raw }
        is Double -> if (raw.isFinite() && raw % 1.0 == 0.0 && raw >= Int.MIN_VALUE && raw <= Int.MAX_VALUE) raw.toInt() else null
        else -> null
    }

    private fun exactFloat(raw: Any?): Float? = when (raw) {
        is Int -> raw.toFloat()
        is Long -> raw.toFloat()
        is Float -> raw.takeIf { it.isFinite() }
        is Double -> raw.toFloat().takeIf { it.isFinite() && raw.isFinite() }
        else -> null
    }

    private fun typeLabel(raw: Any?): String = when (raw) {
        null, JSONObject.NULL -> "null"
        is Boolean -> "boolean"
        is String -> "string"
        is Number -> "number"
        is JSONArray -> "array"
        is JSONObject -> "object"
        else -> raw::class.java.simpleName
    }
}

private fun cleanDouble(v: Float): Double {
    if (!v.isFinite()) return 0.0
    val rounded = round(v.toDouble() * 10000.0) / 10000.0
    return if (rounded == -0.0) 0.0 else rounded
}

private fun fmtNum(v: Float): String {
    val d = cleanDouble(v)
    return if (d % 1.0 == 0.0) d.toLong().toString() else d.toString()
}
