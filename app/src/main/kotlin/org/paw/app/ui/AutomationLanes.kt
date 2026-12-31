package org.paw.app.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import kotlin.math.*
import org.paw.app.AutoRecordMode
import org.paw.app.SongController
import org.paw.app.TUNE
import org.paw.app.model.*

/**
 * Single authoritative layout metrics shared across lane drawing, total lane height,
 * TracksView vertical prefix offsets, and pointer/touch coordinate mapping.
 * Keeping every consumer derived from these constants prevents label, curve, and
 * header overlap or vertical offset drift.
 */
internal object AutomationLayoutMetrics {
    const val ACTIVE_HEADER_DP = 30
    const val EXTRA_HEADER_DP = 26
    const val ENVELOPE_HEIGHT_DP = 88
    const val BORDER_TOTAL_DP = 2
    const val CANVAS_VPAD_DP = 8f

    const val ACTIVE_LANE_DP = ACTIVE_HEADER_DP + ENVELOPE_HEIGHT_DP + BORDER_TOTAL_DP   // 120 dp
    const val EXTRA_LANE_DP = EXTRA_HEADER_DP + ENVELOPE_HEIGHT_DP + BORDER_TOTAL_DP     // 116 dp

    fun totalHeightDp(
        isOpen: Boolean,
        extraExpanded: Boolean,
        extraLaneCount: Int,
    ): Int {
        if (!isOpen) return 0
        val extras = if (extraExpanded) extraLaneCount.coerceAtLeast(0) * EXTRA_LANE_DP else 0
        return ACTIVE_LANE_DP + extras
    }

    /** Maps normalized value [0..1] to canvas Y in px using shared padding. */
    fun valueToY(norm: Float, canvasHeightPx: Float, padPx: Float): Float {
        val plotH = (canvasHeightPx - 2f * padPx).coerceAtLeast(1f)
        return padPx + (1f - norm.coerceIn(0f, 1f)) * plotH
    }

    /** Maps canvas Y in px back to normalized value [0..1] using the exact inverse. */
    fun yToNorm(yPx: Float, canvasHeightPx: Float, padPx: Float): Float {
        val plotH = (canvasHeightPx - 2f * padPx).coerceAtLeast(1f)
        return (1f - (yPx - padPx) / plotH).coerceIn(0f, 1f)
    }
}

private data class Target(
    val key: AutoLane,
    val name: String,
    val shortName: String,
    val group: String,
    val base: Float,
    val spec: PluginPort,
) {
    val unit = splitPortName(spec.name).second
    fun display(v: Float) = when (key.kind) {
        AUTO_GAIN -> if (v <= 0) -96f else 20f * log10(v)
        AUTO_PAN, AUTO_FX_WET -> v * 100
        else -> v
    }
    fun parse(raw: String): Float? {
        val n = raw.replace(',', '.').toFloatOrNull()?.takeIf { it.isFinite() } ?: return null
        val v = when (key.kind) {
            AUTO_GAIN -> if (n <= -96f) 0f else 10f.pow(n / 20)
            AUTO_PAN, AUTO_FX_WET -> n / 100
            else -> n
        }
        return v.takeIf { it in spec.min..spec.max }
    }
    fun norm(v: Float) = if (key.kind == AUTO_GAIN) ((display(v) + 60f) / 72.0412f).coerceIn(0f, 1f)
        else portToPos(spec, v)
    fun value(y: Float): Float {
        val x = y.coerceIn(0f, 1f)
        return if (key.kind != AUTO_GAIN) posToPort(spec, x)
            else if (x == 0f) 0f else 10f.pow((72.0412f * x - 60f) / 20f).coerceAtMost(4f)
    }
}

private fun targets(track: Track, catalog: List<PluginInfo>): List<Target> = buildList {
    fun port(name: String, lo: Float, hi: Float) = PluginPort(name, 0f, lo, hi, false, false, false)
    val prefix = if (track.id == MASTER_TRACK_ID) "Master " else ""
    val trackGroup = if (track.id == MASTER_TRACK_ID) "Master Controls" else "Track Controls"
    add(Target(AutoLane(AUTO_GAIN), prefix + "Volume", "Volume", trackGroup, track.gain, port("Volume (dB)", 0f, 4f)))
    add(Target(AutoLane(AUTO_PAN), prefix + "Pan", "Pan", trackGroup, track.pan, port("Pan (%)", -1f, 1f)))
    track.effects.forEachIndexed { i, fx ->
        val info = catalog.find { it.id == fx.pluginId } ?: return@forEachIndexed
        if (info.id == TUNE) return@forEachIndexed
        val fxTitle = "${i + 1} · ${effectName(info.name)}"
        add(Target(AutoLane(AUTO_FX_WET, i), "$fxTitle · Wet", "${effectName(info.name)} Wet", fxTitle, fx.mix, port("Wet (%)", 0f, 1f)))
        info.ports.forEachIndexed { p, param ->
            val band = if (info.id == "builtin:nos_eq7") "B${p / 5 + 1} " else ""
            if (param.canAutomate() && p in fx.values.indices) {
                val pName = band + param.name
                add(Target(AutoLane(AUTO_FX_PARAM, i, p), "$fxTitle · $pName", "${effectName(info.name)} $pName", fxTitle, fx.values[p], param))
            }
        }
    }
}

internal fun PluginPort.canAutomate() = !toggled && !integer && max > min && min.isFinite() && max.isFinite()
internal val LocalAutomationUi = staticCompositionLocalOf<SongUi?> { null }
internal data class LaneKey(val id: Int, val kind: Int, val slot: Int, val port: Int)
internal fun AutoLane.key(id: Int) = LaneKey(id, kind, slot, port)
internal fun LaneKey.toEmptyLane() = AutoLane(kind, slot, port)
internal data class AutoCopy(val spec: PluginPort, val length: Long, val points: List<AutoPoint>)

/**
 * Selects the active automation parameter for [track] without writing, erasing, or
 * disabling any automation data. Defaults to Volume and remembers the last selected
 * parameter per track.
 */
internal fun SongUi.activeAutoKey(track: Track): LaneKey {
    val remembered = activeAutoTarget[track.id]
    if (remembered != null) return remembered
    val scrolled = scrollLane?.takeIf { it.id == track.id }
    if (scrolled != null) return scrolled
    return AutoLane(AUTO_GAIN).key(track.id)
}

/**
 * Opens the single automation lane for [id] focused on [lane] without creating or
 * mutating any automation points until the user actually edits the curve.
 */
internal fun SongUi.reveal(c: SongController, id: Int, lane: AutoLane) {
    val k = lane.key(id)
    openLanes += id
    activeAutoTarget = activeAutoTarget + (id to k)
    hidden -= k
    collapsed -= k
    mode = SongMode.Tracks
    close()
    scrollLane = k
    c.selectedTrack = id
    c.selectedClip = null
}

/**
 * Extra automated lanes on [track] other than its currently active editable target.
 * These remain collapsed unless explicitly expanded, while continuing to play in audio.
 */
internal fun SongUi.extraAutoLanes(track: Track): List<AutoLane> {
    val active = activeAutoKey(track)
    return track.automation.filterNot { it.key(track.id) == active }
}

@Composable
internal fun AutomationSwitch(c: SongController, ui: SongUi, track: Track) {
    val open = track.id in ui.openLanes
    val master = track.id == MASTER_TRACK_ID
    val recMode = c.autoMode(track.id)
    val writing = recMode != AutoRecordMode.Read
    val bg = when {
        recMode == AutoRecordMode.Write -> Colors.red
        recMode == AutoRecordMode.Touch -> Colors.warn
        open -> productionInk
        else -> Colors.well
    }
    val fg = when {
        writing || open -> Colors.raised
        track.automation.isEmpty() -> Colors.dim
        else -> productionInk
    }
    val label = when {
        recMode == AutoRecordMode.Write -> if (master) "M·W" else "Auto·W"
        recMode == AutoRecordMode.Touch -> if (master) "M·T" else "Auto·T"
        else -> if (master) "M·Auto" else "Auto"
    }
    Box(
        Modifier
            .widthIn(min = if (master) 44.dp else 40.dp)
            .height(24.dp)
            .background(bg, RoundedCornerShape(Dimens.corner))
            .border(1.dp, if (writing || open) bg else Colors.line, RoundedCornerShape(Dimens.corner))
            .clickable {
                if (open) {
                    ui.openLanes -= track.id
                } else {
                    // Open ONE editable lane immediately (default Volume, or remembered param)
                    // without forcing a modal sheet or creating empty automation data.
                    val k = ui.activeAutoKey(track)
                    ui.activeAutoTarget = ui.activeAutoTarget + (track.id to k)
                    ui.openLanes += track.id
                    ui.scrollLane = k
                    c.selectedTrack = track.id
                }
            }
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = MonoStyle.copy(fontSize = 10.sp, color = fg), maxLines = 1)
    }
}

internal fun SongUi.autoHeight(t: Track): Dp {
    val isOpen = t.id in openLanes
    val extraCount = if (isOpen) extraAutoLanes(t).size else 0
    return AutomationLayoutMetrics.totalHeightDp(
        isOpen = isOpen,
        extraExpanded = t.id in expandedExtraLanes,
        extraLaneCount = extraCount,
    ).dp
}

@Composable
internal fun Lanes(c: SongController, ui: SongUi, t: Track, tl: TimelineState, header: Dp) {
    if (t.id !in ui.openLanes) return
    val list = remember(t, c.catalog) { targets(t, c.catalog) }
    val activeKey = ui.activeAutoKey(t)
    val activeTarget = list.find { it.key.key(t.id) == activeKey }
        ?: list.firstOrNull()
        ?: return
    val resolvedKey = activeTarget.key.key(t.id)
    val storedLane = t.automation.find { it.sameTarget(activeTarget.key) }
    val activeLane = storedLane ?: activeTarget.key
    val extras = remember(t.automation, resolvedKey) {
        t.automation.filterNot { it.key(t.id) == resolvedKey }
    }
    val extraExpanded = t.id in ui.expandedExtraLanes

    if (ui.pickLane == t.id) {
        ParameterPickerSheet(
            track = t,
            targets = list,
            activeKey = resolvedKey,
            onDismiss = { ui.pickLane = null },
            onSelect = { chosen ->
                ui.pickLane = null
                // Switching targets never writes, erases, or disables automation.
                ui.activeAutoTarget = ui.activeAutoTarget + (t.id to chosen.key.key(t.id))
            },
        )
    }

    // Primary single editable lane (compact header + clean curve area)
    key(resolvedKey) {
        ActiveAutomationLane(
            c = c,
            ui = ui,
            track = t,
            tl = tl,
            header = header,
            id = resolvedKey,
            lane = activeLane,
            hasStoredLane = storedLane != null,
            target = activeTarget,
            extraCount = extras.size,
            extraExpanded = extraExpanded,
            isPrimary = true,
        )
    }

    // Optional extra automated lanes, only shown when explicitly expanded.
    // Hidden lanes remain active and continue playing through the engine.
    if (extraExpanded) {
        for (extraLane in extras) {
            val extraId = extraLane.key(t.id)
            val extraTarget = list.find { it.key.sameTarget(extraLane) } ?: continue
            key(extraId) {
                ActiveAutomationLane(
                    c = c,
                    ui = ui,
                    track = t,
                    tl = tl,
                    header = header,
                    id = extraId,
                    lane = extraLane,
                    hasStoredLane = true,
                    target = extraTarget,
                    extraCount = 0,
                    extraExpanded = false,
                    isPrimary = false,
                )
            }
        }
    }
}

@Composable
private fun ParameterPickerSheet(
    track: Track,
    targets: List<Target>,
    activeKey: LaneKey,
    onDismiss: () -> Unit,
    onSelect: (Target) -> Unit,
) {
    var search by remember { mutableStateOf("") }
    val filtered = remember(targets, search) {
        if (search.isBlank()) targets
        else targets.filter { it.name.contains(search, ignoreCase = true) || it.group.contains(search, ignoreCase = true) }
    }
    val grouped = remember(filtered) { filtered.groupBy { it.group } }

    StudioSheet("${track.name} · Automation Parameter", onDismiss) {
        StudioInput("Search Volume, Pan, or FX parameter…", search) { search = it }
        if (grouped.isEmpty()) {
            Text("No matching parameters", style = DimStyle, modifier = Modifier.padding(vertical = 8.dp))
        } else {
            grouped.forEach { (groupName, items) ->
                Text(
                    groupName.uppercase(),
                    style = LabelStyle.copy(fontSize = 9.5.sp, color = Colors.dim, fontWeight = FontWeight.SemiBold),
                    modifier = Modifier.padding(top = 8.dp, bottom = 3.dp),
                )
                items.forEach { target ->
                    val k = target.key.key(track.id)
                    val isCurrent = k == activeKey
                    val automated = track.automation.any { it.sameTarget(target.key) && it.points.isNotEmpty() }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(3.dp))
                            .background(if (isCurrent) Colors.accentFill else Colors.well)
                            .border(1.dp, if (isCurrent) Colors.accent else Colors.line, RoundedCornerShape(3.dp))
                            .clickable { onSelect(target) }
                            .padding(horizontal = 8.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            target.shortName,
                            style = MonoStyle.copy(
                                fontSize = 11.5.sp,
                                color = if (isCurrent || automated) productionInk else Colors.text,
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (automated) {
                            Text("● Active", style = MonoStyle.copy(fontSize = 9.5.sp, color = Colors.accent))
                        }
                    }
                    Spacer(Modifier.height(3.dp))
                }
            }
        }
    }
}

@Composable
private fun ActiveAutomationLane(
    c: SongController,
    ui: SongUi,
    track: Track,
    tl: TimelineState,
    header: Dp,
    id: LaneKey,
    lane: AutoLane,
    hasStoredLane: Boolean,
    target: Target,
    extraCount: Int,
    extraExpanded: Boolean,
    isPrimary: Boolean,
) {
    val sr = c.song.sampleRate
    val recMode = c.autoMode(track.id)
    var selection by remember(id) { mutableStateOf<LongRange?>(null) }
    var draft by remember(lane) { mutableStateOf<AutoLane?>(null) }
    var selecting by remember(id) { mutableStateOf(false) }
    var drawing by remember(id) { mutableStateOf(false) }
    var edit by remember(id) { mutableStateOf(false) }
    var numericEdit by remember(id) { mutableStateOf(false) }
    var overflowOpen by remember(id) { mutableStateOf(false) }
    var mode by remember(id) { mutableStateOf(Curve.Linear) }

    val range = selection
    val selected = lane.points.filter { range != null && it.frame in range }
    val keys = selected.map { it.frame }.toSet()
    val one = selected.singleOrNull()
    val shown = draft ?: lane
    val cursor = c.playheadFrame
    val v = (if (draft == null) one?.value else null) ?: shown.evaluate(cursor) ?: target.base
    fun write(next: AutoLane?) { c.writeLane(id.id, lane, next) }
    fun frame(x: Float) = c.song.snapFrame(tl.frameAt(x).coerceAtLeast(0), ui.snap)
    fun rawFrame(x: Float) = tl.frameAt(x).coerceAtLeast(0L)
    fun fraction(value: Float) = target.norm(value)
    val isRange = range != null && range.last > range.first
    val simplifyTol = when (id.kind) {
        AUTO_GAIN -> 0.015f
        AUTO_PAN -> 0.015f
        AUTO_FX_WET -> 0.01f
        else -> ((target.spec.max - target.spec.min) * 0.008f).coerceAtLeast(1e-4f)
    }

    val totalDp = if (isPrimary) AutomationLayoutMetrics.ACTIVE_LANE_DP else AutomationLayoutMetrics.EXTRA_LANE_DP
    val headerDp = if (isPrimary) AutomationLayoutMetrics.ACTIVE_HEADER_DP else AutomationLayoutMetrics.EXTRA_HEADER_DP
    val envDp = AutomationLayoutMetrics.ENVELOPE_HEIGHT_DP

    Column(
        Modifier
            .fillMaxWidth()
            .height(totalDp.dp)
            .background(Colors.panel)
            .border(1.dp, Colors.line),
    ) {
        // Compact single-row header: track, parameter picker, mode, draw/range, overflow ⋯, close
        Row(
            Modifier
                .fillMaxWidth()
                .height(headerDp.dp)
                .background(Colors.surface)
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            if (isPrimary) {
                // Parameter picker pill (track · parameter ▾)
                Row(
                    Modifier
                        .height(22.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(Colors.well)
                        .border(1.dp, Colors.lineHi, RoundedCornerShape(3.dp))
                        .clickable { ui.pickLane = track.id }
                        .padding(horizontal = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        "${track.name} · ${target.shortName} ▾",
                        style = MonoStyle.copy(fontSize = 10.5.sp, color = productionInk, fontWeight = FontWeight.Medium),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                // Compact READ / TOUCH / WRITE mode selector
                Row(
                    Modifier
                        .height(22.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(Colors.well)
                        .border(1.dp, Colors.line, RoundedCornerShape(3.dp)),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    listOf(
                        AutoRecordMode.Read to "R",
                        AutoRecordMode.Touch to "T",
                        AutoRecordMode.Write to "W",
                    ).forEach { (m, shortLabel) ->
                        val active = recMode == m
                        val chipBg = when {
                            !active -> Colors.well
                            m == AutoRecordMode.Write -> Colors.red
                            m == AutoRecordMode.Touch -> Colors.warn
                            else -> Colors.accent
                        }
                        Box(
                            Modifier
                                .height(22.dp)
                                .background(chipBg)
                                .clickable(onClickLabel = "Automation mode ${m.name}") { c.setAutoMode(track.id, m) }
                                .padding(horizontal = 6.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                if (active) m.name.uppercase() else shortLabel,
                                style = MonoStyle.copy(
                                    fontSize = 9.5.sp,
                                    color = if (active) Colors.bg else Colors.dim,
                                    fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                                ),
                            )
                        }
                    }
                }
            } else {
                Text(
                    target.shortName,
                    style = MonoStyle.copy(fontSize = 10.5.sp, color = productionInk),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            // Draw & Range direct tools
            KeyCap("Draw", drawing) { drawing = !drawing; if (drawing) selecting = false }
            KeyCap("Range", selecting) { selecting = !selecting; if (selecting) drawing = false; selection = null }

            if (lane.bypass && hasStoredLane) {
                Text("BYPASSED", style = MonoStyle.copy(fontSize = 9.sp, color = Colors.warn))
            }

            if (isPrimary && extraCount > 0) {
                KeyCap(if (extraExpanded) "−$extraCount" else "+$extraCount", extraExpanded) {
                    if (extraExpanded) ui.expandedExtraLanes -= track.id
                    else ui.expandedExtraLanes += track.id
                }
            }

            // Overflow menu (⋯) for infrequent lane actions
            Box {
                KeyCap("⋯", overflowOpen) { overflowOpen = true }
                DropdownMenu(
                    expanded = overflowOpen,
                    onDismissRequest = { overflowOpen = false },
                    modifier = Modifier.background(Colors.surface),
                ) {
                    DropdownMenuItem(
                        text = { Text("Curve: ${mode.name} (tap to cycle)", style = BodyStyle.copy(fontSize = 12.sp)) },
                        onClick = {
                            mode = Curve.entries[(mode.ordinal + 1) % Curve.entries.size]
                            if (keys.isNotEmpty()) {
                                write(lane.copy(points = lane.points.map {
                                    if (it.frame in keys) it.copy(curve = mode, phaseFrom = 0.0, phaseUntil = 1.0) else it
                                }))
                            }
                            overflowOpen = false
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Quick Fade In", style = BodyStyle.copy(fontSize = 12.sp)) },
                        onClick = {
                            val s = range?.first ?: cursor
                            val e = if (isRange && range != null) range.last else s + sr * 2L
                            val fromV = if (id.kind == AUTO_GAIN) 0f else target.spec.min
                            val toV = if (id.kind == AUTO_GAIN) target.base.coerceAtLeast(0.25f) else target.base
                            write(lane.applyFade(s, e, fromV, toV, target.base, Curve.Smooth))
                            selection = s..e
                            overflowOpen = false
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Quick Fade Out", style = BodyStyle.copy(fontSize = 12.sp)) },
                        onClick = {
                            val s = range?.first ?: cursor
                            val e = if (isRange && range != null) range.last else s + sr * 2L
                            val fromV = lane.evaluate(s) ?: target.base
                            val toV = if (id.kind == AUTO_GAIN) 0f else target.spec.min
                            write(lane.applyFade(s, e, fromV, toV, target.base, Curve.Smooth))
                            selection = s..e
                            overflowOpen = false
                        },
                    )
                    if (c.song.loopEnd > c.song.loopStart) {
                        DropdownMenuItem(
                            text = { Text("Select Loop Range", style = BodyStyle.copy(fontSize = 12.sp)) },
                            onClick = {
                                selection = c.song.loopStart..c.song.loopEnd
                                overflowOpen = false
                            },
                        )
                    }
                    if (range != null) {
                        DropdownMenuItem(
                            text = { Text("Copy Selection", style = BodyStyle.copy(fontSize = 12.sp)) },
                            onClick = {
                                val a = range.first
                                val b = range.last
                                ui.autoCopy = AutoCopy(target.spec, b - a + 1, lane.region(a, b, target.base))
                                overflowOpen = false
                            },
                        )
                    }
                    val copied = ui.autoCopy
                    if (copied?.spec == target.spec) {
                        DropdownMenuItem(
                            text = { Text("Paste at Playhead", style = BodyStyle.copy(fontSize = 12.sp)) },
                            onClick = {
                                val a = c.song.snapFrame(cursor, ui.snap)
                                val shifted = copied.points.map { p -> p.copy(frame = a + p.frame) }
                                write(if (copied.length == 1L) lane.insert(shifted) else lane.punch(a, a + copied.length, target.base, shifted))
                                selection = a..(a + copied.length - 1)
                                overflowOpen = false
                            },
                        )
                    }
                    if (isRange && range != null) {
                        DropdownMenuItem(
                            text = { Text("Clear Range to Baseline", style = BodyStyle.copy(fontSize = 12.sp)) },
                            onClick = {
                                write(lane.punch(range.first, range.last, target.base, listOf(AutoPoint(range.first, target.base, Curve.Hold))))
                                overflowOpen = false
                            },
                        )
                    }
                    if (hasStoredLane) {
                        DropdownMenuItem(
                            text = { Text(if (lane.bypass) "Enable Lane" else "Bypass Lane", style = BodyStyle.copy(fontSize = 12.sp)) },
                            onClick = {
                                write(lane.copy(bypass = !lane.bypass))
                                overflowOpen = false
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Reset Points", style = BodyStyle.copy(fontSize = 12.sp)) },
                            onClick = {
                                write(lane.copy(points = emptyList()))
                                selection = null
                                overflowOpen = false
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Remove Lane", style = BodyStyle.copy(fontSize = 12.sp, color = Colors.red)) },
                            onClick = {
                                write(null)
                                selection = null
                                overflowOpen = false
                            },
                        )
                    }
                    if (isPrimary) {
                        DropdownMenuItem(
                            text = { Text(if (ui.showAutoOverlay) "✓ Waveform Overlay" else "Waveform Overlay", style = BodyStyle.copy(fontSize = 12.sp)) },
                            onClick = { ui.showAutoOverlay = !ui.showAutoOverlay; overflowOpen = false },
                        )
                        DropdownMenuItem(
                            text = { Text(if (ui.autoFollowsClips) "✓ Follow Moved Clips" else "Follow Moved Clips", style = BodyStyle.copy(fontSize = 12.sp)) },
                            onClick = { ui.autoFollowsClips = !ui.autoFollowsClips; overflowOpen = false },
                        )
                        if (extraCount > 0) {
                            DropdownMenuItem(
                                text = { Text(if (extraExpanded) "Collapse Extra Lanes" else "Show All Lanes (+$extraCount)", style = BodyStyle.copy(fontSize = 12.sp)) },
                                onClick = {
                                    if (extraExpanded) ui.expandedExtraLanes -= track.id
                                    else ui.expandedExtraLanes += track.id
                                    overflowOpen = false
                                },
                            )
                        }
                    }
                }
            }

            if (isPrimary) {
                KeyCap("×") { ui.openLanes -= track.id }
            }
        }

        // Curve area: left header readout + right interactive envelope canvas (exact shared width with Timeline)
        val latestLane by rememberUpdatedState(lane)
        val latestTarget by rememberUpdatedState(target)
        val latestMode by rememberUpdatedState(mode)
        val latestWrite by rememberUpdatedState<(AutoLane?) -> Unit>({ next -> write(next) })
        val lastTapPointFrame = remember(id) { mutableLongStateOf(-1L) }
        val lastTapPointMs = remember(id) { mutableLongStateOf(0L) }

        Row(Modifier.fillMaxWidth().height(envDp.dp)) {
            Column(
                Modifier
                    .width((header - 1.dp).coerceAtLeast(80.dp))
                    .fillMaxHeight()
                    .background(Colors.panel)
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        target.display(v).fixed() + " " + target.unit,
                        style = MonoStyle.copy(fontSize = 11.5.sp, color = productionInk, fontWeight = FontWeight.Medium),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.clickable { numericEdit = true },
                    )
                    Text(
                        if (isRange && range != null) {
                            "${(range.first.toDouble() / sr).fixed(2)}–${(range.last.toDouble() / sr).fixed(2)}s"
                        } else {
                            "${((one?.frame ?: cursor).toDouble() / sr).fixed(3)} s"
                        },
                        style = MonoDimStyle.copy(fontSize = 9.5.sp),
                        maxLines = 1,
                    )
                }
                // Precise point/range editing controls appear cleanly when a point or range is selected
                Row(
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    KeyCap("Val") { numericEdit = true }
                    if (selected.isNotEmpty() || isRange) {
                        KeyCap("Time") { edit = true }
                        KeyCap("Del") {
                            write(lane.copy(points = lane.points.filterNot { it.frame in keys }))
                            selection = null
                        }
                    }
                }
            }

            Box(Modifier.width(1.dp).fillMaxHeight().background(Colors.line))

            Canvas(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clipToBounds()
                    .background(Colors.raised)
                    .pointerInput(id, selecting, drawing, ui.snap) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            val curLane = latestLane
                            val curTarget = latestTarget
                            val curMode = latestMode
                            val pad = AutomationLayoutMetrics.CANVAS_VPAD_DP.dp.toPx()
                            val ch = size.height.toFloat()
                            val h = (ch - 2f * pad).coerceAtLeast(1f)
                            fun frac(valF: Float) = curTarget.norm(valF)
                            fun at(p: AutoPoint) = Offset(
                                tl.pxOf(p.frame),
                                AutomationLayoutMetrics.valueToY(frac(p.value), ch, pad),
                            )
                            // Generous 22 dp touch hit radius (mouse still picks closest point accurately)
                            val hitRadiusPx = 22.dp.toPx()
                            val hit = if (drawing) null else curLane.points.minByOrNull { (at(it) - down.position).getDistanceSquared() }
                                ?.takeIf { (at(it) - down.position).getDistance() < hitRadiusPx }
                            val start = if (drawing) rawFrame(down.position.x) else frame(down.position.x)
                            val old = selection
                            val group = if (hit != null && old != null && hit.frame in old) old else hit?.let { it.frame..it.frame }
                            val moving = curLane.points.filter { group != null && it.frame in group }.map { it.frame }.toSet()
                            if (currentEvent.buttons.isSecondaryPressed && hit != null) {
                                selection = hit.frame..hit.frame
                                mode = hit.curve
                                edit = true
                                down.consume()
                                return@awaitEachGesture
                            }
                            // Only grab down immediately when drawing, selecting a range, or grabbing an existing point.
                            // On empty space, wait for touch slop so vertical scroll / horizontal pan work naturally!
                            val ownsDown = drawing || selecting || hit != null
                            if (ownsDown) down.consume()
                            var last = down.position
                            var prevPos = down.position
                            var moved = false
                            var panningTimeline = false
                            var yieldedToVerticalScroll = false
                            var shift = 0L
                            val drawnPoints = mutableListOf<AutoPoint>()
                            if (drawing) {
                                val initVal = curTarget.value(AutomationLayoutMetrics.yToNorm(down.position.y, ch, pad))
                                drawnPoints.add(AutoPoint(start, initVal, curMode))
                            }
                            do {
                                val ev = awaitPointerEvent()
                                // Multi-touch (pinch zoom) cancels single-finger automation editing cleanly
                                if (ev.changes.count { it.pressed } > 1) {
                                    draft = null
                                    return@awaitEachGesture
                                }
                                val change = ev.changes.firstOrNull { it.id == down.id } ?: break
                                last = change.position
                                val d = last - down.position
                                val step = last - prevPos
                                prevPos = last
                                if (!moved && d.getDistance() > viewConfiguration.touchSlop) {
                                    moved = true
                                    if (!ownsDown) {
                                        if (abs(d.x) >= abs(d.y)) {
                                            panningTimeline = true
                                        } else {
                                            yieldedToVerticalScroll = true
                                        }
                                    }
                                }
                                if (yieldedToVerticalScroll) {
                                    // Do not consume: let parent verticalScroll scroll the tracks smoothly.
                                    continue
                                }
                                if (panningTimeline) {
                                    tl.follow = false
                                    tl.pan(-step.x)
                                    change.consume()
                                    continue
                                }
                                if (drawing) {
                                    val fx = rawFrame(last.x)
                                    val fv = curTarget.value(AutomationLayoutMetrics.yToNorm(last.y, ch, pad))
                                    drawnPoints.add(AutoPoint(fx, fv, curMode))
                                    val sorted = drawnPoints.sortedBy { it.frame }
                                    val lo = sorted.first().frame
                                    val hi = sorted.last().frame.coerceAtLeast(lo + 1L)
                                    draft = curLane.punch(lo, hi, curTarget.base, sorted)
                                    change.consume()
                                } else if (selecting) {
                                    val end = frame(last.x)
                                    selection = minOf(start, end)..maxOf(start, end)
                                    change.consume()
                                } else if (moved && hit != null) {
                                    val fine = if (ev.keyboardModifiers.isShiftPressed) .1f else 1f
                                    shift = (frame(tl.pxOf(hit.frame) + d.x * fine) - hit.frame).coerceAtLeast(-moving.min())
                                    draft = curLane.move(moving, shift) { curTarget.value(frac(it) - d.y * fine / h) }
                                    change.consume()
                                } else if (ownsDown) {
                                    change.consume()
                                }
                            } while (change.pressed)

                            if (yieldedToVerticalScroll || panningTimeline) {
                                draft = null
                                return@awaitEachGesture
                            }

                            when {
                                drawing -> {
                                    val simplified = simplifyAutoPoints(drawnPoints, simplifyTol)
                                    if (simplified.size == 1) {
                                        latestWrite(curLane.insert(simplified))
                                        selection = simplified.first().frame..simplified.first().frame
                                    } else if (simplified.size >= 2) {
                                        val lo = simplified.first().frame
                                        val hi = simplified.last().frame.coerceAtLeast(lo + 1L)
                                        latestWrite(curLane.punch(lo, hi, curTarget.base, simplified))
                                        selection = lo..hi
                                    }
                                }
                                selecting -> selecting = false
                                hit != null -> {
                                    if (moved) {
                                        draft?.let { latestWrite(it) }
                                        mode = hit.curve
                                        selection = if (group != null) (group.first + shift)..(group.last + shift) else hit.frame..hit.frame
                                        lastTapPointFrame.longValue = -1L
                                    } else {
                                        // Double-tap on an existing point deletes it cleanly; single tap selects it.
                                        val nowMs = System.currentTimeMillis()
                                        if (lastTapPointFrame.longValue == hit.frame && (nowMs - lastTapPointMs.longValue) <= 320L) {
                                            latestWrite(curLane.copy(points = curLane.points.filterNot { it.frame == hit.frame }))
                                            selection = null
                                            lastTapPointFrame.longValue = -1L
                                        } else {
                                            lastTapPointFrame.longValue = hit.frame
                                            lastTapPointMs.longValue = nowMs
                                            mode = hit.curve
                                            selection = hit.frame..hit.frame
                                        }
                                    }
                                }
                                !moved -> {
                                    // Clean deliberate tap on empty lane inserts a point (drags pan/scroll instead!)
                                    val f = frame(last.x)
                                    val nv = curTarget.value(AutomationLayoutMetrics.yToNorm(last.y, ch, pad))
                                    latestWrite(curLane.insert(listOf(AutoPoint(f, nv, curMode))))
                                    selection = f..f
                                    lastTapPointFrame.longValue = -1L
                                }
                            }
                            draft = null
                        }
                    },
            ) {
                drawGrid(tl, c.song, ui.clockAsTime)
                val pad = AutomationLayoutMetrics.CANVAS_VPAD_DP.dp.toPx()
                fun y(value: Float) = AutomationLayoutMetrics.valueToY(fraction(value), size.height, pad)
                if (range != null) {
                    drawRect(
                        productionInk.copy(alpha = .14f),
                        Offset(tl.pxOf(range.first), 0f),
                        Size(max(1f, tl.pxOf(range.last) - tl.pxOf(range.first)), size.height),
                    )
                }
                val lineColor = if (lane.bypass) Colors.muted else productionInk
                val path = Path()
                for (x in 0..size.width.toInt() step 2) {
                    val yy = y(shown.evaluate(tl.frameAt(x.toFloat())) ?: target.base)
                    if (x == 0) path.moveTo(0f, yy) else path.lineTo(x.toFloat(), yy)
                }
                drawPath(path, lineColor, style = Stroke(1.7.dp.toPx()))
                for (p in shown.points) {
                    val px = tl.pxOf(p.frame)
                    if (px in 0f..size.width) {
                        val center = Offset(px, y(p.value))
                        drawCircle(lineColor, 4.5.dp.toPx(), center)
                        drawCircle(if (p.frame in keys) Ceramic.amber else Colors.raised, 2.6.dp.toPx(), center)
                    }
                }
                val headX = tl.pxOf(cursor)
                drawLine(Colors.red, Offset(headX, 0f), Offset(headX, size.height), 1.dp.toPx())
            }
        }
    }

    if (numericEdit) {
        val displayMin = if (id.kind == AUTO_GAIN) -96f else target.display(target.spec.min)
        val displayMax = if (id.kind == AUTO_GAIN) 12.04f else target.display(target.spec.max)
        val displayDef = target.display(target.base).coerceIn(displayMin, displayMax)
        val displayCur = target.display(v).coerceIn(displayMin, displayMax)
        NumericParameterEditor(
            title = if (isRange) "${target.name} (Range Punch)" else target.name,
            unit = target.unit,
            initial = displayCur,
            min = displayMin,
            max = displayMax,
            defaultValue = displayDef,
            logarithmic = target.spec.logarithmic,
            onDismiss = { numericEdit = false },
            onApply = { enteredDisplay ->
                val rawVal = when (id.kind) {
                    AUTO_GAIN -> if (enteredDisplay <= -95.5f) 0f else 10f.pow(enteredDisplay / 20f).coerceIn(0f, 4f)
                    AUTO_PAN, AUTO_FX_WET -> (enteredDisplay / 100f).coerceIn(target.spec.min, target.spec.max)
                    else -> enteredDisplay.coerceIn(target.spec.min, target.spec.max)
                }
                if (isRange && range != null) {
                    write(lane.punch(range.first, range.last, target.base, listOf(AutoPoint(range.first, rawVal, Curve.Hold))))
                } else {
                    val f = one?.frame ?: cursor
                    val cleaned = if (one != null) lane.clearRange(one.frame, one.frame) else lane
                    val point = if (one != null) one.copy(frame = f, value = rawVal) else AutoPoint(f, rawVal, mode)
                    write(cleaned.insert(listOf(point)))
                    selection = f..f
                }
                numericEdit = false
            },
        )
    }

    if (edit) {
        var a by remember { mutableStateOf(((range?.first ?: cursor).toDouble() / sr).fixed(6)) }
        var b by remember { mutableStateOf(((range?.last ?: cursor).toDouble() / sr).fixed(6)) }
        var number by remember { mutableStateOf(target.display(v).fixed(5)) }
        StudioSheet(target.name, { edit = false }) {
            StudioInput(if (isRange) "Start (s)" else "Time (s)", a) { a = it }
            if (isRange) StudioInput("End (s)", b) { b = it }
            StudioInput("Value " + target.unit, number) { number = it }
            val start = a.secondsFrame(sr)
            val end = b.secondsFrame(sr)
            val value = target.parse(number)
            Text(
                "Manual  " + target.display(target.base).fixed() + " " + target.unit +
                    "   ·   Limits  " + target.display(target.spec.min).fixed() + " to " +
                    target.display(target.spec.max).fixed(),
                style = MonoDimStyle,
            )
            if (isRange) Text("Returns to the prior curve at the end of the range.", style = DimStyle)
            if (!isRange) ToolStrip {
                Curve.entries.forEach { shape -> KeyCap(shape.name, shape == mode) { mode = shape } }
            }
            KeyCap(
                if (isRange) "Set range" else "Apply point",
                true,
                start != null && value != null && (!isRange || (end != null && end > start)),
            ) {
                if (start != null && value != null) {
                    if (isRange && end != null) {
                        write(lane.punch(start, end, target.base, listOf(AutoPoint(start, value, Curve.Hold))))
                        selection = start..end
                    } else {
                        val cleaned = if (one != null) lane.clearRange(one.frame, one.frame) else lane
                        val point = if (one != null && one.curve == mode) one.copy(frame = start, value = value) else AutoPoint(start, value, mode)
                        write(cleaned.insert(listOf(point)))
                        selection = start..start
                    }
                    edit = false
                }
            }
        }
    }
}
