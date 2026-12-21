package org.paw.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.math.BigDecimal
import java.util.Locale
import kotlin.math.abs
import kotlin.math.round
import kotlin.math.roundToLong
import org.paw.app.model.Song
import org.paw.app.model.barBeatAt
import org.paw.app.model.barStartFrame
import org.paw.app.model.framesPerSongBeat

// Custom workstation numerical parameter editor and exact transport timestamp
// entry dialog. Self-contained custom keypad so negative values, decimals,
// fine/coarse stepping, and DeX hardware keyboard input never depend on
// Samsung's IME layout.

/** Computes sensible (fine, coarse) increments for a parameter at [current]. */
internal fun parameterSteps(
    current: Float,
    min: Float,
    max: Float,
    unit: String,
    integer: Boolean,
    logarithmic: Boolean,
): Pair<Float, Float> {
    val span = (max - min).coerceAtLeast(1e-4f)
    if (integer) {
        val coarse = when {
            span >= 100f -> 10f
            span >= 20f -> 5f
            else -> 2f
        }
        return 1f to coarse
    }
    val u = unit.lowercase(Locale.ROOT)
    return when {
        u == "db" || u == "dbtp" -> 0.1f to 1.0f
        u == "hz" || (logarithmic && max >= 1000f) -> when {
            abs(current) < 100f -> 1f to 10f
            abs(current) < 1000f -> 5f to 50f
            abs(current) < 5000f -> 20f to 200f
            else -> 50f to 500f
        }
        u == "ms" -> when {
            abs(current) < 20f -> 0.5f to 2f
            abs(current) < 150f -> 1f to 10f
            else -> 5f to 50f
        }
        u == "%" -> 0.5f to 5f
        u.startsWith(":") -> 0.1f to 1f
        u == "q" -> 0.05f to 0.5f
        u == "st" || u == "semitones" -> 0.1f to 1f
        u.contains("cent") -> 1f to 10f
        u == "s" -> 0.05f to 0.5f
        span <= 2f -> 0.01f to 0.1f
        span <= 20f -> 0.1f to 1f
        span <= 200f -> 0.5f to 5f
        else -> (span / 200f) to (span / 20f)
    }
}

internal fun formatNumericDisplay(value: Float, integer: Boolean, unit: String = ""): String {
    if (!value.isFinite()) return "0"
    if (integer) return "%.0f".format(Locale.US, round(value))
    val u = unit.lowercase(Locale.ROOT)
    val digits = when {
        u == "db" || u == "st" || u == "ms" || u == "%" || u.startsWith(":") -> 2
        u == "hz" -> if (abs(value) >= 100f) 1 else 2
        abs(value) < 1f && value != 0f -> 3
        else -> 2
    }
    val raw = "%.${digits}f".format(Locale.US, value)
    val cleaned = raw.trimEnd('0').trimEnd('.')
    return if (cleaned == "-0" || cleaned.isEmpty()) "0" else cleaned
}

internal fun parseDisplayFloat(text: String, min: Float, max: Float, integer: Boolean): Float? {
    val input = text.trim().replace(',', '.').replace('−', '-')
    if (input.isEmpty() || input == "-" || input == "+" || input == "." || input == "-.") return null
    if (input.length > 32 || !input.matches(Regex("""[+-]?(?:[0-9]+\.?[0-9]*|\.[0-9]+)"""))) return null
    val dec = try { BigDecimal(input) } catch (_: Exception) { return null }
    if (integer && dec.stripTrailingZeros().scale() > 0) return null
    val v = dec.toFloat()
    if (!v.isFinite()) return null
    val lo = min - 1e-4f
    val hi = max + 1e-4f
    if (v < lo || v > hi) return null
    return v.coerceIn(min, max)
}

internal fun applyKeypadInput(
    current: String,
    freshSelection: Boolean,
    key: String,
    allowNegative: Boolean,
    allowDecimal: Boolean,
): Pair<String, Boolean> {
    return when (key) {
        "CLR" -> "" to false
        "BKSP" -> {
            if (freshSelection) "" to false
            else current.dropLast(1) to false
        }
        "SIGN" -> {
            if (!allowNegative) current to freshSelection
            else if (current.startsWith("-")) current.drop(1) to false
            else ("-" + current.removePrefix("+")) to false
        }
        "." -> {
            if (!allowDecimal) current to freshSelection
            else if (freshSelection) "0." to false
            else if ('.' in current) current to false
            else if (current.isEmpty() || current == "-") "${current}0." to false
            else "$current." to false
        }
        else -> {
            val base = if (freshSelection) "" else current
            if (base.length >= 16) base to false
            else (base + key) to false
        }
    }
}

@Composable
internal fun NumericParameterEditor(
    title: String,
    initial: Float,
    min: Float,
    max: Float,
    defaultValue: Float,
    unit: String = "",
    integer: Boolean = false,
    logarithmic: Boolean = false,
    subtitle: String? = null,
    onPreview: ((Float) -> Unit)? = null,
    onDismiss: () -> Unit,
    onApply: (Float) -> Unit,
) {
    val initialText = remember(initial, integer, unit) { formatNumericDisplay(initial, integer, unit) }
    var text by remember(title, initial) { mutableStateOf(initialText) }
    var fresh by remember(title, initial) { mutableStateOf(true) }
    val parsed = parseDisplayFloat(text, min, max, integer)
    val allowNeg = min < 0f
    val allowDec = !integer
    val focus = remember { FocusRequester() }

    LaunchedEffect(focus) { runCatching { focus.requestFocus() } }

    fun previewIfValid(candidate: String) {
        val v = parseDisplayFloat(candidate, min, max, integer)
        if (v != null) onPreview?.invoke(v)
    }

    fun cancelAndRestore() {
        onPreview?.invoke(initial)
        onDismiss()
    }

    fun setDirectValue(v: Float) {
        val clamped = if (integer) round(v).coerceIn(min, max) else v.coerceIn(min, max)
        text = formatNumericDisplay(clamped, integer, unit)
        fresh = false
        onPreview?.invoke(clamped)
    }

    fun stepBy(delta: Float) {
        val cur = parsed ?: initial
        setDirectValue(cur + delta)
    }

    fun pressKey(k: String) {
        val (next, nextFresh) = applyKeypadInput(text, fresh, k, allowNeg, allowDec)
        text = next
        fresh = nextFresh
        previewIfValid(next)
    }

    fun commit() {
        val v = parsed ?: return
        onDismiss()
        if (v != initial) onApply(v)
    }

    val curForStep = parsed ?: initial
    val (fineStep, coarseStep) = parameterSteps(curForStep, min, max, unit, integer, logarithmic)
    val shape = RoundedCornerShape(Dimens.window)

    Dialog(
        onDismissRequest = ::cancelAndRestore,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            Modifier
                .padding(12.dp)
                .widthIn(min = 292.dp, max = 368.dp)
                .fillMaxWidth()
                .clip(shape)
                .background(Colors.panel)
                .border(1.25.dp, Colors.lineHi, shape)
                .focusRequester(focus)
                .focusable()
                .onPreviewKeyEvent { ev ->
                    if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when (ev.key) {
                        Key.Zero, Key.NumPad0 -> { pressKey("0"); true }
                        Key.One, Key.NumPad1 -> { pressKey("1"); true }
                        Key.Two, Key.NumPad2 -> { pressKey("2"); true }
                        Key.Three, Key.NumPad3 -> { pressKey("3"); true }
                        Key.Four, Key.NumPad4 -> { pressKey("4"); true }
                        Key.Five, Key.NumPad5 -> { pressKey("5"); true }
                        Key.Six, Key.NumPad6 -> { pressKey("6"); true }
                        Key.Seven, Key.NumPad7 -> { pressKey("7"); true }
                        Key.Eight, Key.NumPad8 -> { pressKey("8"); true }
                        Key.Nine, Key.NumPad9 -> { pressKey("9"); true }
                        Key.Minus, Key.NumPadSubtract -> { pressKey("SIGN"); true }
                        Key.Period, Key.NumPadDot -> { pressKey("."); true }
                        Key.Backspace -> { pressKey("BKSP"); true }
                        Key.Delete -> { pressKey("CLR"); true }
                        Key.Enter, Key.NumPadEnter -> { commit(); true }
                        Key.Escape -> { cancelAndRestore(); true }
                        else -> false
                    }
                },
        ) {
            // Header bar
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(Ceramic.graphite)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        title,
                        style = NameStyle.copy(color = Ceramic.porcelain, fontSize = 13.sp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!subtitle.isNullOrBlank()) {
                        Text(
                            subtitle,
                            style = MonoDimStyle.copy(color = Ceramic.silver.copy(alpha = 0.78f), fontSize = 10.sp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (onPreview != null) {
                    Text(
                        "LIVE",
                        style = MonoStyle.copy(color = Ceramic.green, fontSize = 9.5.sp, fontWeight = FontWeight.Bold),
                        modifier = Modifier
                            .clip(RoundedCornerShape(3.dp))
                            .background(Ceramic.green.copy(alpha = 0.16f))
                            .border(1.dp, Ceramic.green.copy(alpha = 0.5f), RoundedCornerShape(3.dp))
                            .padding(horizontal = 5.dp, vertical = 2.dp),
                    )
                }
                KeyCap("×", click = ::cancelAndRestore)
            }

            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // Large recessed readout
                val valid = parsed != null
                Row(
                    Modifier
                        .fillMaxWidth()
                        .height(50.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(Colors.well)
                        .border(1.25.dp, if (valid) Colors.accent else Colors.red, RoundedCornerShape(4.dp))
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text.ifEmpty { "—" },
                        style = ClockStyle.copy(
                            fontSize = 22.sp,
                            color = if (!valid) Colors.red else if (fresh) Colors.accent else Colors.text,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (unit.isNotEmpty()) {
                        Text(
                            unit,
                            style = MonoStyle.copy(
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Colors.dim,
                            ),
                            modifier = Modifier.padding(start = 8.dp),
                        )
                    }
                }

                // Range & default strip
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val rangeText = "${formatNumericDisplay(min, integer, unit)} .. ${formatNumericDisplay(max, integer, unit)}" +
                        if (unit.isNotEmpty()) " $unit" else ""
                    Text(
                        if (valid) "Range  $rangeText" else "Out of range ($rangeText)",
                        style = MonoDimStyle.copy(
                            fontSize = 10.sp,
                            color = if (valid) Colors.dim else Colors.red,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        "Def ${formatNumericDisplay(defaultValue, integer, unit)}",
                        style = MonoDimStyle.copy(fontSize = 10.sp, color = Colors.muted),
                        maxLines = 1,
                    )
                }

                // Fine & coarse increment/decrement bar
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    StepButton("−${formatNumericDisplay(coarseStep, integer, unit)}", Modifier.weight(1f)) { stepBy(-coarseStep) }
                    StepButton("−${formatNumericDisplay(fineStep, integer, unit)}", Modifier.weight(1f)) { stepBy(-fineStep) }
                    StepButton("+${formatNumericDisplay(fineStep, integer, unit)}", Modifier.weight(1f)) { stepBy(fineStep) }
                    StepButton("+${formatNumericDisplay(coarseStep, integer, unit)}", Modifier.weight(1f)) { stepBy(coarseStep) }
                }

                // Dedicated custom keypad (4 columns x 4 rows)
                val keyH = 40.dp
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        KeypadButton("7", Modifier.weight(1f).height(keyH)) { pressKey("7") }
                        KeypadButton("8", Modifier.weight(1f).height(keyH)) { pressKey("8") }
                        KeypadButton("9", Modifier.weight(1f).height(keyH)) { pressKey("9") }
                        KeypadButton("⌫", Modifier.weight(1f).height(keyH), secondary = true) { pressKey("BKSP") }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        KeypadButton("4", Modifier.weight(1f).height(keyH)) { pressKey("4") }
                        KeypadButton("5", Modifier.weight(1f).height(keyH)) { pressKey("5") }
                        KeypadButton("6", Modifier.weight(1f).height(keyH)) { pressKey("6") }
                        KeypadButton("CLR", Modifier.weight(1f).height(keyH), secondary = true) { pressKey("CLR") }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        KeypadButton("1", Modifier.weight(1f).height(keyH)) { pressKey("1") }
                        KeypadButton("2", Modifier.weight(1f).height(keyH)) { pressKey("2") }
                        KeypadButton("3", Modifier.weight(1f).height(keyH)) { pressKey("3") }
                        KeypadButton("±", Modifier.weight(1f).height(keyH), enabled = allowNeg, secondary = true) { pressKey("SIGN") }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        KeypadButton("0", Modifier.weight(2f).height(keyH)) { pressKey("0") }
                        KeypadButton(".", Modifier.weight(1f).height(keyH), enabled = allowDec) { pressKey(".") }
                        KeypadButton("DEF", Modifier.weight(1f).height(keyH), secondary = true) { setDirectValue(defaultValue) }
                    }
                }

                // Footer actions
                Row(
                    Modifier.fillMaxWidth().padding(top = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    AppButton("Cancel", onClick = ::cancelAndRestore, modifier = Modifier.weight(1f), height = 34.dp, fontSize = 11.sp)
                    AppButton(
                        "Reset",
                        onClick = { setDirectValue(defaultValue) },
                        modifier = Modifier.weight(0.9f),
                        height = 34.dp,
                        fontSize = 11.sp,
                        accent = Colors.dim,
                    )
                    AppButton(
                        "Apply",
                        onClick = ::commit,
                        enabled = valid,
                        filled = true,
                        accent = Colors.accent,
                        modifier = Modifier.weight(1.2f),
                        height = 34.dp,
                        fontSize = 11.5.sp,
                    )
                }
            }
        }
    }
}

@Composable
private fun StepButton(label: String, modifier: Modifier, onClick: () -> Unit) {
    val shape = RoundedCornerShape(3.dp)
    Box(
        modifier
            .height(28.dp)
            .clip(shape)
            .background(Colors.surface)
            .border(1.dp, Colors.line, shape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = MonoStyle.copy(fontSize = 10.sp, color = Colors.accent), maxLines = 1)
    }
}

@Composable
private fun KeypadButton(
    label: String,
    modifier: Modifier,
    enabled: Boolean = true,
    secondary: Boolean = false,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(4.dp)
    val bg = when {
        !enabled -> Colors.surface.copy(alpha = 0.55f)
        secondary -> Colors.surface
        else -> Colors.raised
    }
    val border = if (!enabled) Colors.line.copy(alpha = 0.45f) else Colors.lineHi.copy(alpha = 0.75f)
    val ink = when {
        !enabled -> Colors.muted
        secondary -> Colors.accent
        else -> Colors.text
    }
    Box(
        modifier
            .clip(shape)
            .background(bg)
            .border(1.dp, border, shape)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = MonoStyle.copy(
                fontSize = if (label.length > 2) 11.sp else 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = ink,
                textAlign = TextAlign.Center,
            ),
            maxLines = 1,
        )
    }
}

// ---- Exact transport timestamp parser & entry dialog ----

/**
 * Parses a user-entered timestamp into an audio frame:
 * - In time mode: accepts `MM:SS`, `MM:SS.mmm`, `HH:MM:SS.mmm`, or plain seconds `SS.mmm`.
 * - In bar.beat mode: accepts `Bar`, `Bar.Beat`, or `Bar.Beat.Sub` (1-based bar & beat).
 */
internal fun parseTimestampToFrame(input: String, asTime: Boolean, song: Song): Long? {
    val clean = input.trim().replace(',', '.')
    if (clean.isEmpty()) return null
    val sr = song.sampleRate.coerceAtLeast(1)
    return if (asTime) {
        val parts = clean.split(':')
        val seconds = when (parts.size) {
            1 -> parts[0].toDoubleOrNull()
            2 -> {
                val mins = parts[0].toLongOrNull() ?: return null
                val secs = parts[1].toDoubleOrNull() ?: return null
                if (mins < 0 || secs < 0.0 || secs >= 60.0) return null
                mins * 60.0 + secs
            }
            3 -> {
                val hrs = parts[0].toLongOrNull() ?: return null
                val mins = parts[1].toLongOrNull() ?: return null
                val secs = parts[2].toDoubleOrNull() ?: return null
                if (hrs < 0 || mins < 0 || mins >= 60 || secs < 0.0 || secs >= 60.0) return null
                hrs * 3600.0 + mins * 60.0 + secs
            }
            else -> null
        } ?: return null
        if (!seconds.isFinite() || seconds < 0.0 || seconds > 86400.0) return null
        (seconds * sr).roundToLong().coerceAtLeast(0L)
    } else {
        val parts = clean.split('.')
        if (parts.size > 3) return null
        val bar = parts[0].toIntOrNull()?.takeIf { it >= 1 } ?: return null
        val beat = parts.getOrNull(1)?.takeIf { it.isNotEmpty() }?.toIntOrNull()
            ?.takeIf { it in 1..song.beatsPerBar.coerceAtLeast(1) } ?: 1
        val sub = parts.getOrNull(2)?.takeIf { it.isNotEmpty() }?.let { raw ->
            val padded = raw.padEnd(2, '0').take(2)
            padded.toIntOrNull()?.takeIf { it in 0..99 }
        } ?: 0
        val base = song.barStartFrame(bar - 1)
        val beatFrames = ((beat - 1) + sub / 100.0) * song.framesPerSongBeat
        (base + beatFrames).roundToLong().coerceAtLeast(0L)
    }
}

@Composable
internal fun TimestampEntryDialog(
    song: Song,
    currentFrame: Long,
    clockAsTime: Boolean,
    onToggleClockMode: () -> Unit,
    onDismiss: () -> Unit,
    onSeek: (Long) -> Unit,
) {
    var modeTime by remember(clockAsTime) { mutableStateOf(clockAsTime) }
    fun formatInitial(frame: Long, asTime: Boolean): String = if (asTime) {
        val totalMs = (frame * 1000L) / song.sampleRate.coerceAtLeast(1)
        val mins = totalMs / 60000L
        val secs = (totalMs % 60000L) / 1000L
        val ms = totalMs % 1000L
        "%02d:%02d.%03d".format(Locale.US, mins, secs, ms)
    } else {
        val bb = song.barBeatAt(frame)
        "%d.%d.%02d".format(Locale.US, bb.bar, bb.beat, bb.sub)
    }

    var text by remember(modeTime) { mutableStateOf(formatInitial(currentFrame, modeTime)) }
    var fresh by remember(modeTime) { mutableStateOf(true) }
    val parsedFrame = parseTimestampToFrame(text, modeTime, song)
    val shape = RoundedCornerShape(Dimens.window)

    fun press(k: String) {
        when (k) {
            "CLR" -> { text = ""; fresh = false }
            "BKSP" -> { text = if (fresh) "" else text.dropLast(1); fresh = false }
            else -> {
                val base = if (fresh) "" else text
                if (base.length < 16) text = base + k
                fresh = false
            }
        }
    }

    fun nudge(deltaFrames: Long) {
        val base = parsedFrame ?: currentFrame
        val next = (base + deltaFrames).coerceAtLeast(0L)
        text = formatInitial(next, modeTime)
        fresh = false
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            Modifier
                .padding(12.dp)
                .widthIn(min = 296.dp, max = 368.dp)
                .fillMaxWidth()
                .clip(shape)
                .background(Colors.panel)
                .border(1.25.dp, Colors.lineHi, shape),
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(Ceramic.graphite)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "Go to Timestamp",
                    style = NameStyle.copy(color = Ceramic.porcelain, fontSize = 13.sp),
                    modifier = Modifier.weight(1f),
                )
                KeyCap("×", click = onDismiss)
            }

            Column(
                Modifier.fillMaxWidth().padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Segmented(
                    options = listOf("Time (MM:SS.ms)", "Bars.Beats"),
                    selected = if (modeTime) 0 else 1,
                    onSelect = { idx ->
                        val nextTime = idx == 0
                        if (nextTime != modeTime) {
                            modeTime = nextTime
                            if (nextTime != clockAsTime) onToggleClockMode()
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )

                val valid = parsedFrame != null
                Row(
                    Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(Colors.well)
                        .border(1.25.dp, if (valid) Colors.accent else Colors.red, RoundedCornerShape(4.dp))
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text.ifEmpty { if (modeTime) "00:00.000" else "1.1.00" },
                        style = ClockStyle.copy(
                            fontSize = 20.sp,
                            color = if (!valid && text.isNotEmpty()) Colors.red else if (fresh) Colors.accent else Colors.text,
                        ),
                        modifier = Modifier.weight(1f),
                    )
                    if (parsedFrame != null) {
                        val alt = if (modeTime) {
                            val bb = song.barBeatAt(parsedFrame)
                            "Bar ${bb.bar}.${bb.beat}"
                        } else {
                            formatTime(parsedFrame, song.sampleRate)
                        }
                        Text(alt, style = MonoDimStyle.copy(fontSize = 10.5.sp))
                    }
                }

                // Quick nudge strip
                val sr = song.sampleRate.toLong()
                val barFrames = song.barStartFrame(1).coerceAtLeast(1L)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    if (modeTime) {
                        StepButton("−10s", Modifier.weight(1f)) { nudge(-10L * sr) }
                        StepButton("−1s", Modifier.weight(1f)) { nudge(-sr) }
                        StepButton("+1s", Modifier.weight(1f)) { nudge(sr) }
                        StepButton("+10s", Modifier.weight(1f)) { nudge(10L * sr) }
                    } else {
                        StepButton("−4 Bar", Modifier.weight(1f)) { nudge(-4L * barFrames) }
                        StepButton("−1 Bar", Modifier.weight(1f)) { nudge(-barFrames) }
                        StepButton("+1 Bar", Modifier.weight(1f)) { nudge(barFrames) }
                        StepButton("+4 Bar", Modifier.weight(1f)) { nudge(4L * barFrames) }
                    }
                }

                val keyH = 38.dp
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        KeypadButton("7", Modifier.weight(1f).height(keyH)) { press("7") }
                        KeypadButton("8", Modifier.weight(1f).height(keyH)) { press("8") }
                        KeypadButton("9", Modifier.weight(1f).height(keyH)) { press("9") }
                        KeypadButton("⌫", Modifier.weight(1f).height(keyH), secondary = true) { press("BKSP") }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        KeypadButton("4", Modifier.weight(1f).height(keyH)) { press("4") }
                        KeypadButton("5", Modifier.weight(1f).height(keyH)) { press("5") }
                        KeypadButton("6", Modifier.weight(1f).height(keyH)) { press("6") }
                        KeypadButton("CLR", Modifier.weight(1f).height(keyH), secondary = true) { press("CLR") }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        KeypadButton("1", Modifier.weight(1f).height(keyH)) { press("1") }
                        KeypadButton("2", Modifier.weight(1f).height(keyH)) { press("2") }
                        KeypadButton("3", Modifier.weight(1f).height(keyH)) { press("3") }
                        KeypadButton(
                            if (modeTime) ":" else ".",
                            Modifier.weight(1f).height(keyH),
                            secondary = true,
                        ) { press(if (modeTime) ":" else ".") }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        KeypadButton("0", Modifier.weight(2f).height(keyH)) { press("0") }
                        KeypadButton(".", Modifier.weight(1f).height(keyH)) { press(".") }
                        KeypadButton("0:00", Modifier.weight(1f).height(keyH), secondary = true) {
                            text = formatInitial(0L, modeTime)
                            fresh = false
                        }
                    }
                }

                Row(Modifier.fillMaxWidth().padding(top = 2.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    AppButton("Cancel", onClick = onDismiss, modifier = Modifier.weight(1f), height = 34.dp)
                    AppButton(
                        "Seek",
                        onClick = {
                            parsedFrame?.let {
                                onSeek(it)
                                onDismiss()
                            }
                        },
                        enabled = valid,
                        filled = true,
                        accent = Colors.accent,
                        modifier = Modifier.weight(1.3f),
                        height = 34.dp,
                    )
                }
            }
        }
    }
}
