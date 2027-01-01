package org.paw.app.ui
import org.paw.app.R
import org.paw.app.model.*

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.ui.text.input.KeyboardType
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.round
import org.paw.app.SongController
import org.paw.app.TUNE
import org.paw.app.notes
import org.paw.app.scales
import org.paw.app.model.PluginInfo
import org.paw.app.model.PluginPort

// A track's effect chain, top to bottom in signal order. Each effect is a
// card of its own controls; removing one is an undo step, so it does not ask.
// Adding opens the catalog in place of the cards.

internal enum class FxCategory(val label: String) {
    All("All"),
    Favorites("Favorites"),
    Dynamics("Dynamics"),
    Equalization("Equalization"),
    Distortion("Distortion"),
    Space("Space"),
    Modulation("Modulation"),
    Pitch("Pitch"),
    Utility("Utility"),
}

internal data class FxMeta(
    val category: FxCategory,
    val vendor: String,
    val description: String,
)

internal fun fxMetaFor(plugin: PluginInfo): FxMeta = when (plugin.id) {
    "builtin:aw_drive" -> FxMeta(FxCategory.Distortion, "Airwindows", "Cascaded analog-style cubic saturation with pre-drive highpass.")
    "builtin:aw_density3" -> FxMeta(FxCategory.Distortion, "Airwindows", "Warm Taylor-series sine/cosine saturation and dynamic expansion.")
    "builtin:aw_galactic" -> FxMeta(FxCategory.Space, "Airwindows", "Lush atmospheric stereo reverb with modulated Householder FDN.")
    "builtin:aw_galactic_vibe" -> FxMeta(FxCategory.Modulation, "Airwindows", "Organic stereo quadrature vibrato drift from Galactic's modulation core.")
    "builtin:dsp_chorus" -> FxMeta(FxCategory.Modulation, "DaisySP", "Dual-engine stereo triangle-LFO chorus with feedback and width.")
    "builtin:dsp_decimator" -> FxMeta(FxCategory.Distortion, "DaisySP", "Lo-fi sample-rate reduction and smooth or stepped bitcrushing.")
    "builtin:nos_eq7" -> FxMeta(FxCategory.Equalization, "NôS", "7-band surgical parametric equalizer with bell, shelf, HP and LP.")
    "builtin:nos_dyneq" -> FxMeta(FxCategory.Equalization, "NôS", "Frequency-selective dynamic EQ that tames harshness on peaks.")
    "builtin:nos_soothe" -> FxMeta(FxCategory.Equalization, "NôS", "Multi-band adaptive resonance suppressor for vocal clarity.")
    "builtin:paw_eq3" -> FxMeta(FxCategory.Equalization, "PAW", "Fast 3-band low, sweepable mid, and high tone shaping.")
    "builtin:paw_filter" -> FxMeta(FxCategory.Equalization, "PAW", "Resonant low-pass or high-pass filter.")
    "builtin:paw_comp" -> FxMeta(FxCategory.Dynamics, "PAW", "Stereo dynamics compressor with threshold, ratio, attack, release, makeup.")
    "builtin:nos_mbcomp" -> FxMeta(FxCategory.Dynamics, "NôS", "3-band crossover dynamics compressor for balanced vocal control.")
    "builtin:nos_ess" -> FxMeta(FxCategory.Dynamics, "NôS", "Split-band vocal de-esser with Q, ballistics, Listen audition & live GR meter.")
    "builtin:paw_limiter" -> FxMeta(FxCategory.Dynamics, "PAW", "Lookahead-style peak limiter with ceiling protection.")
    "builtin:paw_gate" -> FxMeta(FxCategory.Dynamics, "PAW", "Noise gate with threshold, attack, hold, and smooth release.")
    "builtin:nos_color" -> FxMeta(FxCategory.Distortion, "NôS", "5-mode vocal coloration (Tape, Tube, Drive, Amp, Lo-Fi) with band split, parallel mix & auto level.")
    "builtin:nos_sat" -> FxMeta(FxCategory.Distortion, "NôS", "Clean antialiased tanh saturation with drive and output trim.")
    "builtin:nos_air" -> FxMeta(FxCategory.Distortion, "NôS", "Upper-mid and air harmonic exciter with de-harsh control.")
    "builtin:paw_reverb" -> FxMeta(FxCategory.Space, "PAW", "Stereo room and hall reverb with early reflections, damping & wet/dry mix.")
    "builtin:paw_delay" -> FxMeta(FxCategory.Space, "PAW", "Stereo feedback echo delay up to 2000 ms with tempo-sync presets.")
    "builtin:paw_chorus" -> FxMeta(FxCategory.Modulation, "PAW", "Smooth stereo sine-LFO modulation chorus.")
    "builtin:nos_doubler" -> FxMeta(FxCategory.Modulation, "NôS", "Micro-pitch stereo vocal doubler with Haas timing, tone filter & width.")
    "builtin:nos_formant" -> FxMeta(FxCategory.Pitch, "NôS", "Vocal tract formant character shift without changing pitch.")
    else -> FxMeta(FxCategory.Utility, if (plugin.isBuiltin) "NôS" else "LADSPA", "${plugin.ports.size}-parameter audio processor.")
}

@Composable
internal fun InspectorFxTab(controller: SongController, ui: SongUi, trackId: Int, modifier: Modifier) {
    val track = controller.song.track(trackId) ?: return
    val context = androidx.compose.ui.platform.LocalContext.current
    val prefs = remember(context) { org.paw.app.AppPrefs.of(context) }
    var picking by remember(trackId) { mutableStateOf(false) }

    androidx.compose.runtime.DisposableEffect(picking) {
        ui.browsingEffects = picking
        onDispose { ui.browsingEffects = false }
    }

    PanelBody(modifier) {
        if (picking) {
            EffectPicker(
                controller = controller,
                prefs = prefs,
                onPick = { plugin ->
                    controller.addEffect(trackId, plugin)
                    prefs.recordRecentEffect(plugin.id)
                    picking = false
                },
                onCancel = { picking = false },
            )
            return@PanelBody
        }
        androidx.compose.runtime.key(trackId) {
            PresetBar(controller, trackId, track.effects)
        }
        VSpace(8.dp)
        track.effects.forEachIndexed { index, effect ->
            if (effect.pluginId != TUNE) androidx.compose.runtime.key(index, effect.pluginId) {
                EffectCard(controller, ui, trackId, index)
                RowLine()
            }
        }
        VSpace(8.dp)
        AppButton(
            "+ Add effect",
            onClick = { picking = true },
            accent = Colors.accent,
            filled = track.effects.isEmpty(),
            modifier = Modifier.fillMaxWidth(),
            height = 34.dp,
        )
    }
}

@Composable
private fun EffectPicker(
    controller: SongController,
    prefs: org.paw.app.AppPrefs,
    onPick: (PluginInfo) -> Unit,
    onCancel: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var selectedCategory by remember { mutableStateOf(FxCategory.All) }
    val favorites = prefs.favoriteEffects
    val recents = prefs.recentEffects

    Row(Modifier.fillMaxWidth().heightIn(min = 34.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("Insert Effect", style = NameStyle, modifier = Modifier.weight(1f))
        AppButton("Cancel", accent = Colors.dim, onClick = onCancel, height = 24.dp, fontSize = 10.sp)
    }
    val catalog = controller.catalog.filter { it.id != TUNE }
    if (catalog.isEmpty()) {
        Text("Scanning effects…", style = DimStyle, modifier = Modifier.padding(vertical = 12.dp))
        return
    }

    // Search bar
    Row(
        Modifier
            .fillMaxWidth()
            .padding(top = 4.dp, bottom = 6.dp)
            .background(Colors.well, androidx.compose.foundation.shape.RoundedCornerShape(4.dp))
            .border(1.dp, Colors.lineHi, androidx.compose.foundation.shape.RoundedCornerShape(4.dp))
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        androidx.compose.foundation.text.BasicTextField(
            value = query,
            onValueChange = { query = it.take(48) },
            singleLine = true,
            textStyle = BodyStyle.copy(color = Colors.text),
            cursorBrush = androidx.compose.ui.graphics.SolidColor(Colors.accent),
            modifier = Modifier.weight(1f),
            decorationBox = { inner ->
                if (query.isEmpty()) Text("Search effects, Airwindows, DaisySP…", style = DimStyle)
                inner()
            },
        )
        if (query.isNotEmpty()) {
            Text(
                "×",
                style = MonoStyle.copy(color = Colors.dim, fontSize = 13.sp),
                modifier = Modifier.clickable(onClickLabel = "Clear search") { query = "" }.padding(horizontal = 4.dp),
            )
        }
    }

    // Category filter bar
    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        FxCategory.entries.forEach { cat ->
            val active = selectedCategory == cat
            val countSuffix = if (cat == FxCategory.Favorites && favorites.isNotEmpty()) " (${favorites.size})" else ""
            AppButton(
                label = cat.label + countSuffix,
                onClick = { selectedCategory = cat },
                filled = active,
                accent = if (active) Colors.accent else Colors.dim,
                height = 24.dp,
                fontSize = 10.sp,
                padding = 8.dp,
            )
        }
    }

    val trimmed = query.trim()
    fun matchesSearch(p: PluginInfo): Boolean {
        if (trimmed.isEmpty()) return true
        val meta = fxMetaFor(p)
        return effectName(p.name).contains(trimmed, ignoreCase = true) ||
            meta.vendor.contains(trimmed, ignoreCase = true) ||
            meta.category.label.contains(trimmed, ignoreCase = true) ||
            meta.description.contains(trimmed, ignoreCase = true)
    }

    // Recently used quick section (when browsing All with empty search)
    if (trimmed.isEmpty() && selectedCategory == FxCategory.All && recents.isNotEmpty()) {
        val recentPlugins = recents.mapNotNull { id -> catalog.find { it.id == id } }
        if (recentPlugins.isNotEmpty()) {
            SectionLabel("Recently Used", Modifier.padding(top = 2.dp, bottom = 4.dp))
            Column(Modifier.fillMaxWidth().panel()) {
                recentPlugins.forEachIndexed { i, p ->
                    if (i > 0) RowLine()
                    PickRow(
                        plugin = p,
                        favorite = p.id in favorites,
                        onToggleFavorite = { prefs.toggleFavoriteEffect(p.id) },
                        onPick = onPick,
                    )
                }
            }
        }
    }

    val filtered = catalog.filter { p ->
        matchesSearch(p) && when (selectedCategory) {
            FxCategory.All -> true
            FxCategory.Favorites -> p.id in favorites
            else -> fxMetaFor(p).category == selectedCategory
        }
    }

    if (filtered.isEmpty()) {
        Text(
            if (selectedCategory == FxCategory.Favorites) "No favorite effects yet. Tap ☆ on any effect to pin it here."
            else "No effects match \"$trimmed\".",
            style = DimStyle,
            modifier = Modifier.padding(vertical = 14.dp),
        )
    } else if (selectedCategory == FxCategory.All && trimmed.isEmpty()) {
        val order = listOf(
            FxCategory.Distortion,
            FxCategory.Dynamics,
            FxCategory.Equalization,
            FxCategory.Space,
            FxCategory.Modulation,
            FxCategory.Pitch,
            FxCategory.Utility,
        )
        for (cat in order) {
            val items = filtered.filter { fxMetaFor(it).category == cat }
            if (items.isEmpty()) continue
            SectionLabel(cat.label, Modifier.padding(top = 8.dp, bottom = 4.dp))
            Column(Modifier.fillMaxWidth().panel()) {
                items.forEachIndexed { i, p ->
                    if (i > 0) RowLine()
                    PickRow(
                        plugin = p,
                        favorite = p.id in favorites,
                        onToggleFavorite = { prefs.toggleFavoriteEffect(p.id) },
                        onPick = onPick,
                    )
                }
            }
        }
    } else {
        Column(Modifier.fillMaxWidth().panel()) {
            filtered.forEachIndexed { i, p ->
                if (i > 0) RowLine()
                PickRow(
                    plugin = p,
                    favorite = p.id in favorites,
                    onToggleFavorite = { prefs.toggleFavoriteEffect(p.id) },
                    onPick = onPick,
                )
            }
        }
    }
    // Bottom clearance so last entries scroll cleanly into full view.
    VSpace(24.dp)
}

@Composable
private fun RowLine() = androidx.compose.foundation.layout.Box(
    Modifier.fillMaxWidth().height(1.dp).background(Colors.line),
)

@Composable
private fun PickRow(
    plugin: PluginInfo,
    favorite: Boolean,
    onToggleFavorite: () -> Unit,
    onPick: (PluginInfo) -> Unit,
) {
    val meta = fxMetaFor(plugin)
    Row(
        Modifier
            .fillMaxWidth()
            .clickable { onPick(plugin) }
            .padding(horizontal = 8.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            if (favorite) "★" else "☆",
            style = MonoStyle.copy(
                fontSize = 14.sp,
                color = if (favorite) Ceramic.amber else Colors.muted,
            ),
            modifier = Modifier
                .clickable(onClickLabel = if (favorite) "Unfavorite ${plugin.name}" else "Favorite ${plugin.name}", onClick = onToggleFavorite)
                .padding(horizontal = 2.dp, vertical = 4.dp),
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(
                    effectName(plugin.name),
                    style = NameStyle.copy(fontSize = 11.5.sp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Text(
                    meta.vendor,
                    style = MonoDimStyle.copy(
                        fontSize = 8.5.sp,
                        color = if (meta.vendor == "Airwindows" || meta.vendor == "DaisySP") Colors.accent else Colors.muted,
                    ),
                    modifier = Modifier
                        .background(Colors.well, androidx.compose.foundation.shape.RoundedCornerShape(2.dp))
                        .border(1.dp, Colors.line, androidx.compose.foundation.shape.RoundedCornerShape(2.dp))
                        .padding(horizontal = 4.dp, vertical = 1.dp),
                )
            }
            Text(
                meta.description,
                style = DimStyle.copy(fontSize = 10.sp),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text("+ Add", style = MonoStyle.copy(color = Colors.accent, fontSize = 10.5.sp))
    }
}

internal fun effectName(name: String) = name.removePrefix("PAW ").removePrefix("paw ")

@Composable
private fun EffectCard(controller: SongController, ui: SongUi, trackId: Int, index: Int) {
    val track = controller.song.track(trackId) ?: return
    val effect = track.effects.getOrNull(index) ?: return
    val plugin = controller.plugin(effect.pluginId)
    val bypassed = effect.bypass
    var more by remember { mutableStateOf(false) }
    val wetPct = (effect.mix * 100f).toInt()
    val slotNum = "%02d".format(track.effects.take(index + 1).count { it.pluginId != TUNE })

    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp)
            .height(34.dp)
            .background(if (bypassed) Colors.surface else Colors.raised, androidx.compose.foundation.shape.RoundedCornerShape(3.dp))
            .border(1.dp, Colors.line, androidx.compose.foundation.shape.RoundedCornerShape(3.dp))
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        // Bypass LED button
        androidx.compose.foundation.layout.Box(
            Modifier
                .width(18.dp)
                .height(18.dp)
                .clickable(enabled = plugin != null, onClickLabel = "Bypass") {
                    controller.setEffectState(trackId, index, !bypassed, effect.mix)
                },
            contentAlignment = Alignment.Center,
        ) {
            androidx.compose.foundation.layout.Box(
                Modifier
                    .width(8.dp)
                    .height(8.dp)
                    .background(if (!bypassed && plugin != null) Colors.green else Colors.muted, androidx.compose.foundation.shape.CircleShape),
            )
        }
        Text(slotNum, style = MonoDimStyle.copy(fontSize = 9.sp, color = Colors.muted))
        Text(
            plugin?.let { effectName(it.name) } ?: "Missing ${effect.pluginId}",
            Modifier
                .weight(1f)
                .clickable(enabled = plugin != null) { ui.windows.open(OpenFx(trackId, index, effect.pluginId)) }
                .padding(vertical = 4.dp),
            style = NameStyle.copy(fontSize = 11.sp, color = if (bypassed) Colors.dim else Colors.text),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            if (bypassed) "BYP" else "$wetPct%",
            style = MonoStyle.copy(fontSize = 10.sp, color = if (bypassed) Colors.muted else Colors.accent),
        )
        Tool(
            R.drawable.lc_chevron_up, "Move up", ink = Colors.dim, size = 20.dp,
            enabled = index > 0 && track.effects[index - 1].pluginId != TUNE,
        ) { controller.moveEffect(trackId, index, -1) }
        Tool(
            R.drawable.lc_chevron_down, "Move down", ink = Colors.dim, size = 20.dp,
            enabled = index < track.effects.lastIndex,
        ) { controller.moveEffect(trackId, index, 1) }
        androidx.compose.foundation.layout.Box {
            val ctx = androidx.compose.ui.platform.LocalContext.current
            Tool(R.drawable.lc_ellipsis, "Effect menu", ink = Colors.dim, size = 20.dp) { more = true }
            androidx.compose.material3.DropdownMenu(more, { more = false }, containerColor = Colors.panel) {
                androidx.compose.material3.DropdownMenuItem(text = { Text("Open window", style = BodyStyle) }, onClick = {
                    more = false
                    if (plugin != null) ui.windows.open(OpenFx(trackId, index, effect.pluginId))
                })
                if (effect.pluginId != TUNE && org.paw.app.model.NosFxCatalog.byId.containsKey(effect.pluginId)) {
                    androidx.compose.material3.DropdownMenuItem(text = { Text("Copy FX JSON", style = BodyStyle) }, onClick = {
                        more = false
                        val json = controller.exportTrackNosFx(trackId, singleSlotIndex = index)
                        if (json != null) {
                            val ok = copyTextToClipboard(ctx, "NôS Studio FX", json)
                            val label = plugin?.let { effectName(it.name) } ?: effect.pluginId
                            controller.message = if (ok) "Copied $label as NOSFX JSON" else "Clipboard unavailable"
                        }
                    })
                }
                androidx.compose.material3.DropdownMenuItem(text = { Text("Remove", style = BodyStyle.copy(color = Colors.red)) }, onClick = {
                    more = false
                    controller.removeEffect(trackId, index)
                })
            }
        }
    }
}

/** A control's label, its slider and its value. 40 dp a row, so a six
 *  control effect is one card on a phone screen. */
@Composable
private fun ControlRow(
    label: String,
    value: Float,
    readout: String,
    onEdit: (() -> Unit)?,
    onChange: (Float) -> Unit,
    onCommit: () -> Unit,
    onReset: () -> Unit,
    accent: androidx.compose.ui.graphics.Color = Colors.accent,
    automate: (() -> Unit)? = null,
    reading: Boolean = false,
) {
    Row(Modifier.fillMaxWidth().height(36.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            if (automate == null) label else "A · " + label,
            style = DimStyle.copy(color=if (reading) productionInk else Colors.dim),
            modifier = Modifier.width(88.dp).then(if (automate == null) Modifier else
                Modifier.clickable(onClickLabel="Automate "+label,onClick=automate)),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        MiniSlider(
            value = value,
            accent = accent,
            onChange = onChange,
            onCommit = onCommit,
            onReset = onReset,
            modifier = Modifier.weight(1f),
        )
        HSpace(8.dp)
        if (onEdit == null) {
            ValueReadout(readout, Modifier.width(92.dp), onReset = onReset)
        } else {
            Text(readout, Modifier.width(92.dp).clickable(onClickLabel = "Edit $label", onClick = onEdit)
                .padding(vertical = 8.dp), style = MonoStyle.copy(textAlign = TextAlign.End),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
internal fun MixRow(controller: SongController, trackId: Int, index: Int, bypassed: Boolean, mix: Float) {
    // Wet/dry under the plugin's own controls; 100% = fully wet.
    var live by remember { mutableStateOf<Float?>(null) }
    val track = controller.song.track(trackId)
    val ui = LocalAutomationUi.current?.takeUnless { track?.effects?.getOrNull(index)?.pluginId == org.paw.app.TUNE }
    val key = AutoLane(AUTO_FX_WET, index)
    val auto = track?.automation?.find { !it.bypass && it.sameTarget(key) }
    val shown = live ?: auto?.evaluate(controller.playheadFrame) ?: mix
    var edit by remember(trackId, index, controller.song.track(trackId)?.effects) { mutableStateOf(false) }
    if (edit) NumericParameterEditor(
        title = "Wet / Dry Mix",
        subtitle = track?.name,
        initial = mix * 100f,
        min = 0f,
        max = 100f,
        defaultValue = 100f,
        unit = "%",
        integer = false,
        logarithmic = false,
        onPreview = { pct -> controller.previewEffectMix(trackId, index, bypassed, (pct / 100f).coerceIn(0f, 1f)) },
        onDismiss = { edit = false },
        onApply = { pct ->
            val v = (pct / 100f).coerceIn(0f, 1f)
            if (v != mix) controller.setEffectState(trackId, index, bypassed, v)
        },
    )
    Row(
        Modifier.fillMaxWidth().padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (ui != null) KeyCap("A", auto != null) { ui.reveal(controller, trackId, key) }
        Text(if (ui == null) "PARALLEL MIX" else "MIX", style = LabelStyle.copy(fontSize = 9.sp, letterSpacing = 1.1.sp, color = Colors.dim))
        MilledHorizontalFader(
            value = shown,
            onMove = { pos ->
                live = pos
                controller.previewEffectMix(trackId, index, bypassed, pos)
            },
            onCommit = {
                live?.let { if (it != mix) controller.setEffectState(trackId, index, bypassed, it) }
                live = null
            },
            reset = {
                live = null
                if (mix != 1f) controller.setEffectState(trackId, index, bypassed, 1f)
            },
            modifier = Modifier.weight(1f),
            labelLeft = "DRY",
            labelRight = "WET",
            valueText = null,
            accent = Colors.accent,
        )
        InsetReadoutBox(
            text = "%.0f%%".format(shown * 100f),
            modifier = Modifier.widthIn(min = 46.dp),
            onClick = { edit = true },
        )
    }
}

@Composable
internal fun PortRow(
    controller: SongController,
    trackId: Int,
    index: Int,
    portIndex: Int,
    port: PluginPort,
    value: Float,
    dial: androidx.compose.ui.unit.Dp? = null,
    accent: androidx.compose.ui.graphics.Color = Colors.accent,
    knobStyle: KnobStyle = KnobStyle.SculptedIndustrial,
) {
    var live by remember { mutableStateOf<Float?>(null) }
    val (label, unit) = splitPortName(port.name)
    val track = controller.song.track(trackId)
    val ui = LocalAutomationUi.current?.takeIf { port.canAutomate() && track?.effects?.getOrNull(index)?.pluginId != org.paw.app.TUNE }
    val key = AutoLane(AUTO_FX_PARAM, index, portIndex)
    val auto = track?.automation?.find { !it.bypass && it.sameTarget(key) }
    val reading = auto?.evaluate(controller.playheadFrame) ?: value
    val fxId = track?.effects?.getOrNull(index)?.pluginId
    val canLivePreview = fxId != org.paw.app.TUNE
    var edit by remember(trackId, index, portIndex, controller.song.track(trackId)?.effects) { mutableStateOf(false) }
    fun applyNumber(number: Float) {
        if (value == number) return
        controller.beginGesture()
        controller.setEffectValue(trackId, index, portIndex, number)
    }
    if (edit) NumericParameterEditor(
        title = label,
        subtitle = fxId?.let { controller.plugin(it)?.let { p -> effectName(p.name) } },
        initial = value,
        min = port.min,
        max = port.max,
        defaultValue = port.def,
        unit = unit,
        integer = port.integer,
        logarithmic = port.logarithmic,
        onPreview = if (canLivePreview) ({ v -> controller.previewEffectValue(trackId, index, portIndex, v) }) else null,
        onDismiss = { edit = false },
        onApply = ::applyNumber,
    )
    if (dial != null) {
        if (port.toggled) {
            Toggle(label, value != 0f, Colors.green, { applyNumber(if (value == 0f) 1f else 0f) })
            return
        }
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                (if (ui == null) "" else "A · ") + label.uppercase(),
                modifier = if (ui == null) Modifier else Modifier.clickable(onClickLabel = "Automate " + label) {
                    ui.reveal(controller, trackId, key)
                },
                style = LabelStyle.copy(fontSize = 10.sp, letterSpacing = 0.25.sp, color = if (auto == null) Colors.dim else productionInk),
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Dial(
                label = label,
                value = live ?: portToPos(port, reading),
                diameter = dial,
                onMove = { p ->
                    live = p
                    controller.previewEffectValue(trackId, index, portIndex, posToPort(port, p))
                },
                onCommit = {
                    live?.let { applyNumber(posToPort(port, it)) }
                    live = null
                },
                reset = { live = null; applyNumber(port.def) },
                accent = accent,
                defaultFrac = portToPos(port, port.def),
                style = knobStyle,
            )
            InsetReadoutBox(
                text = formatPortValue(port, live?.let { posToPort(port, it) } ?: reading, unit),
                modifier = Modifier.widthIn(min = 56.dp),
                onClick = { edit = true },
            )
        }
        return
    }
    ControlRow(
        label = label,
        automate = if (ui == null) null else ({ ui.reveal(controller, trackId, key) }),
        reading = auto != null,
        onEdit = if (port.toggled) null else ({ edit = true }),
        value = live ?: portToPos(port, reading),
        readout = formatPortValue(port, live?.let { posToPort(port, it) } ?: reading, unit),
        onChange = { p ->
            live = p
            controller.previewEffectValue(trackId, index, portIndex, posToPort(port, p))
        },
        onCommit = {
            // setEffectValue is no undo step itself: push one, only for a move.
            live?.let { posToPort(port, it) }?.takeIf { it != value }?.let {
                controller.beginGesture()
                controller.setEffectValue(trackId, index, portIndex, it)
            }
            live = null
        },
        onReset = {
            live = null
            if (value != port.def) {
                controller.beginGesture()
                controller.setEffectValue(trackId, index, portIndex, port.def)
            }
        },
    )
}

/** "Threshold (dB)" -> "Threshold" and "dB": the unit rides with the value. */
internal fun splitPortName(name: String): Pair<String, String> {
    val open = name.lastIndexOf(" (")
    if (open < 0 || !name.endsWith(")")) return name to ""
    return name.substring(0, open) to name.substring(open + 2, name.length - 1)
}

// Slider position <-> port value, honoring the LADSPA log/integer hints.
internal fun portToPos(port: PluginPort, value: Float): Float {
    if (port.toggled) return if (value > 0.5f) 1f else 0f
    return if (port.logarithmic && port.min > 0f) {
        (ln(value.coerceIn(port.min, port.max) / port.min) / ln(port.max / port.min))
    } else {
        ((value - port.min) / (port.max - port.min)).coerceIn(0f, 1f)
    }
}

internal fun posToPort(port: PluginPort, pos: Float): Float {
    if (port.toggled) return if (pos > 0.5f) 1f else 0f
    var v = if (port.logarithmic && port.min > 0f) {
        port.min * (port.max / port.min).pow(pos)
    } else {
        port.min + pos * (port.max - port.min)
    }
    if (port.integer) v = round(v)
    return v.coerceIn(port.min, port.max)
}

private fun formatPortValue(port: PluginPort, value: Float, unit: String): String {
    val number = when {
        port.toggled -> return if (value > 0.5f) "On" else "Off"
        port.integer -> "%.0f".format(value)
        unit.contains("cent",ignoreCase=true) -> "%.1f".format(value)
        else -> "%.2f".format(java.util.Locale.ROOT,value).trimEnd('0').trimEnd('.')
    }
    return when {
        unit.isEmpty() -> number
        unit == "%" || unit.startsWith(":") -> number + unit
        else -> "$number $unit"
    }
}

@Composable
internal fun Choice(label: String, choices: List<String>, current: Int, change: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = DimStyle, modifier = Modifier.weight(1f))
        androidx.compose.foundation.layout.Box {
            Text(choices.getOrNull(current).orEmpty()+"  ▾",Modifier.clickable {open=true}.padding(7.dp),style=MonoStyle)
            androidx.compose.material3.DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                choices.forEachIndexed { i, name ->
                    androidx.compose.material3.DropdownMenuItem(text = { Text(name) }, onClick = {
                        open = false
                        if (i != current) change(i)
                    })
                }
            }
        }
    }
}

@Composable
internal fun TuneReading(controller: SongController, track: org.paw.app.model.Track) {
    Text(controller.tuneIndicator(track), style = MonoStyle)
}
