package org.paw.app.model

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal data class FxPreset(val name: String, val effects: List<Effect>, val id: String = UUID.randomUUID().toString())

internal fun encodePresets(items: List<FxPreset>): String = JSONObject().apply {
    put("version", 1)
    put("items", JSONArray().apply {
        for (item in items) put(JSONObject().apply {
            put("name", item.name)
            put("id", item.id)
            put("effects", JSONArray(item.effects.map { it.toJson() }))
        })
    })
}.toString()

internal fun decodePresets(text: String): List<FxPreset> {
    val root = JSONObject(text)
    require(root.getInt("version") == 1)
    val items = root.getJSONArray("items")
    return List(items.length()) { i ->
        val item = items.getJSONObject(i)
        val chain = item.getJSONArray("effects")
        val effects = List(chain.length()) { j ->
            val effect = chain.getJSONObject(j)
            effect.getBoolean("bypass")
            effect.getDouble("mix")
            effectFromJson(effect)
        }
        FxPreset(item.getString("name"), effects, item.getString("id"))
    }.also { require(it.distinctBy { preset -> preset.id }.size == it.size) }
}

internal fun compatibleChain(chain: List<Effect>, catalog: List<PluginInfo>): Boolean =
    chain.isNotEmpty() && chain.all { effect ->
        val plugin = catalog.find { it.id == effect.pluginId } ?: return@all false
        val legacyDeEss = effect.pluginId == "builtin:nos_ess" && effect.values.size == 3 && plugin.ports.size >= 3
        effect.mix in 0f..1f && (effect.values.size == plugin.ports.size || legacyDeEss) &&
            effect.values.indices.all { i ->
                val port = plugin.ports[i]
                val v = effect.values[i]
                v.isFinite() && v in port.min..port.max &&
                    (!port.integer || v % 1f == 0f) && (!port.toggled || v == 0f || v == 1f)
            }
    }

internal data class FactoryVocalPreset(
    val preset: FxPreset,
    val style: String,
    val summary: String,
)

private fun eq7(
    hpfHz: Float = 90f,
    mudHz: Float = 260f,
    mudDb: Float = -2f,
    midHz: Float = 2600f,
    midDb: Float = 1.8f,
    midQ: Float = 1.1f,
    hiHz: Float = 10000f,
    hiDb: Float = 1.5f,
): Effect = Effect(
    "builtin:nos_eq7",
    listOf(
        // Band 0: HPF (type 3)
        1f, 3f, hpfHz, 0f, 0.707f,
        // Band 1: low-mid cleanup bell
        1f, 0f, mudHz, mudDb, 1.4f,
        // Band 2: inactive
        0f, 0f, 500f, 0f, 1.0f,
        // Band 3: inactive
        0f, 0f, 1200f, 0f, 1.0f,
        // Band 4: vocal presence bell
        1f, 0f, midHz, midDb, midQ,
        // Band 5: inactive
        0f, 0f, 6000f, 0f, 1.2f,
        // Band 6: high shelf (type 2)
        1f, 2f, hiHz, hiDb, 0.707f,
    ),
)

private fun deEss(
    freq: Float = 6800f,
    thresh: Float = -30f,
    range: Float = 9f,
    q: Float = 2.1f,
    attackMs: Float = 1.6f,
    releaseMs: Float = 50f,
): Effect = Effect("builtin:nos_ess", listOf(freq, thresh, range, q, attackMs, releaseMs, 0f))

private fun comp(
    thresh: Float,
    ratio: Float,
    attackMs: Float,
    releaseMs: Float,
    makeupDb: Float,
): Effect = Effect("builtin:paw_comp", listOf(thresh, ratio, attackMs, releaseMs, makeupDb))

private fun vocalColor(
    mode: Int,
    drive: Float,
    tone: Float,
    lowCut: Float,
    highCut: Float,
    mix: Float,
    outputDb: Float = 0f,
    autoLevel: Boolean = true,
    bandSplit: Boolean = true,
): Effect = Effect(
    "builtin:nos_color",
    listOf(
        mode.toFloat(),
        drive,
        tone,
        lowCut,
        highCut,
        mix,
        outputDb,
        if (autoLevel) 1f else 0f,
        if (bandSplit) 1f else 0f,
    ),
)

private fun doubler(
    delayMs: Float,
    detuneCt: Float,
    modPct: Float,
    widthPct: Float,
    toneHz: Float,
    levelPct: Float,
): Effect = Effect("builtin:nos_doubler", listOf(delayMs, detuneCt, modPct, widthPct, toneHz, levelPct))

private fun galactic(
    replace: Float,
    brightness: Float,
    detune: Float,
    bigness: Float,
    outputDb: Float,
    mix: Float,
): Effect = Effect("builtin:aw_galactic", listOf(replace, brightness, detune, bigness, outputDb), mix = mix)

private fun reverb(size: Float, damping: Float, preDelayMs: Float, mixPct: Float): Effect =
    Effect("builtin:paw_reverb", listOf(size, damping, preDelayMs, mixPct))

private fun delay(timeMs: Float, feedback: Float, mixPct: Float): Effect =
    Effect("builtin:paw_delay", listOf(timeMs, feedback, mixPct))

/**
 * Built-in read-only vocal chains introduced in 0.18.0. Kept strictly separate from the user's
 * fx-presets.json so existing custom presets are never modified or overwritten.
 */
internal val FACTORY_VOCAL_PRESETS: List<FactoryVocalPreset> = listOf(
    FactoryVocalPreset(
        preset = FxPreset(
            id = "factory:vocal-natural-intimate",
            name = "Natural Intimate Vocals",
            effects = listOf(
                eq7(hpfHz = 85f, mudHz = 280f, mudDb = -1.5f, midHz = 3200f, midDb = 1.4f, hiHz = 11000f, hiDb = 1.5f),
                deEss(freq = 6800f, thresh = -28f, range = 7f, q = 2.0f),
                comp(thresh = -20f, ratio = 2.8f, attackMs = 14f, releaseMs = 110f, makeupDb = 2.5f),
                vocalColor(mode = 0, drive = 22f, tone = 5f, lowCut = 120f, highCut = 10000f, mix = 28f),
                reverb(size = 48f, damping = 58f, preDelayMs = 18f, mixPct = 16f),
            ),
        ),
        style = "Clean · Intimate",
        summary = "Gentle de-mud, soft-knee leveling, subtle Tape warmth and close room air.",
    ),
    FactoryVocalPreset(
        preset = FxPreset(
            id = "factory:vocal-dark-alternative",
            name = "Dark Alternative Vocals",
            effects = listOf(
                eq7(hpfHz = 90f, mudHz = 250f, mudDb = -2.0f, midHz = 1800f, midDb = 1.5f, hiHz = 7500f, hiDb = -1.8f),
                deEss(freq = 6200f, thresh = -30f, range = 9f, q = 1.9f),
                comp(thresh = -22f, ratio = 4.0f, attackMs = 10f, releaseMs = 95f, makeupDb = 3.5f),
                vocalColor(mode = 1, drive = 44f, tone = -22f, lowCut = 160f, highCut = 6800f, mix = 48f),
                galactic(replace = 70f, brightness = 34f, detune = 22f, bigness = 45f, outputDb = -2f, mix = 0.24f),
            ),
        ),
        style = "Alt Rock · Moody",
        summary = "Rolled-off highs, harmonically dense Tube mids and dark Galactic hall.",
    ),
    FactoryVocalPreset(
        preset = FxPreset(
            id = "factory:vocal-textured-shoegaze",
            name = "Textured Shoegaze",
            effects = listOf(
                eq7(hpfHz = 110f, mudHz = 320f, mudDb = -2.5f, midHz = 2800f, midDb = 2.0f, hiHz = 8500f, hiDb = -2.0f),
                deEss(freq = 6500f, thresh = -30f, range = 9f, q = 2.0f),
                comp(thresh = -22f, ratio = 3.8f, attackMs = 12f, releaseMs = 120f, makeupDb = 3.0f),
                vocalColor(mode = 0, drive = 52f, tone = -18f, lowCut = 180f, highCut = 7000f, mix = 55f),
                doubler(delayMs = 18f, detuneCt = 9f, modPct = 25f, widthPct = 82f, toneHz = 6500f, levelPct = 34f),
                galactic(replace = 82f, brightness = 40f, detune = 35f, bigness = 68f, outputDb = -1.5f, mix = 0.36f),
            ),
        ),
        style = "Shoegaze · Dreamy",
        summary = "Saturated Tape body, micro-pitch stereo width and lush detuned Galactic wash.",
    ),
    FactoryVocalPreset(
        preset = FxPreset(
            id = "factory:vocal-heavy-atmospheric-rock",
            name = "Heavy Atmospheric Rock",
            effects = listOf(
                eq7(hpfHz = 100f, mudHz = 260f, mudDb = -2.5f, midHz = 2400f, midDb = 2.5f, hiHz = 9000f, hiDb = 1.0f),
                deEss(freq = 6800f, thresh = -29f, range = 9f, q = 2.1f),
                comp(thresh = -24f, ratio = 5.0f, attackMs = 8f, releaseMs = 85f, makeupDb = 4.5f),
                vocalColor(mode = 3, drive = 56f, tone = 12f, lowCut = 220f, highCut = 6200f, mix = 42f),
                doubler(delayMs = 15f, detuneCt = 7f, modPct = 12f, widthPct = 76f, toneHz = 7200f, levelPct = 28f),
                delay(timeMs = 320f, feedback = 26f, mixPct = 18f),
                reverb(size = 64f, damping = 52f, preDelayMs = 32f, mixPct = 22f),
            ),
        ),
        style = "Heavy · Cutting",
        summary = "Mid-focused Amp cabinet grit blended in parallel to cut through walls of guitars.",
    ),
    FactoryVocalPreset(
        preset = FxPreset(
            id = "factory:vocal-aggressive-melodic",
            name = "Aggressive Melodic Vocals",
            effects = listOf(
                eq7(hpfHz = 105f, mudHz = 300f, mudDb = -3.0f, midHz = 3200f, midDb = 2.8f, hiHz = 10000f, hiDb = 1.8f),
                deEss(freq = 7200f, thresh = -31f, range = 10f, q = 2.2f),
                comp(thresh = -25f, ratio = 5.5f, attackMs = 6f, releaseMs = 75f, makeupDb = 5.0f),
                vocalColor(mode = 2, drive = 62f, tone = 15f, lowCut = 240f, highCut = 6500f, mix = 38f),
                delay(timeMs = 250f, feedback = 22f, mixPct = 16f),
            ),
        ),
        style = "Forward · Gritty",
        summary = "Tight compression + parallel Drive edge with crisp sibilance control.",
    ),
    FactoryVocalPreset(
        preset = FxPreset(
            id = "factory:vocal-soft-atmospheric",
            name = "Soft Atmospheric Vocals",
            effects = listOf(
                eq7(hpfHz = 85f, mudHz = 220f, mudDb = -1.5f, midHz = 4500f, midDb = 1.2f, hiHz = 12000f, hiDb = 2.0f),
                deEss(freq = 7600f, thresh = -28f, range = 7f, q = 2.2f),
                comp(thresh = -18f, ratio = 2.4f, attackMs = 18f, releaseMs = 140f, makeupDb = 2.0f),
                vocalColor(mode = 0, drive = 26f, tone = -8f, lowCut = 140f, highCut = 9000f, mix = 30f),
                doubler(delayMs = 20f, detuneCt = 6f, modPct = 20f, widthPct = 75f, toneHz = 8000f, levelPct = 26f),
                galactic(replace = 76f, brightness = 48f, detune = 24f, bigness = 58f, outputDb = -2f, mix = 0.30f),
            ),
        ),
        style = "Airy · Ethereal",
        summary = "Breathy top end, gentle leveling, subtle stereo halo and soft Galactic tail.",
    ),
    FactoryVocalPreset(
        preset = FxPreset(
            id = "factory:vocal-clean-melodic-rap",
            name = "Clean Melodic Rap",
            effects = listOf(
                eq7(hpfHz = 95f, mudHz = 260f, mudDb = -2.5f, midHz = 3000f, midDb = 2.2f, hiHz = 10000f, hiDb = 2.2f),
                deEss(freq = 7000f, thresh = -30f, range = 10f, q = 2.2f),
                Effect("builtin:nos_soothe", listOf(36f, 420f, 7800f, 54f, 62f, 10f, 80f, 6.5f)),
                comp(thresh = -23f, ratio = 4.5f, attackMs = 5f, releaseMs = 70f, makeupDb = 4.0f),
                vocalColor(mode = 1, drive = 24f, tone = 10f, lowCut = 150f, highCut = 9500f, mix = 24f),
                delay(timeMs = 240f, feedback = 20f, mixPct = 14f),
                reverb(size = 46f, damping = 55f, preDelayMs = 24f, mixPct = 14f),
            ),
        ),
        style = "Modern · Crisp",
        summary = "De-essed, de-resonated, punchy upfront vocal with subtle Tube sheen and slap.",
    ),
    FactoryVocalPreset(
        preset = FxPreset(
            id = "factory:vocal-distorted-parallel",
            name = "Distorted Parallel Vocals",
            effects = listOf(
                eq7(hpfHz = 110f, mudHz = 280f, mudDb = -2.5f, midHz = 2200f, midDb = 2.0f, hiHz = 8500f, hiDb = 0.0f),
                deEss(freq = 6600f, thresh = -31f, range = 11f, q = 2.1f),
                comp(thresh = -24f, ratio = 5.0f, attackMs = 7f, releaseMs = 80f, makeupDb = 4.0f),
                vocalColor(mode = 4, drive = 78f, tone = -12f, lowCut = 280f, highCut = 5200f, mix = 32f),
                doubler(delayMs = 14f, detuneCt = 10f, modPct = 18f, widthPct = 80f, toneHz = 6000f, levelPct = 24f),
                reverb(size = 56f, damping = 60f, preDelayMs = 28f, mixPct = 18f),
            ),
        ),
        style = "Experimental · Lo-Fi",
        summary = "Heavily crushed band-split Lo-Fi texture tucked cleanly beneath the intelligible dry voice.",
    ),
)
