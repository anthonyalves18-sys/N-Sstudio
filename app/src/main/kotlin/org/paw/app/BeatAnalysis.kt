package org.paw.app

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

internal const val BEAT_FLAG_SILENT = 1 shl 0
internal const val BEAT_FLAG_KEY_UNCERTAIN = 1 shl 1
internal const val BEAT_FLAG_BPM_UNCERTAIN = 1 shl 2
internal const val BEAT_FLAG_HALF_DOUBLE_AMB = 1 shl 3
internal const val BEAT_FLAG_TEMPO_UNSTABLE = 1 shl 4

internal data class BeatAnalysisKey(
    val takeRel: String,
    val fileSize: Long,
    val lastModifiedMs: Long,
    val startFrame: Long,
    val frameCount: Long,
)

internal data class BeatAnalysisSource(
    val trackId: Int,
    val trackName: String,
    val clipId: Int?,
    val takeRel: String,
    val label: String,
    val startFrame: Long,
    val frameCount: Long,
    val muted: Boolean,
)

internal data class BeatAnalysisResult(
    val takeRel: String,
    val sourceLabel: String,
    val keyTonic: Int?,          // 0..11 (C..B) matching org.paw.app.notes
    val keyScale: Int?,          // 1 = Major, 2 = Natural minor matching org.paw.app.scales
    val keyConfidence: Float,
    val altKeyTonic: Int?,
    val altKeyScale: Int?,
    val tuningCents: Float,
    val bpm: Float?,
    val bpmConfidence: Float,
    val halfBpm: Float?,
    val doubleBpm: Float?,
    val isSilent: Boolean,
    val keyUncertain: Boolean,
    val bpmUncertain: Boolean,
    val halfDoubleAmbiguous: Boolean,
    val tempoUnstable: Boolean,
    val startFrame: Long = 0L,
    val frameCount: Long = 0L,
    val fileSize: Long = 0L,
    val lastModifiedMs: Long = 0L,
) {
    val keyLabel: String?
        get() = formatKeyLabel(keyTonic, keyScale)

    val altKeyLabel: String?
        get() = formatKeyLabel(altKeyTonic, altKeyScale)

    /** Relative major/minor pair of the primary detected key, if not already equal to altKey. */
    val relativeKey: Pair<Int, Int>?
        get() {
            val t = keyTonic ?: return null
            val s = keyScale ?: return null
            val rel = relativeKeyOf(t, s) ?: return null
            if (rel.first == altKeyTonic && rel.second == altKeyScale) return null
            return rel
        }

    val relativeKeyLabel: String?
        get() = relativeKey?.let { formatKeyLabel(it.first, it.second) }

    val keyConfidenceTier: String
        get() = confidenceTier(keyConfidence, keyUncertain)

    val bpmConfidenceTier: String
        get() = confidenceTier(bpmConfidence, bpmUncertain)
}

internal fun relativeKeyOf(tonic: Int, scale: Int): Pair<Int, Int>? = when (scale) {
    1 -> ((tonic + 9) % 12) to 2 // Major -> relative natural minor
    2 -> ((tonic + 3) % 12) to 1 // Natural minor -> relative major
    else -> null
}

internal fun formatKeyLabel(tonic: Int?, scale: Int?): String? {
    if (tonic == null || scale == null) return null
    if (tonic !in notes.indices || scale !in 1..2) return null
    val scaleWord = if (scale == 1) "Major" else "Minor"
    return "${notes[tonic]} $scaleWord"
}

internal fun formatBpmValue(bpm: Float): String {
    val rounded = (bpm * 10f).roundToInt() / 10f
    return if (abs(rounded - rounded.roundToInt()) < 0.05f) {
        "${rounded.roundToInt()}"
    } else {
        String.format(Locale.US, "%.1f", rounded)
    }
}

private fun roundBpmTenth(bpm: Float): Float = ((bpm * 10f).roundToInt() / 10f).coerceIn(30f, 300f)

private fun confidenceTier(conf: Float, uncertain: Boolean): String = when {
    uncertain || conf < 0.35f -> "Uncertain"
    conf >= 0.72f -> "High"
    conf >= 0.50f -> "Medium"
    else -> "Low"
}

internal fun parseBeatAnalysis(
    takeRel: String,
    sourceLabel: String,
    raw: FloatArray,
    startFrame: Long = 0L,
    frameCount: Long = 0L,
    fileSize: Long = 0L,
    lastModifiedMs: Long = 0L,
): BeatAnalysisResult? {
    if (raw.size < 12 || raw[0] < 0.5f) return null
    val flags = raw[11].roundToInt()
    val isSilent = (flags and BEAT_FLAG_SILENT) != 0
    val keyUncertain = isSilent || (flags and BEAT_FLAG_KEY_UNCERTAIN) != 0 || raw[1] < 0f || raw[2] < 1f
    val bpmUncertain = isSilent || (flags and BEAT_FLAG_BPM_UNCERTAIN) != 0 || raw[7] <= 0f
    val halfDoubleAmb = (flags and BEAT_FLAG_HALF_DOUBLE_AMB) != 0
    val tempoUnstable = (flags and BEAT_FLAG_TEMPO_UNSTABLE) != 0

    val tonic = if (keyUncertain) null else raw[1].roundToInt().coerceIn(0, 11)
    val scale = if (keyUncertain) null else raw[2].roundToInt().coerceIn(1, 2)
    val altTonic = if (!keyUncertain && raw[4] >= 0f && raw[5] >= 1f) raw[4].roundToInt().coerceIn(0, 11) else null
    val altScale = if (altTonic != null) raw[5].roundToInt().coerceIn(1, 2) else null

    val bpm = if (bpmUncertain) null else roundBpmTenth(raw[7])
    val halfBpm = if (!bpmUncertain && raw[9] in 30f..300f) roundBpmTenth(raw[9]) else null
    val doubleBpm = if (!bpmUncertain && raw[10] in 30f..300f) roundBpmTenth(raw[10]) else null

    return BeatAnalysisResult(
        takeRel = takeRel,
        sourceLabel = sourceLabel,
        keyTonic = tonic,
        keyScale = scale,
        keyConfidence = raw[3].coerceIn(0f, 1f),
        altKeyTonic = altTonic,
        altKeyScale = altScale,
        tuningCents = raw[6].coerceIn(-50f, 50f),
        bpm = bpm,
        bpmConfidence = raw[8].coerceIn(0f, 1f),
        halfBpm = halfBpm,
        doubleBpm = doubleBpm,
        isSilent = isSilent,
        keyUncertain = keyUncertain,
        bpmUncertain = bpmUncertain,
        halfDoubleAmbiguous = halfDoubleAmb,
        tempoUnstable = tempoUnstable,
        startFrame = startFrame,
        frameCount = frameCount,
        fileSize = fileSize,
        lastModifiedMs = lastModifiedMs,
    )
}
