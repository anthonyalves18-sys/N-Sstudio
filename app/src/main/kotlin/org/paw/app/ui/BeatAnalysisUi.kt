package org.paw.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.roundToInt
import org.paw.app.BeatAnalysisResult
import org.paw.app.SongController
import org.paw.app.formatBpmValue

/**
 * Non-blocking post-import offer strip shown after importing an instrumental/audio file.
 */
@Composable
internal fun BeatImportOfferBanner(
    controller: SongController,
    modifier: Modifier = Modifier,
) {
    val offer = controller.beatAnalysisOffer ?: return
    val (takeRel, label) = offer
    Row(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(4.dp))
            .background(Colors.surface)
            .border(1.dp, Colors.accent.copy(alpha = 0.65f), RoundedCornerShape(4.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                "Analyze imported beat?",
                style = NameStyle.copy(fontSize = 11.sp, color = Colors.text),
                maxLines = 1,
            )
            Text(
                label,
                style = MonoDimStyle.copy(fontSize = 9.5.sp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        AppButton(
            "Analyze",
            accent = Colors.accent,
            filled = true,
            height = 24.dp,
            fontSize = 10.sp,
            padding = 8.dp,
            onClick = {
                controller.dismissBeatAnalysisOffer()
                controller.analyzeAudioTake(takeRel, label)
            },
        )
        AppButton(
            "Later",
            accent = Colors.dim,
            height = 24.dp,
            fontSize = 10.sp,
            padding = 7.dp,
            onClick = { controller.dismissBeatAnalysisOffer() },
        )
    }
}

/**
 * Compact result & confirmation card for offline Beat Analysis (Key + BPM).
 * Offers separate Apply Key and Apply BPM actions, alternative relative key,
 * half/double BPM selectors, and explicit warning when applying BPM would move
 * existing beat patterns.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BeatAnalysisCard(
    controller: SongController,
    result: BeatAnalysisResult,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var selectedBpm by remember(result) { mutableStateOf(result.bpm) }
    var keyChoice by remember(result) { mutableStateOf(0) } // 0=primary, 1=alt, 2=relative
    var confirmPatternShift by remember(result) { mutableStateOf(false) }

    val relPair = result.relativeKey
    val activeTonic = when (keyChoice) {
        1 -> result.altKeyTonic ?: result.keyTonic
        2 -> relPair?.first ?: result.keyTonic
        else -> result.keyTonic
    }
    val activeScale = when (keyChoice) {
        1 -> result.altKeyScale ?: result.keyScale
        2 -> relPair?.second ?: result.keyScale
        else -> result.keyScale
    }
    val activeKeyLabel = when (keyChoice) {
        1 -> result.altKeyLabel ?: result.keyLabel
        2 -> result.relativeKeyLabel ?: result.keyLabel
        else -> result.keyLabel
    }
    val hasPatterns = controller.hasBeatPatterns()
    val sources = remember(controller.song.tracks) { controller.availableBeatSources() }
    val analysisMeta = controller.song.analysis

    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(4.dp))
            .background(Colors.panel)
            .border(1.dp, Colors.lineHi, RoundedCornerShape(4.dp))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text("OFFLINE BEAT ANALYSIS", style = LabelStyle.copy(fontSize = 9.5.sp, color = Colors.accent))
                Text(
                    "Source: ${result.sourceLabel}",
                    style = MonoDimStyle.copy(fontSize = 10.sp, color = Colors.text),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            AppButton(
                "Reanalyze",
                accent = Colors.accent,
                height = 22.dp,
                fontSize = 10.sp,
                padding = 7.dp,
                enabled = !controller.beatAnalysisRunning,
                onClick = { controller.reanalyzeCurrentBeat() },
            )
            AppButton("Close", accent = Colors.dim, height = 22.dp, fontSize = 10.sp, padding = 7.dp, onClick = onDismiss)
        }

        if (sources.size > 1) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                sources.take(6).forEach { src ->
                    val isCurrent = src.takeRel == result.takeRel &&
                        src.startFrame == result.startFrame &&
                        src.frameCount == result.frameCount
                    AppButton(
                        if (src.muted) "${src.label} (M)" else src.label,
                        filled = isCurrent,
                        accent = if (isCurrent) Colors.accent else Colors.dim,
                        height = 22.dp,
                        fontSize = 9.5.sp,
                        padding = 6.dp,
                        enabled = !controller.beatAnalysisRunning,
                        onClick = {
                            controller.analyzeAudioTake(
                                takeRel = src.takeRel,
                                label = src.label,
                                startFrame = src.startFrame,
                                frameCount = src.frameCount,
                            )
                        },
                    )
                }
            }
        }

        if (result.isSilent) {
            Text(
                "Audio is silent or too quiet to detect musical key or BPM reliably.",
                style = BodyStyle.copy(fontSize = 11.5.sp, color = Colors.warn),
            )
        } else {
            // Key section
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(3.dp))
                    .background(Colors.well)
                    .border(1.dp, Colors.line, RoundedCornerShape(3.dp))
                    .padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(Modifier.weight(1f)) {
                        val keyHeader = if (analysisMeta?.keyManual == true) "KEY · MANUAL OVERRIDE ACTIVE" else "KEY"
                        Text(keyHeader, style = LabelStyle.copy(fontSize = 9.sp, color = if (analysisMeta?.keyManual == true) Colors.warn else Colors.dim))
                        if (activeKeyLabel != null) {
                            Text(
                                activeKeyLabel,
                                style = TitleStyle.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Colors.text),
                            )
                            val confPct = (result.keyConfidence * 100f).roundToInt()
                            val tuningNote = if (abs(result.tuningCents) >= 10f) {
                                " · %+d ct".format(result.tuningCents.roundToInt())
                            } else ""
                            Text(
                                "${result.keyConfidenceTier} confidence ($confPct%)$tuningNote",
                                style = MonoDimStyle.copy(fontSize = 9.5.sp),
                            )
                        } else {
                            Text(
                                "Uncertain (percussive or non-tonal)",
                                style = BodyStyle.copy(fontSize = 11.5.sp, color = Colors.warn),
                            )
                        }
                    }
                    if (activeTonic != null && activeScale != null) {
                        AppButton(
                            "Apply key",
                            accent = Colors.accent,
                            filled = true,
                            height = 26.dp,
                            fontSize = 10.5.sp,
                            padding = 10.dp,
                            onClick = { controller.applyAnalyzedKey(activeTonic, activeScale) },
                        )
                    }
                }
                if (result.keyLabel != null && (result.altKeyLabel != null || result.relativeKeyLabel != null)) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        AppButton(
                            result.keyLabel!!,
                            filled = keyChoice == 0,
                            accent = if (keyChoice == 0) Colors.accent else Colors.dim,
                            height = 22.dp,
                            fontSize = 9.5.sp,
                            padding = 7.dp,
                            onClick = { keyChoice = 0 },
                        )
                        result.altKeyLabel?.let { altLabel ->
                            AppButton(
                                "Alt: $altLabel",
                                filled = keyChoice == 1,
                                accent = if (keyChoice == 1) Colors.accent else Colors.dim,
                                height = 22.dp,
                                fontSize = 9.5.sp,
                                padding = 7.dp,
                                onClick = { keyChoice = 1 },
                            )
                        }
                        result.relativeKeyLabel?.let { relLabel ->
                            AppButton(
                                "Rel: $relLabel",
                                filled = keyChoice == 2,
                                accent = if (keyChoice == 2) Colors.accent else Colors.dim,
                                height = 22.dp,
                                fontSize = 9.5.sp,
                                padding = 7.dp,
                                onClick = { keyChoice = 2 },
                            )
                        }
                    }
                }
                if (activeTonic != null && activeScale != null) {
                    Text(
                        "Updates project key and Vocal Tune tracks set to Follow Project Key (custom track keys stay unchanged).",
                        style = DimStyle.copy(fontSize = 9.5.sp),
                    )
                }
            }

            // BPM section
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(3.dp))
                    .background(Colors.well)
                    .border(1.dp, Colors.line, RoundedCornerShape(3.dp))
                    .padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(Modifier.weight(1f)) {
                        val bpmHeader = if (analysisMeta?.bpmManual == true) "TEMPO · MANUAL OVERRIDE ACTIVE" else "TEMPO"
                        Text(bpmHeader, style = LabelStyle.copy(fontSize = 9.sp, color = if (analysisMeta?.bpmManual == true) Colors.warn else Colors.dim))
                        if (selectedBpm != null) {
                            Text(
                                "${formatBpmValue(selectedBpm!!)} BPM",
                                style = TitleStyle.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Colors.text),
                            )
                            val confPct = (result.bpmConfidence * 100f).roundToInt()
                            val extra = buildString {
                                if (result.halfDoubleAmbiguous) append(" · half/double plausible")
                                if (result.tempoUnstable) append(" · tempo varies")
                            }
                            Text(
                                "${result.bpmConfidenceTier} confidence ($confPct%)$extra",
                                style = MonoDimStyle.copy(fontSize = 9.5.sp),
                            )
                        } else {
                            Text(
                                "Uncertain (try Tap Tempo or manual BPM)",
                                style = BodyStyle.copy(fontSize = 11.5.sp, color = Colors.warn),
                            )
                        }
                    }
                    if (selectedBpm != null) {
                        AppButton(
                            "Apply BPM",
                            accent = Colors.accent,
                            filled = true,
                            height = 26.dp,
                            fontSize = 10.5.sp,
                            padding = 10.dp,
                            onClick = {
                                if (hasPatterns && !confirmPatternShift) {
                                    confirmPatternShift = true
                                } else {
                                    confirmPatternShift = false
                                    controller.applyAnalyzedBpm(selectedBpm!!)
                                }
                            },
                        )
                    }
                }
                if (result.bpm != null && (result.halfBpm != null || result.doubleBpm != null)) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        result.halfBpm?.let { hb ->
                            val isSel = selectedBpm == hb
                            AppButton(
                                "½× ${formatBpmValue(hb)}",
                                filled = isSel,
                                accent = if (isSel) Colors.accent else Colors.dim,
                                height = 22.dp,
                                fontSize = 9.5.sp,
                                padding = 7.dp,
                                onClick = { selectedBpm = hb; confirmPatternShift = false },
                            )
                        }
                        val isMain = selectedBpm == result.bpm
                        AppButton(
                            "1× ${formatBpmValue(result.bpm)}",
                            filled = isMain,
                            accent = if (isMain) Colors.accent else Colors.dim,
                            height = 22.dp,
                            fontSize = 9.5.sp,
                            padding = 7.dp,
                            onClick = { selectedBpm = result.bpm; confirmPatternShift = false },
                        )
                        result.doubleBpm?.let { db ->
                            val isSel = selectedBpm == db
                            AppButton(
                                "2× ${formatBpmValue(db)}",
                                filled = isSel,
                                accent = if (isSel) Colors.accent else Colors.dim,
                                height = 22.dp,
                                fontSize = 9.5.sp,
                                padding = 7.dp,
                                onClick = { selectedBpm = db; confirmPatternShift = false },
                            )
                        }
                    }
                }
                if (confirmPatternShift && selectedBpm != null) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(3.dp))
                            .background(Colors.warn.copy(alpha = 0.14f))
                            .border(1.dp, Colors.warn, RoundedCornerShape(3.dp))
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            "Beat patterns will rescale to ${formatBpmValue(selectedBpm!!)} BPM. Audio clips stay unchanged.",
                            style = BodyStyle.copy(fontSize = 10.sp, color = Colors.warn),
                            modifier = Modifier.weight(1f),
                        )
                        AppButton(
                            "Confirm",
                            accent = Colors.warn,
                            filled = true,
                            height = 22.dp,
                            fontSize = 10.sp,
                            padding = 7.dp,
                            onClick = {
                                confirmPatternShift = false
                                controller.applyAnalyzedBpm(selectedBpm!!)
                            },
                        )
                    }
                } else if (selectedBpm != null) {
                    Text(
                        "Updates project grid & click without stretching or re-pitching audio (Undo supported).",
                        style = DimStyle.copy(fontSize = 9.5.sp),
                    )
                }
            }
        }
    }
}

@Composable
internal fun BeatAnalysisSheet(
    controller: SongController,
) {
    if (!controller.beatAnalysisRunning && controller.beatAnalysisResult == null) return
    StudioSheet(
        title = "Beat Analysis (Local Offline)",
        close = {
            controller.cancelBeatAnalysis()
            controller.dismissBeatAnalysisResult()
        },
    ) {
        if (controller.beatAnalysisRunning) {
            Row(
                Modifier.fillMaxWidth().padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Analyzing audio locally…", style = NameStyle.copy(fontSize = 12.sp))
                    Text(
                        controller.beatAnalysisTargetLabel ?: "Computing chromagram and onset tempo",
                        style = DimStyle.copy(fontSize = 10.sp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                AppButton(
                    "Cancel",
                    accent = Colors.red,
                    height = 26.dp,
                    fontSize = 10.5.sp,
                    padding = 10.dp,
                    onClick = { controller.cancelBeatAnalysis() },
                )
            }
        }
        controller.beatAnalysisResult?.let { res ->
            Spacer(Modifier.height(2.dp))
            BeatAnalysisCard(
                controller = controller,
                result = res,
                onDismiss = { controller.dismissBeatAnalysisResult() },
            )
        }
    }
}
