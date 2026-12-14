package org.paw.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

internal enum class KnobStyle {
    /** Concept C/B: Carved milled channel, sliding capsule bead, stepped dished satin-titanium cap, deep cast shadow. */
    SculptedIndustrial,
    /** Concept A: Knurled machined aluminum skirt, radial perimeter ticks, engraved pointer bar, recessed mounting well. */
    MachinedHardware,
}

/**
 * Elevated directional-lit industrial control deck (Concept C / A).
 * Uses top-left specular bevel + subtle multi-stop metallic gradient + bottom shadow edge.
 */
@Composable
internal fun IndustrialDeck(
    modifier: Modifier = Modifier,
    recessed: Boolean = false,
    showFasteners: Boolean = false,
    cornerRadius: Dp = 6.dp,
    contentPadding: PaddingValues = PaddingValues(10.dp),
    content: @Composable BoxScope.() -> Unit,
) {
    val dark = StudioTheme.dark
    val shape = RoundedCornerShape(cornerRadius)
    val bgTop = when {
        !dark -> if (recessed) Color(0xFFE1E7ED) else Color(0xFFF9FBFC)
        recessed -> Color(0xFF1A1E24)
        else -> Color(0xFF2B3039)
    }
    val bgBot = when {
        !dark -> if (recessed) Color(0xFFD6DDE5) else Color(0xFFE8EEF3)
        recessed -> Color(0xFF14171C)
        else -> Color(0xFF1E2229)
    }
    val borderTop = if (recessed) Color(0xCC07080B) else Colors.bevelTop
    val borderBot = if (recessed) Color(0x18FFFFFF) else Colors.bevelBot

    Box(
        modifier = modifier
            .then(if (!recessed) Modifier.shadow(if (dark) 6.dp else 2.dp, shape) else Modifier)
            .clip(shape)
            .background(Brush.verticalGradient(listOf(bgTop, bgBot)))
            .drawBehind {
                val r = cornerRadius.toPx()
                // Subtle top specular highlight & bottom edge
                drawLine(borderTop, Offset(r, 0.5f), Offset(size.width - r, 0.5f), 1.dp.toPx())
                drawLine(borderBot, Offset(r, size.height - 0.5f), Offset(size.width - r, size.height - 0.5f), 1.dp.toPx())
                if (recessed && dark) {
                    // Inner top shadow for physically recessed deck
                    drawRect(
                        Brush.verticalGradient(listOf(Color(0x66000000), Color.Transparent), 0f, 10.dp.toPx()),
                        size = Size(size.width, 10.dp.toPx()),
                    )
                }
                if (showFasteners && dark) {
                    val inset = 7.dp.toPx()
                    val rad = 3.2.dp.toPx()
                    val pts = listOf(Offset(inset, inset), Offset(size.width - inset, inset))
                    for (p in pts) {
                        drawCircle(Color(0xFF0B0D10), rad + 0.8f, p)
                        drawCircle(
                            Brush.linearGradient(
                                listOf(Color(0xFF4B515C), Color(0xFF1A1D23)),
                                Offset(p.x - rad, p.y - rad),
                                Offset(p.x + rad, p.y + rad),
                            ),
                            rad,
                            p,
                        )
                        drawLine(
                            Color(0xFF0B0D10),
                            Offset(p.x - rad * 0.55f, p.y - rad * 0.35f),
                            Offset(p.x + rad * 0.55f, p.y + rad * 0.35f),
                            1.dp.toPx(),
                        )
                    }
                }
            }
            .border(1.dp, if (recessed) Colors.line.copy(alpha = 0.7f) else Colors.lineHi.copy(alpha = 0.55f), shape)
            .padding(contentPadding),
        content = content,
    )
}

/**
 * Deeply recessed obsidian optical display bay (transfer curves, EQ plots, meters).
 */
@Composable
internal fun RecessedOpticalWell(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 6.dp,
    contentPadding: PaddingValues = PaddingValues(8.dp),
    content: @Composable BoxScope.() -> Unit,
) {
    val dark = StudioTheme.dark
    val shape = RoundedCornerShape(cornerRadius)
    val topCol = if (dark) Color(0xFF080A0D) else Color(0xFFC9D1DA)
    val botCol = if (dark) Color(0xFF0F1217) else Color(0xFFD8DFE7)

    Box(
        modifier = modifier
            .clip(shape)
            .background(Brush.verticalGradient(listOf(topCol, botCol)))
            .drawBehind {
                if (dark) {
                    drawRect(
                        Brush.verticalGradient(listOf(Color(0x99000000), Color.Transparent), 0f, 14.dp.toPx()),
                        size = Size(size.width, 14.dp.toPx()),
                    )
                    // Lower catchlight lip
                    drawLine(
                        Color(0x20FFFFFF),
                        Offset(cornerRadius.toPx(), size.height - 0.5f),
                        Offset(size.width - cornerRadius.toPx(), size.height - 0.5f),
                        1.dp.toPx(),
                    )
                }
            }
            .border(1.dp, if (dark) Color(0xFF060709) else Colors.line, shape)
            .padding(contentPadding),
        content = content,
    )
}

/**
 * Inset OLED-style numeric parameter readout box. Clickable for direct numeric entry.
 */
@Composable
internal fun InsetReadoutBox(
    text: String,
    modifier: Modifier = Modifier,
    accentColor: Color = Colors.text,
    onClick: (() -> Unit)? = null,
) {
    val dark = StudioTheme.dark
    val shape = RoundedCornerShape(3.dp)
    Box(
        modifier = modifier
            .clip(shape)
            .background(if (dark) Color(0xFF0B0D11) else Colors.well)
            .border(1.dp, if (dark) Color(0xFF2B3039) else Colors.line, shape)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 7.dp, vertical = 2.5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = MonoStyle.copy(
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = accentColor,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}

/**
 * Signature NôS Studio Modern Industrial rotary dial.
 * Features directional top-left lighting, soft cast shadow, milled recessed 270° channel,
 * perimeter calibration ticks, concave dished metallic cap, sliding bead or knurled skirt,
 * Shift-drag fine precision, mouse-wheel scroll, and double-click reset.
 */
@Composable
internal fun IndustrialDial(
    label: String,
    value: Float,
    diameter: Dp,
    onMove: (Float) -> Unit,
    onCommit: () -> Unit,
    reset: () -> Unit,
    accent: Color = Colors.accent,
    defaultFrac: Float? = null,
    style: KnobStyle = KnobStyle.SculptedIndustrial,
    showTicks: Boolean = true,
) {
    val density = LocalDensity.current
    val currentVal by rememberUpdatedState(value)
    val latestMove by rememberUpdatedState(onMove)
    val latestCommit by rememberUpdatedState(onCommit)
    val latestReset by rememberUpdatedState(reset)
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    var fineMode by remember { mutableStateOf(false) }

    val dark = StudioTheme.dark
    val grooveDark = if (dark) Color(0xFF090B0E) else Color(0xFFB7C0CB)
    val grooveCatch = if (dark) Color(0x16FFFFFF) else Color(0xAAFFFFFF)
    val tickMajor = if (dark) Color(0xFF9AA3B0) else Color(0xFF546170)
    val tickMinor = if (dark) Color(0xFF4F5662) else Color(0xFF8C97A4)
    val skirtTop = if (dark) Color(0xFF4B515C) else Color(0xFFFFFFFF)
    val skirtMid = if (dark) Color(0xFF292D35) else Color(0xFFE0E6EC)
    val skirtBot = if (dark) Color(0xFF15181E) else Color(0xFFB8C2CE)
    val capTop = if (dark) Color(0xFF3B404A) else Color(0xFFF8FAFC)
    val capBot = if (dark) Color(0xFF1E2229) else Color(0xFFD5DCE4)
    val dishCenter = if (dark) Color(0xFF333842) else Color(0xFFEFF3F7)
    val dishEdge = if (dark) Color(0xFF1A1D24) else Color(0xFFCCD5DF)
    val rimLight = if (hovered) accent.copy(alpha = 0.65f) else if (dark) Color(0x28FFFFFF) else Color(0xCCFFFFFF)

    Canvas(
        Modifier
            .size(diameter)
            .hoverable(interaction)
            .semantics {
                contentDescription = label
                progressBarRangeInfo = ProgressBarRangeInfo(value, 0f..1f)
                setProgress { latestMove(it.coerceIn(0f, 1f)); latestCommit(); true }
            }
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val ev = awaitPointerEvent(PointerEventPass.Initial)
                        fineMode = ev.keyboardModifiers.isShiftPressed
                        if (ev.type == PointerEventType.Scroll) {
                            val scrollY = ev.changes.firstOrNull()?.scrollDelta?.y ?: 0f
                            if (scrollY != 0f) {
                                val step = if (fineMode) 0.006f else 0.025f
                                val next = (currentVal - scrollY * step).coerceIn(0f, 1f)
                                latestMove(next)
                                latestCommit()
                                ev.changes.forEach { it.consume() }
                            }
                        }
                    }
                }
            }
            .pointerInput(Unit) {
                detectTapGestures(onDoubleTap = { latestReset() })
            }
            .pointerInput(density) {
                var pos = 0f
                detectVerticalDragGestures(
                    onDragStart = { pos = currentVal },
                    onDragEnd = { latestCommit() },
                    onDragCancel = { latestCommit() },
                ) { change, dy ->
                    change.consume()
                    val scale = if (fineMode) 0.2f else 1f
                    pos = (pos - (dy * scale) / (density.density * 150f)).coerceIn(0f, 1f)
                    latestMove(pos)
                }
            },
    ) {
        val r = size.minDimension / 2f
        val v = value.coerceIn(0f, 1f)
        fun polar(angleDeg: Float, radius: Float): Offset {
            val a = angleDeg * PI / 180.0
            return center + Offset(cos(a).toFloat(), sin(a).toFloat()) * radius
        }

        val trackR = r * (if (showTicks) 0.80f else 0.86f)
        val skirtR = r * 0.63f
        val capR = r * 0.49f
        val grooveW = maxOf(3.2.dp.toPx(), r * 0.125f)
        val activeW = maxOf(2.0.dp.toPx(), r * 0.072f)
        val arcSize = Size(trackR * 2f, trackR * 2f)
        val arcOrigin = center - Offset(trackR, trackR)

        // 1. Perimeter calibration tick marks
        if (showTicks) {
            val count = if (style == KnobStyle.MachinedHardware) 12 else 10
            for (i in 0..count) {
                val deg = 135f + (i.toFloat() / count) * 270f
                val major = (i == 0 || i == count || i == count / 2 || (count == 12 && i % 3 == 0))
                val r1 = trackR + grooveW * 0.58f
                val r2 = r1 + (if (major) r * 0.105f else r * 0.068f)
                drawLine(
                    color = if (major) tickMajor else tickMinor,
                    start = polar(deg, r1),
                    end = polar(deg, r2),
                    strokeWidth = if (major) 1.15.dp.toPx() else 0.85.dp.toPx(),
                    cap = StrokeCap.Round,
                )
            }
        }

        // 2. Default-value detent notch
        defaultFrac?.let { df ->
            val da = 135f + 270f * df.coerceIn(0f, 1f)
            drawLine(
                accent.copy(alpha = 0.7f),
                polar(da, trackR - grooveW * 0.55f),
                polar(da, trackR + grooveW * 0.65f),
                1.3.dp.toPx(),
                StrokeCap.Round,
            )
        }

        // 3. Physically milled recessed 270° groove + lower catchlight rim
        drawArc(
            grooveCatch,
            135f,
            270f,
            false,
            arcOrigin + Offset(0.5.dp.toPx(), 1.dp.toPx()),
            arcSize,
            style = Stroke(grooveW, cap = StrokeCap.Round),
        )
        drawArc(
            grooveDark,
            135f,
            270f,
            false,
            arcOrigin,
            arcSize,
            style = Stroke(grooveW, cap = StrokeCap.Round),
        )

        // 4. Illuminated precision value arc inside the milled channel
        if (v > 0.004f) {
            drawArc(
                accent,
                135f,
                270f * v,
                false,
                arcOrigin,
                arcSize,
                style = Stroke(activeW, cap = StrokeCap.Round),
            )
        }

        // 5. Directional cast shadow beneath the raised machined cylinder (fast radial gradient, zero blur alloc)
        if (dark) {
            val shadowCenter = center + Offset(r * 0.10f, r * 0.17f)
            drawCircle(
                Brush.radialGradient(
                    colors = listOf(Color(0xB8000000), Color(0x55000000), Color.Transparent),
                    center = shadowCenter,
                    radius = skirtR * 1.32f,
                ),
                radius = skirtR * 1.32f,
                center = shadowCenter,
            )
        }

        // 6. Recessed mounting collar well
        drawCircle(grooveDark, skirtR + 1.6.dp.toPx())

        // 7. Outer machined metallic skirt
        drawCircle(
            Brush.linearGradient(
                colors = listOf(skirtTop, skirtMid, skirtBot),
                start = center - Offset(skirtR, skirtR),
                end = center + Offset(skirtR, skirtR),
            ),
            radius = skirtR,
        )

        // Optional knurl notches for MachinedHardware style (Concept A)
        if (style == KnobStyle.MachinedHardware) {
            for (k in 0 until 24) {
                val deg = k * 15f
                drawLine(
                    Color(0x1CFFFFFF),
                    polar(deg, skirtR - 2.2.dp.toPx()),
                    polar(deg, skirtR - 0.3.dp.toPx()),
                    0.9.dp.toPx(),
                )
            }
        }

        // Outer specular bevel ring
        drawCircle(rimLight, skirtR, style = Stroke(1.dp.toPx()))

        // 8. Stepped inner cap & subtly concave dished center
        drawCircle(
            Brush.linearGradient(
                colors = listOf(capTop, capBot),
                start = center - Offset(capR, capR),
                end = center + Offset(capR, capR),
            ),
            radius = capR,
        )
        drawCircle(Color(0x55000000), capR, style = Stroke(0.9.dp.toPx()))
        drawCircle(
            Brush.radialGradient(
                colors = listOf(dishCenter, dishEdge),
                center = center + Offset(capR * 0.25f, capR * 0.28f),
                radius = capR * 1.1f,
            ),
            radius = capR * 0.84f,
        )

        // 9. Carved high-contrast pointer bar
        val angle = 135f + 270f * v
        val pStart = polar(angle, capR * 0.28f)
        val pEnd = polar(angle, skirtR - 2.2.dp.toPx())
        drawLine(Color(0xCC090B0E), pStart, pEnd, maxOf(3.2.dp.toPx(), r * 0.105f), StrokeCap.Round)
        val pointerCol = if (!dark || style == KnobStyle.MachinedHardware) accent else Color(0xFFE7ECF2)
        drawLine(pointerCol, pStart, pEnd, maxOf(1.7.dp.toPx(), r * 0.056f), StrokeCap.Round)

        // 10. Sculpted sliding capsule bead riding inside milled channel (Concept B/C)
        if (style == KnobStyle.SculptedIndustrial) {
            val beadPos = polar(angle, trackR)
            val beadR = maxOf(2.8.dp.toPx(), r * 0.088f)
            drawCircle(Color(0xFF0A0C0F), beadR + 1.dp.toPx(), beadPos)
            drawCircle(Color(0xFFDCE3EC), beadR, beadPos)
            drawCircle(accent, beadR * 0.42f, beadPos)
        }
    }
}

/**
 * Hardware-inspired machined horizontal fader riding inside a milled recessed track.
 * Never looks like a flat loading/progress bar. Supports drag, Shift-fine, and double-click reset.
 */
@Composable
internal fun MilledHorizontalFader(
    value: Float,
    onMove: (Float) -> Unit,
    onCommit: () -> Unit,
    reset: () -> Unit,
    modifier: Modifier = Modifier,
    labelLeft: String = "DRY",
    labelRight: String = "WET",
    valueText: String? = null,
    accent: Color = Colors.accent,
) {
    val currentVal by rememberUpdatedState(value.coerceIn(0f, 1f))
    val latestMove by rememberUpdatedState(onMove)
    val latestCommit by rememberUpdatedState(onCommit)
    val latestReset by rememberUpdatedState(reset)
    val dark = StudioTheme.dark

    Row(
        modifier = modifier.height(26.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (labelLeft.isNotEmpty()) {
            Text(labelLeft, style = LabelStyle.copy(fontSize = 9.sp, color = Colors.muted))
        }
        BoxWithConstraints(
            Modifier
                .weight(1f)
                .fillMaxHeight()
                .pointerInput(Unit) {
                    detectTapGestures(onDoubleTap = { latestReset() })
                }
                .pointerInput(Unit) {
                    detectHorizontalDragGestures(
                        onDragEnd = { latestCommit() },
                        onDragCancel = { latestCommit() },
                    ) { change, _ ->
                        change.consume()
                        val w = size.width.toFloat().coerceAtLeast(1f)
                        latestMove((change.position.x / w).coerceIn(0f, 1f))
                    }
                },
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val v = currentVal
                val pad = 11.dp.toPx()
                val usable = (size.width - pad * 2f).coerceAtLeast(1f)
                val cy = size.height * 0.56f
                val grooveH = 6.dp.toPx()
                val grooveR = CornerRadius(3.dp.toPx(), 3.dp.toPx())

                // Scale ticks above the milled track
                for (i in 0..8) {
                    val tx = pad + (i / 8f) * usable
                    val major = i % 4 == 0
                    drawLine(
                        if (dark) Color(if (major) 0x38FFFFFF else 0x1EFFFFFF) else Colors.line,
                        Offset(tx, 1.dp.toPx()),
                        Offset(tx, if (major) 5.dp.toPx() else 4.dp.toPx()),
                        1.dp.toPx(),
                    )
                }

                // Recessed milled track + bottom catchlight
                drawRoundRect(
                    color = if (dark) Color(0x18FFFFFF) else Color.White,
                    topLeft = Offset(pad, cy - grooveH / 2f + 1.dp.toPx()),
                    size = Size(usable, grooveH),
                    cornerRadius = grooveR,
                )
                drawRoundRect(
                    color = if (dark) Color(0xFF090B0E) else Colors.well,
                    topLeft = Offset(pad, cy - grooveH / 2f),
                    size = Size(usable, grooveH),
                    cornerRadius = grooveR,
                )

                // Active fill inside track
                if (v > 0.005f) {
                    drawRoundRect(
                        brush = Brush.horizontalGradient(
                            listOf(accent.copy(alpha = 0.25f), accent),
                            startX = pad,
                            endX = pad + usable * v,
                        ),
                        topLeft = Offset(pad, cy - grooveH / 2f + 1.dp.toPx()),
                        size = Size((usable * v).coerceAtLeast(2f), grooveH - 2.dp.toPx()),
                        cornerRadius = CornerRadius(2.dp.toPx(), 2.dp.toPx()),
                    )
                }

                // Sculpted machined aluminum fader cap
                val capW = 22.dp.toPx()
                val capH = 14.dp.toPx()
                val capX = pad + usable * v - capW / 2f
                val capY = cy - capH / 2f
                val capR = CornerRadius(3.dp.toPx(), 3.dp.toPx())

                if (dark) {
                    drawRoundRect(
                        color = Color(0x99000000),
                        topLeft = Offset(capX + 1.dp.toPx(), capY + 2.5.dp.toPx()),
                        size = Size(capW, capH),
                        cornerRadius = capR,
                    )
                }
                drawRoundRect(
                    brush = Brush.verticalGradient(
                        if (dark) listOf(Color(0xFF5A616D), Color(0xFF333841), Color(0xFF1F232A))
                        else listOf(Color.White, Color(0xFFD5DCE4)),
                        startY = capY,
                        endY = capY + capH,
                    ),
                    topLeft = Offset(capX, capY),
                    size = Size(capW, capH),
                    cornerRadius = capR,
                )
                drawRoundRect(
                    color = if (dark) Color(0x38FFFFFF) else Colors.lineHi,
                    topLeft = Offset(capX, capY),
                    size = Size(capW, capH),
                    cornerRadius = capR,
                    style = Stroke(1.dp.toPx()),
                )
                // Center grip ribs + accent index
                val midX = capX + capW / 2f
                drawLine(Color(0x88000000), Offset(midX - 3.dp.toPx(), capY + 3.dp.toPx()), Offset(midX - 3.dp.toPx(), capY + capH - 3.dp.toPx()), 1.dp.toPx())
                drawLine(accent, Offset(midX, capY + 2.5.dp.toPx()), Offset(midX, capY + capH - 2.5.dp.toPx()), 1.8.dp.toPx(), StrokeCap.Round)
                drawLine(Color(0x88000000), Offset(midX + 3.dp.toPx(), capY + 3.dp.toPx()), Offset(midX + 3.dp.toPx(), capY + capH - 3.dp.toPx()), 1.dp.toPx())
            }
        }
        if (labelRight.isNotEmpty()) {
            Text(labelRight, style = LabelStyle.copy(fontSize = 9.sp, color = Colors.muted))
        }
        if (valueText != null) {
            InsetReadoutBox(valueText, Modifier.widthIn(min = 44.dp))
        }
    }
}

/**
 * Concept A-style segmented hardware LED bargraph (for Gain Reduction or Output Level).
 * Represents only actual live DSP values passed in (zero simulated telemetry).
 */
@Composable
internal fun SegmentedLedBar(
    fraction: Float,
    modifier: Modifier = Modifier,
    segments: Int = 20,
    horizontal: Boolean = true,
    isGainReduction: Boolean = false,
) {
    val frac = fraction.coerceIn(0f, 1f)
    val dark = StudioTheme.dark
    val unlit = if (dark) Color(0xFF171A20) else Color(0xFFC4CCD6)
    Canvas(
        modifier
            .clip(RoundedCornerShape(3.dp))
            .background(if (dark) Color(0xFF07090B) else Colors.well)
            .border(1.dp, if (dark) Color(0xFF1E222A) else Colors.line, RoundedCornerShape(3.dp))
            .padding(3.dp),
    ) {
        val gap = 2.dp.toPx()
        val litCount = (frac * segments).toInt()
        if (horizontal) {
            val segW = ((size.width - gap * (segments - 1)) / segments).coerceAtLeast(1f)
            for (i in 0 until segments) {
                val ratio = i.toFloat() / segments
                val col = when {
                    i >= litCount -> unlit
                    isGainReduction && ratio < 0.35f -> Color(0xFFD4A662)
                    isGainReduction && ratio < 0.70f -> Color(0xFFCE8753)
                    isGainReduction -> Color(0xFFC45B5F)
                    ratio < 0.72f -> Color(0xFF7AA38B)
                    ratio < 0.90f -> Color(0xFFD4A662)
                    else -> Color(0xFFC45B5F)
                }
                drawRoundRect(
                    color = col,
                    topLeft = Offset(i * (segW + gap), 0f),
                    size = Size(segW, size.height),
                    cornerRadius = CornerRadius(1.2.dp.toPx(), 1.2.dp.toPx()),
                )
            }
        } else {
            val segH = ((size.height - gap * (segments - 1)) / segments).coerceAtLeast(1f)
            for (i in 0 until segments) {
                // For GR, fills top-down; for level, fills bottom-up
                val active = if (isGainReduction) i < litCount else (segments - 1 - i) < litCount
                val ratio = if (isGainReduction) i.toFloat() / segments else (segments - 1 - i).toFloat() / segments
                val col = when {
                    !active -> unlit
                    isGainReduction && ratio < 0.35f -> Color(0xFFD4A662)
                    isGainReduction && ratio < 0.70f -> Color(0xFFCE8753)
                    isGainReduction -> Color(0xFFC45B5F)
                    ratio < 0.72f -> Color(0xFF7AA38B)
                    ratio < 0.90f -> Color(0xFFD4A662)
                    else -> Color(0xFFC45B5F)
                }
                drawRoundRect(
                    color = col,
                    topLeft = Offset(0f, i * (segH + gap)),
                    size = Size(size.width, segH),
                    cornerRadius = CornerRadius(1.2.dp.toPx(), 1.2.dp.toPx()),
                )
            }
        }
    }
}
