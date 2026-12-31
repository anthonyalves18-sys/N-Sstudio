package org.paw.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt
import org.paw.app.SongController
import org.paw.app.TUNE
import org.paw.app.model.Effect
import org.paw.app.model.PluginInfo
import org.paw.app.model.Track
import org.paw.app.notes
import org.paw.app.scales
import org.paw.app.tuneEngines

data class OpenFx(val trackId: Int, val slot: Int, val id: String)

/**
 * Non-modal floating desktop plugin window layer.
 * Clicks outside any open window pass straight through to the Arrangement,
 * Mixer, Transport, and FX Rack. Multiple plugin windows can stay open,
 * dragged, resized, focused, minimized to a bottom dock, and closed independently.
 */
@Composable
internal fun PluginWindowLayer(c: SongController, ui: SongUi) {
    val allWindows = ui.windows.windows
    if (allWindows.isEmpty()) return

    val visible = allWindows.filterNot { it.minimized }.sortedBy { it.zIndex }
    val minimized = allWindows.filter { it.minimized }
    val focusedRef = visible.lastOrNull()?.ref
    var dockExpanded by remember { mutableStateOf(false) }

    // Automatically collapse the windows drawer whenever the user opens the FX browser.
    LaunchedEffect(ui.browsingEffects) {
        if (ui.browsingEffects) dockExpanded = false
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wsW = maxWidth.value
        val wsH = maxHeight.value
        val density = LocalDensity.current

        for (win in visible) {
            key(win.ref) {
                FloatingDesktopPluginWindow(
                    c = c,
                    ui = ui,
                    win = win,
                    focused = win.ref == focusedRef,
                    workspaceWidthDp = wsW,
                    workspaceHeightDp = wsH,
                    density = density.density,
                )
            }
        }

        // Compact expandable Windows counter docked bottom-left (away from right-side FX browser)
        // and automatically hidden while browsing effects so it never obstructs plugin entries.
        val hideDock = ui.browsingEffects
        if (!hideDock && (minimized.isNotEmpty() || allWindows.size > 1)) {
            Column(
                Modifier
                    .align(Alignment.BottomStart)
                    .padding(8.dp),
                horizontalAlignment = Alignment.Start,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (dockExpanded) {
                    Column(
                        Modifier
                            .widthIn(min = 216.dp, max = 300.dp)
                            .heightIn(max = (wsH * 0.48f).coerceAtLeast(140f).dp)
                            .shadow(12.dp, RoundedCornerShape(Dimens.window))
                            .clip(RoundedCornerShape(Dimens.window))
                            .background(Colors.panel)
                            .border(1.dp, Colors.lineHi, RoundedCornerShape(Dimens.window))
                            .padding(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                "PLUGIN WINDOWS (${allWindows.size})",
                                style = LabelStyle.copy(fontSize = 9.5.sp, color = Colors.dim),
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                            )
                            AppButton(
                                "Close All",
                                onClick = {
                                    dockExpanded = false
                                    ui.windows.closeAll()
                                },
                                accent = Colors.red,
                                height = 22.dp,
                                fontSize = 9.5.sp,
                                padding = 6.dp,
                            )
                        }
                        HorizontalDivider(color = Colors.line, thickness = 1.dp)
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            for (win in allWindows) {
                                val trackName = c.song.track(win.ref.trackId)?.name ?: "Track"
                                val pluginName = c.plugin(win.ref.id)?.let { effectName(it.name) } ?: win.ref.id
                                val bypassed = c.song.track(win.ref.trackId)?.effects?.getOrNull(win.ref.slot)?.bypass == true
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .height(28.dp)
                                        .clip(RoundedCornerShape(3.dp))
                                        .background(if (win.minimized) Colors.surface else Colors.raised)
                                        .border(
                                            1.dp,
                                            if (win.ref == focusedRef && !win.minimized) Colors.accent else Colors.line,
                                            RoundedCornerShape(3.dp),
                                        )
                                        .clickable {
                                            ui.windows.restore(win.ref)
                                            dockExpanded = false
                                        }
                                        .padding(horizontal = 7.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Box(
                                        Modifier
                                            .size(6.dp)
                                            .clip(CircleShape)
                                            .background(if (!bypassed) Colors.green else Colors.muted),
                                    )
                                    Text(
                                        pluginName,
                                        style = NameStyle.copy(fontSize = 11.sp),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text(
                                        if (win.minimized) "$trackName · min" else trackName,
                                        style = MonoDimStyle.copy(fontSize = 9.5.sp),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        "×",
                                        style = MonoStyle.copy(fontSize = 12.sp, color = Colors.dim),
                                        modifier = Modifier
                                            .clickable(onClickLabel = "Close $pluginName window") {
                                                ui.windows.close(win.ref)
                                            }
                                            .padding(horizontal = 3.dp),
                                    )
                                }
                            }
                        }
                    }
                }

                // Compact expandable Windows counter pill + quick Close All
                Row(
                    Modifier
                        .height(28.dp)
                        .shadow(6.dp, RoundedCornerShape(4.dp))
                        .clip(RoundedCornerShape(4.dp))
                        .background(Ceramic.graphite)
                        .border(1.dp, if (dockExpanded) Ceramic.cyan else Colors.lineHi, RoundedCornerShape(4.dp))
                        .padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(
                        Modifier
                            .clickable(onClickLabel = "Toggle plugin windows list") { dockExpanded = !dockExpanded }
                            .padding(horizontal = 6.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Box(
                            Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(if (minimized.isNotEmpty()) Ceramic.cyan else Ceramic.green),
                        )
                        Text(
                            if (minimized.isNotEmpty()) "Windows (${minimized.size} min / ${allWindows.size})"
                            else "Windows (${allWindows.size})",
                            style = MonoStyle.copy(color = Ceramic.porcelain, fontSize = 10.5.sp),
                            maxLines = 1,
                        )
                        Text(
                            if (dockExpanded) "▾" else "▴",
                            style = MonoStyle.copy(color = Ceramic.cyan, fontSize = 11.sp),
                        )
                    }
                    Box(Modifier.width(1.dp).height(14.dp).background(Ceramic.slate.copy(alpha = 0.5f)))
                    Text(
                        "Close All",
                        style = MonoStyle.copy(color = Ceramic.red, fontSize = 10.sp),
                        modifier = Modifier
                            .clickable(onClickLabel = "Close all plugin windows") {
                                dockExpanded = false
                                ui.windows.closeAll()
                            }
                            .padding(horizontal = 5.dp, vertical = 3.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun FloatingDesktopPluginWindow(
    c: SongController,
    ui: SongUi,
    win: PluginWindowState,
    focused: Boolean,
    workspaceWidthDp: Float,
    workspaceHeightDp: Float,
    density: Float,
) {
    val ref = win.ref
    val (id, index, pid) = ref
    val graph = win.graph
    val track = c.song.track(id)

    // Preserve Vocal Tune enable prompt without altering VocalEditor/Tuning behavior
    if (pid == TUNE && track != null && track.effects.none { it.pluginId == TUNE }) {
        val w = minOf(380f, workspaceWidthDp - 16f).coerceAtLeast(260f)
        val x = ((workspaceWidthDp - w) / 2f).coerceAtLeast(8f)
        Column(
            Modifier
                .offset { IntOffset((x * density).roundToInt(), (24f * density).roundToInt()) }
                .width(w.dp)
                .shadow(12.dp, RoundedCornerShape(Dimens.window))
                .clip(RoundedCornerShape(Dimens.window))
                .background(Colors.panel)
                .border(1.5.dp, Colors.accent, RoundedCornerShape(Dimens.window))
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text("Vocal Tune", style = TitleStyle)
            Text("${track.name} · Off", style = MonoDimStyle)
            Text("Enable pitch correction to analyze this track. Your recordings stay untouched.", style = BodyStyle)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AppButton("Enable Tune", { c.enableTune(id) }, filled = true, accent = Colors.accent)
                AppButton("Close", { ui.windows.close(ref) })
            }
        }
        return
    }

    val fx = track?.effects?.getOrNull(index)
    val plugin = c.plugin(pid)
    if (track == null || fx == null || fx.pluginId != pid || plugin == null) {
        LaunchedEffect(ref, fx, plugin) { ui.windows.close(ref) }
        return
    }

    val maxW = (workspaceWidthDp - 8f).coerceAtLeast(1f)
    val maxH = (workspaceHeightDp - 8f).coerceAtLeast(1f)
    val minW = minOf(300f, maxW)
    val minH = minOf(210f, maxH)
    val clampedW = if (graph) maxW else win.widthDp.coerceIn(minW, maxW)
    val clampedH = if (graph) maxH else win.heightDp.coerceIn(minH, maxH)
    val clampedX = if (graph) 4f else win.xDp.coerceIn(0f, (workspaceWidthDp - clampedW).coerceAtLeast(0f))
    val clampedY = if (graph) 4f else win.yDp.coerceIn(0f, (workspaceHeightDp - clampedH).coerceAtLeast(0f))
    val shape = RoundedCornerShape(Dimens.window)
    val dark = StudioTheme.dark
    val modelTag = pluginModelCode(pid)
    val frameBorder = when {
        focused && dark -> Colors.accent.copy(alpha = 0.52f)
        focused -> Colors.accent
        else -> Colors.lineHi.copy(alpha = 0.7f)
    }

    Box(
        Modifier
            .offset { IntOffset((clampedX * density).roundToInt(), (clampedY * density).roundToInt()) }
            .size(clampedW.dp, clampedH.dp)
            .shadow(if (focused) 18.dp else 10.dp, shape)
            .clip(shape)
            .background(
                androidx.compose.ui.graphics.Brush.verticalGradient(
                    if (dark) listOf(Color(0xFF1A1E25), Color(0xFF111318))
                    else listOf(Colors.panel, Colors.surface),
                ),
            )
            .border(if (focused) 1.25.dp else 1.dp, frameBorder, shape)
            .pointerInput(ref) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    if (ui.plugin != ref) ui.windows.focus(ref)
                }
            },
    ) {
        Column(Modifier.fillMaxSize()) {
            // Industrial monolithic 32 dp draggable window header with NôS model branding
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(32.dp)
                    .background(
                        androidx.compose.ui.graphics.Brush.verticalGradient(
                            if (dark) listOf(Color(0xFF14171D), Color(0xFF0E1014))
                            else listOf(Colors.raised, Colors.surface),
                        ),
                    )
                    .pointerInput(ref, workspaceWidthDp, workspaceHeightDp, density) {
                        detectDragGestures(
                            onDragStart = { ui.windows.focus(ref) },
                            onDragEnd = { ui.windows.rememberBounds(win) },
                            onDragCancel = { ui.windows.rememberBounds(win) },
                        ) { change, dragAmount ->
                            change.consume()
                            win.xDp = (win.xDp + dragAmount.x / density)
                                .coerceIn(0f, (workspaceWidthDp - clampedW).coerceAtLeast(0f))
                            win.yDp = (win.yDp + dragAmount.y / density)
                                .coerceIn(0f, (workspaceHeightDp - clampedH).coerceAtLeast(0f))
                        }
                    }
                    .padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                // Illuminated recessed power / bypass LED
                Box(
                    Modifier
                        .size(16.dp)
                        .clip(CircleShape)
                        .background(if (dark) Color(0xFF090B0E) else Colors.well)
                        .border(1.dp, Colors.line, CircleShape)
                        .clickable {
                            ui.windows.focus(ref)
                            c.setEffectState(id, index, !fx.bypass, fx.mix)
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(if (!fx.bypass) Colors.green else Colors.muted),
                    )
                }
                Text(
                    "NôS",
                    style = NameStyle.copy(
                        fontSize = 11.5.sp,
                        letterSpacing = 1.8.sp,
                        color = if (fx.bypass) Colors.muted else Colors.text,
                    ),
                    maxLines = 1,
                )
                if (modelTag != null && clampedW >= 480f) {
                    Text(
                        modelTag,
                        style = LabelStyle.copy(
                            fontSize = 10.sp,
                            letterSpacing = 1.2.sp,
                            color = if (fx.bypass) Colors.muted else Colors.accent,
                        ),
                        maxLines = 1,
                    )
                }
                Text(
                    effectName(plugin.name),
                    style = DimStyle.copy(fontSize = 11.sp, color = if (fx.bypass) Colors.muted else Colors.dim),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                // Reserve space for window controls even with a long track name.
                if (clampedW >= 420f) Box(
                    Modifier.widthIn(max = (clampedW * .27f).dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(if (dark) Color(0xFF191D24) else Colors.well)
                        .border(1.dp, Colors.line, RoundedCornerShape(3.dp))
                        .padding(horizontal = 7.dp, vertical = 2.dp),
                ) {
                    Text(
                        "${track.name} · Slot ${index + 1}",
                        style = MonoDimStyle.copy(fontSize = 9.5.sp, color = Colors.dim),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (pid == TUNE) {
                    AppButton(
                        if (graph) "Auto" else "Vocal Editor",
                        onClick = { win.graph = !graph },
                        filled = graph,
                        accent = Colors.accent,
                        height = 20.dp,
                        fontSize = 10.sp,
                        padding = 6.dp,
                    )
                }
                WindowTitleButton("—", "Minimize") { ui.windows.minimize(ref) }
                WindowTitleButton("×", "Close") { ui.windows.close(ref) }
            }
            HorizontalDivider(color = Colors.line, thickness = 1.dp)

            // Window body
            if (graph && pid == TUNE) {
                BoxWithConstraints(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 6.dp)) {
                    val editorHeight = maxOf(304.dp, maxHeight)
                    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).height(editorHeight)) {
                        key(win.navigation) { VocalEditor(c, track, fx, win.focusFrame, win.focusClip) }
                    }
                }
            } else {
                val shallow = clampedH < 330f
                // Keep fixed hardware decks reachable when resized below their design width.
                val designWidth = PluginWindowManager.defaultWindowSize(pid).first
                val deckWidth = when (pid) {
                    "builtin:nos_mbcomp" -> designWidth
                    "builtin:paw_comp" -> 380f
                    else -> minOf(designWidth, 540f)
                }
                val bodyWidth = maxOf(clampedW, deckWidth).dp
                Column(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .horizontalScroll(rememberScrollState())
                        .width(bodyWidth)
                        .padding(horizontal = 11.dp, vertical = 9.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    CompositionLocalProvider(LocalAutomationUi provides ui) {
                        PluginControls(c, track, index, plugin, fx, shallow)
                    }
                }
                HorizontalDivider(color = Colors.line, thickness = 1.dp)
                val hasInternalMix = pid in setOf(
                    "builtin:paw_reverb",
                    "builtin:paw_delay",
                    "builtin:paw_chorus",
                    "builtin:nos_doubler",
                    "builtin:nos_color",
                )
                val showShellMix = !hasInternalMix || fx.mix < 0.999f
                Row(
                    Modifier
                        .fillMaxWidth()
                        .background(if (dark) Color(0xFF14171D) else Colors.surface)
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (showShellMix) {
                        Box(Modifier.weight(1f)) {
                            CompositionLocalProvider(LocalAutomationUi provides ui) {
                                MixRow(c, id, index, fx.bypass, fx.mix)
                            }
                        }
                    } else {
                        Row(
                            Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            AppButton(
                                label = if (fx.bypass) "Bypassed" else "Active",
                                onClick = { c.setEffectState(id, index, !fx.bypass, fx.mix) },
                                filled = !fx.bypass,
                                accent = if (fx.bypass) Colors.dim else Colors.green,
                                height = 22.dp,
                                fontSize = 9.5.sp,
                                padding = 7.dp,
                            )
                            Text("Internal Wet/Dry", style = MonoDimStyle.copy(fontSize = 9.5.sp))
                        }
                    }
                    if (pid != TUNE) {
                        val matched = c.isEffectLevelMatched(id, index)
                        var compDb by remember(id, index, matched) { mutableFloatStateOf(0f) }
                        LaunchedEffect(id, index, matched) {
                            while (matched) {
                                compDb = c.effectLevelMatchDb(id, index)
                                kotlinx.coroutines.delay(90L)
                            }
                            compDb = 0f
                        }
                        if (matched) {
                            Box(
                                Modifier
                                    .clip(RoundedCornerShape(3.dp))
                                    .background(Colors.warn.copy(alpha = 0.16f))
                                    .border(1.dp, Colors.warn.copy(alpha = 0.65f), RoundedCornerShape(3.dp))
                                    .padding(horizontal = 5.dp, vertical = 2.dp),
                            ) {
                                Text(
                                    "AUDITION %+.1f dB".format(compDb),
                                    style = MonoStyle.copy(fontSize = 9.sp, color = Colors.warn),
                                    maxLines = 1,
                                )
                            }
                        }
                        AppButton(
                            label = if (matched) "Match On" else "Level Match",
                            onClick = { c.setEffectLevelMatch(id, index, !matched) },
                            filled = matched,
                            accent = Colors.warn,
                            height = 22.dp,
                            fontSize = 9.5.sp,
                            padding = 7.dp,
                        )
                    }
                }
            }
        }

        // Bottom-right resize handle (non-VocalEditor mode)
        if (!graph) {
            Box(
                Modifier
                    .align(Alignment.BottomEnd)
                    .size(16.dp)
                    .pointerInput(ref, workspaceWidthDp, workspaceHeightDp, density) {
                        detectDragGestures(
                            onDragStart = { ui.windows.focus(ref) },
                            onDragEnd = { ui.windows.rememberBounds(win) },
                            onDragCancel = { ui.windows.rememberBounds(win) },
                        ) { change, dragAmount ->
                            change.consume()
                            win.widthDp = (win.widthDp + dragAmount.x / density).coerceIn(minW, maxW)
                            win.heightDp = (win.heightDp + dragAmount.y / density).coerceIn(minH, maxH)
                        }
                    },
                contentAlignment = Alignment.BottomEnd,
            ) {
                Text("◢", style = MonoDimStyle.copy(fontSize = 9.sp, color = Colors.muted), modifier = Modifier.padding(1.dp))
            }
        }
    }
}

@Composable
private fun WindowTitleButton(glyph: String, desc: String, onClick: () -> Unit) {
    Box(
        Modifier
            .size(20.dp)
            .clip(RoundedCornerShape(3.dp))
            .background(Colors.raised)
            .border(1.dp, Colors.line, RoundedCornerShape(3.dp))
            .clickable(onClickLabel = desc, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(glyph, style = MonoStyle.copy(fontSize = 11.sp, color = Colors.dim))
    }
}

private fun pluginModelCode(pluginId: String): String? = when (pluginId) {
    "builtin:paw_comp" -> "SERIES-C"
    "builtin:nos_eq7" -> "EQ-7"
    "builtin:nos_dyneq" -> "DYN-EQ"
    "builtin:nos_soothe" -> "RES-1"
    "builtin:nos_air" -> "AIR-1"
    "builtin:nos_color" -> "CLR-5"
    "builtin:nos_sat" -> "SAT-1"
    "builtin:nos_formant" -> "FMT-1"
    "builtin:nos_doubler" -> "DBL-2"
    "builtin:nos_mbcomp" -> "MB-3"
    "builtin:nos_ess" -> "ESS-1"
    "builtin:paw_limiter" -> "LIM-1"
    "builtin:paw_delay" -> "DLY-1"
    "builtin:paw_reverb" -> "REV-1"
    "builtin:aw_drive" -> "AW-DRV"
    "builtin:aw_density3" -> "AW-DN3"
    "builtin:aw_galactic" -> "AW-GAL"
    "builtin:aw_galactic_vibe" -> "AW-GVB"
    "builtin:dsp_chorus" -> "DSP-CH"
    "builtin:dsp_decimator" -> "DSP-DC"
    else -> null
}

@Composable
internal fun FloatingPlugin(c: SongController, ui: SongUi, ref: OpenFx) {
    LaunchedEffect(ref) { ui.windows.open(ref) }
    PluginWindowLayer(c, ui)
}

@Composable
private fun PluginControls(c: SongController, track: Track, index: Int, plugin: PluginInfo, fx: Effect, shallow: Boolean) {
    val id = track.id
    if (plugin.id == "builtin:nos_eq7") {
        Equalizer(c, id, index, plugin, fx)
        return
    }
    if (plugin.id == TUNE) {
        TuneReading(c, track)
        if (plugin.ports.size > 8) {
            val activeEngine = (fx.values.getOrNull(8) ?: 0f).toInt().coerceIn(0, tuneEngines.lastIndex)
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(Colors.well)
                    .border(1.dp, Colors.line, RoundedCornerShape(4.dp))
                    .padding(3.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    "ENGINE",
                    style = LabelStyle.copy(fontSize = 9.sp, color = Colors.dim, letterSpacing = 0.8.sp),
                    modifier = Modifier.padding(horizontal = 6.dp),
                )
                tuneEngines.forEachIndexed { ei, name ->
                    val selected = ei == activeEngine
                    Box(
                        Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(3.dp))
                            .background(if (selected) Colors.accentFill else Colors.raised)
                            .border(
                                1.dp,
                                if (selected) Colors.accent else Colors.line,
                                RoundedCornerShape(3.dp),
                            )
                            .clickable {
                                if (!selected) {
                                    c.beginGesture()
                                    c.setEffectValue(id, index, 8, ei.toFloat())
                                }
                            }
                            .padding(vertical = 5.dp, horizontal = 4.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            name,
                            style = MonoStyle.copy(
                                fontSize = 10.sp,
                                color = if (selected) Colors.accent else Colors.text,
                            ),
                            maxLines = 1,
                        )
                    }
                }
            }
        }
        // Quick Vocal Tune presets (Natural, Balanced, Tight, Hard Tune) — preserves key/scale/formants/engine.
        Row(
            Modifier
                .fillMaxWidth()
                .padding(bottom = 4.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(Colors.well)
                .border(1.dp, Colors.line, RoundedCornerShape(4.dp))
                .padding(3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                "PRESET",
                style = LabelStyle.copy(fontSize = 9.sp, color = Colors.dim, letterSpacing = 0.8.sp),
                modifier = Modifier.padding(horizontal = 6.dp),
            )
            org.paw.app.TUNE_PRESETS.forEach { preset ->
                val active = kotlin.math.abs((fx.values.getOrNull(2) ?: 85f) - preset.strength) < 1f &&
                    kotlin.math.abs((fx.values.getOrNull(3) ?: 45f) - preset.retuneMs) < 1f &&
                    kotlin.math.abs((fx.values.getOrNull(4) ?: 45f) - preset.humanize) < 1f &&
                    kotlin.math.abs((fx.values.getOrNull(5) ?: 8f) - preset.toleranceCt) < 1f
                Box(
                    Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(3.dp))
                        .background(if (active) Colors.accentFill else Colors.raised)
                        .border(1.dp, if (active) Colors.accent else Colors.line, RoundedCornerShape(3.dp))
                        .clickable {
                            c.beginGesture()
                            c.setEffectValue(id, index, 2, preset.strength, undoable = false)
                            c.setEffectValue(id, index, 3, preset.retuneMs, undoable = false)
                            c.setEffectValue(id, index, 4, preset.humanize, undoable = false)
                            c.setEffectValue(id, index, 5, preset.toleranceCt, undoable = false)
                        }
                        .padding(vertical = 5.dp, horizontal = 3.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        preset.name,
                        style = MonoStyle.copy(
                            fontSize = 9.5.sp,
                            color = if (active) Colors.accent else Colors.text,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val wide = maxWidth >= 460.dp
            val choices: @Composable () -> Unit = {
                Column(Modifier.widthIn(max = 280.dp)) {
                    Choice("Key source", listOf("This track", "Project"), if (track.followKey) 1 else 0) {
                        c.setHarmony(id, it == 1)
                    }
                    for (i in listOf(1, 0, 6)) {
                        if (i == 0 && fx.values[1] == 0f) continue
                        val options = when (i) {
                            0 -> notes
                            1 -> scales
                            else -> listOf("Off", "Preserve")
                        }
                        Choice((if (track.followKey && i < 2) "Project " else "") + plugin.ports[i].name, options, fx.values[i].toInt()) {
                            if (track.followKey && i < 2) {
                                c.setHarmony(id, true, if (i == 0) it else c.song.projectKey, if (i == 1) it else c.song.projectScale)
                                return@Choice
                            }
                            c.beginGesture()
                            c.setEffectValue(id, index, i, it.toFloat())
                        }
                    }
                }
            }
            val strength: @Composable () -> Unit = {
                PortRow(c, id, index, 2, plugin.ports[2], fx.values[2], 78.dp)
            }
            if (wide) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceEvenly) { strength(); choices() }
            else Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) { strength(); choices() }
        }
        val tunePorts = listOf(3, 4, 5, 7).filter { it < plugin.ports.size }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            tunePorts.forEach { i ->
                key(i) {
                    val port = plugin.ports[i]
                    PortRow(c, id, index, i, port, fx.values.getOrNull(i) ?: port.def, 56.dp)
                }
            }
        }
        return
    }
    if (PurposeBuiltPluginView(c, track, index, plugin, fx, shallow)) {
        return
    }
    val ports = plugin.ports.indices.toList()
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val available = maxWidth
        val cols = (maxWidth / 92.dp).toInt().coerceIn(2, 6)
        val diameter = if (shallow) 48.dp else 54.dp
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ports.chunked(cols).forEach { group ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    group.forEach { i ->
                        key(i) {
                            Box(Modifier.width(available / group.size.coerceAtLeast(1)).padding(horizontal = 2.dp), contentAlignment = Alignment.Center) {
                                val port = plugin.ports[i]
                                PortRow(c, id, index, i, port, fx.values.getOrNull(i) ?: port.def, diameter)
                            }
                        }
                    }
                }
            }
        }
    }
}
